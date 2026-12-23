package com.fem.linexa.service.rootfs.integrity

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.UUID

/**
 * Host-side storage for the integrity state.
 *
 * Everything lives under `{workspace}/.linexa/`, which is **outside** the
 * guest-visible `{workspace}/rootfs/` directory. A guest process running under
 * PRoot cannot name or modify these files: its `/` is the rootfs. This is the
 * manifest's primary protection against guest tampering. It does not protect
 * against a compromised app UID or a host-level attacker, which is documented
 * in `MANIFEST_V1_SPEC.md`.
 *
 * Writes are temp-file + fsync + atomic rename. Reads reject symlinks and
 * oversized files. No operation follows a link out of the workspace.
 */
class RootfsIntegrityStore(val workspaceBase: File) {

    val linexaDir: File = File(workspaceBase, LINEXA_DIR_NAME)
    val manifestFile: File = File(linexaDir, RootfsManifest.MANIFEST_FILE_NAME)
    val anchorFile: File = File(linexaDir, RootfsManifest.ANCHOR_FILE_NAME)
    val generationFile: File = File(linexaDir, GENERATION_FILE_NAME)
    val ledgerFile: File = File(linexaDir, LEDGER_FILE_NAME)
    val journalDir: File = File(linexaDir, JOURNAL_DIR_NAME)
    val historyDir: File = File(linexaDir, HISTORY_DIR_NAME)
    val recoveryDir: File = File(linexaDir, RECOVERY_DIR_NAME)
    val generationLockFile: File = File(linexaDir, "generation.lock")
    val operationLockFile: File = File(linexaDir, "operations.lock")

    sealed interface ManifestRead {
        data class Missing(val file: File) : ManifestRead
        data class Unreadable(val reason: String) : ManifestRead
        data class Invalid(val reason: String) : ManifestRead
        data class Unsupported(val schemaVersion: Int, val reason: String) : ManifestRead
        data class Valid(
            val manifest: RootfsManifest,
            val bytes: ByteArray,
            val sha256: String
        ) : ManifestRead
    }

    sealed interface AnchorRead {
        data class Missing(val file: File) : AnchorRead
        data class Invalid(val reason: String) : AnchorRead
        data class Valid(val anchor: ManifestAnchor) : AnchorRead
    }

    sealed interface WriteResult {
        data class Success(val sha256: String, val size: Long) : WriteResult
        data class Partial(val sha256: String, val reason: String) : WriteResult
        data class Failure(val reason: String) : WriteResult
    }

    fun ensureLayout(): String? {
        return try {
            if (!workspaceBase.exists() && !workspaceBase.mkdirs()) {
                return "workspace directory cannot be created"
            }
            if (!workspaceBase.isDirectory) return "workspace path is not a directory"
            val baseReal = workspaceBase.toPath().toRealPath()
            if (Files.isSymbolicLink(linexaDir.toPath())) {
                return "workspace .linexa is a symlink"
            }
            if (linexaDir.exists() && !linexaDir.isDirectory) {
                return "workspace .linexa is not a directory"
            }
            Files.createDirectories(linexaDir.toPath())
            val linexaReal = linexaDir.toPath().toRealPath()
            if (!linexaReal.startsWith(baseReal)) {
                return "workspace .linexa resolves outside the workspace"
            }
            listOf(journalDir, historyDir, recoveryDir).forEach { dir ->
                if (Files.isSymbolicLink(dir.toPath())) {
                    return "workspace state directory '${dir.name}' is a symlink"
                }
                Files.createDirectories(dir.toPath())
                if (!dir.toPath().toRealPath().startsWith(linexaReal)) {
                    return "workspace state directory '${dir.name}' escapes .linexa"
                }
            }
            null
        } catch (e: Exception) {
            "workspace state layout failed: ${e.message}"
        }
    }

    fun readManifest(): ManifestRead {
        val read = readBytes(manifestFile, RootfsManifestCodec.MAX_MANIFEST_BYTES)
        return when (read) {
            is BytesRead.Missing -> ManifestRead.Missing(manifestFile)
            is BytesRead.Failure -> ManifestRead.Unreadable(read.reason)
            is BytesRead.Success -> when (val decoded = RootfsManifestCodec.decode(read.bytes)) {
                is RootfsManifestCodec.DecodeResult.Valid -> ManifestRead.Valid(
                    manifest = decoded.manifest,
                    bytes = read.bytes,
                    sha256 = RootfsManifestCodec.sha256(read.bytes)
                )
                is RootfsManifestCodec.DecodeResult.Unsupported -> ManifestRead.Unsupported(
                    decoded.schemaVersion,
                    decoded.reason
                )
                is RootfsManifestCodec.DecodeResult.Invalid -> ManifestRead.Invalid(decoded.reason)
            }
        }
    }

