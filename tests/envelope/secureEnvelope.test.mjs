// P3: the PN envelope itself (src/sync/secureEnvelope.ts), as plain Node runs it.
//
// No Firebase, no emulator, no React Native: web and Node ship WebCrypto, so the module's
// native polyfills (react-native-quick-crypto, react-native-get-random-values) are never
// loaded here — which is exactly the point of guarding them. Run it with
//
//   npm run test:envelope      (node --import ./tests/sync/register.mjs --test tests/envelope/*.test.mjs)
//
// The register hook from tests/sync is what lets plain node import the TypeScript under src/
// without a build step: it resolves the extensionless imports and tells node to strip the types.
//
// What is asserted: a seal opens again byte for byte, and every way an envelope can be damaged
// or opened with the wrong material is refused loudly instead of returning junk.

import assert from 'node:assert/strict';
import { test } from 'node:test';

import {
  KEY_BYTES,
  PN_HEADER_BYTES,
  PN_MAGIC_0,
  PN_MAGIC_1,
  PN_MIN_BYTES,
  PN_VERSION,
  decrypt,
  deriveFamilyKey,
  encrypt,
  newFamilySecret,
  sha256Hex,
} from '../../src/sync/secureEnvelope';

const bytes = (length, fill) => Uint8Array.from({ length }, (_, i) => (fill + i) & 0xff);

const keyOf = (version = 1) => deriveFamilyKey(newFamilySecret(), version);

test('encrypt then decrypt returns the original plaintext, byte for byte', async () => {
  const key = await keyOf();
  const plaintext = bytes(4096, 7);

  const envelope = await encrypt(key, plaintext);

  assert.ok(envelope instanceof Uint8Array);
  assert.equal(envelope[0], PN_MAGIC_0, 'magic byte 0');
  assert.equal(envelope[1], PN_MAGIC_1, 'magic byte 1');
  assert.equal(envelope[2], PN_VERSION, 'format version byte');
  assert.equal(envelope.length, PN_HEADER_BYTES + plaintext.length + 16, 'header + ciphertext + 16-byte tag');
  assert.ok(envelope.length >= PN_MIN_BYTES);
  assert.notDeepEqual(envelope.subarray(PN_HEADER_BYTES), plaintext, 'the plaintext is not stored in the clear');

  const opened = await decrypt(key, envelope);
  assert.ok(opened instanceof Uint8Array);
  assert.deepEqual(Array.from(opened), Array.from(plaintext));
});

test('two seals of the same plaintext use a fresh IV and never match', async () => {
  const key = await keyOf();
  const plaintext = bytes(64, 3);

  const first = await encrypt(key, plaintext);
  const second = await encrypt(key, plaintext);

  assert.notDeepEqual(Array.from(first), Array.from(second), 'the IV must never repeat');
  // ...and both still open.
  assert.deepEqual(Array.from(await decrypt(key, first)), Array.from(plaintext));
  assert.deepEqual(Array.from(await decrypt(key, second)), Array.from(plaintext));
});

test('a flipped ciphertext or tag byte is rejected, never decrypted to junk', async () => {
  const key = await keyOf();
  const plaintext = bytes(512, 11);
  const envelope = await encrypt(key, plaintext);

  // One bit inside the ciphertext, one inside the GCM tag.
  for (const at of [PN_HEADER_BYTES + 3, envelope.length - 1]) {
    const damaged = Uint8Array.from(envelope);
    damaged[at] ^= 0x01;
    await assert.rejects(decrypt(key, damaged), /authentication failed/, `byte ${at}`);
  }
});

test('a truncated or malformed envelope is refused before any decryption', async () => {
  const key = await keyOf();
  const envelope = await encrypt(key, bytes(100, 5));

  await assert.rejects(decrypt(key, envelope.subarray(0, PN_MIN_BYTES - 1)), /too short/);

  const wrongMagic = Uint8Array.from(envelope);
  wrongMagic[0] = 0x00;
  await assert.rejects(decrypt(key, wrongMagic), /bad magic/);

  const wrongVersion = Uint8Array.from(envelope);
  wrongVersion[2] = PN_VERSION + 1;
  await assert.rejects(decrypt(key, wrongVersion), /unsupported version/);
});

test('the wrong family key cannot open an envelope', async () => {
  const plaintext = bytes(256, 42);
  const sealed = await encrypt(await keyOf(), plaintext);

  await assert.rejects(decrypt(await keyOf(), sealed), /authentication failed/, 'another family secret');
  // Same secret, a different keyVersion: a different HKDF output, a different AAD.
  const secret = newFamilySecret();
  const sealedV1 = await encrypt(await deriveFamilyKey(secret, 1), plaintext);
  await assert.rejects(decrypt(await deriveFamilyKey(secret, 2), sealedV1), /authentication failed/, 'another keyVersion');
});

test('keys and secrets are exactly 32 bytes, and the digest is lower-case hex', async () => {
  assert.equal(newFamilySecret().length, KEY_BYTES);

  const secret = newFamilySecret();
  await assert.rejects(deriveFamilyKey(secret, 0), /keyVersion/);
  await assert.rejects(deriveFamilyKey(bytes(KEY_BYTES - 1, 1), 1), /familySecret must be 32 bytes/);
  await assert.rejects(encrypt(bytes(KEY_BYTES - 1, 1), bytes(8, 0)), /AES-256 key must be 32 bytes/);

  const hex = await sha256Hex(bytes(3, 9));
  assert.match(hex, /^[0-9a-f]{64}$/);
  assert.equal((await sha256Hex(bytes(3, 9))), hex, 'the digest is stable');
});