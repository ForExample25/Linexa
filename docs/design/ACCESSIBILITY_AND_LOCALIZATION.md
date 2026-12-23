# Accessibility and Localization

**Source locations:** `app/src/main/res/values*/strings.xml`, `app/src/main/res/xml/locales_config.xml`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/fem/linexa/core/i18n/AppLocale.kt`, `app/src/main/java/com/fem/linexa/domain/settings/AppLanguage.kt`, `app/src/main/java/com/fem/linexa/MainActivity.kt`, `app/src/main/java/com/fem/linexa/ui/screens/*`, `app/src/main/java/com/fem/linexa/ui/components/*`

---

## 1. Purpose

This document is the authoritative reference for Linexa's accessibility and localization: content descriptions, semantics/Role, translation coverage for eleven languages, the locale-driven RTL layout policy with its embedded-Linux LTR islands, text-level bidi rendering, and contrast status.

---

## 2. Scope

In scope:

- `contentDescription` / `semantics` / `Role` usage and gaps
- Translation coverage, RTL application layout, scoped LTR technical surfaces, and text-level bidi
- Contrast status (not measured)
- String resource conventions

Out of scope:

- Token values: [`design/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md)
- UI/UX philosophy: [`design/UI_UX_GUIDELINES.md`](./UI_UX_GUIDELINES.md)
- Translator workflow: [`../engineering/LOCALIZATION_GUIDE.md`](../engineering/LOCALIZATION_GUIDE.md)

---

## 3. Current state

| Area | Value | Source |
|---|---|---|
| `contentDescription` references | 171 | `ui/screens/*`, `ui/components/*` |
| `contentDescription = null` sites | 75 | each is decorative or needs a description |
| `Role.*` references | 93 | `Role.Button`, `Role.Switch`, etc. |
| String resources (English) | 2,035 strings + 14 plurals | `res/values/strings.xml` |
| Translation coverage | 2,035 strings + 14 plurals in each of 10 translation files (100% key coverage) | `res/values-*/strings.xml` |
| In-app language selector | System default + 11 languages | Settings → Language, before any workspace |
| Language persistence | `linexa_settings` / `app_language` | `AppLanguage`, `SettingsRepositoryImpl` |
| Runtime language switch | Immediate; no activity recreation | `AppLocale`, `MainActivity`, `AppLocaleViewModel` |
| Layout direction | Locale-driven: `fa` and `ar` RTL; all other shipped languages LTR | `AndroidManifest.xml`, `AppLocale.layoutDirectionFor`, root `LocalLayoutDirection` |
| `supportsRtl` | `true` — Persian and Arabic get a genuinely mirrored app layout | `AndroidManifest.xml` |
| LTR exceptions | Terminal, shell/command, code, diagnostics, paths, VNC and remote web desktops | `EmbeddedLinuxSurface` |
| Per-app locale declaration | `en`, `fa`, `zh`, `hi`, `ru`, `ar`, `de`, `fr`, `es`, `pt`, `ja` | `AndroidManifest.xml`, `res/xml/locales_config.xml` |
| `stringResource` uses | 1,532 | `ui/screens/*`, `ui/components/*` |
| Hard-coded user-visible English | Technical/brand names; rare runtime fallback errors and developer reports stay English | see section 5 |
| Contrast (WCAG AA) | Not measured | — |
| Dynamic color | Not implemented | no `dynamic*ColorScheme` API use |

---

## 4. Technical overview

### 4.1 Accessibility

Linexa uses `contentDescription`, `semantics`, and `Role` (`Role.Button`, `Role.Switch`, and related roles) across screens and components. The current tree has **75** `contentDescription = null` sites and **93 `Role.*` references**. A null description is appropriate for decorative content; an actionable control should carry one. The heaviest sites are `AppLauncherSegment.kt`, `FileManagerScreen.kt`, and `HavenSurfaces.kt`.

No automated accessibility or content-description coverage test exists in the current suite. TalkBack behavior requires a manual pass.

### 4.2 Localization

Linexa ships English (`values/`), Persian (`values-fa/`), Simplified Chinese (`values-zh/`), Hindi (`values-hi/`), Russian (`values-ru/`), Arabic (`values-ar/`), German (`values-de/`), French (`values-fr/`), Spanish (`values-es/`), Portuguese (`values-pt/`) and Japanese (`values-ja/`). Each file has **2,035 strings and 14 plurals**, so every English key has a counterpart in every language. `LocalizationSourceTest` fails if a key is added to one file only, if a `%1$s`/`%1$d` placeholder disappears, or if a translation is mostly copied English. `python3 scripts/i18n/check_resources.py --summary` checks duplicates, apostrophes, per-language plural categories, native endonyms and locale-config/`AppLanguage` agreement.

Translation provenance: `fa`, `zh`, `hi` and `ru` are earlier human-reviewed translations. The six languages added later (`ar`, `de`, `fr`, `es`, `pt`, `ja`) are machine-assisted drafts reviewed for terminology and placeholder/format correctness but **not yet reviewed by native speakers**. See [`../engineering/LOCALIZATION_GUIDE.md`](../engineering/LOCALIZATION_GUIDE.md) for full status and workflow.

#### Preference model

`AppLanguage` has twelve values: `SYSTEM` plus the eleven concrete languages. `SYSTEM` is the fresh-install default and walks the device locale list in priority order, choosing the first supported language; an unsupported device language falls back to English. An explicit choice is stored under `linexa_settings` / `app_language` and is never replaced by a later system-language change. `AppLanguage.fromKey` treats missing/unknown persisted values as `SYSTEM`.

#### Applying the language

The root composition in `MainActivity` observes `AppLocaleViewModel.appLanguage` and wraps the whole tree in `CompositionLocalProvider`:

- `LocalContext` → `AppLocale.localizedContext(baseContext, effectiveLanguage)`
- `LocalConfiguration` → the localized context's configuration (its layout direction comes from the locale)
- `LocalLayoutDirection` → `AppLocale.layoutDirectionFor(effectiveLanguage)`, converted once to Compose's `LayoutDirection`

This is deliberately **not** an activity recreation and **not** `AppCompatDelegate`. A recreation would tear down the nav graph and the workspace's terminal/desktop surfaces; the wrapper shares the activity token and services while giving resources their own locale. Language changes therefore do not stop a workspace, reinstall Linux, modify workspace files, or reset settings.

The selector lives in **Settings → Language**, the first group on the screen, and is reachable before any workspace exists. Every row names its language in its own script (`English`, `فارسی`, `简体中文`, `हिन्दी`, `Русский`, `العربية`, `Deutsch`, `Français`, `Español`, `Português`, `日本語`), and the selected row carries a translated check-mark description.

#### 4.2.1 Locale-driven layout direction (RTL for Persian and Arabic)

**Decision:** Linexa uses a genuine right-to-left application layout for
Persian (`fa`) and Arabic (`ar`). Both are shipped RTL languages, so they
mirror the interface; the other nine shipped languages stay left-to-right.
The behavior is locale-driven, not a per-language screen mode: navigation, app
bars, bottom navigation and the tablet sidebar, segmented controls, switches,
dialogs, menus, settings, the file manager, lists, breadcrumbs, forms,
direction-bearing icons and push/pop/swipe transitions all follow the resolved
layout direction.

**Single authority.** `AppLocale.layoutDirectionFor(AppLanguage)` is the only
language-to-direction mapping, returning the testable `AppLayoutDirection`
(`LTR`/`RTL`). `SYSTEM` is resolved to a concrete language before this call, so
an unsupported device language still falls through to the documented English
LTR fallback. Screens and components must read `LocalLayoutDirection` (or a
draw scope's `layoutDirection`); they must not invent a per-screen direction
flag.

**Platform layers.**

| Boundary | Enforcement | Effect |
|---|---|---|
| Platform | `android:supportsRtl="true"` in `AndroidManifest.xml` | The platform lets the locale select RTL layout, including platform dialogs and views created from the localized context. It does not translate text or mirror technical content by itself. |
| Resource/config contexts | `AppLocale.localizedContext(...)` applies the locale with `setLocales(...)` and `setLayoutDirection(locale)` | `LocalConfiguration`, platform views and non-composition callers all see the same direction as the selected language. |
| Compose composition | `MainActivity` provides `LocalLayoutDirection = layoutDirectionFor(resolvedLanguage)` once | Every screen, dialog, popup, menu, toolbar, list and nested component inherits the app direction. No screen supplies its own global direction. |

**Embedded-Linux LTR islands.** Terminal emulators, root/host shells, command
output and command input, code/file editors, diagnostic and log output, file
paths, VNC framebuffers and remote web/VNC desktops are not application chrome.
Mirroring them would reverse glyph columns, cursor/selection columns, path
segments, pointer coordinates and remote pixels. Their smallest content subtree
re-provides `LocalLayoutDirection = Ltr` through
`ui/i18n/EmbeddedLinuxSurface.kt`; the surrounding screen still mirrors. The
raw `TerminalView` also pins `View.LAYOUT_DIRECTION_LTR` for IME positioning,
selection handles and accessibility traversal. This is a scoped island, never a
global opt-out: `RtlArchitectureSourceTest` fails if a second hardcoded LTR
provider appears outside that helper.

| Always LTR | Mirrors with the app |
|---|---|
| Terminal viewport and session previews | Terminal chrome, bars, session cards, menus and dialogs |
| Host shell and the command bar / command output | Sidebar, navigation, settings, forms and breadcrumbs |
| Code editor and diagnostic report bodies | File-list rows, action sheets, properties dialogs |
| File paths and technical identifiers (mono styles) | Direction-bearing icons and page transitions |
| VNC and remote web desktop surfaces | VNC corner controls and desktop chrome |

**Direction-bearing icons.** Only icons whose meaning is "ahead/behind in
reading order" mirror: back arrows, forward/row chevrons and the search-morph
back arrow. Search, close, check, settings, play/pause transport, terminal
controls and other semantic icons do not. Mirroring is centralized in
`Modifier.mirrorInRtl()` and applied by the shared components
(`HIconCircle`, `HIconGhost`, `HChevron`, `HavenSearchMorph`, `ShortcutCard`)
rather than per screen.

**Geometry and motion.** Draw-phase geometry cannot rely on automatic layout
mirroring: the bottom-nav indicator, segmented-control pill and toggle knob
compute their x-origin from `DrawScope.layoutDirection`/`isRtl`. Swipes and
push/pop transitions are expressed in reading order
(`forwardBackwardSwipe`, `havenTabSwipe`, the workspace/package tab
`AnimatedContent` and `WorkspaceNavGraph`), so "forward" enters from the
trailing edge in both directions. `TextAlign.End` replaces physical `Right` in
translated prose.

**Text and typography.** Prose styles keep `TextDirection.Unspecified` so
Persian and Arabic paragraphs retain first-strong bidi runs, while
mono/numeric/terminal styles keep `TextDirection.Ltr` for paths, commands, IDs
and measurements. `HavenScript` applies Arabic-script tracking/line-height
calibration; it is a script signal, not the layout direction.

**Testing and limitations.** `RtlArchitectureSourceTest` pins the eleven-language
direction mapping, the manifest/root wiring, every required LTR island, the
single mirroring helper, mirrored navigation geometry, reading-order
transitions and the absence of stale global-LTR code. `LocalizationSourceTest`
keeps key/plural and placeholder parity plus the source guards. Automated tests
prove structure, not visual quality: core Persian RTL screens were checked on a
real Android device during development, but Arabic device RTL checks, VNC
input, IME behavior, platform dialogs, every screen/state and native-speaker
review remain required. Raw exception messages from the runtime/PRoot layer and
unrelated developer-diagnostic reports remain English by design; see §5.

#### 4.2.3 Adaptive text layout for longer translations

Translated copy can be wider and taller than its English source, so the layout
contracts are "grow, don't clip" for anything the user reads as prose:

| Surface | Contract |
| --- | --- |
| Page headers (`HPageHeader`) and app bars (`HTopBar`, `LinexaTopBar`) | The title block takes the flexible width (`weight(1f, fill = false)`) and wraps; trailing counts/actions keep their space. Prose subtitles wrap in full. Mono subtitles (paths, IDs) keep one ellipsized line. |
| Shared rows (`HRow`), resource cards, fact/value rows, sidebar rows | Minimum heights (`heightIn(min = …)`), never fixed text heights. Titles wrap; prose descriptions show in full. Mono descriptions (paths, sizes) keep a two-line ellipsis. |
| Buttons, segmented controls, chips, pills, badges | The design height is a minimum. Labels wrap to two lines and the control grows; segmented cells share the tallest label via `IntrinsicSize.Min`, so the sliding selection pill still fits. |
| Dialogs and sheets | `HDialog` scrolls its body inside the dialog and measures the action row outside the scroll area, so the primary button is always reachable. Material alert dialogs cap their message at a measured fraction of the available slot and scroll it. Content-heavy sheets opt into `HSheet(skipPartiallyExpanded = false)`, which makes the body scroll. |
| Technical content | Terminal output, commands, paths, IDs, log lines, and compact grid-tile labels may still ellipsize; this is a deliberate constraint, not localization truncation. |

Paragraphs and supporting copy use natural wrapping and the screen's existing
vertical scroll. No screen adds horizontal scrolling for ordinary prose, and no
font size is reduced just to make a translation fit.

#### 4.2.4 Script-aware typography

Arabic-script languages (Persian and Arabic) need two Latin-oriented typography
habits changed, and `HavenType` handles both centrally rather than per screen:

- **No letter-spacing.** Tracking is added after every glyph; in a joining
  script it opens gaps inside words and breaks the cursive connection. Tracked
  styles (`eyebrow`, `section`, `brand`, `navLabel`, `tileLabel`, and the
  negative tracking on `h1`–`h3`) get `0` in Arabic-script locales. Code that
  needs a one-off tracking value uses `HavenType.tracking(em)` instead of a
  literal `em(...)`.
- **A fixed line box.** Without an explicit line height Compose uses the font's
  own ascent/descent, and the system Arabic-script fallback face is much taller
  than the Latin one, which made labels, buttons and rows grow. Prose styles
  that declare no line height get `HavenScript.ARABIC_LINE_HEIGHT_EM` (1.3 em)
  in Arabic-script locales. Styles that already declare one (`desc`, `term`,
  `monoBlock`) are untouched, and English metrics are unchanged.

`HavenType`'s prose styles are declared once in Latin metrics
(`HavenLatinType`) and served through getters that apply this calibration. The
script flag (`HavenScript`) is published once by `LinexaTheme` from the
localized `LocalConfiguration`; it is not a layout direction and does not touch
the locale-driven direction above. Font **sizes** are deliberately not scaled:
a size calibration must be measured on a device before it is introduced.
Technical mono styles are never calibrated. Do not set `letterSpacing` on prose
with a literal; `UiUxRefinementSourceTest` fails if a UI file does.

#### Non-composition callers

ViewModels, services, notifications, and the SAF document provider cannot call
`stringResource`. They use `Context.linexaString(...)` / `Context.linexaQuantityString(...)`, which read the same persisted preference at the point of use and resolve through the same localized context. Counts use plural resources, not `(s)` suffixes.

`DeviceInfoMapper` stays a pure JVM formatter: measurements and unit symbols (`GB`, `MHz`, `GHz`, `°C`, `mV`, `µA`, `mAh`, `Kbps`) remain universal, while the words around them — `cores`, `free`, `buffers`, `cached`, `reclaimable`, `present`, `enforcing`/`permissive`, on/off state, network validation, uptime units, battery source/health, and thermal severity — resolve through `DeviceInfoLabels`. The Hilt binding holds the application context and looks each label up when a poll runs, so a language switch updates Device & System on its next refresh.

#### Per-app locale declaration

`res/xml/locales_config.xml` lists `en`, `fa`, `zh`, `hi`, `ru`, `ar`, `de`, `fr`, `es`, `pt` and `ja`, and `AndroidManifest.xml` points at it with `android:localeConfig`. Android 13+ can therefore show the same languages in the system per-app language UI; API 28–32 use the in-app selector. Both paths agree because the shipped resource folders and the app's preference are the single source of truth.

#### Tests

- `app/src/test/java/com/fem/linexa/domain/settings/AppLanguageTest.kt` — tri-state persistence and fallback semantics.
- `app/src/test/java/com/fem/linexa/core/i18n/LocalizationSourceTest.kt` — key/plural parity, placeholder parity, translation coverage, selector order and all twelve options, root context/direction wiring, locale-driven configuration, manifest/locale-config agreement, LTR technical styles, prose direction left unspecified for bidi, SAF/device-info resource routing, and removal of hard-coded shell/terminal labels.
- `app/src/test/java/com/fem/linexa/core/i18n/RtlArchitectureSourceTest.kt` — eleven-language direction mapping, `supportsRtl`, root direction provider, every required embedded-Linux LTR island, the single mirroring helper, icon policy, mirrored navigation geometry, reading-order swipes/transitions, localized terminal-exit/storage/operation strings, locale-aware file dates, and absence of stale global-LTR leftovers.
- `app/src/test/java/com/fem/linexa/ui/components/AdaptiveLayoutSourceTest.kt` — source guard for the adaptive text contract: page headers/top bars wrap localized titles, shared rows/menus/buttons/segments/chips/pills grow vertically, and dialogs scroll a long body while pinning their actions.

A native-speaker editorial pass remains outside the automated suite. The tests protect coverage and wiring, not literary quality or visual mirroring.

### 4.3 Contrast

Contrast of the accent themes against WCAG AA has not been measured. No
dynamic color is implemented.

---

## 5. Limitations

- 75 `contentDescription = null` sites; each is either decorative or needs a description.
- Persian, Chinese, Hindi and Russian have had earlier human review; Arabic,
  German, French, Spanish, Portuguese and Japanese are machine-assisted drafts
  without native-speaker review.
- Developer-facing diagnostics remain English by design: the VNC render-stats
  text report (`VncRenderStatsReport`) and runtime/log trace messages are copied
  into issue reports and refer to counter names. They are technical content, not
  app chrome.
- A small set of failure strings originate below the UI layer and still surface
  in English on rare paths: runtime fallbacks such as “The runtime is not
  connected yet”, “No workspace is attached”, and “Terminal session did not
  start”, plus domain launch/import validation and archive-security reasons.
  These are recovered state, not normal chrome.
- Android-supplied state values (for example a storage volume’s `mounted` state
  or the network transport name) are shown verbatim. They are platform
  identifiers; Linexa’s own labels around them are localized.
- Brand names and technical identifiers stay untranslated: Linexa, Linux,
  Android, RootFS, PRoot, VNC, distro names, package names, commands, paths,
  environment variables, and log filenames.
- No automated accessibility/contrast test. Contrast against WCAG AA has not
  been measured for any palette.
- Core Persian RTL screens were verified on a real device; a full on-device
  RTL/TalkBack pass, Arabic checks, VNC/IME/platform-dialog checks and a
  native-speaker visual review remain outside the automated suite; see
  [`../engineering/TESTING_STRATEGY.md`](../engineering/TESTING_STRATEGY.md).

---

## 6. Related documentation

- [`design/DESIGN_SYSTEM.md`](./DESIGN_SYSTEM.md) — token values, color palettes, design styles
- [`design/UI_UX_GUIDELINES.md`](./UI_UX_GUIDELINES.md) — UI/UX principles, locale-driven RTL layout with scoped LTR technical surfaces
- [`engineering/LOCALIZATION_GUIDE.md`](../engineering/LOCALIZATION_GUIDE.md) — translation workflow and review status
- [`engineering/TESTING_STRATEGY.md`](../engineering/TESTING_STRATEGY.md) — test layers and coverage
