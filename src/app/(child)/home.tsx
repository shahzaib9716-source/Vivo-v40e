import { useEffect, useRef, useState } from 'react';
import { LinearGradient } from 'expo-linear-gradient';
import { router } from 'expo-router';
import { Pressable, ScrollView, View, StyleSheet } from 'react-native';
import { Feather, MaterialCommunityIcons } from '@expo/vector-icons';
import { SafeAreaView } from 'react-native-safe-area-context';

import Animated, { FadeInDown } from 'react-native-reanimated';

import { ParentUnlock } from '@/components/ParentUnlock';
import { SosButton } from '@/components/child/SosButton';
import { PressableScale } from '@/components/child/motion';
import { CheckinInbox } from '@/components/CheckinRequests';
import { LinkCard } from '@/components/child/LinkCard';
import { Toast, useToast } from '@/components/child/Toast';
import { Button, Card, ProgressRing, Text } from '@/components/ui';
import { useLink } from '@/sync/link';
import { useStore, fmtDuration, nowLabel, timeOf, type ManagedApp } from '@/state/store';
import { radius, shadow, spacing, useTheme } from '@/theme';
import { device, type AppUsage } from '@/sync/androidDevice';
import { pulseMonitoring } from '@/sync/monitorUpload';
import { OfflineBanner } from '@/components/OfflineBanner';
import { SurvivalCard } from '@/components/child/SurvivalCard';

type FeatherName = keyof typeof Feather.glyphMap;

const PARENTS_NAME = 'Mom & Dad';
/** How long the Check in tile stays green after a check-in. */
const CHECKED_IN_MS = 4000;

// Haven v2 hero gradients (spec): violet into indigo while active, slate while paused.
// Both ends stay dark enough that white labels keep their 4.7:1 minimum.
const HERO_ACTIVE = ['#6155E0', '#4F46E5'] as const;
const HERO_PAUSED = ['#2C3A55', '#16233A'] as const;

