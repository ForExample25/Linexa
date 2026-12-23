package com.fem.linexa.domain.workspace

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import com.fem.linexa.core.logging.Logger
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Full metadata for a Workspace. This is the Room entity and the
 * domain model. Schema version enables future Room migrations.
 */
@Entity(tableName = "workspaces")
@TypeConverters(
    WorkspaceStatusConverter::class,
    MapConverter::class,
    BooleanMapConverter::class,
    DistroInfoConverter::class,
    RuntimeConfigConverter::class,
    TerminalSettingsConverter::class,
    DesktopSettingsConverter::class
)
data class WorkspaceMetadata(
    @PrimaryKey
    val id: String,
    val schemaVersion: Int = 1,
    val status: WorkspaceStatus,
    val distro: DistroInfo,
    val displayName: String,
    val avatarLetter: String,
    val avatarColorHex: String,
    /**
     * **diagnostic only.** The workspace ID is the
     * single rootfs identity: every production launch path derives the path
     * from the id via `WorkspaceFileManager.getRootfsPath(id)`, and no
     * launch path reads this field. It is still WRITTEN from the same
     * authority (install/import), so it records where the rootfs is
     * expected to live — useful in exports/debug captures — and the
     * startup backfill repairs a row whose stored value disagrees with the
     * derived path (`WorkspaceMetadataBackfillManager`). Like the inert
     * plugin column below, it is kept rather than repurposed because
     * removing a column changes the Room schema.
     */
    val rootfsPath: String,
    val createdAt: Long,
    val lastLaunchedAt: Long? = null,
    val runtimeConfig: RuntimeConfig,
    val terminalSettings: TerminalSettings,
    val desktopSettings: DesktopSettings? = null,
    val featureToggles: Map<String, Boolean>,
    /**
     * **inert.** A leftover of the plugin cut with zero readers
     * and zero writers — no code path ever populates it. It is kept rather
     * than deleted because removing a column changes the Room schema and
     * would require a migration + version bump for no functional gain, and it
     * is where a future plugin layer would store per-workspace config. Do not
     * treat it as live state or start reading it without reinstating that
     * layer (which reopens).
     */
    val pluginConfig: Map<String, String> = emptyMap(),
    val attributes: Map<String, String> = emptyMap()
)

@Serializable
data class DistroInfo(
    val name: String,
    val version: String,
    val arch: String
)

@Serializable
data class RuntimeConfig(
    val bindMounts: List<String> = emptyList(),
    val environmentVars: Map<String, String> = emptyMap(),
    /**
     * per-workspace launch-shell override (absolute guest path), or
     * null to keep the default `resolveShellPath` fallback
     * (`/bin/bash` → `/usr/bin/bash` → `/bin/sh`). Mirrored from
     * `config.yaml` `linexa.launch.shell` at import; the launch path reads
     * config.yaml directly (fail-open,), so this is a snapshot, never
     * authoritative at launch. Absent in workspaces created before
     * (deserializes to null via the default).
     */
    val launchShell: String? = null,
    /**
     * argv fragments for the interactive login shell (replaces the
     * default `--login` when non-empty). Requires [launchShell] — enforced
     * by the config.yaml parser at import. Typed argv tokens only; never
     * shell-interpreted.
     */
    val launchShellArgs: List<String> = emptyList(),
    /**
     * additional PRoot bind mounts beyond the built-in defaults
     * (`/dev`, `/proc`, `/sys`, shared storage), each a typed host/guest
     * pair appended as a single `-b host:guest` argv token. Additive only —
     * the default mounts can never be removed or replaced.
     */
    val extraBindMounts: List<BindMount> = emptyList()
)

/** a typed PRoot bind mount pair (host path on device → guest path in rootfs). */
@Serializable
data class BindMount(
    val host: String,
    val guest: String
)

@Serializable
data class TerminalSettings(
    val fontSize: Int = 14,
    val fontFamily: String = "monospace",
    val colorScheme: String = "dark"
)

@Serializable
data class DesktopSettings(
    val displayScale: Float = 1.0f,
    val colorDepth: Int = 32
)

class WorkspaceStatusConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromStatus(status: WorkspaceStatus): String = json.encodeToString(status)

    /**
     * F15 (R2): an unreadable stored status must never become `Ready`.
     *
     * The previous fallback returned `WorkspaceStatus.Ready` for any decode
     * failure, so a corrupt row could present (and, after the launch disk
     * gate, potentially launch) an unverified workspace. `Broken` is the
     * safest existing representation: the launch validator blocks it, the list
     * groups it as broken, Retry is offered, and no automatic path deletes it.
     *
     * The raw value is not discarded silently: a bounded, control-character
     * escaped excerpt is carried in [WorkspaceStatus.Broken.reason] and the
     * same bounded excerpt is logged at WARN. Only the excerpt prefix is
     * escaped, so a corrupt multi-megabyte value cannot allocate an escaped
     * copy of itself just to produce 160 characters. Unknown *fields* still
     * decode normally (`ignoreUnknownKeys` is intentional forward
     * compatibility), and this adds no plain-string legacy path.
     */
    @TypeConverter
    fun toStatus(json: String): WorkspaceStatus =
        runCatching { this.json.decodeFromString<WorkspaceStatus>(json) }
            .getOrElse { error ->
                val excerpt = boundedExcerpt(json)
                Logger.w(
                    TAG,
                    "Unreadable workspace status JSON — treating row as Broken. " +
                        "value=$excerpt error=${error.message}"
                )
                WorkspaceStatus.Broken("Stored workspace status could not be read: $excerpt")
            }

    /**
     * 160 characters plus an ellipsis marker; control characters escaped.
     *
     * R2 hardening: escape only the prefix needed for the excerpt instead of
     * escaping the entire stored value first. The old order allocated an
     * escaped copy proportional to the corrupt column's size before applying
     * the 160-character bound.
     */
    private fun boundedExcerpt(raw: String): String {
        if (raw.isEmpty()) return "<empty>"
        val escaped = StringBuilder(MAX_EXCERPT_CHARS + 8)
        var index = 0
        while (index < raw.length && escaped.length < MAX_EXCERPT_CHARS) {
            val ch = raw[index]
            when {
                ch == '\\' -> escaped.append("\\\\")
                ch == '\n' -> escaped.append("\\n")
                ch == '\r' -> escaped.append("\\r")
                ch == '\t' -> escaped.append("\\t")
                ch.isISOControl() -> escaped.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else -> escaped.append(ch)
            }
            index++
        }
        val prefix = if (escaped.length <= MAX_EXCERPT_CHARS) {
            escaped.toString()
        } else {
            escaped.take(MAX_EXCERPT_CHARS).toString()
        }
        return if (index < raw.length || escaped.length > MAX_EXCERPT_CHARS) {
            prefix + "…"
        } else {
            prefix
        }
    }

    private companion object {
        const val TAG = "WorkspaceStatus"
        const val MAX_EXCERPT_CHARS = 160
    }
}

class MapConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromMap(map: Map<String, String>): String = json.encodeToString(map)

    @TypeConverter
    fun toMap(json: String): Map<String, String> = runCatching { this.json.decodeFromString<Map<String, String>>(json) }
        .getOrElse { emptyMap() }
}

class BooleanMapConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromMap(map: Map<String, Boolean>): String = json.encodeToString(map)

    @TypeConverter
    fun toMap(json: String): Map<String, Boolean> = runCatching { this.json.decodeFromString<Map<String, Boolean>>(json) }
        .getOrElse { emptyMap() }
}

class DistroInfoConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromDistroInfo(distro: DistroInfo): String = json.encodeToString(distro)

    @TypeConverter
    fun toDistroInfo(json: String): DistroInfo = runCatching { this.json.decodeFromString<DistroInfo>(json) }
        .getOrElse { DistroInfo(name = "Unknown", version = "", arch = "") }
}

class RuntimeConfigConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromRuntimeConfig(config: RuntimeConfig): String = json.encodeToString(config)

    @TypeConverter
    fun toRuntimeConfig(json: String): RuntimeConfig = runCatching { this.json.decodeFromString<RuntimeConfig>(json) }
        .getOrElse { RuntimeConfig() }
}

class TerminalSettingsConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromTerminalSettings(settings: TerminalSettings): String = json.encodeToString(settings)

    @TypeConverter
    fun toTerminalSettings(json: String): TerminalSettings = runCatching { this.json.decodeFromString<TerminalSettings>(json) }
        .getOrElse { TerminalSettings() }
}

class DesktopSettingsConverter {
    private val json = Json { ignoreUnknownKeys = true }

    @TypeConverter
    fun fromDesktopSettings(settings: DesktopSettings?): String {
        return if (settings != null) json.encodeToString(settings) else ""
    }

    @TypeConverter
    fun toDesktopSettings(json: String): DesktopSettings? {
        return if (json.isBlank()) null else runCatching { this.json.decodeFromString<DesktopSettings>(json) }.getOrNull()
    }
}
