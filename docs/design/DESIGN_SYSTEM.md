# Design System

**Source locations:** `app/src/main/java/com/fem/linexa/ui/theme/haven/HavenColors.kt`,
`app/src/main/java/com/fem/linexa/ui/theme/haven/DesignTokens.kt`,
`app/src/main/java/com/fem/linexa/ui/theme/Theme.kt`,
`app/src/main/java/com/fem/linexa/ui/theme/Dimens.kt`,
`app/src/main/java/com/fem/linexa/ui/theme/Type.kt`,
`app/src/main/java/com/fem/linexa/domain/settings/ThemeMode.kt`,
`app/src/main/java/com/fem/linexa/domain/settings/ColorTheme.kt`,
`app/src/main/java/com/fem/linexa/domain/settings/DesignStyle.kt`

---

## 1. Purpose

This document describes Linexa's design tokens and its dual design-system
switching: colors, typography, spacing, shapes, strokes, motion and the
projection of tokens onto Material 3. It references values; interaction rules
live in [`UI_UX_GUIDELINES.md`](./UI_UX_GUIDELINES.md).

---

## 2. Three independent preference axes

Three persisted settings decide the visual result, and changing one never
resets another:

| Axis | Type | Default | Persisted key |
|---|---|---|---|
| Light/dark | `ThemeMode` | `SYSTEM` | stable string key |
| Accent palette | `ColorTheme` | `ALPINE_BLUE` | stable string key |
| Visual language | `DesignStyle` | `PROMPT_NATIVE` | stable string key |

`DesignStyle` has two values:

- **`PROMPT_NATIVE`** (key `prompt_native`) — the default: monospace UI text,
  rectangular geometry, dashed hairlines, block-fill progress and
  command-line navigation (`# ` headings, bracketed chips, tab strip and
  command bar).
- **`HAVEN_EVOLVED`** (key `haven_evolved`) — the rounded, layered visual
  language used before the 0.3.0 selector was introduced: tone-step surfaces,
  no card borders, pill chips/segments, spring motion and the bottom pill
  navigation bar.

An absent, empty or unknown persisted design-style key resolves totally to
`PROMPT_NATIVE`; it never fails startup. Changing the style changes visuals
only and does not restart workspaces, terminals or services.

### 2.1 Runtime resolution

`DesignTokens.of(style)` returns one immutable token set per style:
`HavenStyleTokens` (identical to the historical Haven values) and
`PromptNativeTokens`. `LinexaTheme` publishes the active style into
`LocalDesignStyle`, `LocalDesignTokens` and `HavenStyle`. `HavenDim`,
`HavenType` and `HavenColors` are preserved as facades so call sites read the
active style without churn. `HavenStyle` itself starts at `HAVEN_EVOLVED` for
plain JVM/preview code outside `LinexaTheme`; the app composition always
publishes the persisted preference (defaulting to `PROMPT_NATIVE`).

Style branching (`if (style == …)`) belongs in `DesignTokens.kt` and the
skin-aware Haven primitives, not in screens.

---

## 3. Token chain

```
ThemeMode + ColorTheme + DesignStyle
  → HavenColors.paletteFor(theme, accent, style)
  → DesignTokens.of(style) (shapes, strokes, spacing, controls, type, motion, nav)
  → HavenDim / HavenType facades
  → ui/components/haven/*
  → screens
```

`HavenColors` is projected onto Material 3 `ColorScheme` via
`toMaterialScheme()`, so legacy Material 3 components inherit approximately
the active palette. The Material 3 scheme is a compatibility layer; Haven
components read the token layer directly.

### 3.1 Palette values (Haven Evolved baseline)

Dark palette:

| Token | Value |
|---|---|
| `bg` | `#101113` |
| `surface` | `#17181B` |
| `surface2` | `#1E2024` |
| `border` | white at 6% |
| `text` | `#F2F3F5` |
| `text2` | `#A8ADB4` |
| `muted` | `#6C7178` |
| `primary` | `#2AD178` |
| `red` / `amber` / `blue` | `#F87171` / `#FBBF24` / `#5AB8F0` |
| `terminal` | `#0A0E0F` |

Light palette:

| Token | Value |
|---|---|
| `bg` | `#F7F7F5` |
| `surface` | `#FFFFFF` |
| `surface2` | `#F0EFEC` |
| `border` | black at 7% |
| `text` | `#1A1C1E` |
| `text2` | `#5C6167` |
| `muted` | `#9AA0A6` |
| `primary` | `#0E9F5D` |
| `red` / `amber` / `blue` | `#D93025` / `#B45309` / `#3873B3` |
| `terminal` | `#0A0E0F` |

`ColorTheme` accent options (only the primary/tint changes; semantic colors
stay fixed):

| Theme | Dark accent | Light accent |
|---|---|---|
| `ALPINE_BLUE` (default) | `#2AD178` | `#0E9F5D` |
| `LAVENDER` | `#B9A7F5` | `#8B7BD8` |
| `FOREST` | `#34A853` | `#0E9F5D` |
| `SUNSET` | `#F28B54` | `#E5533C` |

