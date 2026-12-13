import { Bytes, collection, doc, getDocFromServer, setDoc } from 'firebase/firestore';
import { getStorage, ref as storageRef, uploadBytes } from 'firebase/storage';

import { FIREBASE_CONFIG } from './config';
import { firebaseApp } from './firebase';
import { deriveFamilyKey, encrypt, sha256Hex } from './secureEnvelope';
import { db } from './remote';

/**
 * P3 upload half of the encrypted pipeline: what the child device sends out (a call
 * recording, a voice note, a snapshot) is sealed with the family's PN envelope, the
 * ciphertext goes to Cloud Storage, and Firestore only ever stores the receipt.
 *
 *   families/{fid}/children/{cid}/secure/{id}.bin   the sealed envelope (Cloud Storage)
 *   families/{fid}/children/{cid}/secure/{id}       { keyVersion, size, hash } — nothing else
 *
 * The rules for the receipt are in firestore.rules (`match /secure/{docId}`): read by the
 * parent and the child, written by the child only, and "bytes" can never appear there.
 */

/** What a blob can be. Kept in the envelope's Storage custom metadata, not in Firestore. */
export const SECURE_KINDS = ['call', 'voice', 'snapshot'] as const;
export type SecureKind = (typeof SECURE_KINDS)[number];

const secureDir = (familyId: string, childId: string) => `families/${familyId}/children/${childId}/secure`;

/** The receipt's collection path (its documents are auto-ids). */
export const secureMetaPath = (familyId: string, childId: string) => secureDir(familyId, childId);

/** Where the sealed bytes must end up — also the value this module returns. */
export const secureBinPath = (familyId: string, childId: string, id: string) => `${secureDir(familyId, childId)}/${id}.bin`;

const secureKeyDocPath = (familyId: string) => `families/${familyId}/settings/secureKey`;

/**
 * Standard base64 → bytes, with no dependency (RN has no reliable global atob).
 * Rejects anything outside the alphabet rather than silently mangling it.
 */
export function base64ToBytes(value: string): Uint8Array {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  const clean = value.replace(/\s+/g, '').replace(/=+$/, '');
  const out = new Uint8Array(Math.floor((clean.length * 3) / 4));
  let buffer = 0;
  let bits = 0;
  let next = 0;
  for (const char of clean) {
    const sextet = alphabet.indexOf(char);
    if (sextet < 0) throw new Error('base64: character outside the alphabet');
    buffer = (buffer << 6) | sextet;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      out[next++] = (buffer >>> bits) & 0xff;
    }
    buffer &= (1 << bits) - 1; // keep what has not been consumed: the buffer never grows past 13 bits
  }
  return out.subarray(0, next);
}

/** Bytes coming back from Firestore, whichever shape the SDK gives them. */
function asBytes(value: unknown): Uint8Array {
  if (value instanceof Uint8Array) return value;
  if (value instanceof Bytes) return value.toUint8Array();
  throw new Error('secureKey: "secret" is not a bytes value.');
}

/**
 * The family's envelope key for one keyVersion: reads
 * families/{fid}/settings/secureKey (written once at family creation) and runs HKDF
 * over it. Members only — the rules refuse everyone else, and the child device needs
 * this to seal and the parent's phone needs it to open.
 */
export async function readFamilyKey(familyId: string): Promise<{ key: Uint8Array; keyVersion: number }> {
  const snap = await getDocFromServer(doc(db(), secureKeyDocPath(familyId)));
  if (!snap.exists()) throw new Error(`secureKey: family ${familyId} has no envelope key yet (create the family on a parent's phone).`);
  const keyVersion = snap.get('keyVersion');
  if (typeof keyVersion !== 'number' || !Number.isInteger(keyVersion)) {
    throw new Error('secureKey: "keyVersion" is missing or not an integer.');
  }
  const secret = asBytes(snap.get('secret'));
  return { key: await deriveFamilyKey(secret, keyVersion), keyVersion };
}

/**
 * Seal `blobBase64`, put the ciphertext at the family's Storage path, then write the
 * three-field receipt. Returns the Storage path hint (families/.../secure/{id}.bin).
 *
 * The receipt is written last: `size` and `hash` must describe bytes the server already
 * holds, so a half-finished upload never looks complete.
 */
export async function encryptThenUpload(
  familyId: string,
  childId: string,
  uid: string,
  blobBase64: string,
  kind: SecureKind,
): Promise<string> {
  if (!SECURE_KINDS.includes(kind)) throw new Error(`secureUpload: unknown kind "${String(kind)}" (use ${SECURE_KINDS.join(', ')}).`);
  if (!uid) throw new Error('secureUpload: uid is required.');

  // Fail BEFORE any media processing when this build has nowhere to put the bytes: writing a
  // receipt without the envelope it describes is a lie (the old TODO path did exactly that).
  const bucket = FIREBASE_CONFIG?.storageBucket;
  if (!bucket) {
    throw new Error(
      'secureUpload: no storageBucket in firebase.config.json — refusing to encrypt or ' +
        'write a receipt without uploading the envelope first.',
    );
  }

  const plaintext = base64ToBytes(blobBase64);
  const { key, keyVersion } = await readFamilyKey(familyId);
  const envelope = await encrypt(key, plaintext);

  const target = doc(collection(db(), secureMetaPath(familyId, childId)));
  const id = target.id;
  const binPath = secureBinPath(familyId, childId, id);

  const destination = storageRef(getStorage(firebaseApp(), `gs://${bucket}`), binPath);
  await uploadBytes(destination, envelope, {
    contentType: 'application/octet-stream',
    customMetadata: { kind, familyId, childId, uploadedBy: uid, keyVersion: String(keyVersion) },
  });

  await setDoc(target, {
    keyVersion,
    size: envelope.length,
    hash: await sha256Hex(envelope),
  });
  return binPath;
}
