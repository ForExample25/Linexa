package com.fem.linexa.domain.workspace.grants

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A content fingerprint. SHA-256 is authoritative; size and last-modified are
 * cheap pre-checks only, so a changed hash is a change even when the timestamp
 * looks identical.
 */
data class FileFingerprint(
    val sha256: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long? = null
) {
    init {
        require(sha256.isNotBlank()) { "sha256 must not be blank" }
        require(sizeBytes >= 0L) { "sizeBytes must not be negative" }
    }

    fun sameContentAs(other: FileFingerprint?): Boolean =
        other != null && sha256.equals(other.sha256, ignoreCase = true)
}

/** The last successful sync facts for one manifest path. */
data class SyncBaseline(
    val source: FileFingerprint,
    val mirror: FileFingerprint,
    val syncedAtEpochMs: Long = 0L
)

/**
 * The three-way facts for one path: the baseline plus the current version on
 * each side. `null` means the file is absent on that side.
 */
data class SyncSnapshot(
    val baseline: SyncBaseline?,
    val source: FileFingerprint?,
    val mirror: FileFingerprint?
)

sealed interface PullAction {
    data object Nothing : PullAction
    data object AdoptBaseline : PullAction
    data object KeepMirrorPendingUpload : PullAction
    data object PullSource : PullAction
    data object PullSourceAndKeepConflictCopy : PullAction
    data object RestoreFromSource : PullAction
    data object RemoveMirrorEntry : PullAction
    data object KeepLocalSourceDeleted : PullAction
    data object RemoveManifestEntry : PullAction
}

sealed interface PushAction {
    data object Nothing : PushAction
    data object AdoptBaseline : PushAction
    data object UploadGuest : PushAction
    data object UploadGuestAsConflictCopy : PushAction
    data object PullFirst : PushAction
    data object PullSourceNoDelete : PushAction
    data object DeletionNotPropagated : PushAction
    data object KeepLocalSourceDeleted : PushAction
    data object RemoveMirrorEntry : PushAction
    data object RemoveManifestEntry : PushAction
}

/**
 * Pure implementation of the three-way tables.
 *
 * The policy decides; it performs no I/O and never deletes Android content.
 * Guest deletions/renames are intentionally not propagated, the source wins at
 * the canonical path, and every conflicting guest version becomes a visible
 * conflict copy rather than a silent overwrite.
 */
object GrantSyncPolicy {

    fun pull(snapshot: SyncSnapshot): PullAction {
        val baseline = snapshot.baseline
        val source = snapshot.source
        val mirror = snapshot.mirror

        if (baseline == null) {
            return when {
                source == null && mirror == null -> PullAction.Nothing
                source == null -> PullAction.KeepMirrorPendingUpload
                mirror == null -> PullAction.PullSource
                source.sameContentAs(mirror) -> PullAction.AdoptBaseline
                else -> PullAction.PullSourceAndKeepConflictCopy
            }
        }

        val mirrorChanged = changed(baseline.mirror, mirror)
        val sourceChanged = changed(baseline.source, source)
        val mirrorDeleted = mirror == null
        val sourceDeleted = source == null

        return when {
            !mirrorChanged && !sourceChanged -> PullAction.Nothing
            mirrorChanged && !sourceChanged && mirrorDeleted -> PullAction.RestoreFromSource
            mirrorChanged && !sourceChanged -> PullAction.KeepMirrorPendingUpload
            !mirrorChanged && sourceChanged && sourceDeleted -> PullAction.RemoveMirrorEntry
            !mirrorChanged && sourceChanged -> PullAction.PullSource
            mirrorDeleted && sourceDeleted -> PullAction.RemoveManifestEntry
            mirrorDeleted && sourceChanged -> PullAction.PullSource
            sourceDeleted -> PullAction.KeepLocalSourceDeleted
            else -> PullAction.PullSourceAndKeepConflictCopy
        }
    }

    fun push(snapshot: SyncSnapshot): PushAction {
        val baseline = snapshot.baseline
        val source = snapshot.source
        val mirror = snapshot.mirror

        if (baseline == null) {
            return when {
                source == null && mirror == null -> PushAction.Nothing
                mirror == null -> PushAction.PullFirst
                source == null -> PushAction.UploadGuest
                source.sameContentAs(mirror) -> PushAction.AdoptBaseline
                else -> PushAction.UploadGuestAsConflictCopy
            }
        }

        val mirrorChanged = changed(baseline.mirror, mirror)
        val sourceChanged = changed(baseline.source, source)
        val mirrorDeleted = mirror == null
        val sourceDeleted = source == null

        return when {
            !mirrorChanged && !sourceChanged -> PushAction.Nothing
            mirrorChanged && !sourceChanged && mirrorDeleted -> PushAction.DeletionNotPropagated
            mirrorChanged && !sourceChanged -> PushAction.UploadGuest
            !mirrorChanged && sourceChanged && sourceDeleted -> PushAction.RemoveMirrorEntry
            !mirrorChanged && sourceChanged -> PushAction.PullFirst
            mirrorDeleted && sourceDeleted -> PushAction.RemoveManifestEntry
            mirrorDeleted && sourceChanged -> PushAction.PullSourceNoDelete
            mirrorDeleted -> PushAction.DeletionNotPropagated
            sourceDeleted -> PushAction.KeepLocalSourceDeleted
            else -> PushAction.UploadGuestAsConflictCopy
        }
    }

