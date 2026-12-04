import 'react-native-get-random-values';

/**
 * PN envelope v1: the encrypted blob format P3 ships call recordings, voice notes and
 * snapshots in. The ciphertext lives in Cloud Storage, its receipt (keyVersion, size, hash)
 * in families/{fid}/children/{cid}/secure/{id} — Firestore never sees the bytes.
 *
 * Wire layout (all little sections fixed, no length prefix needed):
 *
 *   offset 0      0x50 'P'          magic
 *   offset 1      0x4E 'N'          magic
 *   offset 2      0x03              format version (3)
 *   offset 3..9   7 random bytes    AES-GCM IV
 *   offset 10..   len - 10          AES-256-GCM ciphertext, 16-byte tag appended
 *                                   (WebCrypto's native "seal" layout)
 *
 * AAD is the first 8 bytes of SHA-256(key) — server-visible metadata of the key, so a
 * receiver that holds the wrong family key fails authentication instead of returning junk.
 *
 * Crypto: WebCrypto only (crypto.subtle: HKDF-SHA256, AES-256-GCM, SHA-256). No crypto
 * package is added to package.json. Global randomness comes from
 * react-native-get-random-values, pinned in package.json and imported above (React Native
 * has no global crypto.getRandomValues by itself).
 *
 * Runtime note: web and Node always have crypto.subtle. On bare React Native (Hermes) a
 * subtle polyfill is still required — see `subtle()` below, which says so instead of
 * failing with an undefined-property error.
 */

export const PN_MAGIC_0 = 0x50;
export const PN_MAGIC_1 = 0x4e;
export const PN_VERSION = 3;
/** The v1 spec fixed the nonce at 7 random bytes (WebCrypto's usual 12 is not used here). */
export const PN_IV_BYTES = 7;
export const PN_TAG_BYTES = 16;
export const PN_HEADER_BYTES = 3 + PN_IV_BYTES; // 2 magic + 1 version + IV = 10
export const PN_MIN_BYTES = PN_HEADER_BYTES + PN_TAG_BYTES;

/** AES-256: every key in this module is exactly this long. */
export const KEY_BYTES = 32;

/** HKDF is per-family; the salt only binds an output to this format and version. */
const HKDF_SALT = new TextEncoder().encode('haven/pn-envelope/v1');

const encoder = new TextEncoder();

function subtle(): SubtleCrypto {
  const webCrypto = globalThis.crypto;
  if (!webCrypto || typeof webCrypto.subtle !== 'object' || webCrypto.subtle === null) {
    throw new Error(
      'PN envelope: crypto.subtle (WebCrypto) is not available in this runtime. ' +
        'Web builds and Node have it; on React Native a WebCrypto polyfill must be installed ' +
        'before encrypting (P3 follow-up).',
    );
  }
  return webCrypto.subtle;
}

/** CSPRNG bytes. The import at the top of this file is what makes this true on RN. */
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
 * keyVersion so rotating the secret (TODO below) leaves old envelopes decryptable.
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

/**
 * TODO(P3): key rotation. When it lands: mint a new familySecret, re-seal every existing
 * .bin under deriveFamilyKey(newSecret, keyVersion + 1), then write the settings/secureKey
 * doc with the bumped version (rules allow a parent to swap secret+keyVersion together).
 * Until then no caller may rotate: this stub fails loudly rather than losing access to data.
 */
export async function rotateFamilyKey(familyId: string): Promise<never> {
  void familyId;
  throw new Error('TODO(P3): family key rotation is not implemented yet.');
}