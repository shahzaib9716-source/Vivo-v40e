import { router } from 'expo-router';
import { View, StyleSheet } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { ProfilePicture } from '@/components/ProfilePicture';
import { Avatar, Card, Header, Row, Screen, SectionHeader, StatusBadge, Text } from '@/components/ui';
import { DeletionProgress } from '@/components/DeletionFlow';
import { linkSummary } from '@/components/LinkParts';
import { useLink } from '@/sync/link';
import { useStore } from '@/state/store';
import { radius, spacing, useTheme } from '@/theme';

export default function Family() {
  const { colors } = useTheme();
  const { children, activeChild, setActiveChildId, setRole, live } = useStore();
  const link = useLink();
  const account = link.account && !link.account.anonymous ? link.account : null;

  // "/messages" opens the conversation with the child the parent is currently viewing.
  const chatName = activeChild.name.split(' ')[0];

  const switchMode = () => {
    setRole(null);
    (router.replace as any)('/');
  };

  const openProfile = (childId: string) => {
    // The profile screen shows the active child, so pick the one that was tapped first.
    setActiveChildId(childId);
    (router.push as any)('/child-profile');
  };

  return (
    <Screen>
      <Header large title="Family" subtitle={account ? `Signed in as ${account.email ?? 'a parent'}` : 'Everyone in your household'} />

      {/* Children are real accounts once the family is linked, sample rows before that.
          Spec: avatar rows + role chips, then one big inviting ghost card to add a child. */}
      <SectionHeader
        kicker="Household"
        title={`Children (${children.length})`}
        size="sm"
        right={<StatusBadge dot={live} tone={live ? 'live' : 'preview'} label={live ? 'Live' : 'Preview'} />}
      />
      <DeletionProgress />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.lg }}>
        {/* Role chips: who is on which side of the family. */}
        <Row
          title={account ? (account.email ?? 'Parent account') : 'Parent account'}
          subtitle={account ? 'Signed in on this phone' : 'Sign in to make this role real'}
          icon="user"
          iconColor={colors.violet}
          badge="Parent"
          badgeColor={colors.violet}
          onPress={() => (router.push as any)('/account')}
        />
        {children.map((c) => (
          <Row
            key={c.id}
            title={c.name}
            subtitle={`${c.deviceName} · Age ${c.age}`}
            onPress={() => openProfile(c.id)}
            badge="Child"
            badgeColor={colors.cyan}
            right={link.role === 'parent' && link.familyId ? <ProfilePicture key={link.familyId + '/' + c.id} family={link.familyId} child={c.id} name={c.name} size={36} /> : <Avatar name={c.name} size={36} />}
            chevron
          />
        ))}
      </Card>

      {/* Weakness #3/#5 cousin: an invite-style ghost card instead of one more list row. */}
      <Card onPress={() => (router.push as any)('/pairing')} style={[styles.ghostAdd, { borderColor: colors.primary + '99' }]}>
        <View style={[styles.ghostPlus, { backgroundColor: colors.primarySoft }]}>
          <Feather name="plus" size={22} color={colors.primary} />
        </View>
        <View style={styles.flex}>
          <Text variant="title">Add a child</Text>
          <Text variant="small" tone="muted" numberOfLines={2}>
            Pair a new device with a six-digit code — it takes about a minute.
          </Text>
        </View>
        <Feather name="chevron-right" size={20} color={colors.textFaint} />
      </Card>

      <SectionHeader kicker="Stay close" title="Messages & alerts" size="sm" style={{ marginTop: spacing.xl }} />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        <Row title="Messages" subtitle={`Chat with ${chatName}`} icon="message-circle" iconColor={colors.cyan} badge={live ? 'Live' : 'Preview'} badgeColor={live ? colors.liveGlow : colors.warning} onPress={() => (router.push as any)('/messages')} />
        <Row title="Notifications" subtitle="Alerts and activity feed" icon="bell" iconColor={colors.accent} onPress={() => (router.push as any)('/notifications')} />
      </Card>

      <SectionHeader kicker="Yours" title="Account & app" size="sm" />
      <Card padded={false} style={{ paddingHorizontal: spacing.lg, marginBottom: spacing.xl }}>
        <Row
          title="Parent account"
          subtitle={account ? (account.email ?? 'Signed in') : link.configured ? 'Sign in to set up your family' : 'Not available in this build'}
          icon="user"
          iconColor={colors.primary}
          onPress={() => (router.push as any)('/account')}
        />
        <Row title="Devices & Pairing" subtitle={linkSummary(link).title} icon="smartphone" iconColor={colors.info} badge={link.role ? 'LINKED' : undefined} badgeColor={colors.success} onPress={() => (router.push as any)('/pairing')} />
      </Card>

      {/* Only a device that is not in a family can change sides: it shows sample data either way.
          In a family the side is the role the server gave this account. */}
      {link.role === null ? (
        <Card onPress={switchMode} style={{ flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: spacing.sm }}>
          <Feather name="repeat" size={16} color={colors.primary} />
          <Text variant="smallStrong" color={colors.primary}>
            Switch mode
          </Text>
        </Card>
      ) : null}
    </Screen>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  // The invite card: dashed edge, generous height, room for one line of reassurance.
  ghostAdd: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
    minHeight: 84,
    borderStyle: 'dashed',
    borderWidth: 1.5,
  },
  ghostPlus: { width: 46, height: 46, borderRadius: radius.pill, alignItems: 'center', justifyContent: 'center' },
});
