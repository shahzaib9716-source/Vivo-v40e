import { useEffect, useState } from 'react';
import { router } from 'expo-router';
import { Feather } from '@expo/vector-icons';
import { Pressable, ScrollView, StyleSheet, View } from 'react-native';
import Animated, { FadeIn, FadeOut } from 'react-native-reanimated';
import { SafeAreaView } from 'react-native-safe-area-context';

import { Button, Card, IconBadge, Logo, Text } from '@/components/ui';
import { readKey, writeKey } from '@/state/storage';
import { radius, spacing, useTheme } from '@/theme';

/**
 * Sentra Bridge — the child side's setup run, cloned step for step from the Pinardin permission
 * wizard (pinardin/child/ screenshots): an intro card, then 22 permission steps, each with the
 * progress dots at the top, the step title, a mock of the page Android is about to open, the
 * step's own action label and a Continue button. Finished once → persisted → the bridge hides
 * itself and the dashboard is what opens from then on.
 */

export const BRIDGE_DONE_KEY = 'sentra.bridge.done';

interface Step {
  title: string;
  body: string;
  /** The Android page this step is about to open, drawn as a small mock card. */
  page: string;
  rows: { label: string; hint?: string }[];
  /** The step's own action label (Pinardin varies it per step). */
  action: string;
  /** Step 1 shows the how-to video tile above its button. */
  video?: boolean;
}

