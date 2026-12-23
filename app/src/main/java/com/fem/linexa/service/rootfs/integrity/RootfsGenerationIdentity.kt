package com.fem.linexa.service.rootfs.integrity

import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * RootFS generation identity.
 *
 * A generation is a random 128-bit identifier created for one installed
 * RootFS instance. It is bound to the workspace ID and to the manifest digest.
 * It is never derived from the display name, the archive hash, the path, or
 * the current time, so two installations of the same image cannot collide.
 */
@Serializable
data class GenerationRecord(
    val schema: String = SCHEMA,
    val schemaVersion: Int = SCHEMA_VERSION,
    val workspaceId: String,
    val generationId: String,
    val parentGenerationId: String? = null,
    val sequence: Long = 1L,
    val source: GenerationSource,
    val status: GenerationStatus,
    val createdAt: String,
    val manifestSha256: String? = null,
    val manifestSize: Long? = null,
    val manifestSchemaVersion: Int? = null,
    val legacy: Boolean = false,
    val note: String? = null,
    val lineage: List<String> = emptyList()
) {
    companion object {
        const val SCHEMA = "linexa.rootfs.generation"
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
enum class GenerationSource {
    INSTALL,
    REPLACEMENT,
    REINSTALLATION,
    ROLLBACK,
    DUPLICATION,
    RESTORATION,
    LEGACY_MIGRATION,
    MANUAL_REBASELINE
}

@Serializable
enum class GenerationStatus {
    PENDING,
    ACTIVE,
    SUPERSEDED,
    ROLLED_BACK,
    FAILED,
    LEGACY_UNVERIFIED
}

@Serializable
data class GenerationLedgerEvent(
    val schema: String = SCHEMA,
    val schemaVersion: Int = SCHEMA_VERSION,
    val event: GenerationLedgerEventType,
    val workspaceId: String,
    val generationId: String,
    val at: String,
    val sequence: Long,
    val detail: String? = null
) {
    companion object {
        const val SCHEMA = "linexa.rootfs.generation.event"
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
enum class GenerationLedgerEventType {
    CREATED,
    MANIFEST_COMMITTED,
    SUPERSEDED,
    ROLLED_BACK,
    REBOUND,
    LEGACY_CAPTURED,
    FAILED
}

sealed interface GenerationRead {
    data class Missing(val file: java.io.File) : GenerationRead
    data class Corrupt(val reason: String) : GenerationRead
    data class Mismatch(val expectedWorkspaceId: String, val actualWorkspaceId: String) : GenerationRead
    data class Valid(val record: GenerationRecord) : GenerationRead
}

object RootfsGenerationCodec {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
    }
    private val lineJson = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    fun encode(record: GenerationRecord): ByteArray =
        (json.encodeToString(GenerationRecord.serializer(), record) + "\n")
            .toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): GenerationRecord? = try {
        if (bytes.size > 1024 * 1024) {
            null
        } else {
            val record = json.decodeFromString(
                GenerationRecord.serializer(),
                String(bytes, Charsets.UTF_8)
            )
            record.takeIf { validate(it) == null }
        }
    } catch (_: Exception) {
        null
    }

    private fun validate(record: GenerationRecord): String? {
        if (record.schema != GenerationRecord.SCHEMA) return "schema mismatch"
        if (record.schemaVersion != GenerationRecord.SCHEMA_VERSION) {
            return "unsupported generation schema version ${record.schemaVersion}"
        }
        if (!RootfsManifestCodec.isSafeWorkspaceId(record.workspaceId)) {
            return "workspace id is not safe"
        }
        if (!RootfsManifestCodec.isSafeGenerationId(record.generationId)) {
            return "generation id is not safe"
        }
        record.parentGenerationId?.let {
            if (!RootfsManifestCodec.isSafeGenerationId(it)) return "parent generation id is not safe"
        }
        if (record.sequence < 1L) return "sequence must be positive"
        if (runCatching { Instant.parse(record.createdAt) }.isFailure) {
            return "createdAt is not an ISO-8601 instant"
        }
        record.manifestSha256?.let {
            if (!it.matches(Regex("[0-9a-f]{64}"))) return "manifest digest is not SHA-256 hex"
        }
        record.manifestSize?.let { if (it < 0L) return "manifest size is negative" }
        record.lineage.forEach {
            if (!RootfsManifestCodec.isSafeGenerationId(it)) return "lineage id is not safe"
        }
        return null
    }

    fun encodeLedgerLine(event: GenerationLedgerEvent): ByteArray =
        (lineJson.encodeToString(GenerationLedgerEvent.serializer(), event) + "\n")
            .toByteArray(Charsets.UTF_8)

    fun decodeLedgerLine(line: String): GenerationLedgerEvent? = try {
        lineJson.decodeFromString(GenerationLedgerEvent.serializer(), line)
    } catch (_: Exception) {
        null
    }

    fun now(clock: () -> Long): String = Instant.ofEpochMilli(clock()).toString()
}

/**
 * Mutates generation state under an advisory workspace lock.
 *
 * The ordering rule is deliberate: a generation record is created `PENDING`,
 * the manifest is written, and only then is the record committed with the
 * manifest digest. A crash between those steps is detectable as an incomplete
 * generation instead of a falsely trusted baseline.
 */
class RootfsGenerationManager(
    private val store: RootfsIntegrityStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { "gen-" + secureRandomHex() }
) {

    sealed interface CreateResult {
        data class Success(val record: GenerationRecord) : CreateResult
        data class Failure(val reason: String) : CreateResult
        data class Busy(val reason: String) : CreateResult
        data class WorkspaceMismatch(val expected: String, val actual: String) : CreateResult
    }

    sealed interface CommitResult {
        data class Success(val record: GenerationRecord) : CommitResult
        data class Failure(val reason: String) : CommitResult
    }

    fun read(workspaceId: String): GenerationRead {
        return when (val read = store.readGeneration()) {
            is GenerationRead.Missing -> GenerationRead.Missing(read.file)
            is GenerationRead.Corrupt -> GenerationRead.Corrupt(read.reason)
            is GenerationRead.Mismatch ->
                GenerationRead.Corrupt("stored generation record has an inconsistent workspace")
            is GenerationRead.Valid -> {
                if (read.record.workspaceId != workspaceId) {
                    GenerationRead.Mismatch(workspaceId, read.record.workspaceId)
                } else {
                    GenerationRead.Valid(read.record)
                }
            }
        }
    }

    /**
     * Starts a new generation. The previous manifest is archived first by the
     * caller (see [RootfsIntegrityManager]) so rollback can find it.
     */
    fun begin(
        workspaceId: String,
        source: GenerationSource,
        parentGenerationId: String? = null,
        legacy: Boolean = false,
        note: String? = null,
        allowAdopt: Boolean = false
    ): CreateResult {
        if (!RootfsManifestCodec.isSafeWorkspaceId(workspaceId)) {
            return CreateResult.Failure("workspace id is not safe")
        }
        val lock = store.generationLock()
        if (!lock.tryAcquire()) {
            lock.close()
            return CreateResult.Busy("another generation mutation is in progress")
        }
        try {
            val current = when (val read = store.readGeneration()) {
                is GenerationRead.Missing -> null
                is GenerationRead.Corrupt ->
                    return CreateResult.Failure("existing generation record is corrupt: ${read.reason}")
                is GenerationRead.Mismatch ->
                    return CreateResult.Failure("existing generation record has an inconsistent workspace")
                is GenerationRead.Valid -> read.record
            }
            if (current != null && current.workspaceId != workspaceId && !allowAdopt) {
                return CreateResult.WorkspaceMismatch(workspaceId, current.workspaceId)
            }
            val sequence = (current?.sequence ?: 0L) + 1L
            val id = newId()
            if (!RootfsManifestCodec.isSafeGenerationId(id)) {
                return CreateResult.Failure("generated generation id is not safe")
            }
            val at = RootfsGenerationCodec.now(clock)
            val lineage = buildList {
                addAll(current?.lineage.orEmpty())
                current?.generationId?.let { add(it) }
            }.distinct().takeLast(16)
            val record = GenerationRecord(
                workspaceId = workspaceId,
                generationId = id,
                parentGenerationId = parentGenerationId ?: current?.generationId,
                sequence = sequence,
                source = source,
                status = GenerationStatus.PENDING,
                createdAt = at,
                legacy = legacy,
                note = note,
                lineage = lineage
            )
            store.writeGeneration(record)?.let { return CreateResult.Failure(it) }
            store.appendLedger(
                GenerationLedgerEvent(
                    event = GenerationLedgerEventType.CREATED,
                    workspaceId = workspaceId,
                    generationId = id,
                    at = at,
                    sequence = sequence,
                    detail = source.name + (note?.let { ": $it" } ?: "")
                )
            )?.let { return CreateResult.Failure(it) }
            // The SUPERSEDED ledger event is emitted only after the new
            // manifest is committed. Recording it here would claim that a
            // generation was replaced even when the capture later fails.
            return CreateResult.Success(record)
        } finally {
            lock.close()
        }
    }

    fun commitManifest(
        workspaceId: String,
        generationId: String,
        manifestSha256: String,
        manifestSize: Long,
        manifestSchemaVersion: Int
    ): CommitResult {
        val lock = store.generationLock()
        if (!lock.tryAcquire()) {
            lock.close()
            return CommitResult.Failure("another generation mutation is in progress")
        }
        try {
            val read = store.readGeneration()
            val record = when (read) {
                is GenerationRead.Valid -> read.record
                else -> return CommitResult.Failure("generation record is not readable")
            }
            if (record.workspaceId != workspaceId) {
                return CommitResult.Failure("generation belongs to a different workspace")
            }
            if (record.generationId != generationId) {
                return CommitResult.Failure("generation id no longer matches the pending record")
            }
            val at = RootfsGenerationCodec.now(clock)
            val committed = record.copy(
                status = if (record.legacy) {
                    GenerationStatus.LEGACY_UNVERIFIED
                } else {
                    GenerationStatus.ACTIVE
                },
                manifestSha256 = manifestSha256,
                manifestSize = manifestSize,
                manifestSchemaVersion = manifestSchemaVersion
            )
            store.writeGeneration(committed)?.let { return CommitResult.Failure(it) }
            store.appendLedger(
                GenerationLedgerEvent(
                    event = if (record.legacy) {
                        GenerationLedgerEventType.LEGACY_CAPTURED
                    } else {
                        GenerationLedgerEventType.MANIFEST_COMMITTED
                    },
                    workspaceId = workspaceId,
                    generationId = generationId,
                    at = at,
                    sequence = record.sequence,
                    detail = "manifest $manifestSha256"
                )
            )?.let { return CommitResult.Failure(it) }
            return CommitResult.Success(committed)
        } finally {
            lock.close()
        }
    }

    fun fail(workspaceId: String, generationId: String, reason: String): String? {
        val lock = store.generationLock()
        if (!lock.tryAcquire()) {
            lock.close()
            return "another generation mutation is in progress"
        }
        try {
            val read = store.readGeneration()
            val record = (read as? GenerationRead.Valid)?.record
                ?: return "generation record is not readable"
            if (record.workspaceId != workspaceId || record.generationId != generationId) {
                return "generation record does not match the failed generation"
            }
            val failed = record.copy(status = GenerationStatus.FAILED, note = reason)
            store.writeGeneration(failed)?.let { return it }
            store.appendLedger(
                GenerationLedgerEvent(
                    event = GenerationLedgerEventType.FAILED,
                    workspaceId = workspaceId,
                    generationId = generationId,
                    at = RootfsGenerationCodec.now(clock),
                    sequence = record.sequence,
                    detail = reason.take(512)
                )
            )
            return null
        } finally {
            lock.close()
        }
    }
}
