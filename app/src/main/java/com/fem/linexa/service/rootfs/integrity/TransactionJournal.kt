package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * transaction journal foundation.
 *
 * One JSON document per operation, written atomically. The journal is a
 * *record*, never an authority: a path named by an entry cannot be deleted
 * until [JournalPathPolicy.resolveForCleanup] proves it is a real directory
 * inside this workspace and under a disposable prefix. –1 containment
 * remains the final word.
 */
@Serializable
data class JournalEntry(
    val schema: String = SCHEMA,
    val schemaVersion: Int = SCHEMA_VERSION,
    val operationId: String,
    val workspaceId: String,
    val generationId: String? = null,
    val operationType: JournalOperationType,
    val state: JournalState,
    val previousState: JournalState? = null,
    val revision: Int = 1,
    val startedAt: String,
    val updatedAt: String,
    val stagingPaths: List<String> = emptyList(),
    val finalPaths: List<String> = emptyList(),
    val failure: JournalFailure? = null,
    val recoveryEligible: Boolean = false,
    val attempt: Int = 0,
    val facts: List<JournalFact> = emptyList(),
    val payloadSha256: String = ""
) {
    fun canonicalized(): JournalEntry = copy(
        stagingPaths = stagingPaths.distinct().sorted(),
        finalPaths = finalPaths.distinct().sorted(),
        facts = facts.sortedWith(compareBy({ it.key }, { it.value }))
    )

    companion object {
        const val SCHEMA = "linexa.rootfs.journal"
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
enum class JournalOperationType {
    IMPORT,
    EXTRACTION,
    INSTALLATION,
    REPLACEMENT,
    MANIFEST_GENERATION,
    INTEGRITY_VERIFICATION,
    DPKG_RECOVERY,
    LEGACY_MIGRATION,
    /** a Linexa-initiated package-manager operation. */
    PACKAGE_OPERATION
}

@Serializable
enum class JournalState {
    CREATED,
    PLANNED,
    RUNNING,
    STAGED,
    ACTIVATING,
    COMPLETED,
    FAILED,
    ABORTED,
    INTERRUPTED,
    RECOVERY_PENDING,
    RECOVERING,
    RECOVERED,
    MANUAL_INTERVENTION_REQUIRED,
    DEFERRED
}

@Serializable
data class JournalFailure(
    val code: String,
    val message: String,
    val detail: String? = null
)

@Serializable
data class JournalFact(
    val key: String,
    val value: String
)

object JournalTransitions {

    private val allowed: Map<JournalState, Set<JournalState>> = mapOf(
        JournalState.CREATED to setOf(
            JournalState.PLANNED,
            JournalState.RUNNING,
            JournalState.FAILED,
            JournalState.ABORTED
        ),
        JournalState.PLANNED to setOf(
            JournalState.RUNNING,
            JournalState.DEFERRED,
            JournalState.FAILED,
            JournalState.ABORTED,
            // a process death between create(PLANNED) and RUNNING
            // leaves an abandoned entry. Reconciliation must be able to close
            // it; otherwise it blocks recovery as a phantom concurrent
            // operation forever.
            JournalState.INTERRUPTED
        ),
        JournalState.RUNNING to setOf(
            JournalState.STAGED,
            JournalState.COMPLETED,
            JournalState.FAILED,
            JournalState.ABORTED,
            JournalState.INTERRUPTED,
            JournalState.RECOVERY_PENDING,
            JournalState.RECOVERING,
            JournalState.MANUAL_INTERVENTION_REQUIRED
        ),
        JournalState.STAGED to setOf(
            JournalState.ACTIVATING,
            JournalState.FAILED,
            JournalState.INTERRUPTED,
            JournalState.ABORTED
        ),
        JournalState.ACTIVATING to setOf(
            JournalState.COMPLETED,
            JournalState.FAILED,
            JournalState.INTERRUPTED
        ),
        JournalState.DEFERRED to setOf(
            JournalState.PLANNED,
            JournalState.RUNNING,
            JournalState.ABORTED,
            JournalState.MANUAL_INTERVENTION_REQUIRED
        ),
        JournalState.INTERRUPTED to setOf(
            JournalState.RECOVERY_PENDING,
            JournalState.RECOVERING,
            JournalState.ABORTED,
            JournalState.MANUAL_INTERVENTION_REQUIRED
        ),
        JournalState.RECOVERY_PENDING to setOf(
            JournalState.RECOVERING,
            JournalState.MANUAL_INTERVENTION_REQUIRED,
            JournalState.ABORTED
        ),
        JournalState.RECOVERING to setOf(
            JournalState.RECOVERED,
            JournalState.COMPLETED,
            JournalState.FAILED,
            JournalState.INTERRUPTED,
            JournalState.MANUAL_INTERVENTION_REQUIRED
        ),
        JournalState.COMPLETED to emptySet(),
        JournalState.FAILED to emptySet(),
        JournalState.ABORTED to emptySet(),
        JournalState.RECOVERED to emptySet(),
        JournalState.MANUAL_INTERVENTION_REQUIRED to emptySet()
    )

    fun canTransition(from: JournalState, to: JournalState): Boolean =
        allowed[from]?.contains(to) == true

    fun isTerminal(state: JournalState): Boolean =
        allowed[state]?.isEmpty() == true

    fun allowedTargets(from: JournalState): Set<JournalState> =
        allowed[from].orEmpty()
}

class TransactionJournal(
    private val store: RootfsIntegrityStore,
    private val clock: () -> Long = System::currentTimeMillis
) {

    sealed interface CreateResult {
        data class Created(val entry: JournalEntry) : CreateResult
        data class Duplicate(val entry: JournalEntry) : CreateResult
        data class Conflict(val reason: String) : CreateResult
        data class Failure(val reason: String) : CreateResult
    }

    sealed interface ReadResult {
        data class Missing(val operationId: String) : ReadResult
        data class Corrupt(val operationId: String, val reason: String) : ReadResult
        data class Valid(val entry: JournalEntry, val file: File) : ReadResult
    }

    sealed interface TransitionResult {
        data class Success(val entry: JournalEntry) : TransitionResult
        data class InvalidTransition(val from: JournalState, val to: JournalState) : TransitionResult
        data class RevisionMismatch(val expected: Int, val actual: Int) : TransitionResult
        data class Terminal(val state: JournalState) : TransitionResult
        data class Concurrent(val reason: String) : TransitionResult
        data class Corrupt(val reason: String) : TransitionResult
        data class Failure(val reason: String) : TransitionResult
    }

    /**
     * a writer that holds the per-operation lock for its whole
     * lifetime. While it is open, [recoverInterrupted] cannot acquire the lock
     * and therefore cannot mislabel a live operation as interrupted.
     */
    sealed interface WriterResult {
        data class Opened(val writer: JournalWriter) : WriterResult
        data class Failure(val reason: String) : WriterResult
    }

    fun create(entry: JournalEntry): CreateResult {
        val validation = validate(entry)
        if (validation != null) return CreateResult.Failure(validation)
        val payload = payloadSha(entry)
        val canonical = entry.copy(payloadSha256 = payload).canonicalized()
        val file = store.journalFile(canonical.operationId)
            ?: return CreateResult.Failure("operation id is not safe")
        val existing = read(canonical.operationId)
        if (existing is ReadResult.Valid) {
            return if (existing.entry.payloadSha256 == payload) {
                CreateResult.Duplicate(existing.entry)
            } else {
                CreateResult.Conflict("operation '${canonical.operationId}' already exists with different content")
            }
        }
        if (existing is ReadResult.Corrupt) {
            return CreateResult.Failure("existing journal entry is corrupt: ${existing.reason}")
        }
        store.atomicWrite(file, JournalCodec.encode(canonical))?.let {
            return CreateResult.Failure(it)
        }
        return CreateResult.Created(canonical)
    }

    fun read(operationId: String): ReadResult {
        val file = store.journalFile(operationId) ?: return ReadResult.Corrupt(
            operationId,
            "operation id is not safe"
        )
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return ReadResult.Missing(operationId)
        }
        if (Files.isSymbolicLink(file.toPath()) ||
            !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return ReadResult.Corrupt(operationId, "journal entry is not a regular file")
        }
        val bytes = try {
            if (Files.size(file.toPath()) > MAX_ENTRY_BYTES) {
                return ReadResult.Corrupt(operationId, "journal entry exceeds the size limit")
            }
            Files.readAllBytes(file.toPath())
        } catch (e: Exception) {
            return ReadResult.Corrupt(operationId, "journal entry cannot be read: ${e.message}")
        }
        val entry = JournalCodec.decode(bytes)
            ?: return ReadResult.Corrupt(operationId, "journal entry is not valid JSON or schema")
        val structural = validate(entry)
        if (structural != null) return ReadResult.Corrupt(operationId, structural)
        if (entry.operationId != operationId) {
            return ReadResult.Corrupt(operationId, "journal entry names a different operation")
        }
        if (!JournalCodec.encode(entry).contentEquals(bytes)) {
            return ReadResult.Corrupt(operationId, "journal entry bytes are not canonical")
        }
        if (entry.payloadSha256 != payloadSha(entry)) {
            return ReadResult.Corrupt(operationId, "journal payload digest does not match its content")
        }
        return ReadResult.Valid(entry, file)
    }

    fun transition(
        operationId: String,
        expectedRevision: Int,
        to: JournalState,
        failure: JournalFailure? = null,
        facts: List<JournalFact> = emptyList(),
        recoveryEligible: Boolean? = null
    ): TransitionResult {
        val file = store.journalFile(operationId)
            ?: return TransitionResult.Failure("operation id is not safe")
        val lock = WorkspaceLock(File(file.parentFile, "$operationId.lock"))
        if (!lock.tryAcquire()) {
            lock.close()
            return TransitionResult.Concurrent("another writer holds the operation lock")
        }
        try {
            val read = read(operationId)
            if (read !is ReadResult.Valid) {
                return if (read is ReadResult.Corrupt) {
                    TransitionResult.Corrupt(read.reason)
                } else {
                    TransitionResult.Failure("operation '$operationId' does not exist")
                }
            }
            if (read.entry.revision != expectedRevision) {
                return TransitionResult.RevisionMismatch(expectedRevision, read.entry.revision)
            }
            return applyTransition(read.entry, read.file, to, failure, facts, recoveryEligible)
        } finally {
            lock.close()
        }
    }

    /**
     * opens a writer that holds the operation lock until [JournalWriter.close].
     *
     * The lock is acquired before the entry is created, so a concurrent
     * recovery cannot observe a half-created operation. If the entry already
     * exists with the same canonical payload the writer resumes it
     * idempotently; different content is a conflict and is never overwritten.
     */
    fun openWriter(entry: JournalEntry): WriterResult {
        val validation = validate(entry)
        if (validation != null) return WriterResult.Failure(validation)
        val payload = payloadSha(entry)
        val canonical = entry.copy(payloadSha256 = payload).canonicalized()
        val file = store.journalFile(canonical.operationId)
            ?: return WriterResult.Failure("operation id is not safe")
        val lock = WorkspaceLock(File(file.parentFile, "${canonical.operationId}.lock"))
        if (!lock.tryAcquire()) {
            lock.close()
            return WriterResult.Failure("another writer holds the operation lock")
        }
        return try {
            when (val existing = read(canonical.operationId)) {
                is ReadResult.Missing -> {
                    store.atomicWrite(file, JournalCodec.encode(canonical))?.let {
                        lock.close()
                        return WriterResult.Failure(it)
                    }
                    WriterResult.Opened(JournalWriter(this, file, canonical, lock))
                }
                is ReadResult.Corrupt -> {
                    lock.close()
                    WriterResult.Failure("existing journal entry is corrupt: ${existing.reason}")
                }
                is ReadResult.Valid -> {
                    if (existing.entry.payloadSha256 != payload) {
                        lock.close()
                        WriterResult.Failure(
                            "operation '${canonical.operationId}' already exists with different content"
                        )
                    } else {
                        WriterResult.Opened(JournalWriter(this, existing.file, existing.entry, lock))
                    }
                }
            }
        } catch (e: Exception) {
            lock.close()
            WriterResult.Failure("journal writer could not be opened: ${e.message}")
        }
    }

    /**
     * Applies one transition to an entry whose writer lock is already held.
     * Shared by [transition] (short lock) and [JournalWriter] (long lock).
     */
    private fun applyTransition(
        current: JournalEntry,
        file: File,
        to: JournalState,
        failure: JournalFailure?,
        facts: List<JournalFact>,
        recoveryEligible: Boolean?
    ): TransitionResult {
        if (JournalTransitions.isTerminal(current.state)) {
            return TransitionResult.Terminal(current.state)
        }
        if (!JournalTransitions.canTransition(current.state, to)) {
            return TransitionResult.InvalidTransition(current.state, to)
        }
        val now = Instant.ofEpochMilli(clock()).toString()
        val updated = current.copy(
            previousState = current.state,
            state = to,
            revision = current.revision + 1,
            updatedAt = now,
            failure = failure ?: current.failure,
            facts = mergeFacts(current.facts, facts),
            recoveryEligible = recoveryEligible ?: current.recoveryEligible
        ).canonicalized()
        store.atomicWrite(file, JournalCodec.encode(updated))?.let {
            return TransitionResult.Failure(it)
        }
        return TransitionResult.Success(updated)
    }

    /** A live journal writer. See [openWriter]. */
    class JournalWriter internal constructor(
        private val journal: TransactionJournal,
        private val file: File,
        initial: JournalEntry,
        private val lock: WorkspaceLock
    ) : java.io.Closeable {

        @Volatile
        var entry: JournalEntry = initial
            private set

        @Volatile
        private var closed = false

        fun transition(
            to: JournalState,
            failure: JournalFailure? = null,
            facts: List<JournalFact> = emptyList(),
            recoveryEligible: Boolean? = null
        ): TransitionResult {
            if (closed) return TransitionResult.Failure("journal writer is closed")
            val result = journal.applyTransition(entry, file, to, failure, facts, recoveryEligible)
            if (result is TransitionResult.Success) entry = result.entry
            return result
        }

        override fun close() {
            if (closed) return
            closed = true
            lock.close()
        }
    }

    /** Bumps the revision for progress without changing state. */
    fun updateFacts(
        operationId: String,
        expectedRevision: Int,
        facts: List<JournalFact>
    ): TransitionResult {
        val file = store.journalFile(operationId)
            ?: return TransitionResult.Failure("operation id is not safe")
        val lock = WorkspaceLock(File(file.parentFile, "$operationId.lock"))
        if (!lock.tryAcquire()) {
            lock.close()
            return TransitionResult.Concurrent("another writer holds the operation lock")
        }
        try {
            val read = read(operationId)
            if (read !is ReadResult.Valid) {
                return if (read is ReadResult.Corrupt) {
                    TransitionResult.Corrupt(read.reason)
                } else {
                    TransitionResult.Failure("operation '$operationId' does not exist")
                }
            }
            val current = read.entry
            if (current.revision != expectedRevision) {
                return TransitionResult.RevisionMismatch(expectedRevision, current.revision)
            }
            if (JournalTransitions.isTerminal(current.state)) {
                return TransitionResult.Terminal(current.state)
            }
            val updated = current.copy(
                revision = current.revision + 1,
                updatedAt = Instant.ofEpochMilli(clock()).toString(),
                facts = mergeFacts(current.facts, facts)
            ).canonicalized()
            store.atomicWrite(read.file, JournalCodec.encode(updated))?.let {
                return TransitionResult.Failure(it)
            }
            return TransitionResult.Success(updated)
        } finally {
            lock.close()
        }
    }

    fun list(): List<ReadResult> {
        val dir = store.journalDir
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return emptyList()
        return dir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".json") && !Files.isSymbolicLink(it.toPath()) }
            .sortedBy { it.name }
            .map { read(it.name.removeSuffix(".json")) }
    }

    /**
     * Marks abandoned non-terminal operations INTERRUPTED. An operation whose
     * lock is still held is left alone; this is what keeps a concurrent
     * process from being mislabelled after a crash.
     */
    fun recoverInterrupted(
        workspaceId: String,
        type: JournalOperationType? = null
    ): List<JournalEntry> {
        val recovered = mutableListOf<JournalEntry>()
        list().forEach { result ->
            if (result !is ReadResult.Valid) return@forEach
            val entry = result.entry
            if (entry.workspaceId != workspaceId) return@forEach
            if (type != null && entry.operationType != type) return@forEach
            if (JournalTransitions.isTerminal(entry.state)) return@forEach
            if (entry.state != JournalState.RUNNING &&
                entry.state != JournalState.STAGED &&
                entry.state != JournalState.ACTIVATING &&
                entry.state != JournalState.RECOVERING &&
                // PLANNED is the pre-RUNNING window. A writer death
                // there must not leave a non-terminal entry that recovery
                // misreads as a live concurrent operation.
                entry.state != JournalState.PLANNED
            ) {
                return@forEach
            }
            val lock = WorkspaceLock(File(result.file.parentFile, "${entry.operationId}.lock"))
            if (!lock.tryAcquire()) {
                lock.close()
                return@forEach
            }
            lock.close()
            val transition = transition(
                entry.operationId,
                entry.revision,
                JournalState.INTERRUPTED,
                JournalFailure(
                    code = "PROCESS_TERMINATED",
                    message = "operation was not terminal and no writer held its lock",
                    detail = entry.state.name
                )
            )
            if (transition is TransitionResult.Success) recovered += transition.entry
        }
        return recovered
    }

    fun activeOperations(
        workspaceId: String,
        generationId: String? = null,
        type: JournalOperationType? = null
    ): List<JournalEntry> = list().mapNotNull { result ->
        val entry = (result as? ReadResult.Valid)?.entry ?: return@mapNotNull null
        if (entry.workspaceId != workspaceId) return@mapNotNull null
        if (generationId != null && entry.generationId != generationId) return@mapNotNull null
        if (type != null && entry.operationType != type) return@mapNotNull null
        if (JournalTransitions.isTerminal(entry.state)) return@mapNotNull null
        entry
    }

    private fun mergeFacts(existing: List<JournalFact>, added: List<JournalFact>): List<JournalFact> =
        (existing + added)
            .distinctBy { it.key to it.value }
            .sortedWith(compareBy({ it.key }, { it.value }))

    private fun validate(entry: JournalEntry): String? {
        if (entry.schema != JournalEntry.SCHEMA) return "journal schema mismatch"
        if (entry.schemaVersion != JournalEntry.SCHEMA_VERSION) {
            return "unsupported journal schema version ${entry.schemaVersion}"
        }
        if (!RootfsManifestCodec.isSafeWorkspaceId(entry.workspaceId)) {
            return "journal workspace id is not safe"
        }
        if (!RootfsManifestCodec.isSafeGenerationId(entry.operationId)) {
            return "journal operation id is not safe"
        }
        if (entry.generationId != null &&
            !RootfsManifestCodec.isSafeGenerationId(entry.generationId)
        ) {
            return "journal generation id is not safe"
        }
        if (entry.revision < 1) return "journal revision must be positive"
        if (entry.revision == 1 && entry.previousState != null) {
            return "journal previousState is set on the initial revision"
        }
        entry.previousState?.let { previous ->
            if (!JournalTransitions.canTransition(previous, entry.state)) {
                return "journal state ${entry.state} is not reachable from $previous"
            }
        }
        if (entry.attempt < 0) return "journal attempt is negative"
        if (runCatching { Instant.parse(entry.startedAt) }.isFailure) {
            return "journal startedAt is not an ISO-8601 instant"
        }
        if (runCatching { Instant.parse(entry.updatedAt) }.isFailure) {
            return "journal updatedAt is not an ISO-8601 instant"
        }
        if (entry.stagingPaths.size + entry.finalPaths.size > MAX_PATHS) {
            return "journal names too many paths"
        }
        entry.stagingPaths.forEach { path ->
            JournalPathPolicy.validate(path)?.let { return "staging path: $it" }
        }
        entry.finalPaths.forEach { path ->
            JournalPathPolicy.validate(path)?.let { return "final path: $it" }
        }
        if (entry.facts.size > MAX_FACTS) return "journal records too many facts"
        entry.facts.forEach { fact ->
            if (fact.key.isBlank() || fact.key.length > 128 ||
                fact.key.any { it.isISOControl() }
            ) {
                return "journal fact key is blank, too long, or contains a control character"
            }
            if (fact.value.length > MAX_FACT_VALUE_CHARS ||
                fact.value.indexOf('\u0000') >= 0
            ) {
                return "journal fact value is too long or contains a NUL byte"
            }
        }
        entry.failure?.let { failure ->
            if (failure.code.isBlank() || failure.code.length > 128) {
                return "journal failure code is blank or too long"
            }
            if (failure.message.isBlank() || failure.message.length > MAX_FAILURE_MESSAGE_CHARS) {
                return "journal failure message is blank or too long"
            }
            if (failure.detail != null && failure.detail.length > MAX_FAILURE_MESSAGE_CHARS) {
                return "journal failure detail is too long"
            }
        }
        return null
    }

    private fun payloadSha(entry: JournalEntry): String {
        val seed = buildString {
            append(entry.workspaceId).append('|')
            append(entry.generationId ?: "-").append('|')
            append(entry.operationType.name).append('|')
            append(entry.startedAt).append('|')
            entry.stagingPaths.sorted().forEach { append(it).append(',') }
            append('|')
            entry.finalPaths.sorted().forEach { append(it).append(',') }
        }
        return RootfsManifestCodec.sha256Hex(seed)
    }

    companion object {
        const val MAX_ENTRY_BYTES = 1024L * 1024L
        const val MAX_PATHS = 1024
        const val MAX_FACTS = 512
        const val MAX_FACT_VALUE_CHARS = 8192
        const val MAX_FAILURE_MESSAGE_CHARS = 4096
    }
}

