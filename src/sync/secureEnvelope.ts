/**
 * PN envelope v1: the encrypted blob format P3 ships call recordings, voice notes and
 * snapshots in. The ciphertext lives in Cloud Storage, its receipt (keyVersion, size, hash)
 * in families/{fid}/children/{cid}/secure/{id} — Firestore never sees the bytes.
 *
 * Wire layout (all little sections fixed, no length prefix needed):
 *
 *   offset 0      0x50 'P'          magic
 *   offset 1      0x4E 'N'          magic
 *   offset 2      0x04              format version (4)
 *   offset 3..14  12 random bytes   AES-GCM IV (96 bits — NIST SP 800-38D §8.2.1 minimum
 *                                   for the randomized IV construction; v3's 56 bits was
 *                                   below it and is obsolete)
 *   offset 15..   len - 15          AES-256-GCM ciphertext, 16-byte tag appended
 *                                   (WebCrypto's native "seal" layout)
 *
 * AAD is the first 8 bytes of SHA-256(key) — server-visible metadata of the key, so a
 * receiver that holds the wrong family key fails authentication instead of returning junk.
 *
 * Crypto: WebCrypto only (crypto.subtle: HKDF-SHA256, AES-256-GCM, SHA-256) behind the
 * `subtle()` helper below. Web and Node ship it. React Native (Hermes) does not, so the first
 * call below installs react-native-quick-crypto's native WebCrypto (and, as the randomness
 * backstop, react-native-get-random-values — both pinned in package.json). The two polyfills
 * are `require`d inside a runtime guard instead of imported at the top of the file: bundlers
 * push a top-level import into every build, while a guarded `require` is only ever *executed*
 * on a runtime that lacks WebCrypto, so web keeps its native implementation untouched.
 */

export const PN_MAGIC_0 = 0x50;
export const PN_MAGIC_1 = 0x4e;
export const PN_VERSION = 4;
/** NIST SP 800-38D randomized-IV minimum: 96 bits (12 bytes). */
export const PN_IV_BYTES = 12;
export const PN_TAG_BYTES = 16;
export const PN_HEADER_BYTES = 3 + PN_IV_BYTES; // 2 magic + 1 version + IV = 15
export const PN_MIN_BYTES = PN_HEADER_BYTES + PN_TAG_BYTES;

/** AES-256: every key in this module is exactly this long. */
export const KEY_BYTES = 32;

/** HKDF is per-family; the salt only binds an output to this format and version. */
const HKDF_SALT = new TextEncoder().encode('haven/pn-envelope/v1');

const encoder = new TextEncoder();

/**
 * True on a runtime with no WebCrypto at all — bare React Native (Hermes). Web and Node always
 * answer false, which is what keeps the polyfill below out of those builds entirely.
 */
function missingWebCrypto(): boolean {
  const subtle = globalThis.crypto?.subtle;
  return typeof subtle !== 'object' || subtle === null;
}

/**
 * React Native side: react-native-quick-crypto gives Hermes a real native WebCrypto
 * (HKDF-SHA256, AES-256-GCM, SHA-256 — everything `subtle()` below asks for), and
 * install() puts it on globalThis.crypto. react-native-get-random-values then backfills
 * crypto.getRandomValues on top of it (install() overwrites globalThis.crypto, so it is
 * loaded second). Both calls must run before anything in this module touches `crypto`.
 *
 * The `require`s are guarded by `missingWebCrypto()`: on web and in Node they are never
 * executed, so those runtimes keep the WebCrypto they already ship — no polyfill can shadow
 * it, and native-only modules are never initialised outside React Native.
 */
function installNativeWebCrypto(): void {
  // eslint-disable-next-line @typescript-eslint/no-require-imports
  const quickCrypto = require('react-native-quick-crypto') as typeof import('react-native-quick-crypto');
  quickCrypto.install();
  // eslint-disable-next-line @typescript-eslint/no-require-imports
  require('react-native-get-random-values');
}

if (missingWebCrypto()) installNativeWebCrypto();

function subtle(): SubtleCrypto {
  const webCrypto = globalThis.crypto;
  if (!webCrypto || typeof webCrypto.subtle !== 'object' || webCrypto.subtle === null) {
    // Only reachable if installNativeWebCrypto() failed (a Hermes build without the native
    // module linked): say which runtime, rather than dying on an undefined property.
    throw new Error(
      'PN envelope: crypto.subtle (WebCrypto) is not available in this runtime. ' +
        'Web builds and Node have it; on React Native react-native-quick-crypto must be ' +
        'installed and linked before encrypting.',
    );
  }
  return webCrypto.subtle;
}

