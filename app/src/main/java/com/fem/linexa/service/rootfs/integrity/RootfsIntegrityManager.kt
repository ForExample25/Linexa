package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.time.Instant

/**
 * one facade for every generation-identity transition.
 *
 * The manager is deliberately constructed per workspace:
 *
 * ```
 * RootfsIntegrityManager(fileManager.getWorkspaceBasePath(workspaceId))
 * ```
 *
 * It keeps `{workspace}/.linexa/` as the only state directory. Nothing in the
 * manager writes inside the guest-visible `rootfs/`.
 *
 * ## Ordering
 *
 * A capture archives the current manifest, creates a `PENDING` generation,
 * scans the tree, writes the manifest + anchor, and only then commits the
 * generation. A crash at any point leaves either the previous generation
 * intact or a `PENDING`/`FAILED` record that verification reports as
 * `INCOMPLETE` — never a half-written baseline that is silently trusted.
 */
class RootfsIntegrityManager(
    val workspaceBase: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newGenerationId: () -> String = { "gen-" + secureRandomHex() }
) {

    val store = RootfsIntegrityStore(workspaceBase)
    private val generations = RootfsGenerationManager(store, clock, newGenerationId)
    private val generator = RootfsManifestGenerator(clock)
    private val verifier = RootfsIntegrityVerifier(store, clock)
    val journal = TransactionJournal(store, clock)

    data class CaptureRequest(
        val workspaceId: String,
        val rootfs: File,
        val distribution: DistributionIdentity,
        val provenance: ImageProvenance,
        val source: GenerationSource,
        val policy: OwnershipPolicy = OwnershipPolicy.debianDefault(),
        /**
         * Allows a workspace id change (duplication/restoration). Only
         * [adoptRestoredWorkspace] sets this.
         */
        val allowWorkspaceAdoption: Boolean = false,
        /**
         * Re-checks, under the operation lock, that no manifest or generation
         * exists. [migrateLegacy] sets this so two concurrent migrations
         * cannot both adopt a legacy workspace.
         */
        val requireLegacy: Boolean = false,
        val note: String? = null
    )

    sealed interface CaptureResult {
        data class Success(
            val generation: GenerationRecord,
            val manifestSha256: String,
            val warnings: List<String>,
            val level: VerificationLevel
        ) : CaptureResult

        data class Failure(
            val reason: String,
            val generationId: String? = null
        ) : CaptureResult
    }

    sealed interface RollbackResult {
        data class Success(
            val generation: GenerationRecord,
            val manifestSha256: String
        ) : RollbackResult

        data class Failure(val reason: String) : RollbackResult
    }

    /**
     * Captures a baseline for a freshly installed or replaced rootfs. The
     * previous manifest is archived under its own generation id first, so a
     * later rollback can restore it.
     */
    fun capture(request: CaptureRequest): CaptureResult {
        if (!RootfsManifestCodec.isSafeWorkspaceId(request.workspaceId)) {
            return CaptureResult.Failure("workspace id is not safe")
        }
        store.ensureLayout()?.let { return CaptureResult.Failure(it) }
        val lock = store.operationLock()
        if (!lock.tryAcquire()) {
            lock.close()
            return CaptureResult.Failure("another integrity operation is in progress")
        }
        return try {
            captureLocked(request)
        } finally {
            lock.close()
        }
    }

    /**
     * The whole capture runs under [RootfsIntegrityStore.operationLock]. The
     * generation lock alone only protects individual record writes: without
     * this lock two captures can interleave archive / PENDING / manifest /
     * commit and one can restore a stale manifest over the other.
     */
    private fun captureLocked(request: CaptureRequest): CaptureResult {
        if (request.requireLegacy) {
            // Re-checked under the operation lock so two concurrent legacy
            // migrations cannot both observe an unmanaged workspace.
            if (store.readManifest() !is RootfsIntegrityStore.ManifestRead.Missing) {
                return CaptureResult.Failure(
                    "legacy migration refused: a manifest already exists and is never overwritten"
                )
            }
            if (store.readGeneration() !is GenerationRead.Missing) {
                return CaptureResult.Failure(
                    "legacy migration refused: a generation record already exists"
                )
            }
        }

        val previousRaw = when (val read = store.readGeneration()) {
            is GenerationRead.Missing -> null
            is GenerationRead.Corrupt -> return CaptureResult.Failure(
                "existing generation record is corrupt: ${read.reason}"
            )
            is GenerationRead.Valid -> read.record
            is GenerationRead.Mismatch -> null
        }
        if (previousRaw != null &&
            previousRaw.workspaceId != request.workspaceId &&
            !request.allowWorkspaceAdoption
        ) {
            return CaptureResult.Failure(
                "generation '${previousRaw.generationId}' belongs to workspace " +
                    "'${previousRaw.workspaceId}', not '${request.workspaceId}'"
            )
        }

        val previousManifest = store.readManifest()
        if (previousManifest is RootfsIntegrityStore.ManifestRead.Valid) {
            if (!request.allowWorkspaceAdoption &&
                previousManifest.manifest.workspaceId != request.workspaceId
            ) {
                return CaptureResult.Failure(
                    "existing manifest belongs to workspace '${previousManifest.manifest.workspaceId}'"
                )
            }
            store.archiveCurrentGeneration(previousManifest.manifest.generationId)?.let {
                return CaptureResult.Failure("could not archive the current manifest: $it")
            }
        } else if (previousManifest !is RootfsIntegrityStore.ManifestRead.Missing) {
            // Corrupt/unsupported state is preserved before it is replaced.
            store.quarantineState(quarantineLabel(request.source))?.let {
                return CaptureResult.Failure("could not quarantine the current state: $it")
            }
        }

        val began = generations.begin(
            workspaceId = request.workspaceId,
            source = request.source,
            legacy = request.source == GenerationSource.LEGACY_MIGRATION,
            note = request.note,
            allowAdopt = request.allowWorkspaceAdoption
        )
        val generation = when (began) {
            is RootfsGenerationManager.CreateResult.Success -> began.record
            is RootfsGenerationManager.CreateResult.Busy -> return CaptureResult.Failure(began.reason)
            is RootfsGenerationManager.CreateResult.Failure -> return CaptureResult.Failure(began.reason)
            is RootfsGenerationManager.CreateResult.WorkspaceMismatch -> return CaptureResult.Failure(
                "generation belongs to workspace '${began.actual}'"
            )
        }

        val generated = generator.generate(
            RootfsManifestGenerator.Request(
                workspaceId = request.workspaceId,
                rootfs = request.rootfs,
                generationId = generation.generationId,
                distribution = request.distribution,
                provenance = request.provenance,
                policy = request.policy
            )
        )
        val manifest = when (generated) {
            is RootfsManifestGenerator.Result.Success -> generated.manifest
            is RootfsManifestGenerator.Result.Failure -> {
                restoreAfterFailedCapture(
                    request.workspaceId,
                    generation,
                    previousRaw,
                    previousManifest,
                    generated.reason
                )
                return CaptureResult.Failure(generated.reason, generation.generationId)
            }
        }

        val written = store.writeManifest(manifest)
        if (written !is RootfsIntegrityStore.WriteResult.Success) {
            val reason = when (written) {
                is RootfsIntegrityStore.WriteResult.Failure -> written.reason
                is RootfsIntegrityStore.WriteResult.Partial -> written.reason
                is RootfsIntegrityStore.WriteResult.Success -> "manifest write failed"
            }
            restoreAfterFailedCapture(
                request.workspaceId,
                generation,
                previousRaw,
                previousManifest,
                reason
            )
            return CaptureResult.Failure(reason, generation.generationId)
        }

        val committed = generations.commitManifest(
            workspaceId = request.workspaceId,
            generationId = generation.generationId,
            manifestSha256 = written.sha256,
            manifestSize = written.size,
            manifestSchemaVersion = manifest.schemaVersion
        )
        val record = when (committed) {
            is RootfsGenerationManager.CommitResult.Success -> committed.record
            is RootfsGenerationManager.CommitResult.Failure -> {
                restoreAfterFailedCapture(
                    request.workspaceId,
                    generation,
                    previousRaw,
                    previousManifest,
                    committed.reason
                )
                return CaptureResult.Failure(committed.reason, generation.generationId)
            }
        }

        if (previousRaw != null && previousRaw.generationId != record.generationId) {
            store.appendLedger(
                GenerationLedgerEvent(
                    event = GenerationLedgerEventType.SUPERSEDED,
                    workspaceId = request.workspaceId,
                    generationId = previousRaw.generationId,
                    at = Instant.ofEpochMilli(clock()).toString(),
                    sequence = record.sequence,
                    detail = "superseded by ${record.generationId}"
                )
            )
        }

        // A fresh capture is immediately verified with content checks so the
        // caller learns whether the baseline is complete. This is a read-only
        // pass; it never mutates the manifest.
        val verification = verifier.verify(request.workspaceId, request.rootfs)
        val level = (verification as? RootfsIntegrityVerifier.Result.Success)
            ?.verification
            ?.level
            ?: VerificationLevel.INCOMPLETE
        return CaptureResult.Success(
            generation = record,
            manifestSha256 = written.sha256,
            warnings = (generated as RootfsManifestGenerator.Result.Success).warnings,
            level = level
        )
    }

    /** Captures a newly installed rootfs. */
    fun captureInstalled(
        workspaceId: String,
        rootfs: File,
        distribution: DistributionIdentity,
        provenance: ImageProvenance,
        source: GenerationSource = GenerationSource.INSTALL,
        policy: OwnershipPolicy = OwnershipPolicy.debianDefault()
    ): CaptureResult = capture(
        CaptureRequest(
            workspaceId = workspaceId,
            rootfs = rootfs,
            distribution = distribution,
            provenance = provenance,
            source = source,
            policy = policy
        )
    )

    /**
     * Explicit legacy migration. Refuses when any manifest or generation
     * record already exists — a legacy workspace is never silently adopted
     * over an existing identity.
     */
    fun migrateLegacy(
        workspaceId: String,
        rootfs: File,
        distribution: DistributionIdentity,
        provenance: ImageProvenance = ImageProvenance(kind = ProvenanceKind.LEGACY_CAPTURE),
        policy: OwnershipPolicy = OwnershipPolicy.debianDefault()
    ): CaptureResult = capture(
        CaptureRequest(
            workspaceId = workspaceId,
            rootfs = rootfs,
            distribution = distribution,
            provenance = provenance,
            source = GenerationSource.LEGACY_MIGRATION,
            policy = policy,
            requireLegacy = true,
            note = "explicit legacy baseline; integrity before capture is unverified"
        )
    )

    /** Captures after a workspace directory was copied or restored. */
    fun adoptRestoredWorkspace(
        workspaceId: String,
        rootfs: File,
        distribution: DistributionIdentity,
        provenance: ImageProvenance,
        source: GenerationSource = GenerationSource.DUPLICATION,
        policy: OwnershipPolicy? = null
    ): CaptureResult {
        val inheritedPolicy = policy
            ?: (store.readManifest() as? RootfsIntegrityStore.ManifestRead.Valid)
                ?.manifest
                ?.ownershipPolicy
            ?: OwnershipPolicy.debianDefault()
        return capture(
            CaptureRequest(
                workspaceId = workspaceId,
                rootfs = rootfs,
                distribution = distribution,
                provenance = provenance,
                source = source,
                policy = inheritedPolicy,
                allowWorkspaceAdoption = true,
                note = "identity re-bound after workspace ${source.name.lowercase()}"
            )
        )
    }

    /**
     * Restores an archived generation. The current manifest is archived
     * first; the restored manifest is re-validated against its anchor and
     * workspace id before it becomes current.
     */
    fun rollback(workspaceId: String, targetGenerationId: String): RollbackResult {
        if (!RootfsManifestCodec.isSafeWorkspaceId(workspaceId) ||
            !RootfsManifestCodec.isSafeGenerationId(targetGenerationId)
        ) {
            return RollbackResult.Failure("workspace or generation id is not safe")
        }
        store.ensureLayout()?.let { return RollbackResult.Failure(it) }
        val lock = store.operationLock()
        if (!lock.tryAcquire()) {
            lock.close()
            return RollbackResult.Failure("another integrity operation is in progress")
        }
        return try {
            rollbackLocked(workspaceId, targetGenerationId)
        } finally {
            lock.close()
        }
    }

    private fun rollbackLocked(workspaceId: String, targetGenerationId: String): RollbackResult {
        val current = when (val read = store.readGeneration()) {
            is GenerationRead.Valid -> read.record
            is GenerationRead.Missing -> return RollbackResult.Failure("no current generation")
            is GenerationRead.Corrupt -> return RollbackResult.Failure(
                "current generation is corrupt: ${read.reason}"
            )
            is GenerationRead.Mismatch -> return RollbackResult.Failure("generation workspace mismatch")
        }
        if (current.workspaceId != workspaceId) {
            return RollbackResult.Failure("current generation belongs to another workspace")
        }
        if (current.generationId == targetGenerationId) {
            return RollbackResult.Failure("target generation is already current")
        }
        val archived = store.readArchivedManifest(targetGenerationId)
            ?: return RollbackResult.Failure("archived manifest for '$targetGenerationId' is missing")
        val decoded = RootfsManifestCodec.decode(archived.manifestBytes)
        if (decoded !is RootfsManifestCodec.DecodeResult.Valid) {
            return RollbackResult.Failure("archived manifest is not valid for this schema")
        }
        val archivedManifest = decoded.manifest
        if (archivedManifest.workspaceId != workspaceId ||
            archivedManifest.generationId != targetGenerationId
        ) {
            return RollbackResult.Failure("archived manifest identity does not match the workspace")
        }
        val anchor = RootfsManifestCodec.decodeAnchor(archived.anchorBytes)
            ?: return RollbackResult.Failure("archived anchor is missing or invalid")
        val archivedSha = RootfsManifestCodec.sha256(archived.manifestBytes)
        if (anchor.workspaceId != workspaceId ||
            anchor.generationId != targetGenerationId ||
            anchor.manifestSha256 != archivedSha ||
            anchor.manifestSize != archived.manifestBytes.size.toLong()
        ) {
            return RollbackResult.Failure("archived manifest does not match its anchor")
        }

        // State mutation is additionally serialized on the generation lock so
        // the restored record cannot interleave with a direct generation
        // manager call in the same process.
        val generationLock = store.generationLock()
        if (!generationLock.tryAcquire()) {
            generationLock.close()
            return RollbackResult.Failure("another generation mutation is in progress")
        }
        try {
            val currentManifest = store.readManifest()
            if (currentManifest is RootfsIntegrityStore.ManifestRead.Valid) {
                store.archiveCurrentGeneration(currentManifest.manifest.generationId)?.let {
                    return RollbackResult.Failure("could not archive the current manifest: $it")
                }
            }
            store.restoreArchivedManifest(targetGenerationId)?.let {
                return RollbackResult.Failure("could not restore the archived manifest: $it")
            }

            val at = Instant.ofEpochMilli(clock()).toString()
            val restored = GenerationRecord(
                workspaceId = workspaceId,
                generationId = targetGenerationId,
                parentGenerationId = current.generationId,
                sequence = current.sequence + 1,
                source = GenerationSource.ROLLBACK,
                status = GenerationStatus.ACTIVE,
                createdAt = at,
                manifestSha256 = archivedSha,
                manifestSize = archived.manifestBytes.size.toLong(),
                manifestSchemaVersion = archivedManifest.schemaVersion,
                legacy = false,
                note = "rolled back from ${current.generationId}",
                lineage = (current.lineage + current.generationId).distinct().takeLast(16)
            )
            store.writeGeneration(restored)?.let {
                return RollbackResult.Failure("could not write the restored generation: $it")
            }
            store.appendLedger(
                GenerationLedgerEvent(
                    event = GenerationLedgerEventType.ROLLED_BACK,
                    workspaceId = workspaceId,
                    generationId = targetGenerationId,
                    at = at,
                    sequence = restored.sequence,
                    detail = "from ${current.generationId}"
                )
            )
            return RollbackResult.Success(restored, archivedSha)
        } finally {
            generationLock.close()
        }
    }

    fun verify(
        workspaceId: String,
        rootfs: File,
        options: RootfsIntegrityVerifier.Options = RootfsIntegrityVerifier.Options()
    ): RootfsIntegrityVerifier.Result = verifier.verify(workspaceId, rootfs, options)

    fun generation(workspaceId: String): GenerationRead = generations.read(workspaceId)

    private fun restoreAfterFailedCapture(
        workspaceId: String,
        attempted: GenerationRecord,
        previous: GenerationRecord?,
        previousManifest: RootfsIntegrityStore.ManifestRead,
        reason: String
    ) {
        if (previous != null) {
            store.writeGeneration(previous)
        } else {
            generations.fail(workspaceId, attempted.generationId, reason)
        }
        when (previousManifest) {
            is RootfsIntegrityStore.ManifestRead.Valid -> {
                store.restoreArchivedManifest(previousManifest.manifest.generationId)
            }
            is RootfsIntegrityStore.ManifestRead.Missing -> {
                runCatching { Files.deleteIfExists(store.manifestFile.toPath()) }
                runCatching { Files.deleteIfExists(store.anchorFile.toPath()) }
            }
            else -> Unit
        }
        if (previous != null) {
            store.appendLedger(
                GenerationLedgerEvent(
                    event = GenerationLedgerEventType.FAILED,
                    workspaceId = workspaceId,
                    generationId = attempted.generationId,
                    at = Instant.ofEpochMilli(clock()).toString(),
                    sequence = attempted.sequence,
                    detail = reason.take(512)
                )
            )
        }
    }

    private fun quarantineLabel(source: GenerationSource): String {
        val stamp = Instant.ofEpochMilli(clock()).toString()
            .replace("-", "").replace(":", "").replace(".", "")
        return "${source.name.lowercase()}-$stamp"
    }
}