Prompt Native applies its own base tonal palette (translucent/transparent
surfaces, `#0A0E0F` ground and higher-contrast text) and derives its light
palette from the same mapping. Unknown accent keys resolve to
`ALPINE_BLUE`.

---

## 4. Shapes, strokes and controls

| Property | Haven Evolved | Prompt Native |
|---|---|---|
| Card / tile | 20 dp | 4 dp |
| Button / field | 14 dp | 4 dp |
| Sheet / dialog | 24 dp / 24 dp | 6 dp / 4 dp |
| Menu | 16 dp | 4 dp |
| Chips / status / segmented | pill (50%) | 2 dp / 2 dp / 4 dp |
| Toggle | 46×28 dp, 22 dp round knob | 44×24 dp, 16 dp square knob |
| Card border | none (tone steps) | 1 dp dashed hairline |
| Grouped card / sheet / dialog | none | 1 dp solid border |
| Progress bar | 6 dp rounded | 12 dp block-fill |
| Navigation | bottom pill bar | tab strip + command bar |
| Heading treatment | `H1` 28 sp, negative tracking, no prefix | monospace, bold, `# ` prefix, 22 sp |
| UI face | system sans | monospace |

Haven component spacing (`DesignSpacing`): screen gutter 20 dp / 16 dp
(Haven / Prompt Native), card padding 20 / 14 dp, card row horizontal 20 /
12 dp, card row vertical 14 / 11 dp. `Dimens.kt` keeps the 4-dp `Spacing`
grid (`xxs` 2 dp through `huge` 48 dp), `Corners`, `Elevation`, `IconSize`
and `TouchTarget`. `Dimens.Corners` and `Dimens.Elevation` have no active
call sites; treat the style token sets as the active vocabulary.

Control heights remain 40 dp buttons (`hbtn`), 34 dp icon buttons with a
40 dp hit target, 28 dp compact icons, 38 dp icon containers and 62 dp
minimum row height.

---

## 5. Typography

- **Haven Evolved:** `FontFamily.Default` (system sans) for chrome, labels,
  body text and headings; `CodeFontFamily` / `FontFamily.Monospace` for
  terminal content, commands, paths, IDs, logs and technical metrics.
- **Prompt Native:** monospace is the UI text face and headings carry the
  command-prompt prefix; technical metrics keep the same mono family.
- Use `asMono()` instead of setting font families ad hoc. `StatTypography`
  defines the larger numeric styles used by metric cards.
- Technical monospace styles pin `TextDirection.Ltr` and `TextAlign.Start` so
  paths and commands stay readable under every locale. Prose/heading styles
  leave `TextDirection` unspecified so Persian and Arabic text keep native
  bidi runs. Layout direction is locale-driven (Persian and Arabic are RTL);
  see [`ACCESSIBILITY_AND_LOCALIZATION.md`](./ACCESSIBILITY_AND_LOCALIZATION.md).
- Arabic-script locales disable letter-spacing and fix the prose line height
  through `HavenScript`; see the localization document for details.

---

## 6. Elevation and motion

Depth uses tone steps and hairline borders rather than shadows. A shadow is
reserved for a modal that needs separation from a transparent surface.
Motion profiles: `HAVEN_EVOLVED` uses `MotionFeel.SPRING`; `PROMPT_NATIVE`
uses `MotionFeel.STEPPED` with a stepped selection transition. Both keep the
short 90 ms tab crossfade and respect the platform animator scale.

---

## 7. Material 3 projection

`toMaterialScheme()` maps the active palette onto `ColorScheme`:

- background/surface/surfaceVariant from `bg`/`surface`/`surface2`
- primary/onPrimary from `primary`/`onPrimary`
- error from `red`
- outline from `border`
- text colors from `text`/`text2`/`muted`
- shape scale from `DesignShapes` (`materialExtraSmall` … `materialExtraLarge`);
  `materialPillControls` keeps stock Material 3 pill controls for Haven
  parity and routes them to the style's own button/toggle shape for Prompt
  Native.

Legacy Material 3 components use this projection. New components should use
the Haven component layer so they follow the active token set exactly.

---

## 8. Limitations

- Two shape vocabularies coexist in `Dimens.kt`: `HavenDim`/`DesignTokens`
  (used) and the older `Dimens.Corners` (declared, unused).
- Many screens still contain inline `.dp` values and direct Material 3
  colors; tokens are the target, not a fully enforced rule.
- No dynamic color. Palettes are fixed and do not follow the system wallpaper.
- Contrast ratios for accent palettes and both design styles have not been
  measured against WCAG AA.

---

## 9. Related documentation

- [`design/UI_UX_GUIDELINES.md`](./UI_UX_GUIDELINES.md) — philosophy and component rules
- [`design/ACCESSIBILITY_AND_LOCALIZATION.md`](./ACCESSIBILITY_AND_LOCALIZATION.md) — locale-driven RTL, semantics and translation status
- [`architecture/APPLICATION_ARCHITECTURE.md`](../architecture/APPLICATION_ARCHITECTURE.md) — package layering
