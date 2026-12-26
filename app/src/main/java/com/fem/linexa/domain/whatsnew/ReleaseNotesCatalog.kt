package com.fem.linexa.domain.whatsnew

/**
 * Every release's notes, keyed by `versionCode`. **This is the one file to edit when
 * shipping a new version.**
 *
 * Adding a release is a single entry appended to [entries] whose [ReleaseNotes.versionCode]
 * matches the `versionCode` in `app/build.gradle.kts`. Nothing else in the feature
 * needs touching: the Settings What's New list is version-agnostic and reads
 * whatever this catalog says.
 *
 * Why a compiled Kotlin object rather than an asset (JSON/YAML) or a string resource
 * array. The changelog ships *with* the build it describes — it can never be out of
 * date relative to the running code, which is the entire failure mode a remotely
 * fetched or separately parsed changelog has. It also means a malformed entry is a
 * compile error rather than a parse failure at render time on a user's device, and it
 * costs no I/O on the startup path. The project already keeps this class of fixed,
 * ships-with-the-build data as Kotlin (`DistroCatalog`, `AttributionCatalog`,
 * `HelpLink`), so this is the existing pattern rather than a new one.
 *
 * The text is deliberately plain literals rather than `@StringRes` lookups: it is
 * per-release prose that is written once, superseded by the next release, and never
 * translated. A localized changelog would need one string resource per line per
 * release, permanently accumulating, for text that is obsolete by the following
 * version. The fixed furniture around it (section labels, date prefix, beta badge)
 * *is* localized.
 */
object ReleaseNotesCatalog {

