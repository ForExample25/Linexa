package com.fem.linexa.domain.runtime

/**
 * Injectable boundaries for the capability probe. They are pure Kotlin so the
 * classifier and report builder can be unit-tested on the JVM without Android,
 * PRoot or a connected device.
 */
interface ProbeFileSystem {
    fun exists(path: String): Boolean
    fun isDirectory(path: String): Boolean

    /** Bounded read; null means unavailable, never empty-as-zero. */
    fun readText(path: String, maxBytes: Int): String?
    fun list(path: String, maxEntries: Int): List<String>?

    /** Null when no disposable storage is available; the caller then skips the test. */
    fun createDisposableDir(prefix: String): String?
    fun deleteDisposableDir(path: String): Boolean
}

data class ProbeCommandResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val thrown: String? = null
)

/**
 * Executes a fixed argv only. The probe never accepts user-supplied commands,
 * never uses a shell to compose one, and always passes a strict timeout.
 */
interface ProbeCommandRunner {
    fun run(argv: List<String>, timeoutMs: Long, maxOutputBytes: Int): ProbeCommandResult
}

interface ProbeClock {
    fun nowMillis(): Long
}
