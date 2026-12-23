package com.fem.linexa.service.runtime.ownership

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure, dormant ownership-journal contract (schema v1).
 *
 * This file intentionally contains **no** Android/Java file I/O, no marker or
 * recovery-sidecar codec, no boot-ID reader, no process discovery/signaling,
 * and no production caller. It defines the per-workspace
 * `.runtime-ownership.json` model, a deterministic canonical JSON codec with a
 * SHA-256 payload digest, strict fail-closed parsing/validation, and pure
 * in-memory state transitions for the initial contract scope.
 *
 * Safety boundaries:
 * - A snapshot is a claim, never authority to signal. Persistence/recovery
 *   consumers must still require fresh `/proc` identity, UID, boot-ID and
 *   complete-scan checks.
 * - Checksum detects accidental corruption/torn writes only; it is not a MAC
 *   and does not defend against a malicious same-UID writer (outside threat
 *   model).
 * - The parser never partially trusts corrupt/invalid input and never repairs
 *   or deletes it.
 */
object RuntimeOwnershipJournal {

    const val FORMAT = "linexa-runtime-ownership"
    const val VERSION = 1

    /** Maximum accepted encoded document size (a journal is intentionally tiny). */
    const val MAX_DOCUMENT_BYTES = 1_048_576

    /** Maximum JSON nesting depth accepted by the strict parser. */
    private const val MAX_JSON_DEPTH = 24

    /** Maximum optional diagnostic scratch-scope length. */
    const val MAX_SCRATCH_SCOPE_LENGTH = 256

    private val CANONICAL_UUID = Regex(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    )
    private val WORKSPACE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private val COMPONENT_SUFFIX = Regex("^[A-Za-z0-9._-]{1,128}$")
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    private val ENVELOPE_KEYS = setOf("format", "version", "sha256", "payload")
    private val PAYLOAD_KEYS = setOf(
        "workspaceId", "bootId", "ownerRuntimeId", "revision", "runtime", "components"
    )
    private val RUNTIME_KEYS = setOf("recordId", "state", "startedAtEpochMs")
    private val COMPONENT_REQUIRED_KEYS = setOf(
        "recordId", "componentKey", "kind", "state", "createdAtEpochMs", "identity"
    )
    private val COMPONENT_OPTIONAL_KEYS = setOf("scratchScope")
    private val IDENTITY_KEYS = setOf("pid", "startTimeTicks", "uid", "pgid")

    // ── Model ────────────────────────────────────────────────────────────

    enum class ComponentKind(val wireName: String, val keyPrefix: String) {
        PTY("PTY", "pty:"),
        EXEC("EXEC", "exec:"),
        DAEMON("DAEMON", "daemon:")
    }

    enum class ComponentState(val wireName: String) {
        INTENT("INTENT"),
        OWNED("OWNED")
    }

    enum class RuntimeState(val wireName: String) {
        ACTIVE("ACTIVE")
    }

    /** Exact recorded process identity. `pgid` is a hint only, never sole proof. */
    data class OwnedIdentity(
        val pid: Int,
        val startTimeTicks: Long,
        val uid: Int,
        val pgid: Int
    )

    data class RuntimeRecord(
        val recordId: String,
        val state: RuntimeState = RuntimeState.ACTIVE,
        val startedAtEpochMs: Long
    )

    data class ComponentRecord(
        val recordId: String,
        val componentKey: String,
        val kind: ComponentKind,
        val state: ComponentState,
        val createdAtEpochMs: Long,
        val identity: OwnedIdentity?,
        val scratchScope: String? = null
    )

    /**
     * Canonical payload of a v1 journal. The envelope adds fixed
     * [FORMAT], [VERSION] and the SHA-256 over [canonicalPayloadBytes].
     */
    data class OwnershipSnapshot(
        val workspaceId: String,
        val bootId: String,
        val ownerRuntimeId: String,
        val revision: Long,
        val runtime: RuntimeRecord?,
        val components: List<ComponentRecord>
    ) {
        val isClean: Boolean get() = runtime == null && components.isEmpty()
    }

    sealed interface ValidationResult {
        data object Valid : ValidationResult
        data class Invalid(val reason: String) : ValidationResult
    }

    sealed interface ParseResult {
        data class Valid(val snapshot: OwnershipSnapshot) : ParseResult
        data class Invalid(val reason: String) : ParseResult
    }

    sealed interface UpdateResult {
        data class Updated(val snapshot: OwnershipSnapshot) : UpdateResult
        data class Rejected(val reason: String) : UpdateResult
    }

