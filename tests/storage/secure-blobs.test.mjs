// P3: storage.rules — the bucket half of the encrypted pipeline.
//
// Firestore holds only the receipt ({ keyVersion, size, hash }); the sealed bytes live at
// families/{fid}/children/{cid}/secure/{id}.bin in Cloud Storage, written by
// src/sync/secureUpload.ts. These tests run the real storage.rules file in the Storage
// emulator and check what the rules promise: the path is closed to everything else, only a
// signed in account can touch it, a write has the shape of an envelope (≤ 5 MB,
// application/octet-stream), and nothing ever deletes.
//
// The emulator must be listening first (firebase.json carries the rules file, so
// emulators:exec picks both up):
//
//   npm run test:storage:emu
//     = npx firebase-tools emulators:exec --only storage --project demo-haven 'npm run test:storage'
//
// or, with a storage emulator already on FIREBASE_STORAGE_EMULATOR_HOST (default 127.0.0.1:9199):
//
//   npm run test:storage

import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { after, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { assertFails, assertSucceeds, initializeTestEnvironment } from '@firebase/rules-unit-testing';

const RULES_PATH = fileURLToPath(new URL('../../storage.rules', import.meta.url));
const PROJECT_ID = 'demo-haven-storage';
const MB = 1024 * 1024;

function emulatorAddress() {
  const raw = process.env.FIREBASE_STORAGE_EMULATOR_HOST || '127.0.0.1:9199';
  const cut = raw.lastIndexOf(':');
  const host = raw.slice(0, cut);
  const port = Number(raw.slice(cut + 1));
  assert.ok(['127.0.0.1', 'localhost', '[::1]', '::1'].includes(host), `FIREBASE_STORAGE_EMULATOR_HOST must point at this machine, got "${raw}"`);
  assert.ok(Number.isInteger(port) && port > 0, `bad port in "${raw}"`);
  return { host, port };
}

const PATH_OK = 'families/fam1/children/kid1/secure/rec1.bin';
const OCTET = 'application/octet-stream';
const body = (bytes) => new Uint8Array(bytes);

let env;
let alice; // a signed in account
let outsider; // another signed in account — the object's name, not the account, decides
let ghost; // nobody signed in

before(async () => {
  env = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    storage: { ...emulatorAddress(), rules: readFileSync(RULES_PATH, 'utf8') },
  });
  const password = { firebase: { sign_in_provider: 'password', identities: {} } };
  alice = env.authenticatedContext('alice', password);
  outsider = env.authenticatedContext('mallory', password);
  ghost = env.unauthenticatedContext();
});

after(() => env.cleanup());
beforeEach(() => env.clearStorage());

const put = (actor, path, bytes, contentType = OCTET) => actor.storage().ref(path).put(body(bytes), { contentType });
const meta = (actor, path) => actor.storage().ref(path).getMetadata();

test('a signed in account uploads a sealed envelope and reads its metadata back', async () => {
  const target = alice.storage().ref(PATH_OK);
  await assertSucceeds(target.put(body(1024), { contentType: OCTET }));

  const stored = await assertSucceeds(target.getMetadata());
  assert.equal(stored.contentType, OCTET, 'the uploaded media type is what is stored');
  assert.equal(stored.size, 1024);
});

test('nobody anonymous touches the bucket, read or write', async () => {
  await assertSucceeds(put(alice, PATH_OK, 64));
  await assertFails(put(ghost, PATH_OK, 64));
  await assertFails(meta(ghost, PATH_OK));
  await assertFails(ghost.storage().ref(PATH_OK).delete());
});

test('only the secure path accepts a write: every other branch is closed', async () => {
  await assertFails(put(alice, 'families/fam1/children/kid1/other/rec1.bin', 64));
  await assertFails(put(alice, 'families/fam1/children/kid1/live/status', 64));
  await assertFails(put(alice, 'families/fam1/secure/rec1.bin', 64));
  await assertFails(put(alice, 'families/fam1/children/secure/rec1.bin', 64));
  await assertFails(put(alice, 'void/rec1.bin', 64));
  await assertSucceeds(put(alice, 'families/fam1/children/kid1/secure/deep/nested.bin', 64), 'the whole directory is one object namespace');
  // the mirror: the path shape is what is checked, so it holds for any family/child ids —
  // Firestore membership cannot be seen from storage.rules (see the comment in that file)
  await assertSucceeds(put(outsider, 'families/fam9/children/kid9/secure/other.bin', 64));
});

test('a write must look like an envelope: bounded size, octet-stream bytes', async () => {
  // exactly at the limit: accepted
  await assertSucceeds(put(alice, PATH_OK, 5 * MB));
  // one byte over: refused
  await assertFails(put(alice, 'families/fam1/children/kid1/secure/tooBig.bin', 5 * MB + 1));
  // the wrong media type: the bucket holds sealed bytes, never something a browser renders
  await assertFails(put(alice, 'families/fam1/children/kid1/secure/page.bin', 512, 'text/html'));
  await assertFails(put(alice, 'families/fam1/children/kid1/secure/note.bin', 512, 'text/plain'));
  await assertFails(put(alice, 'families/fam1/children/kid1/secure/pic.bin', 512, 'image/png'));
});

test('nothing deletes, and an over-large overwrite is refused too', async () => {
  await assertSucceeds(put(alice, PATH_OK, 64));

  await assertFails(alice.storage().ref(PATH_OK).delete());
  await assertFails(outsider.storage().ref(PATH_OK).delete());
  await assertFails(ghost.storage().ref(PATH_OK).delete());

  // replacing the object is a write of the same shape...
  await assertSucceeds(put(alice, PATH_OK, 128));
  // ...so a bigger, wrong-shaped replacement is not
  await assertFails(put(alice, PATH_OK, 5 * MB + 1));
  await assertFails(put(alice, PATH_OK, 64, 'text/html'));
});