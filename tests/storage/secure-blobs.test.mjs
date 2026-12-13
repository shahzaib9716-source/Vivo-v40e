// P3: storage.rules — the bucket half of the encrypted pipeline.
//
// Firestore holds only the receipt ({ keyVersion, size, hash }); the sealed bytes live at
// families/{fid}/children/{cid}/secure/{id}.bin in Cloud Storage, written by
// src/sync/secureUpload.ts. These tests run the real storage.rules file in the Storage
// emulator — with the Firestore emulator beside it, because the rules consult Firestore for
// family membership (that is the point: an object's NAME grants nothing, the caller's member
// record does).
//
// Run both emulators under one project (firebase.json carries the rules files):
//
//   npm run test:storage:emu
//     = npx firebase-tools emulators:exec --only firestore,storage --project demo-haven \
//         'npm run test:storage'
//
// Role fixture, written through the rules-DISABLED Firestore context (admin-like seeding):
//   mom     member of fam1, role parent
//   kiddev  member of fam1, role child, childId kid1   ← the enrolled child device
//   sib     member of fam1, role child, childId kid2   ← a sibling: kid1's blobs are not theirs
//   gone    member of fam1, role child, childId kid3 whose profile is retired
//   mallory member of fam9                             ← another family entirely
//   ghost   nobody signed in

import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { after, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { assertFails, assertSucceeds, initializeTestEnvironment } from '@firebase/rules-unit-testing';

const STORAGE_RULES = fileURLToPath(new URL('../../storage.rules', import.meta.url));
const PROJECT_ROOT = fileURLToPath(new URL('../..', import.meta.url));
const PROJECT_ID = 'demo-haven';
const MB = 1024 * 1024;

/** The emulator ports live in firebase.json (firestore on 8085 here) — never guess them. */
function emulatorPorts() {
  const cfg = JSON.parse(readFileSync(new URL('../../firebase.json', import.meta.url), 'utf8'));
  return {
    firestore: cfg.emulators.firestore.port,
    storage: cfg.emulators.storage?.port ?? 9199,
  };
}

const PATH_OK = 'families/fam1/children/kid1/secure/rec1.bin';
const OTHER_FAMILY = 'families/fam9/children/kid9/secure/other.bin';
const OCTET = 'application/octet-stream';
const body = (bytes) => new Uint8Array(bytes);

let env;
let mom; // parent of fam1
let kiddev; // the device enrolled as kid1
let sib; // sibling device (childId kid2)
let gone; // child of a retired profile (kid3)
let mallory; // member of another family
let ghost; // nobody signed in

async function seed() {
  // Admin-like writes through a rules-disabled context: the fixture below stands in for what
  // the parent app legitimately writes to Firestore during enrolment.
  await env.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    const family = db.collection('families').doc('fam1');
    await family.collection('members').doc('mom').set({ role: 'parent' });
    await family.collection('members').doc('kiddev').set({ role: 'child', childId: 'kid1' });
    await family.collection('members').doc('sib').set({ role: 'child', childId: 'kid2' });
    await family.collection('members').doc('gone').set({ role: 'child', childId: 'kid3' });
    await family.collection('children').doc('kid1').set({ name: 'Kid One' });
    await family.collection('children').doc('kid2').set({ name: 'Kid Two' });
    await family.collection('children').doc('kid3').set({ name: 'Retired', retired: true });
    const other = db.collection('families').doc('fam9');
    await other.collection('members').doc('mallory').set({ role: 'parent' });
    await other.collection('children').doc('kid9').set({ name: 'Elsewhere' });
  });
}

