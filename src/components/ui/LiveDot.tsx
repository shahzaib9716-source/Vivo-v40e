import { useEffect } from 'react';
import { StyleSheet, View } from 'react-native';
import Animated, { Easing, cancelAnimation, useAnimatedStyle, useSharedValue, withRepeat, withTiming } from 'react-native-reanimated';

import { useTheme } from '@/theme';

interface Props {
  /** Diameter of the core dot. */
  size?: number;
  /** Defaults to the Sentra "success glow" token. */
  color?: string;
  /** Draws the expanding halo. Off for dense rows where several dots share a screen. */
  halo?: boolean;
  /** Shown to screen readers. */
  label?: string;
}

/**
 * The pulsing "Live" dot (spec: success glow #34D399, pulsing dot for live states).
 * Two rings breathe out from a solid core — used in headers, badges and status panels.
 */
export function LiveDot({ size = 8, color, halo = true, label = 'Live' }: Props) {
  const { colors } = useTheme();
  const tint = color ?? colors.liveGlow;
  const pulse = useSharedValue(0);

  useEffect(() => {
    pulse.value = withRepeat(withTiming(1, { duration: 1600, easing: Easing.out(Easing.quad) }), -1, false);
    return () => cancelAnimation(pulse);
  }, [pulse]);

  const ring = useAnimatedStyle(() => ({
    opacity: (1 - pulse.value) * 0.5,
    transform: [{ scale: 1 + pulse.value * 1.7 }],
  }));
  const core = useAnimatedStyle(() => ({
    // A soft breath on the core so the dot never looks like a static bullet.
    opacity: 0.78 + 0.22 * Math.sin(pulse.value * Math.PI),
  }));

  // With no halo the dot occupies exactly `size`, so it can sit inline in pills and rows
  // without pushing the label away; the halo variant gets a 3x box so the rings stay centred
  // (Views do not clip, so the rings may also breathe past it).
  const box = halo ? size * 3 : size;

  return (
    <View
      accessible
      accessibilityRole="text"
      accessibilityLabel={label}
      style={[styles.wrap, { width: box, height: box }]}>
      {halo && (
        <Animated.View
          pointerEvents="none"
          style={[styles.halo, { width: box, height: box, borderRadius: box / 2, backgroundColor: tint }, ring]}
        />
      )}
      <Animated.View style={[styles.core, { width: size, height: size, borderRadius: size / 2, backgroundColor: tint }, core]} />
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: { alignItems: 'center', justifyContent: 'center' },
  halo: { position: 'absolute' },
  core: { alignItems: 'center', justifyContent: 'center' },
});