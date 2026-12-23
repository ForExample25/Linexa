# Localization Guide

How Linexa is localized, how to translate it, and how to add a language.
Design rationale for layout direction and typography lives in
[`../design/ACCESSIBILITY_AND_LOCALIZATION.md`](../design/ACCESSIBILITY_AND_LOCALIZATION.md) §4.2;
this guide is the practical companion for translators and contributors.

## 1. Supported languages

| Language | Tag | Folder | Native name (selector) | CLDR cardinal categories | Layout direction |
| --- | --- | --- | --- | --- | --- |
| English (source, fallback) | `en` | `values/` | English | one, other | LTR |
| Persian | `fa` | `values-fa/` | فارسی | one, other | **RTL** |
| Simplified Chinese | `zh` | `values-zh/` | 简体中文 | other | LTR |
| Hindi | `hi` | `values-hi/` | हिन्दी | one, other | LTR |
| Russian | `ru` | `values-ru/` | Русский | one, few, many, other | LTR |
| Arabic | `ar` | `values-ar/` | العربية | zero, one, two, few, many, other | **RTL** |
| German | `de` | `values-de/` | Deutsch | one, other | LTR |
| French | `fr` | `values-fr/` | Français | one, other | LTR |
| Spanish | `es` | `values-es/` | Español | one, other | LTR |
| Portuguese | `pt` | `values-pt/` | Português | one, other | LTR |
| Japanese | `ja` | `values-ja/` | 日本語 | other | LTR |

Persian and Arabic are the two shipped right-to-left languages; both get a genuinely mirrored
application layout. All nine other languages are LTR. Embedded-Linux content (terminal, shell
input, code, paths, VNC, remote desktops) stays left-to-right in **every** language.

English is the only source language. Every other file must contain exactly the English key
set. There is no Traditional Chinese resource set; Traditional-script devices resolve to
Simplified Chinese.

### Translation provenance (important)

The `fa`, `zh`, `hi` and `ru` files are earlier human-reviewed translations. The six files
added in the 2026-12-13 expansion (`ar`, `de`, `fr`, `es`, `pt`, `ja`) are **machine-generated
drafts produced by `scripts/i18n/generate_translations.py` and reviewed only by an engineer for
terminology and placeholder/format correctness**. They have **not** received native-speaker
review. Do not describe them as native-approved in release notes or documentation.

## 2. Architecture (one authoritative source per string)

- **Resources:** `app/src/main/res/values*/strings.xml`. One file per language, no per-feature
  string files, no duplicated keys. A string exists once in `values/` and once per translation.
- **Preference:** `AppLanguage` (`SYSTEM` plus eleven concrete languages), persisted under
  `linexa_settings` / `app_language`. The original keys (`en`, `fa`, `zh`, `hi`, `ru`) are
  unchanged, so existing installations keep their choice. `SYSTEM` is the default and follows
  the first supported language in the device locale list; unsupported device languages fall back
  to English. An explicit choice is never replaced by a later device-language change.
- **Applying it:** `AppLocale.localizedContext(...)` builds a context whose resources resolve
  in the chosen locale and whose layout direction comes from that locale. The root composition
  provides it, so a switch is immediate, does not recreate the activity and does not touch
  running workspaces or terminals. `AppLocale.layoutDirectionFor(...)` is the single
  language-to-direction mapping; screens must not invent their own direction flag.
- **Outside Compose** (ViewModels, services, notifications, SAF provider): use
  `Context.linexaString(...)` / `Context.linexaQuantityString(...)`. They read the same persisted
  preference at the point of use. Raw exception text and Linux/shell output stay verbatim.
- **Per-app language (Android 13+):** `res/xml/locales_config.xml` lists the same eleven
  languages. `IntroScreen` and `SettingsScreen` share the same selector set.
- **No new dependencies.** AppCompat's `setApplicationLocales` is not used because the app is
  Compose-only and must support API 28–32, where it is unavailable.

## 3. Checking your work

```bash
python3 scripts/i18n/check_resources.py            # errors fail; warnings are printed
python3 scripts/i18n/check_resources.py --strict   # warnings fail too (use in CI)
python3 scripts/i18n/check_resources.py --summary  # counts only
python3 scripts/i18n/generate_translations.py --langs ar de fr es pt ja   # draft refresh
```

The script needs only Python 3. It checks: well-formed XML and valid names, duplicate keys, key
parity with `values/`, placeholder parity (including positional arguments), plural categories per
language, unescaped apostrophes, inline markup parity, agreement between `locales_config.xml`,
the `values-*` folders and `AppLanguage`, and text that is identical to English or Latin-only in
a non-Latin-script language.

`formatted="false"` is authoritative: literal-percent resources such as
`whats_new_highlight_size_title` ("72% smaller app") are excluded from placeholder checks, and
the attribute must be present in every translation (E10). Earlier versions of the script
mis-read `% s` in "72% smaller" as a format argument and produced false mismatch errors.

