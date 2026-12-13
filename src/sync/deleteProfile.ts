import {
  collection, doc, getDocsFromServer, limit, query, runTransaction, where, writeBatch,
} from 'firebase/firestore';
import { deleteObject, getStorage, ref as storageRef } from 'firebase/storage';
import type { DocumentReference, Firestore, Query } from 'firebase/firestore';

/** Groups drained on retirement. `secure` holds the encrypted-upload receipts. */
const RETIRED_GROUPS = ['live', 'settings', 'packageRules', 'unlock', 'photos', 'location',
  'checkins', 'management', 'usage', 'requests', 'messages', 'voice', 'tripPoints',
  'checkinRequests', 'callStatus', 'monitoring', 'secure'];

const gone = (error: unknown) =>
  typeof error === 'object' && error !== null && 'code' in error && error.code === 'storage/object-not-found';

/**
 * Removes the child's sealed blobs named by its RECEIPTS from Cloud Storage, BEFORE any
 * receipt is destroyed — deleting receipts first would strand blobs nobody can name anymore.
 *
 * The storage rules grant no LIST to anyone (deliberate: knowing the prefix buys nothing), so
 * the inventory comes from the secure receipts in Firestore — every upload writes exactly one
 * receipt naming exactly one {id}.bin. Deleting an already-gone object is success (retry-safe);
 * any other failure propagates so the caller keeps the profile `pending`.
 *
 * Honest limit: an ORPHANED blob (its receipt or object name lost before this ran, or from
 * legacy nested paths) is invisible to this enumeration — covering those needs a trusted,
 * owner-approved cleanup op, which does not exist yet.
 */
async function purgeSecureBlobs(db: Firestore, family: string, child: string): Promise<void> {
  const storage = defaultStorageOrThrow();
  if (!storage) return; // harness without a Firebase app: nothing was ever uploaded

  const receipts = await getDocsFromServer(query(collection(doc(db, 'families', family), 'children', child, 'secure')));
  const prefix = `families/${family}/children/${child}/secure`;
  for (const receipt of receipts.docs) {
    const object = storageRef(storage, `${prefix}/${receipt.id}.bin`);
    try {
      await deleteObject(object);
    } catch (error) {
      if (!gone(error)) throw error; // an object somebody else already removed: fine
    }
  }
}

/**
 * The default app's Storage, or null where there is no app at all (plain-Node rules/unit
 * harnesses that build a bare Firestore — nothing was ever uploaded there, so there is
 * nothing to purge). A REAL app missing its Storage instance must not skip the purge: any
 * other failure propagates and keeps the profile `pending`.
 */
function defaultStorageOrThrow(): ReturnType<typeof getStorage> | null {
  try {
    return getStorage();
  } catch (error) {
    if ((error as { code?: string })?.code === 'app/no-app') return null;
    throw error;
  }
}

export async function deleteProfile(db: Firestore, family: string, child: string) {
  const base = doc(db, 'families', family);
  const profile = doc(base, 'children', child);
  await runTransaction(db, async tx => {
    const current = await tx.get(profile);
    if (!current.exists()) throw Error('This profile no longer exists.');
    if (current.get('retired') === true) return;
    tx.set(profile, { retired: true, pending: true });
  });
}

async function drain(db: Firestore, source: Query) {
  const page = query(source, limit(100));
  for (;;) {
    const records = await getDocsFromServer(page);
    if (records.empty) return;
    const batch = writeBatch(db);
    for (const record of records.docs) batch.delete(record.ref);
    await batch.commit();
  }
}

function denied(error: unknown) {
  return typeof error === 'object' && error !== null && 'code' in error && error.code === 'permission-denied';
}

async function removeEnrollment(db: Firestore, family: DocumentReference, child: string, member: DocumentReference) {
  const uid = member.id;
  const devices = query(collection(family, 'devices'), where('uid', '==', uid));
  for (;;) {
    const page = await getDocsFromServer(query(devices, limit(8)));
    if (page.empty) break;
    const sameEnrollment = await runTransaction(db, async tx => {
      const current = await tx.get(member);
      if (current.get('role') !== 'child' || current.get('childId') !== child) return false;
      const records = await Promise.all(page.docs.map(record => tx.get(record.ref)));
      for (const record of records) if (record.exists() && record.get('uid') === uid) tx.delete(record.ref);
      return true;
    });
    if (!sameEnrollment) return;
  }

  const enrolled = await runTransaction(db, tx => tx.get(member));
  const code = enrolled.get('code');
  if (enrolled.get('childId') === child && typeof code === 'string') {
    try {
      await runTransaction(db, async tx => {
        const invitation = doc(db, 'pairing', code);
        const record = await tx.get(invitation);
        if (record.get('familyId') === family.id && record.get('claimedBy') === uid && record.get('approved') === true) {
          tx.delete(invitation);
        }
      });
    } catch (error) {
      // A consumed code is normally gone. Its reuse by another family also denies the read.
      if (!denied(error)) throw error;
    }
  }

  async function unlink(withPointer: boolean) {
    await runTransaction(db, async tx => {
      const enrollment = await tx.get(member);
      if (enrollment.get('role') !== 'child' || enrollment.get('childId') !== child) return;
      if (withPointer) tx.delete(doc(db, 'users', uid));
      tx.delete(member);
    });
  }
  try { await unlink(true); }
  catch (error) {
    // An absent pointer or one owned by a different family cannot be deleted here.
    if (!denied(error)) throw error;
    await unlink(false);
  }
}

export async function finishProfileDeletion(db: Firestore, family: string, child: string) {
  const base = doc(db, 'families', family);
  const profile = doc(base, 'children', child);
  const stillPending = await runTransaction(db, async tx => (await tx.get(profile)).get('pending') === true);
  if (!stillPending) return;

  const enrolled = query(collection(base, 'members'), where('childId', '==', child));
  for (const member of (await getDocsFromServer(enrolled)).docs) {
    await removeEnrollment(db, base, child, member.ref);
  }

  // The sealed bytes go first (inventory from the receipts, since no one may list Storage):
  // receipts deleted before their blobs would strand the blobs. A purge failure keeps
  // pending=true — nothing reports completion while data remains.
  await purgeSecureBlobs(db, family, child);

  for (const group of RETIRED_GROUPS) {
    await drain(db, collection(profile, group));
  }
  await drain(db, query(collection(base, 'alerts'), where('childId', '==', child)));
  await runTransaction(db, async tx => {
    const sos = doc(base, 'signals', 'sos');
    const signal = await tx.get(sos);
    if (signal.get('childId') === child) tx.delete(sos);
    tx.set(profile, { retired: true, pending: false });
  });
}