/** CSPRNG bytes. installNativeWebCrypto() above is what makes this true on RN. */
export function randomBytes(length: number): Uint8Array {
  const out = new Uint8Array(length);
  const webCrypto = globalThis.crypto;
  if (!webCrypto || typeof webCrypto.getRandomValues !== 'function') {
    throw new Error('PN envelope: crypto.getRandomValues is missing (react-native-get-random-values not loaded?).');
  }
  webCrypto.getRandomValues(out);
  return out;
}

/** 32 random bytes for families/{fid}/settings/secureKey. Generated on the phone, never exported. */
export function newFamilySecret(): Uint8Array {
  return randomBytes(KEY_BYTES);
}

export async function sha256(data: Uint8Array): Promise<Uint8Array> {
  return new Uint8Array(await subtle().digest('SHA-256', asBufferSource(data)));
}

/** Lower-case hex digest of any bytes; used for the secure meta doc's `hash`. */
export async function sha256Hex(data: Uint8Array): Promise<string> {
  const digest = await sha256(data);
  let hex = '';
  for (const byte of digest) hex += byte.toString(16).padStart(2, '0');
  return hex;
}

/** AAD = first 8 bytes of SHA-256(key). Same eight bytes for encrypt and decrypt. */
async function envelopeAad(keyBytes: Uint8Array): Promise<Uint8Array> {
  return (await sha256(keyBytes)).subarray(0, 8);
}

/**
 * WebCrypto's BufferSource typing only accepts a Uint8Array backed by a plain ArrayBuffer,
 * while callers hand us Uint8Array typed against ArrayBufferLike. Ordinary views (everything
 * this module builds) pass straight through; anything else is copied, never shared.
 */
function asBufferSource(view: Uint8Array): Uint8Array<ArrayBuffer> {
  if (view.buffer instanceof ArrayBuffer) return view as Uint8Array<ArrayBuffer>;
  return new Uint8Array(view);
}

function checkKey(keyBytes: Uint8Array): void {
  if (keyBytes.length !== KEY_BYTES) {
    throw new Error(`PN envelope: AES-256 key must be ${KEY_BYTES} bytes, got ${keyBytes.length}`);
  }
}

/**
 * Per-family envelope key: HKDF-SHA256 over the 32-byte familySecret, one output per
 * keyVersion, so a rotated secret never reissues a key an older version was sealed with —
 * the receipt in Firestore says which keyVersion a blob belongs to (see rotateFamilyKey).
 */
export async function deriveFamilyKey(familySecret: Uint8Array, keyVersion = 1): Promise<Uint8Array> {
  if (familySecret.length !== KEY_BYTES) {
    throw new Error(`PN envelope: familySecret must be ${KEY_BYTES} bytes, got ${familySecret.length}`);
  }
  if (!Number.isInteger(keyVersion) || keyVersion < 1) {
    throw new Error(`PN envelope: keyVersion must be a positive integer, got ${keyVersion}`);
  }
  const material = await subtle().importKey('raw', asBufferSource(familySecret), 'HKDF', false, ['deriveBits']);
  const info = encoder.encode(`haven/pn-envelope/key/v${keyVersion}`);
  const bits = await subtle().deriveBits(
    { name: 'HKDF', hash: 'SHA-256', salt: HKDF_SALT, info },
    material,
    KEY_BYTES * 8,
  );
  return new Uint8Array(bits);
}

/** Seal plaintext into a PN envelope: header || AES-256-GCM(ciphertext || tag). */
export async function encrypt(keyBytes: Uint8Array, plaintext: Uint8Array): Promise<Uint8Array> {
  checkKey(keyBytes);
  const iv = randomBytes(PN_IV_BYTES);
  const aad = await envelopeAad(keyBytes);
  const key = await subtle().importKey('raw', asBufferSource(keyBytes), 'AES-GCM', false, ['encrypt']);
  const sealed = new Uint8Array(
    await subtle().encrypt(
      { name: 'AES-GCM', iv: asBufferSource(iv), additionalData: asBufferSource(aad), tagLength: PN_TAG_BYTES * 8 },
      key,
      asBufferSource(plaintext),
    ),
  );
  const out = new Uint8Array(PN_HEADER_BYTES + sealed.length);
  out[0] = PN_MAGIC_0;
  out[1] = PN_MAGIC_1;
  out[2] = PN_VERSION;
  out.set(iv, 3); // after 2 magic bytes + version byte
  out.set(sealed, PN_HEADER_BYTES);
  return out;
}

