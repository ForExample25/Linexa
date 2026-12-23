package com.fem.linexa.core.security

/**
 * Best-effort redaction of shell environment assignments before text is written
 * to a diagnostic log or trace.
 *
 *  found a concrete leak: an app launch is a shell command of the form
 * `cd … && export NAME='value' && app`, the pty echoes that command, and the
 * transcript tail is logged when the session ends. The exported value therefore
 * reached `linexa.log` even though the run-settings editor itself never renders
 * it. The same command appears in the forensic argv dump.
 *
 * The two shapes covered here are the ones the launcher itself produces or the
 * guest commonly prints:
 *
 *  - an `export NAME=…` clause, up to the next `&&` or end of line;
 *  - a line that consists of `NAME=value` (an `env`/`set` listing).
 *
 * This is deliberately conservative: diagnostics need the command shape and the
 * variable names, not the values. It cannot redact arbitrary program output
 * (`cat secret`, a database URL printed by an application), so it is a guard for
 * the launcher's own injection path, not a claim that transcripts are safe to
 * share blindly.
 */
object SecretRedaction {

    /** `export NAME=…` up to the next `&&` (the launcher's clause separator). */
    private val EXPORT_CLAUSE = Regex(
        pattern = """(?m)(\bexport\s+[A-Za-z_][A-Za-z0-9_]*=).*?(?=\s&&|\n|$)"""
    )

    /** A complete `NAME=value` line, as printed by `env`/`set`/`printenv`. */
    private val ASSIGNMENT_LINE = Regex(
        pattern = """(?m)^([A-Z_][A-Z0-9_]*=).*$"""
    )

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        val withoutExports = EXPORT_CLAUSE.replace(text, "${'$'}1***")
        return ASSIGNMENT_LINE.replace(withoutExports, "${'$'}1***")
    }
}