    fun readAnchor(): AnchorRead {
        val read = readBytes(anchorFile, 1024L * 1024L)
        return when (read) {
            is BytesRead.Missing -> AnchorRead.Missing(anchorFile)
            is BytesRead.Failure -> AnchorRead.Invalid(read.reason)
            is BytesRead.Success -> {
                val anchor = RootfsManifestCodec.decodeAnchor(read.bytes)
                if (anchor == null) {
                    AnchorRead.Invalid("manifest anchor is not valid JSON or does not match its schema")
                } else {
                    AnchorRead.Valid(anchor)
                }
            }
        }
    }

    fun writeManifest(manifest: RootfsManifest): WriteResult {
        ensureLayout()?.let { return WriteResult.Failure(it) }
        val bytes = RootfsManifestCodec.encode(manifest)
        val sha = RootfsManifestCodec.sha256(bytes)
        val manifestWrite = atomicWrite(manifestFile, bytes)
        if (manifestWrite != null) return WriteResult.Failure(manifestWrite)
        val anchor = ManifestAnchor(
            workspaceId = manifest.workspaceId,
            generationId = manifest.generationId,
            manifestSha256 = sha,
            manifestSize = bytes.size.toLong(),
            createdAt = manifest.createdAt
        )
        val anchorWrite = atomicWrite(anchorFile, RootfsManifestCodec.encodeAnchor(anchor))
        return if (anchorWrite == null) {
            WriteResult.Success(sha, bytes.size.toLong())
        } else {
            WriteResult.Partial(sha, "manifest written but anchor failed: $anchorWrite")
        }
    }

    fun writeAnchor(anchor: ManifestAnchor): String? {
        ensureLayout()?.let { return it }
        return atomicWrite(anchorFile, RootfsManifestCodec.encodeAnchor(anchor))
    }

    fun readGeneration(): GenerationRead {
        val read = readBytes(generationFile, 1024L * 1024L)
        return when (read) {
            is BytesRead.Missing -> GenerationRead.Missing(generationFile)
            is BytesRead.Failure -> GenerationRead.Corrupt(read.reason)
            is BytesRead.Success -> {
                val record = RootfsGenerationCodec.decode(read.bytes)
                if (record == null) {
                    GenerationRead.Corrupt("generation record is not valid JSON or does not match its schema")
                } else if (!RootfsGenerationCodec.encode(record).contentEquals(read.bytes)) {
                    GenerationRead.Corrupt("generation record bytes are not canonical")
                } else {
                    GenerationRead.Valid(record)
                }
            }
        }
    }

    fun writeGeneration(record: GenerationRecord): String? {
        ensureLayout()?.let { return it }
        return atomicWrite(generationFile, RootfsGenerationCodec.encode(record))
    }

    fun appendLedger(event: GenerationLedgerEvent): String? {
        ensureLayout()?.let { return it }
        val line = RootfsGenerationCodec.encodeLedgerLine(event)
        return try {
            if (Files.isSymbolicLink(ledgerFile.toPath())) return "generation ledger is a symlink"
            FileOutputStream(ledgerFile, true).use { out ->
                out.write(line)
                out.flush()
                out.fd.sync()
            }
            null
        } catch (e: Exception) {
            "generation ledger append failed: ${e.message}"
        }
    }