export default function ChildHome() {
  const { colors } = useTheme();
    const { childSelf, messages, checkIn, live, sosMine, triggerSOS, clearSOS } = useStore();
  const link = useLink();
  const linkStatus = link.status;
  const toast = useToast();

  // P1 monitoring pulse: drain native collectors into Firestore while the app is open.
  useEffect(() => {
    if (link.status !== 'linked' || link.role !== 'child' || !link.familyId || !link.childId || !device?.drainMonitoring) return;
    let stopped = false;
    const beat = () => {
      pulseMonitoring(link.familyId as string, link.childId as string, link.account?.uid ?? '').catch(() => {});
    };
    beat();
    const timer = setInterval(() => { if (!stopped) beat(); }, 60_000);
    return () => { stopped = true; clearInterval(timer); };
  }, [link.status, link.role, link.familyId, link.childId, link.account?.uid]);


  const firstName = childSelf.name.split(' ')[0];
  const paused = childSelf.bedtime;
  const left = Math.max(0, childSelf.limitMin - childSelf.usedMin);
  const progress = childSelf.limitMin > 0 ? Math.min(1, childSelf.usedMin / childSelf.limitMin) : 1;
  // Time used is only known in the sample data: a real family's phone is not measured by this version.
  const outOfTime = !live && !paused && left === 0;
  const apps = childSelf.apps.filter((a) => !a.blocked).slice(0, 8);
  const blockedCount = childSelf.apps.length - childSelf.apps.filter((a) => !a.blocked).length;
  const thread = messages.filter((m) => m.childId === childSelf.id);
  const lastMessage = thread.length > 0 ? thread[thread.length - 1] : null;

  // ----- Check in: the tile turns green for a few seconds and a toast spells out what was shared -----
  const [checkedIn, setCheckedIn] = useState(false);
  const checkTimer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(
    () => () => {
      if (checkTimer.current) clearTimeout(checkTimer.current);
    },
    [],
  );

  const onCheckIn = () => {
    if (checkedIn) return;
    checkIn();
    setCheckedIn(true);
    // In a real family the phone does not know where it is, so the toast names no place.
    toast.show({ title: live ? 'Checked in' : `Checked in at ${childSelf.place}`, detail: `Your family can see it · ${nowLabel()}` });
    checkTimer.current = setTimeout(() => {
      checkTimer.current = null;
      setCheckedIn(false);
    }, CHECKED_IN_MS);
  };

  const askForTime = () => (router.push as any)('/(child)/requests');

  const appsHeading = live ? 'Example app rules' : paused ? 'Paused for now' : outOfTime ? 'Waiting for more time' : 'You can use now';

  return (
    <View style={[styles.root, { backgroundColor: colors.bg }]}>
      <SafeAreaView edges={['top']} style={styles.root}>
        <ScrollView contentContainerStyle={styles.content} showsVerticalScrollIndicator={false}>
          {live && link.role === 'child' && link.familyId && link.childId && <CheckinInbox key={link.familyId + '/' + link.childId} family={link.familyId} child={link.childId} />}
          <View style={styles.top}>
            <View style={styles.flex}>
              <Text variant="small" tone="muted">
                {paused ? 'Taking a break' : 'Hi there'}
              </Text>
              <Text variant="display" numberOfLines={1}>
                {firstName} 👋
              </Text>
            </View>
            {paused && (
              <View style={[styles.pausedPill, { backgroundColor: colors.primarySoft }]}>
                <Feather name="pause" size={13} color={colors.primary} />
                <Text variant="smallStrong" color={colors.primary}>
                  Paused
                </Text>
              </View>
            )}
          </View>
          <OfflineBanner style={{ marginBottom: spacing.lg }} />

          {/* Survival: one calm card per disabled pillar — Vivo's killer meets its match */}
          <SurvivalCard />

          {/* Time today, or the paused state. Rises in once, then stays put. */}
          <Animated.View entering={FadeInDown.duration(380)} style={styles.heroSlot}>
          {paused ? (
            <LinearGradient colors={HERO_PAUSED} start={{ x: 0, y: 0 }} end={{ x: 1, y: 1 }} style={styles.hero}>
              <View style={styles.moon}>
                <Feather name="moon" size={30} color="#FFFFFF" />
              </View>
              <Text variant="h2" color="#FFFFFF" center style={styles.heroTitle}>
                {live ? 'Time for a screen break' : 'Your device is paused'}
              </Text>
              <Text variant="small" color="rgba(255,255,255,0.85)" center style={styles.heroBody}>
                {live
                  ? 'Your family asked for a break from screens for now. You can still check in and message your family.'
                  : 'Apps are resting for now. You can still check in and message your family.'}
              </Text>
              <View style={styles.heroChip}>
                <Feather name="clock" size={13} color="#FFFFFF" />
                <Text variant="smallStrong" color="#FFFFFF">
                  {live ? `Your limit is ${fmtDuration(childSelf.limitMin)} a day` : left > 0 ? `${fmtDuration(left)} left for later` : 'No time left today'}
                </Text>
              </View>
              <HeroButton label="Ask for more time" onPress={askForTime} />
            </LinearGradient>
          ) : (
            <LinearGradient colors={HERO_ACTIVE} start={{ x: 0, y: 0 }} end={{ x: 1, y: 1 }} style={styles.hero}>
              <View
                style={styles.ring}
                accessible
                accessibilityRole="text"
                accessibilityLabel={live ? `Your limit is ${fmtDuration(childSelf.limitMin)} a day` : `${fmtDuration(left)} left today`}>
                <ProgressRing progress={live ? 1 : progress} size={150} stroke={14} color="#FFFFFF" track="rgba(255,255,255,0.28)" />
                <View style={styles.ringCenter}>
                  <Text variant="h1" color="#FFFFFF">
                    {fmtDuration(live ? childSelf.limitMin : left)}
                  </Text>
                  <Text variant="smallStrong" color="#FFFFFF">
                    {live ? 'a day' : 'left today'}
                  </Text>
                </View>
              </View>
              {/* In a real family the phone's use is not measured by this version, so there is no
                  "used" and no "left" to show: only the limit the family agreed. */}
              <Text variant="smallStrong" color="#FFFFFF" center style={styles.heroUsed}>
                {live
                  ? 'The screen time your family agreed for each day'
                  : outOfTime
                    ? "You've used all your time for today"
                    : `You've used ${fmtDuration(childSelf.usedMin)} of ${fmtDuration(childSelf.limitMin)} today`}
              </Text>
              {(outOfTime || live) && <HeroButton label="Ask for more time" onPress={askForTime} />}
            </LinearGradient>
          )}
          </Animated.View>

          {/* Quick actions */}
          <Animated.View entering={FadeInDown.delay(70).duration(340)} style={styles.actions}>
            <QuickAction icon="plus-circle" label="Ask for time" color={colors.primary} onPress={askForTime} />
            <QuickAction
              icon={checkedIn ? 'check' : 'map-pin'}
              label={checkedIn ? 'Checked in' : 'Check in'}
              hint={checkedIn ? undefined : live ? 'Tells your family you checked in, with the time. Not where you are' : 'Tells your family where you are'}
              color={checkedIn ? colors.success : colors.info}
              confirmed={checkedIn}
              onPress={onCheckIn}
            />
          </Animated.View>

          {/* Spec: SOS as a press-and-hold circle — vibration on fire, ripple as proof,
              a real arc gate so a pocket tap can never send it. */}
          <Animated.View
            entering={FadeInDown.delay(140).duration(360)}
            style={[
              styles.sosCard,
              { backgroundColor: colors.surface, borderColor: sosMine ? colors.coral : colors.border },
              // An alarming, active SOS lights up its card.
              sosMine && { shadowColor: colors.coral, shadowOpacity: 0.5, shadowRadius: 20, shadowOffset: { width: 0, height: 8 }, elevation: 9 },
            ]}>
            <View style={styles.sosCopy}>
              <View style={styles.sosTitleRow}>
                <View style={[styles.sosDot, { backgroundColor: colors.coral }]} />
                <Text variant="h3" tone={sosMine ? 'danger' : 'default'}>
                  {sosMine ? 'SOS is on' : 'Need help?'}
                </Text>
              </View>
              <Text variant="lead" tone="secondary" numberOfLines={2} style={styles.sosBody}>
                {sosMine
                  ? 'Your family has been alerted. Hold the button to cancel it.'
                  : 'Hold the button for a second to tell your family you need help right now.'}
              </Text>
            </View>
            <View style={styles.sosAction}>
              <SosButton active={sosMine} onTrigger={triggerSOS} onClear={clearSOS} />
              <Text variant="tiny" tone="faint" center style={styles.sosHint}>
                Hold for a second · lets a pocket tap do nothing
              </Text>
            </View>
          </Animated.View>

          {/* Not linked yet: this device is still showing sample data */}
          {linkStatus === 'signed-out' || linkStatus === 'removed' ? (
            <LinkCard onPress={() => (router.push as any)('/link-device')} label="Link this device to your family" style={styles.gapLg}>
              <View style={[styles.family, { backgroundColor: colors.success }]}>
                <Feather name="link" size={20} color="#FFFFFF" />
              </View>
              <View style={{ flex: 1 }}>
                <Text variant="title">Link to your family</Text>
                <Text variant="small" tone="muted">
                  Enter the code from your parent’s phone
                </Text>
              </View>
            </LinkCard>
          ) : null}

          {/* Family chat */}
          <LinkCard
            onPress={() => (router.push as any)('/messages')}
            label={lastMessage ? `Message family. Last message: ${lastMessage.text}` : 'Message family'}
            style={styles.gapLg}>
            <View style={[styles.family, { backgroundColor: colors.primary }]}>
              <Feather name="users" size={20} color={colors.onPrimary} />
            </View>
            <View style={styles.flex}>
              <View style={styles.titleRow}>
                <Text variant="title" numberOfLines={1} style={styles.flex}>
                  Message family
                </Text>
                {lastMessage && (
                  <Text variant="tiny" tone="faint">
                    {timeOf(lastMessage)}
                  </Text>
                )}
              </View>
              <Text variant="small" tone="muted" numberOfLines={1}>
                {lastMessage
                  ? `${lastMessage.from === 'child' ? 'You' : PARENTS_NAME}: ${lastMessage.text}`
                  : `Say hi to ${PARENTS_NAME}`}
              </Text>
            </View>
          </LinkCard>

          {live && paused && link.role === 'child' && link.familyId && link.childId && link.account && <ParentUnlock key={link.childId} parent={false} family={link.familyId} child={link.childId} uid={link.account.uid} />}
          {live && device && <TopApps key={childSelf.id} />}
          {/* Apps */}
          <Text variant="h3" style={styles.sectionTitle}>
            {appsHeading}
          </Text>
          <View style={[styles.appCard, { backgroundColor: colors.surface, borderColor: colors.border }, shadow(1)]}>
            {live && (
              <View style={[styles.appNote, { backgroundColor: colors.surfaceAlt }]}>
                <Feather name="info" size={14} color={colors.textMuted} />
                <Text variant="small" tone="muted" style={styles.flex}>
                  The tiles below are examples. Your phone’s usage and managed rules are reported separately.
                </Text>
              </View>
            )}
            {(paused || outOfTime) && !live && (
              <View style={[styles.appNote, { backgroundColor: colors.surfaceAlt }]}>
                <Feather name={paused ? 'moon' : 'clock'} size={14} color={colors.textMuted} />
                <Text variant="small" tone="muted" style={styles.flex}>
                  {paused
                    ? 'These open again when your family resumes your device.'
                    : 'These open again when your family adds more time.'}
                </Text>
              </View>
            )}
            <View style={styles.appGrid}>
              {apps.map((a) => (
                <AppTile key={a.id} app={a} state={paused ? 'paused' : outOfTime ? 'spent' : 'open'} live={live} />
              ))}
            </View>
            {apps.length === 0 && (
              <Text variant="small" tone="faint" center>
                No apps are open right now
              </Text>
            )}
          </View>

          {blockedCount > 0 && (
            <Pressable
              onPress={() => (router.push as any)('/unlock-request')}
              accessibilityRole="button"
              accessibilityLabel={`${blockedCount} ${blockedCount === 1 ? 'app is' : 'apps are'} blocked. Ask to unlock`}
              style={({ pressed }) => [styles.blocked, pressed && styles.pressed]}>
              <Feather name="lock" size={14} color={colors.textMuted} />
              <Text variant="small" tone="muted" style={styles.flex}>
                {blockedCount} {blockedCount === 1 ? 'app is' : 'apps are'} blocked
              </Text>
              <Text variant="smallStrong" tone="primary">
                Ask to unlock
              </Text>
              <Feather name="chevron-right" size={16} color={colors.primary} />
            </Pressable>
          )}

          {/* Transparency */}
          <LinkCard
            onPress={() => (router.push as any)('/transparency')}
            label="See exactly what Haven shares with your family"
            style={styles.gapLg}>
            <Feather name="eye" size={18} color={colors.success} />
            <Text variant="small" tone="muted" style={styles.flex}>
              See exactly what Haven shares with your family
            </Text>
          </LinkCard>
        </ScrollView>
      </SafeAreaView>
      <Toast message={toast.message} />
    </View>
  );
}

