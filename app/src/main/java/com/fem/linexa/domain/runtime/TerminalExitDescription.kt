package com.fem.linexa.domain.runtime

/**
 * Terminal audit finding 027 — one pure table that turns a PTY exit status
 * into a **user-facing summary and an actionable hint**.
 *
 * The terminal's exit status is the only evidence a dead PTY leaves behind,
 * and the pre-027 code rendered all of them as the same string
 * ("exited unexpectedly (code N)"). The conventional meanings (`127` = command
 * or shell not found, `137` = 128 + SIGKILL, …) are useful diagnostics precisely
 * because they narrow where to look, but they cannot *prove* a cause: a guest
 * may `exit 127` itself. The table therefore names the conventional meaning and
 * puts the concrete next step in [hint]; it never asserts why the status arose.
 *
 * ## Two conventions, one table
 *
 * [com.fem.linexa.service.runtime.pty.PtySession.awaitExit] returns the status
 * from `waitpid(2)` (terminal-emulator's JNI `waitFor`):
 *
 * - a normal exit is `WEXITSTATUS` in `0..255` — this is where the shell
 *   conventions `126`/`127`/`137`/`139` appear;
 * - a signal death is `-WTERMSIG` — so `-9` is SIGKILL, not `137`.
 *
 * Both rows exist because both can be observed through this one method. [of]
 * keeps the raw code in [exitCode] and in [reason], so the UI can always show
 * exactly what the kernel reported.
 *
 * This type is deliberately pure: the manager owns the state transition, the
 * UI owns rendering, and only the vocabulary lives here.
 */
/**
 * The semantic row that produced a [TerminalExitDescription].
 *
 * [summary] and [hint] are English diagnostics: they are written to the session
 * log and remain the pure-domain fallback. The UI maps [kind] (plus
 * [signalNumber]) to localized resources, so a Persian user reads the same
 * diagnosis without the service layer knowing about resources.
 */
enum class TerminalExitKind {
    CLOSED,
    COMMAND_NOT_EXECUTABLE,
    COMMAND_NOT_FOUND,
    EXITED_AS_SIGKILL,
    EXITED_AS_SIGSEGV,
    EXITED_UNEXPECTEDLY,
    KILLED_BY_SIGKILL,
    KILLED_BY_SIGSEGV,
    KILLED_BY_SIGTERM,
    KILLED_BY_OTHER_SIGNAL,
}

