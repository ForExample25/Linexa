package com.fem.linexa.service.commands

/**
 * the catalog's install-command security policy.
 *
 * The catalog is project-owned data signed inside the APK, but it is still the
 * one place where a command string can ask the guest to fetch and execute code
 * from the network. This policy makes the boundary explicit:
 *
 * 1. **A fetch piped into an interpreter is refused unless the same command
 *    both pins the URL and verifies a checksum.** `curl … | bash`,
 *    `wget -qO- … | sh`, `bash <(curl …)` and `eval "$(curl …)"` are the
 *    classic remote-code-execution shapes; a checksum written in the catalog
 *    (and therefore inside the APK's signed asset) is what turns the download
 *    into a fixed artifact instead of "whatever the server returns today".
 * 2. **A download that is not piped still warns when it has no checksum or
 *    when its URL is not version-pinned.** These are not refused in lenient
 *    mode because the current catalog's vendor `.deb`/tarball entries are
 *    known debt; strict validation refuses them so a future catalog cannot
 *    silently add more.
 * 3. **Package-manager installs are not downloads.** `apt-get install curl`
 *    only mentions `curl`; it does not fetch a URL, so it produces no finding.
 *
 * ## What counts as pinned
 *
 * There is no registry of immutable URLs, so the check is deliberately
 * conservative and explainable: a URL is pinned when its path carries a
 * version-like token (`2024.2.1`, `1.2.3`, a date, or a long commit hash) and
 * it is not a known mutable alias/redirect host (`aka.ms`, `bit.ly`, …) or a
 * `latest`/`stable`/`current` segment. A pinned URL is still not a checksum;
 * the checksum rule is separate.
 *
 * ## Checksum
 *
 * A checksum counts only when the command contains both a hashing tool
 * (`sha256sum`, `sha512sum`, `b2sum`) and a hex digest literal. `sha256sum -c
 * file.sha256` is not enough by itself: the checksum file is another download
 * and could be replaced together with the artifact. The digest must be in the
 * catalog string, which is what "checksum in the catalog asset" means.
 *
 * Pure Kotlin: no Android, no I/O, JVM-tested. Findings are data, never
 * exceptions, so the parser can decide between warn (lenient) and skip
 * (strict) without a second command parse.
 */
enum class InstallPolicyViolation {
    /** A remote fetch is piped/process-substituted into an interpreter. */
    PIPE_TO_INTERPRETER,

    /** A remote download has no digest verification in the same command. */
    DOWNLOAD_WITHOUT_CHECKSUM,

    /** A download URL has no version pin (mutable alias or unversioned path). */
    UNPINNED_DOWNLOAD_URL
}

/**
 * One policy finding attached to the catalog location that produced it.
 *
 * @param location the YAML path (for example `distributions.debian…variants.apt.install`).
 * @param detail a short, user-actionable explanation. It includes the URL for
 *   download findings and never includes credentials (catalog commands carry
 *   none by construction).
 */
data class InstallPolicyFinding(
    val violation: InstallPolicyViolation,
    val location: String,
    val detail: String
)

/** Whether a policy finding is reported only or also rejects the command. */
enum class InstallPolicyMode {
    /** Report findings; keep the command. Production uses this mode. */
    LENIENT,

    /** Report findings and skip the offending command/node. For catalog CI. */
    STRICT
}

object InstallCommandPolicy {

    private val URL = Regex("""https?://[^\s'"<>|;)]+""")

    /** Fetch tools that can write to stdout (`curl -s ...`, `wget -qO- ...`). */
    private val FETCH = Regex("""\b(?:curl|wget)\b""")

    /** Interpreters that execute stdin/a script. */
    private val INTERPRETERS = setOf(
        "bash", "sh", "zsh", "dash", "ksh", "ash", "fish", "python", "python3", "perl", "ruby"
    )

    /** Hash tools whose presence can verify a downloaded artifact. */
    private val HASH_TOOL = Regex("""\b(?:sha256sum|sha512sum|b2sum)\b""")

    /** A digest literal (sha256 = 64, sha512 = 128; short forms rejected). */
    private val HEX_DIGEST = Regex("""\b[0-9a-fA-F]{64,128}\b""")

    /** A version-like path token: 1.2, v2.1.0, 2024.2.1, 2024-02-29. */
    private val VERSION_TOKEN = Regex("""(?<![0-9A-Za-z])[vV]?\d+(?:[.-]\d+){1,3}(?![0-9A-Za-z])""")

    /** A long commit hash is an immutable pin even without a dotted version. */
    private val COMMIT_TOKEN = Regex("""\b[0-9a-fA-F]{12,40}\b""")

