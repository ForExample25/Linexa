package com.fem.linexa.domain.launcher

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * the per-app launch profile: cwd, env, args, root flag and mode.
 *
 * ## Where it is stored
 *
 * Non-secret fields live in the workspace's `attributes` map under
 * `app.<id>.launch.*` and are written through the repository's normal
 * merge/mutate path. Environment entries use `app.<id>.env.<KEY>`; every one
 * of them is treated as potentially sensitive and is encrypted at rest by
 * [com.fem.linexa.data.repository.WorkspaceSecretAttributes]. There is no
 * plaintext copy of an app env value in Room or in the catalog YAML.
 *
 * ## What this object may claim
 *
 * The catalog's `launch` string is trusted project data; the profile's [env]
 * values and [args] are user data and are always shell-quoted as data. Env
 * keys are validated, and the host-owned names in [PROTECTED_ENV_KEYS] are
 * dropped — a profile can never override `PATH`, `HOME`, the dynamic-loader
 * variables or the PRoot control variables. A cwd is accepted only as `~`,
 * `~/...` or an absolute guest path, and any `..` segment is rejected
 * lexically; PRoot itself keeps the guest inside the rootfs.
 *
 * [mode] is intentionally TERMINAL-only in this build. A future mode must add
 * a real launch path before it can be persisted; parsing an unknown stored
 * value falls back to TERMINAL rather than inventing a destination.
 */
