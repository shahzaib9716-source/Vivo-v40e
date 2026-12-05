import { ReactNode } from 'react';
import { Pressable, StyleProp, ViewStyle, type AccessibilityRole, type AccessibilityState } from 'react-native';
import { useAnimatedStyle, useSharedValue, withSpring, withTiming } from 'react-native-reanimated';

interface Props {
  children: ReactNode;
  onPress?: () => void;
  /** Layout style for the touch target (padding, radius, colour, flex…). */
  style?: StyleProp<ViewStyle>;
  /** How far it dips while pressed, 0..1. */
  dip?: number;
  disabled?: boolean;
  accessibilityRole?: AccessibilityRole;
  accessibilityLabel?: string;
  accessibilityHint?: string;
  accessibilityState?: AccessibilityState;
}

/**
 * Part 2 micro-interactions: a springy press instead of an instant opacity flip.
 * The animation lives on a shared value and runs on the UI thread; it is attached to the
 * touch target itself, so layout, gap and border stay exactly where the caller put them.
 * Reads and writes use get()/set() (the React Compiler treats .value assignment as mutation).
 */
export function PressableScale({
  children,
  onPress,
  style,
  dip = 0.035,
  disabled,
  accessibilityRole = 'button',
  accessibilityLabel,
  accessibilityHint,
  accessibilityState,
}: Props) {
  const scale = useSharedValue(1);
  const opacity = useSharedValue(1);
  const animated = useAnimatedStyle(() => ({
    transform: [{ scale: scale.get() }],
    opacity: opacity.get(),
  }));

  return (
    <Pressable
      onPress={onPress}
      disabled={disabled}
      accessibilityRole={accessibilityRole}
      accessibilityLabel={accessibilityLabel}
      accessibilityHint={accessibilityHint}
      accessibilityState={accessibilityState}
      onPressIn={() => {
        scale.set(withSpring(1 - dip, { damping: 20, stiffness: 380, mass: 0.6 }));
        opacity.set(withTiming(0.88, { duration: 80 }));
      }}
      onPressOut={() => {
        scale.set(withSpring(1, { damping: 13, stiffness: 240, mass: 0.7 }));
        opacity.set(withTiming(1, { duration: 160 }));
      }}
      style={[style, disabled && { opacity: 0.5 }, animated] as StyleProp<ViewStyle>}>
      {children}
    </Pressable>
  );
}