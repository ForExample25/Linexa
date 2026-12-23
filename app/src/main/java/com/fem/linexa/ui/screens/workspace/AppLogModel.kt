package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallJobLifecycle

/**
 * the installer/updater log model.
 *
 * ## Why "recent" and not "full"
 *
 * [AppInstallCoordinator.JobState.output] is not an unbounded transcript: every
 * appended line goes through [AppInstallJobLifecycle.withOutput], which keeps
 * only [AppInstallJobLifecycle.MAX_OUTPUT_CHARS] characters. The UI must say
 * so. [BOUNDED_TAIL_CHARS] is pinned to that coordinator constant, and the
 * card's note renders the same number, so a future buffer change cannot leave
 * a "Full log" label lying.
 *
 * ## Redaction
 *
 * Package-manager output is usually plain progress text, but a failed command
 * can echo a URL, an environment assignment or a header. Everything shown or
 * copied goes through [AppLogRedactor] first. Redaction is deliberately
 * pattern-based: it removes the credential shapes below, and it does not claim
 * to recognise an arbitrary secret that matches none of them. No surface may
 * present the text as "sanitised" beyond that guarantee.
 *
 * Pure Kotlin, JVM-tested: no Android, no clipboard, no I/O.
 */
object AppLogRedactor {

    /** The one replacement token; stable so users can recognize redaction. */
    const val MASK: String = "<redacted>"

    /**
     * PEM private-key blocks are multi-line and would otherwise leak the whole
     * key body; mask the block before any line-based pattern runs.
     */
    private val PRIVATE_KEY_BLOCK = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"""
    )

    /** `https://user:password@host/...` — the userinfo is a credential. */
    private val URL_USERINFO = Regex("""(?i)\b(https?://)[^/\s@]+@""")

    /** `Authorization: Bearer <token>` and `Bearer <token>` headers. */
    private val BEARER = Regex("""(?i)\b(Bearer)\s+[A-Za-z0-9._~+/=%:-]+""")

    /** `?token=…`, `&access_token=…`, signed-URL signatures, etc. */
    private val QUERY_SECRET = Regex(
        """(?i)([?&](?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|secret|client[_-]?secret|password|passwd|pwd|api[_-]?key|apikey|auth|authorization|sig|signature|credential|x-amz-signature|x-amz-credential)=)[^&\s"'<>]+"""
    )

    /**
     * `GITHUB_TOKEN=…`, `MY_API_KEY=…`, `aws_secret_access_key=…` — the name
     * proves the value is a credential, including namespaced variables.
     */
    private val ENV_SECRET = Regex(
        """(?i)\b([A-Z0-9_]*(?:TOKEN|SECRET|PASSWORD|PASSWD|API[_-]?KEY|PRIVATE[_-]?KEY|CREDENTIAL)[A-Z0-9_]*)(\s*=\s*)([^\s"'&]+)"""
    )

    /** `password=…`, `token: …`, `api_key=…` in prose/log lines. */
    private val KEY_VALUE_SECRET = Regex(
        """(?i)\b(password|passwd|pwd|token|secret|api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|client[_-]?secret|private[_-]?key)\b(\s*[=:]\s*)([^\s"',;&]+)"""
    )

    /** Explicit CLI flags such as `--password hunter2` / `--token abc`. */
    private val CLI_SECRET_FLAG = Regex(
        """(?i)(--(?:password|passwd|token|secret|api-key|apikey|access-token|client-secret)\b\s+)([^\s"']+)"""
    )

    /** Well-known token prefixes that do not need surrounding context. */
    private val GITHUB_TOKEN = Regex(
        """\b(?:gh[pousr]_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,})\b"""
    )
    private val AWS_ACCESS_KEY = Regex("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b""")
    private val JWT = Regex(
        """\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\b"""
    )

    /**
     * The single entry point. Runs the multi-line/structured patterns first,
     * then the context-based ones, then the token-shape fallbacks. Idempotent:
     * running it twice returns the same text, because [MASK] matches none of
     * the patterns.
     */
    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = PRIVATE_KEY_BLOCK.replace(out, MASK)
        out = URL_USERINFO.replace(out) { "${it.groupValues[1]}$MASK@" }
        out = BEARER.replace(out) { "${it.groupValues[1]} $MASK" }
        out = ENV_SECRET.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}$MASK" }
        out = KEY_VALUE_SECRET.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}$MASK" }
        out = CLI_SECRET_FLAG.replace(out) { "${it.groupValues[1]}$MASK" }
        out = QUERY_SECRET.replace(out) { "${it.groupValues[1]}$MASK" }
        out = GITHUB_TOKEN.replace(out, MASK)
        out = AWS_ACCESS_KEY.replace(out, MASK)
        out = JWT.replace(out, MASK)
        return out
    }
}

/**
 * The log text and labels the details page and the peek sheet render.
 *
 * Everything here is pure so the JVM suite can pin the honest label, the
 * redaction boundary and the error text without a Compose host.
 */
object AppLogModel {

    /**
     * The coordinator's real bound. The card note interpolates this value, and
     * a unit test cross-checks it against
     * [AppInstallJobLifecycle.MAX_OUTPUT_CHARS].
     */
    const val BOUNDED_TAIL_CHARS: Int = AppInstallJobLifecycle.MAX_OUTPUT_CHARS

    /** The redacted, trimmed text the UI renders as "Recent output". */
    fun recentOutput(job: AppInstallCoordinator.JobState?): String =
        AppLogRedactor.redact(job?.output.orEmpty()).trimEnd()

    /** The manager's terminal explanation, redacted, or null when absent. */
    fun reason(job: AppInstallCoordinator.JobState?): String? =
        job?.message
            ?.takeIf { it.isNotBlank() }
            ?.let(AppLogRedactor::redact)

    /** True when there is something worth showing a log control for. */
    fun hasContent(job: AppInstallCoordinator.JobState?): Boolean =
        job != null && (recentOutput(job).isNotBlank() || reason(job) != null)

    /**
     * What Copy places on the clipboard: the failure reason first (when one
     * exists) and the recent output after it. Copy is never offered for empty
     * content, so this cannot produce a blank clipboard.
     */
    fun copyText(job: AppInstallCoordinator.JobState?): String = buildList {
        reason(job)?.let { add(it) }
        recentOutput(job).takeIf { it.isNotBlank() }?.let { add(it) }
    }.joinToString("\n\n")
}
