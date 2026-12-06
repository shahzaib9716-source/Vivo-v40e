import { useCallback, useRef, useState, type ComponentRef } from 'react';
import { LinearGradient } from 'expo-linear-gradient';
import { router, useFocusEffect } from 'expo-router';
import { Pressable, ScrollView, View, StyleSheet } from 'react-native';
import { Feather } from '@expo/vector-icons';
import { SafeAreaView } from 'react-native-safe-area-context';

import Animated, { FadeInDown, FadeOutUp } from 'react-native-reanimated';

import { Avatar, Button, Card, IconBadge, IconChip, LiveDot, ProgressRing, SectionHeader, StatusBadge, Text } from '@/components/ui';
import { useStore, useNow, fmtDuration, agoOf, alertText, requestTitle, timeOf, updatedAgoOf } from '@/state/store';
import { decideExtraTime } from '@/sync/extraTime';
import { db } from '@/sync/remote';
import { useLink } from '@/sync/link';
import { categoryColors, radius, shadow, spacing, useTheme } from '@/theme';
import { OfflineBanner } from '@/components/OfflineBanner';

/** How many requests show before "Show all". */
const REQUEST_PREVIEW = 2;

function greeting() {
  const h = new Date().getHours();
  return h < 12 ? 'Good morning' : h < 18 ? 'Good afternoon' : 'Good evening';
}

