import { StyleSheet, View } from 'react-native';

import { Avatar, Card, IconBadge, LiveDot, Screen, SectionLabel, Text } from '@/components/ui';
import { useStore, fmtDuration } from '@/state/store';
import { categoryColors, radius, spacing, useTheme } from '@/theme';

/**
 * Sentra Bridge's dashboard — deliberately tiny: a “you are all set” confirmation and today's
 * Top 4 apps, nothing else. It is the whole child side once the wizard behind it has hidden
 * itself (the clone target: pinardin/child/Screenshot_20261121-044130.jpg).
 */
export default function BridgeDashboard() {
  const { colors } = useTheme();
  const { childSelf, live } = useStore();

  const top = [...childSelf.apps].sort((a, b) => b.usedMin - a.usedMin).slice(0, 4);
  const name = childSelf.name?.split(' ')[0] || 'Child';

  return (
    <Screen>
      <View style={styles.head}>
        <Avatar name={childSelf.name || 'Child'} size={64} />
        <View style={{ flex: 1 }}>
          <Text variant="h1">{name}</Text>
          <Text variant="small" tone="muted">
            Sentra Bridge · icon hidden
          </Text>
        </View>
        <LiveDot label={live ? 'Live' : 'Ready'} />
      </View>

      {/* The confirmation every setup ends on. */}
      <View style={[styles.allSet, { backgroundColor: colors.successSoft, borderColor: colors.success + '55' }]}>
        <IconBadge name="check" color={colors.success} size={34} />
        <View style={{ flex: 1 }}>
          <Text variant="title">You’re all set</Text>
          <Text variant="small" tone="muted">
            {live ? 'This phone is paired. Limits and schedules arrive from your parent.' : 'Everything this phone needs is switched on and ready.'}
          </Text>
        </View>
      </View>

      <SectionLabel>Top 4 most used apps today</SectionLabel>
      <Card padded={false} style={styles.apps}>
        {top.length === 0 ? (
          <Text variant="small" tone="muted" style={styles.empty}>
            No app use recorded yet today.
          </Text>
        ) : (
          top.map((app, index) => (
            <View key={app.id} style={styles.appRow}>
              <IconBadge name={app.icon} family="mci" color={app.color} size={40} />
              <View style={{ flex: 1 }}>
                <Text variant="title" numberOfLines={1}>
                  {app.name}
                </Text>
                <Text variant="tiny" tone="faint">
                  {app.category}
                </Text>
              </View>
              <View style={[styles.time, { backgroundColor: index === 0 ? colors.primarySoft : colors.surfaceAlt }]}>
                <Text variant="smallStrong" color={index === 0 ? colors.primary : colors.textMuted}>
                  {fmtDuration(app.usedMin)}
                </Text>
              </View>
            </View>
          ))
        )}
      </Card>

      <View style={[styles.foot, { borderColor: colors.border }]}>
        <IconBadge name="eye-off" color={categoryColors.location} size={28} />
        <Text variant="tiny" tone="faint" style={{ flex: 1 }}>
          Sentra Bridge lives in this phone’s Settings and hides itself after setup. Nothing here is shown to anyone else.
        </Text>
      </View>
    </Screen>
  );
}

const styles = StyleSheet.create({
  head: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, paddingVertical: spacing.md },
  allSet: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
    padding: spacing.lg,
    borderRadius: radius.card,
    borderWidth: 1,
    marginBottom: spacing.xl,
  },
  apps: { paddingHorizontal: spacing.lg, gap: spacing.sm, paddingVertical: spacing.md },
  appRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, paddingVertical: 6 },
  time: { paddingHorizontal: spacing.md, paddingVertical: 6, borderRadius: radius.pill },
  empty: { paddingVertical: spacing.md },
  foot: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, marginTop: spacing.xl, paddingTop: spacing.md, borderTopWidth: StyleSheet.hairlineWidth },
});