/** Open a PN envelope. Throws when magic/version/length are wrong or authentication fails. */
export async function decrypt(keyBytes: Uint8Array, envelope: Uint8Array): Promise<Uint8Array> {
  checkKey(keyBytes);
  if (envelope.length < PN_MIN_BYTES) {
    throw new Error(`PN envelope: too short (${envelope.length} bytes, need at least ${PN_MIN_BYTES})`);
  }
  if (envelope[0] !== PN_MAGIC_0 || envelope[1] !== PN_MAGIC_1) {
    throw new Error('PN envelope: bad magic (not a PN envelope)');
  }
  if (envelope[2] !== PN_VERSION) {
    throw new Error(`PN envelope: unsupported version ${envelope[2]} (this build speaks v${PN_VERSION})`);
  }
  const iv = asBufferSource(envelope.subarray(3, 3 + PN_IV_BYTES));
  const aad = await envelopeAad(keyBytes);
  const key = await subtle().importKey('raw', asBufferSource(keyBytes), 'AES-GCM', false, ['decrypt']);
  try {
    const opened = await subtle().decrypt(
      { name: 'AES-GCM', iv: asBufferSource(iv), additionalData: asBufferSource(aad), tagLength: PN_TAG_BYTES * 8 },
      key,
      asBufferSource(envelope.subarray(PN_HEADER_BYTES)),
    );
    return new Uint8Array(opened);
  } catch {
    // Wrong family key, a flipped ciphertext bit, or a truncated file: never return junk.
    throw new Error('PN envelope: authentication failed (wrong key or damaged ciphertext).');
  }
}

/** The receipt stash of the rotation: what families/{fid}/settings/secureKey holds after it. */
export const secureKeyDocPath = (familyId: string) => `families/${familyId}/settings/secureKey`;

/** firestore.rules caps keyVersion at 1000, so the last rotation a family can make is 1000. */
export const MAX_KEY_VERSION = 1000;

export interface RotatedFamilyKey {
  /** The new 32-byte family secret — what families/{fid}/settings/secureKey holds now. */
  secret: Uint8Array;
  /** The stored keyVersion after the bump: new envelopes are sealed under this. */
  keyVersion: number;
  /** What the counter was before this rotation. */
  previousKeyVersion: number;
  /** deriveFamilyKey(secret, keyVersion) — seal new blobs with this. */
  key: Uint8Array;
}

/**
 * Key rotation (P3 phase 2): mint a fresh 32-byte family secret and write it to
 * families/{fid}/settings/secureKey together with keyVersion + 1 and a fresh createdAt.
 * The read-validate-write runs inside runTransaction, so two parents rotating concurrently
 * can never both claim the same version: the loser's transaction replays against the
 * already-bumped version (or trips the MAX guard). Parent-only per firestore.rules.
 *
 * Honest caveat (the code is the truth — the old rules comment claiming old envelopes stay
 * decryptable was wrong): the Firestore document keeps ONE secret, so envelopes already
 * sealed under the previous version cannot be opened after a rotation. Re-sealing the stored
 * .bin files under the new key is a separate migration step; until it exists, rotate only
 * when nothing old still matters.
 *
 * Firestore and the SDK are imported lazily: this module is also loaded by plain Node
 * (tests/envelope) and by the web bundle, neither of which has React Native's module graph.
 */
export async function rotateFamilyKey(familyId: string): Promise<RotatedFamilyKey> {
  if (!familyId) throw new Error('rotateFamilyKey: familyId is required.');
  const [{ db }, { Bytes, doc, runTransaction, serverTimestamp }] = await Promise.all([
    import('./remote'),
    import('firebase/firestore'),
  ]);

  const target = doc(db(), secureKeyDocPath(familyId));

  // Transaction = compare-and-set on keyVersion: the winner publishes prev+1, a concurrent
  // second rotation replays against the already-bumped document (and increments again, or
  // trips the MAX guard) — never two different secrets under one version.
  const rotated = await runTransaction(db(), async tx => {
    const snap = await tx.get(target);
    const stored = snap.exists() ? snap.data() : undefined;
    const previousKeyVersion = stored?.keyVersion;
    if (typeof previousKeyVersion !== 'number' || !Number.isInteger(previousKeyVersion) || previousKeyVersion < 1) {
      throw new Error(`rotateFamilyKey: family ${familyId} has no usable envelope key yet (create the family on a parent's phone first).`);
    }
    if (previousKeyVersion >= MAX_KEY_VERSION) {
      throw new Error(`rotateFamilyKey: keyVersion is already at the ${MAX_KEY_VERSION} the rules allow.`);
    }
    const secret = newFamilySecret();
    const keyVersion = previousKeyVersion + 1;
    tx.set(target, {
      secret: Bytes.fromUint8Array(secret),
      keyVersion,
      createdAt: serverTimestamp(), // the rules compare createdAt with the server's own request time
    });
    return { secret, keyVersion, previousKeyVersion };
  });

  return { ...rotated, key: await deriveFamilyKey(rotated.secret, rotated.keyVersion) };
}