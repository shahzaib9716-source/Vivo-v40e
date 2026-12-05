// P3: the encrypted-upload receipt (families/{fid}/children/{cid}/secure/{id}) and the envelope
// secret it is keyed from (families/{fid}/settings/secureKey).
//
// What is asserted:
//   * the child device may create a receipt — exactly { keyVersion, size, hash }, never bytes,
//   * the parent and the child read it back (a receipt without a hash is refused),
//   * no other member of the family can write one, nobody outside the family can touch it,
//   * the secret itself: written with the family, read by the family's own devices, closed
//     to everyone else, and only ever written by a parent,
//   * rotation (src/sync/secureEnvelope.ts rotateFamilyKey): the three-field write that swaps
//     secret + keyVersion + createdAt goes through for a parent of that family, and is refused
//     for the child devices, for a parent of another family and for a stranger — refused even
//     when the payload itself is perfectly shaped.

import assert from 'node:assert/strict';
import { after, before, beforeEach, test } from 'node:test';
import { Bytes, collection, getDoc, getDocs, serverTimestamp, setDoc, writeBatch } from 'firebase/firestore';

import { A, U, allowed, allowedRead, harness, minutesAgo, ref, refused } from './helpers.mjs';

const h = harness();
before(() => h.start());
after(() => h.stop());
beforeEach(() => h.reset());

/** sha-256 of some envelope, as upload secureUpload.ts writes it: lower-case hex, 64 chars. */
const HASH = 'ab'.repeat(32);
const meta = (over = {}) => ({ keyVersion: 1, size: 4112, hash: HASH, ...over });
const receipt = (actor, childId, id = 'rec1') => ref(actor, A(`children/${childId}/secure/${id}`));
const secret = () => Bytes.fromUint8Array(new Uint8Array(32).fill(9));
const secureKey = (actor) => ref(actor, A('settings/secureKey'));

test('the child device records what it shipped, and both sides read the receipt', async () => {
  await allowed(setDoc(receipt(h.a.kid1, 'c1'), meta()));
  await allowedRead(getDoc(receipt(h.a.founder, 'c1')));
  await allowedRead(getDoc(receipt(h.a.parent2, 'c1')));
  await allowedRead(getDoc(receipt(h.a.kid1, 'c1')));
  await allowedRead(getDocs(collection(h.a.founder.db, A('children/c1/secure'))));
});

test('a receipt without a hash is rejected, and so is one that carries bytes', async () => {
  await refused(setDoc(receipt(h.a.kid1, 'c1', 'noHash'), { keyVersion: 1, size: 4112 }));
  await refused(setDoc(receipt(h.a.kid1, 'c1', 'asBytes'), { keyVersion: 1, size: 4112, hash: HASH, bytes: 'AAAA' }));
  await refused(setDoc(receipt(h.a.kid1, 'c1', 'hexless'), meta({ hash: 'a-B-c' })));
  await refused(setDoc(receipt(h.a.kid1, 'c1', 'badVersion'), meta({ keyVersion: 0 })));
  await refused(setDoc(receipt(h.a.kid1, 'c1', 'negativeSize'), meta({ size: -1 })));
  // the child's own receipt with the documented shape still goes through
  await allowed(setDoc(receipt(h.a.kid1, 'c1', 'fine'), meta()));
});

test('no other member of the family can write a receipt, and no outsider can touch one', async () => {
  // the three members of family A who are not the device of c1: the parents and the sibling device
  await refused(setDoc(receipt(h.a.founder, 'c1'), meta()));
  await refused(setDoc(receipt(h.a.parent2, 'c1'), meta()));
  await refused(setDoc(receipt(h.a.kid2, 'c1'), meta()));
  // including a member of another family, and nobody at all
  await refused(setDoc(receipt(h.a.parentB, 'c1'), meta()));
  await refused(setDoc(receipt(h.a.anon, 'c1'), meta()));
  // reads are closed to the same set
  await refused(getDoc(receipt(h.a.parentB, 'c1')));
  await refused(getDoc(receipt(h.a.anon, 'c1')));
  // the sibling device of c2 may write to its own receipts, not c1's
  await allowed(setDoc(receipt(h.a.kid2, 'c2'), meta()));
  await refused(getDoc(receipt(h.a.kid2, 'c1')));
});

test('settings/secureKey: written by a parent with the family, read by the devices, closed outside', async () => {
  const shape = { keyVersion: 1, createdAt: serverTimestamp() };
  const outsider = { secret: secret(), keyVersion: 1, createdAt: serverTimestamp() };

  // the second parent writes it first (in production it is written with the founding batch)
  await refused(setDoc(secureKey(h.a.kid1), { ...shape, secret: secret() }));
  await allowed(setDoc(secureKey(h.a.founder), { ...shape, secret: secret() }));

  // the family's own devices derive keys from it…
  await allowedRead(getDoc(secureKey(h.a.founder)));
  await allowedRead(getDoc(secureKey(h.a.parent2)));
  await allowedRead(getDoc(secureKey(h.a.kid1)));
  await allowedRead(getDoc(secureKey(h.a.kid2)));

  // …nobody else does, and nobody can alter it but a parent
  await refused(getDoc(secureKey(h.a.parentB)));
  await refused(getDoc(secureKey(h.a.anon)));
  await refused(setDoc(secureKey(h.a.anon), outsider));
  await refused(setDoc(secureKey(h.a.kid1), { ...shape, secret: secret() }));
  await refused(setDoc(secureKey(h.a.founder), { ...shape, secret: Bytes.fromUint8Array(new Uint8Array(16)) }));

  // rotation: a parent swaps secret and keyVersion together (and only those three fields)
  await allowed(setDoc(secureKey(h.a.founder), { keyVersion: 2, createdAt: serverTimestamp(), secret: Bytes.fromUint8Array(new Uint8Array(32).fill(7)) }));
  // a device may not overwrite the rotated key, and no fourth field ever rides along
  await refused(setDoc(secureKey(h.a.kid2), { keyVersion: 3, createdAt: serverTimestamp(), secret: secret() }));
  await refused(setDoc(secureKey(h.a.founder), { keyVersion: 3, createdAt: serverTimestamp(), secret: secret(), leak: 'data' }));
});