    /** Hosts that are redirects/aliases by design and resolve to a moving target. */
    private val MUTABLE_HOSTS = setOf(
        "aka.ms", "bit.ly", "tinyurl.com", "goo.gl", "t.co", "ow.ly"
    )

    /** Path segments that name a moving channel instead of a fixed artifact. */
    private val MUTABLE_SEGMENTS = setOf(
        "latest", "stable", "current", "nightly", "edge", "canary", "head"
    )

    /**
     * Inspect one catalog command string. Returns an empty list for a command
     * that is not a remote download (including package-manager installs whose
     * only `curl`/`wget` mention is a package name).
     */
    fun inspect(command: String, location: String): List<InstallPolicyFinding> {
        val urls = URL.findAll(command).map { it.value }.toList()
        if (urls.isEmpty()) return emptyList()
        if (!FETCH.containsMatchIn(command)) return emptyList()

        val findings = mutableListOf<InstallPolicyFinding>()
        val pipedToInterpreter = pipesToInterpreter(command)
        val checksum = hasChecksum(command)

        if (pipedToInterpreter && !(checksum && urls.all(::isPinnedUrl))) {
            findings += InstallPolicyFinding(
                violation = InstallPolicyViolation.PIPE_TO_INTERPRETER,
                location = location,
                detail = "remote fetch is piped into an interpreter without a pinned URL " +
                    "and a sha256/sha512 digest in the same command"
            )
        }

        if (!checksum) {
            findings += InstallPolicyFinding(
                violation = InstallPolicyViolation.DOWNLOAD_WITHOUT_CHECKSUM,
                location = location,
                detail = "download has no sha256/sha512 digest in the command: " +
                    urls.joinToString(", ")
            )
        }

        urls.filterNot(::isPinnedUrl).takeIf { it.isNotEmpty() }?.let { unpinned ->
            findings += InstallPolicyFinding(
                violation = InstallPolicyViolation.UNPINNED_DOWNLOAD_URL,
                location = location,
                detail = "download URL is not version-pinned: " +
                    unpinned.joinToString(", ")
            )
        }

        return findings
    }

    /**
     * True when a fetch's output is executed by an interpreter, either through
     * a shell pipe or process substitution.
     */
    fun pipesToInterpreter(command: String): Boolean {
        // curl … | bash / | sudo bash / | sh -s -- …
        val segments = command.split('|')
        for (index in 0 until segments.size - 1) {
            val left = segments[index]
            if (!FETCH.containsMatchIn(left) || !URL.containsMatchIn(left)) continue
            val right = segments[index + 1].trimStart()
            val normalized = right.removePrefix("sudo ").trimStart()
            val firstWord = normalized
                .substringBefore(' ')
                .substringBefore(';')
                .substringBefore('\n')
                .trim()
                .substringAfterLast('/')
            if (firstWord in INTERPRETERS) return true
        }
        // bash <(curl …), source <(wget …), eval "$(curl …)"
        val substitution = Regex(
            """\b(?:${INTERPRETERS.joinToString("|")}|source|eval)\b[^\n;]*?""" +
                """(?:<\(|\$\()\s*(?:curl|wget)\b"""
        )
        return substitution.containsMatchIn(command)
    }

    /**
     * True when the command carries a digest literal AND a hash tool that can
     * consume it. A hash without a digest (or `sha256sum -c` alone) does not
     * count: the digest must live in the catalog asset.
     */
    fun hasChecksum(command: String): Boolean =
        HASH_TOOL.containsMatchIn(command) && HEX_DIGEST.containsMatchIn(command)

    /**
     * Conservative URL pin check. Unversioned paths and known redirect hosts
     * are treated as mutable; this intentionally prefers a false warning over
     * a false "pinned" claim.
     */
    fun isPinnedUrl(url: String): Boolean {
        val withoutScheme = url.substringAfter("://", url)
        val authority = withoutScheme.substringBefore('/').substringBefore('?').lowercase()
        if (authority in MUTABLE_HOSTS) return false
        if (MUTABLE_HOSTS.any { authority.endsWith(".$it") }) return false

        val path = withoutScheme.substringAfter('/', "")
            .substringBefore('?')
            .substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it.lowercase() in MUTABLE_SEGMENTS }) return false
        if (segments.any { segment ->
                segment.lowercase().substringBefore('.').let { it in MUTABLE_SEGMENTS }
            }
        ) {
            return false
        }

        return VERSION_TOKEN.containsMatchIn(path) || COMMIT_TOKEN.containsMatchIn(path)
    }
}
