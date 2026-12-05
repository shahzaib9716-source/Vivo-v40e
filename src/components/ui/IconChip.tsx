import { Pressable, StyleProp, StyleSheet, View, ViewStyle } from 'react-native';
import { Feather, Ionicons, MaterialCommunityIcons } from '@expo/vector-icons';

import { shadow, spacing } from '@/theme';
import { Text } from './Text';

type Family = 'feather' | 'ion' | 'mci';

interface Props {
  name: string;
  /** Category colour: call-green, message-cyan, screen-violet, web-orange, location-blue… */
  color: string;
  family?: Family;
  /** Chip side in points. */
  size?: number;
  /**
   * Weakness #5: icon controls are never naked — an optional 11px label sits directly
   * under the chip so what the button does is legible without a tooltip.
   */
  label?: string;
  /** Filled tint (default) or a solid brand chip. */
  soft?: boolean;
  onPress?: () => void;
  accessibilityLabel?: string;
  style?: StyleProp<ViewStyle>;
}

/**
 * The rounded-square tinted icon holder from the spec (8 colour categories, one per feature),
 * with a soft per-category wash behind a solid glyph.
 */
export function IconChip({
  name,
  color,
  family = 'feather',
  size = 44,
  label,
  soft = true,
  onPress,
  accessibilityLabel,
  style,
}: Props) {
  const Comp = family === 'ion' ? Ionicons : family === 'mci' ? MaterialCommunityIcons : Feather;
  const iconSize = Math.round(size * 0.5);
  const chip: ViewStyle = {
    width: size,
    height: size,
    borderRadius: Math.round(size * 0.34),
    backgroundColor: soft ? color + '22' : color,
    alignItems: 'center',
    justifyContent: 'center',
    ...(soft ? null : shadow(1)),
  };
  const labelColor = label != null ? <Text variant="tiny" tone="muted" numberOfLines={1} style={styles.label}>{label}</Text> : null;

  const content = (
    <View style={[styles.stack, style]}>
      <View style={chip}>
        {/* @ts-expect-error icon name is validated by caller against the chosen family */}
        <Comp name={name} size={iconSize} color={soft ? color : '#FFFFFF'} />
      </View>
      {labelColor}
    </View>
  );

  if (!onPress) {
    // Decorative inside a pressable row: only claim an accessible name when there is one.
    if (accessibilityLabel == null && label == null) return content;
    return (
      <View accessible accessibilityRole="text" accessibilityLabel={accessibilityLabel ?? label}>
        {content}
      </View>
    );
  }

  return (
    <Pressable
      onPress={onPress}
      accessibilityRole="button"
      accessibilityLabel={accessibilityLabel ?? label ?? name}
      style={({ pressed }) => pressed && styles.pressed}>
      {content}
    </Pressable>
  );
}

const styles = StyleSheet.create({
  stack: { alignItems: 'center' },
  label: { marginTop: spacing.xs, textAlign: 'center' },
  pressed: { opacity: 0.65, transform: [{ scale: 0.96 }] },
});