data class TerminalExitDescription(
    /** The raw status from [com.fem.linexa.service.runtime.pty.PtySession.awaitExit]. */
    val exitCode: Int,
    /** The stable semantic row; the UI localizes from this. */
    val kind: TerminalExitKind,
    /** Signal number when [kind] is a signal death, else null. */
    val signalNumber: Int? = null,
    /** The predicate phrase, e.g. `exited: command or shell not found`. */
    val summary: String,
    /**
     * The concrete next step, or null when there is nothing honest to suggest.
     * Never a claim of cause — only where to look.
     */
    val hint: String?
) {
    /**
     * The manager's reason string. Carries the terminal id for the session log
     * and the raw exit code, because the code is the one fact that is certain.
     */
    fun reason(terminalId: String): String = "Terminal $terminalId $summary (code $exitCode)"

    companion object {

        /** A shell that dies sooner than this after launch did not "run"; it failed to start. */
        const val MIN_DELIBERATE_EXIT_UPTIME_MS = 3_000L

        /**
         * Whether a *normal* exit status is the user leaving their shell, not a crash.
         *
         * An interactive shell's `exit` with no argument returns the status of the
         * **last command**. So typing `exit` after a command that failed (`1`),
         * or that was interrupted with Ctrl+C (`130` = 128 + SIGINT) ends the
         * shell with that non-zero status even though nothing went wrong — which
         * the old rule (anything but `0` is an error) reported as
         * "Terminal exited unexpectedly (code 130)".
         *
         * What is still an error:
         * - signal deaths (negative statuses — `waitpid` negates them);
         * - `126` / `127` (cannot execute / not found) and `137` / `139`
         *   (a PRoot guest SIGKILL / SIGSEGV shows up as 128 + N);
         * - any non-zero exit within [MIN_DELIBERATE_EXIT_UPTIME_MS] of launch,
         *   which is a shell that failed to start, not one that was used;
         * - an unobserved status (`null`).
         *
         * Only `0`, `1..125` and `130` after the minimum uptime count as deliberate.
         */
        fun isDeliberateShellExit(exitCode: Int?, uptimeMillis: Long): Boolean {
            if (exitCode == null) return false
            if (exitCode == 0) return true
            if (uptimeMillis < MIN_DELIBERATE_EXIT_UPTIME_MS) return false
            return exitCode in 1..125 || exitCode == 130
        }
        /**
         * Finding 027's table. Unknown codes stay generic — a made-up meaning
         * would be worse than the raw number — and the hint points at the
         * session output instead.
         */
        fun of(exitCode: Int): TerminalExitDescription = when (exitCode) {
            0 -> TerminalExitDescription(
                exitCode = 0,
                kind = TerminalExitKind.CLOSED,
                summary = "closed",
                hint = null
            )
            126 -> TerminalExitDescription(
                exitCode = 126,
                kind = TerminalExitKind.COMMAND_NOT_EXECUTABLE,
                summary = "exited: command not executable",
                hint = "Check that the file is executable and that its interpreter (shebang) exists."
            )
            127 -> TerminalExitDescription(
                exitCode = 127,
                kind = TerminalExitKind.COMMAND_NOT_FOUND,
                summary = "exited: command or shell not found",
                hint = "Check launch.shell and environment.shell, and that the command exists in this image."
            )
            137 -> TerminalExitDescription(
                exitCode = 137,
                kind = TerminalExitKind.EXITED_AS_SIGKILL,
                summary = "exited as if killed by SIGKILL",
                hint = "A guest process may have been killed; Android may have reclaimed memory."
            )
            139 -> TerminalExitDescription(
                exitCode = 139,
                kind = TerminalExitKind.EXITED_AS_SIGSEGV,
                summary = "exited as if killed by SIGSEGV",
                hint = "A guest binary or its interpreter crashed. Check the image and the command."
            )
            in 1..Int.MAX_VALUE -> TerminalExitDescription(
                exitCode = exitCode,
                kind = TerminalExitKind.EXITED_UNEXPECTEDLY,
                summary = "exited unexpectedly",
                hint = "Open diagnostics for the session output."
            )
            else -> signal(exitCode)
        }

        /**
         * Signal deaths arrive negated. Only the signals a terminal user can
         * act on get a name; the rest keep the number.
         */
        private fun signal(exitCode: Int): TerminalExitDescription {
            val number = -exitCode
            return when (number) {
                9 -> TerminalExitDescription(
                    exitCode = exitCode,
                    kind = TerminalExitKind.KILLED_BY_SIGKILL,
                    signalNumber = number,
                    summary = "was killed by SIGKILL",
                    hint = "Android may have reclaimed the terminal to free memory."
                )
                11 -> TerminalExitDescription(
                    exitCode = exitCode,
                    kind = TerminalExitKind.KILLED_BY_SIGSEGV,
                    signalNumber = number,
                    summary = "was killed by SIGSEGV",
                    hint = "A guest binary crashed with a segmentation fault."
                )
                15 -> TerminalExitDescription(
                    exitCode = exitCode,
                    kind = TerminalExitKind.KILLED_BY_SIGTERM,
                    signalNumber = number,
                    summary = "was killed by SIGTERM",
                    hint = "The guest process was asked to terminate."
                )
                else -> TerminalExitDescription(
                    exitCode = exitCode,
                    kind = TerminalExitKind.KILLED_BY_OTHER_SIGNAL,
                    signalNumber = number,
                    summary = "was killed by signal $number",
                    hint = null
                )
            }
        }
    }
}