    // ── Public pure API ──────────────────────────────────────────────────

    /** Returns `Valid` or the first failed invariant; never repairs input. */
    fun validate(
        snapshot: OwnershipSnapshot,
        expectedWorkspaceId: String? = null
    ): ValidationResult {
        val error = validationError(snapshot, expectedWorkspaceId)
        return if (error == null) ValidationResult.Valid else ValidationResult.Invalid(error)
    }

    /** Neutral canonical JSON bytes of the payload only (the digest input). */
    fun canonicalPayloadBytes(snapshot: OwnershipSnapshot): ByteArray {
        requireValid(snapshot)
        return encodeCanonical(payloadToJson(snapshot))
    }

    /**
     * Serializes the complete canonical v1 envelope. Throws
     * [IllegalArgumentException] when the snapshot violates any invariant.
     * Output has no whitespace, trailing newline, or platform dependence.
     */
    fun serialize(snapshot: OwnershipSnapshot): ByteArray {
        requireValid(snapshot)
        val payloadJson = payloadToJson(snapshot)
        val digest = sha256Hex(encodeCanonical(payloadJson))
        val envelope = JsonObjectValue(
            linkedMapOf(
                "format" to JsonStringValue(FORMAT),
                "version" to JsonIntegerValue(VERSION.toLong()),
                "sha256" to JsonStringValue(digest),
                "payload" to payloadJson
            )
        )
        return encodeCanonical(envelope)
    }

    /**
     * Strictly parses and validates a journal for [expectedWorkspaceId].
     *
     * Rejects malformed UTF-8/JSON, duplicate or unknown object keys, wrong
     * format/version, invalid schema/types/identities, duplicate record IDs or
     * component keys, workspace mismatch, and checksum mismatch. Any invalid
     * input yields [ParseResult.Invalid] with no partial snapshot.
     */
    fun parse(bytes: ByteArray, expectedWorkspaceId: String): ParseResult {
        if (bytes.isEmpty()) return ParseResult.Invalid("empty journal")
        if (bytes.size > MAX_DOCUMENT_BYTES) return ParseResult.Invalid("journal exceeds size limit")
        if (!isValidWorkspaceId(expectedWorkspaceId)) {
            return ParseResult.Invalid("invalid expected workspaceId")
        }
        val text = decodeStrictUtf8(bytes)
            ?: return ParseResult.Invalid("invalid UTF-8")
        val root = try {
            StrictJsonParser(text).parseDocument()
        } catch (failure: JsonSyntaxException) {
            return ParseResult.Invalid("malformed JSON: ${failure.message}")
        }
        val rootObject = root as? JsonObjectValue
            ?: return ParseResult.Invalid("journal envelope must be a JSON object")
        checkExactKeys(rootObject, ENVELOPE_KEYS, ENVELOPE_KEYS, "envelope")
            ?.let { return ParseResult.Invalid(it) }

        val format = rootObject.fields["format"].asStringOrNull()
            ?: return ParseResult.Invalid("envelope format must be a string")
        if (format != FORMAT) return ParseResult.Invalid("unsupported format")
        val version = rootObject.fields["version"].asLongOrNull()
            ?: return ParseResult.Invalid("envelope version must be an integer")
        if (version != VERSION.toLong()) {
            return ParseResult.Invalid("unsupported version: $version")
        }
        val digest = rootObject.fields["sha256"].asStringOrNull()
            ?: return ParseResult.Invalid("envelope sha256 must be a string")
        if (!SHA256_HEX.matches(digest)) {
            return ParseResult.Invalid("invalid sha256 encoding")
        }
        val payloadObject = rootObject.fields["payload"] as? JsonObjectValue
            ?: return ParseResult.Invalid("payload must be a JSON object")

        val snapshot = try {
            payloadFromJson(payloadObject)
        } catch (failure: SchemaException) {
            return ParseResult.Invalid(failure.message ?: "invalid payload")
        }
        val error = validationError(snapshot, expectedWorkspaceId)
        if (error != null) return ParseResult.Invalid(error)

        val expectedDigest = sha256Hex(encodeCanonical(payloadToJson(snapshot)))
        if (!constantTimeEquals(expectedDigest, digest)) {
            return ParseResult.Invalid("sha256 checksum mismatch")
        }
        return ParseResult.Valid(snapshot)
    }

    // ── Pure in-memory state transitions ─────────────────────────────────