export const STEPS: Step[] = [
  {
    title: 'Allow access to the Accessibility service',
    body: 'Sentra reads what is on the screen so it can step in the moment a limit or bedtime starts.',
    page: 'Accessibility',
    rows: [{ label: 'Downloaded apps', hint: 'Sentra · Off' }],
    action: 'Enable like the video above',
    video: true,
  },
  {
    title: 'Allow the restrictions',
    body: 'Android blocks sideloaded apps until you allow their restricted settings. Open App info, tap ⋮ and allow them.',
    page: 'App info · restricted settings',
    rows: [{ label: 'Allow restricted settings', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Allow the app to appear on top',
    body: 'Sentra has to stay above other apps so its panels and lock screens appear in time.',
    page: 'Display over other apps',
    rows: [{ label: 'Allow display over other apps', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Allow usage access',
    body: 'Usage access reports which apps are open and for how long — it is what the Top 4 list is built from.',
    page: 'Usage access',
    rows: [{ label: 'Permit usage access', hint: 'Sentra · Off' }],
    action: 'Continue',
  },
  {
    title: 'Turn on notification access',
    body: 'Notification access carries new messages so word alerts and check-ins reach your parent.',
    page: 'Notification access',
    rows: [{ label: 'Sentra', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Turn off battery optimisation',
    body: 'Batteries kill background apps. Optimisation off keeps the service alive overnight.',
    page: 'App battery usage',
    rows: [{ label: 'Allow background usage', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Let it always run in the background',
    body: 'Allow Sentra to keep running while the phone sleeps, so schedules fire on time.',
    page: 'Background run',
    rows: [{ label: 'Let it always run in the background' }],
    action: 'Allow',
  },
  {
    title: 'Allow installing updates',
    body: 'Sentra updates itself outside the store, the same way it was installed.',
    page: 'Install unknown apps',
    rows: [{ label: 'Allow from this source', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Set this app as the caller ID app',
    body: 'Call screening needs Sentra named as the caller ID and spam app before it can filter calls.',
    page: 'Caller ID & spam app',
    rows: [{ label: 'Sentra', hint: 'None' }],
    action: 'Continue',
  },
  {
    title: 'Auto-start',
    body: 'Auto-start brings the service back when the phone reboots.',
    page: 'Auto-start',
    rows: [{ label: 'Sentra', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Background activity',
    body: 'Let it wake in the background so arrival alerts and schedules are never late.',
    page: 'Background activity',
    rows: [{ label: 'Background activity', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Allow access to location',
    body: 'Location powers saved places, arrival alerts and the live map your parent sees.',
    page: 'Location permission',
    rows: [{ label: 'While using the app' }],
    action: 'Continue',
  },
  {
    title: 'Allow location all the time',
    body: 'All-the-time location keeps those alerts working with the screen off.',
    page: 'Location permission',
    rows: [{ label: 'Allow all the time' }],
    action: 'Continue',
  },
  {
    title: 'Allow access to physical activity',
    body: 'Activity recognition keeps motion-based check-ins and ordinary movement apart.',
    page: 'Physical activity',
    rows: [{ label: 'Allow' }],
    action: 'Continue',
  },
  {
    title: 'Allow access to call history',
    body: 'Call history feeds the recent-calls part of your activity feed.',
    page: 'Phone',
    rows: [{ label: 'Call logs · Allow' }],
    action: 'Continue',
  },
  {
    title: 'Allow access to the microphone',
    body: 'The microphone is used only for voice check-ins you start yourself.',
    page: 'Microphone',
    rows: [{ label: 'Record audio · While using the app' }],
    action: 'Continue',
  },
  {
    title: 'Allow access to the camera',
    body: 'The camera is used only for photo check-ins you start yourself.',
    page: 'Camera',
    rows: [{ label: 'Take pictures and video · While using the app' }],
    action: 'Continue',
  },
  {
    title: 'Activate as a device admin app',
    body: 'Device admin lets your parent lock the screen when a limit is reached.',
    page: 'Activate device admin app',
    rows: [{ label: 'Lock the screen', hint: 'Control how and when the screen locks' }],
    action: 'Activate',
  },
  {
    title: 'Allow full control of your device',
    body: 'Android’s own wording for the same accessibility service: view and control the screen, view and perform actions.',
    page: 'Sentra',
    rows: [
      { label: 'View and control screen' },
      { label: 'View and perform actions' },
    ],
    action: 'Allow',
  },
  {
    title: 'Hide the app',
    body: 'The child side hides its launcher icon and shows up as Settings instead, so nothing looks out of place.',
    page: 'App settings',
    rows: [{ label: 'Settings shortcut', hint: 'Off' }],
    action: 'Continue',
  },
  {
    title: 'Turn off its notification',
    body: 'Long-press the Sentra notification and switch it off. The service keeps running either way.',
    page: 'Foreground notification',
    rows: [{ label: 'Allow notifications', hint: 'On' }],
    action: 'Turn off notifications',
  },
  {
    title: 'Check everything is on',
    body: 'One last pass: open any entry that still shows Off, then finish the setup.',
    page: 'Set Up the child’s Device',
    rows: [
      { label: 'Accessibility service', hint: 'Done' },
      { label: 'Notification access', hint: 'Done' },
      { label: 'Device admin', hint: 'Done' },
    ],
    action: 'Done',
  },
];

/** The dot row Pinardin shows at the top of every step: green check, ringed current, grey ahead. */
function ProgressDots({ at }: { at: number }) {
  const { colors } = useTheme();
  return (
    <View style={styles.dots} accessibilityRole="progressbar" accessibilityValue={{ min: 1, max: STEPS.length, now: at}}>
      {STEPS.map((step, index) => {
        const done = index < at - 1;
        const current = index === at - 1;
        return (
          <View
            key={step.title}
            style={[
              styles.dot,
              done && { backgroundColor: colors.success, borderColor: colors.success },
              current && { backgroundColor: colors.primary, borderColor: colors.primary },
              !done && !current && { backgroundColor: 'transparent', borderColor: colors.border },
            ]}>
            {done ? <Feather name="check" size={8} color="#FFFFFF" /> : null}
          </View>
        );
      })}
    </View>
  );
}

/** The mock of the Android page the step is about to open, in the panel style of the app. */
function PageMock({ step }: { step: Step }) {
  const { colors } = useTheme();
  return (
    <Card style={styles.mock}>
      <Text variant="tiny" tone="faint">
        {step.page.toUpperCase()}
      </Text>
      {step.rows.map((row) => (
        <View key={row.label} style={styles.mockRow}>
          <View style={{ flex: 1 }}>
            <Text variant="small" tone="muted" numberOfLines={2}>
              {row.label}
            </Text>
            {row.hint ? (
              <Text variant="tiny" tone="faint">
                {row.hint}
              </Text>
            ) : null}
          </View>
          <View style={[styles.mockToggle, { backgroundColor: colors.surfaceAlt, borderColor: colors.border }]}>
            <View style={[styles.mockKnob, { backgroundColor: colors.textFaint }]} />
          </View>
        </View>
      ))}
    </Card>
  );
}

export default function Bridge() {
  const { colors } = useTheme();
  /** 0 = intro, 1..STEPS.length = the permission steps. */
  const [step, setStep] = useState(0);

  // Auto-hides: a bridge that already finished never shows its wizard again.
  useEffect(() => {
    let active = true;
    void readKey(BRIDGE_DONE_KEY).then((flag) => {
      if (active && flag === '1') router.replace('/(child)/dashboard');
    });
    return () => {
      active = false;
    };
  }, []);

  const intro = step === 0;
  const current = intro ? null : STEPS[step - 1];
  const last = step === STEPS.length;

  function finish() {
    void writeKey(BRIDGE_DONE_KEY, '1');
    router.replace('/(child)/dashboard');
  }

  return (
    <View style={{ flex: 1, backgroundColor: colors.bg }}>
      <SafeAreaView style={{ flex: 1 }}>
        <ScrollView contentContainerStyle={styles.body} showsVerticalScrollIndicator={false}>
          {intro ? (
            <Animated.View entering={FadeIn.duration(220)} exiting={FadeOut.duration(140)} style={styles.intro}>
              <Logo size={76} color={colors.primary} />
              <Text variant="h1" center style={{ marginTop: spacing.lg }}>
                Set Up the child’s Device
              </Text>
              <Text variant="body" tone="muted" center style={{ maxWidth: 300 }}>
                Twenty-two permissions, about three minutes. Every step says exactly what Android is about to ask for.
              </Text>
              <View style={[styles.introArt, { backgroundColor: colors.surfaceAlt, borderColor: colors.border }]}>
                <IconBadge name="smartphone" color={colors.primary} size={64} />
                <Feather name="shield" size={22} color={colors.success} style={styles.introArtBadge} />
              </View>
            </Animated.View>
          ) : current ? (
            <Animated.View key={step} entering={FadeIn.duration(200)}>
              <ProgressDots at={step} />
              <Text variant="tiny" tone="faint" center style={styles.counter}>
                Step {step} of {STEPS.length}
              </Text>
              <Text variant="h2" center style={styles.stepTitle}>
                {current.title}
              </Text>
              <Text variant="body" tone="muted" center style={styles.stepBody}>
                {current.body}
              </Text>
              {current.video ? (
                <View style={[styles.video, { backgroundColor: colors.surfaceAlt, borderColor: colors.border }]}>
                  <Feather name="play-circle" size={44} color={colors.primary} />
                  <Text variant="tiny" tone="muted">
                    How to switch it on — 40 seconds
                  </Text>
                </View>
              ) : null}
              <PageMock step={current} />
            </Animated.View>
          ) : null}
        </ScrollView>

        <View style={[styles.dock, { backgroundColor: colors.bg, borderTopColor: colors.border }]}>
          {intro ? (
            <Button label="Start" icon="arrow-right" full onPress={() => setStep(1)} />
          ) : (
            <>
              <Button
                label={current?.action ?? 'Continue'}
                icon={last ? 'check' : 'arrow-right'}
                full
                onPress={() => (last ? finish() : setStep(step + 1))}
              />
              <Pressable
                onPress={() => (step === 1 ? setStep(0) : setStep(step - 1))}
                accessibilityRole="button"
                accessibilityLabel="Previous step"
                style={({ pressed }) => [styles.back, pressed && { opacity: 0.6 }]}>
                <Feather name="chevron-left" size={16} color={colors.textFaint} />
                <Text variant="small" tone="faint">
                  {step === 1 ? 'Back to start' : 'Back'}
                </Text>
              </Pressable>
            </>
          )}
        </View>
      </SafeAreaView>
    </View>
  );
}

const styles = StyleSheet.create({
  body: { paddingHorizontal: spacing.xl, paddingTop: spacing.xl, paddingBottom: spacing.xxl },
  counter: { marginTop: spacing.sm, letterSpacing: 0.6, textTransform: 'uppercase' },
  stepTitle: { marginTop: spacing.md },
  stepBody: { marginTop: spacing.sm, lineHeight: 22 },
  dots: { flexDirection: 'row', flexWrap: 'wrap', gap: 5, justifyContent: 'center' },
  dot: {
    width: 12,
    height: 12,
    borderRadius: 6,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
  },
  video: {
    marginTop: spacing.lg,
    height: 150,
    borderRadius: radius.card,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: spacing.sm,
  },
  mock: { marginTop: spacing.lg, gap: spacing.sm },
  mockRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm },
  mockToggle: { width: 40, height: 24, borderRadius: 12, borderWidth: 1, justifyContent: 'center', paddingHorizontal: 3 },
  mockKnob: { width: 16, height: 16, borderRadius: 8 },
  intro: { alignItems: 'center', paddingTop: spacing.xl, gap: spacing.sm },
  introArt: {
    marginTop: spacing.xl,
    width: '100%',
    height: 190,
    borderRadius: radius.card,
    borderWidth: 1,
    alignItems: 'center',
    justifyContent: 'center',
  },
  introArtBadge: { position: 'absolute', bottom: 18, right: 22 },
  dock: {
    paddingHorizontal: spacing.xl,
    paddingTop: spacing.md,
    paddingBottom: spacing.xl,
    gap: spacing.sm,
    borderTopWidth: StyleSheet.hairlineWidth,
  },
  back: { flexDirection: 'row', alignItems: 'center', justifyContent: 'center', gap: 4, paddingVertical: spacing.sm },
});