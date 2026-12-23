package com.fem.linexa.domain.runtime

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Strict codec for the structured diagnostic export. Mirrors the project's
 * manifest-codec convention: no unknown keys, no leniency, bounded input.
 */
object LinuxRuntimeCapabilityReportCodec {
    const val SCHEMA = 1
    const val MAX_REPORT_BYTES = 512 * 1024

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = false
        isLenient = false
        allowSpecialFloatingPointValues = false
    }

    fun encode(report: LinuxRuntimeCapabilityReport): String =
        json.encodeToString(LinuxRuntimeCapabilityReport.serializer(), report) + "\n"

    fun decode(text: String): LinuxRuntimeCapabilityReport {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_REPORT_BYTES) { "capability report exceeds $MAX_REPORT_BYTES bytes" }
        val parsed = try {
            json.decodeFromString(LinuxRuntimeCapabilityReport.serializer(), text)
        } catch (e: SerializationException) {
            throw IllegalArgumentException("malformed capability report", e)
        }
        require(parsed.schema == SCHEMA) { "unsupported capability report schema ${parsed.schema}" }
        return parsed
    }
}
