package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.core.filesystem.RootfsPathGuard
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest

/**
 * explicit file ownership.
 *
 * The categories are ordered. The first matching rule wins:
 *
 *  1. an exact Linexa-managed path (or an entry in a closed managed directory);
 *  2. user data (`/home`, `/root`);
 *  3. mutable runtime state (`/tmp`, `/run`, `/var/log`, ...);
 *  4. documented exclusions (`/proc`, `/sys`, `/dev`, `.linexa`);
 *  5. a path listed by the Debian package database (`*.list`);
 *  6. the v1 system baseline (`/etc` files and the critical executable list);
 *  7. everything else, explicitly excluded as outside the v1 baseline.
 *
 * Step 5 is the package-manager compatibility boundary. A legitimate
 * `apt install` changes files owned by dpkg and the dpkg database itself; the
 * verifier reports that as an informational package-database change, never as
 * RootFS corruption.
 */
class RootfsOwnershipClassifier(
    private val policy: OwnershipPolicy,
    private val dpkg: DpkgOwnershipIndex?
) {

    data class Classification(
        val category: FileCategory,
        val reason: String,
        val skipSubtree: Boolean = false
    )

    fun classify(path: String, type: EntryType): Classification {
        val normalized = normalize(path)
        if (policy.linexaManagedPaths.any { normalized == it }) {
            return Classification(FileCategory.LINEXA_MANAGED, "linexa-managed path")
        }
        if (policy.closedManagedDirectories.any { normalized == it || normalized.startsWith("$it/") }) {
            return Classification(FileCategory.LINEXA_MANAGED, "closed managed directory")
        }
        if (policy.userDataRoots.any { isUnder(normalized, it) }) {
            return Classification(FileCategory.USER_DATA, "user data", skipSubtree = true)
        }
        if (policy.mutableRuntimeRoots.any { isUnder(normalized, it) }) {
            return Classification(FileCategory.MUTABLE_RUNTIME, "mutable runtime state", skipSubtree = true)
        }
        if (policy.excludedRoots.any { isUnder(normalized, it) }) {
            return Classification(FileCategory.EXCLUDED, "documented exclusion", skipSubtree = true)
        }
        if (type == EntryType.SPECIAL) {
            return Classification(FileCategory.EXCLUDED, "special file (not content-verifiable)")
        }
        if (dpkg?.owns(normalized) == true) {
            return Classification(FileCategory.PACKAGE_MANAGED, "owned by the dpkg database")
        }
        if (policy.criticalSystemPaths.any { normalized == it }) {
            return Classification(FileCategory.SYSTEM_BASELINE, "critical system path")
        }
        if (normalized == "etc" || normalized.startsWith("etc/")) {
            return Classification(FileCategory.SYSTEM_BASELINE, "system configuration baseline")
        }
        if (type == EntryType.DIRECTORY && policy.packageManager == PackageManagerKind.DPKG &&
            normalized in PACKAGE_MANAGER_ROOTS
        ) {
            return Classification(
                FileCategory.PACKAGE_MANAGED,
                "package-manager root",
                skipSubtree = true
            )
        }
        return Classification(
            FileCategory.EXCLUDED,
            "outside the v1 baseline; package database owns installed payloads"
        )
    }

    fun isClosedManagedDirectory(path: String): Boolean {
        val normalized = normalize(path)
        return policy.closedManagedDirectories.any { normalized == it }
    }

    companion object {
        val PACKAGE_MANAGER_ROOTS = setOf(
            "usr", "bin", "sbin", "lib", "lib32", "lib64", "opt", "srv"
        )

        fun normalize(path: String): String =
            path.trim().trimStart('/').trimEnd('/')

        fun isUnder(path: String, root: String): Boolean =
            path == root || path.startsWith("$root/")
    }
}

/**
 * A read-only view of the Debian package database.
 *
 * Ownership comes from the per-package `.list` files under
 * `var/lib/dpkg/info`; the fingerprint includes
 * `var/lib/dpkg/status` and a digest of the list-file index. Reading is
 * NOFOLLOW and never traverses a symlinked `info` directory.
 */
