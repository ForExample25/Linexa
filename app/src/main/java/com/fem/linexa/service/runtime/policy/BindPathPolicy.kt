package com.fem.linexa.service.runtime.policy

import com.fem.linexa.domain.workspace.BindMount
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * The single custom-bind validator for PRoot launches (ADR-43,).
 *
 * Only one host root is allowed initially: `{externalFilesDir}/shared`, the
 * same directory the Shared Storage feature exposes. Every source is
 * canonicalized with [Path.toRealPath], which resolves symlinks, so a path
 * that is lexically inside the allowed root but links outside it is rejected.
 * `..`, the filesystem root, app-private storage, the workspaces tree,
 * system roots, sockets/special files and credential paths are rejected
 * explicitly. A rejection is a typed [LaunchDiagnostic]; it never becomes a
 * PRoot `-b` token.
 *
 * This class performs filesystem I/O by design (it must prove the source
 * exists and canonicalizes where it points). It is called from the launch
 * policy factory on an IO dispatcher, not from [PRootLauncher].
 */
class BindPathPolicy(
    allowedBindRoot: File?,
    appPrivateRoots: List<File> = emptyList(),
    workspacesRoot: File? = null
) {

    private val allowedBindRoot: Path? = allowedBindRoot?.toPath()
    private val appPrivateRoots: List<Path> = appPrivateRoots.map { it.toPath() }
    private val workspacesRoot: Path? = workspacesRoot?.toPath()

    /**
     * Validate [binds] in order. The first valid bind for a guest destination
     * wins; a later duplicate is reported and skipped. One invalid bind never
     * discards a different valid bind.
     */
    fun validate(binds: List<BindMount>): BindValidationResult {
        val accepted = ArrayList<BindMount>(binds.size)
        val diagnostics = ArrayList<LaunchDiagnostic>()
        val acceptedGuests = HashSet<String>(binds.size)
        val allowedCanonical = allowedBindRoot?.let(::canonicalOrNull)
        val allowedRaw = allowedBindRoot?.normalize()

        binds.forEachIndexed { index, bind ->
            val source = validateSource(
                raw = bind.host,
                index = index,
                allowedCanonical = allowedCanonical,
                allowedRaw = allowedRaw
            )
            if (source.diagnostic != null) {
                // Carry the guest destination so a user can find the offending
                // entry in `config.yaml`. The host path itself is never echoed;
                // only the non-reversible [LaunchDiagnostic.sourceRef] is.
                diagnostics += source.diagnostic.copy(
                    guestPath = bind.guest.trim()
                        .take(MAX_DIAGNOSTIC_GUEST_LENGTH)
                        .ifBlank { null }
                )
                return@forEachIndexed
            }

            val guest = validateGuest(bind.guest, index)
            if (guest.diagnostic != null) {
                diagnostics += guest.diagnostic
                return@forEachIndexed
            }

            val normalizedGuest = guest.normalized!!
            if (!acceptedGuests.add(normalizedGuest)) {
                diagnostics += LaunchDiagnostic(
                    code = LaunchDiagnosticCode.BIND_DUPLICATE_GUEST,
                    severity = LaunchDiagnosticSeverity.DEGRADED,
                    bindIndex = index,
                    guestPath = normalizedGuest,
                    sourceRef = sourceRef(bind.host)
                )
                return@forEachIndexed
            }

            accepted += BindMount(
                host = source.canonical!!.toString(),
                guest = normalizedGuest
            )
        }

        return BindValidationResult(accepted = accepted, diagnostics = diagnostics)
    }

    private data class SourceResult(
        val canonical: Path?,
        val diagnostic: LaunchDiagnostic?
    )

    private fun validateSource(
        raw: String,
        index: Int,
        allowedCanonical: Path?,
        allowedRaw: Path?
    ): SourceResult {
        fun reject(code: LaunchDiagnosticCode): SourceResult = SourceResult(
            canonical = null,
            diagnostic = LaunchDiagnostic(
                code = code,
                severity = LaunchDiagnosticSeverity.DEGRADED,
                bindIndex = index,
                sourceRef = sourceRef(raw)
            )
        )

        if (raw.isBlank()) return reject(LaunchDiagnosticCode.BIND_SOURCE_EMPTY)
        // A colon would be parsed by PRoot as the host:guest separator. The
        // config parser already rejects whitespace; keep the same discipline
        // here so a later config source cannot smuggle an ambiguous token.
        if (raw.any { it == '\u0000' || it.isWhitespace() || it == ':' }) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_INVALID)
        }

        val path = try {
            Paths.get(raw)
        } catch (_: InvalidPathException) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_INVALID)
        }
        if (!path.isAbsolute) return reject(LaunchDiagnosticCode.BIND_SOURCE_NOT_ABSOLUTE)
        if (path.any { it.toString() == ".." }) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_TRAVERSAL)
        }

        val normalized = path.normalize()
        if (normalized.nameCount == 0 || normalized.toString() == "/") {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT)
        }

        val canonical = try {
            normalized.toRealPath()
        } catch (_: IOException) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_MISSING)
        } catch (_: SecurityException) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_INVALID)
        }

        // A socket/FIFO/device is never a valid bind source for this feature.
        // `toRealPath` already followed symlinks, so this checks the target.
        if (!Files.isDirectory(canonical) && !Files.isRegularFile(canonical)) {
            return reject(LaunchDiagnosticCode.BIND_SOURCE_SPECIAL_FILE)
        }

        if (allowedCanonical == null) {
            // The one allowed root is absent/unreadable. No custom source can
            // be proven to be inside it, so the whole feature fails closed
            // instead of falling back to a broader classification.
            return reject(LaunchDiagnosticCode.BIND_SOURCE_ALLOWLIST_UNAVAILABLE)
        }

        if (canonical.startsWith(allowedCanonical)) {
            val relative = allowedCanonical.relativize(canonical)
            if (hasCredentialSegment(relative)) {
                return reject(LaunchDiagnosticCode.BIND_SOURCE_CREDENTIAL)
            }
            return SourceResult(canonical = canonical, diagnostic = null)
        }

        // The raw path was lexically inside the allowed root but canonicalization
        // landed elsewhere: a symlink escaped the allowlist.
        val code = if (allowedRaw != null && normalized.startsWith(allowedRaw)) {
            LaunchDiagnosticCode.BIND_SOURCE_SYMLINK_ESCAPE
        } else {
            classifyOutsideAllowed(canonical)
        }
        return reject(code)
    }

    private data class GuestResult(
        val normalized: String?,
        val diagnostic: LaunchDiagnostic?
    )

    private fun validateGuest(raw: String, index: Int): GuestResult {
        fun reject(code: LaunchDiagnosticCode): GuestResult = GuestResult(
            normalized = null,
            diagnostic = LaunchDiagnostic(
                code = code,
                severity = LaunchDiagnosticSeverity.DEGRADED,
                bindIndex = index,
                guestPath = raw.take(MAX_DIAGNOSTIC_GUEST_LENGTH)
            )
        )

        if (raw.isBlank()) return reject(LaunchDiagnosticCode.BIND_GUEST_INVALID)
        if (raw.any { it == '\u0000' || it.isWhitespace() || it == ':' }) {
            return reject(LaunchDiagnosticCode.BIND_GUEST_INVALID)
        }

        val path = try {
            Paths.get(raw)
        } catch (_: InvalidPathException) {
            return reject(LaunchDiagnosticCode.BIND_GUEST_INVALID)
        }
        if (!path.isAbsolute) return reject(LaunchDiagnosticCode.BIND_GUEST_INVALID)
        if (path.any { it.toString() == ".." }) {
            return reject(LaunchDiagnosticCode.BIND_GUEST_INVALID)
        }

        val normalized = path.normalize()
        if (normalized.nameCount == 0 || normalized.toString() == "/") {
            return reject(LaunchDiagnosticCode.BIND_GUEST_RESERVED)
        }
        val value = normalized.toString()
        if (isReservedGuest(value)) {
            return reject(LaunchDiagnosticCode.BIND_GUEST_RESERVED)
        }
        return GuestResult(normalized = value, diagnostic = null)
    }

    private fun classifyOutsideAllowed(canonical: Path): LaunchDiagnosticCode {
        val workspaces = workspacesRoot?.let(::canonicalOrNull)
        if (workspaces != null && canonical.startsWith(workspaces)) {
            return LaunchDiagnosticCode.BIND_SOURCE_OTHER_WORKSPACE
        }
        if (appPrivateRoots.any { root -> canonicalOrNull(root)?.let { canonical.startsWith(it) } == true }) {
            return LaunchDiagnosticCode.BIND_SOURCE_APP_PRIVATE
        }
        if (isDeniedSystemRoot(canonical)) {
            return LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT
        }
        return LaunchDiagnosticCode.BIND_SOURCE_OUTSIDE_ALLOWED_ROOT
    }

    private fun isDeniedSystemRoot(canonical: Path): Boolean {
        val relative = canonical.root?.relativize(canonical) ?: return true
        if (relative.nameCount == 0) return true
        return relative.getName(0).toString() in DENIED_TOP_LEVEL_ROOTS
    }

    private fun isReservedGuest(guest: String): Boolean =
        RESERVED_GUEST_ROOTS.any { root -> guest == root || guest.startsWith("$root/") }

    private fun hasCredentialSegment(relative: Path): Boolean {
        for (index in 0 until relative.nameCount) {
            val name = relative.getName(index).toString().lowercase()
            if (name in CREDENTIAL_DIRECTORY_NAMES || name in CREDENTIAL_FILE_NAMES) return true
            if (CREDENTIAL_SUFFIXES.any { suffix -> name.endsWith(suffix) }) return true
        }
        return false
    }

    private fun canonicalOrNull(path: Path): Path? = try {
        path.toRealPath()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /** A stable, non-reversible reference for a source path. */
    fun sourceRef(raw: String): String = sourceRefFor(raw)

    companion object {
        private const val MAX_DIAGNOSTIC_GUEST_LENGTH = 200

        /**
         * The top-level host roots a guest may never receive through a custom
         * bind. The allowed root is checked first, so the app's own
         * `{externalFilesDir}/shared` path is not caught by `/storage`/`/data`.
         */
        private val DENIED_TOP_LEVEL_ROOTS: Set<String> = setOf(
            "data",
            "storage",
            "sdcard",
            "mnt",
            "system",
            "apex",
            "vendor",
            "product",
            "odm",
            "proc",
            "sys",
            "dev",
            "run",
            "root",
            "etc",
            "tmp"
        )

        /** Launch-owned guest mount points; a custom bind must not replace them. */
        private val RESERVED_GUEST_ROOTS: List<String> = listOf(
            "/proc",
            "/sys",
            "/dev",
            "/run",
            "/mnt/shared"
        )

        private val CREDENTIAL_DIRECTORY_NAMES: Set<String> = setOf(
            ".ssh",
            ".gnupg",
            ".aws",
            ".kube",
            ".docker",
            ".password-store"
        )

        private val CREDENTIAL_FILE_NAMES: Set<String> = setOf(
            "id_rsa",
            "id_dsa",
            "id_ecdsa",
            "id_ed25519",
            "authorized_keys",
            "known_hosts",
            "credentials",
            "secrets",
            ".netrc",
            ".git-credentials",
            "keystore",
            "truststore",
            "master.key"
        )

        private val CREDENTIAL_SUFFIXES: List<String> = listOf(
            ".pem",
            ".key",
            ".p12",
            ".pfx",
            ".jks",
            ".keystore",
            ".kdbx"
        )

        /**
         * Short SHA-256 reference (12 hex chars). Stable for correlation, but
         * not reversible into the absolute path in a log or health detail.
         */
        fun sourceRefFor(raw: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
            return buildString(12) {
                for (index in 0 until 6) {
                    val value = digest[index].toInt() and 0xFF
                    append(HEX[value ushr 4])
                    append(HEX[value and 0x0F])
                }
            }
        }

        private const val HEX = "0123456789abcdef"
    }
}

/** The accepted binds plus one typed diagnostic per rejected bind. */
data class BindValidationResult(
    val accepted: List<BindMount>,
    val diagnostics: List<LaunchDiagnostic>
)