    /**
     * All known releases, newest last.
     *
     * Order is not load-bearing — [forVersion] looks up by [ReleaseNotes.versionCode]
     * rather than by position — but is kept chronological so the file reads as a
     * changelog and appending is the natural edit.
     *
     * The published 0.1.0-beta artifact used `versionCode = 1` (the historical
     * literal); 0.2.0 used the pinned `1002` and 0.3.0 uses `1003` from
     * `app/build.gradle.kts`. `ReleaseNotesCatalogTest` enforces the match for
     * the running release build.
     */
    val entries: List<ReleaseNotes> = listOf(
        ReleaseNotes(
            versionCode = 1,
            versionName = "0.1.0-beta",
            releaseDate = "2026-11-14",
            isBeta = true,
            summary = "First public beta: real Linux workspaces on Android, a full terminal, desktop access, and local-first workspace management.",
            changes = listOf(
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Run supported Linux distributions in isolated workspaces on top of " +
                        "PRoot, with a staged and verified RootFS import flow."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "A real terminal with a PTY, full ANSI/cursor rendering, scrollback, " +
                        "selection, and an extra-keys row — no line-buffered process pipe."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Desktop access per workspace: the built-in VNC client or an in-app " +
                        "web view for a guest web server."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Per-workspace file manager, package manager, task manager, network " +
                        "settings, commands, and shortcuts."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Legacy .tiny.yaml workspace definitions remain importable as a " +
                        "compatibility source; Linexa's own metadata takes precedence."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Foreground workspace runtime with honest session status, an opt-in " +
                        "wake lock, and a clear enter/leave lifecycle."
                ),
                ReleaseChange(
                    ChangeCategory.CHANGED,
                    "Published under GPL-3.0-only, with every bundled third-party " +
                        "program attributed in Settings → About."
                )
            )
        ),
        ReleaseNotes(
            versionCode = 1002,
            versionName = "0.2.0",
            releaseDate = "2026-11-28",
            isBeta = true,
            summary = "A faster, smaller beta with an in-app update checker, a more " +
                "reliable Linux runtime, and a polished bilingual interface.",
            changes = listOf(
                ReleaseChange(
                    ChangeCategory.NEW,
                    "In-app update checker: discovers published GitHub releases " +
                        "(including this beta channel), shows the release notes and " +
                        "download size, verifies the APK, and hands it to Android's " +
                        "installer."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Persian interface with RTL-aware typography, plus a per-app " +
                        "language choice in Global Settings."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Clearer terminal diagnostics: structured exit explanations, a " +
                        "silent-output watchdog, and a copyable error report."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "What's New now shows the release date, a beta badge, and the " +
                        "notes of previous releases."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Workspace re-entry after Stop is roughly ten times faster in " +
                        "device testing: the previous size is shown immediately while " +
                        "a background measurement refreshes it."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Re-entering a workspace that is already running attaches to the " +
                        "live session instead of starting the runtime service again."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Terminal layout stays stable while the terminal opens, and the " +
                        "requested session's first frame is ready without a resize jump."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Package Manager sorting, the Apps category filter, and the File " +
                        "Manager storage overview no longer reset or blank unexpectedly."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Workspace deletion and install cleanup no longer follow " +
                        "guest-authored directory symlinks outside the workspace."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "PTY lifecycle hardening: stale descriptor reuse after exit, lost " +
                        "final output, and native failure-path cleanup are corrected."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Install recovery now sweeps stale rootfs backups and quarantine " +
                        "directories, and installs can be cancelled safely."
                ),
                ReleaseChange(
                    ChangeCategory.PERFORMANCE,
                    "Release builds now use R8 code shrinking, optimization, and " +
                        "resource shrinking. The recorded 0.2.0 release APK is " +
                        "15.9 MB (15,859,505 bytes) versus 57.3 MB for 0.1.0 — " +
                        "about 72% smaller."
                ),
                ReleaseChange(
                    ChangeCategory.PERFORMANCE,
                    "Workspace re-entry after Stop measured 2.5 s before and about " +
                        "0.24 s after the fix (median, same device and procedure)."
                ),
                ReleaseChange(
                    ChangeCategory.CHANGED,
                    "Linexa's own source is now consistently published under " +
                        "GPL-3.0-only; bundled components keep their own licenses."
                )
            )
        ),
        ReleaseNotes(
            versionCode = 1003,
            versionName = "0.3.0",
            releaseDate = "2026-12-26",
            isBeta = false,
            summary = "The first stable release: a redesigned RootFS and app " +
                "launcher, two complete design styles, eleven interface " +
                "languages, the guided first-run introduction, a root-first " +
                "terminal, opt-in microphone capture, and a gated GPU bridge.",
            changes = listOf(
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Redesigned RootFS setup with a remote distribution catalog, " +
                        "guided and manual install paths, multi-release entries, " +
                        "clearer download progress, and a safer fail-closed " +
                        "installability check."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Expanded app details for catalog applications: metadata, " +
                        "prerequisites, install and update progress, logs, run " +
                        "settings, installed-version checks, pending operation " +
                        "recovery, and an AI-agent security warning."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Two complete design styles: Prompt Native (the new default) " +
                        "and Haven Evolved, switchable instantly and independently " +
                        "from light/dark mode and accent color."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Interface translations for eleven languages: English, " +
                        "Persian, Simplified Chinese, Hindi, Russian, Arabic, " +
                        "German, French, Spanish, Portuguese and Japanese, with a " +
                        "per-app language selector and right-to-left layouts."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "A guided first-run introduction that presents the core " +
                        "workflow and offers guided setup or manual RootFS import."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Workspace access profiles and a Permissions & Integrations " +
                        "panel that explains and controls optional capabilities, " +
                        "including shared-storage, clipboard and URL-opening " +
                        "bridges."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "A safer guest URL bridge: http(s) links opened by workspaces " +
                        "are validated by the host before the default browser is " +
                        "launched, with a bounded queue and per-workspace rate limit."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Root-first terminal: new, restored and shortcut-launched " +
                        "terminals start as guest root inside PRoot (HOME=/root), " +
                        "while the preserved normal-user account stays available " +
                        "through an explicit action in Recent Sessions."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Opt-in microphone bridge: a per-workspace mic feature, off in " +
                        "every access profile, requests RECORD_AUDIO only when " +
                        "enabled and captures on demand through a guest FIFO only " +
                        "while a guest program is reading it."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Gated GPU capability bridge: a per-workspace gpu feature is " +
                        "wired through capability policy and reports UNAVAILABLE " +
                        "while VirGL host binaries are not bundled."
                ),
                ReleaseChange(
                    ChangeCategory.NEW,
                    "Improved file manager transfers, editor text handling, " +
                        "archive checks, and terminal window lifecycle behavior."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "App tiles now have a compact long-press menu: installed " +
                        "apps offer Pin/Unpin and Uninstall, uninstalled apps " +
                        "offer Pin/Unpin, and in-flight operations show only " +
                        "progress. Status pills on completion cards sit below " +
                        "the title so distro names are not squeezed."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "In-app updates now require a published file size and SHA-256 " +
                        "digest before downloading, verify the package, signing " +
                        "certificate, size, hash and release version before " +
                        "handoff, and re-check the stored APK before installation."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Desktop smooth mode: scale the VNC framebuffer to 100%, 75% " +
                        "or 67% uniformly while preserving aspect ratio and DPI, " +
                        "and optionally request 16-bit RGB565 frames to halve " +
                        "wire and bitmap size. The default stays 1:1 / 32-bit."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "VNC desktop responsiveness: keyboard, pointer and wheel " +
                        "writes share one serialized IO lane, frames stream " +
                        "directly into the surface, Raw wire buffers are reused " +
                        "with length-aware reads, decoding is batched, and " +
                        "update requests pause while backgrounded without " +
                        "closing the connection."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Desktop preset setup: first-run XFCE starts disable the " +
                        "compositor only when no user setting exists, and APT " +
                        "desktop presets install explicit packages with " +
                        "--no-install-recommends, no translation indexes, and " +
                        "unsafe-io limited to the initial install."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Lower background load and memory use: download and import " +
                        "progress is persisted less often, background file-watching " +
                        "backs off when idle, and workspace status collection does " +
                        "less repeated work."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Toolchain and native alignment: Gradle 8.14.9, AGP 8.13.2, " +
                        "Kotlin 2.2.21, KSP 2.2.21-2.0.5, Hilt 2.57.2, targetSdk 36, " +
                        "NDK 28.2.13676358, and 16 KiB-page alignment for both " +
                        "libtermux.so binaries and bundled arm64-v8a ELF segments."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Monotonic runtime deadlines for process-tree termination, " +
                        "rootfs extraction, VNC port readiness and X11 socket " +
                        "readiness; Arch provisioning uses full pacman -Syu " +
                        "upgrades; and download timeouts preserve resumable files " +
                        "within Android 15+ foreground-service limits."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "The file manager asks about replacing files only when an import " +
                        "would actually collide, and the install wizard header shows " +
                        "the current step and failure state clearly."
                ),
                ReleaseChange(
                    ChangeCategory.IMPROVED,
                    "Clearer terminal keyboard toggle icon and a bottom tab strip " +
                        "that matches the rest of the navigation."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Updated a bundled library to address a denial-of-service " +
                        "issue in long-input handling (commons-lang3 3.18.0)."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Alpine package installs are now detected correctly when a " +
                        "package name is provided by another installed package, " +
                        "and the installed package list no longer comes back empty " +
                        "on older apk-tools."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Stopped workspace audio pumps no longer stay parked in a " +
                        "blocking FIFO open, and the management terminal's Close " +
                        "action now ends its host shell and releases its PTY " +
                        "while Minimize keeps it running."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Hardened runtime teardown, rootfs writes, archive validation " +
                        "and temporary-file cleanup so failures are reported " +
                        "instead of being treated as success."
                ),
                ReleaseChange(
                    ChangeCategory.FIXED,
                    "Audio and microphone unload commands now clean up the FIFO " +
                        "and /etc/asound.conf when pactl is absent and unload only " +
                        "Linexa's own PulseAudio modules, without disturbing " +
                        "user-loaded modules."
                )
            )
        )
    )

    /**
     * The notes for [versionCode], or null when this build ships none.
     *
     * Null is a supported, non-exceptional result. A build whose `versionCode` was
     * bumped without a catalog entry — a hotfix, a CI build, a developer's local
     * bump — must simply show no card, which is what the caller does with null. It
     * must specifically *not* fall back to the newest entry it has: that would
     * attribute another release's changes to this build, which is worse than showing
     * nothing.
     */
    fun forVersion(versionCode: Int): ReleaseNotes? =
        entries.firstOrNull { it.versionCode == versionCode }

    /**
     * Releases older than [versionCode], newest first.
     *
     * Entries without content are omitted, and the running release is excluded even
     * if a malformed catalog listed it twice. The result is a display list, not a
     * second source of truth: every item still comes from [entries].
     */
    fun previousVersions(versionCode: Int): List<ReleaseNotes> =
        entries
            .asSequence()
            .filter { it.versionCode < versionCode && it.hasContent }
            .sortedByDescending { it.versionCode }
            .toList()
}
