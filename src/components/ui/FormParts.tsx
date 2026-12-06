import type { ComponentRef, ReactNode } from 'react';
import { useState } from 'react';
import {
  LayoutChangeEvent,
  Platform,
  Pressable,
  StyleProp,
  StyleSheet,
  TextInput,
  type TextInputProps,
  View,
  type ViewStyle,
} from 'react-native';
import { Feather } from '@expo/vector-icons';
import Animated, { FadeIn } from 'react-native-reanimated';

import { Button } from './Button';
import { Text } from './Text';
import { SectionLabel } from './misc';
import { radius, spacing, useTheme } from '@/theme';

/**
 * The four small form and list-action pieces SenTra's screens share: a labelled
 * field, a single-line input, a round icon button and an in-place confirmation
 * row. Rebuilt from the retired RuleForm sheet, styled to docs/UI_OVERHAUL_SPEC.md
 * (48px+ controls, pill icon buttons, danger confirm row that works on web too).
 */

interface FieldProps {
  label: string;
  /** Short value shown on the right of the label, e.g. a character count. */
  hint?: string;
  error?: string | null;
  children: ReactNode;
  onLayout?: (e: LayoutChangeEvent) => void;
  style?: StyleProp<ViewStyle>;
}

/** A labelled form section with an optional inline error underneath. */
export function Field({ label, hint, error, children, onLayout, style }: FieldProps) {
  const { colors } = useTheme();
  return (
    <View style={[styles.field, style]} onLayout={onLayout}>
      <View style={styles.fieldHead}>
        <SectionLabel style={styles.fieldLabel}>{label}</SectionLabel>
        {hint ? (
          <Text variant="tiny" tone="faint" numberOfLines={1}>
            {hint}
          </Text>
        ) : null}
      </View>
      {children}
      {error ? (
        <Animated.View entering={FadeIn.duration(160)} style={styles.fieldError} accessibilityLiveRegion="polite">
          <Feather name="alert-circle" size={14} color={colors.danger} />
          <Text variant="small" tone="danger" style={styles.flex}>
            {error}
          </Text>
        </Animated.View>
      ) : null}
    </View>
  );
}

/** The instance a `TextField` ref points at (focus, blur, clear). */
export type TextFieldRef = ComponentRef<typeof TextInput>;

interface TextFieldProps extends TextInputProps {
  invalid?: boolean;
  ref?: React.Ref<TextFieldRef>;
}

/** Single-line text input in the SenTra style, with focus and error borders. */
export function TextField({ invalid, style, onFocus, onBlur, ref, ...rest }: TextFieldProps) {
  const { colors } = useTheme();
  const [focused, setFocused] = useState(false);
  const borderColor = focused ? colors.primary : invalid ? colors.danger : colors.border;

  return (
    <TextInput
      ref={ref}
      placeholderTextColor={colors.textFaint}
      selectionColor={colors.primary}
      cursorColor={colors.primary}
      {...rest}
      onFocus={(e) => {
        setFocused(true);
        onFocus?.(e);
      }}
      onBlur={(e) => {
        setFocused(false);
        onBlur?.(e);
      }}
      style={[styles.input, { backgroundColor: colors.surface, borderColor, color: colors.text }, style]}
    />
  );
}

interface IconButtonProps {
  icon: keyof typeof Feather.glyphMap;
  /** Read by screen readers; the button itself shows only the icon. */
  label: string;
  onPress: () => void;
  tone?: 'muted' | 'danger';
}

/** A small round icon button for secondary actions on a card. */
export function IconButton({ icon, label, onPress, tone = 'muted' }: IconButtonProps) {
  const { colors } = useTheme();
  return (
    <Pressable
      onPress={onPress}
      hitSlop={8}
      accessibilityRole="button"
      accessibilityLabel={label}
      style={({ pressed }) => [
        styles.iconBtn,
        { backgroundColor: tone === 'danger' ? colors.dangerSoft : colors.surfaceAlt, borderColor: colors.border },
        pressed && styles.pressed,
      ]}>
      <Feather name={icon} size={16} color={tone === 'danger' ? colors.danger : colors.textMuted} />
    </Pressable>
  );
}

interface InlineConfirmProps {
  title: string;
  detail?: string;
  confirmLabel?: string;
  cancelLabel?: string;
  onConfirm: () => void;
  onCancel: () => void;
}

/** An in-place "are you sure?" row, so a destructive tap is never one stray tap away. */
export function InlineConfirm({
  title,
  detail,
  confirmLabel = 'Remove',
  cancelLabel = 'Cancel',
  onConfirm,
  onCancel,
}: InlineConfirmProps) {
  const { colors } = useTheme();
  return (
    <Animated.View
      entering={FadeIn.duration(160)}
      accessibilityRole="alert"
      style={[styles.confirm, { backgroundColor: colors.dangerSoft }]}>
      <View style={styles.confirmText}>
        <Feather name="alert-circle" size={16} color={colors.danger} style={styles.confirmIcon} />
        <View style={styles.flex}>
          <Text variant="smallStrong">{title}</Text>
          {detail ? (
            <Text variant="small" tone="muted">
              {detail}
            </Text>
          ) : null}
        </View>
      </View>
      <View style={styles.confirmActions}>
        <Button label={cancelLabel} size="sm" variant="secondary" onPress={onCancel} style={styles.flex} />
        <Button label={confirmLabel} size="sm" variant="danger" onPress={onConfirm} style={styles.flex} />
      </View>
    </Animated.View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  pressed: { opacity: 0.7 },

  field: { marginTop: spacing.md, marginBottom: spacing.sm },
  fieldHead: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: spacing.md,
    marginBottom: spacing.sm,
    marginRight: spacing.xs,
  },
  fieldLabel: { marginBottom: 0 },
  fieldError: { flexDirection: 'row', alignItems: 'center', gap: 6, marginTop: spacing.sm, marginLeft: spacing.xs },
  input: {
    height: 52,
    borderRadius: radius.card,
    borderWidth: 1.5,
    paddingHorizontal: spacing.lg,
    fontSize: 16,
    fontWeight: '600',
    // Web draws its own focus ring; the border colour already shows focus.
    outlineWidth: 0,
    ...(Platform.OS === 'web' ? ({ outlineStyle: 'none' } as object) : null),
  },

  iconBtn: {
    width: 36,
    height: 36,
    borderRadius: radius.pill,
    alignItems: 'center',
    justifyContent: 'center',
    borderWidth: StyleSheet.hairlineWidth,
  },
  confirm: { marginTop: spacing.md, padding: spacing.md, borderRadius: radius.card, gap: spacing.md },
  confirmText: { flexDirection: 'row', gap: spacing.sm },
  confirmIcon: { marginTop: 1 },
  confirmActions: { flexDirection: 'row', gap: spacing.sm },
});