    /**
     * Begins a runtime in a new/absent journal (`current == null`) or replaces
     * a valid clean snapshot written by the same owner in the same boot.
     */
    fun beginRuntime(
        current: OwnershipSnapshot?,
        workspaceId: String,
        bootId: String,
        ownerRuntimeId: String,
        runtimeRecordId: String,
        startedAtEpochMs: Long
    ): UpdateResult {
        val runtime = RuntimeRecord(runtimeRecordId, RuntimeState.ACTIVE, startedAtEpochMs)
        if (current == null) {
            val created = OwnershipSnapshot(
                workspaceId = workspaceId,
                bootId = bootId,
                ownerRuntimeId = ownerRuntimeId,
                revision = 1L,
                runtime = runtime,
                components = emptyList()
            )
            val error = validationError(created, null)
            return if (error == null) UpdateResult.Updated(created) else UpdateResult.Rejected(error)
        }
        val baseError = validationError(current, null)
        if (baseError != null) return UpdateResult.Rejected(baseError)
        if (current.workspaceId != workspaceId) return UpdateResult.Rejected("workspace mismatch")
        if (current.bootId != bootId) return UpdateResult.Rejected("boot mismatch")
        if (current.ownerRuntimeId != ownerRuntimeId) {
            return UpdateResult.Rejected("owner mismatch")
        }
        if (!current.isClean) return UpdateResult.Rejected("existing runtime is not clean")
        val revision = incrementRevision(current.revision)
            ?: return UpdateResult.Rejected("revision overflow")
        val updated = current.copy(revision = revision, runtime = runtime, components = emptyList())
        return validatedUpdate(updated)
    }

    /** Adds a conservative pre-fork `INTENT` record (requires active runtime). */
    fun addIntent(
        current: OwnershipSnapshot,
        ownerRuntimeId: String,
        recordId: String,
        componentKey: String,
        kind: ComponentKind,
        createdAtEpochMs: Long,
        scratchScope: String? = null
    ): UpdateResult {
        val baseError = mutableBaseError(current, ownerRuntimeId)
        if (baseError != null) return UpdateResult.Rejected(baseError)
        if (current.runtime == null) return UpdateResult.Rejected("no active runtime")
        val revision = incrementRevision(current.revision)
            ?: return UpdateResult.Rejected("revision overflow")
        val record = ComponentRecord(
            recordId = recordId,
            componentKey = componentKey,
            kind = kind,
            state = ComponentState.INTENT,
            createdAtEpochMs = createdAtEpochMs,
            identity = null,
            scratchScope = scratchScope
        )
        val updated = current.copy(revision = revision, components = current.components + record)
        return validatedUpdate(updated)
    }

    /** Promotes an `INTENT` record to `OWNED` after validated identity capture. */
    fun promoteOwned(
        current: OwnershipSnapshot,
        ownerRuntimeId: String,
        recordId: String,
        identity: OwnedIdentity
    ): UpdateResult {
        val baseError = mutableBaseError(current, ownerRuntimeId)
        if (baseError != null) return UpdateResult.Rejected(baseError)
        if (current.runtime == null) return UpdateResult.Rejected("no active runtime")
        val index = current.components.indexOfFirst { it.recordId == recordId }
        if (index < 0) return UpdateResult.Rejected("component record not found")
        val existing = current.components[index]
        if (existing.state != ComponentState.INTENT) {
            return UpdateResult.Rejected("component is not INTENT")
        }
        val revision = incrementRevision(current.revision)
            ?: return UpdateResult.Rejected("revision overflow")
        val promoted = existing.copy(state = ComponentState.OWNED, identity = identity)
        val components = current.components.toMutableList().also { it[index] = promoted }
        return validatedUpdate(current.copy(revision = revision, components = components))
    }

    /** Removes an `INTENT` record when no process was created (failed fork). */
    fun cancelIntent(
        current: OwnershipSnapshot,
        ownerRuntimeId: String,
        recordId: String
    ): UpdateResult = removeComponentRequiring(
        current = current,
        ownerRuntimeId = ownerRuntimeId,
        recordId = recordId,
        requiredState = ComponentState.INTENT
    )

    /**
     * Removes an `OWNED` record. The caller must have already obtained a
     * complete-scan termination confirmation (or prior-boot proof); this pure
     * helper cannot observe processes and never grants that authority itself.
     */
    fun removeConfirmedOwned(
        current: OwnershipSnapshot,
        ownerRuntimeId: String,
        recordId: String
    ): UpdateResult = removeComponentRequiring(
        current = current,
        ownerRuntimeId = ownerRuntimeId,
        recordId = recordId,
        requiredState = ComponentState.OWNED
    )

