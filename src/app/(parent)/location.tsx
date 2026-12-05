import { useEffect, useState } from 'react';
import { router } from 'expo-router';
import { Alert, Linking, Share, Platform, Pressable, ScrollView, View, StyleSheet } from 'react-native';
import { Feather } from '@expo/vector-icons';
import { SafeAreaView } from 'react-native-safe-area-context';

import { InlineNote } from '@/components/InlineNote';
import { Avatar, GlassPanel, IconChip, LiveDot, MockMap, SectionHeader, Skeleton, StatusBadge, Text } from '@/components/ui';
import { nowLabel, updatedAgoOf, useNow, useStore } from '@/state/store';
import { categoryColors, radius, shadow, spacing, useTheme } from '@/theme';
import { SampleNote } from '@/components/SampleNote';
import { useLink } from '@/sync/link';
import { locationStatus } from '@/sync/locationStatus';
import { listenChildLocation, type ChildLocation } from '@/sync/location';

// Child chips are about 34pt tall; extend the press target to 44pt.
const CHIP_HIT_SLOP = { top: 5, bottom: 5 };
const LINK_HIT_SLOP = { top: 14, bottom: 14, left: 12, right: 12 };

/** The last demo action, kept with the child it was for so it never shows under another child. */
interface DemoAction {
  kind: 'directions' | 'ping';
  childId: string;
  time: string;
}

