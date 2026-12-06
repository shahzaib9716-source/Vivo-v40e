import { ReactNode } from 'react';
import { Pressable, StyleProp, StyleSheet, View, ViewStyle } from 'react-native';

import { spacing, useTheme } from '@/theme';
import { Text } from './Text';

interface Props {
  /** Uppercased kicker above the title (the "SECTION" eyebrow). */
  kicker?: string;
  title: string;
  subtitle?: string;
  /** Right-hand slot: either a custom node… */
  right?: ReactNode;
  /** …or a text action ("Show all", "Manage"). */
  actionLabel?: string;
  onAction?: () => void;
  /** Title scale: h2 (21px) for screen sections, h3 (17px) for compact groups. */
  size?: 'lg' | 'sm';
  style?: StyleProp<ViewStyle>;
}

/**
 * Uppercase kicker + title + optional right slot — the one way Sentra opens a section.
 * Keeps a consistent 16pt rhythm between groups instead of ad-hoc per-screen headers.
 */
export function SectionHeader({ kicker, title, subtitle, right, actionLabel, onAction, size = 'lg', style }: Props) {
  const { colors } = useTheme();
  return (
    <View style={[styles.row, style]}>
      <View style={styles.left}>
        {kicker != null && (
          <Text variant="tiny" tone="faint" style={styles.kicker}>
            {kicker}
          </Text>
        )}
        <Text variant={size === 'lg' ? 'h2' : 'h3'} accessibilityRole="header">
          {title}
        </Text>
        {subtitle != null && (
          <Text variant="lead" tone="secondary" numberOfLines={2} style={styles.subtitle}>
            {subtitle}
          </Text>
        )}
      </View>

      {actionLabel != null ? (
        <Pressable
          onPress={onAction}
          hitSlop={10}
          accessibilityRole="button"
          accessibilityLabel={actionLabel}
          style={({ pressed }) => [styles.action, pressed && { opacity: 0.6 }]}>
          <Text variant="smallStrong" color={colors.primary}>
            {actionLabel}
          </Text>
        </Pressable>
      ) : (
        right
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'flex-end',
    justifyContent: 'space-between',
    gap: spacing.md,
    marginBottom: spacing.md,
  },
  left: { flex: 1 },
  kicker: { textTransform: 'uppercase', letterSpacing: 1, marginBottom: 3 },
  subtitle: { marginTop: spacing.xs },
  action: { paddingTop: 2, paddingBottom: 4 },
});