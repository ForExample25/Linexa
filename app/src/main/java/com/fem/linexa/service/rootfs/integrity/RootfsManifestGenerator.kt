package com.fem.linexa.service.rootfs.integrity

import com.fem.linexa.core.filesystem.RootfsPathGuard
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant

/**
 * Captures a deterministic manifest v1 for an installed rootfs.
 *
 * The scan is deliberately bounded. It does **not** hash every file in a
 * multi-gigabyte distribution: package payloads are represented by the dpkg
 * database fingerprint, user data is out of scope, mutable runtime state is
 * recorded by type/mode only, and the content hashes cover Linexa-managed
 * files, `/etc` files not owned by dpkg, and a small critical executable list.
 * The limits are part of the policy and are recorded in the manifest.
 */
class RootfsManifestGenerator(
    private val clock: () -> Long = System::currentTimeMillis,
    private val createdBy: String = "linexa-phase2"
) {

    data class Request(
        val workspaceId: String,
        val rootfs: File,
        val generationId: String,
        val distribution: DistributionIdentity,
        val provenance: ImageProvenance,
        val policy: OwnershipPolicy = OwnershipPolicy.debianDefault()
    )

    sealed interface Result {
        data class Success(
            val manifest: RootfsManifest,
            val warnings: List<String>
        ) : Result

        data class Failure(val reason: String) : Result
    }

    fun generate(request: Request): Result {
        if (!RootfsManifestCodec.isSafeWorkspaceId(request.workspaceId)) {
            return Result.Failure("workspace id is not safe")
        }
        if (!RootfsManifestCodec.isSafeGenerationId(request.generationId)) {
            return Result.Failure("generation id is not safe")
        }
        val root = RootfsPathGuard.canonicalRoot(request.rootfs)
            ?: return Result.Failure("rootfs is not a readable real directory")

        val policy = request.policy.canonicalized()
        val dpkg = if (policy.packageManager == PackageManagerKind.DPKG) {
            DpkgOwnershipIndex.load(request.rootfs)
        } else {
            null
        }
        val classifier = RootfsOwnershipClassifier(policy, dpkg)
        val warnings = mutableListOf<String>()
        val entries = mutableListOf<ManifestEntry>()
        val exclusions = mutableListOf<ExclusionRecord>()
        val hardLinkKeys = mutableMapOf<String, HardLinkState>()
        val hardLinkEntryIndexes = mutableMapOf<String, MutableList<Int>>()
        var coverageComplete = true
        var totalHashedBytes = 0L
        var truncated = false
        var hardLinkCounter = 0

        if (policy.packageManager == PackageManagerKind.DPKG && dpkg == null) {
            coverageComplete = false
            warnings += "dpkg database is missing or unreadable; package ownership is incomplete"
        } else if (dpkg != null && !dpkg.complete) {
            coverageComplete = false
            warnings += "dpkg database is incomplete (${dpkg.missingListFiles} missing list file(s))"
        }

        fun addEntry(entry: ManifestEntry): Boolean {
            if (entries.size >= policy.maxManifestEntries) {
                truncated = true
                coverageComplete = false
                warnings += "manifest entry limit (${policy.maxManifestEntries}) reached"
                return false
            }
            entries += entry
            return true
        }

        fun addSkippedDirectory(observed: ObservedFile, classification: RootfsOwnershipClassifier.Classification) {
            addEntry(
                ManifestEntry(
                    path = observed.path,
                    category = classification.category,
                    type = EntryType.DIRECTORY,
                    mode = observed.mode,
                    uid = observed.uid,
                    gid = observed.gid,
                    note = classification.reason
                )
            )
            exclusions += ExclusionRecord(
                observed.path,
                classification.category,
                classification.reason
            )
        }

        val visitor = object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (truncated) return FileVisitResult.TERMINATE
                if (dir == root) return FileVisitResult.CONTINUE
                val rel = relative(root, dir) ?: return FileVisitResult.SKIP_SUBTREE
                if (rel.isEmpty()) return FileVisitResult.CONTINUE
                val observed = RootfsFileObserver.observe(request.rootfs, rel)
                    ?: run {
                        coverageComplete = false
                        warnings += "directory '$rel' could not be observed"
                        return FileVisitResult.SKIP_SUBTREE
                    }
                val classification = classifier.classify(rel, EntryType.DIRECTORY)
                if (classification.skipSubtree || rel in SKIP_SUBTREES) {
                    addSkippedDirectory(observed, classification)
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (!addEntry(
                        ManifestEntry(
                            path = rel,
                            category = classification.category,
                            type = EntryType.DIRECTORY,
                            mode = observed.mode,
                            uid = observed.uid,
                            gid = observed.gid,
                            note = classification.reason
                        )
                    )
                ) {
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (truncated) return FileVisitResult.TERMINATE
                val rel = relative(root, file) ?: return FileVisitResult.CONTINUE
                if (rel.isEmpty()) return FileVisitResult.CONTINUE
                val observed = RootfsFileObserver.observe(request.rootfs, rel)
                    ?: run {
                        coverageComplete = false
                        warnings += "file '$rel' could not be observed"
                        return FileVisitResult.CONTINUE
                    }
                if (observed.type == EntryType.SPECIAL) {
                    exclusions += ExclusionRecord(
                        rel,
                        FileCategory.EXCLUDED,
                        "special file (${observed.specialKind ?: SpecialFileKind.OTHER})"
                    )
                    return FileVisitResult.CONTINUE
                }
                val classification = classifier.classify(rel, observed.type)
                if (classification.category == FileCategory.EXCLUDED) {
                    exclusions += ExclusionRecord(rel, classification.category, classification.reason)
                    return FileVisitResult.CONTINUE
                }

                var type = observed.type
                var sha: String? = null
                var contentHashed = false
                var hardLinkGroup: String? = null
                var size = observed.size
                if (observed.type == EntryType.FILE) {
                    val key = observed.fileKey
                    val linkCount = observed.linkCount ?: 1
                    if (key != null && linkCount > 1) {
                        type = EntryType.HARD_LINK
                        hardLinkCounter++
                        val state = hardLinkKeys[key]
                        if (state == null) {
                            val hashed = hashObserved(observed, policy.maxHashedFileBytes)
                            when (hashed) {
                                is HashResult.Hashed -> {
                                    sha = hashed.sha256
                                    contentHashed = true
                                    totalHashedBytes += hashed.bytes
                                }
                                is HashResult.TooLarge -> {
                                    coverageComplete = false
                                    warnings += "hard-linked file '$rel' exceeds the hash size limit"
                                }
                                is HashResult.Failure -> {
                                    coverageComplete = false
                                    warnings += "hard-linked file '$rel' could not be hashed: ${hashed.reason}"
                                }
                            }
                            hardLinkKeys[key] = HardLinkState(
                                groupKey = key,
                                sha256 = sha,
                                contentHashed = contentHashed
                            )
                        } else {
                            sha = state.sha256
                            contentHashed = state.contentHashed
                        }
                        hardLinkGroup = key
                        hardLinkEntryIndexes.getOrPut(key) { mutableListOf() }.add(entries.size)
                    } else if (observed.size != null && observed.size > policy.maxHashedFileBytes) {
                        coverageComplete = false
                        warnings += "file '$rel' exceeds the hash size limit and is metadata-only"
                    } else {
                        when (val hashed = hashObserved(observed, policy.maxHashedFileBytes)) {
                            is HashResult.Hashed -> {
                                sha = hashed.sha256
                                contentHashed = true
                                totalHashedBytes += hashed.bytes
                            }
                            is HashResult.TooLarge -> {
                                coverageComplete = false
                                warnings += "file '$rel' grew past the hash size limit during capture"
                            }
                            is HashResult.Failure -> {
                                coverageComplete = false
                                warnings += "file '$rel' could not be hashed: ${hashed.reason}"
                            }
                        }
                    }
                }

                val note = buildString {
                    append(classification.reason)
                    if (observed.type == EntryType.SYMLINK) {
                        val safety = symlinkSafety(request.rootfs, rel)
                        if (safety != null) {
                            append("; ")
                            append(safety)
                            warnings += "symlink '$rel': $safety"
                        }
                    }
                }
                if (!addEntry(
                        ManifestEntry(
                            path = rel,
                            category = classification.category,
                            type = type,
                            mode = observed.mode,
                            uid = observed.uid,
                            gid = observed.gid,
                            size = size,
                            sha256 = sha,
                            linkTarget = observed.linkTarget,
                            hardLinkGroup = hardLinkGroup,
                            specialKind = observed.specialKind,
                            contentHashed = contentHashed,
                            note = note
                        )
                    )
                ) {
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                val rel = relative(root, file) ?: file.toString()
                coverageComplete = false
                warnings += "could not visit '$rel': ${exc.message}"
                return FileVisitResult.CONTINUE
            }
        }

        try {
            Files.walkFileTree(root, visitor)
        } catch (e: Exception) {
            return Result.Failure("rootfs scan failed: ${e.message}")
        }

        // Deterministic hard-link group labels: sorted by the smallest path in
        // each group, not by filesystem walk order.
        val groupLabels = hardLinkEntryIndexes.entries
            .sortedBy { (_, indexes) -> indexes.minOfOrNull { entries[it].path } ?: "" }
            .mapIndexed { index, (key, _) -> key to "h${index + 1}" }
            .toMap()
        if (groupLabels.isNotEmpty()) {
            for (i in entries.indices) {
                val entry = entries[i]
                if (entry.type == EntryType.HARD_LINK && entry.hardLinkGroup != null) {
                    entries[i] = entry.copy(hardLinkGroup = groupLabels[entry.hardLinkGroup])
                }
            }
        }
        if (hardLinkCounter > 0) {
            // The key map is only used for discovery; release it before the
            // manifest is built.
            hardLinkKeys.clear()
        }

        // Critical paths are checked even when their parent package root was
        // skipped. A package-owned critical executable is recorded metadata-
        // only, so deletion/type changes are still visible.
        policy.criticalSystemPaths.forEach { critical ->
            if (entries.none { it.path == critical }) {
                val observed = RootfsFileObserver.observe(request.rootfs, critical) ?: return@forEach
                if (observed.type == EntryType.SPECIAL) return@forEach
                val classification = classifier.classify(critical, observed.type)
                addEntry(
                    ManifestEntry(
                        path = critical,
                        category = classification.category,
                        type = observed.type,
                        mode = observed.mode,
                        uid = observed.uid,
                        gid = observed.gid,
                        size = observed.size,
                        linkTarget = observed.linkTarget,
                        specialKind = observed.specialKind,
                        contentHashed = false,
                        note = "critical path; ${classification.reason}"
                    )
                )
            }
        }

        if (policy.packageManager == PackageManagerKind.DPKG) {
            val statusPath = DpkgOwnershipIndex.STATUS_PATH
            if (entries.none { it.path == statusPath }) {
                RootfsFileObserver.observe(request.rootfs, statusPath)?.let { observed ->
                    addEntry(
                        ManifestEntry(
                            path = statusPath,
                            category = FileCategory.PACKAGE_MANAGED,
                            type = observed.type,
                            mode = observed.mode,
                            uid = observed.uid,
                            gid = observed.gid,
                            size = observed.size,
                            contentHashed = false,
                            note = "dpkg status database; content changes are informational"
                        )
                    )
                }
            }
        }

        val createdAt = Instant.ofEpochMilli(clock()).toString()
        val baseline = FilesystemBaseline(
            entries = entries,
            exclusions = exclusions,
            packageDatabase = dpkg?.fingerprint(),
            coverageComplete = coverageComplete,
            coverageWarnings = warnings,
            totalHashedBytes = totalHashedBytes
        )
        val manifest = RootfsManifest(
            manifestId = deterministicManifestId(
                request.workspaceId,
                request.generationId,
                createdAt,
                RootfsManifestCodec.policySha256(policy)
            ),
            generationId = request.generationId,
            workspaceId = request.workspaceId,
            createdAt = createdAt,
            createdBy = createdBy,
            distribution = request.distribution.copy(
                id = request.distribution.id.trim(),
                name = request.distribution.name.trim(),
                version = request.distribution.version?.trim(),
                codename = request.distribution.codename?.trim(),
                architecture = request.distribution.architecture.trim()
            ),
            provenance = request.provenance,
            ownershipPolicy = policy,
            baseline = baseline,
            validation = ValidationMetadata(
                ownershipPolicySha256 = RootfsManifestCodec.policySha256(policy),
                coverageComplete = coverageComplete,
                notes = listOf(
                    "bounded v1 baseline: Linexa-managed, /etc, critical paths, dpkg fingerprint"
                )
            )
        ).canonicalized()
        return Result.Success(manifest, warnings.distinct().sorted())
    }

    private data class HardLinkState(
        val groupKey: String,
        val sha256: String?,
        val contentHashed: Boolean
    )

    private sealed interface HashResult {
        data class Hashed(val sha256: String, val bytes: Long) : HashResult
        object TooLarge : HashResult
        data class Failure(val reason: String) : HashResult
    }

    private fun hashObserved(observed: ObservedFile, maxBytes: Long): HashResult {
        val path = observed.hostPath
            ?: return HashResult.Failure("path could not be resolved inside the rootfs")
        return hashFile(path, maxBytes)
    }

    private fun hashFile(path: Path, maxBytes: Long): HashResult {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            Files.newInputStream(
                path,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS
            ).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return HashResult.TooLarge
                    digest.update(buffer, 0, read)
                }
            }
            HashResult.Hashed(digest.digest().toHex(), total)
        } catch (e: Exception) {
            HashResult.Failure(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun symlinkSafety(rootfs: File, relativePath: String): String? {
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = "/$relativePath",
            rejectDotDot = true,
            allowFinalSymlink = true
        )
        return when (resolution) {
            is RootfsPathGuard.Resolution.Inside -> null
            is RootfsPathGuard.Resolution.Rejected -> "unsafe target: ${resolution.reason}"
        }
    }

    private fun relative(root: Path, path: Path): String? = try {
        root.relativize(path).toString().replace(File.separatorChar, '/')
    } catch (_: Exception) {
        null
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun deterministicManifestId(
        workspaceId: String,
        generationId: String,
        createdAt: String,
        policySha256: String
    ): String = "man-" + RootfsManifestCodec.sha256Hex(
        "$workspaceId|$generationId|$createdAt|$policySha256"
    ).take(32)

    companion object {
        /**
         * Directories whose contents are outside the bounded v1 baseline.
         * They are still recorded as directory entries (type/mode), and their
         * category/reason is documented in the exclusion list.
         */
        val SKIP_SUBTREES = setOf(
            "proc",
            "sys",
            "dev",
            "home",
            "root",
            "lost+found",
            ".linexa",
            "usr",
            "bin",
            "sbin",
            "lib",
            "lib32",
            "lib64",
            "opt",
            "srv",
            "tmp",
            "run",
            "var/tmp",
            "var/cache",
            "var/log",
            "var/lib/dpkg",
            "var/lib/apt",
            "var/lib/systemd"
        )
    }
}
