import { useEffect, useMemo, useState } from 'react';
import { FlatList, Pressable, StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';
import { router } from 'expo-router';

import { Screen, Header, Card, EmptyState, Skeleton, StatusBadge, Text } from '@/components/ui';
import { useStore } from '@/state/store';
import { useLink } from '@/sync/link';
import { subscribeMonitoring, type MonitorEntry } from '@/sync/monitorUpload';
import { radius, shadow, spacing, useTheme } from '@/theme';

/**
 * Monitoring (P1) — the parent's window on the child's on-device activity, the Pinardin
 * "notifications + typed texts" pair in one screen: mirrored notifications and captured
 * typing, live, newest first, watchword hits highlighted.
 */
type Tab = 'all' | 'notif' | 'typed' | 'hits';

export default function Monitoring() {
  const { colors } = useTheme();
  const link = useLink();
  const { activeChildId } = useStore();
  const [tab, setTab] = useState<Tab>('all');
  const [entries, setEntries] = useState<MonitorEntry[]>([]);
  const [live, setLive] = useState(false);

  const childId = link.childId ?? (link.role === 'parent' ? activeChildId : null);
  const familyId = link.familyId;

  useEffect(() => {
    if (link.status !== 'linked' || !familyId || !childId) {
      const clear = setTimeout(() => { setEntries([]); setLive(false); }, 0);
      return () => clearTimeout(clear);
    }
    const stop = subscribeMonitoring(familyId, childId, (rows) => {
      setEntries(rows);
      setLive(true);
    });
    return stop;
  }, [link.status, familyId, childId]);

  const shown = useMemo(() => {
    if (tab === 'all') return entries;
    if (tab === 'hits') return entries.filter((e) => e.hit);
    return entries.filter((e) => e.kind === tab);
  }, [entries, tab]);

  const TABS: { key: Tab; label: string }[] = [
    { key: 'all', label: 'All' },
    { key: 'notif', label: 'Notifications' },
    { key: 'typed', label: 'Typed' },
    { key: 'hits', label: 'Word hits' },
  ];

  return (
    <Screen>
      <Header
        back
        title="Monitoring"
        subtitle={live ? 'Live from the child device' : link.status === 'linked' ? 'Waiting for the child device…' : 'Notifications and typed text from the child phone'}
        right={<StatusBadge dot={live} tone={live ? 'live' : 'preview'} label={live ? 'Live' : 'Preview'} />}
      />

      {/* Weakness #4: the active tab is a filled pill on a sunken track, not a text weight. */}
      <View style={[styles.tabs, { backgroundColor: colors.surfaceSunken }]} accessibilityRole="tablist">
        {TABS.map(({ key, label }) => (
          <Pressable
            key={key}
            onPress={() => setTab(key)}
            accessibilityRole="tab"
            accessibilityState={{ selected: tab === key }}
            style={({ pressed }) => [
              styles.tab,
              tab === key && [styles.tabActive, { backgroundColor: colors.primaryFill }],
              pressed && tab !== key && { opacity: 0.6 },
            ]}>
            <Text variant="smallStrong" color={tab === key ? '#FFFFFF' : colors.textMuted}>
              {label}
            </Text>
            {key === 'hits' && entries.some((e) => e.hit) && (
              <View style={[styles.tabDot, { backgroundColor: tab === key ? '#FFFFFF' : colors.warning }]} />
            )}
          </Pressable>
        ))}
      </View>

      {(tab === 'hits' || tab === 'all') && entries.some((e) => e.hit) && (
        <Card style={[styles.notice, { backgroundColor: colors.surfaceAlt }]}>
          <Feather name="alert-triangle" size={16} color={colors.warning} />
          <Text variant="small" tone="muted" style={styles.noticeText}>
            Highlighted entries matched a word your family watches for.
          </Text>
        </Card>
      )}

      <FlatList
        data={shown}
        keyExtractor={(e) => e.id}
        ListEmptyComponent={
          // Linked, but nothing has come back yet: show the shape of the list while it loads.
          link.status === 'linked' && !live ? (
            <View style={styles.empty} accessibilityLiveRegion="polite" accessibilityLabel="Waiting for the child device">
              <Skeleton height={78} style={styles.skeletonRow} />
              <Skeleton height={78} style={styles.skeletonRow} />
              <Skeleton height={78} style={styles.skeletonRow} />
              <Text variant="small" tone="muted" center style={{ marginTop: spacing.sm }}>
                Waiting for the child device…
              </Text>
            </View>
          ) : (
            // Weakness #3: an empty state that explains itself and offers the next step.
            <EmptyState
              icon={live ? 'inbox' : 'smartphone'}
              color={live ? colors.liveGlow : colors.primary}
              title={live ? 'All quiet' : 'No device linked yet'}
              body={
                live
                  ? 'Nothing captured yet — notifications and typed text appear here, newest first.'
                  : 'Link the child device to follow its notifications and watchword hits here.'
              }
              ctaLabel={live ? 'Back to the dashboard' : 'Pair child device'}
              onCta={() => (router.push as any)(live ? '/(parent)/dashboard' : '/pairing')}
            />
          )
        }
        renderItem={({ item }) => (
          // Weakness #9-adjacent: watchword hits glow amber, so a hit reads before its text does.
          <Card
            style={[
              styles.item,
              item.hit && {
                backgroundColor: colors.warningSoft,
                borderColor: colors.warning,
                shadowColor: colors.warning,
                shadowOpacity: 0.32,
                shadowRadius: 12,
                shadowOffset: { width: 0, height: 4 },
                elevation: 6,
              },
            ]}>
            <View style={styles.head}>
              <Feather
                name={item.kind === 'typed' ? 'type' : 'inbox'}
                size={16}
                color={item.kind === 'typed' ? colors.primary : colors.textMuted}
              />
              <Text variant="smallStrong" style={styles.app}>
                {appNameOf(item.pkg)}
              </Text>
              {item.hit && (
                <View style={[styles.badge, { backgroundColor: colors.warning }]}>
                  <Text variant="tiny" color="#FFFFFF">WORD</Text>
                </View>
              )}
              <Text variant="tiny" tone="muted" style={styles.when}>
                {shortWhen(item.at)}
              </Text>
            </View>
            {!!item.title && item.title !== item.text && (
              <Text variant="smallStrong">{item.title}</Text>
            )}
            <Text variant="small" tone="muted" numberOfLines={3}>
              {item.text}
            </Text>
          </Card>
        )}
      />
    </Screen>
  );
}

/** "com.whatsapp" → "Whatsapp" (good enough without an app-label catalogue). */
function appNameOf(pkg: string): string {
  const short = pkg.split('.').pop() ?? pkg;
  return short.charAt(0).toUpperCase() + short.slice(1);
}

function shortWhen(ms: number): string {
  if (!ms) return '';
  const mins = Math.round((Date.now() - ms) / 60_000);
  if (mins < 1) return 'now';
  if (mins < 60) return `${mins}m`;
  const hours = Math.round(mins / 60);
  if (hours < 24) return `${hours}h`;
  return `${Math.round(hours / 24)}d`;
}

const styles = StyleSheet.create({
  tabs: { flexDirection: 'row', gap: 4, padding: 3, borderRadius: radius.pill, marginBottom: spacing.md },
  tab: {
    flex: 1, minHeight: 40, paddingHorizontal: spacing.sm,
    flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 6,
    borderRadius: radius.pill,
  },
  tabActive: shadow(1),
  tabDot: { width: 6, height: 6, borderRadius: radius.pill },
  notice: { flexDirection: 'row', gap: spacing.sm, alignItems: 'center', marginHorizontal: spacing.xl, marginBottom: spacing.sm },
  noticeText: { flex: 1 },
  empty: { marginHorizontal: spacing.xl, marginTop: spacing.lg, alignItems: 'center' },
  skeletonRow: { marginBottom: spacing.sm },
  item: { marginHorizontal: spacing.xl, marginBottom: spacing.sm, gap: spacing.xs },
  head: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  app: { flex: 1 },
  when: {},
  badge: { borderRadius: radius.pill, paddingHorizontal: spacing.sm, paddingVertical: 2 },
});
