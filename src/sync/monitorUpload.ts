import { collection, doc, writeBatch, serverTimestamp, query, orderBy, limit, onSnapshot, getDocs, getDocFromServer } from 'firebase/firestore';
import { db } from './remote';
import type { Firestore } from 'firebase/firestore';
import { device, type MonitorItem } from './androidDevice';
import { chatWordRef } from './chatWords';

/**
 * P1 monitoring pipeline (docs/PINARDIN_GRADE_PLAN.md §5): the child device drains its native
 * collectors (mirrored notifications + typed texts) and ships them to Firestore under
 * families/{fid}/children/{cid}/monitoring/{id} where the parent's Monitoring screen reads
 * them live. Watchword hits ride along flagged (`hit`), so the parent sees highlights without
 * a separate scan.
 */

export interface MonitorEntry {
  id: string;
  kind: 'notif' | 'typed';
  pkg: string;
  title?: string;
  text: string;
  at: number;
  hit: boolean;
}

const MONITOR_DOC_LIMIT = 60;

const colPath = (familyId: string, childId: string) =>
  `families/${familyId}/children/${childId}/monitoring`;

/** Words the parent watches for (families/{fid}/settings/chatWords.terms). Cached per pulse. */
let cachedTerms: string[] | null = null;
let cachedTermsAt = 0;

async function watchedTerms(familyId: string): Promise<string[]> {
  if (cachedTerms && Date.now() - cachedTermsAt < 5 * 60_000) return cachedTerms;
  try {
    const snap = await getDocFromServer(chatWordRef(db(), familyId));
    const raw = snap.get('terms');
    cachedTerms = Array.isArray(raw) ? raw.filter((s): s is string => typeof s === 'string') : [];
  } catch {
    cachedTerms = [];
  }
  cachedTermsAt = Date.now();
  return cachedTerms;
}

function labelFor(items: MonitorItem[]): string {
  return items[0]?.pkg ?? '';
}

/** One drain-and-ship cycle. Safe to call often; cheap when nothing queued. */
export async function pulseMonitoring(familyId: string, childId: string, uid: string): Promise<number> {
  if (!device?.drainMonitoring) return 0;
  const drain = await device.drainMonitoring();
  const items: MonitorItem[] = [...drain.notifications, ...drain.typed];
  if (items.length === 0) return 0;

  const terms = await watchedTerms(familyId).then((list) => new Set(list.map((s) => s.toLowerCase())));
  const ship = items.slice(0, 24); // one batch per pulse; remainder waits for the next
  const batch = writeBatch(db());
  for (const item of ship) {
    const text = (item.text || '').slice(0, 2000);
    const hit = terms.size > 0 && [...terms].some((term) => `${item.title ?? ''} ${text}`.toLowerCase().includes(term));
    batch.set(doc(collection(db(), colPath(familyId, childId))), {
      kind: item.kind,
      pkg: item.pkg.slice(0, 120),
      title: (item.title ?? '').slice(0, 150),
      text,
      by: uid,
      at: serverTimestamp(),
      clientAt: item.postedAt,
      hit,
    });
  }
  // Lightweight "collector alive" beacon the parent dashboard trusts more than stale data.
  batch.set(doc(db(), colPath(familyId, childId), 'latest'), {
    kind: 'beacon',
    pkg: labelFor(ship),
    title: '',
    text: '',
    by: uid,
    at: serverTimestamp(),
    clientAt: Date.now(),
    hit: false,
  }, { merge: true });
  await batch.commit();
  return ship.length;
}

/** Parent-side live subscription (newest first). */
export function subscribeMonitoring(
  familyId: string,
  childId: string,
  onData: (entries: MonitorEntry[]) => void,
): () => void {
  const q = query(
    collection(db() as Firestore, colPath(familyId, childId)),
    orderBy('at', 'desc'),
    limit(MONITOR_DOC_LIMIT),
  );
  return onSnapshot(q, (snap) => {
    const out: MonitorEntry[] = [];
    snap.forEach((d) => {
      const v = d.data();
      if (typeof v?.pkg !== 'string' || typeof v?.text !== 'string') return;
      out.push({
        id: d.id,
        kind: v.kind === 'typed' ? 'typed' : 'notif',
        pkg: v.pkg,
        title: typeof v.title === 'string' ? v.title : '',
        text: v.text,
        at: v.at?.toMillis?.() ?? 0,
        hit: v.hit === true,
      });
    });
    onData(out.filter((e) => e.kind !== 'typed' || e.text));
  });
}

/** Parent retention trim: keep the child's monitoring collection bounded. */
export async function pruneMonitoring(familyId: string, childId: string, keepNewest = 60): Promise<number> {
  const q = query(collection(db() as Firestore, colPath(familyId, childId)), orderBy('at', 'desc'));
  const snap = await getDocs(q);
  const stale = snap.docs.slice(Math.max(keepNewest, 1));
  let n = 0;
  const batch = writeBatch(db());
  for (const d of stale) {
    if (d.id === 'latest') continue;
    batch.delete(d.ref);
    n++;
    if (n === 400) break; // one commit chunk; next prune continues
  }
  if (n > 0) await batch.commit();
  return n;
}
