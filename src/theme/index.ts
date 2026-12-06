import { useAppearance } from './appearance';
import { useColorScheme } from 'react-native';

/**
 * Sentra design system.
 * Original brand: a calm violet-indigo primary with a warm coral accent.
 * Not derived from any existing product — built for this project.
 */

const brand = {
  primary: '#5B51E0',
  primaryPressed: '#4A41C9',
  accent: '#FF7A59',
  success: '#16B981',
  warning: '#F59E0B',
  // Deep enough for white text on a filled red button or tag (4.8:1).
  danger: '#DC2626',
  info: '#3B9EFF',
};

export const palette = {
  light: {
    ...brand,
    bg: '#F6F6FB',
    surface: '#FFFFFF',
    surfaceAlt: '#F0F0F7',
    surfaceSunken: '#ECECF4',
    border: '#E7E7F0',
    hairline: '#EEEEF4',
    text: '#17161F',
    textMuted: '#5F5E73',
    textFaint: '#716F87',
    // Sentra v2 brand delta (docs/UI_OVERHAUL_SPEC.md). New keys only — existing keys stay valid.
    // Secondary copy: 15px, high contrast, with a hint of the violet brand.
    textSecondary: '#45435E',
    // Gradient panel fill: slate panels in dark, paper-on-paper in light.
    panelGradient: ['#FFFFFF', '#F4F4FB'] as const,
    // 1px card border, per spec.
    cardBorder: 'rgba(16,15,25,0.07)',
    glassFill: 'rgba(255,255,255,0.66)',
    glassBorder: 'rgba(16,15,25,0.08)',
    violet: '#6A5CE8',
    // Fill colour for controls that carry white labels (keeps text at 4.8:1 or better).
    primaryFill: '#5B51E0',
    cyan: '#0E9FBD',
    coral: '#E14B4B',
    liveGlow: '#0E9F6B',
    black: '#000000',
    // Status colours darkened for small text on light surfaces (4.5:1 or better).
    successText: '#0B7A55',
    warningText: '#92400E',
    dangerText: '#C5302F',
    onPrimary: '#FFFFFF',
    primarySoft: '#ECEAFC',
    accentSoft: '#FFEAE2',
    successSoft: '#DCF7ED',
    warningSoft: '#FDF0D8',
    dangerSoft: '#FDE4E4',
    infoSoft: '#E2F0FF',
    overlay: 'rgba(16,15,25,0.45)',
  },
  dark: {
    ...brand,
    primary: '#7A72F0',
    primaryPressed: '#6A62E0',
    // Sentra v2: deeper base than Pinardin's #0F172A, slate panels flying in a gradient.
    bg: '#0B1220',
    surface: '#111C2E',
    surfaceAlt: '#16233A',
    surfaceSunken: '#0E1626',
    border: '#243249',
    hairline: '#1A2740',
    text: '#F4F4FA',
    textMuted: '#A2A1B5',
    textFaint: '#8A899E',
    // Weakness #1 (Pinardin): secondary copy gets an indigo tint and more weight than #94A3B8.
    textSecondary: '#A5B4FC',
    // Gradient panel fill: #111C2E -> #16233A per the Sentra brand delta.
    panelGradient: ['#111C2E', '#16233A'] as const,
    // 1px card border, per spec.
    cardBorder: 'rgba(255,255,255,0.06)',
    glassFill: 'rgba(11,18,32,0.55)',
    glassBorder: 'rgba(255,255,255,0.12)',
    violet: '#7C6FF0',
    // Fill colour for controls that carry white labels: the deeper violet, 5.7:1 with white.
    primaryFill: '#5B51E0',
    cyan: '#4FD1E8',
    coral: '#FF6B6B',
    liveGlow: '#34D399',
    black: '#000000',
    successText: '#34D399',
    warningText: '#F59E0B',
    dangerText: '#FF6B6B',
    onPrimary: '#FFFFFF',
    primarySoft: '#262146',
    accentSoft: '#3A271F',
    successSoft: '#0F3329',
    warningSoft: '#3A2D12',
    dangerSoft: '#3A1D1F',
    infoSoft: '#132A42',
    overlay: 'rgba(0,0,0,0.6)',
  },
} as const;

export type ThemeColors = typeof palette.light;

export const spacing = {
  xs: 4,
  sm: 8,
  md: 12,
  lg: 16,
  xl: 20,
  xxl: 24,
  xxxl: 32,
  huge: 48,
} as const;

export const radius = {
  sm: 10,
  md: 14,
  lg: 18,
  xl: 24,
  card: 20,
  pill: 999,
} as const;

export const type = {
  display: { fontSize: 32, fontWeight: '800' as const, letterSpacing: -0.5 },
  h1: { fontSize: 26, fontWeight: '800' as const, letterSpacing: -0.4 },
  h2: { fontSize: 21, fontWeight: '700' as const, letterSpacing: -0.3 },
  h3: { fontSize: 17, fontWeight: '700' as const, letterSpacing: -0.2 },
  title: { fontSize: 16, fontWeight: '600' as const },
  body: { fontSize: 15, fontWeight: '500' as const },
  bodyStrong: { fontSize: 15, fontWeight: '700' as const },
  small: { fontSize: 13, fontWeight: '500' as const },
  smallStrong: { fontSize: 13, fontWeight: '700' as const },
  tiny: { fontSize: 11, fontWeight: '600' as const, letterSpacing: 0.2 },
  /** Weakness #1: captions at 12px per the Sentra typography rule. */
  caption: { fontSize: 12, fontWeight: '500' as const },
  /** Weakness #1: secondary copy at 15px with a 1.45 line height and a tinted colour. */
  lead: { fontSize: 15, fontWeight: '500' as const, lineHeight: 22, letterSpacing: 0.1 },
} as const;

/** Distinct accent colors per feature category, for icons and tiles. */
export const categoryColors = {
  screenTime: '#5B51E0',
  apps: '#12B5A6',
  web: '#F5862B',
  location: '#2E8BFF',
  schedules: '#8B5CF6',
  routines: '#EC4899',
  geofence: '#0EA5E9',
  reports: '#6366F1',
  rewards: '#F5A623',
  calls: '#34C759',
  messages: '#22C55E',
  social: '#E1306C',
  browsing: '#FF6A3D',
  youtube: '#FF3B30',
  keywords: '#A855F7',
  sos: '#FB4A4A',
  family: '#5B51E0',
} as const;

export function shadow(level: 1 | 2 | 3 = 1) {
  const presets = {
    1: { shadowColor: '#1A1340', shadowOpacity: 0.06, shadowRadius: 10, shadowOffset: { width: 0, height: 4 }, elevation: 2 },
    2: { shadowColor: '#1A1340', shadowOpacity: 0.1, shadowRadius: 18, shadowOffset: { width: 0, height: 8 }, elevation: 5 },
    3: { shadowColor: '#1A1340', shadowOpacity: 0.16, shadowRadius: 28, shadowOffset: { width: 0, height: 14 }, elevation: 10 },
  };
  return presets[level];
}

export function useTheme() {
  const system = useColorScheme();
  const { preference } = useAppearance();
  const scheme: 'light' | 'dark' = preference === 'Dark' || (preference === 'System' && system === 'dark') ? 'dark' : 'light';
  return { mode: scheme, colors: palette[scheme] } as const;
}
