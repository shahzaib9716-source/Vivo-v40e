
# HAVEN UI OVERHAUL SPEC v2 ("Better than Pinardin")
Mission: owner said current Haven UI is "kachra" vs Pinardin. Rebuild the look&feel
using extracted Pinardin design DNA but FIX their weaknesses. Keep all logic intact.

## PINARDIN DNA (extracted from 53 parent screenshots)
- Dark navy base #0F172A, slate panels #1E293B, bright-blue accent #2563EB
- White primary text, #94A3B8 secondary, #475569 inactive
- Spacing: 4/8/12/16/24 scale; 56px nav bars; 48px buttons; 44x24 toggles
- Card list items: 40px icon + 12px gap + 16px title + 14px subtitle + chevron
- Bottom sheets: 16px top radius, rgba overlay, visible close X
- Segmented controls w/ blue active; blue full-width CTAs; native app icons

## PINARDIN WEAKNESSES TO BEAT (our wins)
1. Low-contrast secondary text -> ours: #A5B4FC-tinted secondary, 15px, lh 1.45
2. Modals w/o close buttons -> ours: always X + backdrop tap
3. Dead empty states -> ours: illustration + one-line why + actionable CTA button
4. Text-only active states -> ours: filled pills/backgrounds
5. Unlabeled icon buttons -> ours: icons WITH 11px labels underneath
6. No save feedback -> ours: subtle toast/snackbar on every mutation
7. Cluttered map hub -> ours: layered sheet-map with draggable handle
8. Dense paragraph copy -> ours: 2-line max + "Learn more" expander
9. Monochrome grids (indistinguishable) -> ours: tinted icon chips (color per category)
10. No search in long lists -> ours: sticky search bar for app/notification lists

## HAVEN BRAND DELTA (distinct, prettier)
- Base: #0B1220 deeper than Pinardin for OLED punch
- Panels: gradient slate #111C2E -> #16233A
- Accent: violet #7C6FF0 (primary), cyan #4FD1E8 (live/data), coral #FF6B6B (danger)
- Success glow: #34D399 for Live states, pulsing dot
- Typography: existing theme; titles 20/semibold, body 15, captions 12
- Cards: radius 20, border 1px rgba(255,255,255,0.06), soft shadow

## SCREENS TO RESKIN (parent)
1. dashboard.tsx - hero child-card w/ avatar, live dots per status, tile grid w/
   tinted chips (calls-green, msgs-cyan, screen-violet, web-orange, loc-blue),
   Activity feed preview at bottom (recent 3 alerts)
2. monitoring.tsx - segmented tabs get filled active pill; empty states get
   illustration circles + CTA ("Pair child device"); word-hit entries glow amber
3. location.tsx - map full-bleed + floating glass panel (blur) w/ address chip,
   Live pulsing dot, route CTA; Places row carousel under map
4. family.tsx - avatar rows w/ role chips, big inviting "Add child" ghost card
5. controls.tsx - section cards w/ tinted icon chips + right-side mini-badges,
   consistent 56px rows
6. notifications.tsx - filter chips filled-active style, unread glow, mark-all
   floating action
7. (child)/home.tsx - hero gradient, big centered ring (screen time left), SOS
   redesigned as press-and-hold circular button (vibration + ripple)
8. (child)/live.tsx - full-black immersive, glass control dock

## COMPONENTS TO ADD (src/components/ui/)
- GlassPanel.tsx (blur backdrop panel)
- IconChip.tsx (rounded-square tinted icon holder, 8 color categories)
- EmptyState.tsx (illustration circle + title + body + CTA prop)
- LiveDot.tsx (pulsing green dot, used in headers/badges)
- SectionHeader.tsx (uppercase kicker + title + optional right-slot)

## CONSTRAINTS
- Logic untouched; styling/layout/components only
- All colors via theme/index.ts additions (extend, don't break existing keys)
- tsc/eslint/expo export must pass
- Commit message: 'feat(ui-v2): Pinardin-beater visual overhaul - part 1 (parent)'
- Part 2 (child screens + micro-interactions) follows in a second commit