class DpkgOwnershipIndex private constructor(
    private val ownedPaths: Set<String>,
    val packageCount: Int,
    val installedPackageCount: Int,
    val statusSha256: String?,
    val statusSize: Long?,
    val infoIndexSha256: String?,
    val listFileCount: Int,
    val missingListFiles: Int,
    val complete: Boolean,
    val statusStates: Map<String, Int>
) {

    fun owns(path: String): Boolean = path in ownedPaths

    fun fingerprint(): PackageDatabaseFingerprint = PackageDatabaseFingerprint(
        manager = "dpkg",
        statusSha256 = statusSha256,
        statusSize = statusSize,
        packageCount = packageCount,
        installedPackageCount = installedPackageCount,
        infoIndexSha256 = infoIndexSha256,
        listFileCount = listFileCount,
        missingListFiles = missingListFiles,
        complete = complete,
        statusStates = statusStates.map { (state, count) -> PackageStateCount(state, count) }
    )

    companion object {
        const val STATUS_PATH = "var/lib/dpkg/status"
        const val INFO_PATH = "var/lib/dpkg/info"

        fun load(rootfs: File): DpkgOwnershipIndex? {
            // Every component is resolved through the guard. A
            // symlinked var/lib/dpkg must not make the verifier read a status
            // database outside the guest rootfs.
            val status = RootfsFileObserver.resolveHostPath(rootfs, STATUS_PATH) ?: return null
            if (!Files.isRegularFile(status, LinkOption.NOFOLLOW_LINKS)) return null
            val info = RootfsFileObserver.resolveHostPath(rootfs, INFO_PATH) ?: return null
            if (Files.isSymbolicLink(info) ||
                !Files.isDirectory(info, LinkOption.NOFOLLOW_LINKS)
            ) {
                return null
            }

            val statusBytes = runCatching { Files.readAllBytes(status) }.getOrNull() ?: return null
            val stanzas = parseStatus(statusBytes)
            val packageNames = stanzas.mapNotNull { it.packageName }
            val installed = stanzas.filter { it.status.contains("installed") }
            val states = stanzas.groupingBy { it.status }.eachCount()

            val owned = HashSet<String>(64 * 1024)
            val listFiles = info.toFile().listFiles()
                ?.filter {
                    it.isFile &&
                        !Files.isSymbolicLink(it.toPath()) &&
                        it.name.endsWith(".list")
                }
                .orEmpty()
                .sortedBy { it.name }
            var unsafeLists = 0
            val indexDigest = MessageDigest.getInstance("SHA-256")
            listFiles.forEach { list ->
                val bytes = runCatching { Files.readAllBytes(list.toPath()) }.getOrNull()
                if (bytes == null) {
                    unsafeLists++
                    return@forEach
                }
                indexDigest.update(list.name.toByteArray(Charsets.UTF_8))
                indexDigest.update(0.toByte())
                indexDigest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
                indexDigest.update(0.toByte())
                indexDigest.update(RootfsManifestCodec.sha256(bytes).toByteArray(Charsets.UTF_8))
                indexDigest.update('\n'.code.toByte())
                String(bytes, Charsets.UTF_8).lineSequence().forEach { raw ->
                    val normalized = raw.trim().trimStart('/')
                    if (normalized.isNotEmpty() &&
                        normalized != "." &&
                        normalized != ".." &&
                        !normalized.startsWith("../") &&
                        normalized.indexOf('\u0000') < 0
                    ) {
                        owned += normalized
                    }
                }
            }

            val listNames = listFiles.map { it.name }.toHashSet()
            val missing = installed.count { stanza ->
                val name = stanza.packageName ?: return@count false
                listNames.none { it == "$name.list" || it.startsWith("$name:") && it.endsWith(".list") }
            }
            val complete = unsafeLists == 0 && missing == 0
            return DpkgOwnershipIndex(
                ownedPaths = owned,
                packageCount = packageNames.size,
                installedPackageCount = installed.size,
                statusSha256 = RootfsManifestCodec.sha256(statusBytes),
                statusSize = statusBytes.size.toLong(),
                infoIndexSha256 = indexDigest.digest().toHex(),
                listFileCount = listFiles.size,
                missingListFiles = missing,
                complete = complete,
                statusStates = states
            )
        }

        private data class Stanza(val packageName: String?, val status: String)

        private fun parseStatus(bytes: ByteArray): List<Stanza> {
            val stanzas = mutableListOf<Stanza>()
            var packageName: String? = null
            var status = ""
            fun flush() {
                if (packageName != null || status.isNotEmpty()) {
                    stanzas += Stanza(packageName, status)
                }
                packageName = null
                status = ""
            }
            String(bytes, Charsets.UTF_8).lineSequence().forEach { line ->
                if (line.isBlank()) {
                    flush()
                } else if (line.startsWith("Package:")) {
                    packageName = line.substringAfter(':').trim()
                } else if (line.startsWith("Status:")) {
                    status = line.substringAfter(':').trim()
                }
            }
            flush()
            return stanzas
        }

        private fun ByteArray.toHex(): String =
            joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/** Filesystem facts recorded for one entry. All reads are NOFOLLOW. */
data class ObservedFile(
    val path: String,
    val type: EntryType,
    val mode: String?,
    val uid: Int?,
    val gid: Int?,
    val size: Long?,
    val linkTarget: String?,
    val specialKind: SpecialFileKind?,
    val fileKey: String?,
    val linkCount: Int?,
    val readable: Boolean = true,
    val note: String? = null,
    /**
     * Host path whose *ancestors* were resolved through [RootfsPathGuard].
     * The final component is not followed. Content hashing must use this path,
     * never `rootfs.resolve(relativePath)`, so a replaced ancestor symlink
     * cannot redirect a read outside the guest rootfs.
     */
    val hostPath: Path? = null
)

object RootfsFileObserver {

    /**
     * Resolves [relativePath] to a host path while expanding every ancestor
     * through the guard. The final component is returned as a link
     * itself (not followed) so callers can lstat it with `NOFOLLOW_LINKS`.
     *
     * Returns null when the path is unsafe, an ancestor escapes the rootfs, an
     * ancestor is not a directory, or the parent is missing.
     */
    fun resolveHostPath(rootfs: File, relativePath: String): Path? {
        val root = RootfsPathGuard.canonicalRoot(rootfs) ?: return null
        val normalized = RootfsOwnershipClassifier.normalize(relativePath)
        if (normalized.isEmpty() || !RootfsManifestCodec.isSafeRelativePath(normalized)) {
            return null
        }
        val segments = normalized.split('/')
        val parentText = segments.dropLast(1).joinToString("/")
        val parent = if (parentText.isEmpty()) {
            root
        } else {
            val resolution = RootfsPathGuard.resolveGuestPath(
                rootfs = rootfs,
                guestPath = "/$parentText",
                rejectDotDot = true,
                allowFinalSymlink = true
            )
            if (resolution !is RootfsPathGuard.Resolution.Inside ||
                !resolution.isDirectory
            ) {
                return null
            }
            resolution.resolvedPath
        }
        val candidate = parent.resolve(segments.last()).normalize()
        return candidate.takeIf { it.startsWith(root) }
    }

    fun observe(rootfs: File, relativePath: String): ObservedFile? {
        val normalized = RootfsOwnershipClassifier.normalize(relativePath)
        val path = resolveHostPath(rootfs, normalized) ?: return null
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            return null
        }
        val unixMode = unixInt(path, "mode")
        val uid = unixInt(path, "uid")
        val gid = unixInt(path, "gid")
        val nlink = unixInt(path, "nlink")
        val type = when {
            attrs.isSymbolicLink -> EntryType.SYMLINK
            attrs.isDirectory -> EntryType.DIRECTORY
            attrs.isRegularFile -> EntryType.FILE
            attrs.isOther -> EntryType.SPECIAL
            else -> EntryType.SPECIAL
        }
        val linkTarget = if (type == EntryType.SYMLINK) {
            runCatching { Files.readSymbolicLink(path).toString() }.getOrNull()
        } else {
            null
        }
        val specialKind = if (type == EntryType.SPECIAL) specialKind(unixMode) else null
        val mode = modeString(path, unixMode)
        return ObservedFile(
            path = normalized,
            type = type,
            mode = mode,
            uid = uid,
            gid = gid,
            size = if (type == EntryType.FILE || type == EntryType.HARD_LINK) attrs.size() else null,
            linkTarget = linkTarget,
            specialKind = specialKind,
            fileKey = attrs.fileKey()?.toString(),
            linkCount = nlink,
            hostPath = path
        )
    }

    fun modeString(path: Path, unixMode: Int?): String? {
        if (unixMode != null) return "%04o".format(unixMode and 0x0FFF)
        return try {
            val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
            "%04o".format(permissionsToMode(permissions))
        } catch (_: Exception) {
            null
        }
    }

    private fun unixInt(path: Path, attribute: String): Int? = try {
        (Files.getAttribute(path, "unix:$attribute", LinkOption.NOFOLLOW_LINKS) as? Number)?.toInt()
    } catch (_: Exception) {
        null
    }

    private fun specialKind(mode: Int?): SpecialFileKind {
        if (mode == null) return SpecialFileKind.OTHER
        return when (mode and 0xF000) {
            0x1000 -> SpecialFileKind.FIFO
            0x2000 -> SpecialFileKind.DEVICE
            0xC000 -> SpecialFileKind.SOCKET
            else -> SpecialFileKind.OTHER
        }
    }

    private fun permissionsToMode(permissions: Set<PosixFilePermission>): Int {
        var mode = 0
        if (PosixFilePermission.OWNER_READ in permissions) mode = mode or 0x100
        if (PosixFilePermission.OWNER_WRITE in permissions) mode = mode or 0x80
        if (PosixFilePermission.OWNER_EXECUTE in permissions) mode = mode or 0x40
        if (PosixFilePermission.GROUP_READ in permissions) mode = mode or 0x20
        if (PosixFilePermission.GROUP_WRITE in permissions) mode = mode or 0x10
        if (PosixFilePermission.GROUP_EXECUTE in permissions) mode = mode or 0x8
        if (PosixFilePermission.OTHERS_READ in permissions) mode = mode or 0x4
        if (PosixFilePermission.OTHERS_WRITE in permissions) mode = mode or 0x2
        if (PosixFilePermission.OTHERS_EXECUTE in permissions) mode = mode or 0x1
        return mode
    }
}