Strings that are legitimately identical everywhere (product names, file formats, prompts) are
listed in `scripts/i18n/invariant_strings.txt`. Per-language invariant files use the
`invariant_strings.<tag>.txt` pattern. Add a key only for an identifier or proper name that is
genuinely identical in that language — **never** to silence an untranslated sentence.

The Gradle unit tests `LocalizationSourceTest`, `AppLocaleContextSourceTest` and
`RtlArchitectureSourceTest` guard the Kotlin wiring (selector rows, root context, direction,
resource/locale/config synchronization, hard-coded labels). Source guards prove structure, not
visual quality; see §7 for the on-device check.

## 4. Translation guidelines

1. **Translate meaning, not words.** Short, natural, everyday wording. Match the register of the
   English source (plain, not formal, not robotic).
2. **Keep placeholders exactly.** `%1$s`, `%2$d`, `%%` must all appear, with the same positional
   arguments in *every* plural form, including Arabic `zero`/`one`/`two`. You may reorder them.
   Use positional form (`%1$s`) whenever there are two or more.
3. **One complete sentence per string.** Never write a string that is meant to be glued to
   another one.
4. **Plurals use `<plurals>`**, never `(s)` or a hard-coded suffix. Provide every CLDR category
   from the table in §1. Arabic's six categories are authored explicitly in the generator's
   `AR_PLURALS` table because a machine translator cannot derive the dual and `few`/`many`
   forms from English's two.
5. **Do not translate:** commands, flags, shell syntax, file paths, URLs, package names,
   environment variables, process names, protocol/format names (VNC, SSH, JSON, YAML), and
   the product name *Linexa*. Keep RootFS, PRoot, `root`, shell, terminal, package manager and
   workspace terminology consistent with the glossary below.
6. **Established Linux/Android terms** keep their common form: RootFS is never translated to
   "root filesystem" in a user-facing label; "shell", "terminal", "root", "SELinux", "VNC",
   "Xvnc", "SSH", "GnuPG", "Tmux", "apt", "dpkg", "pacman" and package/file names remain
   recognizable. The generator protects these tokens before sending text to the MT engine.
7. **Punctuation follows the target language** (`،` `؛` `؟` in Persian/Arabic, full-width
   `，。：` in Chinese and Japanese, `।` in Hindi, `«»` or `„“` where used). Use `…` (one
   character), never three dots. Japanese UI labels are concise and omit trailing periods.
8. **Apostrophes:** escape `'` as `\'` (or put the whole string in double quotes).
9. **Fit:** buttons and tabs are short. German and French compounds are frequently longer than
   English — prefer the shorter natural phrasing; layouts grow vertically instead of clipping.
10. **Native language names** in the selector are fixed in their own script
    (`English`, `فارسی`, `简体中文`, `हिन्दी`, `Русский`, `العربية`, `Deutsch`, `Français`,
    `Español`, `Português`, `日本語`) in **every** language file, regardless of the app language.

## 5. Adding a language

1. Copy `values/strings.xml` to `values-<code>/strings.xml` (use `b+<lang>+<Script>` only when two
   scripts of one language ship, e.g. `values-b+zh+Hant`). Translate every string and plural,
   or generate a draft with `generate_translations.py` and review it.
2. Add the language's CLDR plural categories to `PLURALS` and, if it is not Latin script, a
   script range to `SCRIPT` in `scripts/i18n/check_resources.py`.
3. Add an entry to `AppLanguage` (`domain/settings/AppLanguage.kt`), its tag and locale in
   `AppLocale`, and cases in `effectiveLanguage`/`localeFor`.
4. Add the native-name string `global_settings_language_<name>` to **every** language file and a
   row in **both** `SettingsScreen.kt` and `IntroScreen.kt`.
5. Add `<locale android:name="<code>" />` to `res/xml/locales_config.xml`.
6. Extend `LocalizationSourceTest`, `AppLocaleContextSourceTest`, `RtlArchitectureSourceTest`
   and `AppLanguageTest` (language list, selector rows, direction, persisted keys).
7. If the language is right-to-left, add it to the `RIGHT_TO_LEFT_LANGUAGE_TAGS` set in
   `AppLocale` (the only place direction is decided). Add direction assertions before shipping.
8. Run `check_resources.py --strict`, `:app:compileDebugKotlin` and the focused tests; update §1
   here and the language list in `README.md`.

## 6. Review process

- A new or substantially changed translation must be reviewed by a **native speaker** other than
  the author before release. Automated checks prove coverage and placeholder safety, not
  quality or idiomatic wording.
- Machine translation may be used as a draft only. The 2026-12-13 expansion is currently at the
  draft stage; it is not native-speaker approved.
- Pull requests that touch a language file list what changed and anything uncertain
  (terminology, fit). Changes to `values/strings.xml` are reviewed for wording and consistency
  first, because every translation derives from it.
- When English text changes meaning, change the key name or flag the translation as stale; do not
  leave a translation silently describing the old behaviour.
- After hand-editing a generated file, do not rerun `generate_translations.py` for that language
  without re-applying the edits (the generator rewrites the whole file from its cache).

