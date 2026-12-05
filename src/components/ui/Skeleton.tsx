import { useEffect, useState } from 'react';
import { Animated, StyleProp, ViewStyle } from 'react-native';

import { radius, spacing, useTheme } from '@/theme';

interface Props {
  width?: number | `${number}%`;
  height?: number;
  /** Round the block into a pill instead of a small rectangle. */
  pill?: boolean;
  style?: StyleProp<ViewStyle>;
}

/**
 * A pulsing placeholder block for content that is still arriving.
 * Used where data loads asynchronously (live monitoring rows, the first
 * location report) so the layout is already true before the payload lands.
 */
export function Skeleton({ width = '100%', height = spacing.lg, pill, style }: Props) {
  const { colors } = useTheme();
  const [pulse] = useState(() => new Animated.Value(0.55));

  useEffect(() => {
    const loop = Animated.loop(
      Animated.sequence([
        Animated.timing(pulse, { toValue: 1, duration: 700, useNativeDriver: true }),
        Animated.timing(pulse, { toValue: 0.55, duration: 700, useNativeDriver: true }),
      ]),
    );
    loop.start();
    return () => loop.stop();
  }, [pulse]);

  return (
    <Animated.View
      accessibilityElementsHidden
      importantForAccessibility="no-hide-descendants"
      style={[
        {
          width,
          height,
          borderRadius: pill ? radius.pill : radius.sm,
          backgroundColor: colors.surfaceAlt,
          opacity: pulse,
        },
        style,
      ]}
    />
  );
}