/** One rotation write, exactly as rotateFamilyKey sends it: the three fields, nothing else. */
const rotation = (keyVersion, fill = 7) => ({
  secret: Bytes.fromUint8Array(new Uint8Array(32).fill(fill)),
  keyVersion,
  createdAt: serverTimestamp(),
});

test('rotation: a parent of the family rotates the key, everyone else is refused', async () => {
  const current = { secret: Bytes.fromUint8Array(new Uint8Array(32).fill(9)), keyVersion: 1, createdAt: minutesAgo(30) };
  await h.arrange({ [A('settings/secureKey')]: current });

  // A perfectly shaped rotation by each non-parent of, or outsider to, family A: refused.
  await refused(setDoc(secureKey(h.a.kid1), rotation(2)));
  await refused(setDoc(secureKey(h.a.kid2), rotation(2)));
  await refused(setDoc(secureKey(h.a.parentB), rotation(2)));
  await refused(setDoc(secureKey(h.a.anon), rotation(2)));

  // All four refusals left the stored key exactly where it was.
  let stored = await h.peek(A('settings/secureKey'));
  assert.equal(stored.keyVersion, 1, 'no child or outsider moved the counter');
  assert.deepEqual(Array.from(stored.secret.toUint8Array()), new Array(32).fill(9), 'no child or outsider swapped the secret');

  // The rotation of a parent of THIS family goes through: version bumped, secret replaced.
  await allowed(setDoc(secureKey(h.a.founder), rotation(2)));
  stored = await h.peek(A('settings/secureKey'));
  assert.equal(stored.keyVersion, 2, 'the counter moved by exactly one');
  assert.deepEqual(Array.from(stored.secret.toUint8Array()), new Array(32).fill(7), 'the new secret was stored as bytes');

  // The second parent may rotate too...
  await allowed(setDoc(secureKey(h.a.parent2), rotation(3)));
  stored = await h.peek(A('settings/secureKey'));
  assert.equal(stored.keyVersion, 3);

  // ...the devices of this family still may not rotate back, however well formed the write.
  await refused(setDoc(secureKey(h.a.kid1), rotation(2)));
  await refused(setDoc(secureKey(h.a.kid2), rotation(4)));
  // and neither the version nor the secret may be moved on its own, nor a fourth field ride along
  await refused(setDoc(secureKey(h.a.founder), { keyVersion: 4, createdAt: serverTimestamp(), secret: Bytes.fromUint8Array(new Uint8Array(16)) }));
  await refused(setDoc(secureKey(h.a.founder), { ...rotation(4), leak: 'nope' }));
  // nobody outside the family can even read the rotated secret
  await refused(getDoc(secureKey(h.a.parentB)));
  await refused(getDoc(secureKey(h.a.anon)));

  stored = await h.peek(A('settings/secureKey'));
  assert.equal(stored.keyVersion, 3, 'every refused rotation left the counter alone');
});

test('the founding batch carries the envelope secret, and outsiders cannot touch it', async () => {
  // Exactly what createFamilyBatch sends: family + membership + pointer + secureKey in one batch,
  // with the founder not yet a member of anything (that is the rule branch a new family hits).
  await h.arrange({ [`users/${U.founder}`]: null });
  const fid = 'familyZzzzzzzzzzzzzzz1';
  const founder = h.a.founder;
  const batch = writeBatch(founder.db);
  batch.set(ref(founder, `families/${fid}`), { v: 2, owner: U.founder, name: 'Zed family', createdAt: serverTimestamp() });
  batch.set(ref(founder, `families/${fid}/members/${U.founder}`), {
    role: 'parent', childId: null, name: "Dad's iPhone", platform: 'ios',
    joinedAt: serverTimestamp(), addedBy: U.founder, code: null,
  });
  batch.set(ref(founder, `users/${U.founder}`), { familyId: fid, role: 'parent', updatedAt: serverTimestamp() });
  batch.set(ref(founder, `families/${fid}/settings/secureKey`), { secret: secret(), keyVersion: 1, createdAt: serverTimestamp() });
  await allowed(batch.commit());

  // the founder reads the key of the family they just founded…
  await allowedRead(getDoc(ref(founder, `families/${fid}/settings/secureKey`)));
  // …and nobody outside the new family does, even knowing its id
  await refused(getDoc(ref(h.a.parentB, `families/${fid}/settings/secureKey`)));
  await refused(setDoc(ref(h.a.anon, `families/${fid}/settings/secureKey`), { secret: secret(), keyVersion: 1, createdAt: serverTimestamp() }));
});