before(async () => {
  const ports = emulatorPorts();
  const host = '127.0.0.1';
  env = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: { host, port: Number(process.env.FIRESTORE_EMULATOR_HOST?.split(':').pop() ?? ports.firestore) },
    storage: {
      host,
      port: Number(process.env.FIREBASE_STORAGE_EMULATOR_HOST?.split(':').pop() ?? ports.storage),
      rules: readFileSync(STORAGE_RULES, 'utf8'),
    },
  });
  await seed();
  const password = { firebase: { sign_in_provider: 'password', identities: {} } };
  const ctx = (uid) => env.authenticatedContext(uid, password);
  mom = ctx('mom');
  kiddev = ctx('kiddev');
  sib = ctx('sib');
  gone = ctx('gone');
  mallory = ctx('mallory');
  ghost = env.unauthenticatedContext();
});

after(() => env.cleanup());
// NOTE: no per-test clearStorage — the Storage emulator's clear interplays badly with the
// cross-service Firestore lookups between tests (writes after a clear evaluate unauthorized).
// Tests instead use unique object ids so create-once never collides.
let uidCounter = 0;
const freshPath = () => `families/fam1/children/kid1/secure/t${++uidCounter}.bin`;

const put = (actor, path, bytes, contentType = OCTET) => actor.storage().ref(path).put(body(bytes), { contentType });
const meta = (actor, path) => actor.storage().ref(path).getMetadata();
const del = (actor, path) => actor.storage().ref(path).delete();

// DEBUG: step-labelled wrappers
const dbg = (label, promise, wantOk) => promise.then(
  (r) => { console.error(`${wantOk === false ? 'ok(refused)' : 'OK '} ${label}`); return r; },
  (e) => { console.error(`${wantOk === false ? 'OK  refused' : 'FAIL'} ${label}`, e.code || e.message); if (wantOk !== false) throw e; },
);

test('the enrolled child uploads a sealed envelope and reads its metadata back', async () => {
  const target = kiddev.storage().ref(PATH_OK);
  await assertSucceeds(target.put(body(1024), { contentType: OCTET }));

  const stored = await assertSucceeds(meta(kiddev, PATH_OK));
  assert.equal(stored.contentType, OCTET, 'the uploaded media type is what is stored');
  assert.equal(stored.size, 1024);
});

test('membership, not the object name, admits', async () => {
  const p = freshPath();
  await assertSucceeds(put(kiddev, p, 64));
  await assertSucceeds(meta(mom, p), 'the parent holds the key and may fetch the bytes');
});

test('a foreign family path is refused even for a legit member', async () => {
  await assertFails(meta(mom, OTHER_FAMILY));
  await assertFails(put(kiddev, OTHER_FAMILY, 64));
});

test('a sibling, a retired profile and a stranger are all refused', async () => {
  const p = freshPath();
  const retiredOwn = 'families/fam1/children/kid3/secure/retired-device-1.bin'; // gone's OWN child
  await assertSucceeds(put(kiddev, p, 64));

  await assertFails(meta(sib, p), 'a sibling is not the assigned child');
  await assertFails(put(sib, freshPath(), 64), 'denied create on a FRESH name: authz, not overwrite masking');
  await assertFails(del(sib, p));

  await assertFails(meta(gone, retiredOwn), 'retired profile: no access even to its own child path');
  await assertFails(put(gone, retiredOwn, 64));
  await assertFails(meta(gone, p), 'retired profile: no access to siblings either');

  await assertFails(meta(mallory, p), 'another family: no');
  await assertFails(put(mallory, freshPath(), 64));
  await assertFails(del(mallory, p));
});

test('a parent cannot create a blob for a retired child, but may still delete', async () => {
  const retiredOwn = 'families/fam1/children/kid3/secure/bootstrap-1.bin';
  await assertFails(put(mom, retiredOwn, 64), 'retired profile: even the parent cannot create here');
  await assertFails(put(mom, `families/fam1/children/nosuch/secure/x-${uidCounter++}.bin`, 64), 'missing profile: no');
  // cleanup rights survive retirement: retire kid2, then its parent still deletes its blob
  const sibBlob = 'families/fam1/children/kid2/secure/kept-1.bin';
  await assertSucceeds(put(sib, sibBlob, 32)); // while kid2 is active
  await env.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection('families').doc('fam1').collection('children').doc('kid2').update({ retired: true });
  });
  await assertSucceeds(del(mom, sibBlob), 'parent delete survives retirement');
});

