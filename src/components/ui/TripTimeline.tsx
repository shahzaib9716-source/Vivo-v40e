import { useEffect, useState } from 'react';
import { StyleSheet, View } from 'react-native';

import { Card } from './Card';
import { LiveDot } from './LiveDot';
import { SectionLabel } from './misc';
import { Text } from './Text';
import { listenTripPoints, type TripPoint } from '@/sync/location';
import { radius, spacing, useTheme } from '@/theme';

const timeOf = (p: TripPoint) => p.measuredAt ?? p.receivedAt;
const dayKey = (time: number) => new Date(time).toDateString();
const dayLabel = (time: number) => {
  const date = new Date(time);
  const today = new Date();
  const yesterday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
  const key = date.toDateString();
  if (key === today.toDateString()) return 'Today';
  if (key === yesterday.toDateString()) return 'Yesterday';
  return date.toLocaleDateString(undefined, { weekday: 'short', day: 'numeric', month: 'short' });
};

/**
 * Sentra's shared-trip view: one row per recorded point, newest first, grouped by day along a
 * thin timeline rule. Replaces the retired TripHistory map sheet — same data, readable at a
 * glance, and every row says the time, the coordinates and the accuracy.
 */
export function TripTimeline({ family, child }: { family: string; child: string }) {
  const { colors } = useTheme();
  const [points, setPoints] = useState<TripPoint[]>([]);
  const [message, setMessage] = useState('Loading shared trips…');

  useEffect(
    () =>
      listenTripPoints(
        family,
        child,
        (rows, cached) => {
          setPoints(rows);
          setMessage(cached ? 'Showing cached shared trips.' : rows.length ? '' : 'No shared trips yet.');
        },
        () => {
          setPoints([]);
          setMessage('Unable to load shared trips.');
        },
      ),
    [family, child],
  );

  if (message && points.length === 0) {
    return (
      <Card style={{ marginBottom: spacing.xl }}>
        <Text variant="title">Shared trips</Text>
        <Text accessibilityLiveRegion="polite">{message}</Text>
      </Card>
    );
  }

  const days: { key: string; time: number; rows: TripPoint[] }[] = [];
  for (const point of [...points].reverse()) {
    const time = timeOf(point);
    const key = dayKey(time);
    const last = days[days.length - 1];
    if (last && last.key === key) last.rows.push(point);
    else days.push({ key, time, rows: [point] });
  }

  return (
    <View style={{ marginBottom: spacing.xl }}>
      <SectionLabel>Shared trips</SectionLabel>
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, paddingTop: spacing.md, paddingBottom: spacing.sm }}>
        {days.map((day) => (
          <View key={day.key}>
            <Text variant="smallStrong" tone="muted" style={styles.day}>
              {dayLabel(day.time)}
            </Text>
            {day.rows.map((point, index) => {
              const time = timeOf(point);
              const last = index === day.rows.length - 1;
              return (
                <View key={`${day.key}-${time}-${index}`} style={styles.row}>
                  <View style={styles.guide}>
                    <LiveDot size={7} halo={false} label="Trip point" />
                    {!last && <View style={[styles.rule, { backgroundColor: colors.border }]} />}
                  </View>
                  <View style={styles.body}>
                    <View style={styles.head}>
                      <Text variant="smallStrong">{new Date(time).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</Text>
                      <Text variant="tiny" tone="faint">
                        ±{Math.round(point.accuracyM)} m
                      </Text>
                    </View>
                    <Text variant="small" tone="muted">
                      {point.latitude.toFixed(5)}, {point.longitude.toFixed(5)}
                    </Text>
                  </View>
                </View>
              );
            })}
          </View>
        ))}
      </Card>
    </View>
  );
}

const styles = StyleSheet.create({
  day: { marginTop: spacing.sm, marginBottom: spacing.xs, textTransform: 'uppercase', letterSpacing: 0.6 },
  row: { flexDirection: 'row', gap: spacing.md },
  guide: { alignItems: 'center', width: 12 },
  rule: { flex: 1, width: 2, borderRadius: radius.pill, marginVertical: 2 },
  body: { flex: 1, paddingVertical: spacing.sm },
  head: { flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', gap: spacing.sm },
});