    /**
     * Clears the runtime record to a valid clean snapshot. Requires an active
     * runtime with zero component records; any remaining component is rejected
     * so the caller cannot hide unconfirmed cleanup.
     */
    fun clearRuntime(
        current: OwnershipSnapshot,
        ownerRuntimeId: String
    ): UpdateResult {
        val baseError = mutableBaseError(current, ownerRuntimeId)
        if (baseError != null) return UpdateResult.Rejected(baseError)
        if (current.runtime == null) return UpdateResult.Rejected("no active runtime")
        if (current.components.isNotEmpty()) return UpdateResult.Rejected("components remain")
        val revision = incrementRevision(current.revision)
            ?: return UpdateResult.Rejected("revision overflow")
        return validatedUpdate(current.copy(revision = revision, runtime = null))
    }

    private fun removeComponentRequiring(
        current: OwnershipSnapshot,
        ownerRuntimeId: String,
        recordId: String,
        requiredState: ComponentState
    ): UpdateResult {
        val baseError = mutableBaseError(current, ownerRuntimeId)
        if (baseError != null) return UpdateResult.Rejected(baseError)
        if (current.runtime == null) return UpdateResult.Rejected("no active runtime")
        val index = current.components.indexOfFirst { it.recordId == recordId }
        if (index < 0) return UpdateResult.Rejected("component record not found")
        if (current.components[index].state != requiredState) {
            return UpdateResult.Rejected("component is not ${requiredState.wireName}")
        }
        val revision = incrementRevision(current.revision)
            ?: return UpdateResult.Rejected("revision overflow")
        val components = current.components.toMutableList().also { it.removeAt(index) }
        return validatedUpdate(current.copy(revision = revision, components = components))
    }

    private fun mutableBaseError(current: OwnershipSnapshot, ownerRuntimeId: String): String? {
        val baseError = validationError(current, null)
        if (baseError != null) return baseError
        if (current.ownerRuntimeId != ownerRuntimeId) return "owner mismatch"
        return null
    }

    private fun incrementRevision(revision: Long): Long? =
        if (revision == Long.MAX_VALUE) null else revision + 1L

    private fun validatedUpdate(snapshot: OwnershipSnapshot): UpdateResult {
        val error = validationError(snapshot, null)
        return if (error == null) {
            UpdateResult.Updated(snapshot)
        } else {
            UpdateResult.Rejected(error)
        }
    }

    // ── Invariant validation ─────────────────────────────────────────────

    private fun requireValid(snapshot: OwnershipSnapshot) {
        val error = validationError(snapshot, null)
        require(error == null) { "invalid ownership snapshot: $error" }
    }

    private fun validationError(
        snapshot: OwnershipSnapshot,
        expectedWorkspaceId: String?
    ): String? {
        if (!isValidWorkspaceId(snapshot.workspaceId)) return "invalid workspaceId"
        if (expectedWorkspaceId != null && snapshot.workspaceId != expectedWorkspaceId) {
            return "workspace mismatch"
        }
        if (!isCanonicalUuid(snapshot.bootId)) return "invalid bootId"
        if (!isCanonicalUuid(snapshot.ownerRuntimeId)) return "invalid ownerRuntimeId"
        if (snapshot.revision < 1L) return "revision must be positive"

        val seenRecordIds = HashSet<String>()
        snapshot.runtime?.let { runtime ->
            validationError(runtime)?.let { return "runtime: $it" }
            if (!seenRecordIds.add(runtime.recordId)) return "duplicate recordId"
        }
        if (snapshot.runtime == null && snapshot.components.isNotEmpty()) {
            return "components require an active runtime"
        }

        val seenComponentKeys = HashSet<String>()
        snapshot.components.forEachIndexed { index, component ->
            validationError(component)?.let { return "component[$index]: $it" }
            if (!seenRecordIds.add(component.recordId)) return "duplicate recordId"
            if (!seenComponentKeys.add(component.componentKey)) return "duplicate componentKey"
        }
        return null
    }

    private fun validationError(runtime: RuntimeRecord): String? {
        if (!isCanonicalUuid(runtime.recordId)) return "invalid recordId"
        if (runtime.state != RuntimeState.ACTIVE) return "invalid runtime state"
        if (runtime.startedAtEpochMs < 0L) return "negative startedAtEpochMs"
        return null
    }

