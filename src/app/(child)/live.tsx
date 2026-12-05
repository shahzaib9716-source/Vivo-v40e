import { useEffect, useState } from 'react';
import { StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';
import { router } from 'expo-router';
import { Track } from 'livekit-client';
import { LiveKitRoom, VideoTrack, useLocalParticipant, useTracks } from '@livekit/react-native';

import { Button, EmptyState, GlassPanel, Header, LiveDot, Screen, StatusBadge, Text } from '@/components/ui';
import { PressableScale } from '@/components/child/motion';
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
import { endLiveSession, subscribeLiveSession, type LiveSession } from '@/sync/liveSession';
import { radius, spacing, useTheme } from '@/theme';

/**
 * P2 live session, child side (docs/PINARDIN_GRADE_PLAN.md §5 "P2: LiveKit module").
 *
 * The parent's `/(parent)/live-watch` moves families/{fid}/children/{cid}/live/session; this
 * screen listens to that same doc. When it reads `live` with a token, it joins the LiveKit room
 * and publishes whatever the child switches on — mic, camera, screen — one tap each. "Leave"
 * (and Back) closes the native session and marks the doc `ended`.
 *
 * Spec reskin (v2): full-black immersive canvas with a floating glass control dock, so the
 * camera stage is edge to edge and every control sits on a blurred bar that never hides the
 * preview. Transparency stays visible: the dock says who is watching and what is on, and
 * nothing is published without a tap.
 *
 * TODO(runtime, device): permission prompts (mic/camera), screen-share capture (MediaProjection
 * through @livekit/react-native-webrtc, Android 14+) and backgrounding behaviour need a real
 * phone — this build machine has no emulator. `NativeSessionBanner` reads the bridge instead of
 * faking a state, so a disconnected device shows that honestly.
 */
export default function ChildLive() {
  const { colors } = useTheme();
  const link = useLink();
  const { childSelf } = useStore();
  const [session, setSession] = useState<LiveSession | null>(null);
  // Evaluated the first time the screen renders: booting LiveKit's globals is idempotent and
  // must happen before the first `Room`, never in an effect (it would lag a render behind).
  const [kitReady] = useState(() => ensureLiveKit());
  const [nativeState, setNativeState] = useState<NativeLiveState | null>(null);
  const [error, setError] = useState('');

  const familyId = link.familyId;
  const childId = link.childId ?? (link.role === 'child' ? childSelf.id : null);
  const uid = link.account?.uid ?? '';

  useEffect(() => {
    if (link.status !== 'linked' || !familyId || !childId) return;
    return subscribeLiveSession(familyId, childId, setSession);
  }, [link.status, familyId, childId]);

  useEffect(() => subscribeLiveState((event) => setNativeState(event.state)), []);

  const token = session?.state === 'live' ? session.token : '';
  const join = !!token && !!LIVEKIT_URL && kitReady;

  // The native session is held exactly as long as we are in the room.
  useEffect(() => {
    if (!join) return;
    openLiveSession(LIVEKIT_URL, token).catch(() => {});
    return () => {
      closeLiveSession().catch(() => {});
    };
  }, [join, token]);

  const leave = async () => {
    await closeLiveSession().catch(() => {});
    if (familyId && childId && uid) {
      await endLiveSession(familyId, childId, uid).catch(() => {});
    }
    if (router.canGoBack()) router.back();
  };

  const status = !LIVEKIT_URL
    ? 'Live server is not configured for this build yet.'
    : join
      ? 'Live now — your parent can see and hear what you switch on.'
      : session?.state === 'live'
        ? 'Joining the live session…'
        : session?.state === 'requested'
          ? 'Your family is starting a live session…'
          : session?.state === 'ended'
            ? 'The live session has ended.'
            : 'Waiting for your family to start a live session…';

  const stageTitle = join ? 'Connected to a live session' : 'Not publishing yet';
  const bridge = nativeState ? `Session bridge: ${nativeState}` : 'Session bridge: idle';

  return (
    // Full-black immersive: the chrome disappears and the glass dock carries the controls.
    <Screen scroll={false} padded={false} background={colors.black}>
      <View style={styles.chrome}>
        <Header
          back
          title="Live"
          subtitle={status}
          right={<StatusBadge dot={join} tone={join ? 'live' : 'preview'} label={join ? 'On air' : 'Idle'} />}
        />
        {error ? (
          <View style={[styles.error, { backgroundColor: colors.dangerSoft }]}>
            <Feather name="alert-circle" size={18} color={colors.coral} />
            <Text variant="small" tone="danger" style={styles.flex}>
              {error}
            </Text>
          </View>
        ) : null}
      </View>

      {join && LIVEKIT_URL && token ? (
        <LiveKitRoom
          serverUrl={LIVEKIT_URL}
          token={token}
          connect
          onConnected={() => reportLiveConnection(true).catch(() => {})}
          onDisconnected={() => reportLiveConnection(false).catch(() => {})}
          onError={(e) => setError(e.message)}>
          <PublishStage
            onError={setError}
            bridge={bridge}
            stageTitle={stageTitle}
            canLeave={!!session}
            onLeave={() => {
              void leave();
            }}
          />
        </LiveKitRoom>
      ) : (
        <View style={styles.idle}>
          <View style={styles.stage}>
            <EmptyState
              icon="video-off"
              color={colors.cyan}
              title={LIVEKIT_URL ? stageTitle : 'Live is not set up'}
              body={
                LIVEKIT_URL
                  ? 'Nothing is sent to your family until a session goes live and you switch a source on.'
                  : 'Set EXPO_PUBLIC_LIVEKIT_URL to point at your LiveKit server to use this screen.'
              }
            />
          </View>
          <GlassPanel floating style={styles.dock}>
            <DockStatus live={false} title={stageTitle} bridge={bridge} />
            <LeaveAction canLeave={!!session} onLeave={() => { void leave(); }} />
          </GlassPanel>
        </View>
      )}
    </Screen>
  );
}

/** One line of truth: who is watching, what is on, and what the bridge really reports. */
function DockStatus({ live, title, bridge }: { live: boolean; title: string; bridge: string }) {
  const { colors } = useTheme();
  return (
    <View style={styles.dockStatus}>
      {live ? <LiveDot size={8} label={'Live session, ' + title} /> : <View style={[styles.idleDot, { backgroundColor: colors.warning }]} />}
      <View style={styles.flex}>
        <Text variant="bodyStrong" numberOfLines={1}>
          {title}
        </Text>
        <Text variant="tiny" tone="muted" numberOfLines={1}>
          {bridge}
        </Text>
      </View>
    </View>
  );
}

function LeaveAction({ canLeave, onLeave }: { canLeave: boolean; onLeave: () => void }) {
  return (
    <View style={styles.leave}>
      <Button
        label="Leave"
        variant="danger"
        icon="phone-off"
        full
        disabled={!canLeave}
        onPress={onLeave}
        accessibilityHint="Leaves the live session"
      />
      <Text variant="tiny" tone="faint" center>
        Leaving ends the session for everyone. Nothing keeps recording afterwards.
      </Text>
    </View>
  );
}

/** The three publish taps. Each one flips a real LocalParticipant source — no placeholders. */
function PublishStage({
  onError,
  bridge,
  stageTitle,
  canLeave,
  onLeave,
}: {
  onError: (message: string) => void;
  bridge: string;
  stageTitle: string;
  canLeave: boolean;
  onLeave: () => void;
}) {
  const { colors } = useTheme();
  const {
    localParticipant,
    isMicrophoneEnabled,
    isCameraEnabled,
    isScreenShareEnabled,
  } = useLocalParticipant();
  const cameraTracks = useTracks([Track.Source.Camera]);
  const preview = cameraTracks.find((ref) => ref.participant.identity === localParticipant.identity) ?? cameraTracks[0];

  const fail = (e: unknown) => onError(e instanceof Error ? e.message : String(e));

  // TODO(runtime): the first tap surfaces the system permission prompt; on a device that has
  // never granted it before, the disabled-looking state must be explained (PermissionAware UI).
  const mic = () => {
    localParticipant.setMicrophoneEnabled(!isMicrophoneEnabled).catch(fail);
  };
  const camera = () => {
    localParticipant.setCameraEnabled(!isCameraEnabled).catch(fail);
  };
  // TODO(runtime): screen capture needs Android 14+ (MediaProjection) and a foreground service;
  // verified only in code so far.
  const screen = () => {
    localParticipant.setScreenShareEnabled(!isScreenShareEnabled).catch(fail);
  };

  return (
    <View style={styles.stageWrap}>
      <View style={styles.stage}>
        {preview && isCameraEnabled ? (
          <VideoTrack trackRef={preview} objectFit="cover" mirror style={styles.preview} />
        ) : (
          <View style={[styles.preview, { backgroundColor: colors.surfaceAlt, alignItems: 'center', justifyContent: 'center' }]}>
            <Feather name="user" size={44} color={colors.textFaint} />
            <Text variant="tiny" tone="faint" style={{ marginTop: spacing.sm }}>
              Camera is off
            </Text>
          </View>
        )}
      </View>

      {/* Spec: the glass control dock — blurred, labelled, always visible over the stage. */}
      <GlassPanel floating style={styles.dock}>
        <DockStatus live title={stageTitle} bridge={bridge} />
        <View style={styles.tiles}>
          <PublishTile icon="mic" color={colors.primaryFill} label="Mic" active={isMicrophoneEnabled} onPress={mic} />
          <PublishTile icon="video" color={colors.primaryFill} label="Camera" active={isCameraEnabled} onPress={camera} />
          <PublishTile icon="monitor" color={colors.primaryFill} label="Screen" active={isScreenShareEnabled} onPress={screen} />
        </View>
        <LeaveAction canLeave={canLeave} onLeave={onLeave} />
      </GlassPanel>
    </View>
  );
}

function PublishTile({
  icon,
  label,
  active,
  onPress,
  color,
}: {
  icon: keyof typeof Feather.glyphMap;
  label: string;
  active: boolean;
  onPress: () => void;
  color: string;
}) {
  const { colors } = useTheme();
  return (
    <PressableScale
      onPress={onPress}
      accessibilityRole="button"
      accessibilityLabel={`${label} ${active ? 'on' : 'off'}`}
      accessibilityState={{ selected: active }}
      style={[
        styles.tile,
        {
          backgroundColor: active ? color : colors.surfaceAlt,
          borderColor: active ? color : colors.border,
        },
      ]}>
      <Feather name={icon} size={22} color={active ? '#FFFFFF' : colors.textMuted} />
      {/* Weakness #5: the label under the glyph is part of the control, not a tooltip. */}
      <Text variant="tiny" color={active ? '#FFFFFF' : colors.textMuted}>
        {label}
      </Text>
    </PressableScale>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  chrome: { paddingHorizontal: spacing.xl, paddingTop: spacing.sm, paddingBottom: spacing.sm },
  error: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    marginTop: spacing.sm,
    padding: spacing.md,
    borderRadius: radius.md,
  },

  idle: { flex: 1, paddingHorizontal: spacing.xl, justifyContent: 'flex-end' },
  stageWrap: { flex: 1, paddingHorizontal: spacing.xl },
  stage: { flex: 1, minHeight: 220, alignItems: 'center', justifyContent: 'center', overflow: 'hidden' },
  // The stage is always black: it is a camera surface, not a theme surface.
  preview: { flex: 1, borderRadius: radius.card, backgroundColor: '#000000' },

  dock: { marginTop: spacing.lg, marginBottom: spacing.lg },
  dockStatus: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  idleDot: { width: 8, height: 8, borderRadius: 999 },
  tiles: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.lg },
  tile: {
    flex: 1,
    minHeight: 74,
    borderRadius: radius.md,
    borderWidth: StyleSheet.hairlineWidth,
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
    paddingVertical: spacing.sm,
  },
  leave: { marginTop: spacing.lg, gap: spacing.sm },
});

