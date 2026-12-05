import type { ReactNode } from 'react';
import { View, StyleSheet } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { radius, spacing, useTheme } from '@/theme';
import { Button } from './Button';
import { Text } from './Text';

interface Props {
  /** Feather glyph drawn inside the illustration circles. */
  icon: keyof typeof Feather.glyphMap;
  title: string;
  /** Weakness #8: one short line, never a paragraph. */
  body: string;
  ctaLabel?: string;
  onCta?: () => void;
  secondaryLabel?: string;
  onSecondary?: () => void;
  /** Category colour for the illustration wash. Defaults to the brand primary. */
  color?: string;
  /** Keeps the skeleton/loading state alive in the same layout slot. */
  children?: ReactNode;
}

/**
 * Weakness #3 (dead empty states): every empty screen gets an illustrated circle,
 * a one-line "why", and at least one action that moves the user forward.
 */
export function EmptyState({ icon, title, body, ctaLabel, onCta, secondaryLabel, onSecondary, color, children }: Props) {
  const { colors } = useTheme();
  const tint = color ?? colors.primary;

  return (
    <View style={styles.wrap} accessibilityLiveRegion="polite">
      {/* Illustration: two concentric tinted circles ring the glyph. */}
      <View style={[styles.aura, { backgroundColor: tint + '14' }]}>
        <View style={[styles.disc, { backgroundColor: tint + '22', borderColor: tint + '3D' }]}>
          <Feather name={icon} size={30} color={tint} />
        </View>
      </View>

      <Text variant="h3" center style={{ marginTop: spacing.lg }}>
        {title}
      </Text>
      <Text variant="lead" tone="secondary" center style={styles.body}>
        {body}
      </Text>

      {children}

      {ctaLabel && onCta && (
        <Button
          label={ctaLabel}
          onPress={onCta}
          icon="arrow-right"
          style={styles.cta}
          accessibilityLabel={ctaLabel}
        />
      )}
      {secondaryLabel && onSecondary && (
        <Button label={secondaryLabel} onPress={onSecondary} variant="ghost" size="sm" style={styles.secondary} />
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: { alignItems: 'center', paddingHorizontal: spacing.lg, paddingVertical: spacing.xxxl },
  aura: {
    width: 124,
    height: 124,
    borderRadius: radius.pill,
    alignItems: 'center',
    justifyContent: 'center',
  },
  disc: {
    width: 88,
    height: 88,
    borderRadius: radius.pill,
    borderWidth: StyleSheet.hairlineWidth,
    alignItems: 'center',
    justifyContent: 'center',
  },
  body: { maxWidth: 300, marginTop: spacing.xs, textAlign: 'center' },
  cta: { marginTop: spacing.xl, alignSelf: 'stretch' },
  secondary: { marginTop: spacing.sm },
});