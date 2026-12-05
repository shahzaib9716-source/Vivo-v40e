import { useEffect, useState } from 'react';
import { Pressable, ScrollView, StyleSheet, TextInput, View } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { Card, EmptyState, Header, IconChip, Screen, Text } from '@/components/ui';
import { alertText, useStore, agoOf, useNow, type Alert } from '@/state/store';
import { radius, spacing, useTheme } from '@/theme';

type Kind = 'location' | 'screen' | 'safety';
type Filter = 'all' | Kind;

const FILTERS: { key: Filter; label: string; empty: string; icon: keyof typeof Feather.glyphMap }[] = [
  { key: 'all', label: 'All', empty: 'No notifications yet', icon: 'bell' },
  { key: 'location', label: 'Location', empty: 'No location alerts yet', icon: 'map-pin' },
  { key: 'screen', label: 'Screen time', empty: 'No screen time alerts yet', icon: 'clock' },
  { key: 'safety', label: 'Safety', empty: 'No safety alerts yet', icon: 'shield' },
];

/** Feather icon names the store uses for each kind of alert. A Map, so odd names cannot hit Object's own keys. */
const KIND_BY_ICON = new Map<string, Kind>([
  ['map-pin', 'location'],
  ['navigation', 'location'],
  ['map', 'location'],
  ['home', 'location'],
  ['clock', 'screen'],
  ['moon', 'screen'],
  ['pause-circle', 'screen'],
  ['smartphone', 'screen'],
  ['alert-circle', 'safety'],
  ['alert-triangle', 'safety'],
  ['alert-octagon', 'safety'],
  ['shield', 'safety'],
  ['lock', 'safety'],
]);

/** Sorts an alert into a filter by its icon first, then by the wording of its title. */
function kindOf(a: Alert): Kind | null {
    const byIcon = KIND_BY_ICON.get(a.icon);
  if (byIcon) return byIcon;
  const title = a.title.toLowerCase();
  if (/\b(arrived|left|checked in|location|geofence)\b/.test(title)) return 'location';
  if (/\b(limit|screen time|paused|bedtime|minutes)\b/.test(title)) return 'screen';
  if (/\b(safety|blocked|report|alert)\b/.test(title)) return 'safety';
  return null;
}

/**
 * Notifications (parent). Spec reskin: filled filter chips, a sticky search bar over the long
 * list (weakness #10), an unread glow on what is still fresh (weakness #6), and a floating
 * "mark all as read" action. The screen still marks everything read when opened — that behaviour
 * is unchanged; the floating action just repeats it for alerts that arrive while it is open.
 *
 * Opening the screen marks everything as read, which clears the bell on the dashboard. The dots
 * stay for this visit, so it is still clear which alerts are new. Alerts that arrive while the
 * screen is open (a check-in) go through the same steps.
 */
