# UI/UX Guidelines

**Source locations:** `app/src/main/java/com/fem/linexa/ui/theme/haven/`,
`app/src/main/java/com/fem/linexa/ui/theme/Dimens.kt`,
`app/src/main/java/com/fem/linexa/ui/theme/Type.kt`,
`app/src/main/java/com/fem/linexa/ui/components/haven/`,
`app/src/main/java/com/fem/linexa/ui/screens/intro/`,
`app/src/main/java/com/fem/linexa/navigation/NavGraph.kt`

---

## 1. Purpose

This is the reference for Linexa's UI philosophy and interaction rules:
navigation chrome, motion, component usage, first-run onboarding, and the
principles that keep screens consistent across two visual design styles.

Token values (colors, type sizes, spacing, shapes, strokes) are in
[`DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md). Accessibility and localization are
in [`ACCESSIBILITY_AND_LOCALIZATION.md`](./ACCESSIBILITY_AND_LOCALIZATION.md).

---

## 2. Design philosophy

Linexa offers two switchable visual languages over one interaction model:

- **Prompt Native** (default) — "minimal, command-line native": monospace UI
  text, rectangular geometry, dashed hairlines, block-fill progress, a tab
  strip with a command bar, and stepped selection motion.
- **Haven Evolved** — "minimal, spacious, premium": tone-step surfaces instead
  of borders, one soft-green primary per screen, monospaced data at readable
  sizes, pill chips and controls, hairline separators and spring motion.

Both styles are dark-first with light palettes as first-class designs rather
than inversions. The light/dark mode, accent palette and design style are
independent and persist separately.

### 2.1 Principles

1. **Single token chain.** Theme definition → `DesignTokens` → Haven
   components → screens. Screens and shared components should not hard-code
   colors, radii, or text styles, and style branching belongs in the token
   layer and skin-aware primitives.
2. **Explicit theming.** The app passes `darkTheme`, `colorTheme` and
   `designStyle` explicitly; theme state is not inferred from an ambient
   default. Changing style touches visuals only, never workspaces or terminal
   sessions.
3. **Data density with clarity.** Metrics use monospaced type, clear labels,
   and consistent units. Dense is not the same as cramped.
4. **Honest unknowns.** An unavailable value renders as a dash or an
   explanatory label, never as `0` or a fabricated number.
5. **Elevation by tone or hairline.** Surfaces separate by tone steps and
   borders rather than shadows.
6. **Locale-driven direction, bidi-aware.** The application chrome mirrors
   for Persian (`fa`) and Arabic (`ar`) and stays left-to-right for the
   other nine shipped languages. Text keeps its native bidi direction;
   terminal, command, code, path, VNC and remote-desktop content stays LTR in
   every language through scoped islands.

---

## 3. Navigation chrome

### 3.1 Structure

- **Phone:** three permanent tabs: Workspaces, Activity, Settings. Haven
  Evolved renders a bottom pill bar; Prompt Native renders a tab strip with a
  command bar.
- **Tablet (≥840 dp width):** persistent 238 dp `HavenSidebar` in place of the
  bottom bar.
- **Terminal:** an overlay, not a navigation route. `TerminalDeepLinkBus`
  opens it from whatever screen is active.
- **Workspace detail:** nested routes for features, files, packages, desktop,
  and settings.

Tab state uses `saveState`/`restoreState`, so returning to a tab restores its
scroll position and nested destination. Back behavior follows the real
navigation stack; there are no "jump home" shortcuts.

### 3.2 Predictive back and insets

Predictive back is enabled app-wide. The app draws edge-to-edge and applies
system-bar and navigation-bar insets at the screen level. Bottom-anchored
controls (for example the file manager's create button) sit above the
navigation bar rather than inside scrolling content.

---

## 4. First-run intro

On a fresh install (no persisted intro-complete flag), `MainActivity` routes
through the story-style intro before the main app. The intro covers the
splash, a language chooser, workspace/terminal/desktop/file pages, and a final
choice between **Guided setup** ("Create my first workspace") and **I know
Linux** ("Import a RootFS myself"). `IntroGate` treats an absent persisted
flag as `SHOW`; once completed or skipped the main surface is shown and the
flag is stored. The displayed intro layout follows the active design style
and the selected language direction.

### 4.1 Motion

- Tab switches use a short simultaneous crossfade (90 ms).
- Install progress uses the custom Canvas `BlobProgressIndicator`; there is no
  dependency on Material 3 Expressive or wavy-progress APIs.
- Lists and panels use `animate*`/`AnimatedVisibility` for state changes that
  benefit from continuity, not for decoration.
- No blur or glass effects; no `haze` dependency.
- Motion respects the system animator-duration scale where the platform
  supplies it.

---

## 5. Component rules

| Component family | Use | Notes |
|---|---|---|
| `WorkspaceCard`, `ShortcutCard`, `StatusPill`, `StatusDot`, `MiniSparkline`, `MetricCard` | Workspace and technical data | Dense layouts with explicit units |
| Haven cards and rows | Standard content surfaces | Prefer over custom `Surface` compositions |
| `HEmpty`, `HLoading`, `HError` | Empty, loading, and error states | Do not hand-roll per-screen variants |
| `HavenResource` (`HResourceCard`, `HResourceMetric`, `HMiniStat`, `HEmptyRail`, `ResourceText`) | Resource meters | Shared formatting and unavailable states |
| `HDialog` / Haven sheets | Dialogs and bottom sheets | Radius/border from the active design style |
| `LinexaAlertDialog` | Destructive confirmation | Close all, delete workspace |
| `LinexaButton`, `LinexaCard`, `LinexaTopBar` | Legacy components | Avoid in new UI; use Haven equivalents |

Guidelines:

- A destructive action names the object and consequence, and uses the error
  color for its confirm action.
- A row that opens a destination shows a chevron; a row that toggles shows a
  switch. Do not mix the affordances.
- Metric cards show a unit, a timestamp or freshness cue, and a dash for
  unknown values.
- Long lists use `LazyColumn`; do not nest scrollable containers of the same
  axis.
- A screen with no content still explains why it is empty and what the user
  can do next.
- Prompt Native draws chips as `[ label ]` text and progress as block bars;
  Haven Evolved draws rounded pills and rounded progress tracks.

---

## 6. Typography and spacing

- Haven Evolved uses system sans for chrome and body text; Prompt Native uses
  monospace as the UI face.
- Monospace is always used for terminal output, commands, paths, IDs,
  metrics, and other technical values.
- The 4-dp `Spacing` grid is the shared spacing vocabulary. New layouts should
  use it rather than introducing arbitrary values, though existing screens
  still contain inline `.dp` values.
- Gutter, card padding, radii, strokes and control sizes come from the active
  token set; see [`DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md).

