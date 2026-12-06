import { router } from 'expo-router';
import { View } from 'react-native';

import { BarChart, Card, Row, Screen, SectionLabel, Text } from '@/components/ui';
import { TODAY_INDEX, WEEKDAY_LETTERS, WEEKDAY_NAMES, sum, weekChange } from '@/components/reportData';
import { useStore, fmtDuration } from '@/state/store';
import { categoryColors, spacing, useTheme } from '@/theme';
import { DeviceReport } from '@/components/DeviceReport';
import { useLink } from '@/sync/link';

export default function Activity() {
  const { colors } = useTheme();
  const { activeChild, alerts, live } = useStore();
  const link = useLink();
  const firstName = activeChild.name.split(' ')[0];
  const data = activeChild.weekly.map((v, i) => ({ label: WEEKDAY_LETTERS[i] ?? '', value: v, highlight: i === TODAY_INDEX }));
  const avg = Math.round(sum(activeChild.weekly) / Math.max(1, activeChild.weekly.length));
  // Same derived comparison as the full report, so the two screens always agree.
  const change = weekChange(activeChild.weekly);
  const changeColor = change.direction === 'down' ? colors.success : change.direction === 'up' ? colors.danger : colors.textMuted;
  const chartSpoken = `Screen time this week. ${activeChild.weekly
    .map((v, i) => `${WEEKDAY_NAMES[i] ?? `Day ${i + 1}`}: ${fmtDuration(v)}`)
    .join(', ')}.`;

  return (
    <Screen>
      <View style={{ paddingTop: spacing.sm, paddingBottom: spacing.lg }}>
        <Text variant="h1" accessibilityRole="header">
          Activity
        </Text>
        <Text variant="body" tone="muted" style={{ marginTop: 2 }}>
          {firstName}’s week
        </Text>
      </View>
      {live && link.role === 'parent' && link.familyId && (
        <DeviceReport key={link.familyId + '/' + activeChild.id} family={link.familyId} child={activeChild.id} view="summary" />
      )}

      {!live && <Card style={{ marginBottom: spacing.xl }}>
        <View style={{ flexDirection: 'row', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: spacing.md }}>
          <View>
            <Text variant="small" tone="muted">
              Daily average
            </Text>
            <Text variant="h2">{fmtDuration(avg)}</Text>
          </View>
          <View style={{ alignItems: 'flex-end' }}>
            <Text variant="small" tone="muted">
              This week
            </Text>
            <Text variant="smallStrong" color={changeColor} accessibilityLabel={`${change.spoken} versus last week`}>
              {change.short} vs last
            </Text>
          </View>
        </View>
        <View accessible accessibilityRole="image" accessibilityLabel={chartSpoken}>
          <BarChart data={data} unit="min" />
        </View>
      </Card>}

      {/* The feed: the newest family alerts, with the full list one tap away. */}
      <SectionLabel>Latest alerts</SectionLabel>
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        {alerts.length === 0 ? (
          <Row
            title="No alerts yet"
            subtitle="Arrivals, word hits and requests land here"
            icon="bell"
            iconColor={colors.textMuted}
            chevron={false}
          />
        ) : (
          alerts.slice(0, 3).map((alert) => (
            <Row
              key={alert.id}
              title={alert.title}
              subtitle={alert.body}
              icon={alert.icon}
              iconFamily="feather"
              iconColor={alert.color}
              iconSolid={alert.kind === 'sos'}
              badge={alert.unread ? 'NEW' : alert.ago}
              badgeColor={alert.unread ? colors.danger : colors.textFaint}
            />
          ))
        )}
        <Row
          title="All notifications"
          subtitle="Filter alerts by kind"
          icon="bell"
          iconColor={colors.primary}
          onPress={() => (router.push as any)('/notifications')}
        />
      </Card>

      <SectionLabel>Reports</SectionLabel>
      <Card padded={false} style={{ paddingHorizontal: spacing.lg }}>
        <Row title="Screen time" subtitle="Daily limit and this week’s usage" icon="bar-chart-2" iconColor={categoryColors.reports} onPress={() => (router.push as any)('/screen-time')} />
        <Row title="App usage" subtitle="Foreground time and app limits" icon="grid" iconColor={categoryColors.apps} onPress={() => (router.push as any)('/app-limits')} />
        <Row title="Web activity" subtitle="Categories, safe search and sites" icon="globe" iconColor={categoryColors.web} onPress={() => (router.push as any)('/web-filter')} />
      </Card>
    </Screen>
  );
}

