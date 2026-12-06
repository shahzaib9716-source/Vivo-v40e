import { useCallback, useEffect, useState } from 'react';
import { Pressable, StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { device, type SurvivalStatus } from '@/sync/androidDevice';
import { Card, Text } from '@/components/ui';
import { radius, spacing, useTheme } from '@/theme';

/**
 * SurvivalCard — the friendly cousin of Pinardin's nag-screen.
 *
 * Shows a calm amber card ONLY when a pillar of Sentra's child-side protection is off, with a
 * one-tap fix that deep-links straight to the exact system page. Self-heals: the native keeper
 * re-runs every 15 minutes; a fix flips this to green without reopening the app.
 */
export function SurvivalCard() {
  const { colors } = useTheme();
  const [status, setStatus] = useState<SurvivalStatus | null>(null);

  const refresh = useCallback(async () => {
    if (!device?.survivalStatus) return;
    try { setStatus(await device.survivalStatus()); } catch { /* leave as-is */ }
  }, []);

  useEffect(() => {
    const kick = setTimeout(() => { refresh(); }, 0);
    const lost = device?.addListener?.('onSurvivalLost', () => refresh());
    const ok = device?.addListener?.('onSurvivalOk', () => refresh());
    // Kick the periodic keeper while the child is looking at the app.
    device?.survivalEnsure?.().catch(() => {});
    return () => { clearTimeout(kick); lost?.remove(); ok?.remove(); };
  }, [refresh]);

  if (!device || !status) return null;           // parent side or non-Android: nothing to guard
  const mod = device;
  const issues: { key: keyof SurvivalStatus; label: string; fix: () => void }[] = [];
  if (!status.accessibility) issues.push({
    key: 'accessibility', label: 'Sentra Guardian is off — tap to switch it on',
    fix: () => mod.openA11ySettings?.().finally(refresh),
  });
  if (!status.battery_exempt) issues.push({
    key: 'battery_exempt', label: 'Allow Sentra to run in the background',
    fix: () => mod.requestBatteryExemption?.().finally(refresh),
  });
  if (!status.admin) issues.push({
    key: 'admin', label: 'Protect Sentra from being removed (optional)',
    fix: () => mod.openAdminActivation?.().finally(refresh),
  });

  if (issues.length === 0) return null;          // fully guarded: stay out of the child's face

  return (
    <View style={styles.stack}>
      {issues.map((issue) => (
        <Pressable
          key={issue.key}
          onPress={() => { issue.fix(); }}
          accessibilityRole="button"
          accessibilityHint={`Opens the Android setting so Sentra keeps protecting this phone.`}
        >
          <Card style={[styles.card, { backgroundColor: colors.surfaceAlt }]}>
            <Feather name="shield" size={18} color="#B45309" />
            <Text style={[styles.label, { color: '#7C3A02' }]}>{issue.label}</Text>
            <Feather name="chevron-right" size={16} color="#B45309" />
          </Card>
        </Pressable>
      ))}
    </View>
  );
}

const styles = StyleSheet.create({
  stack: { gap: spacing.sm, marginBottom: spacing.md },
  card: {
    flexDirection: 'row', alignItems: 'center', gap: spacing.sm,
    paddingVertical: spacing.md, paddingHorizontal: spacing.lg,
    borderRadius: radius.lg, borderWidth: 1, borderColor: '#F5D48F',
  },
  label: { flex: 1, fontWeight: '600' },
});