export default function Dashboard() {
  const { colors } = useTheme();
  const {
    children,
    activeChild,
    activeChildId,
    setActiveChildId,
    live,
    requests,
    alerts,
    messages,
    pauseDevice,
    resumeDevice,
    grantBonus,
    resolveRequest,
  } = useStore();
  const link = useLink();
  const now = useNow();
  const [showAllRequests, setShowAllRequests] = useState(false);
  // A build with a server, on a device that is not in a family yet: everything below is sample data.
  const needsSetup = link.configured && link.role === null && link.status !== 'connecting';

  const pending = requests.filter((r) => r.status === 'pending');
  const visibleRequests = showAllRequests ? pending : pending.slice(0, REQUEST_PREVIEW);
  const unread = alerts.filter((a) => a.unread).length;
  const left = Math.max(0, activeChild.limitMin - activeChild.usedMin);
  const used = Math.min(1, activeChild.usedMin / activeChild.limitMin);
  const blocked = activeChild.apps.filter((a) => a.blocked).length;
  const firstName = activeChild.name.split(' ')[0];

  const thread = messages.filter((m) => m.childId === activeChildId);
  const lastMessage = thread.length > 0 ? thread[thread.length - 1] : null;
  /** Feed preview: the three alerts the store already keeps newest-first. */
  const recentAlerts = alerts.slice(0, 3);

  // After a request is resolved its card leaves and the next one slides into the same spot, so a
  // quick second tap would land on a different request. Ignore presses for half a second.
  const lastResolve = useRef(0);
  const requestsScrollRef = useRef<ComponentRef<typeof ScrollView>>(null);
  const requestsY = useRef(0);
  const [decision, setDecision] = useState('');
  const resolve = useCallback(async (id: string, childId: string, kind: string, approve: boolean) => {
    const now = Date.now();
    if (now - lastResolve.current < 500) return;
    lastResolve.current = now;
    if (!live || kind !== 'extra_time') {
      resolveRequest(id, approve);
      return;
    }
    if (!link.familyId || !link.account || link.role !== 'parent') {
      setDecision('Reconnect the parent account to answer this request.');
      return;
    }
    setDecision('Saving decision…');
    try {
      setDecision(await decideExtraTime(db(), link.familyId, childId, id, link.account.uid, approve));
    } catch {
      setDecision('Could not confirm the decision. Reconnect and retry.');
    }
    // setDecision is listed because the React Compiler infers it as a captured value;
    // a state setter's identity is stable, so listing it changes nothing at runtime.
  }, [resolveRequest, live, link.familyId, link.account, link.role, setDecision]);

  const [hello, setHello] = useState(greeting);
  useFocusEffect(
    useCallback(() => {
      setHello(greeting());
    }, []),
  );

  /** Display-only tone for the decision snackbar: busy / confirmed / needs attention. */
  const snackTone: 'busy' | 'ok' | 'warn' = decision.startsWith('Saving')
    ? 'busy'
    : /^(Time request|Already answered)/.test(decision)
      ? 'ok'
      : 'warn';

  return (
    <View style={{ flex: 1, backgroundColor: colors.bg }}>
      <SafeAreaView edges={['top']} style={{ flex: 1 }}>
        <ScrollView ref={requestsScrollRef} contentContainerStyle={{ paddingBottom: spacing.huge }} showsVerticalScrollIndicator={false}>
          {/* Top bar */}
          <View style={styles.topbar}>
            <View>
              <Text variant="small" tone="muted">
                {hello}
              </Text>
              <View style={styles.titleRow}>
                <Text variant="h1">Your family</Text>
                {/* Sample data until a family is linked; then only what the phones report. */}
                <StatusBadge label={live ? 'Live' : 'Preview'} tone={live ? 'live' : 'preview'} dot={live} />
              </View>
            </View>
            {/* Weakness #5: even the bell gets a 11px label under the glyph. */}
            <View style={styles.bellWrap}>
              <IconChip
                name="bell"
                family="feather"
                color={colors.violet}
                size={40}
                label="Alerts"
                onPress={() => (router.push as any)('/notifications')}
                accessibilityLabel={unread > 0 ? `Notifications, ${unread} unread` : 'Notifications'}
              />
              {unread > 0 && <View style={[styles.dot, { backgroundColor: colors.coral }]} />}
            </View>
          </View>

          <OfflineBanner style={{ marginHorizontal: spacing.xl, marginBottom: spacing.lg }} />

          {/* Not in a family yet: say so, and offer the real setup. */}
          {needsSetup && (
            <View style={styles.setupWrap}>
              <Card onPress={() => (router.push as any)('/account')} style={styles.setup}>
                <IconBadge name="user-plus" color={colors.primary} size={44} />
                <View style={styles.flex}>
                  <Text variant="title">{link.status === 'needs-family' ? 'Create your family' : 'Set up your family'}</Text>
                  <Text variant="small" tone="muted">
                    You are looking at sample data. {link.status === 'needs-family' ? 'Finish setting up to see your own family here.' : 'Sign in or create your parent account to start.'}
                  </Text>
                </View>
                <Feather name="chevron-right" size={20} color={colors.textFaint} />
              </Card>
            </View>
          )}

          {/* Child selector */}
          <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={styles.kids}>
            {children.map((c) => {
              const active = c.id === activeChildId;
              return (
                <Pressable
                  key={c.id}
                  onPress={() => setActiveChildId(c.id)}
                  accessibilityRole="button"
                  accessibilityState={{ selected: active }}
                  accessibilityLabel={c.name}
                  style={({ pressed }) => [styles.kid, pressed && styles.pressed]}>
                  <View style={[styles.kidAvatar, active && { borderColor: colors.primary }]}>
                    <Avatar name={c.name} size={56} />
                    {/* "Online" is only known in the sample data: nothing reports it in a real family. */}
                    {c.online && !live && <View style={[styles.online, { borderColor: colors.bg }]} />}
                  </View>
                  <Text variant="smallStrong" tone={active ? 'default' : 'muted'}>
                    {c.name.split(' ')[0]}
                  </Text>
                </Pressable>
              );
            })}
            <Pressable
              onPress={() => (router.push as any)('/pairing')}
              accessibilityRole="button"
              accessibilityLabel="Add a child"
              style={({ pressed }) => [styles.kid, pressed && styles.pressed]}>
              <View style={[styles.addKid, { borderColor: colors.border }]}>
                <Feather name="plus" size={22} color={colors.textMuted} />
              </View>
              <Text variant="smallStrong" tone="muted">
                Add
              </Text>
            </Pressable>
          </ScrollView>

          {/* Hero card */}
          <View style={{ paddingHorizontal: spacing.xl }}>
            {/* Sentra delta gradient: violet into indigo; bedtime falls back to the slate panel pair. */}
            <LinearGradient colors={activeChild.bedtime ? ['#2C3A55', '#16233A'] : ['#6155E0', '#4F46E5']} start={{ x: 0, y: 0 }} end={{ x: 1, y: 1 }} style={styles.hero}>
              <View style={styles.heroTop}>
                <View style={{ flex: 1 }}>
                  {/* Hero child card: avatar leads, name follows, status pulses live. */}
                  <View style={styles.heroId}>
                    <Avatar name={activeChild.name} size={46} />
                    <View style={styles.heroIdText}>
                      <Text variant="h2" color="#FFFFFF" numberOfLines={1}>
                        {firstName}
                      </Text>
                      <View style={styles.heroMeta}>
                        <Feather name="smartphone" size={13} color="rgba(255,255,255,0.8)" />
                        <Text variant="caption" color="rgba(255,255,255,0.85)" numberOfLines={1}>
                          {activeChild.deviceName || (live ? 'No phone linked yet' : '')}
                        </Text>
                      </View>
                    </View>
                  </View>
                  {live ? (
                    // A real family: only what the phones really report. Battery, place and time
                    // used are not read by this version, so they are not shown as if they were.
                    <View style={styles.chips}>
                      <HeroChip icon="check-circle" label={activeChild.checkInAt != null ? `Checked in ${updatedAgoOf(activeChild, now)}` : 'No check-in yet'} />
                      <HeroChip
                        icon={activeChild.bedtime ? 'moon' : 'circle'}
                        label={activeChild.bedtime ? (live ? 'Break requested' : 'Paused') : 'Active'}
                        pulse={!activeChild.bedtime}
                      />
                    </View>
                  ) : (
                    <View style={styles.chips}>
                      <HeroChip icon="battery" label={`${activeChild.battery}%`} />
                      <HeroChip icon="map-pin" label={activeChild.place} />
                      <HeroChip icon={activeChild.bedtime ? 'moon' : 'circle'} label={activeChild.bedtime ? (live ? 'Break requested' : 'Paused') : 'Active'} />
                    </View>
                  )}
                </View>
                <ProgressRing
                  progress={live ? 1 : used}
                  size={104}
                  stroke={11}
                  color="#FFFFFF"
                  track="rgba(255,255,255,0.25)"
                  label={fmtDuration(live ? activeChild.limitMin : left)}
                  sublabel={live ? 'a day' : 'left'}
                  centerColor="#FFFFFF"
                />
              </View>
              <View style={styles.heroActions}>
                {activeChild.bedtime ? (
                  <HeroBtn icon="play" label="Resume" onPress={() => resumeDevice(activeChildId)} />
                ) : (
                  <HeroBtn icon="pause" label={live ? 'Request screen break' : 'Pause device'} onPress={() => pauseDevice(activeChildId)} />
                )}
                <HeroBtn icon="plus-circle" label={live ? 'Limit +30 min' : 'Add 30 min'} onPress={() => grantBonus(activeChildId, 30)} />
              </View>
            </LinearGradient>
          </View>

          {/* Stat row */}
          <View style={styles.statRow}>
            {live ? (
              <MiniStat value={fmtDuration(activeChild.limitMin)} caption="Daily limit" color={colors.primary} icon="clock" onPress={() => router.push("/screen-time")} />
            ) : (
              <MiniStat value={fmtDuration(activeChild.usedMin)} caption="Used today" color={colors.primary} icon="clock" onPress={() => router.push("/screen-time")} />
            )}
            <MiniStat value={`${blocked}`} caption={live ? "App rules" : "Apps blocked"} color={colors.accent} icon="slash" onPress={() => router.push("/app-limits")} />
            <MiniStat value={`${pending.length}`} caption="Requests" color={colors.warning} icon="inbox" onPress={() => requestsScrollRef.current?.scrollTo({ y: requestsY.current, animated: true })} />
          </View>

          {/* Messages shortcut */}
          <View style={styles.messages}>
            <Card
              onPress={() => (router.push as any)(`/messages?childId=${activeChildId}`)}
              style={styles.messageCard}>
              <IconBadge name="message-circle" color={colors.primary} size={44} />
              <View style={styles.flex}>
                <Text variant="title" numberOfLines={1}>
                  Messages with {firstName}
                </Text>
                <Text variant="small" tone="muted" numberOfLines={1}>
                  {lastMessage ? `${lastMessage.from === 'parent' ? 'You' : firstName}: ${lastMessage.text}` : `Say hello to ${firstName}`}
                </Text>
              </View>
              {lastMessage && (
                <Text variant="tiny" tone="faint">
                  {timeOf(lastMessage)}
                </Text>
              )}
              <Feather name="chevron-right" size={20} color={colors.textFaint} />
            </Card>
          </View>

          {/* Pending requests */}
          <View style={styles.section} onLayout={(event) => { requestsY.current = event.nativeEvent.layout.y; }}>
            <SectionHeader
              kicker="Requests"
              title="Needs your approval"
              size="sm"
              actionLabel={pending.length > REQUEST_PREVIEW ? (showAllRequests ? 'Show less' : `Show all ${pending.length}`) : undefined}
              onAction={() => setShowAllRequests((all) => !all)}
            />
            {live && pending.some((r) => r.kind === 'extra_time') ? (
              <Text variant="lead" tone="secondary" numberOfLines={2} style={{ marginBottom: spacing.sm }}>
                Approving extra time raises the daily limit by that much, until you lower it again.
              </Text>
            ) : null}
            {pending.length === 0 ? (
              <View style={[styles.caughtUp, { backgroundColor: colors.surface, borderColor: colors.border }]}>
                <View style={[styles.caughtUpIcon, { backgroundColor: colors.successSoft }]}>
                  <Feather name="check" size={18} color={colors.success} />
                </View>
                <View style={styles.flex}>
                  <Text variant="smallStrong">All caught up</Text>
                  <Text variant="small" tone="muted">
                    New requests from your children show up here.
                  </Text>
                </View>
              </View>
            ) : (
              visibleRequests.map((r) => {
                const kid = children.find((c) => c.id === r.childId);
                return (
                  <Card key={r.id} style={{ marginBottom: spacing.sm }}>
                    <View style={{ flexDirection: 'row', alignItems: 'center', gap: spacing.md }}>
                      {kid && <Avatar name={kid.name} size={40} />}
                      <View style={{ flex: 1 }}>
                        <Text variant="title">{requestTitle(r, kid)}</Text>
                        <Text variant="small" tone="muted">
                          {kid?.name.split(' ')[0]} · {agoOf(r, now)}
                        </Text>
                      </View>
                    </View>
                    <View style={{ flexDirection: 'row', gap: spacing.sm, marginTop: spacing.md }}>
                      <Button label="Approve" size="sm" onPress={() => resolve(r.id, r.childId, r.kind, true)} style={{ flex: 1 }} />
                      <Button label="Decline" size="sm" variant="secondary" onPress={() => resolve(r.id, r.childId, r.kind, false)} style={{ flex: 1 }} />
                    </View>
                  </Card>
                );
              })
            )}
          </View>

          {/* Quick controls */}
          <View style={styles.section}>
            <SectionHeader kicker="Jump to" title="Quick controls" size="sm" actionLabel="All" onAction={() => (router.push as any)('/(parent)/controls')} />
            {/* Weakness #9: one tinted chip colour per category, so the grid is scan-able at a glance. */}
            <View style={styles.grid}>
              <QuickTile
                icon="clock"
                label="Screen Time"
                subtitle="Daily limit and usage"
                badge={live ? 'Live' : 'Preview'}
                badgeTone={live ? 'live' : 'preview'}
                color={colors.violet}
                onPress={() => (router.push as any)('/screen-time')}
              />
              <QuickTile
                icon="message-circle"
                label="Messages"
                subtitle={`Chat with ${firstName}`}
                badge={live ? 'Live' : 'Preview'}
                badgeTone={live ? 'live' : 'preview'}
                color={colors.cyan}
                onPress={() => (router.push as any)('/messages')}
              />
              <QuickTile
                icon="eye"
                label="Monitoring"
                subtitle="Notifications and typed text"
                badge={live ? 'Live' : 'Preview'}
                badgeTone={live ? 'live' : 'preview'}
                color={categoryColors.calls}
                onPress={() => (router.push as any)('/(parent)/monitoring')}
              />
              {/* The filter switches are not sent to the device in this build, so they stay preview. */}
              <QuickTile
                icon="globe"
                label="Web Filter"
                subtitle="Sites and categories"
                badge="Preview"
                badgeTone="preview"
                color={categoryColors.web}
                onPress={() => (router.push as any)('/web-filter')}
              />
              <QuickTile
                icon="map-pin"
                label="Location"
                subtitle="Map, places and history"
                badge={live ? 'Live' : 'Preview'}
                badgeTone={live ? 'live' : 'preview'}
                color={categoryColors.location}
                onPress={() => (router.push as any)('/(parent)/location')}
              />
              <QuickTile
                icon="grid"
                label="App Limits"
                subtitle="Per-app time and rules"
                badge={live ? 'Limited' : 'Preview'}
                badgeTone={live ? 'limited' : 'preview'}
                color={categoryColors.apps}
                onPress={() => (router.push as any)('/app-limits')}
              />
            </View>
          </View>

          {/* Spec: an activity feed preview at the bottom — the last three alerts, newest first. */}
          <View style={styles.section}>
            <SectionHeader
              kicker="Activity"
              title="Recent activity"
              size="sm"
              actionLabel="See all"
              onAction={() => (router.push as any)('/notifications')}
            />
            {recentAlerts.length === 0 ? (
              <Card style={styles.feedCard}>
                <IconChip name="bell" color={colors.violet} size={40} />
                <View style={styles.flex}>
                  <Text variant="title">No alerts yet</Text>
                  <Text variant="small" tone="muted" numberOfLines={2}>
                    Arrivals, screen limits and safety alerts land here as they happen.
                  </Text>
                </View>
              </Card>
            ) : (
              recentAlerts.map((a) => {
                const feed = alertText(a, children, live);
                return (
                  <Card
                    key={a.id}
                    onPress={() => (router.push as any)('/notifications')}
                    style={styles.feedCard}>
                    <IconBadge name={feed.icon} color={feed.color} size={40} />
                    <View style={styles.flex}>
                      <Text variant="title" numberOfLines={1}>
                        {feed.title}
                      </Text>
                      <Text variant="small" tone="muted" numberOfLines={1}>
                        {feed.body}
                      </Text>
                    </View>
                    <View style={styles.feedMeta}>
                      <Text variant="tiny" tone="faint">
                        {agoOf(a, now, true)}
                      </Text>
                      {a.unread && <View style={[styles.feedDot, { backgroundColor: colors.violet }]} />}
                    </View>
                  </Card>
                );
              })
            )}
          </View>
        </ScrollView>

        {/* Weakness #6: mutations speak back. Every save/decision lands in a dismissible
            snackbar above the tab bar instead of a silent no-op. */}
        {!!decision && (
          <Animated.View
            entering={FadeInDown.duration(240)}
            exiting={FadeOutUp.duration(180)}
            accessibilityLiveRegion="polite"
            style={[styles.snack, { backgroundColor: colors.surfaceAlt, borderColor: colors.border, ...shadow(2) }]}>
            <Feather
              name={snackTone === 'ok' ? 'check-circle' : snackTone === 'busy' ? 'clock' : 'alert-triangle'}
              size={18}
              color={snackTone === 'ok' ? colors.liveGlow : snackTone === 'busy' ? colors.cyan : colors.coral}
            />
            <Text variant="small" tone="secondary" numberOfLines={2} style={styles.snackText}>
              {decision}
            </Text>
            <Pressable
              onPress={() => setDecision('')}
              hitSlop={10}
              accessibilityRole="button"
              accessibilityLabel="Dismiss message"
              style={({ pressed }) => pressed && styles.pressed}>
              <Feather name="x" size={17} color={colors.textMuted} />
            </Pressable>
          </Animated.View>
        )}
      </SafeAreaView>
    </View>
  );
}