object JournalCodec {
    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
    }

    fun encode(entry: JournalEntry): ByteArray =
        (json.encodeToString(JournalEntry.serializer(), entry.canonicalized()) + "\n")
            .toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): JournalEntry? = try {
        json.decodeFromString(JournalEntry.serializer(), String(bytes, Charsets.UTF_8))
    } catch (_: Exception) {
        null
    }
}

/**
 * Journal paths are workspace-relative and disposable-prefix-only. Nothing
 * here deletes; [resolveForCleanup] re-checks the real path on every call and
 * returns null for the live rootfs, a symlink, a `..` path, or an absolute
 * host path.
 */
object JournalPathPolicy {
    private val CLEANUP_PREFIXES = listOf(
        ".staging-rootfs",
        ".staging-rootfs.quarantine-",
        ".import-cache",
        ".linexa/trash"
    )

    fun validate(path: String): String? {
        if (path.isBlank()) return "path is blank"
        if (path.startsWith('/')) return "path is absolute"
        if (path.indexOf('\u0000') >= 0) return "path contains a NUL byte"
        if (path.indexOf('\\') >= 0) return "path contains a backslash"
        val parts = path.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            return "path contains an empty, '.' or '..' segment"
        }
        return null
    }

    fun isCleanupEligible(path: String): Boolean {
        if (validate(path) != null) return false
        return CLEANUP_PREFIXES.any { path == it || path.startsWith("$it/") || path.startsWith("$it-") }
    }

    /**
     * Resolves a journal-named cleanup path. Returns null unless the path is
     * a real directory inside [workspaceBase], under an allowed prefix, and
     * every existing ancestor resolves inside the workspace. Never follows a
     * final symlink and never returns the live rootfs.
     */
    fun resolveForCleanup(workspaceBase: File, path: String): File? {
        if (!isCleanupEligible(path)) return null
        val base = runCatching { workspaceBase.toPath().toRealPath() }.getOrNull() ?: return null
        val candidate = workspaceBase.resolve(path).toPath().normalize()
        if (!candidate.startsWith(base)) return null
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(candidate)) return null
        if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) return null
        val parent = candidate.parent ?: return null
        val parentReal = runCatching { parent.toRealPath() }.getOrNull() ?: return null
        if (!parentReal.startsWith(base)) return null
        return candidate.toFile()
    }
}