## 7. Layout direction and bidirectional text

**Policy:** the application layout is locale-driven. Persian (`fa`) and Arabic (`ar`) are
right-to-left; the nine other languages are left-to-right. As a consequence:

- The manifest sets `android:supportsRtl="true"`.
- `AppLocale.localizedContext(...)` applies `setLayoutDirection(locale)`, and the root
  composition provides `LocalLayoutDirection` from
  `AppLocale.layoutDirectionFor(effectiveLanguage)`. Arabic was added to the RTL tag set; no
  screen-level direction flags exist.
- Embedded-Linux content keeps a **scoped** left-to-right layout through
  `ui/i18n/EmbeddedLinuxSurface.kt`: terminal viewport, host/root shell and command bar, code and
  file editor, diagnostic/log bodies, file-path breadcrumbs, VNC surface and remote web desktop.
  These surfaces stay LTR in both RTL languages; the surrounding chrome mirrors.
- `TextDirection` for prose stays unspecified so Arabic/Persian text keeps its own bidi runs;
  mono/numeric/terminal styles stay pinned LTR for paths, commands, IDs and measurements. Mixed
  Arabic + `RootFS`/`VNC`/`Linexa` identifiers therefore remain readable.

### Rules for contributors

1. Use logical `Start`/`End` (and `padding(start=, end=)`, `TextAlign.Start/End`); never
   `left`/`right` positioning in new code. `TextAlign.Right` in translated prose is a bug.
2. **Direction-bearing icons mirror; semantic icons do not.** Back arrows, forward/row chevrons
   and the search-morph back arrow mirror through `Modifier.mirrorInRtl()`. Search, close, check,
   settings, play/pause, terminal controls, status dots and product icons do not.
3. Any new draw-phase geometry that places content by x-coordinate must read
   `layoutDirection`/`isRtl` and mirror its origin. Swipes and push/pop transitions are expressed
   in reading order, not physical left/right.
4. Do not add a global LTR override, `setLayoutDirection(Locale.ROOT)`, or
   `android:layoutDirection`/`android:textDirection` to resources. Technical content stays LTR
   only inside `EmbeddedLinuxSurface`.
5. Numerals and units in technical readouts stay ASCII in every language, matching the mono
   styles (Arabic-indic digits are used only in prose where a native reviewer prefers them).
6. Every new or changed screen needs a device check in Arabic and Persian (RTL) **and** English
   (LTR) before release: navigation, bars, dialogs, forms, lists, empty/error states, IME and the
   terminal/VNC input path. Source tests cannot prove visual mirroring or pointer behaviour.
7. When a locale switches at runtime, no activity recreation is allowed.
8. Font fallback for Arabic, Devanagari, Cyrillic, Japanese and Chinese relies on the platform
   font stack; verify glyph coverage on a device before shipping a new script.

## 8. Community workflow and platform recommendation

Without any external service: contributors fork, edit `values-<code>/strings.xml`, run the
validator and open a pull request. This remains fully supported.

For a translation platform, **Weblate (Hosted Weblate, Libre plan) is recommended; Crowdin is a
viable alternative.** Neither is connected; no credentials were added.

| Criterion | Weblate (hosted, libre) | Crowdin (open-source licence) |
| --- | --- | --- |
| Android `strings.xml` + plurals | Supported | Supported |
| GitHub integration | Pull-request or push workflow | GitHub integration |
| Cost for Linexa (GPL-3.0-only, public) | Free for libre projects on request (160k hosted strings, unlimited languages, 1 project) | Free for open source on request, with eligibility conditions |
| Software licence | Copyleft libre software; can be self-hosted | Proprietary SaaS |
| Review workflow | Built-in suggestions, review and per-language permissions | Proofreading workflow |
| Maintenance | Keep the repository in sync and clear Weblate's alerts | Keep the licence conditions satisfied |

Practical integration proposal: apply for the Libre plan, create the *Linexa* / *Android app*
component with mask `app/src/main/res/values-*/strings.xml` and base `values/strings.xml`, enable
translation review, and keep `check_resources.py --strict` as a required CI check.

## 9. Known limitations

- Release notes (`ReleaseNotesCatalog`) are English-only by design.
- Raw exception messages from the PRoot/runtime layer and developer diagnostic payloads remain
  English; their surrounding UI is localized. Some ViewModel failure reasons without an
  injected context (e.g. `ShortcutsViewModel`, `AppLauncherViewModel`) are still literals; they
  are currently not rendered by any screen and remain follow-up work.
- The six new languages are machine drafts without native-speaker review. Arabic plural forms
  were authored explicitly but still need a native grammar check, especially `few`/`many`
  wording and the `zero` phrasing with an explicit count.
- RTL visual verification was performed historically on Persian only; Arabic device checks,
  TalkBack readability, long German/French string fit and Japanese line wrapping remain pending.
- Earlier human review of `fa`/`hi`/`ru`/`zh` predates the expanded resource set; later
  string additions in those files still need periodic native-speaker review. No native-speaker
  review has been recorded for the six machine-draft languages.
