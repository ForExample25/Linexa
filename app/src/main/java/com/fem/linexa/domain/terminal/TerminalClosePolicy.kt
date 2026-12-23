package com.fem.linexa.domain.terminal

import com.fem.linexa.domain.packagemanager.PackageOperationClassifier
import com.fem.linexa.domain.runtime.TerminalState

/**
 * what closing one terminal should do right now.
 *
 * The decision is intentionally independent of Android and of the preview
 * poll. It sees the terminal's process state plus a *fresh* foreground probe:
 *
 *  - a dead/stopping terminal is closed immediately;
 *  - a live terminal with no observable foreground program is closed
 *    immediately (a bare prompt is not a user program);
 *  - a live terminal whose foreground is a known shell is also closed
 *    immediately (the shell itself is the idle terminal);
 *  - any other name requires confirmation and is shown to the user.
 *
 * Unknown names are NEVER assumed to be shells. `sudo`, `ssh`, `vim`,
 * `python3`, `node`, `htop`, and package managers all keep their warning.
 */
sealed interface TerminalCloseDecision {
    /** No meaningful foreground program can be interrupted; close now. */
    data object CloseImmediately : TerminalCloseDecision

    /** A user program is in the foreground; ask before ending it. */
    data class RequiresConfirmation(val foregroundProcess: String) : TerminalCloseDecision
}

/**
 * The confirmation snapshot the desktop/sessions UI renders.
 *
 * [foregroundProcess] is normalized for display (path and leading `-`
 * removed). It is a snapshot taken at request time: the dialog must not claim
 * the program is still running later, and confirmation can only ever close
 * [terminalId].
 */
data class TerminalClosePrompt(
    val terminalId: String,
    val title: String,
    val foregroundProcess: String
) {
    /** keep the package-manager-specific boundary message. */
    val isPackageManager: Boolean
        get() = TerminalClosePolicy.isPackageManager(foregroundProcess)
}

/** Pure close policy shared by every user-facing close path. */
object TerminalClosePolicy {

    /**
     * Closed, documented shell list. These names mean "the terminal is sitting
     * at its prompt", not "a user program is running". `busybox` is included
     * because it is the multi-call shell on minimal images; `login` because a
     * login prompt is still an idle terminal.
     */
    private val SHELLS: Set<String> = setOf(
        "sh",
        "bash",
        "zsh",
        "dash",
        "ash",
        "fish",
        "ksh",
        "mksh",
        "tcsh",
        "csh",
        "busybox",
        "login"
    )

    /**
     * Normalizes a `/proc/<pid>/comm`-style name for comparison and display:
     * strip a path, trim, drop a leading `-` (login shells), lowercase.
     * Blank input becomes null, never an empty process name.
     */
    fun normalize(raw: String?): String? = raw
        ?.trim()
        ?.substringAfterLast('/')
        ?.trim()
        ?.removePrefix("-")
        ?.lowercase()
        ?.takeIf { it.isNotBlank() }

    /** True when [raw] names one of the package managers with a queued operation. */
    fun isPackageManager(raw: String?): Boolean =
        normalize(raw) in PackageOperationClassifier.PACKAGE_MANAGER_COMMANDS

    /**
     * @param processState the terminal's current runtime state.
     * @param foregroundProcess a fresh `PtySession.foregroundProcessName()`
     *   probe result, or null when the backend cannot observe one.
     */
    fun decide(
        processState: TerminalState,
        foregroundProcess: String?
    ): TerminalCloseDecision {
        val live = processState is TerminalState.Running ||
            processState is TerminalState.Starting
        if (!live) return TerminalCloseDecision.CloseImmediately

        val name = normalize(foregroundProcess)
            ?: return TerminalCloseDecision.CloseImmediately
        if (name in SHELLS) return TerminalCloseDecision.CloseImmediately
        return TerminalCloseDecision.RequiresConfirmation(name)
    }
}
