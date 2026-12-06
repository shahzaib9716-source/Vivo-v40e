import { useState } from 'react';
import { Pressable, StyleProp, StyleSheet, View, ViewStyle } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { InlineNote } from '@/components/InlineNote';
import { useStore } from '@/state/store';
import { spacing, useTheme } from '@/theme';

/**
 * The one-line "what this screen really shows" note, said where it matters and
 * dismissible once read (spec rule 2: every user-facing box can be closed).
 *
 * In a linked family the rules, requests, check-ins and messages are real: they travel
 * between the phones. The app does not read a phone's location, measure screen time or app use,
 * or lock anything on the phone: numbers and maps that would come from such readings are
 * examples, and these notes say so on the screens that show them. Outside a family everything
 * is sample data and the notes stay away.
 */
type Topic = 'location' | 'usage' | 'rules' | 'saved' | 'schedules' | 'demo';

const TEXT: Record<Topic, { title: string; detail: string }> = {
  location: {
    title: 'Example map and places',
    detail: 'Saved places and routes are examples. The latest shared coordinates come from your child’s Android phone.',
  },
  usage: {
    title: 'Example usage numbers',
    detail: 'Usage figures on this screen are examples. Open Activity for the latest Android usage report shared by your child.',
  },
  rules: {
    title: 'Rules are agreements',
    detail:
      'The daily limit, app rules and a screen-time break sync to your child’s Sentra app. Eligible apps can be suspended on device-owner Android phones.',
  },
  schedules: {
    title: 'Family schedules',
    detail:
      'Schedules use the child phone’s local time. On a device-owner Android installation they suspend enrolled eligible apps at the next policy check. Android controls check timing.',
  },
  saved: {
    title: 'Saved for your family, not enforced',
    detail: 'What you set here is saved and shared with the other parents in your family. It is not shown on your child’s phone yet.',
  },
  demo: {
    title: 'Example controls',
    detail: 'The switches on this screen are examples. They are not saved, not sent to your child’s phone, and change nothing.',
  },
};

export function DataNote({ about, style }: { about: Topic; style?: StyleProp<ViewStyle> }) {
  const { colors } = useTheme();
  const { live } = useStore();
  const [dismissed, setDismissed] = useState(false);
  if (!live || dismissed) return null;
  const text = TEXT[about];
  return (
    <View style={[{ marginBottom: spacing.lg }, style]}>
      <InlineNote tone="neutral" icon="info" title={text.title} detail={text.detail} />
      <Pressable
        onPress={() => setDismissed(true)}
        hitSlop={8}
        accessibilityRole="button"
        accessibilityLabel={`Dismiss: ${text.title}`}
        style={({ pressed }) => [styles.close, pressed && { opacity: 0.6 }]}>
        <Feather name="x" size={14} color={colors.textFaint} />
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  close: { position: 'absolute', top: 8, right: 8, padding: 4 },
});