    fun readLedger(): GenerationLedgerRead {
        if (!ledgerFile.exists()) return GenerationLedgerRead(emptyList(), 0, missing = true)
        if (Files.isSymbolicLink(ledgerFile.toPath())) {
            return GenerationLedgerRead(emptyList(), 1, missing = false)
        }
        return try {
            val events = mutableListOf<GenerationLedgerEvent>()
            var corrupt = 0
            Files.newBufferedReader(ledgerFile.toPath(), Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isNotBlank()) {
                        val event = RootfsGenerationCodec.decodeLedgerLine(line)
                        if (event == null) corrupt++ else events += event
                    }
                }
            }
            GenerationLedgerRead(events, corrupt, missing = false)
        } catch (_: Exception) {
            GenerationLedgerRead(emptyList(), 1, missing = false)
        }
    }

    /** Copies the current manifest + anchor into the per-generation history. */
    fun archiveCurrentGeneration(generationId: String): String? {
        if (!RootfsManifestCodec.isSafeGenerationId(generationId)) {
            return "cannot archive an unsafe generation id"
        }
        ensureLayout()?.let { return it }
        val manifest = readBytes(manifestFile, RootfsManifestCodec.MAX_MANIFEST_BYTES)
        if (manifest !is BytesRead.Success) return "current manifest is not readable"
        val anchor = readBytes(anchorFile, 1024L * 1024L)
        if (anchor !is BytesRead.Success) return "current anchor is not readable"
        val dir = File(historyDir, generationId)
        if (Files.isSymbolicLink(dir.toPath())) return "generation history directory is a symlink"
        if (!dir.exists() && !dir.mkdirs()) return "generation history directory cannot be created"
        val realHistory = runCatching { historyDir.toPath().toRealPath() }.getOrNull()
            ?: return "generation history directory cannot be resolved"
        val realDir = runCatching { dir.toPath().toRealPath() }.getOrNull()
            ?: return "generation history directory cannot be resolved"
        if (!realDir.startsWith(realHistory)) return "generation history directory escapes .linexa"
        atomicWrite(File(dir, RootfsManifest.MANIFEST_FILE_NAME), manifest.bytes)?.let { return it }
        atomicWrite(File(dir, RootfsManifest.ANCHOR_FILE_NAME), anchor.bytes)?.let { return it }
        return null
    }

    fun readArchivedManifest(generationId: String): ArchivedManifest? {
        if (!RootfsManifestCodec.isSafeGenerationId(generationId)) return null
        val dir = File(historyDir, generationId)
        val manifest = readBytes(File(dir, RootfsManifest.MANIFEST_FILE_NAME), RootfsManifestCodec.MAX_MANIFEST_BYTES)
        val anchor = readBytes(File(dir, RootfsManifest.ANCHOR_FILE_NAME), 1024L * 1024L)
        if (manifest !is BytesRead.Success || anchor !is BytesRead.Success) return null
        return ArchivedManifest(manifest.bytes, anchor.bytes)
    }

    fun restoreArchivedManifest(generationId: String): String? {
        val archived = readArchivedManifest(generationId) ?: return "archived manifest is missing"
        ensureLayout()?.let { return it }
        atomicWrite(manifestFile, archived.manifestBytes)?.let { return it }
        atomicWrite(anchorFile, archived.anchorBytes)?.let { return it }
        return null
    }

    /**
     * Copies any existing manifest/anchor/generation bytes into
     * `history/quarantine-<label>/` before a replacement or legacy migration
     * overwrites them. Unreadable state is preserved as evidence; the copy is
     * never used as a trust anchor.
     */
    fun quarantineState(label: String): String? {
        if (!label.matches(Regex("[A-Za-z0-9._-]{1,64}"))) {
            return "quarantine label is not safe"
        }
        ensureLayout()?.let { return it }
        val dir = File(historyDir, "quarantine-$label")
        if (Files.isSymbolicLink(dir.toPath())) return "quarantine directory is a symlink"
        if (!dir.exists() && !dir.mkdirs()) return "quarantine directory cannot be created"
        val realHistory = runCatching { historyDir.toPath().toRealPath() }.getOrNull()
            ?: return "generation history directory cannot be resolved"
        val realDir = runCatching { dir.toPath().toRealPath() }.getOrNull()
            ?: return "quarantine directory cannot be resolved"
        if (!realDir.startsWith(realHistory)) return "quarantine directory escapes .linexa"
        var copied = 0
        listOf(
            manifestFile to RootfsManifest.MANIFEST_FILE_NAME,
            anchorFile to RootfsManifest.ANCHOR_FILE_NAME,
            generationFile to GENERATION_FILE_NAME
        ).forEach { (source, name) ->
            val read = readBytes(source, RootfsManifestCodec.MAX_MANIFEST_BYTES)
            if (read is BytesRead.Success) {
                atomicWrite(File(dir, name), read.bytes)?.let { return it }
                copied++
            }
        }
        return if (copied == 0) null else null
    }

    fun generationLock(): WorkspaceLock = WorkspaceLock(generationLockFile)

    /**
     * Serializes whole captures and rollbacks. The generation lock alone only
     * protects individual record writes; without this lock two captures can
     * interleave archive / PENDING / manifest / commit and one can restore a
     * stale previous manifest over the other.
     */
    fun operationLock(): WorkspaceLock = WorkspaceLock(operationLockFile)

    fun recoveryLock(generationId: String): WorkspaceLock? {
        if (!RootfsManifestCodec.isSafeGenerationId(generationId)) return null
        ensureLayout()?.let { return null }
        return WorkspaceLock(File(linexaDir, "recovery-$generationId.lock"))
    }

    fun journalFile(operationId: String): File? {
        if (!RootfsManifestCodec.isSafeGenerationId(operationId)) return null
        return File(journalDir, "$operationId.json")
    }

    fun recoveryEvidenceDir(operationId: String): File? {
        if (!RootfsManifestCodec.isSafeGenerationId(operationId)) return null
        ensureLayout()?.let { return null }
        val dir = File(recoveryDir, operationId)
        if (Files.isSymbolicLink(dir.toPath())) return null
        if (!dir.exists() && !dir.mkdirs()) return null
        return dir
    }

    fun atomicWrite(target: File, bytes: ByteArray): String? {
        ensureLayout()?.let { return it }
        val parent = target.parentFile ?: return "target has no parent"
        val realLinexa = runCatching { linexaDir.toPath().toRealPath() }.getOrNull()
            ?: return "workspace state directory cannot be resolved"
        val realParent = runCatching { parent.toPath().toRealPath() }.getOrNull()
            ?: return "target parent cannot be resolved"
        if (!realParent.startsWith(realLinexa)) return "target parent escapes .linexa"
        if (target.exists() && target.isDirectory) return "target is a directory"
        val temp = File(parent, ".${target.name}.tmp-${UUID.randomUUID()}")
        return try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            // Best-effort durability for the rename itself. Not every Android
            // filesystem allows a directory channel; failure is not fatal
            // because the file contents were already fsynced.
            runCatching {
                FileChannel.open(parent.toPath(), StandardOpenOption.READ).use {
                    it.force(true)
                }
            }
            null
        } catch (e: Exception) {
            runCatching { temp.delete() }
            "atomic write of '${target.name}' failed: ${e.message}"
        }
    }

    private sealed interface BytesRead {
        data class Missing(val file: File) : BytesRead
        data class Failure(val reason: String) : BytesRead
        data class Success(val bytes: ByteArray) : BytesRead
    }

    private fun readBytes(file: File, maxBytes: Long): BytesRead {
        return try {
            if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return BytesRead.Missing(file)
            }
            if (Files.isSymbolicLink(file.toPath())) {
                return BytesRead.Failure("'${file.name}' is a symlink")
            }
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return BytesRead.Failure("'${file.name}' is not a regular file")
            }
            val size = Files.size(file.toPath())
            if (size > maxBytes) {
                return BytesRead.Failure("'${file.name}' exceeds the $maxBytes-byte read limit")
            }
            BytesRead.Success(Files.readAllBytes(file.toPath()))
        } catch (e: IOException) {
            BytesRead.Failure("'${file.name}' cannot be read: ${e.message}")
        } catch (e: SecurityException) {
            BytesRead.Failure("'${file.name}' cannot be read: ${e.message}")
        }
    }

    data class ArchivedManifest(val manifestBytes: ByteArray, val anchorBytes: ByteArray)

    data class GenerationLedgerRead(
        val events: List<GenerationLedgerEvent>,
        val corruptLines: Int,
        val missing: Boolean
    )

    companion object {
        const val LINEXA_DIR_NAME = ".linexa"
        const val GENERATION_FILE_NAME = "generation.v1.json"
        const val LEDGER_FILE_NAME = "generation-ledger.v1.jsonl"
        const val JOURNAL_DIR_NAME = "journal"
        const val HISTORY_DIR_NAME = "history"
        const val RECOVERY_DIR_NAME = "recovery"
    }
}

/** A best-effort advisory lock over a host-side state file. */
class WorkspaceLock(private val file: File) : Closeable {
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    fun tryAcquire(): Boolean {
        if (lock != null) return true
        return try {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            val opened = FileChannel.open(
                file.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
            )
            val acquired = try {
                opened.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (acquired == null) {
                runCatching { opened.close() }
                false
            } else {
                channel = opened
                lock = acquired
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    override fun close() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        lock = null
        channel = null
    }
}

internal fun secureRandomHex(bytes: Int = 16): String {
    val data = ByteArray(bytes)
    SecureRandom().nextBytes(data)
    return data.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
