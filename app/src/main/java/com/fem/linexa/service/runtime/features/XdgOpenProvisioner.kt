package com.fem.linexa.service.runtime.features

import java.net.URI

/**
 * the guest-side consumer of the `open-url` workspace feature:
 * `xdg-open <url>` inside a workspace becomes an Android `ACTION_VIEW`.
 *
 * Same shape as [NotifySendProvisioner]: a POSIX `sh` shim drops one
 * record into a spool directory and exits, and the host polls that directory.
 * Nothing here touches Android — the URL allowlist, record decoding and the
 * installed script are pure functions so the entire untrusted-input path is
 * asserted in plain JUnit tests.
 *
 * ## Why this exists
 *
 * OAuth and other agent flows print a URL and call `xdg-open`. A rootfs has no
 * desktop session to hand the URL to, so before this shim the command failed
 * and the user could not complete the login. The shim turns that one call into
 * an Android browser open.
 *
 * ## The guest is untrusted
 *
 * Anything running in a workspace can write any bytes into the spool, so the
 * host treats every record as hostile input:
 *
 * - **Scheme allowlist, not a denylist.** Only `http` and `https` are accepted.
 *   `file:`, `javascript:`, `intent:`, `content:`, `data:`, `ftp:` and every
 *   other scheme fail because they are not *on* the list — a future scheme can
 *   never be accepted merely because nobody added it to a blocklist. `mailto:`
 *  is deliberately excluded too: needs web URLs (OAuth is http/https),
 *   and the smaller surface is the point.
 * - **Bounded.** The record has a hard byte cap, the URL a hard character cap,
 *   and a drain takes a bounded slice per tick.
 * - **Nonce-deduped.** A shim invocation is identified by a nonce; replaying a
 *   copied record within the same workspace does not open the URL twice.
 * - **No `Intent.parseUri`.** The host validates the scheme and then builds
 *   `Intent(ACTION_VIEW, Uri.parse(url))` itself — the guest never supplies an
 *   intent, an action, an extra, or a target package.
 * - **Every record is deleted**, valid or not, so a malformed record cannot
 *   make the poll leak or log forever.
 *
 * The shim additionally drops anything that does not *start* with `http://` or
 * `https://`, so `xdg-open file:///etc/passwd` never even writes a record. The
 * host validation remains the authoritative gate: the guest can write the
 * spool directly.
 */
object XdgOpenProvisioner {

    /** The workspace feature id this provisioner consumes (`WorkspaceContent`). */
    const val FEATURE_OPEN_URL = "open-url"

    /** Absolute guest path of the installed shim. */
    const val SHIM_GUEST_PATH = "/usr/local/bin/xdg-open"

    /** Absolute guest path of the spool directory the shim writes into. */
    const val SPOOL_GUEST_DIR = "/var/spool/linexa-open-url"

    /**
     * The spool directory relative to the rootfs root — how the host resolves
     * it (`{workspace}/rootfs/var/spool/linexa-open-url`). Kept next to
     * [SPOOL_GUEST_DIR] so the two can never drift apart.
     */
    const val SPOOL_RELATIVE_PATH = "var/spool/linexa-open-url"

    /** Extension of a complete, readable record (see [installCommand]'s rename). */
    const val RECORD_EXTENSION = ".openurl"

    /** Extension of a record still being written. Never read by the host. */
    const val RECORD_TEMP_EXTENSION = ".tmp"

    /**
     * Hard cap on one record. A URL plus a short nonce is well under a
     * kilobyte; the bound exists so a guest cannot make the host allocate.
     */
    const val MAX_RECORD_BYTES = 8 * 1024

    /**
     * Hard cap on the URL itself. 4096 is the de-facto browser/intermediary
     * ceiling and comfortably covers OAuth authorization requests.
     */
    const val MAX_URL_CHARS = 4096

    /** Bound on the shim-generated nonce. */
    const val MAX_NONCE_CHARS = 64

    /** Accepted URL schemes, compared lower-case. Nothing else is ever opened. */
    val ALLOWED_SCHEMES = setOf("http", "https")

    /** A nonce is `pid-index`, so digits, dots, dashes and underscores suffice. */
    private val NONCE_PATTERN = Regex("[A-Za-z0-9._-]{1,$MAX_NONCE_CHARS}")

    /**
     * The `xdg-open` replacement installed at [SHIM_GUEST_PATH].
     *
     * POSIX `sh` only (Alpine may ship nothing but busybox ash). Properties,
     * all deliberate:
     *
     * - **One argument.** Real `xdg-open` takes one URL; extra arguments are
     *   ignored rather than concatenated. A missing argument exits 0 (some
     *   scripts probe the binary).
     * - **Only http/https is forwarded.** `case` matching is case-insensitive
     *   for the scheme, so `HTTPS://…` still works; anything else exits 0
     *   silently. `file:///etc/passwd` therefore produces no record at all.
     * - **Writes then renames.** The host only reads committed
     *   `*[RECORD_EXTENSION]` files, so it can never observe a half-written
     *   record.
     * - **Nonce in both the name and the payload.** The name is a best-effort
     *   unique filename; the payload nonce is what the host dedupes on, so a
     *   guest that renames a copy gains nothing.
     * - **Every failure exits 0.** This shim replaces a command in someone
     *   else's login script; it must never fail that script.
     */
    fun shimScript(
        spoolDir: String = SPOOL_GUEST_DIR,
        recordExtension: String = RECORD_EXTENSION,
        tempExtension: String = RECORD_TEMP_EXTENSION
    ): String = """
        #!/bin/sh
        # Linexa xdg-open shim — forwards an http(s) URL to the Android
        # host by dropping one NUL-separated (nonce, url) record into the spool
        # directory. Never fails the calling script.
        dir='$spoolDir'
        url="${'$'}1"
        case "${'$'}url" in
          [Hh][Tt][Tt][Pp]://*|[Hh][Tt][Tt][Pp][Ss]://*) ;;
          *) exit 0 ;;
        esac
        mkdir -p "${'$'}dir" 2>/dev/null || exit 0
        n=0
        while [ -e "${'$'}dir/${'$'}${'$'}-${'$'}n$recordExtension" ] || [ -e "${'$'}dir/${'$'}${'$'}-${'$'}n$tempExtension" ]; do
          n=${'$'}((n+1))
          [ "${'$'}n" -gt 4096 ] && exit 0
        done
        nonce="${'$'}${'$'}-${'$'}n"
        tmp="${'$'}dir/${'$'}nonce$tempExtension"
        printf '%s\000%s\000' "${'$'}nonce" "${'$'}url" > "${'$'}tmp" 2>/dev/null || { rm -f "${'$'}tmp" 2>/dev/null; exit 0; }
        mv "${'$'}tmp" "${'$'}dir/${'$'}nonce$recordExtension" 2>/dev/null || rm -f "${'$'}tmp" 2>/dev/null
        exit 0
    """.trimIndent() + "\n"

