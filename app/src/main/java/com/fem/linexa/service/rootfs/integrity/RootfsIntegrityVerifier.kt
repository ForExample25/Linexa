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
 * structured RootFS verification.
 *
 * The verifier never returns a bare boolean. Every outcome is one of the seven
 * levels from the mission, with the generation id, timestamp, differences,
 * affected categories, a reason, and explicit recovery/launch permissions.
 *
 * ## Symlink policy
 *
 * Every path is resolved through [RootfsPathGuard] before it is read. A
 * symlinked ancestor that leaves the rootfs is rejected, and the final
 * component is read with `NOFOLLOW_LINKS`; the verifier never follows a
 * manifest entry's symlink to hash the target. Symlink entries compare the
 * raw target string and separately check that the target resolves inside the
 * rootfs. Cycles are detected by the guard's hop limit.
 */
class RootfsIntegrityVerifier(
    private val store: RootfsIntegrityStore,
    private val clock: () -> Long = System::currentTimeMillis
) {

    data class Options(
        val verifyContent: Boolean = true,
        val checkAddedManagedFiles: Boolean = true,
        val maxHashedFileBytes: Long = OwnershipPolicy.DEFAULT_MAX_HASHED_FILE_BYTES
    )

    sealed interface Result {
        data class Success(val verification: RootfsVerification) : Result
        data class Failure(val reason: String) : Result
    }

    fun verify(
        workspaceId: String,
        rootfs: File,
        options: Options = Options()
    ): Result {
        val started = System.nanoTime()
        val verifiedAt = Instant.ofEpochMilli(clock()).toString()
        val root = RootfsPathGuard.canonicalRoot(rootfs)
        if (root == null) {
            return Result.Success(
                baseResult(
                    level = VerificationLevel.INCOMPLETE,
                    workspaceId = workspaceId,
                    generationId = null,
                    verifiedAt = verifiedAt,
                    differences = listOf(
                        difference(
                            DifferenceKind.ROOTFS_MISSING,
                            null,
                            null,
                            DifferenceSeverity.CRITICAL,
                            "rootfs is missing or is not a real directory"
                        )
                    ),
                    reason = "rootfs is missing",
                    launchPermitted = false,
                    recoveryPermitted = false,
                    trustedBaseline = false,
                    started = started
                )
            )
        }

        val generationManager = RootfsGenerationManager(store, clock)
        val generation = generationManager.read(workspaceId)
        val generationId = (generation as? GenerationRead.Valid)?.record?.generationId

        when (val read = store.readManifest()) {
            is RootfsIntegrityStore.ManifestRead.Missing -> {
                val legacy = generation is GenerationRead.Missing
                val empty = isEmptyRootfs(root)
                val level = when {
                    empty -> VerificationLevel.INCOMPLETE
                    legacy -> VerificationLevel.LEGACY_UNMANAGED
                    else -> VerificationLevel.MANIFEST_MISSING
                }
                val reason = when {
                    empty -> "rootfs is empty; no manifest can be captured"
                    legacy -> "no manifest or generation record; workspace is legacy-unmanaged"
                    else -> "a generation record exists but the manifest is missing"
                }
                return Result.Success(
                    baseResult(
                        level = level,
                        workspaceId = workspaceId,
                        generationId = generationId,
                        verifiedAt = verifiedAt,
                        differences = emptyList(),
                        reason = reason,
                        launchPermitted = !empty,
                        recoveryPermitted = false,
                        trustedBaseline = false,
                        started = started
                    )
                )
            }

            is RootfsIntegrityStore.ManifestRead.Unreadable ->
                return invalidResult(
                    workspaceId,
                    generationId,
                    verifiedAt,
                    "manifest is unreadable: ${read.reason}",
                    DifferenceKind.MANIFEST_CORRUPT,
                    started
                )

            is RootfsIntegrityStore.ManifestRead.Unsupported ->
                return Result.Success(
                    baseResult(
                        level = VerificationLevel.VERIFICATION_UNSUPPORTED,
                        workspaceId = workspaceId,
                        generationId = generationId,
                        verifiedAt = verifiedAt,
                        differences = listOf(
                            difference(
                                DifferenceKind.UNSUPPORTED_SCHEMA,
                                null,
                                null,
                                DifferenceSeverity.WARNING,
                                read.reason
                            )
                        ),
                        reason = read.reason,
                        launchPermitted = true,
                        recoveryPermitted = false,
                        trustedBaseline = false,
                        started = started
                    )
                )

            is RootfsIntegrityStore.ManifestRead.Invalid ->
                return invalidResult(
                    workspaceId,
                    generationId,
                    verifiedAt,
                    "manifest is invalid: ${read.reason}",
                    DifferenceKind.MANIFEST_CORRUPT,
                    started
                )

            is RootfsIntegrityStore.ManifestRead.Valid -> {
                val manifest = read.manifest
                if (manifest.workspaceId != workspaceId) {
                    return Result.Success(
                        baseResult(
                            level = VerificationLevel.INCOMPLETE,
                            workspaceId = workspaceId,
                            generationId = manifest.generationId,
                            verifiedAt = verifiedAt,
                            differences = listOf(
                                difference(
                                    DifferenceKind.GENERATION_MISMATCH,
                                    null,
                                    null,
                                    DifferenceSeverity.CRITICAL,
                                    "manifest belongs to workspace '${manifest.workspaceId}', not '$workspaceId'"
                                )
                            ),
                            reason = "manifest/workspace identity mismatch",
                            launchPermitted = true,
                            recoveryPermitted = false,
                            trustedBaseline = false,
                            started = started
                        )
                    )
                }
                val canonical = RootfsManifestCodec.encode(manifest)
                if (!canonical.contentEquals(read.bytes)) {
                    return invalidResult(
                        workspaceId,
                        manifest.generationId,
                        verifiedAt,
                        "manifest bytes are not canonical; the file was edited or corrupted",
                        DifferenceKind.NON_CANONICAL,
                        started
                    )
                }
                when (val anchor = store.readAnchor()) {
                    is RootfsIntegrityStore.AnchorRead.Missing ->
                        return invalidResult(
                            workspaceId,
                            manifest.generationId,
                            verifiedAt,
                            "manifest anchor is missing; the manifest cannot be trusted",
                            DifferenceKind.ANCHOR_MISSING,
                            started
                        )
                    is RootfsIntegrityStore.AnchorRead.Invalid ->
                        return invalidResult(
                            workspaceId,
                            manifest.generationId,
                            verifiedAt,
                            "manifest anchor is invalid: ${anchor.reason}",
                            DifferenceKind.ANCHOR_MISMATCH,
                            started
                        )
                    is RootfsIntegrityStore.AnchorRead.Valid -> {
                        if (anchor.anchor.workspaceId != workspaceId ||
                            anchor.anchor.generationId != manifest.generationId ||
                            anchor.anchor.manifestSha256 != read.sha256 ||
                            anchor.anchor.manifestSize != read.bytes.size.toLong()
                        ) {
                            return invalidResult(
                                workspaceId,
                                manifest.generationId,
                                verifiedAt,
                                "manifest digest or identity does not match its anchor",
                                DifferenceKind.ANCHOR_MISMATCH,
                                started
                            )
                        }
                    }
                }
                if (generation !is GenerationRead.Valid) {
                    val reason = when (generation) {
                        is GenerationRead.Missing -> "generation record is missing"
                        is GenerationRead.Corrupt -> "generation record is corrupt: ${generation.reason}"
                        is GenerationRead.Mismatch ->
                            "generation record belongs to workspace '${generation.actualWorkspaceId}'"
                        is GenerationRead.Valid -> "generation record is not usable"
                    }
                    return Result.Success(
                        baseResult(
                            level = VerificationLevel.INCOMPLETE,
                            workspaceId = workspaceId,
                            generationId = manifest.generationId,
                            verifiedAt = verifiedAt,
                            differences = listOf(
                                difference(
                                    DifferenceKind.GENERATION_MISMATCH,
                                    null,
                                    null,
                                    DifferenceSeverity.CRITICAL,
                                    reason
                                )
                            ),
                            reason = reason,
                            launchPermitted = true,
                            recoveryPermitted = false,
                            trustedBaseline = false,
                            started = started
                        )
                    )
                }
                if (generation.record.generationId != manifest.generationId ||
                    generation.record.manifestSha256 != read.sha256
                ) {
                    return Result.Success(
                        baseResult(
                            level = VerificationLevel.INCOMPLETE,
                            workspaceId = workspaceId,
                            generationId = manifest.generationId,
                            verifiedAt = verifiedAt,
                            differences = listOf(
                                difference(
                                    DifferenceKind.GENERATION_MISMATCH,
                                    null,
                                    null,
                                    DifferenceSeverity.CRITICAL,
                                    "generation record does not bind this manifest digest"
                                )
                            ),
                            reason = "generation/manifest binding mismatch",
                            launchPermitted = true,
                            recoveryPermitted = false,
                            trustedBaseline = false,
                            started = started
                        )
                    )
                }
                if (generation.record.status == GenerationStatus.PENDING ||
                    generation.record.status == GenerationStatus.FAILED
                ) {
                    return Result.Success(
                        baseResult(
                            level = VerificationLevel.INCOMPLETE,
                            workspaceId = workspaceId,
                            generationId = manifest.generationId,
                            verifiedAt = verifiedAt,
                            differences = listOf(
                                difference(
                                    DifferenceKind.GENERATION_MISMATCH,
                                    null,
                                    null,
                                    DifferenceSeverity.WARNING,
                                    "generation is ${generation.record.status}"
                                )
                            ),
                            reason = "generation is not active (${generation.record.status})",
                            launchPermitted = true,
                            recoveryPermitted = false,
                            trustedBaseline = false,
                            started = started
                        )
                    )
                }
                return Result.Success(
                    verifyEntries(
                        workspaceId = workspaceId,
                        rootfs = rootfs,
                        manifest = manifest,
                        generation = generation.record,
                        verifiedAt = verifiedAt,
                        options = options,
                        started = started
                    )
                )
            }
        }
    }

    private fun verifyEntries(
        workspaceId: String,
        rootfs: File,
        manifest: RootfsManifest,
        generation: GenerationRecord,
        verifiedAt: String,
        options: Options,
        started: Long
    ): RootfsVerification {
        val differences = mutableListOf<IntegrityDifference>()
        var coverageComplete = manifest.baseline.coverageComplete
        val observedByPath = HashMap<String, ObservedFile?>()
        val policy = manifest.ownershipPolicy
        val maxBytes = minOf(policy.maxHashedFileBytes, options.maxHashedFileBytes)

        fun observe(path: String): ObservedFile? =
            observedByPath.getOrPut(path) { RootfsFileObserver.observe(rootfs, path) }

        val packageCurrent = if (policy.packageManager == PackageManagerKind.DPKG) {
            DpkgOwnershipIndex.load(rootfs)
        } else {
            null
        }
        var packageDatabaseChanged = false
        if (policy.packageManager == PackageManagerKind.DPKG) {
            val baselineFingerprint = manifest.baseline.packageDatabase
            if (baselineFingerprint == null || packageCurrent == null) {
                coverageComplete = false
                differences += difference(
                    DifferenceKind.PACKAGE_METADATA_MISSING,
                    DpkgOwnershipIndex.STATUS_PATH,
                    FileCategory.PACKAGE_MANAGED,
                    DifferenceSeverity.WARNING,
                    if (packageCurrent == null) {
                        "dpkg database is missing or unreadable"
                    } else {
                        "manifest has no dpkg fingerprint"
                    }
                )
            } else {
                val currentFingerprint = packageCurrent.fingerprint()
                packageDatabaseChanged = currentFingerprint.statusSha256 != baselineFingerprint.statusSha256 ||
                    currentFingerprint.infoIndexSha256 != baselineFingerprint.infoIndexSha256 ||
                    currentFingerprint.packageCount != baselineFingerprint.packageCount ||
                    currentFingerprint.listFileCount != baselineFingerprint.listFileCount ||
                    currentFingerprint.complete != baselineFingerprint.complete
                if (packageDatabaseChanged) {
                    differences += difference(
                        DifferenceKind.PACKAGE_DATABASE_CHANGED,
                        DpkgOwnershipIndex.STATUS_PATH,
                        FileCategory.PACKAGE_MANAGED,
                        DifferenceSeverity.INFO,
                        "dpkg database changed; package payload changes are expected and are not corruption"
                    )
                }
                if (!currentFingerprint.complete) {
                    coverageComplete = false
                    differences += difference(
                        DifferenceKind.PACKAGE_METADATA_MISSING,
                        DpkgOwnershipIndex.INFO_PATH,
                        FileCategory.PACKAGE_MANAGED,
                        DifferenceSeverity.WARNING,
                        "dpkg ownership metadata is incomplete"
                    )
                }
            }
        }

        manifest.baseline.entries.forEach { entry ->
            val observed = observe(entry.path)
            if (entry.category == FileCategory.PACKAGE_MANAGED && packageDatabaseChanged) {
                // A legitimate package operation may add, remove, replace, or
                // chmod a package-owned file; the dpkg database is the
                // authority for this category. An escaping symlink is still a
                // containment problem and is reported even when the database
                // changed.
                if (observed != null && observed.type == EntryType.SYMLINK) {
                    when (val safety = symlinkSafety(rootfs, entry.path)) {
                        is SymlinkSafety.Unsafe -> differences += difference(
                            safety.kind,
                            entry.path,
                            entry.category,
                            DifferenceSeverity.CRITICAL,
                            safety.reason
                        )
                        is SymlinkSafety.Broken -> differences += difference(
                            DifferenceKind.BROKEN_SYMLINK,
                            entry.path,
                            entry.category,
                            DifferenceSeverity.WARNING,
                            safety.reason
                        )
                        SymlinkSafety.Safe -> Unit
                    }
                }
                return@forEach
            }
            if (observed == null) {
                if (entry.category == FileCategory.MUTABLE_RUNTIME ||
                    entry.category == FileCategory.USER_DATA ||
                    entry.category == FileCategory.EXCLUDED
                ) {
                    return@forEach
                }
                differences += difference(
                    DifferenceKind.MISSING_MANAGED_FILE,
                    entry.path,
                    entry.category,
                    DifferenceSeverity.CRITICAL,
                    "managed path is missing"
                )
                return@forEach
            }

            if (observed.type != entry.type &&
                !(entry.type == EntryType.HARD_LINK && observed.type == EntryType.FILE)
            ) {
                differences += difference(
                    DifferenceKind.FILE_TYPE_CHANGED,
                    entry.path,
                    entry.category,
                    DifferenceSeverity.CRITICAL,
                    "expected ${entry.type}, found ${observed.type}"
                )
                return@forEach
            }

            if (entry.type == EntryType.SYMLINK) {
                if (observed.linkTarget != entry.linkTarget) {
                    differences += difference(
                        DifferenceKind.SYMLINK_TARGET_CHANGED,
                        entry.path,
                        entry.category,
                        DifferenceSeverity.CRITICAL,
                        "expected target '${entry.linkTarget}', found '${observed.linkTarget}'"
                    )
                }
                when (val safety = symlinkSafety(rootfs, entry.path)) {
                    is SymlinkSafety.Unsafe -> differences += difference(
                        safety.kind,
                        entry.path,
                        entry.category,
                        DifferenceSeverity.CRITICAL,
                        safety.reason
                    )
                    is SymlinkSafety.Broken -> differences += difference(
                        DifferenceKind.BROKEN_SYMLINK,
                        entry.path,
                        entry.category,
                        DifferenceSeverity.WARNING,
                        safety.reason
                    )
                    SymlinkSafety.Safe -> Unit
                }
                return@forEach
            }

            // mutable runtime state, user data and documented
            // exclusions are observed for type and symlink containment only.
            // Content and mode are deliberately NOT compared — the runtime
            // rewrites /etc/hosts and /etc/resolv.conf on every start, and
            // user data is mutable by definition. This check must come before
            // content hashing: capture records a digest for forensics, but a
            // differing digest in these categories is not a baseline
            // violation.
            if (entry.category == FileCategory.MUTABLE_RUNTIME ||
                entry.category == FileCategory.USER_DATA ||
                entry.category == FileCategory.EXCLUDED
            ) {
                return@forEach
            }

            if (entry.type == EntryType.FILE || entry.type == EntryType.HARD_LINK) {
                if (entry.contentHashed && options.verifyContent) {
                    if (observed.size != null && observed.size > maxBytes) {
                        coverageComplete = false
                        differences += difference(
                            DifferenceKind.UNVERIFIED_CONTENT,
                            entry.path,
                            entry.category,
                            DifferenceSeverity.WARNING,
                            "file exceeds the verification hash limit"
                        )
                    } else {
                        val hostPath = observed.hostPath
                        when (
                            val hashed = if (hostPath == null) {
                                FileHash.Failure("path could not be resolved inside the rootfs")
                            } else {
                                hashFile(hostPath, maxBytes)
                            }
                        ) {
                            is FileHash.Hashed -> {
                                if (hashed.sha256 != entry.sha256) {
                                    differences += difference(
                                        DifferenceKind.MODIFIED_MANAGED_FILE,
                                        entry.path,
                                        entry.category,
                                        DifferenceSeverity.CRITICAL,
                                        "content digest differs"
                                    )
                                }
                            }
                            is FileHash.TooLarge -> {
                                coverageComplete = false
                                differences += difference(
                                    DifferenceKind.UNVERIFIED_CONTENT,
                                    entry.path,
                                    entry.category,
                                    DifferenceSeverity.WARNING,
                                    "file grew past the verification hash limit"
                                )
                            }
                            is FileHash.Failure -> {
                                coverageComplete = false
                                differences += difference(
                                    DifferenceKind.UNREADABLE_PATH,
                                    entry.path,
                                    entry.category,
                                    DifferenceSeverity.WARNING,
                                    "content could not be read: ${hashed.reason}"
                                )
                            }
                        }
                    }
                }
                if (entry.type == EntryType.HARD_LINK) {
                    if ((observed.linkCount ?: 1) <= 1) {
                        differences += difference(
                            DifferenceKind.HARD_LINK_CHANGED,
                            entry.path,
                            entry.category,
                            DifferenceSeverity.CRITICAL,
                            "hard link no longer has multiple names"
                        )
                    }
                }
            }

            if (entry.mode != null && observed.mode != null && entry.mode != observed.mode) {
                differences += difference(
                    DifferenceKind.PERMISSION_CHANGED,
                    entry.path,
                    entry.category,
                    DifferenceSeverity.CRITICAL,
                    "expected mode ${entry.mode}, found ${observed.mode}"
                )
            }
            if (policy.compareOwnership) {
                if (entry.uid != null && observed.uid != null && entry.uid != observed.uid) {
                    differences += difference(
                        DifferenceKind.OWNERSHIP_CHANGED,
                        entry.path,
                        entry.category,
                        DifferenceSeverity.WARNING,
                        "uid changed from ${entry.uid} to ${observed.uid}"
                    )
                }
                if (entry.gid != null && observed.gid != null && entry.gid != observed.gid) {
                    differences += difference(
                        DifferenceKind.OWNERSHIP_CHANGED,
                        entry.path,
                        entry.category,
                        DifferenceSeverity.WARNING,
                        "gid changed from ${entry.gid} to ${observed.gid}"
                    )
                }
            }
        }

        // Hard-link identity: all members of a recorded group must still share
        // one inode. Content equality alone is not enough.
        manifest.baseline.entries
            .filter { it.type == EntryType.HARD_LINK && it.hardLinkGroup != null }
            .groupBy { it.hardLinkGroup }
            .forEach { (group, members) ->
                val keys = members.mapNotNull { observe(it.path)?.fileKey }.distinct()
                if (keys.size > 1 || (keys.isEmpty() && members.isNotEmpty())) {
                    differences += difference(
                        DifferenceKind.HARD_LINK_CHANGED,
                        members.first().path,
                        members.first().category,
                        DifferenceSeverity.CRITICAL,
                        "hard-link group '$group' no longer shares one inode"
                    )
                }
            }

        // Special files are recorded only as exclusions; they are never opened.
        // Their presence and kind are still checked so a FIFO replaced by a
        // regular file (or vice versa) is visible instead of silently ignored.
        manifest.baseline.exclusions
            .filter { it.reason.startsWith(SPECIAL_FILE_REASON_PREFIX) }
            .forEach { exclusion ->
                val expectedKind = exclusion.reason
                    .removePrefix(SPECIAL_FILE_REASON_PREFIX)
                    .substringBefore(')')
                    .trim()
                val observed = observe(exclusion.path)
                val actualKind = observed
                    ?.takeIf { it.type == EntryType.SPECIAL }
                    ?.specialKind
                    ?.name
                if (actualKind == null || actualKind != expectedKind) {
                    differences += difference(
                        DifferenceKind.SPECIAL_FILE_CHANGED,
                        exclusion.path,
                        FileCategory.EXCLUDED,
                        DifferenceSeverity.CRITICAL,
                        "expected special file $expectedKind, found " +
                            (observed?.type?.name ?: "nothing")
                    )
                }
            }

        if (options.checkAddedManagedFiles) {
            policy.closedManagedDirectories.forEach { dir ->
                val resolution = RootfsPathGuard.resolveGuestPath(
                    rootfs,
                    "/$dir",
                    rejectDotDot = true,
                    allowFinalSymlink = false
                )
                if (resolution !is RootfsPathGuard.Resolution.Inside ||
                    !resolution.existed ||
                    !resolution.isDirectory
                ) {
                    return@forEach
                }
                val known = manifest.baseline.entries.mapTo(HashSet()) { it.path }
                val base = resolution.resolvedPath
                try {
                    Files.walkFileTree(
                        base,
                        object : SimpleFileVisitor<Path>() {
                            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                                val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                                val full = if (rel.isEmpty()) dir else "$dir/$rel"
                                if (full !in known) {
                                    differences += difference(
                                        DifferenceKind.ADDED_MANAGED_FILE,
                                        full,
                                        FileCategory.LINEXA_MANAGED,
                                        DifferenceSeverity.CRITICAL,
                                        "unexpected file in closed managed directory"
                                    )
                                }
                                return FileVisitResult.CONTINUE
                            }
                        }
                    )
                } catch (_: Exception) {
                    coverageComplete = false
                    differences += difference(
                        DifferenceKind.UNREADABLE_PATH,
                        dir,
                        FileCategory.LINEXA_MANAGED,
                        DifferenceSeverity.WARNING,
                        "closed managed directory could not be scanned"
                    )
                }
            }
        }

        val critical = differences.any { it.severity == DifferenceSeverity.CRITICAL }
        val level = when {
            critical -> VerificationLevel.MODIFIED
            !coverageComplete -> VerificationLevel.INCOMPLETE
            else -> VerificationLevel.VALID
        }
        val unsafeSymlink = differences.any {
            it.kind == DifferenceKind.EXTERNAL_SYMLINK ||
                it.kind == DifferenceKind.CYCLIC_SYMLINK ||
                it.kind == DifferenceKind.UNSAFE_PATH
        }
        val recoveryPermitted = level == VerificationLevel.VALID ||
            (level == VerificationLevel.MODIFIED && !unsafeSymlink)
        val trusted = level == VerificationLevel.VALID &&
            coverageComplete &&
            !generation.legacy
        val reason = when (level) {
            VerificationLevel.VALID -> "manifest and generation match; no managed changes detected"
            VerificationLevel.MODIFIED -> "managed content differs from the manifest"
            VerificationLevel.INCOMPLETE -> "verification could not cover every managed path"
            else -> "unexpected verification level"
        }
        return baseResult(
            level = level,
            workspaceId = workspaceId,
            generationId = manifest.generationId,
            verifiedAt = verifiedAt,
            differences = differences,
            reason = reason,
            launchPermitted = true,
            recoveryPermitted = recoveryPermitted,
            trustedBaseline = trusted,
            started = started,
            packageDatabaseChanged = packageDatabaseChanged,
            coverageComplete = coverageComplete,
            manifestSchemaVersion = manifest.schemaVersion,
            legacy = generation.legacy
        )
    }

    private fun invalidResult(
        workspaceId: String,
        generationId: String?,
        verifiedAt: String,
        reason: String,
        kind: DifferenceKind,
        started: Long
    ): Result = Result.Success(
        baseResult(
            level = VerificationLevel.MANIFEST_INVALID,
            workspaceId = workspaceId,
            generationId = generationId,
            verifiedAt = verifiedAt,
            differences = listOf(
                difference(kind, null, null, DifferenceSeverity.CRITICAL, reason)
            ),
            reason = reason,
            launchPermitted = true,
            recoveryPermitted = false,
            trustedBaseline = false,
            started = started
        )
    )

    private fun baseResult(
        level: VerificationLevel,
        workspaceId: String,
        generationId: String?,
        verifiedAt: String,
        differences: List<IntegrityDifference>,
        reason: String,
        launchPermitted: Boolean,
        recoveryPermitted: Boolean,
        trustedBaseline: Boolean,
        started: Long,
        packageDatabaseChanged: Boolean = false,
        coverageComplete: Boolean = false,
        manifestSchemaVersion: Int? = null,
        legacy: Boolean = false
    ): RootfsVerification {
        val categories = differences
            .mapNotNull { it.category }
            .groupingBy { it }
            .eachCount()
        return RootfsVerification(
            level = level,
            workspaceId = workspaceId,
            generationId = generationId,
            verifiedAt = verifiedAt,
            differences = differences,
            affectedCategories = categories,
            reason = reason,
            recoveryPermitted = recoveryPermitted,
            launchPermitted = launchPermitted,
            trustedBaseline = trustedBaseline,
            packageDatabaseChanged = packageDatabaseChanged,
            coverageComplete = coverageComplete,
            manifestSchemaVersion = manifestSchemaVersion,
            legacy = legacy,
            durationMs = (System.nanoTime() - started) / 1_000_000L
        )
    }

    private companion object {
        const val SPECIAL_FILE_REASON_PREFIX = "special file ("
    }

    private fun difference(
        kind: DifferenceKind,
        path: String?,
        category: FileCategory?,
        severity: DifferenceSeverity,
        detail: String
    ) = IntegrityDifference(kind, path, category, severity, detail)

    private sealed interface SymlinkSafety {
        object Safe : SymlinkSafety
        data class Broken(val reason: String) : SymlinkSafety
        data class Unsafe(val kind: DifferenceKind, val reason: String) : SymlinkSafety
    }

    private fun symlinkSafety(rootfs: File, relativePath: String): SymlinkSafety {
        val resolution = RootfsPathGuard.resolveGuestPath(
            rootfs = rootfs,
            guestPath = "/$relativePath",
            rejectDotDot = true,
            allowFinalSymlink = true
        )
        return when (resolution) {
            is RootfsPathGuard.Resolution.Rejected -> {
                val kind = if (resolution.reason.contains("hop", ignoreCase = true)) {
                    DifferenceKind.CYCLIC_SYMLINK
                } else {
                    DifferenceKind.EXTERNAL_SYMLINK
                }
                SymlinkSafety.Unsafe(kind, resolution.reason)
            }
            is RootfsPathGuard.Resolution.Inside -> {
                if (!resolution.existed) {
                    SymlinkSafety.Broken("symlink target does not exist")
                } else {
                    SymlinkSafety.Safe
                }
            }
        }
    }

    private sealed interface FileHash {
        data class Hashed(val sha256: String) : FileHash
        object TooLarge : FileHash
        data class Failure(val reason: String) : FileHash
    }

    private fun hashFile(path: Path, maxBytes: Long): FileHash = try {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            FileHash.Failure("path is not a regular file")
        } else {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var tooLarge = false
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
                    if (total > maxBytes) {
                        tooLarge = true
                        break
                    }
                    digest.update(buffer, 0, read)
                }
            }
            if (tooLarge) FileHash.TooLarge else FileHash.Hashed(digest.digest().toHex())
        }
    } catch (e: Exception) {
        FileHash.Failure(e.message ?: e.javaClass.simpleName)
    }

    private fun isEmptyRootfs(root: Path): Boolean = try {
        Files.newDirectoryStream(root).use { !it.iterator().hasNext() }
    } catch (_: Exception) {
        false
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

enum class VerificationLevel {
    MANIFEST_MISSING,
    MANIFEST_INVALID,
    LEGACY_UNMANAGED,
    VALID,
    MODIFIED,
    INCOMPLETE,
    VERIFICATION_UNSUPPORTED
}

enum class DifferenceKind {
    MISSING_MANAGED_FILE,
    MODIFIED_MANAGED_FILE,
    ADDED_MANAGED_FILE,
    SYMLINK_TARGET_CHANGED,
    BROKEN_SYMLINK,
    FILE_TYPE_CHANGED,
    PERMISSION_CHANGED,
    OWNERSHIP_CHANGED,
    HARD_LINK_CHANGED,
    SPECIAL_FILE_CHANGED,
    UNSAFE_PATH,
    EXTERNAL_SYMLINK,
    CYCLIC_SYMLINK,
    PACKAGE_DATABASE_CHANGED,
    PACKAGE_METADATA_MISSING,
    UNREADABLE_PATH,
    UNVERIFIED_CONTENT,
    MANIFEST_CORRUPT,
    NON_CANONICAL,
    ANCHOR_MISSING,
    ANCHOR_MISMATCH,
    UNSUPPORTED_SCHEMA,
    GENERATION_MISMATCH,
    ROOTFS_MISSING
}

enum class DifferenceSeverity {
    CRITICAL,
    WARNING,
    INFO
}

data class IntegrityDifference(
    val kind: DifferenceKind,
    val path: String?,
    val category: FileCategory?,
    val severity: DifferenceSeverity,
    val detail: String
)

data class RootfsVerification(
    val level: VerificationLevel,
    val workspaceId: String,
    val generationId: String?,
    val verifiedAt: String,
    val differences: List<IntegrityDifference>,
    val affectedCategories: Map<FileCategory, Int>,
    val reason: String,
    val recoveryPermitted: Boolean,
    val launchPermitted: Boolean,
    val trustedBaseline: Boolean,
    val packageDatabaseChanged: Boolean,
    val coverageComplete: Boolean,
    val manifestSchemaVersion: Int?,
    val legacy: Boolean,
    val durationMs: Long
) {
    val isTrusted: Boolean get() = level == VerificationLevel.VALID && trustedBaseline
}
