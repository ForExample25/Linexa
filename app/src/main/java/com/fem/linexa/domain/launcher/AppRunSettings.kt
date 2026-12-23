package com.fem.linexa.domain.launcher

/**
 * the run-settings editor's value-only snapshot and its pure rules.
 *
 * The snapshot carries environment variable **names**, never values. A value
 * can be a token or password, so the editor lists what exists but cannot
 * display it; a value whose ciphertext could not be decrypted is reported by
 * name (and only by name) so the editor preserves it instead of silently
 * overwriting it.
 *
 * Pure Kotlin: no `android.*`, no Compose and no repository. The ViewModel
 * owns persistence, the screen owns presentation, and these rules are what the
 * JVM tests exercise directly.
 */
data class AppRunSettings(
    val cwd: String = "",
    /**
     * One argument per line, exactly as the stored list renders back into the
     * editor. Surrounding whitespace is trimmed when the list is parsed.
     */
    val argsText: String = "",
    val asRoot: Boolean = false,
    /** Sorted stored env names. Values never appear here. */
    val envNames: List<String> = emptyList(),
    /** Stored names whose ciphertext could not be decrypted. */
    val unreadableEnvNames: Set<String> = emptySet(),
    /** Preserved so a run-settings save cannot flip 's tmux choice. */
    val keepSessionAlive: Boolean = false
) {

    companion object {

        /** Reads the editor's initial state from a (decrypted) attribute map. */
        fun fromAttributes(attributes: Map<String, String>, appId: String): AppRunSettings {
            val profile = AppLaunchProfile.fromAttributes(attributes, appId)
            val envPrefix = "app.$appId.env."
            val names = attributes.keys
                .mapNotNull { key ->
                    if (!key.startsWith(envPrefix)) return@mapNotNull null
                    val name = key.removePrefix(envPrefix)
                    if (AppRunSettingsRules.ENV_NAME.matches(name)) name else null
                }
                .distinct()
                .sorted()
            val unreadable = names
                .filter { attributes["$envPrefix$it.unreadable"] == "true" }
                .toSet()
            return AppRunSettings(
                cwd = profile.cwd.orEmpty(),
                argsText = profile.args.joinToString("\n"),
                asRoot = profile.asRoot,
                envNames = names,
                unreadableEnvNames = unreadable,
                keepSessionAlive = profile.keepSessionAlive
            )
        }
    }
}

/**
 * One editor submission.
 *
 * [envWrites] carries only the values the user typed in this session;
 * untouched stored values are preserved without ever entering this object.
 * [envRemovals] names entries the user explicitly deleted.
 */
data class AppRunSettingsDraft(
    val cwd: String = "",
    val argsText: String = "",
    val asRoot: Boolean = false,
    val envWrites: Map<String, String> = emptyMap(),
    val envRemovals: Set<String> = emptySet()
)

/** Why a launch folder was rejected. The UI localizes each case. */
enum class CwdProblem {
    TOO_LONG,
    CONTROL_CHARACTER,
    NOT_ABSOLUTE,
    PARENT_SEGMENT
}

/** Why an environment variable name was rejected. */
enum class EnvNameProblem {
    EMPTY,
    INVALID,
    /** Host-owned name (see [AppLaunchProfile.PROTECTED_ENV_KEYS]). */
    PROTECTED,
    DUPLICATE
}

/** Why an environment variable value was rejected. */
enum class EnvValueProblem {
    EMPTY,
    CONTROL_CHARACTER
}

/**
 * The editor's validation rules, shared by the form and the ViewModel save.
 *
 * The form shows a localized message; the save re-checks the same rules so a
 * caller cannot bypass them. Neither path invents a sandbox claim: cwd
 * validation is lexical (PRoot confines the guest filesystem), and an env
 * value is data, never shell text.
 */
object AppRunSettingsRules {

    /** Same bound as [AppLaunchProfile.validateCwd]. */
    const val MAX_CWD_LENGTH: Int = 4096

    /** A POSIX assignment target: letter/underscore, then letters/digits/underscore. */
    val ENV_NAME: Regex = Regex("[A-Za-z_][A-Za-z0-9_]*")

    /**
     * One argument per line. Blank lines are dropped; each remaining line is
     * one argument verbatim (minus surrounding whitespace), never split again
     * and never interpreted by a shell.
     */
    fun parseArgs(text: String): List<String> =
        text.split('\n')
            .map { it.removeSuffix("\r").trim() }
            .filter { it.isNotEmpty() }

    /** True when an argument carries a NUL the terminal cannot transmit. */
    fun argsProblem(text: String): Boolean =
        parseArgs(text).any { it.contains('\u0000') }

    /**
     * The lexical cwd guard. `~`, `~/...` and absolute guest paths are
     * accepted; `..`, control characters and relative paths are rejected.
     */
    fun cwdProblem(cwd: String): CwdProblem? {
        if (cwd.length > MAX_CWD_LENGTH) return CwdProblem.TOO_LONG
        if (cwd.any { it.code < 0x20 || it.code == 0x7f || it == '\\' }) {
            return CwdProblem.CONTROL_CHARACTER
        }
        val acceptable = cwd == "~" || cwd == "~/" ||
            cwd.startsWith("~/") || cwd.startsWith("/")
        if (!acceptable) return CwdProblem.NOT_ABSOLUTE
        if (cwd.split('/').any { it == ".." }) return CwdProblem.PARENT_SEGMENT
        return null
    }

    /**
     * Validates a new variable name against the host-owned list and the names
     * already shown in the editor.
     */
    fun envNameProblem(name: String, existing: Collection<String>): EnvNameProblem? {
        if (name.isEmpty()) return EnvNameProblem.EMPTY
        if (!ENV_NAME.matches(name)) return EnvNameProblem.INVALID
        if (name in AppLaunchProfile.PROTECTED_ENV_KEYS) return EnvNameProblem.PROTECTED
        if (existing.any { it == name }) return EnvNameProblem.DUPLICATE
        return null
    }

    /** A value is required; an empty variable would look like an unreadable one. */
    fun envValueProblem(value: String): EnvValueProblem? {
        if (value.isEmpty()) return EnvValueProblem.EMPTY
        if (value.contains('\u0000')) return EnvValueProblem.CONTROL_CHARACTER
        return null
    }
}