export default function Location() {
  const { colors } = useTheme();
  const { children, activeChild, activeChildId, setActiveChildId, places, live } = useStore();
  const [action, setAction] = useState<DemoAction | null>(null);
  const link = useLink();
  const scope = live && link.role === 'parent' && link.familyId && activeChildId ? link.familyId + '/' + activeChildId : '';
  const [report, setReport] = useState<{ scope: string; value: ChildLocation | null; error: boolean; cached: boolean }>();
  const location = report?.scope === scope ? report.value : null;
  const locationError = report?.scope === scope && report.error;
  useEffect(() => {
    if (!scope || !link.familyId) return;
    return listenChildLocation(link.familyId, activeChildId,
      (value, cached) => setReport({ scope, value, cached, error: false }),
      () => setReport({ scope, value: null, cached: false, error: true }));
  }, [scope, link.familyId, activeChildId]);
  const now = useNow();

  const firstName = activeChild.name.split(' ')[0];
  const shownAction = action?.childId === activeChildId ? action : null;
  const run = (kind: DemoAction['kind']) => setAction({ kind, childId: activeChildId, time: nowLabel() });

  // Floating glass panel copy: one line of state, one line of provenance, one chip of address.
  const panelTitle = live
    ? activeChild.checkInAt != null
      ? `${firstName} checked in ${updatedAgoOf(activeChild, now)}`
      : `${firstName} has not checked in yet`
    : `${firstName} is at ${activeChild.place}`;
  const panelBody = live
    ? 'Check-ins record the time. GPS reports are shared separately.'
    : `Updated ${updatedAgoOf(activeChild, now)}`;
  const panelAddress = live
    ? location
      ? `GPS ±${Math.round(location.accuracyM)}m`
      : 'No GPS report shared yet'
    : activeChild.place;
  /** A route only makes sense with a fix to aim at — real maps in a family, the demo outside it. */
  const canRoute = !live || !!location;
  const route = () => {
    if (live && location) {
      const point = encodeURIComponent(location.latitude + ',' + location.longitude);
      Linking.openURL('https://www.google.com/maps/dir/?api=1&destination=' + point).catch(() =>
        Alert.alert('Directions unavailable', 'Use the coordinates above in your maps app.'),
      );
      return;
    }
    run('directions');
  };

  return (
    <View style={{ flex: 1, backgroundColor: colors.bg }}>
      <SafeAreaView edges={['top']} style={{ flex: 1 }}>
        <ScrollView contentContainerStyle={{ paddingBottom: spacing.huge }} showsVerticalScrollIndicator={false}>
          <View style={{ paddingHorizontal: spacing.xl, paddingTop: spacing.sm, paddingBottom: spacing.md }}>
            <View style={styles.titleRow}>
              <Text variant="h1" accessibilityRole="header">
                Location
              </Text>
              {/* Real coordinates once the family is linked; the map is a sample before that. */}
              <StatusBadge dot={live} tone={live ? 'live' : 'preview'} label={live ? 'Live' : 'Preview'} />
            </View>
            <Text variant="body" tone="muted" style={{ marginTop: 2 }}>
              Map, places and history for {firstName}
            </Text>
          </View>
          <SampleNote about="location" style={{ marginHorizontal: spacing.xl }} />

          {/* Child chips */}
          <ScrollView horizontal showsHorizontalScrollIndicator={false} contentContainerStyle={styles.chips}>
            {children.map((c) => {
              const active = c.id === activeChildId;
              return (
                <Pressable
                  key={c.id}
                  onPress={() => setActiveChildId(c.id)}
                  accessibilityRole="button"
                  accessibilityLabel={`Show ${c.name.split(' ')[0]}'s location`}
                  accessibilityState={{ selected: active }}
                  hitSlop={CHIP_HIT_SLOP}
                  style={({ pressed }) => [
                    styles.chip,
                    { backgroundColor: active ? colors.primary : colors.surface, borderColor: active ? colors.primary : colors.border },
                    pressed && { opacity: 0.7 },
                  ]}>
                  <Avatar name={c.name} size={22} />
                  <Text variant="smallStrong" color={active ? colors.onPrimary : colors.textMuted}>
                    {c.name.split(' ')[0]}
                  </Text>
                </Pressable>
              );
            })}
          </ScrollView>

          {/* Spec: map full-bleed across the screen, then a floating glass panel over its edge. */}
          <View style={styles.mapSection}>
            <View style={[styles.mapWrap, { borderColor: colors.border, backgroundColor: colors.surface }]}>
              {live ? (
                <View style={{ height: 300, alignItems: 'center', justifyContent: 'center', padding: spacing.xl, backgroundColor: colors.surface }}>
                  <Feather name="map-pin" size={34} color={colors.textMuted} />
                  <Text variant="title" center style={{ marginTop: spacing.md }}>{locationStatus(location?.measuredAt, report?.scope === scope && report.cached, now, locationError)}</Text>
                  {report === undefined ? (
                    // First report for this child is still on its way: hold the layout open.
                    <View style={styles.statusSkeletons}>
                      <Skeleton height={13} width="72%" pill />
                      <Skeleton height={13} width="58%" pill />
                      <Skeleton height={13} width="66%" pill />
                    </View>
                  ) : (
                    <Text variant="small" tone="muted" center style={{ marginTop: spacing.sm }}>
                      {location
                        ? `${location.latitude.toFixed(5)}, ${location.longitude.toFixed(5)} · accuracy ±${Math.round(location.accuracyM)}m · received ${new Date(location.receivedAt).toLocaleString()}${location.measuredAt == null ? '' : ' · measured ' + new Date(location.measuredAt).toLocaleString()}`
                        : locationError
                          ? 'Unable to read location. Check family access and connectivity.'
                          : report?.scope !== scope || report.cached
                            ? 'Waiting for a confirmed report from the server.'
                            : 'No GPS report has been shared by this child device yet. Location sharing requires permission on the child phone.'}
                    </Text>
                  )}
                </View>
              ) : (
                <MockMap height={300} pinColor={colors.violet} rounded={false} />
              )}
            </View>

            {/* Floating blurred panel: address chip, pulsing Live dot and the route CTA (spec). */}
            <GlassPanel floating style={styles.floating}>
              <View style={styles.panelRow}>
                <Avatar name={activeChild.name} size={44} />
                <View style={styles.flex}>
                  <View style={styles.panelHeadline}>
                    {live && <LiveDot size={7} halo={false} label="Live location" />}
                    <Text variant="title" numberOfLines={1}>
                      {panelTitle}
                    </Text>
                  </View>
                  <Text variant="small" tone="muted" numberOfLines={2}>
                    {panelBody}
                  </Text>
                </View>
                {/* Weakness #5: the icon button carries its 11px label. */}
                {canRoute && (
                  <IconChip
                    label="Route"
                    name="navigation"
                    color={colors.violet}
                    size={40}
                    onPress={route}
                    accessibilityLabel={`Directions to ${live ? 'the current location' : activeChild.place}`}
                  />
                )}
              </View>

              <View style={styles.panelChips}>
                <View style={[styles.addressChip, { backgroundColor: colors.surfaceAlt }]}>
                  <Feather name="map-pin" size={12} color={colors.cyan} />
                  <Text variant="tiny" tone="secondary" numberOfLines={1}>
                    {panelAddress}
                  </Text>
                </View>
                {!live && (
                  <View accessible accessibilityLabel={`Battery ${activeChild.battery} percent`} style={styles.battery}>
                    <Feather name="battery" size={16} color={activeChild.battery < 30 ? colors.danger : colors.success} />
                    <Text variant="tiny" tone="muted">
                      {activeChild.battery}%
                    </Text>
                  </View>
                )}
              </View>
            </GlassPanel>
          </View>

          <View style={{ paddingHorizontal: spacing.xl, marginTop: spacing.xl }}>
            <View style={styles.actions}>
              {live && location && <ActionTile icon="map-pin" label="Open in Maps" color={categoryColors.location} onPress={async () => {
                const point = location.latitude + ',' + location.longitude;
                const url = Platform.OS === 'android' ? 'geo:' + point + '?q=' + point : 'https://maps.google.com/?q=' + point;
                try { await Linking.openURL(url); }
                catch { Alert.alert('Maps unavailable', 'Use the coordinates shown above in your maps app.'); }
              }} />}
              {/* Directions moved onto the glass panel as the labelled "Route" CTA. */}
              <ActionTile icon={live ? 'message-circle' : 'bell'} label={live ? 'Message child' : 'Ping device'} color={colors.accent} onPress={() => live ? (router.push as any)(`/messages?childId=${activeChildId}`) : run('ping')} />
              <ActionTile icon="clock" label="History" color={colors.info} onPress={() => (router.push as any)('/location-history')} />
            </View>
            {live && location && <View style={styles.actions}>
              <ActionTile icon="share-2" label="Share location" color={colors.info} onPress={async () => {
                try { await Share.share({ message: firstName + ' shared a location: https://www.google.com/maps/search/?api=1&query=' + encodeURIComponent(location.latitude + ',' + location.longitude) + ' (reported ' + new Date(location.receivedAt).toLocaleString() + ')' }); }
                catch { Alert.alert('Sharing unavailable', 'Use the coordinates shown above.'); }
              }} />
            </View>}
            {!live && shownAction?.kind === 'ping' && (
              <InlineNote
                tone="success"
                title={`Ping sent to ${activeChild.deviceName}`}
                detail={`${shownAction.time} · Demo only, no real device was contacted.`}
                style={styles.note}
              />
            )}
            {!live && shownAction?.kind === 'directions' && (
              <InlineNote
                icon="navigation"
                title={`Directions to ${activeChild.place}`}
                detail="Demo only. On a real device this opens your maps app; nothing was opened."
                style={styles.note}
              />
            )}
          </View>

          <View style={{ marginTop: spacing.xl }}>
            <SectionHeader
              kicker="Geofences"
              title="Places"
              size="sm"
              style={{ paddingHorizontal: spacing.xl }}
              actionLabel="Manage"
              onAction={() => (router.push as any)('/geofences')}
            />
            {/* Spec: a carousel of place cards under the map, with a ghost card to add one. */}
            <ScrollView
              horizontal
              showsHorizontalScrollIndicator={false}
              contentContainerStyle={styles.placesRow}>
              {places.map((p) => (
                <Pressable
                  key={p.id}
                  onPress={() => (router.push as any)('/geofences')}
                  accessibilityRole="button"
                  accessibilityLabel={`${p.name}, ${p.radius} metres, ${[p.arrive && 'arrive', p.leave && 'leave'].filter(Boolean).join(' and ') || 'no'} alerts`}
                  hitSlop={LINK_HIT_SLOP}
                  style={({ pressed }) => [
                    styles.placeCard,
                    { backgroundColor: colors.surface, borderColor: colors.border },
                    pressed && { opacity: 0.75, transform: [{ scale: 0.98 }] },
                  ]}>
                  <IconChip name={p.icon} family="mci" color={categoryColors.geofence} size={38} />
                  <Text variant="smallStrong" numberOfLines={1}>
                    {p.name}
                  </Text>
                  <Text variant="tiny" tone="muted" numberOfLines={2}>
                    {p.radius}m · {[p.arrive && 'arrive', p.leave && 'leave'].filter(Boolean).join(' & ') || 'no'} alerts
                  </Text>
                </Pressable>
              ))}
              {places.length === 0 && (
                <Pressable
                  onPress={() => (router.push as any)('/geofences')}
                  accessibilityRole="button"
                  accessibilityLabel="Add a place"
                  hitSlop={LINK_HIT_SLOP}
                  style={({ pressed }) => [
                    styles.placeCard,
                    { borderColor: colors.primary + '99', borderStyle: 'dashed', backgroundColor: colors.surfaceAlt },
                    pressed && { opacity: 0.75 },
                  ]}>
                  <IconChip name="plus" color={colors.primary} size={38} />
                  <Text variant="smallStrong">Add a place</Text>
                  <Text variant="tiny" tone="muted" numberOfLines={2}>
                    Home, school, grandparents
                  </Text>
                </Pressable>
              )}
            </ScrollView>
          </View>
        </ScrollView>
      </SafeAreaView>
    </View>
  );
}

