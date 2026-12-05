import { router } from 'expo-router';
import { View } from 'react-native';

import { Avatar, Card, Header, Row, Screen, SectionHeader, StatusBadge, Text } from '@/components/ui';
import { useStore } from '@/state/store';
import { categoryColors, spacing, useTheme } from '@/theme';
import { SampleNote } from '@/components/SampleNote';

export default function Controls() {
  const { colors } = useTheme();
  const { activeChild, live } = useStore();

  // One vocabulary for "is this rule actually talking to the phone yet?" — pinned on
  // the right of every row as a mini-badge (spec: section cards with right-side badges).
  const liveBadge = { label: live ? 'Live' : 'Preview', color: live ? colors.liveGlow : colors.warning } as const;
  const preview = { label: 'Preview', color: colors.warning } as const;

  return (
    <Screen>
      <Header large title="Controls" subtitle={`Rules and limits for ${activeChild.name.split(' ')[0]}`} />
      <SampleNote about="rules" />

      {/* The profile card: avatar first, role chip on the right. */}
      <Card
        onPress={() => (router.push as any)('/child-profile')}
        style={{ marginBottom: spacing.xl, flexDirection: 'row', alignItems: 'center', gap: spacing.md }}>
        <Avatar name={activeChild.name} size={48} />
        <View style={{ flex: 1 }}>
          <Text variant="title">{activeChild.name}</Text>
          <Text variant="small" tone="muted">
            {activeChild.deviceName} · Age {activeChild.age}
          </Text>
        </View>
        <StatusBadge label="Child" tone="primary" />
        <Text variant="smallStrong" color={colors.primary}>
          Edit
        </Text>
      </Card>

      <SectionHeader kicker="Day to day" title="Time & routines" size="sm" />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        <Row title="Screen Time" subtitle="Daily limit and usage" icon="clock" iconColor={colors.violet} badge={liveBadge.label} badgeColor={liveBadge.color} onPress={() => (router.push as any)('/screen-time')} />
        <Row title="Schedules & Bedtime" subtitle="School time, bedtime, downtime" icon="calendar" iconColor={categoryColors.schedules} badge={liveBadge.label} badgeColor={liveBadge.color} onPress={() => (router.push as any)('/schedules')} />
        <Row title="Routines & Focus" subtitle="Homework and focus modes" icon="target" iconColor={categoryColors.routines} badge={liveBadge.label} badgeColor={liveBadge.color} onPress={() => (router.push as any)('/routines')} />
      </Card>

      <SectionHeader kicker="What they see" title="Content & monitoring" size="sm" />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        <Row title="App Limits" subtitle="Per-app time and blocking" icon="grid" iconColor={categoryColors.apps} badge={live ? 'Limited' : 'Preview'} badgeColor={colors.info} onPress={() => (router.push as any)('/app-limits')} />
        <Row title="Web & Content Filter" subtitle="Categories and safe search" icon="globe" iconColor={categoryColors.web} badge={preview.label} badgeColor={preview.color} onPress={() => (router.push as any)('/web-filter')} />
        <Row title="Monitoring" subtitle="Notifications and typed activity" icon="eye" iconColor={categoryColors.calls} badge={liveBadge.label} badgeColor={liveBadge.color} onPress={() => (router.push as any)('/(parent)/monitoring')} />
        <Row title="Age Ratings" subtitle="Allowed content ratings" icon="shield" iconColor={colors.cyan} badge={preview.label} badgeColor={preview.color} onPress={() => (router.push as any)('/feature/age-ratings')} />
      </Card>

      <SectionHeader kicker="Waiting on you" title="Approvals" size="sm" />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg }}>
        <Row title="App Installs" subtitle="Approve new app downloads" icon="download" iconColor={categoryColors.apps} badge={preview.label} badgeColor={preview.color} onPress={() => (router.push as any)('/feature/app-installs')} />
        <Row title="Purchases" subtitle="Approve in-app and store purchases" icon="shopping-bag" iconColor={categoryColors.rewards} badge={preview.label} badgeColor={preview.color} onPress={() => (router.push as any)('/feature/purchases')} />
      </Card>
    </Screen>
  );
}