function HeroChip({ icon, label, pulse }: { icon: keyof typeof Feather.glyphMap; label: string; pulse?: boolean }) {
  return (
    <View style={styles.heroChip}>
      {/* Status chips pulse when the family is live (weakness #4: states are felt, not read). */}
      {pulse ? <LiveDot size={7} halo={false} label={`Status: ${label}, live`} /> : <Feather name={icon} size={12} color="#FFFFFF" />}
      <Text variant="tiny" color="#FFFFFF">
        {label}
      </Text>
    </View>
  );
}

function HeroBtn({ icon, label, onPress }: { icon: keyof typeof Feather.glyphMap; label: string; onPress: () => void }) {
  return (
    <Pressable onPress={onPress} accessibilityRole="button" style={({ pressed }) => [styles.heroBtn, pressed && { opacity: 0.8 }]}>
      <Feather name={icon} size={16} color="#FFFFFF" />
      <Text variant="smallStrong" color="#FFFFFF">
        {label}
      </Text>
    </Pressable>
  );
}

function MiniStat({ value, caption, color, icon, onPress }: { value: string; caption: string; color: string; icon: keyof typeof Feather.glyphMap; onPress: () => void }) {
  const { colors } = useTheme();
  return (
    <Pressable onPress={onPress} accessibilityRole="button" accessibilityLabel={`${caption}: ${value}`} style={({ pressed }) => [styles.miniStat, { backgroundColor: colors.surface, borderColor: colors.border }, pressed && styles.pressed]}>
      <Feather name={icon} size={16} color={color} />
      <Text variant="h3" style={{ marginTop: 4 }}>
        {value}
      </Text>
      <Text variant="tiny" tone="muted">
        {caption}
      </Text>
    </Pressable>
  );
}