export default function Notifications() {
  const { colors } = useTheme();
  const { alerts, markAlertsRead, children, live: inFamily } = useStore();
  const now = useNow();
  const [filter, setFilter] = useState<Filter>('all');
  const [query, setQuery] = useState('');

  const [fresh, setFresh] = useState<ReadonlySet<string>>(() => new Set(alerts.filter((a) => a.unread).map((a) => a.id)));
  const unreadKey = alerts
    .filter((a) => a.unread)
    .map((a) => a.id)
    .join('|');

  const newlyArrived = alerts.filter(a => a.unread && !fresh.has(a.id));
  if (newlyArrived.length) setFresh(new Set([...fresh, ...newlyArrived.map(a => a.id)]));
  useEffect(() => {
    if (unreadKey) markAlertsRead();
  }, [unreadKey, markAlertsRead]);

  const newCount = alerts.filter((a) => a.unread || fresh.has(a.id)).length;
  const trimmed = query.trim().toLowerCase();
  // Sticky search (weakness #10): filter across the wording the alert actually shows on screen.
  const shown = alerts.filter((a) => {
    if (filter !== 'all' && kindOf(a) !== filter) return false;
    if (!trimmed) return true;
    const text = alertText(a, children, inFamily);
    return text.title.toLowerCase().includes(trimmed) || text.body.toLowerCase().includes(trimmed);
  });
  const current = FILTERS.find((f) => f.key === filter) ?? FILTERS[0];

  return (
    <Screen scroll={false}>
      <Header back title="Notifications" subtitle={newCount > 0 ? `${newCount} new` : undefined} />

      {/* Weakness #4: filters are filled pills with a glyph — active never reads as plain text. */}
      <ScrollView
        horizontal
        showsHorizontalScrollIndicator={false}
        style={styles.filters}
        contentContainerStyle={styles.filtersContent}
        keyboardShouldPersistTaps="handled">
        {FILTERS.map((f) => {
          const active = f.key === filter;
          return (
            <Pressable
              key={f.key}
              onPress={() => setFilter(f.key)}
              hitSlop={4}
              accessibilityRole="tab"
              accessibilityState={{ selected: active }}
              accessibilityLabel={`Show ${f.key === 'all' ? 'all notifications' : `${f.label.toLowerCase()} notifications`}`}
              style={({ pressed }) => [
                styles.chip,
                {
                  backgroundColor: active ? colors.primaryFill : colors.surfaceAlt,
                  borderColor: active ? colors.primaryFill : colors.border,
                },
                pressed && styles.pressed,
              ]}>
              <Feather name={f.icon} size={13} color={active ? '#FFFFFF' : colors.textMuted} />
              <Text variant="smallStrong" color={active ? colors.onPrimary : colors.textMuted}>
                {f.label}
              </Text>
            </Pressable>
          );
        })}
      </ScrollView>

      {/* Sticky search: pinned outside the scroller so it never scrolls away. */}
      <View style={[styles.search, { backgroundColor: colors.surface, borderColor: colors.border }]}>
        <Feather name="search" size={16} color={colors.textFaint} />
        <TextInput
          value={query}
          onChangeText={setQuery}
          placeholder="Search alerts"
          placeholderTextColor={colors.textFaint}
          accessibilityLabel="Search notifications"
          returnKeyType="search"
          style={[styles.searchInput, { color: colors.text }]}
        />
        {query.length > 0 && (
          <Pressable
            onPress={() => setQuery('')}
            hitSlop={10}
            accessibilityRole="button"
            accessibilityLabel="Clear search"
            style={({ pressed }) => pressed && styles.pressed}>
            <Feather name="x" size={16} color={colors.textMuted} />
          </Pressable>
        )}
      </View>

      <ScrollView
        style={styles.listScroll}
        contentContainerStyle={styles.list}
        keyboardShouldPersistTaps="handled"
        showsVerticalScrollIndicator={false}>
        {shown.map((a) => {
          const isNew = a.unread || fresh.has(a.id);
          // In a family, what a child's phone reported is worded here, not taken from its text.
          const text = alertText(a, children, inFamily);

          return (
            <Card
              key={a.id}
              style={
                isNew
                  ? {
                      // Unread glow: a violet bloom instead of a hairline colour swap.
                      borderColor: colors.violet + '66',
                      shadowColor: colors.violet,
                      shadowOpacity: 0.3,
                      shadowRadius: 14,
                      shadowOffset: { width: 0, height: 5 },
                      elevation: 6,
                    }
                  : undefined
              }>
              <View style={styles.row}>
                {/* A tinted chip per category, so location/screen/safety read apart at a glance. */}
                <IconChip name={text.icon} color={text.color} size={44} />
                <View style={styles.flex}>
                  <Text variant="title">{text.title}</Text>
                  {/* Weakness #1/#8: secondary copy is the tinted lead style, held to two lines. */}
                  <Text variant="lead" tone="secondary" numberOfLines={2} style={styles.body}>
                    {text.body}
                  </Text>
                </View>
                <View style={styles.meta}>
                  <Text variant="tiny" tone="faint">
                    {agoOf(a, now, true)}
                  </Text>
                  {isNew && <View style={[styles.dot, { backgroundColor: colors.violet }]} />}
                </View>
              </View>
            </Card>
          );
        })}

        {shown.length === 0 ? (
          query.length > 0 ? (
            <EmptyState
              icon="search"
              color={colors.cyan}
              title="Nothing matches"
              body={`No alerts match “${query.trim()}”. Try another word, or show everything.`}
              ctaLabel="Show all notifications"
              onCta={() => {
                setQuery('');
                setFilter('all');
              }}
            />
          ) : (
            <EmptyState
              icon={filter === 'all' ? 'bell-off' : FILTERS.find((f) => f.key === filter)?.icon ?? 'bell'}
              title={current.empty}
              body={
                filter === 'all'
                  ? 'Arrivals, screen limits and safety alerts from your family appear here as they happen.'
                  : 'Nothing filed under this filter yet.'
              }
              ctaLabel={filter !== 'all' && alerts.length > 0 ? 'Show all notifications' : undefined}
              onCta={filter !== 'all' && alerts.length > 0 ? () => setFilter('all') : undefined}
            />
          )
        ) : (
          <View style={styles.empty} accessibilityLiveRegion="polite">
            <Feather name="check-circle" size={20} color={colors.liveGlow} />
            <Text variant="small" tone="muted">
              You’re all caught up
            </Text>
          </View>
        )}
      </ScrollView>

      {/* Weakness #6: a floating mark-all that confirms the mutation on the spot. */}
      {newCount > 0 && (
        <View style={styles.footer} pointerEvents="box-none">
          <Pressable
            onPress={markAlertsRead}
            accessibilityRole="button"
            accessibilityLabel={`Mark all ${newCount} notifications as read`}
            style={({ pressed }) => [
              styles.markAll,
              { backgroundColor: colors.primaryFill },
              pressed && { opacity: 0.85, transform: [{ scale: 0.97 }] },
            ]}>
            <Feather name="check" size={18} color="#FFFFFF" />
            <Text variant="smallStrong" color="#FFFFFF">
              Mark {newCount} as read
            </Text>
          </Pressable>
        </View>
      )}
    </Screen>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  pressed: { opacity: 0.7 },

  // The chip row runs edge to edge, past the screen's side padding, so it can scroll on narrow phones.
  filters: { marginHorizontal: -spacing.xl, marginBottom: spacing.md, flexGrow: 0 },
  filtersContent: { paddingHorizontal: spacing.xl, gap: spacing.sm, paddingRight: spacing.xl },
  chip: {
    height: 38,
    paddingHorizontal: spacing.md,
    borderRadius: radius.pill,
    borderWidth: StyleSheet.hairlineWidth,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
  },

  // Sticky search (weakness #10): height 44 with a real tap target, pinned above the list.
  search: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    height: 44,
    paddingHorizontal: spacing.md,
    borderRadius: radius.md,
    borderWidth: StyleSheet.hairlineWidth,
    marginBottom: spacing.md,
  },
  searchInput: {
    flex: 1,
    fontSize: 15,
    fontWeight: '500',
    paddingVertical: 0,
  },

  listScroll: { flex: 1 },
  list: { gap: spacing.sm, paddingBottom: 96 },
  row: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  // A tinted background needs its own spacing so two lines never hug the timestamp.
  body: { marginTop: 2 },
  meta: { alignItems: 'flex-end', gap: 4 },
  dot: { width: 8, height: 8, borderRadius: 999 },

  empty: { alignItems: 'center', gap: spacing.sm, paddingVertical: spacing.xxxl },

  footer: {
    position: 'absolute',
    right: 0,
    bottom: spacing.lg,
    left: 0,
    alignItems: 'flex-end',
  },
  markAll: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    height: 48,
    borderRadius: radius.pill,
    paddingHorizontal: spacing.xl,
    shadowColor: '#4338CA',
    shadowOpacity: 0.4,
    shadowRadius: 16,
    shadowOffset: { width: 0, height: 6 },
    elevation: 8,
  },
});