function QuickAction({
  icon,
  label,
  hint,
  color,
  confirmed = false,
  onPress,
}: {
  icon: FeatherName;
  label: string;
  hint?: string;
  color: string;
  /** Draws the tile in its "done" look. Presses still reach `onPress`, which decides what to do. */
  confirmed?: boolean;
  onPress: () => void;
}) {
  const { colors } = useTheme();
  return (
    <PressableScale
      onPress={onPress}
      accessibilityLabel={label}
      accessibilityHint={hint}
      style={[
        styles.qa,
        shadow(1),
        {
          backgroundColor: confirmed ? colors.successSoft : colors.surface,
          borderColor: confirmed ? colors.success : colors.border,
          borderWidth: confirmed ? 1 : StyleSheet.hairlineWidth,
        },
      ]}>
      <View style={[styles.qaIcon, { backgroundColor: confirmed ? color : color + '1F' }]}>
        <Feather name={icon} size={22} color={confirmed ? colors.surface : color} />
      </View>
      <Text variant="smallStrong" numberOfLines={1}>
        {label}
      </Text>
      </PressableScale>
      );
      }

/** A translucent pill button for the gradient hero. */
function HeroButton({ label, onPress }: { label: string; onPress: () => void }) {
  return (
    <PressableScale onPress={onPress} accessibilityLabel={label} style={styles.heroBtn}>
      <Feather name="plus-circle" size={16} color="#FFFFFF" />
      <Text variant="smallStrong" color="#FFFFFF">
        {label}
      </Text>
    </PressableScale>
  );
}