    private fun validationError(component: ComponentRecord): String? {
        if (!isCanonicalUuid(component.recordId)) return "invalid recordId"
        if (!isValidComponentKey(component.componentKey, component.kind)) {
            return "invalid componentKey"
        }
        if (component.createdAtEpochMs < 0L) return "negative createdAtEpochMs"
        when (component.state) {
            ComponentState.INTENT -> if (component.identity != null) {
                return "INTENT must not carry identity"
            }
            ComponentState.OWNED -> {
                val identity = component.identity ?: return "OWNED requires identity"
                validationError(identity)?.let { return "identity: $it" }
            }
        }
        val scratch = component.scratchScope
        if (scratch != null && !isValidScratchScope(scratch)) return "invalid scratchScope"
        return null
    }

    private fun validationError(identity: OwnedIdentity): String? {
        if (identity.pid <= 0) return "pid must be positive"
        if (identity.startTimeTicks < 0L) return "startTimeTicks must be non-negative"
        if (identity.uid < 0) return "uid must be non-negative"
        if (identity.pgid < 0) return "pgid hint must be non-negative"
        return null
    }

    private fun isValidWorkspaceId(value: String): Boolean =
        WORKSPACE_ID.matches(value) && value != "." && value != ".."

    private fun isCanonicalUuid(value: String): Boolean = CANONICAL_UUID.matches(value)

    private fun isValidComponentKey(value: String, kind: ComponentKind): Boolean {
        if (!value.startsWith(kind.keyPrefix)) return false
        val suffix = value.substring(kind.keyPrefix.length)
        return COMPONENT_SUFFIX.matches(suffix)
    }