test('nobody anonymous touches the bucket, read or write', async () => {
  const p = freshPath();
  await assertSucceeds(put(kiddev, p, 64));
  await assertFails(put(ghost, freshPath(), 64), 'anonymous CREATE denied on a fresh name (no overwrite masking)');
  await assertFails(meta(ghost, p));
  await assertFails(del(ghost, p));
});

test('only the secure path accepts a write: every other branch is closed', async () => {
  await assertFails(put(kiddev, 'families/fam1/children/kid1/other/rec1.bin', 64));
  await assertFails(put(kiddev, 'families/fam1/children/kid1/live/status', 64));
  await assertFails(put(kiddev, 'families/fam1/secure/rec1.bin', 64));
  await assertFails(put(kiddev, 'families/fam1/children/secure/rec1.bin', 64));
  await assertFails(put(kiddev, 'void/rec1.bin', 64));
  await assertFails(put(kiddev, 'families/fam1/children/kid1/secure/deep/nested.bin', 64),
    'one object, one id: nested directories are refused');
  // And other families stay writable by their OWN members (fam9 is mallory's):
  await assertSucceeds(put(mallory, OTHER_FAMILY, 64));
});

test('the object name must be one envelope-shaped file: {id}.bin, sane characters', async () => {
  const base = 'families/fam1/children/kid1/secure/';
  await assertFails(put(kiddev, `${base}${'x'.repeat(101)}.bin`, 64), 'over-long id');
  await assertFails(put(kiddev, `${base}not-bin.txt`, 64));
  await assertFails(put(kiddev, `${base}no-extension`, 64));
  await assertFails(put(kiddev, `${base}spaces are not ids.bin`, 64));
  await assertSucceeds(put(kiddev, `${base}Ab-_9-recipient-id2-${uidCounter++}.bin`, 64), 'ordinary ids pass');
});

test('a write must look like an envelope: bounded size, octet-stream bytes', async () => {
  const base = 'families/fam1/children/kid1/secure/';
  // exactly at the limit: accepted
  await assertSucceeds(put(kiddev, freshPath(), 5 * MB));
  // one byte over: refused
  await assertFails(put(kiddev, `${base}too-big-${uidCounter++}.bin`, 5 * MB + 1));
  // the wrong media type: the bucket holds sealed bytes, never something a browser renders
  await assertFails(put(kiddev, `${base}page-${uidCounter++}.bin`, 512, 'text/html'));
  await assertFails(put(kiddev, `${base}note-${uidCounter++}.bin`, 512, 'text/plain'));
  await assertFails(put(kiddev, `${base}pic-${uidCounter++}.bin`, 512, 'image/png'));
});

test('no overwrites and no list: create-once, then only the receipt in Firestore knows it', async () => {
  const p = freshPath();
  await assertSucceeds(put(kiddev, p, 64));
  // Replacing the object (same path, any shape) is refused: an envelope is written once.
  await assertFails(put(kiddev, p, 128));
  await assertFails(put(mom, p, 128), 'even the parent cannot replace a blob');
  // Listing the folder is denied to everyone — knowing the prefix buys nothing.
  await assertFails(kiddev.storage().ref('families/fam1/children/kid1/secure').listAll());
  await assertFails(mom.storage().ref('families/fam1/children/kid1/secure').listAll());
});

test('only a parent deletes; the enrolled child never destroys evidence', async () => {
  const p = freshPath();
  await assertSucceeds(put(kiddev, p, 64));

  await assertFails(del(kiddev, p));
  await assertFails(del(sib, p));
  await assertFails(del(ghost, p));
  await assertSucceeds(del(mom, p), 'retirement cleanup needs the parent delete');
  await assert.rejects(meta(mom, p), 'and it really is gone (any error: gone is gone)');
});