function AppTile({ app, state, live }: { app: ManagedApp; state: 'open' | 'paused' | 'spent'; live: boolean }) {
  const { colors } = useTheme();
  // In a real family only the agreed limit is known, not the time used.
  const appLeft = app.limitMin == null ? null : live ? app.limitMin : Math.max(0, app.limitMin - app.usedMin);
  const resting = state !== 'open' || appLeft === 0;
  const caption =
    state === 'paused' ? 'Paused' : state === 'spent' || appLeft === 0 ? "Time's up" : appLeft == null ? 'Anytime' : live ? `${fmtDuration(appLeft)} a day` : `${fmtDuration(appLeft)} left`;

  return (
    <View style={styles.appItem} accessible accessibilityRole="text" accessibilityLabel={`${app.name}, ${caption}`}>
      <View style={styles.appIconWrap}>
        <View style={[styles.appIcon, { backgroundColor: app.color + '22' }, resting && styles.appResting]}>
          <MaterialCommunityIcons name={app.icon as never} size={26} color={app.color} />
        </View>
        {state === 'paused' && (
          <View style={[styles.appLock, { backgroundColor: colors.surface, borderColor: colors.border }]}>
            <Feather name="lock" size={10} color={colors.textMuted} />
          </View>
        )}
      </View>
      <Text variant="tiny" tone={resting ? 'muted' : 'default'} numberOfLines={1} style={styles.appName}>
        {app.name}
      </Text>
      <Text variant="tiny" tone={resting ? 'faint' : 'muted'} numberOfLines={1}>
        {caption}
      </Text>
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1 },
  flex: { flex: 1 },
  content: { paddingHorizontal: spacing.xl, paddingBottom: spacing.huge },
  pressed: { opacity: 0.8 },
  gapMd: { marginTop: spacing.md },
  gapLg: { marginTop: spacing.lg },

  top: { flexDirection: 'row', alignItems: 'flex-end', gap: spacing.md, paddingTop: spacing.sm, paddingBottom: spacing.lg },
  pausedPill: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    paddingHorizontal: spacing.md,
    paddingVertical: 7,
    borderRadius: radius.pill,
    marginBottom: 6,
  },

  // Animation host: no layout of its own, it only carries the hero's rise-in.
  heroSlot: { borderRadius: radius.card },
  hero: { alignItems: 'center', padding: spacing.xl, borderRadius: radius.card, ...shadow(2) },
  sosCard: {
    marginTop: spacing.lg,
    padding: spacing.lg,
    borderRadius: radius.card,
    borderWidth: StyleSheet.hairlineWidth,
    gap: spacing.lg,
    ...shadow(2),
  },
  sosCopy: { alignItems: 'center', gap: spacing.xs },
  sosTitleRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  sosDot: { width: 8, height: 8, borderRadius: 999 },
  sosBody: { textAlign: 'center', maxWidth: 320 },
  sosAction: { alignItems: 'center', gap: spacing.sm },
  sosHint: { maxWidth: 230 },
  ring: { width: 150, height: 150, alignItems: 'center', justifyContent: 'center' },
  ringCenter: { position: 'absolute', alignItems: 'center' },
  heroUsed: { marginTop: spacing.md },
  moon: {
    width: 68,
    height: 68,
    borderRadius: radius.pill,
    backgroundColor: 'rgba(255,255,255,0.14)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  heroTitle: { marginTop: spacing.md },
  heroBody: { marginTop: 4, maxWidth: 290 },
  heroChip: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    marginTop: spacing.md,
    paddingHorizontal: spacing.md,
    paddingVertical: 6,
    borderRadius: radius.pill,
    backgroundColor: 'rgba(255,255,255,0.14)',
  },
  heroBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    marginTop: spacing.md,
    paddingHorizontal: spacing.lg,
    height: 42,
    borderRadius: radius.pill,
    backgroundColor: 'rgba(255,255,255,0.22)',
  },

  actions: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.lg },
  qa: { flex: 1, alignItems: 'center', gap: 8, paddingVertical: spacing.lg, paddingHorizontal: spacing.xs, borderRadius: radius.lg },
  qaIcon: { width: 46, height: 46, borderRadius: radius.pill, alignItems: 'center', justifyContent: 'center' },

  family: { width: 44, height: 44, borderRadius: radius.pill, alignItems: 'center', justifyContent: 'center' },
  titleRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  tile: { width: 44, height: 44, borderRadius: radius.md, alignItems: 'center', justifyContent: 'center' },

  sectionTitle: { marginTop: spacing.xl, marginBottom: spacing.md },
  appCard: {
    paddingVertical: spacing.lg,
    paddingHorizontal: spacing.sm,
    borderRadius: radius.card,
    borderWidth: StyleSheet.hairlineWidth,
    gap: spacing.lg,
  },
  appNote: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    marginHorizontal: spacing.sm,
    padding: spacing.md,
    borderRadius: radius.md,
  },
  appGrid: { flexDirection: 'row', flexWrap: 'wrap', rowGap: spacing.lg },
  appItem: { width: '25%', alignItems: 'center', paddingHorizontal: 2 },
  appIconWrap: { width: 56, height: 56 },
  appIcon: { width: 56, height: 56, borderRadius: radius.lg, alignItems: 'center', justifyContent: 'center' },
  appResting: { opacity: 0.45 },
  appLock: {
    position: 'absolute',
    right: -4,
    bottom: -4,
    width: 20,
    height: 20,
    borderRadius: radius.pill,
    borderWidth: StyleSheet.hairlineWidth,
    alignItems: 'center',
    justifyContent: 'center',
  },
  appName: { marginTop: 6 },

  blocked: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, paddingVertical: spacing.md, paddingHorizontal: spacing.xs },
});

function TopApps() {
  const [rows, setRows] = useState<AppUsage[]>([]);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('View today’s foreground usage on this phone.');
  async function refresh() {
    if (!device || busy) return;
    setBusy(true);
    try {
      const report = await device.readUsage();
      const top = report.apps.filter(app => app.ms > 0).sort((a, b) => b.ms - a.ms || a.label.localeCompare(b.label)).slice(0, 4);
      setRows(top);
      setMessage(top.length ? 'Measured ' + new Date(report.measuredAt).toLocaleString() : 'No foreground usage recorded today.');
    } catch {
      setRows([]);
      setMessage('Check Android Usage Access under Me, then try again.');
    } finally { setBusy(false); }
  }
  return <Card style={styles.gapLg}>
    <Text variant="title">My four most used apps</Text>
    <Text variant="small" tone="muted" accessibilityLiveRegion="polite">{message}</Text>
    {rows.map(app => <Text key={app.pkg}>{app.label} · {app.ms < 60000 ? 'Under 1 min' : fmtDuration(Math.floor(app.ms / 60000))}</Text>)}
    <Button label={busy ? 'Reading usage…' : 'Show today’s usage'} disabled={busy} onPress={refresh} />
  </Card>;
}