    private fun changed(baseline: FileFingerprint, current: FileFingerprint?): Boolean =
        current == null || !current.sameContentAs(baseline)
}

/**
 * Bounded conflict-copy budget for one sync. Past the limit the engine stops
 * with `TOO_MANY_CONFLICTS` and keeps both sides; this object only counts.
 */
class ConflictCopyBudget(
    private val limit: Int = GrantLimits.MAX_CONFLICT_COPIES_PER_SYNC
) {
    init {
        require(limit >= 0) { "limit must not be negative" }
    }

    var used: Int = 0
        private set

    val remaining: Int get() = limit - used

    fun tryAcquire(): Boolean {
        if (used >= limit) return false
        used++
        return true
    }
}

/**
 * Deterministic, user-visible conflict names:
 * `"<base> (conflict YYYY-MM-DD HHMMSS)<ext>"`, then `-2`, `-3` on collision.
 *
 * The result is a single safe display segment, capped at the configured byte
 * limit. It is never used as a provider document id.
 */
object ConflictCopyNames {

    private val TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmmss", Locale.ROOT)
    private val ILLEGAL = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")

    fun timestamp(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))

    fun name(
        originalName: String,
        timestamp: String,
        existingNames: Set<String> = emptySet()
    ): String {
        val sanitized = sanitize(originalName)
        val (base, extension) = splitExtension(sanitized)
        val suffix = " (conflict $timestamp)"

        var attempt = 1
        while (true) {
            val ordinal = if (attempt == 1) "" else "-$attempt"
            val tail = "$suffix$ordinal$extension"
            val available = GrantLimits.MAX_DISPLAY_NAME_BYTES - tail.toByteArray(StandardCharsets.UTF_8).size
            val candidate = truncateUtf8(base, available) + tail
            if (candidate !in existingNames) return candidate
            attempt++
        }
    }

    private fun sanitize(name: String): String {
        val cleaned = ILLEGAL.replace(name, "_").trim()
        return cleaned.ifBlank { "file" }
    }

    private fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return name to ""
        val extension = name.substring(dot)
        if (extension.length > 16) return name to ""
        if (extension.any { !(it.isLetterOrDigit() || it == '.') }) return name to ""
        return name.substring(0, dot) to extension
    }

    private fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (value.toByteArray(StandardCharsets.UTF_8).size <= maxBytes) return value
        val builder = StringBuilder()
        var bytes = 0
        for (char in value) {
            val charBytes = char.toString().toByteArray(StandardCharsets.UTF_8).size
            if (bytes + charBytes > maxBytes) break
            builder.append(char)
            bytes += charBytes
        }
        return builder.toString()
    }
}

enum class PathValidationCode {
    ABSOLUTE,
    EMPTY,
    EMPTY_SEGMENT,
    DOT_SEGMENT,
    SEPARATOR,
    CONTROL_CHARACTER,
    TOO_DEEP,
    TOO_LONG,
    SEGMENT_TOO_LONG
}

sealed interface PathValidationResult {
    data class Valid(val segments: List<String>) : PathValidationResult
    data class Invalid(val code: PathValidationCode) : PathValidationResult
}

/**
 * Validates a mirror-relative safe path. Provider names are mapped to these
 * paths by the sync engine; a `..`, absolute path, control character or
 * overlong component is rejected before it can reach the filesystem.
 */
object GrantPathPolicy {

    fun validate(relativePath: String): PathValidationResult {
        if (relativePath.isEmpty()) return PathValidationResult.Invalid(PathValidationCode.EMPTY)
        if (relativePath.startsWith('/')) return PathValidationResult.Invalid(PathValidationCode.ABSOLUTE)
        if (relativePath.contains('\\')) return PathValidationResult.Invalid(PathValidationCode.SEPARATOR)
        if (relativePath.any { it.isISOControl() }) {
            return PathValidationResult.Invalid(PathValidationCode.CONTROL_CHARACTER)
        }
        if (relativePath.toByteArray(StandardCharsets.UTF_8).size > GrantLimits.MAX_PATH_BYTES) {
            return PathValidationResult.Invalid(PathValidationCode.TOO_LONG)
        }

        val segments = relativePath.split('/')
        if (segments.any { it.isEmpty() }) return PathValidationResult.Invalid(PathValidationCode.EMPTY_SEGMENT)
        if (segments.any { it == "." || it == ".." }) {
            return PathValidationResult.Invalid(PathValidationCode.DOT_SEGMENT)
        }
        if (segments.size > GrantLimits.MAX_DIRECTORY_DEPTH) {
            return PathValidationResult.Invalid(PathValidationCode.TOO_DEEP)
        }
        if (segments.any {
                it.toByteArray(StandardCharsets.UTF_8).size > GrantLimits.MAX_DISPLAY_NAME_BYTES
            }
        ) {
            return PathValidationResult.Invalid(PathValidationCode.SEGMENT_TOO_LONG)
        }
        return PathValidationResult.Valid(segments)
    }
}
