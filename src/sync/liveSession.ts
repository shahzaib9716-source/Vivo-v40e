import { doc, getDocFromServer, onSnapshot, serverTimestamp, setDoc, type Firestore } from 'firebase/firestore';
import { db } from './remote';
import { getFunctions, httpsCallable } from 'firebase/functions';

/**
 * P2 live-session signalling (docs/PINARDIN_GRADE_PLAN.md §5 "P2: LiveKit module").
 *
 * One document, both directions — the handoff the two sides of the app agree on:
 *
 *   families/{fid}/children/{cid}/live/session → { state, token, by, at }
 *
 *   state  who moves it                        what it means
 *   -----  ----------------------------------  ------------------------------------------
 *   idle   (presence of a non-live state)      no session
 *   requested  parent                          parent asked for a live view; no token yet
 *   live   parent, once a token is available   `token` is the LiveKit JWT to join with
 *   ended  either side                        session closed
 *
 * Written the way ./monitorUpload.ts writes: `serverTimestamp()` in `at` plus a `clientAt` so the
 * reading side can show a sensible time while offline. Single doc, so every write is a `setDoc`
 * rather than a merge race.
 *
 * TODO(runtime): firestore.rules must allow read for both roles and write for the states above at
 * `families/{fid}/children/{cid}/live/session`, and tokens need a signing endpoint (see
 * `mintLiveToken`). Rules are deliberately untouched here.
 */

export type LiveState = 'requested' | 'live' | 'ended';

export interface LiveSession {
  state: LiveState;
  /** LiveKit access token (publisher or viewer JWT); '' while there is nothing to join. */
  token: string;
  /** uid of whoever last moved the state. */
  by: string;
  /** Server time in ms (0 until the server stamps `clientAt` in the same place). */
  at: number;
}

export const liveSessionPath = (familyId: string, childId: string) =>
  `families/${familyId}/children/${childId}/live/session`;

export const liveSessionRef = (familyId: string, childId: string) =>
  doc(db() as Firestore, liveSessionPath(familyId, childId));

function coerce(value: Record<string, unknown> | undefined): LiveSession | null {
  if (!value) return null;
  const state = value.state;
  if (state !== 'requested' && state !== 'live' && state !== 'ended') return null;
  const at = value.at as { toMillis?: () => number } | undefined;
  return {
    state,
    token: typeof value.token === 'string' ? value.token : '',
    by: typeof value.by === 'string' ? value.by : '',
    at: typeof at?.toMillis === 'function' ? at.toMillis() : 0,
  };
}

async function moveFamilySession(
  familyId: string,
  childId: string,
  uid: string,
  state: LiveState,
  token: string,
): Promise<void> {
  await setDoc(liveSessionRef(familyId, childId), {
    state,
    token,
    by: uid,
    at: serverTimestamp(),
    clientAt: Date.now(),
  });
}

/**
 * Mints the LiveKit access token for a session.
 *
 * TODO(runtime): the API key/secret must never ship in an APK, so this becomes a callable
 * function (or small HTTPS endpoint) issuing a short-lived `publisher` JWT to the child side and
 * a `viewer` JWT to the parent side. Until it exists the app cannot start a session on its own,
 * and both live screens say so instead of pretending.
 *
 * @returns the JWT to put in `{state:'live', token}`, or `''` when minting is not wired up.
 */
export async function mintLiveToken(
  familyId: string,
  childId: string,
  intent: 'publisher' | 'viewer',
): Promise<string> {
  if (!familyId || !childId) return '';
  if (intent !== 'publisher' && intent !== 'viewer') return '';
  try {
    const mint = httpsCallable(getFunctions(), 'mintLiveToken');
    const res = await mint({ familyId, childId, intent });
    const token = (res.data as { token?: unknown }).token;
    return typeof token === 'string' ? token : '';
  } catch {
    return '';
  }
}

/** Parent: "show me the child" → `requested`, no token yet (token arrives via `startLiveSession`). */
export async function requestLiveSession(familyId: string, childId: string, uid: string): Promise<void> {
  await moveFamilySession(familyId, childId, uid, 'requested', '');
}

/** The session everyone joins: `live` with the LiveKit token both sides read back. */
export async function startLiveSession(
  familyId: string,
  childId: string,
  uid: string,
  token: string,
): Promise<void> {
  await moveFamilySession(familyId, childId, uid, 'live', token);
}

/** Either side closes the session; the token is dropped so a stale one cannot be replayed. */
export async function endLiveSession(familyId: string, childId: string, uid: string): Promise<void> {
  await moveFamilySession(familyId, childId, uid, 'ended', '');
}

/** One-shot read of the current state (the child catching up after a reload). */
export async function readLiveSession(familyId: string, childId: string): Promise<LiveSession | null> {
  try {
    const snap = await getDocFromServer(liveSessionRef(familyId, childId));
    return coerce(snap.data());
  } catch {
    return null;
  }
}

/**
 * Live view of the session doc (both sides): every state change arrives as a `LiveSession`,
 * `null` while the document does not exist yet. Returns the unsubscribe function.
 */
export function subscribeLiveSession(
  familyId: string,
  childId: string,
  onData: (session: LiveSession | null) => void,
): () => void {
  return onSnapshot(liveSessionRef(familyId, childId), (snap) => {
    onData(coerce(snap.data()));
  });
}