import { useCallback } from 'react';
import { Stack, useFocusEffect } from 'expo-router';

import { useStore } from '@/state/store';
import { palette, useTheme } from '@/theme';

/**
 * The child side is a hidden bridge, not an app with rooms: one flow of permission steps
 * (`bridge`) that hides itself the moment it is finished, and the small dashboard it opens into.
 *
 * It is presented like a Settings page on purpose (see docs/REBUILD_TRACKER.md) — the child only
 * ever meets Sentra Bridge and what it shows afterwards. No tab bar, no deep links to wander into.
 */
export default function ChildLayout() {
  const { mode } = useTheme();
  const { setRole } = useStore();

  // Whichever way this side was reached (welcome screen, deep link, web reload, Back), screens
  // that read the role see the right one.
  useFocusEffect(
    useCallback(() => {
      setRole('child');
    }, [setRole]),
  );

  return (
    <Stack
      screenOptions={{
        headerShown: false,
        contentStyle: { backgroundColor: palette[mode].bg },
        animation: 'fade',
      }}>
      <Stack.Screen name="bridge" options={{ animation: 'fade', gestureEnabled: false }} />
      <Stack.Screen name="dashboard" options={{ animation: 'fade' }} />
    </Stack>
  );
}