    private fun isValidScratchScope(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_SCRATCH_SCOPE_LENGTH) return false
        if (value.isBlank()) return false
        for (character in value) {
            if (character.isISOControl()) return false
            if (character.isHighSurrogate() || character.isLowSurrogate()) return false
        }
        return true
    }

    // ── JSON model mapping ───────────────────────────────────────────────

    private fun payloadToJson(snapshot: OwnershipSnapshot): JsonObjectValue =
        JsonObjectValue(
            linkedMapOf(
                "workspaceId" to JsonStringValue(snapshot.workspaceId),
                "bootId" to JsonStringValue(snapshot.bootId),
                "ownerRuntimeId" to JsonStringValue(snapshot.ownerRuntimeId),
                "revision" to JsonIntegerValue(snapshot.revision),
                "runtime" to (snapshot.runtime?.let(::runtimeToJson) ?: JsonNullValue),
                "components" to JsonArrayValue(snapshot.components.map(::componentToJson))
            )
        )

    private fun runtimeToJson(runtime: RuntimeRecord): JsonObjectValue =
        JsonObjectValue(
            linkedMapOf(
                "recordId" to JsonStringValue(runtime.recordId),
                "state" to JsonStringValue(runtime.state.wireName),
                "startedAtEpochMs" to JsonIntegerValue(runtime.startedAtEpochMs)
            )
        )

    private fun componentToJson(component: ComponentRecord): JsonObjectValue =
        JsonObjectValue(
            linkedMapOf(
                "recordId" to JsonStringValue(component.recordId),
                "componentKey" to JsonStringValue(component.componentKey),
                "kind" to JsonStringValue(component.kind.wireName),
                "state" to JsonStringValue(component.state.wireName),
                "createdAtEpochMs" to JsonIntegerValue(component.createdAtEpochMs),
                "identity" to (component.identity?.let(::identityToJson) ?: JsonNullValue),
                "scratchScope" to (component.scratchScope?.let(::JsonStringValue) ?: JsonNullValue)
            )
        )

    private fun identityToJson(identity: OwnedIdentity): JsonObjectValue =
        JsonObjectValue(
            linkedMapOf(
                "pid" to JsonIntegerValue(identity.pid.toLong()),
                "startTimeTicks" to JsonIntegerValue(identity.startTimeTicks),
                "uid" to JsonIntegerValue(identity.uid.toLong()),
                "pgid" to JsonIntegerValue(identity.pgid.toLong())
            )
        )

    private fun payloadFromJson(payload: JsonObjectValue): OwnershipSnapshot {
        checkExactKeys(payload, PAYLOAD_KEYS, PAYLOAD_KEYS, "payload")?.let { throw SchemaException(it) }
        val workspaceId = payload.requiredString("workspaceId", "payload")
        val bootId = payload.requiredString("bootId", "payload")
        val ownerRuntimeId = payload.requiredString("ownerRuntimeId", "payload")
        val revision = payload.requiredLong("revision", "payload")
        val runtime = when (val raw = payload.fields["runtime"]) {
            JsonNullValue -> null
            is JsonObjectValue -> runtimeFromJson(raw)
            else -> throw SchemaException("payload.runtime must be an object or null")
        }
        val componentsRaw = payload.fields["components"] as? JsonArrayValue
            ?: throw SchemaException("payload.components must be an array")
        val components = componentsRaw.items.mapIndexed { index, value ->
            val obj = value as? JsonObjectValue
                ?: throw SchemaException("payload.components[$index] must be an object")
            componentFromJson(obj, index)
        }
        return OwnershipSnapshot(
            workspaceId = workspaceId,
            bootId = bootId,
            ownerRuntimeId = ownerRuntimeId,
            revision = revision,
            runtime = runtime,
            components = components
        )
    }

    private fun runtimeFromJson(obj: JsonObjectValue): RuntimeRecord {
        checkExactKeys(obj, RUNTIME_KEYS, RUNTIME_KEYS, "runtime")?.let { throw SchemaException(it) }
        val recordId = obj.requiredString("recordId", "runtime")
        val stateName = obj.requiredString("state", "runtime")
        val state = RuntimeState.entries.firstOrNull { it.wireName == stateName }
            ?: throw SchemaException("runtime.state is unsupported")
        val started = obj.requiredLong("startedAtEpochMs", "runtime")
        return RuntimeRecord(recordId = recordId, state = state, startedAtEpochMs = started)
    }

    private fun componentFromJson(obj: JsonObjectValue, index: Int): ComponentRecord {
        val context = "payload.components[$index]"
        checkExactKeys(obj, COMPONENT_REQUIRED_KEYS, COMPONENT_OPTIONAL_KEYS, context)
            ?.let { throw SchemaException(it) }
        val recordId = obj.requiredString("recordId", context)
        val componentKey = obj.requiredString("componentKey", context)
        val kindName = obj.requiredString("kind", context)
        val kind = ComponentKind.entries.firstOrNull { it.wireName == kindName }
            ?: throw SchemaException("$context.kind is unsupported")
        val stateName = obj.requiredString("state", context)
        val state = ComponentState.entries.firstOrNull { it.wireName == stateName }
            ?: throw SchemaException("$context.state is unsupported")
        val createdAt = obj.requiredLong("createdAtEpochMs", context)
        val identity = when (val raw = obj.fields["identity"]) {
            JsonNullValue -> null
            is JsonObjectValue -> identityFromJson(raw, context)
            else -> throw SchemaException("$context.identity must be an object or null")
        }
        val scratch = when (val raw = obj.fields["scratchScope"]) {
            null, JsonNullValue -> null
            is JsonStringValue -> raw.value
            else -> throw SchemaException("$context.scratchScope must be a string or null")
        }
        return ComponentRecord(
            recordId = recordId,
            componentKey = componentKey,
            kind = kind,
            state = state,
            createdAtEpochMs = createdAt,
            identity = identity,
            scratchScope = scratch
        )
    }

    private fun identityFromJson(obj: JsonObjectValue, context: String): OwnedIdentity {
        checkExactKeys(obj, IDENTITY_KEYS, IDENTITY_KEYS, "$context.identity")
            ?.let { throw SchemaException(it) }
        val pid = obj.requiredLong("pid", "$context.identity").toIntExact("$context.identity.pid")
        val startTimeTicks = obj.requiredLong("startTimeTicks", "$context.identity")
        val uid = obj.requiredLong("uid", "$context.identity").toIntExact("$context.identity.uid")
        val pgid = obj.requiredLong("pgid", "$context.identity").toIntExact("$context.identity.pgid")
        return OwnedIdentity(pid, startTimeTicks, uid, pgid)
    }

    private fun Long.toIntExact(context: String): Int {
        if (this < Int.MIN_VALUE.toLong() || this > Int.MAX_VALUE.toLong()) {
            throw SchemaException("$context is out of Int range")
        }
        return toInt()
    }

    private fun checkExactKeys(
        obj: JsonObjectValue,
        required: Set<String>,
        allowed: Set<String>,
        context: String
    ): String? {
        val keys = obj.fields.keys
        val missing = required.filter { it !in keys }
        if (missing.isNotEmpty()) return "$context missing field: ${missing.sorted().first()}"
        val unknown = keys.filter { it !in allowed && it !in required }
        if (unknown.isNotEmpty()) return "$context has unknown field: ${unknown.sorted().first()}"
        return null
    }

    private fun JsonObjectValue.requiredString(key: String, context: String): String =
        (fields[key] as? JsonStringValue)?.value
            ?: throw SchemaException("$context.$key must be a string")

    private fun JsonObjectValue.requiredLong(key: String, context: String): Long =
        (fields[key] as? JsonIntegerValue)?.value
            ?: throw SchemaException("$context.$key must be an integer")

    private fun JsonValue?.asStringOrNull(): String? = (this as? JsonStringValue)?.value

    private fun JsonValue?.asLongOrNull(): Long? = (this as? JsonIntegerValue)?.value

    // ── Canonical JSON codec (strict, dependency-free) ───────────────────

    private sealed interface JsonValue
    private data class JsonObjectValue(val fields: Map<String, JsonValue>) : JsonValue
    private data class JsonArrayValue(val items: List<JsonValue>) : JsonValue
    private data class JsonStringValue(val value: String) : JsonValue
    private data class JsonIntegerValue(val value: Long) : JsonValue
    private data class JsonBooleanValue(val value: Boolean) : JsonValue
    private data object JsonNullValue : JsonValue

    private class SchemaException(message: String) : Exception(message)
    private class JsonSyntaxException(message: String) : Exception(message)

    private fun encodeCanonical(value: JsonValue): ByteArray {
        val builder = StringBuilder(256)
        writeCanonical(value, builder)
        return builder.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun writeCanonical(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonObjectValue -> {
                out.append('{')
                value.fields.keys.sorted().forEachIndexed { index, key ->
                    if (index > 0) out.append(',')
                    writeJsonString(key, out)
                    out.append(':')
                    writeCanonical(value.fields.getValue(key), out)
                }
                out.append('}')
            }
            is JsonArrayValue -> {
                out.append('[')
                value.items.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    writeCanonical(item, out)
                }
                out.append(']')
            }
            is JsonStringValue -> writeJsonString(value.value, out)
            is JsonIntegerValue -> out.append(value.value)
            is JsonBooleanValue -> out.append(if (value.value) "true" else "false")
            JsonNullValue -> out.append("null")
        }
    }

    private fun writeJsonString(value: String, out: StringBuilder) {
        out.append('"')
        for (character in value) {
            when (character) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (character < ' ') {
                        out.append("\\u")
                        out.append(character.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(character)
                    }
                }
            }
        }
        out.append('"')
    }

    private fun decodeStrictUtf8(bytes: ByteArray): String? {
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private class StrictJsonParser(private val text: String) {
        private var index = 0

        fun parseDocument(): JsonValue {
            skipWhitespace()
            if (index >= text.length) throw JsonSyntaxException("empty document")
            val value = parseValue(0)
            skipWhitespace()
            if (index != text.length) throw JsonSyntaxException("trailing content")
            return value
        }

        private fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_JSON_DEPTH) throw JsonSyntaxException("nesting too deep")
            skipWhitespace()
            if (index >= text.length) throw JsonSyntaxException("unexpected end of input")
            return when (text[index]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> JsonStringValue(parseString())
                't' -> {
                    expectLiteral("true")
                    JsonBooleanValue(true)
                }
                'f' -> {
                    expectLiteral("false")
                    JsonBooleanValue(false)
                }
                'n' -> {
                    expectLiteral("null")
                    JsonNullValue
                }
                '-', in '0'..'9' -> JsonIntegerValue(parseInteger())
                else -> throw JsonSyntaxException("unexpected character at $index")
            }
        }

        private fun parseObject(depth: Int): JsonObjectValue {
            index++ // {
            skipWhitespace()
            val fields = LinkedHashMap<String, JsonValue>()
            if (peek() == '}') {
                index++
                return JsonObjectValue(fields)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw JsonSyntaxException("object key must be a string at $index")
                val key = parseString()
                if (fields.containsKey(key)) throw JsonSyntaxException("duplicate object key")
                skipWhitespace()
                if (peek() != ':') throw JsonSyntaxException("expected ':' at $index")
                index++
                val value = parseValue(depth)
                fields[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        index++
                        skipWhitespace()
                        if (peek() == '}') throw JsonSyntaxException("trailing comma in object")
                    }
                    '}' -> {
                        index++
                        return JsonObjectValue(fields)
                    }
                    else -> throw JsonSyntaxException("expected ',' or '}' at $index")
                }
            }
        }

        private fun parseArray(depth: Int): JsonArrayValue {
            index++ // [
            skipWhitespace()
            val items = ArrayList<JsonValue>()
            if (peek() == ']') {
                index++
                return JsonArrayValue(items)
            }
            while (true) {
                if (items.size >= 4096) throw JsonSyntaxException("array too large")
                items += parseValue(depth)
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        index++
                        skipWhitespace()
                        if (peek() == ']') throw JsonSyntaxException("trailing comma in array")
                    }
                    ']' -> {
                        index++
                        return JsonArrayValue(items)
                    }
                    else -> throw JsonSyntaxException("expected ',' or ']' at $index")
                }
            }
        }

        private fun parseString(): String {
            if (peek() != '"') throw JsonSyntaxException("expected string at $index")
            index++
            val out = StringBuilder()
            while (index < text.length) {
                val character = text[index++]
                when {
                    character == '"' -> return out.toString()
                    character == '\\' -> parseEscape(out)
                    character < ' ' -> throw JsonSyntaxException("unescaped control character")
                    character.isHighSurrogate() -> {
                        if (index >= text.length || !text[index].isLowSurrogate()) {
                            throw JsonSyntaxException("unpaired high surrogate")
                        }
                        out.append(character).append(text[index++])
                    }
                    character.isLowSurrogate() -> throw JsonSyntaxException("unpaired low surrogate")
                    else -> out.append(character)
                }
            }
            throw JsonSyntaxException("unterminated string")
        }

        private fun parseEscape(out: StringBuilder) {
            if (index >= text.length) throw JsonSyntaxException("unterminated escape")
            when (val escaped = text[index++]) {
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                '/' -> out.append('/')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'u' -> {
                    val code = parseHex4()
                    when {
                        code.isHighSurrogate() -> {
                            if (index + 1 >= text.length || text[index] != '\\' || text[index + 1] != 'u') {
                                throw JsonSyntaxException("unpaired high surrogate escape")
                            }
                            index += 2
                            val low = parseHex4()
                            if (!low.isLowSurrogate()) {
                                throw JsonSyntaxException("invalid low surrogate escape")
                            }
                            out.append(code).append(low)
                        }
                        code.isLowSurrogate() -> throw JsonSyntaxException("unpaired low surrogate escape")
                        else -> out.append(code)
                    }
                }
                else -> throw JsonSyntaxException("invalid escape '\\$escaped'")
            }
        }

        private fun parseHex4(): Char {
            if (index + 4 > text.length) throw JsonSyntaxException("short unicode escape")
            var value = 0
            repeat(4) {
                val digit = hexValue(text[index++])
                if (digit < 0) throw JsonSyntaxException("invalid unicode escape")
                value = (value shl 4) or digit
            }
            return value.toChar()
        }

        private fun hexValue(character: Char): Int = when (character) {
            in '0'..'9' -> character - '0'
            in 'a'..'f' -> character - 'a' + 10
            in 'A'..'F' -> character - 'A' + 10
            else -> -1
        }

        private fun parseInteger(): Long {
            val start = index
            if (peek() == '-') index++
            if (index >= text.length) throw JsonSyntaxException("invalid number")
            if (text[index] == '0') {
                index++
                if (index < text.length && text[index] in '0'..'9') {
                    throw JsonSyntaxException("leading zero in number")
                }
            } else {
                if (text[index] !in '1'..'9') throw JsonSyntaxException("invalid number")
                while (index < text.length && text[index] in '0'..'9') index++
            }
            if (index < text.length && (text[index] == '.' || text[index] == 'e' || text[index] == 'E')) {
                throw JsonSyntaxException("non-integer number")
            }
            val token = text.substring(start, index)
            return token.toLongOrNull() ?: throw JsonSyntaxException("integer out of range")
        }

        private fun expectLiteral(literal: String) {
            if (!text.startsWith(literal, index)) throw JsonSyntaxException("invalid literal at $index")
            index += literal.length
        }

        private fun skipWhitespace() {
            while (index < text.length) {
                when (text[index]) {
                    ' ', '\t', '\n', '\r' -> index++
                    else -> return
                }
            }
        }

        private fun peek(): Char? = text.getOrNull(index)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        digest.forEachIndexed { index, byte ->
            val value = byte.toInt() and 0xFF
            out[index * 2] = hex[value ushr 4]
            out[index * 2 + 1] = hex[value and 0x0F]
        }
        return String(out)
    }

    private fun constantTimeEquals(left: String, right: String): Boolean =
        MessageDigest.isEqual(
            left.toByteArray(StandardCharsets.US_ASCII),
            right.toByteArray(StandardCharsets.US_ASCII)
        )
}
