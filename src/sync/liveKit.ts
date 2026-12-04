import Constants from 'expo-constants';
import { requireOptionalNativeModule } from 'expo';
import { registerGlobals } from '@livekit/react-native';

/**
 * LiveKit runtime for P2 live sessions (docs/PINARDIN_GRADE_PLAN.md §5 "P2: LiveKit module").
 *
 * Two halves:
 * - the JS SDK owns the WebRTC room: this file boots its globals once and hands the screens the
 *   Firestore handoff (URL + token) they render with;
 * - the native `LiveKitBridge` (modules/haven-device) owns the *session*: it holds a wake lock for
 *   as long as a session is live, mirrors the Room's connected/disconnected events back, and is
 *   the hook the upcoming background publish service (MediaProjection → LiveKit) will hang off.
 *
 * Nothing here talks to the network on import; the screens drive it.
 */

/** SFU endpoint, e.g. `wss://haven.livekit.cloud`. Baked from extra.livekitUrl (app.config.js
 *  reads EXPO_PUBLIC_LIVEKIT_URL or livekit.config.json) or the EXPO_PUBLIC_ override. */
export const LIVEKIT_URL = (
  (Constants.expoConfig?.extra?.livekitUrl as string | undefined) ??
  (process.env.EXPO_PUBLIC_LIVEKIT_URL ?? '')
).trim();

export type NativeLiveState = 'connecting' | 'connected' | 'disconnected';

export interface LiveStateEvent {
  state: NativeLiveState;
  room?: string;
}

interface LiveKitBridgeModule {
  addListener?(
    name: 'onLiveState',
    listener: (event: LiveStateEvent) => void,
  ): { remove(): void };
  connect?(roomUrl: string, token: string): Promise<void>;
  setConnected?(connected: boolean): Promise<void>;
  disconnect?(): Promise<void>;
  isConnected?(): Promise<boolean>;
}

/** Absent on web and on builds without the native module: every caller degrades on null. */
export const liveKitBridge = requireOptionalNativeModule<LiveKitBridgeModule>('LiveKitBridge');

let globalsReady = false;

/**
 * Registers the RTC/DOM globals LiveKit needs. Idempotent, so both live screens can call it
 * before their first `Room` exists. It is never called at module import: that would load the
 * native WebRTC binding even for a child that never opens the live screen.
 */
export function ensureLiveKit(): boolean {
  if (globalsReady) return true;
  if (!liveKitBridge) return false;
  registerGlobals();
  globalsReady = true;
  return true;
}

/** Opens the native side of a session: wake lock + `onLiveState` starts here. */
export async function openLiveSession(roomUrl: string, token: string): Promise<void> {
  await liveKitBridge?.connect?.(roomUrl, token);
}

/** Closes the native side of a session (safe to call when nothing is open). */
export async function closeLiveSession(): Promise<void> {
  await liveKitBridge?.disconnect?.();
}

/** True while the native bridge believes a session is held (connecting or connected). */
export async function isLiveSessionOpen(): Promise<boolean> {
  return (await liveKitBridge?.isConnected?.()) ?? false;
}

/** Mirrors the JS Room's connection events into the native session accounting. */
export async function reportLiveConnection(connected: boolean): Promise<void> {
  await liveKitBridge?.setConnected?.(connected);
}

/** Native session-state changes (`onLiveState`). Returns the subscription's cancel function. */
export function subscribeLiveState(onEvent: (event: LiveStateEvent) => void): () => void {
  const sub = liveKitBridge?.addListener?.('onLiveState', onEvent);
  return () => sub?.remove();
}