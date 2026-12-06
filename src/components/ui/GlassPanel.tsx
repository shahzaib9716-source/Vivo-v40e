import { ReactNode } from 'react';
import { Pressable, StyleProp, StyleSheet, View, ViewStyle } from 'react-native';
import { BlurView } from 'expo-blur';

import { radius, shadow, spacing, useTheme } from '@/theme';

interface Props {
  children: ReactNode;
  style?: StyleProp<ViewStyle>;
  onPress?: () => void;
  padded?: boolean;
  /** Blur strength for the backdrop. Native blur; web falls back to a soft wash. */
  intensity?: number;
  /** Corner radius in points — 20 matches the Sentra card spec. */
  corner?: number;
  /** Shadows the panel harder, for floating layers over maps and heroes. */
  floating?: boolean;
}

/**
 * Floating glass panel: a real backdrop blur (expo-blur) under a translucent slate wash,
 * a 1px white-6% edge and a soft violet shadow (spec: "map full-bleed + floating glass panel").
 * With no `children` the panel is decorative, so nothing behind it is hidden from readers.
 */
export function GlassPanel({ children, style, onPress, padded = true, intensity = 35, corner = radius.card, floating = false }: Props) {
  const { colors, mode } = useTheme();

  const frame: ViewStyle = {
    borderRadius: corner,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: colors.glassBorder,
    overflow: 'hidden',
    ...(padded ? { padding: spacing.lg } : null),
    ...(floating ? shadow(3) : shadow(2)),
  };
  // Flattened so caller padding replaces the default, like Card does.
  const merged = StyleSheet.flatten([frame, style]);

  const inner = (
    <View style={merged}>
      <BlurView
        pointerEvents="none"
        // absoluteFill inside a rounded, overflow-hidden frame keeps the blur clipped to the corners.
        style={StyleSheet.absoluteFill}
        tint={mode === 'dark' ? 'dark' : 'light'}
        intensity={intensity}
      />
      {/* The wash keeps contrast for text even where the platform skips real blur. */}
      <View pointerEvents="none" style={[StyleSheet.absoluteFill, { backgroundColor: colors.glassFill }]} />
      <View>{children}</View>
    </View>
  );

  if (!onPress) return inner;

  return (
    <Pressable
      onPress={onPress}
      accessibilityRole="button"
      style={({ pressed }) => pressed && { opacity: 0.9, transform: [{ scale: 0.99 }] }}>
      {inner}
    </Pressable>
  );
}