    /**
     * The one-shot guest command that installs the shim and the spool
     * directory. Idempotent: re-running overwrites the shim with the current
     * version and leaves pending records alone.
     *
     * The script is delivered through a quoted heredoc (`<<'LINEXA_EOF'`) so
     * the guest shell performs **no** expansion on its body. The command is
     * built only from values this object owns; no user-supplied string is
     * interpolated.
     */
    fun installCommand(): String = buildString {
        append("mkdir -p ")
        append(SPOOL_GUEST_DIR)
        append(" /usr/local/bin && chmod 0777 ")
        append(SPOOL_GUEST_DIR)
        append(" && cat > ")
        append(SHIM_GUEST_PATH)
        append(" <<'LINEXA_EOF'\n")
        append(shimScript())
        append("LINEXA_EOF\n")
        append("chmod 0755 ")
        append(SHIM_GUEST_PATH)
    }

    /**
     * The one-shot guest command that removes the shim and drains the spool,
     * used when the toggle is turned off. Idempotent — a guest that never had
     * the shim still exits 0. The spool directory itself stays (empty,
     * harmless, and re-enabling does not depend on `mkdir` succeeding again).
     */
    fun uninstallCommand(): String =
        "rm -f $SHIM_GUEST_PATH; rm -f $SPOOL_GUEST_DIR/*$RECORD_EXTENSION " +
            "$SPOOL_GUEST_DIR/*$RECORD_TEMP_EXTENSION 2>/dev/null; exit 0"

    /**
     * Recovers one `(nonce, url)` request from a spool record, or null when the
     * record is unusable: empty, oversized, not exactly two NUL-separated
     * fields, or carrying a nonce that does not match [NONCE_PATTERN].
     *
     * URL validation is deliberately a separate step ([validateUrl]) so a
     * decoded-but-rejected URL still has a nonce to dedupe on.
     */
    fun decodeRecord(bytes: ByteArray): GuestOpenUrlRequest? {
        if (bytes.isEmpty() || bytes.size > MAX_RECORD_BYTES) return null
        val text = bytes.toString(Charsets.UTF_8)
        val parts = text.split('\u0000')
        // `printf '%s\000%s\000'` writes a trailing separator after the URL.
        val fields = if (parts.isNotEmpty() && parts.last().isEmpty()) parts.dropLast(1) else parts
        if (fields.size != 2) return null
        val nonce = fields[0]
        val url = fields[1]
        if (!NONCE_PATTERN.matches(nonce)) return null
        if (url.isEmpty()) return null
        return GuestOpenUrlRequest(nonce, url)
    }

    /**
     * The URL to hand to Android, or null when [raw] is not an acceptable
     * `http`/`https` URL.
     *
     * Rejections, all explicit:
     * - empty, over [MAX_URL_CHARS], or containing a control character,
     *   whitespace or backslash (browsers normalize `\` to `/`, which makes
     *   the visible host differ from the parsed host);
     * - not an absolute hierarchical URI, or a scheme outside
     *   [ALLOWED_SCHEMES];
     * - no host, or embedded user-info (`https://trusted@evil.example` reads
     *   as "trusted" to a human and is exactly the deception this blocks).
     *
     * The URL is returned unchanged (not re-encoded) so an OAuth query string
     * keeps its exact bytes; validation only decides *whether* it may open.
     */
    fun validateUrl(raw: String): String? {
        if (raw.isEmpty() || raw.length > MAX_URL_CHARS) return null
        if (raw.any { it.code <= 0x20 || it.code == 0x7F || it == '\\' }) return null
        val uri = try {
            URI(raw)
        } catch (e: Exception) {
            return null
        }
        if (!uri.isAbsolute || uri.isOpaque) return null
        if (uri.scheme?.lowercase() !in ALLOWED_SCHEMES) return null
        if (uri.rawAuthority.isNullOrEmpty()) return null
        if (uri.rawUserInfo != null) return null
        val host = uri.host
        if (host.isNullOrEmpty()) return null
        if (host.any { it.isWhitespace() }) return null
        return raw
    }
}

/**
 * one decoded `xdg-open` request: the shim invocation's nonce and the
 * URL it asked to open. The URL is still untrusted until
 * [XdgOpenProvisioner.validateUrl] accepts it.
 */
data class GuestOpenUrlRequest(
    val nonce: String,
    val url: String
)