data class AppLaunchProfile(
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val args: List<String> = emptyList(),
    val asRoot: Boolean = false,
    /**
     * request the experimental tmux wrapper for this app's terminal.
     *
     * The request is additive to the workspace's `feature.terminal.persistence`
     * opt-in. It is only a request: the runtime still decides whether the tmux
     * binary is available, and the session lives inside the live workspace
     * runtime — it cannot outlive the Android app process.
     */
    val keepSessionAlive: Boolean = false,
    val mode: LaunchMode = LaunchMode.TERMINAL
) {

    /** The outcome of combining a catalog app with this profile. */
    sealed interface Resolution {
        /** Everything needed to open a terminal and write [command]. */
        data class Ready(
            val command: String,
            val asRoot: Boolean,
            val cwd: String?,
            val env: Map<String, String>,
            val args: List<String>,
            val keepSessionAlive: Boolean
        ) : Resolution

        /** The profile is malformed; no terminal may be opened. */
        data class Invalid(val reason: String) : Resolution

        /** The catalog declares no command to run. */
        data object NoCommand : Resolution
    }

    companion object {

        /** Storage token for [LaunchMode.TERMINAL]. */
        const val MODE_TERMINAL: String = "terminal"

        private const val PROJECTS_DIRECTORY = "projects"

        /**
         * Host-owned environment names. Pinned to
         * `BootstrapManager.HOST_ENV_KEYS` by a test, following the same
         * "duplicate + lockstep test" rule as PRoot's guest env filter: the
         * domain layer cannot import the service-side bootstrap object.
         */
        val PROTECTED_ENV_KEYS: Set<String> = setOf(
            "PATH",
            "LD_LIBRARY_PATH",
            "LD_PRELOAD",
            "LD_AUDIT",
            "PROOT_TMP_DIR",
            "PROOT_LOADER",
            "HOME",
            "PROOT_NO_SECCOMP",
            "TERMINFO",
            "PROOT_GUEST_ENV_FILTER"
        )

        /** An env key that can appear on the left of a POSIX assignment. */
        private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** An attribute key that carries an app env value. */
        private val ENV_ATTRIBUTE = Regex("^app\\..+\\.env\\.[A-Za-z_][A-Za-z0-9_]*$")

        /** Paths that need no quoting beyond the surrounding double quotes. */
        private val SAFE_PATH_REST = Regex("[A-Za-z0-9._/@+-]+")

        private val UNSAFE_SLUG_CHARS = Regex("[^a-z0-9._-]+")

        private val argsJson = Json { ignoreUnknownKeys = true }

        /** `app.<id>.launch.<field>` — the non-secret launch fields. */
        fun launchAttributeKey(appId: String, field: String): String =
            "app.$appId.launch.$field"

        /** `app.<id>.env.<name>` — encrypted at rest by the repository. */
        fun envAttributeKey(appId: String, name: String): String =
            "app.$appId.env.$name"

        /** True for any attribute key that carries an app env value. */
        fun isEnvAttributeKey(key: String): Boolean = ENV_ATTRIBUTE.matches(key)

        /**
         * The suggested isolated cwd, `~/projects/<slug>`.
         *
         * The slug comes from the app id (never the display name), is
         * lowercased, and anything outside `[a-z0-9._-]` collapses to `-`.
         */
        fun isolatedWorkingDirectory(app: LauncherApp): String =
            "~/$PROJECTS_DIRECTORY/${projectSlug(app)}"

        /** Reads a profile from a (decrypted) workspace attribute map. */
        fun fromAttributes(attributes: Map<String, String>, appId: String): AppLaunchProfile {
            val envPrefix = "app.$appId.env."
            val args = attributes[launchAttributeKey(appId, "args")]
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw ->
                    // A corrupt args value must not become raw shell text. The
                    // safe failure is "no extra args", never an injected
                    // command.
                    runCatching {
                        argsJson.decodeFromString(ListSerializer(String.serializer()), raw)
                    }.getOrDefault(emptyList())
                }
                .orEmpty()
            // An unreadable app env value (Keystore failure) has already been
            // blanked by the repository and carries a `<key>.unreadable`
            // marker. Omit it entirely: exporting `KEY=''` would look like a
            // deliberately empty credential, and the launch must never guess.
            // The marker key itself also starts with the env prefix, so the
            // name regex is applied before the marker check.
            val env = mutableMapOf<String, String>()
            for ((key, value) in attributes) {
                if (!key.startsWith(envPrefix)) continue
                val name = key.removePrefix(envPrefix)
                if (!ENV_NAME.matches(name)) continue
                if (attributes["$key.unreadable"] == "true") continue
                env[name] = value
            }
            return AppLaunchProfile(
                cwd = attributes[launchAttributeKey(appId, "cwd")]?.takeIf { it.isNotBlank() },
                env = env,
                args = args,
                asRoot = attributes[launchAttributeKey(appId, "asRoot")] == "true",
                keepSessionAlive = attributes[launchAttributeKey(appId, "keepSessionAlive")] == "true",
                mode = LaunchMode.fromStorage(attributes[launchAttributeKey(appId, "mode")])
            )
        }

        /**
         * The profile as attribute entries, replacing every launch/env key
         * that belongs to [appId]. Other apps and unrelated attributes are
         * preserved. Invalid env names are not written at all.
         */
        fun applyTo(
            attributes: Map<String, String>,
            appId: String,
            profile: AppLaunchProfile
        ): Map<String, String> {
            val launchPrefix = launchAttributeKey(appId, "")
            val envPrefix = "app.$appId.env."
            val out = attributes
                .filterKeys { !it.startsWith(launchPrefix) && !it.startsWith(envPrefix) }
                .toMutableMap()

            profile.cwd?.takeIf { it.isNotBlank() }?.let {
                out[launchAttributeKey(appId, "cwd")] = it
            }
            if (profile.args.isNotEmpty()) {
                out[launchAttributeKey(appId, "args")] = argsJson.encodeToString(
                    ListSerializer(String.serializer()),
                    profile.args
                )
            }
            if (profile.asRoot) {
                out[launchAttributeKey(appId, "asRoot")] = "true"
            }
            if (profile.keepSessionAlive) {
                out[launchAttributeKey(appId, "keepSessionAlive")] = "true"
            }
            out[launchAttributeKey(appId, "mode")] = profile.mode.storage
            profile.env.forEach { (name, value) ->
                if (ENV_NAME.matches(name)) {
                    out[envAttributeKey(appId, name)] = value
                }
            }
            return out
        }

        /**
         * / — writes ONLY the tmux request, leaving every other
         * launch and env attribute untouched.
         *
         * The agent sheet used to persist its toggle through [applyTo], which
         * replaces the whole env map with the profile's readable values. A
         * value whose ciphertext could not be decrypted is omitted by
         * [fromAttributes], so that path could drop a recoverable secret on an
         * unrelated toggle. This narrow write cannot.
         */
        fun withKeepSessionAlive(
            attributes: Map<String, String>,
            appId: String,
            keepSessionAlive: Boolean
        ): Map<String, String> {
            val key = launchAttributeKey(appId, "keepSessionAlive")
            return if (keepSessionAlive) attributes + (key to "true") else attributes - key
        }

        /**
         * Removes every launch and env attribute that belongs to [appId],
         * including unreadable markers. Other apps and unrelated attributes
         * are preserved. Used only by the confirmed "Reset to defaults".
         */
        fun clearProfile(attributes: Map<String, String>, appId: String): Map<String, String> {
            val launchPrefix = launchAttributeKey(appId, "")
            val envPrefix = "app.$appId.env."
            return attributes.filterKeys {
                !it.startsWith(launchPrefix) && !it.startsWith(envPrefix)
            }
        }

        /**
         * writes the run-settings editor's changes.
         *
         * Unlike [applyTo], this never replaces the whole env map: stored
         * values the editor only knows by name (including unreadable
         * ciphertext) survive unless [AppRunSettingsDraft.envRemovals] names
         * them. The editor's own writes are re-validated here, so a caller
         * cannot smuggle a protected name or an invalid folder past the form.
         */
        fun applyEditorChanges(
            attributes: Map<String, String>,
            appId: String,
            draft: AppRunSettingsDraft,
            keepSessionAlive: Boolean,
            mode: LaunchMode = LaunchMode.TERMINAL
        ): Map<String, String> {
            val launchPrefix = launchAttributeKey(appId, "")
            val envPrefix = "app.$appId.env."
            val out = attributes
                .filterKeys { !it.startsWith(launchPrefix) }
                .toMutableMap()

            for (name in draft.envRemovals) {
                if (!AppRunSettingsRules.ENV_NAME.matches(name)) continue
                out.remove(envAttributeKey(appId, name))
                out.remove("${envAttributeKey(appId, name)}.unreadable")
            }

            draft.cwd.trim().takeIf { it.isNotEmpty() }?.let { raw ->
                if (AppRunSettingsRules.cwdProblem(raw) == null) {
                    out[launchAttributeKey(appId, "cwd")] = raw
                }
            }
            val args = AppRunSettingsRules.parseArgs(draft.argsText)
                .filter { !it.contains('\u0000') }
            if (args.isNotEmpty()) {
                out[launchAttributeKey(appId, "args")] = argsJson.encodeToString(
                    ListSerializer(String.serializer()),
                    args
                )
            }
            if (draft.asRoot) {
                out[launchAttributeKey(appId, "asRoot")] = "true"
            }
            if (keepSessionAlive) {
                out[launchAttributeKey(appId, "keepSessionAlive")] = "true"
            }
            out[launchAttributeKey(appId, "mode")] = mode.storage

            for ((name, value) in draft.envWrites) {
                if (!AppRunSettingsRules.ENV_NAME.matches(name)) continue
                if (name in PROTECTED_ENV_KEYS) continue
                if (value.isEmpty() || value.contains('\u0000')) continue
                val key = envAttributeKey(appId, name)
                out[key] = value
                // An explicit replacement supersedes an unreadable ciphertext.
                out.remove("$key.unreadable")
            }
            return out
        }

        /**
         * Combines the catalog app with [profile].
         *
         * Precedence:
         *  - an explicit [isolatedWorkingDirectory] request ('s agent
         *    toggle) overrides the stored cwd;
         *  - otherwise the stored cwd is used;
         *  - the catalog's `launchAsRoot` cannot be turned off by a profile;
         *    `profile.asRoot` can only add root.
         */
        fun resolve(
            app: LauncherApp,
            profile: AppLaunchProfile,
            isolatedWorkingDirectory: Boolean = false
        ): Resolution {
            val base = app.launchCommand?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Resolution.NoCommand
            val cwd = if (isolatedWorkingDirectory) {
                isolatedWorkingDirectory(app)
            } else {
                profile.cwd?.takeIf { it.isNotBlank() }
            }
            if (cwd != null) {
                validateCwd(cwd)?.let { return Resolution.Invalid(it) }
            }
            if (profile.args.any { it.contains('\u0000') }) {
                return Resolution.Invalid("A launch argument contains a NUL character")
            }

            val env = profile.env
                .filterKeys { ENV_NAME.matches(it) && it !in PROTECTED_ENV_KEYS }
                .filterValues { !it.contains('\u0000') }
            val args = profile.args

            val parts = mutableListOf<String>()
            if (isolatedWorkingDirectory && cwd != null) {
                parts += "mkdir -p ${shellPath(cwd)}"
            }
            if (cwd != null) {
                parts += "cd ${shellPath(cwd)}"
            }
            if (env.isNotEmpty()) {
                // Sorted for a deterministic command (map iteration order is
                // not part of the profile's contract).
                val assignments = env.entries
                    .sortedBy { it.key }
                    .joinToString(" ") { (name, value) ->
                        "$name=${shellQuote(value)}"
                    }
                parts += "export $assignments"
            }
            val appCommand = base + args.joinToString("") { " ${shellQuote(it)}" }
            parts += appCommand

            return Resolution.Ready(
                command = parts.joinToString(" && "),
                asRoot = app.launchAsRoot || profile.asRoot,
                cwd = cwd,
                env = env,
                args = args,
                keepSessionAlive = profile.keepSessionAlive
            )
        }

        /**
         * The lexical cwd guard. Returns an error, or null when acceptable.
         *
         * PRoot already confines `/` to the rootfs; this rejects the ways a
         * profile could climb above the intended folder (`..`), smuggle a
         * control character, or ask for a relative path the shell would
         * resolve unpredictably. It is deliberately lexical: resolving
         * in-rootfs symlinks is the guest's job, and the UI states that the
         * isolated folder is a cwd suggestion, not a sandbox.
         */
        fun validateCwd(cwd: String): String? =
            when (AppRunSettingsRules.cwdProblem(cwd)) {
                CwdProblem.TOO_LONG -> "Launch folder is too long"
                CwdProblem.CONTROL_CHARACTER -> "Launch folder contains a control character"
                CwdProblem.NOT_ABSOLUTE ->
                    "Launch folder must be ~, ~/... or an absolute guest path"
                CwdProblem.PARENT_SEGMENT -> "Launch folder must not contain .."
                null -> null
            }

        /** POSIX single-quote quoting; the same algorithm as the root bridge. */
        internal fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"

        /**
         * `~/...` becomes an expanding `"$HOME/..."`; an absolute path is
         * single-quoted. A rest with any shell metacharacter is quoted, so
         * `~` is the only thing that expands.
         */
        private fun shellPath(cwd: String): String = when {
            cwd == "~" || cwd == "~/" -> "\"\$HOME\""
            cwd.startsWith("~/") -> {
                val rest = cwd.removePrefix("~/")
                if (SAFE_PATH_REST.matches(rest)) {
                    "\"\$HOME/$rest\""
                } else {
                    "\"\$HOME\"/${shellQuote(rest)}"
                }
            }
            else -> shellQuote(cwd)
        }

        private fun projectSlug(app: LauncherApp): String {
            val base = app.id.substringAfterLast(':')
            val slug = base
                .lowercase()
                .replace(UNSAFE_SLUG_CHARS, "-")
                .trim('-', '.', '_')
                .take(40)
                .trim('-', '.', '_')
            return slug.ifBlank { "app" }
        }
    }
}

/** Where a catalog app launches. TERMINAL is the only implemented mode. */
enum class LaunchMode(val storage: String) {
    TERMINAL(AppLaunchProfile.MODE_TERMINAL);

    companion object {
        fun fromStorage(raw: String?): LaunchMode =
            entries.firstOrNull { it.storage == raw?.trim()?.lowercase() } ?: TERMINAL
    }
}
