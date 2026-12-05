import { useEffect, useMemo, useState } from 'react';
import { FlatList, Pressable, StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { Screen, Header, Card, IconBadge, Skeleton, StatusBadge, Text } from '@/components/ui';
import { useStore } from '@/state/store';
import { useLink } from '@/sync/link';
import { subscribeMonitoring, type MonitorEntry } from '@/sync/monitorUpload';
import { radius, spacing, useTheme } from '@/theme';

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

      <View style={styles.tabs} accessibilityRole="tablist">
        {TABS.map(({ key, label }) => (
          <Pressable
            key={key}
            onPress={() => setTab(key)}
            accessibilityRole="tab"
            accessibilityState={{ selected: tab === key }}
            style={[
              styles.tab,
              { borderColor: tab === key ? colors.primary : colors.border },
              tab === key && { backgroundColor: colors.primary },
            ]}>
            <Text variant="smallStrong" color={tab === key ? '#FFFFFF' : colors.textMuted}>
              {label}
            </Text>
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
            <Card style={styles.empty}>
              <IconBadge
                name={live ? 'inbox' : 'smartphone'}
                color={live ? colors.success : colors.primary}
                size={44}
              />
              <Text variant="title" center style={{ marginTop: spacing.md }}>
                {live ? 'All quiet' : 'No device linked yet'}
              </Text>
              <Text variant="small" tone="muted" center style={{ marginTop: spacing.xs }}>
                {live
                  ? 'Nothing captured yet. Notifications and typed text appear here, newest first, as the child uses the phone.'
                  : 'Link the child device to follow its notifications and watchword hits here.'}
              </Text>
            </Card>
          )
        }
        renderItem={({ item }) => (
          <Card style={[styles.item, item.hit && { borderColor: colors.warning }]}>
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
  tabs: { flexDirection: 'row', gap: spacing.sm, paddingHorizontal: spacing.xl, marginBottom: spacing.md },
  tab: {
    paddingHorizontal: spacing.md, paddingVertical: spacing.xs + 2,
    borderRadius: radius.pill, borderWidth: StyleSheet.hairlineWidth,
  },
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