---

## 7. State and feedback

- Loading states preserve the previous content where possible instead of
  replacing the screen with a spinner.
- Errors keep the user in place and offer a retry or a concrete next step.
- Operation results are reported only after the underlying process exits.
  Partial success is not shown as success.
- Long-running operations show progress and remain cancellable where the
  underlying operation supports cancellation.
- Snackbars and inline messages are transient; persistent problems belong in
  the screen's state, not only in a toast.
- Translated copy grows rather than clips: titles wrap, buttons and chips use
  minimum heights, and dialog bodies scroll while actions stay pinned.

---

## 8. Limitations

- No `@Preview` composables in the main source set; UI iteration relies on a
  running app or Robolectric tests.
- No height-class or short-landscape layout variant. Screens are designed for
  portrait phones and width-class tablets.
- No dynamic color. Palettes are fixed per theme.
- Some legacy components and direct Material 3 usages remain; new UI should
  use the Haven layer.
- Contrast of every palette against WCAG AA has not been measured.
- Full device visual review of Prompt Native and of every language/direction
  combination is still pending; source and composition tests prove wiring,
  not visual polish.

---

## 9. Related documentation

- [`design/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md) — token values and dual styles
- [`design/ACCESSIBILITY_AND_LOCALIZATION.md`](./ACCESSIBILITY_AND_LOCALIZATION.md) — semantics, locale-driven RTL layout, embedded-Linux LTR islands, translation
- [`architecture/APPLICATION_ARCHITECTURE.md`](../architecture/APPLICATION_ARCHITECTURE.md) — navigation and package layering
- [`engineering/LOCALIZATION_GUIDE.md`](../engineering/LOCALIZATION_GUIDE.md) — translation workflow and language list