function ActionTile({ icon, label, color, onPress }: { icon: keyof typeof Feather.glyphMap; label: string; color: string; onPress: () => void }) {
  const { colors } = useTheme();
  return (
    <Pressable
      onPress={onPress}
      accessibilityRole="button"
      accessibilityLabel={label}
      style={({ pressed }) => [
        styles.actionTile,
        { backgroundColor: pressed ? colors.surfaceAlt : colors.surface, borderColor: colors.border },
        pressed && { transform: [{ scale: 0.98 }] },
      ]}>
      <IconChip name={icon} color={color} size={40} />
      {/* Weakness #5: every icon button names itself in 11px under the glyph. */}
      <Text variant="tiny" tone="muted" style={{ marginTop: 6 }}>
        {label}
      </Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  titleRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  // Full-bleed: the map runs to both screen edges, then the panel floats over its lower half.
  mapSection: { marginTop: spacing.xs },
  mapWrap: { overflow: 'hidden', borderBottomWidth: StyleSheet.hairlineWidth },
  floating: { marginTop: -56, marginHorizontal: spacing.lg },
  panelRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  panelHeadline: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  panelChips: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, marginTop: spacing.md },
  addressChip: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 5,
    paddingHorizontal: spacing.md,
    paddingVertical: 6,
    borderRadius: radius.pill,
    flexShrink: 1,
  },
  battery: { flexDirection: 'row', alignItems: 'center', gap: 4, marginLeft: 'auto' },
  statusSkeletons: { alignSelf: 'stretch', alignItems: 'center', gap: spacing.sm, marginTop: spacing.md },
  // Vertical padding leaves room for the chips' extended press target inside the scroller.
  chips: { paddingHorizontal: spacing.xl, gap: spacing.sm, paddingTop: 5, paddingBottom: spacing.lg },
  chip: { flexDirection: 'row', alignItems: 'center', gap: 7, paddingVertical: 6, paddingHorizontal: 10, borderRadius: radius.pill, borderWidth: StyleSheet.hairlineWidth },
  actions: { flexDirection: 'row', gap: spacing.sm },
  actionTile: { flex: 1, alignItems: 'center', paddingVertical: spacing.md, borderRadius: radius.lg, borderWidth: StyleSheet.hairlineWidth },
  note: { marginTop: spacing.md },
  // The carousel starts and stops on the 20pt gutter but scrolls past the screen edge.
  placesRow: { paddingHorizontal: spacing.xl, gap: spacing.sm, paddingBottom: spacing.xs },
  placeCard: {
    width: 148,
    gap: 6,
    padding: spacing.md,
    borderRadius: radius.card,
    borderWidth: StyleSheet.hairlineWidth,
    ...shadow(1),
  },
});

