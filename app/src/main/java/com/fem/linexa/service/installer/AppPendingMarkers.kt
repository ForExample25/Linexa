package com.fem.linexa.service.installer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * the durable record of an app package operation that is in flight.
 *
 * The coordinator keeps [AppInstallCoordinator.JobState] only in memory, so a
 * process death mid-install used to leave the launcher on "Unknown state" with
 * no hint that dpkg may have been interrupted. This marker is written to the
 * workspace row before the guest command starts and cleared on the job's one
 * terminal transition. A marker found at startup therefore means exactly one
 * thing: the process died while the operation was still running.
 *
 * The marker deliberately lives in [WorkspaceMetadata.attributes] rather than
 * in `PackageOperationJournal`:
 *
 *  - the journal is rooted in the workspace's on-disk `.linexa` tree, records
 *    package-manager intent without an app id, and its recovery only marks
 *    entries INTERRUPTED — it cannot answer "which catalog app is this?" nor
 *    clear one app after its probe;
 *  - attributes are already the durable, transactional, per-workspace map that
 *    survives process death and is observed by the UI through Room.
 *
 * See ADR-30 in `docs/decisions/ADR_REGISTER.md` for the full decision.
 */
enum class PendingOperation { INSTALL, REMOVE }

/** One app's persisted in-flight operation. */
data class PendingAppOperation(
    val appId: String,
    val operation: PendingOperation,
    val sinceEpochMs: Long
)

/**
 * Pure JSON codec for the `app.pending` attribute.
 *
 * Shape (one small object per in-flight app):
 * ```json
 * {"builtin:python":{"op":"install","since":1700000000000}}
 * ```
 *
 * Parsing is tolerant by design: a corrupt or partially written value yields
 * only the entries it can understand, never an exception. Startup
 * reconciliation rewrites the canonical form, so an unknown operation or a
 * malformed entry is dropped instead of keeping an app Interrupted forever.
 */
object AppPendingMarkers {

    /** The single non-secret attribute key that holds every app marker. */
    const val ATTRIBUTE_KEY = "app.pending"

    fun parse(raw: String?): Map<String, PendingAppOperation> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = runCatching {
            Json.parseToJsonElement(raw) as? JsonObject
        }.getOrNull() ?: return emptyMap()

        return buildMap {
            for ((appId, element) in root) {
                if (appId.isBlank()) continue
                val entry = element as? JsonObject ?: continue
                val opElement = entry["op"] as? JsonPrimitive ?: continue
                val sinceElement = entry["since"] as? JsonPrimitive ?: continue
                val operation = when (opElement.contentOrNull?.lowercase()) {
                    "install" -> PendingOperation.INSTALL
                    "remove" -> PendingOperation.REMOVE
                    else -> continue
                }
                val since = sinceElement.longOrNull ?: continue
                put(appId, PendingAppOperation(appId, operation, since))
            }
        }
    }

    /** Canonical JSON for [markers]; an empty map encodes as `{}`. */
    fun encode(markers: Map<String, PendingAppOperation>): String {
        if (markers.isEmpty()) return "{}"
        return buildJsonObject {
            for ((appId, marker) in markers) {
                put(
                    appId,
                    buildJsonObject {
                        put("op", marker.operation.name.lowercase())
                        put("since", marker.sinceEpochMs)
                    }
                )
            }
        }.toString()
    }

    /** [raw] with [marker] added/overwritten; other apps keep their markers. */
    fun withMarker(raw: String?, marker: PendingAppOperation): String =
        encode(parse(raw) + (marker.appId to marker))

    /**
     * [raw] with [appIds] removed, or null when no marker remains so the
     * caller can remove the attribute instead of persisting `{}`.
     */
    fun withoutApps(raw: String?, appIds: Collection<String>): String? {
        val remaining = parse(raw) - appIds.toSet()
        return if (remaining.isEmpty()) null else encode(remaining)
    }

    /**
     * [raw] with entries at or before [beforeEpochMs] removed for [appIds].
     *
     * Used by the post-probe cleanup: a probe that started at T must not clear
     * a marker written by a newer job that started after T (otherwise a crash
     * during that newer job would go unreported).
     */
    fun withoutAppsBefore(
        raw: String?,
        appIds: Collection<String>,
        beforeEpochMs: Long
    ): String? {
        val ids = appIds.toSet()
        val remaining = parse(raw).filterNot { (appId, marker) ->
            appId in ids && marker.sinceEpochMs <= beforeEpochMs
        }
        return if (remaining.isEmpty()) null else encode(remaining)
    }
}
