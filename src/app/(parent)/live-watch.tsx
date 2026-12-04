import { useEffect, useMemo, useState } from 'react';
import { StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';
import { Track } from 'livekit-client';
import {
  LiveKitRoom,
  VideoTrack,
  useParticipants,
  useTracks,
} from '@livekit/react-native';

import { Button, Card, Header, Screen, Text } from '@/components/ui';
import { useStore } from '@/state/store';
import { useLink } from '@/sync/link';
import {
  LIVEKIT_URL,
  ensureLiveKit,
  closeLiveSession,
  openLiveSession,
  reportLiveConnection,
  subscribeLiveState,
  type NativeLiveState,
} from '@/sync/liveKit';
import {
  endLiveSession,
  mintLiveToken,
  requestLiveSession,
  startLiveSession,
  subscribeLiveSession,
  type LiveSession,
} from '@/sync/liveSession';
import { radius, spacing, useTheme } from '@/theme';

/**
 * P2 live session, parent side (docs/PINARDIN_GRADE_PLAN.md §5 "P2: LiveKit module").
 *
 * This is the "Remote camera / Sound Around / Live Screen" trio from the parity matrix, read as
 * one stream: whatever the child switches on in `/(child)/live` arrives here over LiveKit.
 *
 * Signalling is the shared doc families/{fid}/children/{cid}/live/session:
 *   Start  → `requested`, then (once a token can be minted) `live` + token
 *   the child joins, publishes, and this screen subscribes
 *   End    → `ended`, token dropped.
 *
 * TODO(runtime): `mintLiveToken` has no backend yet (API key/secret must not ship in the APK),
 * so `Start` marks the request and explains itself instead of pretending to go live; the room
 * from `LIVEKIT_URL` is joined only when a real token is in the doc.
 */
export default function ParentLiveWatch() {
  const { colors } = useTheme();
  const link = useLink();
  const { activeChildId } = useStore();
  const [session, setSession] = useState<LiveSession | null>(null);
  // Boot LiveKit's globals on first render (idempotent, must precede the first `Room`).
  const [kitReady] = useState(() => ensureLiveKit());
  const [nativeState, setNativeState] = useState<NativeLiveState | null>(null);
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const familyId = link.familyId;
  const childId = link.childId ?? (link.role === 'parent' ? activeChildId : null);
  const uid = link.account?.uid ?? '';

  useEffect(() => {
    if (link.status !== 'linked' || !familyId || !childId) return;
    return subscribeLiveSession(familyId, childId, setSession);
  }, [link.status, familyId, childId]);

  useEffect(() => subscribeLiveState((event) => setNativeState(event.state)), []);

  const token = session?.state === 'live' ? session.token : '';
  const watching = !!token && !!LIVEKIT_URL && kitReady;

  useEffect(() => {
    if (!watching) return;
    openLiveSession(LIVEKIT_URL, token).catch(() => {});
    return () => {
      closeLiveSession().catch(() => {});
    };
  }, [watching, token]);

  const start = async () => {
    if (!familyId || !childId) return;
    setBusy(true);
    setNote('');
    try {
      await requestLiveSession(familyId, childId, uid);
      const minted = await mintLiveToken(familyId, childId, 'viewer');
      if (!minted) {
        setNote(
          'Requested. Serving tokens needs a backend (see mintLiveToken) — the child screen shows the request, but no room opens until it is wired.',
        );
        return;
      }
      await startLiveSession(familyId, childId, uid, minted);
    } catch (e) {
      setNote(e instanceof Error ? e.message : 'Could not reach the server.');
    } finally {
      setBusy(false);
    }
  };

  const end = async () => {
    if (!familyId || !childId) return;
    setBusy(true);
    try {
      await closeLiveSession().catch(() => {});
      await endLiveSession(familyId, childId, uid);
      setNote('Session ended.');
    } catch (e) {
      setNote(e instanceof Error ? e.message : 'Could not reach the server.');
    } finally {
      setBusy(false);
    }
  };

  const stateLabel = !LIVEKIT_URL
    ? 'Live server is not configured for this build yet.'
    : watching
      ? 'Watching live'
      : session?.state === 'live'
        ? 'Joining the session…'
        : session?.state === 'requested'
          ? 'Waiting for the child device to come live…'
          : session?.state === 'ended'
            ? 'The child left the session.'
            : link.status === 'linked'
              ? 'No live session yet.'
              : 'Not linked to a child device.';

  return (
    <Screen>
      <Header back title="Live view" subtitle={stateLabel} />

      <Card style={styles.status}>
        <View style={[styles.dot, { backgroundColor: watching ? colors.success : colors.warning }]} />
        <View style={{ flex: 1 }}>
          <Text variant="small" tone="muted">
            {nativeState ? `Session bridge: ${nativeState}` : 'Session bridge: idle'}
            {session ? ` · doc state: ${session.state}` : ''}
          </Text>
          {note ? (
            <Text variant="small" color={colors.warningText} style={{ marginTop: 4 }}>
              {note}
            </Text>
          ) : null}
          {error ? (
            <Text variant="small" tone="danger" style={{ marginTop: 4 }}>
              {error}
            </Text>
          ) : null}
        </View>
        <View style={styles.actions}>
          {!watching ? (
            <Button label={busy ? 'Starting…' : 'Start'} icon="play" size="sm" loading={busy} disabled={!familyId || !childId} onPress={() => void start()} />
          ) : (
            <Button label="End" variant="danger" icon="phone-off" size="sm" loading={busy} disabled={!uid} onPress={() => void end()} />
          )}
        </View>
      </Card>

      {watching && LIVEKIT_URL && token ? (
        <LiveKitRoom
          serverUrl={LIVEKIT_URL}
          token={token}
          connect
          onConnected={() => reportLiveConnection(true).catch(() => {})}
          onDisconnected={() => reportLiveConnection(false).catch(() => {})}
          onError={(e) => setError(e.message)}>
          <WatchStage />
        </LiveKitRoom>
      ) : (
        <Card style={styles.stage}>
          <Feather name="eye-off" size={34} color={colors.textFaint} />
          <Text variant="small" tone="muted" center style={{ marginTop: spacing.sm }}>
            {LIVEKIT_URL
              ? 'Nothing to watch yet — start a session, then the child joins from their Live screen.'
              : 'Set EXPO_PUBLIC_LIVEKIT_URL to point at your LiveKit server to use this screen.'}
          </Text>
        </Card>
      )}
    </Screen>
  );
}

/** Renders every remote (and screen) track in the room, screen share first. */
function WatchStage() {
  const { colors } = useTheme();
  const tracks = useTracks([Track.Source.Camera, Track.Source.ScreenShare]);
  const participants = useParticipants();

  const ordered = useMemo(
    () =>
      [...tracks].sort((a, b) =>
        a.source === Track.Source.ScreenShare ? -1 : b.source === Track.Source.ScreenShare ? 1 : 0,
      ),
    [tracks],
  );

  if (ordered.length === 0) {
    return (
      <Card style={styles.stage}>
        <Feather name="loader" size={30} color={colors.textFaint} />
        <Text variant="small" tone="muted" center style={{ marginTop: spacing.sm }}>
          {participants.length > 0
            ? 'Connected — waiting for the child to switch on a camera or share the screen.'
            : 'Connected. Waiting for the child device…'}
        </Text>
      </Card>
    );
  }

  // TODO(runtime): picture-in-picture / PiP and audio-only fallback are a device-test pass.
  return (
    <View style={styles.stage}>
      {ordered.map((ref) => (
        <VideoTrack
          key={`${ref.participant.identity}:${ref.source}`}
          trackRef={ref}
          objectFit="contain"
          style={{ ...styles.tile, backgroundColor: colors.surfaceAlt }}
        />
      ))}
    </View>
  );
}

const styles = StyleSheet.create({
  status: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, marginBottom: spacing.md },
  dot: { width: 10, height: 10, borderRadius: 999 },
  stage: { minHeight: 280, alignItems: 'center', justifyContent: 'center', gap: spacing.xs },
  tile: { minHeight: 240, borderRadius: radius.card, overflow: 'hidden' },
  actions: { flexDirection: 'row' },
});