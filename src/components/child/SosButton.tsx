import { useEffect, useRef, useState } from 'react';
import { Pressable, StyleSheet, Vibration } from 'react-native';
import Svg, { Circle } from 'react-native-svg';
import Animated, {
  Easing,
  useAnimatedProps,
  useAnimatedStyle,
  useSharedValue,
  withSequence,
  withTiming,
} from 'react-native-reanimated';

import { Text } from '@/components/ui';
import { spacing, useTheme } from '@/theme';

const AnimatedCircle = Animated.createAnimatedComponent(Circle);

/** Long enough to survive a pocket tap, short enough to feel instant when it matters. */
const HOLD_MS = 900;
const SIZE = 124;
const STROKE = 7;

interface Props {
  /** True while this child's SOS is on: the button then cancels instead of triggering. */
  active: boolean;
  onTrigger: () => void;
  onClear: () => void;
}

/**
 * Spec: "SOS redesigned as press-and-hold circular button (vibration + ripple)".
 * A real hold gate — an arc fills while you press, cancelling short presses — then a hard
 * vibration and a ripple burst on fire. Screen-reader users get the same action on a
 * standard "activate", since a hold gesture is not equivalent for everyone.
 *
 * Shared values are read with get() and written with set(): the React Compiler treats
 * `.value =` assignment inside these closures as an illegal mutation.
 */
export function SosButton({ active, onTrigger, onClear }: Props) {
  const { colors } = useTheme();
  const progress = useSharedValue(0);
  const rippleScale = useSharedValue(1);
  const rippleOpacity = useSharedValue(0);
  const pulse = useSharedValue(0);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [holding, setHolding] = useState(false);

  useEffect(
    () => () => {
      if (timer.current) clearTimeout(timer.current);
    },
    [],
  );

  const r = (SIZE - STROKE) / 2;
  const circumference = 2 * Math.PI * r;

  const dashProps = useAnimatedProps(() => ({ strokeDashoffset: circumference * (1 - progress.get()) }));
  const rippleStyle = useAnimatedStyle(() => ({
    opacity: rippleOpacity.get(),
    transform: [{ scale: rippleScale.get() }],
  }));
  const centerStyle = useAnimatedStyle(() => ({ transform: [{ scale: 1 + pulse.get() * 0.05 }] }));

  const fire = () => {
    timer.current = null;
    setHolding(false);
    progress.set(0);
    rippleScale.set(1.02);
    rippleOpacity.set(1);
    rippleScale.set(withTiming(1.9, { duration: 540, easing: Easing.out(Easing.quad) }));
    rippleOpacity.set(withTiming(0, { duration: 540 }));
    pulse.set(withSequence(withTiming(1, { duration: 130 }), withTiming(0, { duration: 520 })));
    // A pocket SOS must be felt: one firm buzz on fire, a softer one on cancel.
    Vibration.vibrate(active ? 35 : 90);
    if (active) onClear();
    else onTrigger();
  };

  const begin = () => {
    if (timer.current) return;
    setHolding(true);
    progress.set(withTiming(1, { duration: HOLD_MS, easing: Easing.linear }));
    timer.current = setTimeout(fire, HOLD_MS);
  };

  const cancel = () => {
    setHolding(false);
    if (timer.current) {
      clearTimeout(timer.current);
      timer.current = null;
    }
    progress.set(withTiming(0, { duration: 200, easing: Easing.out(Easing.quad) }));
  };

  const tint = colors.coral;

  return (
    <Pressable
      onPressIn={begin}
      onPressOut={cancel}
      accessible
      accessibilityRole="button"
      accessibilityLabel={active ? 'Cancel SOS' : 'Send an SOS to your family'}
      accessibilityHint="Press and hold for one second"
      accessibilityActions={[{ name: 'activate', label: active ? 'Cancel SOS' : 'Send an SOS' }]}
      onAccessibilityAction={(event) => {
        if (event.nativeEvent.actionName === 'activate') fire();
      }}
      style={({ pressed }) => [
        styles.button,
        { backgroundColor: active ? colors.danger : tint + '14' },
        pressed && { transform: [{ scale: 0.97 }] },
      ]}>
      {/* Ripple: one expanding ring that only exists on a successful fire. */}
      <Animated.View pointerEvents="none" style={[styles.ripple, { borderColor: tint }, rippleStyle]} />
      {/* Hold arc: redrawn every frame of the hold, so it reads as a timer running out. */}
      <Svg width={SIZE} height={SIZE} style={[StyleSheet.absoluteFill, { transform: [{ rotate: '-90deg' }] }]}>
        <Circle
          cx={SIZE / 2}
          cy={SIZE / 2}
          r={r}
          stroke={active ? 'rgba(255,255,255,0.35)' : tint + '33'}
          strokeWidth={STROKE}
          fill="none"
        />
        <AnimatedCircle
          cx={SIZE / 2}
          cy={SIZE / 2}
          r={r}
          stroke={active ? '#FFFFFF' : tint}
          strokeWidth={STROKE}
          fill="none"
          strokeDasharray={circumference}
          animatedProps={dashProps}
          strokeLinecap="round"
        />
      </Svg>

      <Animated.View style={[styles.core, centerStyle]} pointerEvents="none">
        <Text variant="h2" color={active ? '#FFFFFF' : tint}>
          SOS
        </Text>
        <Text variant="tiny" color={active ? '#FFFFFF' : colors.textMuted}>
          {holding ? 'Keep holding…' : active ? 'Hold to cancel' : 'Hold to send'}
        </Text>
      </Animated.View>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  button: {
    width: SIZE,
    height: SIZE,
    borderRadius: SIZE / 2,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255,255,255,0.08)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  ripple: {
    position: 'absolute',
    width: SIZE,
    height: SIZE,
    borderRadius: SIZE / 2,
    borderWidth: 2,
  },
  core: { alignItems: 'center', justifyContent: 'center', gap: 2, paddingHorizontal: spacing.md },
});