function QuickTile({
  icon,
  label,
  subtitle,
  badge,
  badgeTone,
  color,
  onPress,
}: {
  icon: keyof typeof Feather.glyphMap;
  label: string;
  subtitle: string;
  badge: string;
  badgeTone: 'live' | 'preview' | 'limited';
  color: string;
  onPress: () => void;
}) {
  const { colors } = useTheme();
  return (
    <Pressable
      onPress={onPress}
      accessibilityRole="button"
      accessibilityLabel={`${label}. ${subtitle}. ${badge}.`}
      style={({ pressed }) => [styles.quick, { backgroundColor: colors.surface, borderColor: colors.border, ...shadow(1) }, pressed && { opacity: 0.9, transform: [{ scale: 0.98 }] }]}>
      <View style={styles.quickTop}>
        <IconChip name={icon} color={color} size={40} />
        <StatusBadge label={badge} tone={badgeTone} />
      </View>
      <Text variant="smallStrong" style={{ marginTop: spacing.md }}>
        {label}
      </Text>
      <Text variant="tiny" tone="muted" style={{ marginTop: 2 }}>
        {subtitle}
      </Text>
    </Pressable>
  );
}



const styles = StyleSheet.create({
  flex: { flex: 1 },
  pressed: { opacity: 0.7 },
  topbar: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingHorizontal: spacing.xl, paddingTop: spacing.sm, paddingBottom: spacing.md },
  titleRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, marginTop: 2 },
  bellWrap: { alignItems: 'center' },
  dot: { position: 'absolute', top: -1, right: 2, width: 10, height: 10, borderRadius: 999, borderWidth: 1.5 },

  setupWrap: { paddingHorizontal: spacing.xl, paddingBottom: spacing.lg },
  setup: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  kids: { paddingHorizontal: spacing.xl, gap: spacing.lg, paddingBottom: spacing.lg },
  kid: { alignItems: 'center', gap: 6 },
  kidAvatar: { padding: 2, borderRadius: 999, borderWidth: 2, borderColor: 'transparent' },
  online: { position: 'absolute', bottom: 2, right: 2, width: 14, height: 14, borderRadius: 999, backgroundColor: '#16B981', borderWidth: 2 },
  addKid: { width: 56, height: 56, borderRadius: 999, borderWidth: 1.5, borderStyle: 'dashed', alignItems: 'center', justifyContent: 'center' },
  hero: { borderRadius: radius.card, padding: spacing.xl, ...shadow(2) },
  heroTop: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  heroId: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  heroIdText: { flex: 1 },
  heroMeta: { flexDirection: 'row', alignItems: 'center', gap: 5, marginTop: 4 },
  chips: { flexDirection: 'row', flexWrap: 'wrap', gap: 6, marginTop: spacing.md },
  heroChip: { flexDirection: 'row', alignItems: 'center', gap: 4, backgroundColor: 'rgba(255,255,255,0.18)', paddingHorizontal: 9, paddingVertical: 5, borderRadius: 999 },
  heroActions: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.lg },
  heroBtn: { flex: 1, flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 6, backgroundColor: 'rgba(255,255,255,0.18)', paddingVertical: 12, borderRadius: radius.md },
  statRow: { flexDirection: 'row', gap: spacing.sm, paddingHorizontal: spacing.xl, marginTop: spacing.lg },
  miniStat: { flex: 1, alignItems: 'center', paddingVertical: spacing.md, borderRadius: radius.lg, borderWidth: StyleSheet.hairlineWidth, gap: 1 },
  messages: { paddingHorizontal: spacing.xl, marginTop: spacing.sm },
  messageCard: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  section: { paddingHorizontal: spacing.xl, marginTop: spacing.xl },
  feedCard: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, marginBottom: spacing.sm },
  feedMeta: { alignItems: 'flex-end', gap: 5 },
  feedDot: { width: 8, height: 8, borderRadius: 999 },
  snack: {
    position: 'absolute',
    left: spacing.xl,
    right: spacing.xl,
    bottom: spacing.lg,
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    paddingVertical: spacing.md,
    paddingHorizontal: spacing.lg,
    borderRadius: radius.lg,
    borderWidth: StyleSheet.hairlineWidth,
    zIndex: 20,
  },
  snackText: { flex: 1 },
  caughtUp: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, padding: spacing.lg, borderRadius: radius.lg, borderWidth: StyleSheet.hairlineWidth },
  caughtUpIcon: { width: 36, height: 36, borderRadius: 999, alignItems: 'center', justifyContent: 'center' },
  grid: { flexDirection: 'row', flexWrap: 'wrap', gap: spacing.sm },
  quick: { width: '48%', flexGrow: 1, padding: spacing.lg, borderRadius: radius.lg, borderWidth: StyleSheet.hairlineWidth },
  quickTop: { flexDirection: 'row', alignItems: 'flex-start', justifyContent: 'space-between', gap: spacing.xs },
});

