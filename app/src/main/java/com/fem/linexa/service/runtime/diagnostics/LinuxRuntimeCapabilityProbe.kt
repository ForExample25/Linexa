package com.fem.linexa.service.runtime.diagnostics

import com.fem.linexa.domain.runtime.CapabilityGroup
import com.fem.linexa.domain.runtime.CapabilityProbeResult
import com.fem.linexa.domain.runtime.CleanupStatus
import com.fem.linexa.domain.runtime.LinuxRuntimeCapabilityReport
import com.fem.linexa.domain.runtime.ProbeClock
import com.fem.linexa.domain.runtime.ProbeCommandResult
import com.fem.linexa.domain.runtime.ProbeCommandRunner
import com.fem.linexa.domain.runtime.ProbeDeviceFacts
import com.fem.linexa.domain.runtime.ProbeFileSystem
import com.fem.linexa.domain.runtime.ProbeResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Platform facts the app supplies; the probe itself stays Android-free. */
data class ProbeDeviceContext(
    val sdk: Int? = null,
    val abi: String? = null,
    val kernelRelease: String? = null,
    val disposableRoot: String? = null
)

/**
 * Read-only-by-default capability investigation for a possible native Linux
 * backend on rooted devices. It is Diagnostics only: it does not replace PRoot,
 * does not change access profiles and does not touch a production RootFS.
 *
 * Safety rules enforced here:
 * - every command is a fixed argv built from constants (never user input);
 * - command execution is disabled for privileged checks unless explicitly
 *   opted in, and even then only harmless identity/namespace probes run;
 * - strict timeouts with destroyForcibly, bounded output capture;
 * - no mount, chroot, cgroup or host-path modification is attempted;
 * - disposable directories live under app-private cache and are removed in a
 *   finally block; a failed cleanup is reported, never hidden;
 * - unsupported syscalls (ENOSYS) are UNKNOWN, denials (EPERM) are BLOCKED,
 *   missing utilities are FAIL, and anything not run is NOT_TESTED.
 */
class LinuxRuntimeCapabilityProbe(
    private val fs: ProbeFileSystem? = null,
    private val runner: ProbeCommandRunner = ProcessBuilderProbeCommandRunner(),
    private val clock: ProbeClock = object : ProbeClock {
        override fun nowMillis(): Long = System.currentTimeMillis()
    },
    private val deviceContext: ProbeDeviceContext = ProbeDeviceContext(),
    private val allowPrivilegedExecution: Boolean = false
) {
    private val fileSystem: ProbeFileSystem = fs ?: JvmProbeFileSystem(deviceContext.disposableRoot)

    fun run(): LinuxRuntimeCapabilityReport {
        val generatedAt = clock.nowMillis()
        val results = mutableListOf<CapabilityProbeResult>()
        val status = readProcStatus()
        val nsNames = fileSystem.list(NS_DIR, MAX_LIST).orEmpty().toSet()
        val facts = deviceFacts(status)

        // ── Root availability ──────────────────────────────────────────────
        val suPath = firstExisting(SU_PATHS)
        add(
            results, CapabilityGroup.ROOT, "root.binary",
            if (suPath != null) ProbeResult.PASS else ProbeResult.FAIL,
            method = "fixed-path su lookup (binary presence is NOT root access)",
            reason = if (suPath == null) "su not found at any checked path" else null,
            evidence = listOfNotNull(suPath?.let { "found: $it" }) + listOf("checked: ${SU_PATHS.joinToString(", ")}")
        )
        addRootExecution(results, suPath)

        // ── Chroot ─────────────────────────────────────────────────────────
        val chrootPath = firstExisting(CHROOT_PATHS)
        add(
            results, CapabilityGroup.CHROOT, "chroot.binary",
            if (chrootPath != null) ProbeResult.PASS else ProbeResult.FAIL,
            method = "fixed-path chroot utility lookup",
            reason = if (chrootPath == null) "chroot utility not found" else null,
            evidence = listOf("checked: ${CHROOT_PATHS.joinToString(", ")}")
        )
        add(
            results, CapabilityGroup.CHROOT, "chroot.syscall",
            ProbeResult.UNKNOWN,
            method = "kernel-interface inspection; no bundled native syscall helper",
            reason = "chroot() cannot be invoked from Kotlin/Java and no native helper is bundled; a utility being present is not proof the syscall is usable",
            requiredPrivilege = "CAP_SYS_CHROOT and a populated rootfs",
            evidence = listOf("kernel: ${facts.kernelRelease ?: "unavailable"}", "seccomp: ${facts.seccompMode ?: "unavailable"}")
        )
        add(
            results, CapabilityGroup.CHROOT, "chroot.disposable_test",
            ProbeResult.NOT_TESTED,
            method = "disposable chroot into an app-private cache directory",
            reason = "not attempted: a reliable disposable rootfs payload is not available, and chroot of the live app or production RootFS is forbidden",
            requiredPrivilege = "CAP_SYS_CHROOT"
        )

        // ── Namespaces ─────────────────────────────────────────────────────
        val unsharePath = firstExisting(UNSHARE_PATHS)
        NAMESPACES.forEach { (key, flag, procName) ->
            val exposed = procName in nsNames
            add(
                results, CapabilityGroup.NAMESPACES, "namespace.$key.kernel",
                if (exposed) ProbeResult.PASS else ProbeResult.UNKNOWN,
                method = "check /proc/self/ns/$procName",
                reason = if (exposed) null else "/proc/self/ns/$procName not observable; kernel feature cannot be established",
                evidence = listOf("/proc/self/ns entries: ${nsNames.sorted().joinToString(", ").ifEmpty { "unavailable" }}")
            )
            addNamespaceCreation(results, key, flag, unsharePath)
        }

        // ── Mount ──────────────────────────────────────────────────────────
        val mountPath = firstExisting(MOUNT_PATHS)
        add(
            results, CapabilityGroup.MOUNTS, "mount.binary",
            if (mountPath != null) ProbeResult.PASS else ProbeResult.FAIL,
            method = "fixed-path mount utility lookup",
            reason = if (mountPath == null) "mount utility not found" else null,
            evidence = listOf("checked: ${MOUNT_PATHS.joinToString(", ")}")
        )
        add(
            results, CapabilityGroup.MOUNTS, "mount.syscall",
            ProbeResult.UNKNOWN,
            method = "kernel-interface inspection; no bundled native syscall helper",
            reason = "mount(2) cannot be called from Kotlin/Java and no native helper is bundled; kernel availability is not assumed",
            requiredPrivilege = "CAP_SYS_ADMIN"
        )
        val mountInfo = fileSystem.readText(MOUNTINFO, MAX_READ_BYTES)
        add(
            results, CapabilityGroup.MOUNTS, "mount.inspection",
            if (mountInfo != null) ProbeResult.PASS else ProbeResult.UNKNOWN,
            method = "bounded read of /proc/self/mountinfo",
            reason = if (mountInfo == null) "/proc/self/mountinfo unavailable" else null,
            evidence = listOf("lines observed: ${mountInfo?.lines()?.count() ?: 0}")
        )
        add(
            results, CapabilityGroup.MOUNTS, "mount.private_namespace",
            ProbeResult.NOT_TESTED,
            method = "disposable private mount namespace",
            reason = "not attempted: creating a mount namespace changes process state and is disabled by default",
            requiredPrivilege = "CAP_SYS_ADMIN in a new user namespace"
        )
        add(
            results, CapabilityGroup.MOUNTS, "mount.disposable",
            ProbeResult.NOT_TESTED,
            method = "disposable tmpfs mount inside app-private cache",
            reason = "not attempted: no host or Android system path is mounted, remounted or unmounted",
            requiredPrivilege = "CAP_SYS_ADMIN"
        )

        // ── Cgroups ────────────────────────────────────────────────────────
        val cgroupProbe = inspectCgroups()
        add(
            results, CapabilityGroup.CGROUPS, "cgroup.inspection",
            if (cgroupProbe.inspectable) ProbeResult.PASS else ProbeResult.UNKNOWN,
            method = "bounded reads of /sys/fs/cgroup, /proc/self/cgroup and /proc/cgroups",
            reason = if (cgroupProbe.inspectable) null else "no cgroup interface is readable",
            evidence = listOf("version: ${cgroupProbe.version ?: "unavailable"}")
        )
        add(
            results, CapabilityGroup.CGROUPS, "cgroup.controllers",
            if (cgroupProbe.controllers.isNotEmpty()) ProbeResult.PASS else ProbeResult.UNKNOWN,
            method = "read visible controllers from cgroup v2 cgroup.controllers or v1 /proc/cgroups",
            reason = if (cgroupProbe.controllers.isEmpty()) "no controller list could be read" else null,
            evidence = listOf("controllers: ${cgroupProbe.controllers.joinToString(", ").ifEmpty { "none observed" }}")
        )
        add(
            results, CapabilityGroup.CGROUPS, "cgroup.disposable_create",
            ProbeResult.NOT_TESTED,
            method = "create and remove a disposable test cgroup",
            reason = "not attempted: cgroup creation modifies shared host state and is forbidden by the probe safety policy",
            requiredPrivilege = "writable cgroup hierarchy"
        )

        // ── Security / environment facts ───────────────────────────────────
        addFact(results, "security.selinux", facts.selinuxStatus, "read /sys/fs/selinux/enforce")
        addFact(results, "security.seccomp", facts.seccompMode, "read /proc/self/status Seccomp")
        addFact(results, "security.no_new_privs", facts.noNewPrivs, "read /proc/self/status NoNewPrivs")
        addFact(results, "security.identity", facts.effectiveUid?.let { "$it/${facts.effectiveGid ?: "?"}" }, "read /proc/self/status Uid/Gid (effective)")
        addFact(results, "security.capabilities", facts.effectiveCapabilities, "read /proc/self/status CapEff")
        addFact(results, "security.sdk", facts.sdk, "supplied by the Android app")
        addFact(results, "security.abi", facts.abi, "supplied by the Android app")
        addFact(results, "security.kernel", facts.kernelRelease, "supplied by the app or read from /proc/version")
        addFact(results, "security.proc_status", if (status.isNotEmpty()) "readable" else null, "bounded read of /proc/self/status")
        addDisposableScratchCheck(results)

        return LinuxRuntimeCapabilityReport(
            schema = LinuxRuntimeCapabilityReport().schema,
            generatedAtMillis = generatedAt,
            device = facts,
            results = results
        )
    }

    // ── Root ───────────────────────────────────────────────────────────────

    private fun addRootExecution(results: MutableList<CapabilityProbeResult>, suPath: String?) {
        if (!allowPrivilegedExecution) {
            add(
                results, CapabilityGroup.ROOT, "root.execution",
                ProbeResult.NOT_TESTED,
                method = "su -c 'id -u' (disabled by default)",
                reason = "privileged execution is disabled in Diagnostics; binary presence alone is not root access",
                requiredPrivilege = "root authorization (su)"
            )
            return
        }
        if (suPath == null) {
            add(
                results, CapabilityGroup.ROOT, "root.execution",
                ProbeResult.NOT_TESTED,
                method = "su -c 'id -u'",
                reason = "su binary unavailable; execution not attempted",
                requiredPrivilege = "root authorization (su)"
            )
            return
        }
        val outcome = runFixed(listOf(suPath, "-c", "id -u"))
        val c = classify(outcome)
        val uid = if (c.result == ProbeResult.PASS) c.output.lines().firstOrNull()?.trim()?.toIntOrNull() else null
        val result = when {
            c.result == ProbeResult.PASS && uid == 0 -> ProbeResult.PASS
            c.result == ProbeResult.PASS -> ProbeResult.UNKNOWN
            else -> c.result
        }
        val reason = when {
            c.result == ProbeResult.PASS && uid == null -> "su returned no parseable uid (partial output)"
            c.result == ProbeResult.PASS -> "su succeeded but reported uid $uid, not 0"
            else -> c.reason
        }
        add(
            results, CapabilityGroup.ROOT, "root.execution", result,
            method = "su -c 'id -u' with fixed argv and ${COMMAND_TIMEOUT_MS}ms timeout",
            reason = reason,
            executed = c.executed,
            requiredPrivilege = "root authorization (su)",
            evidence = c.evidence + listOfNotNull(uid?.let { "uid=$it" })
        )
    }

    // ── Namespaces ─────────────────────────────────────────────────────────

    private fun addNamespaceCreation(
        results: MutableList<CapabilityProbeResult>,
        key: String,
        flag: List<String>,
        unsharePath: String?
    ) {
        if (!allowPrivilegedExecution) {
            add(
                results, CapabilityGroup.NAMESPACES, "namespace.$key.create",
                ProbeResult.NOT_TESTED,
                method = "unshare child-process test (disabled by default)",
                reason = "namespace creation is disabled in Diagnostics; never modify the app's own namespaces",
                requiredPrivilege = "CLONE_NEW${key.uppercase()} permission"
            )
            return
        }
        if (unsharePath == null) {
            add(
                results, CapabilityGroup.NAMESPACES, "namespace.$key.create",
                ProbeResult.NOT_TESTED,
                method = "unshare child-process test",
                reason = "unshare utility unavailable; no native syscall helper is bundled"
            )
            return
        }
        if (!fileSystem.exists(TRUE_BINARY)) {
            add(
                results, CapabilityGroup.NAMESPACES, "namespace.$key.create",
                ProbeResult.NOT_TESTED,
                method = "unshare child-process test",
                reason = "$TRUE_BINARY unavailable; cannot build a harmless child command"
            )
            return
        }
        val outcome = runFixed(listOf(unsharePath) + flag + listOf(TRUE_BINARY))
        val c = classify(outcome)
        add(
            results, CapabilityGroup.NAMESPACES, "namespace.$key.create",
            c.result,
            method = "unshare ${flag.joinToString(" ")} $TRUE_BINARY with fixed argv",
            reason = c.reason,
            executed = c.executed,
            requiredPrivilege = "CLONE_NEW${key.uppercase()} permission",
            evidence = c.evidence
        )
    }

    // ── Cgroups ────────────────────────────────────────────────────────────

    private data class CgroupProbe(val inspectable: Boolean, val version: String?, val controllers: List<String>)

    private fun inspectCgroups(): CgroupProbe {
        val v2Controllers = fileSystem.readText("$CGROUP_ROOT/cgroup.controllers", MAX_READ_BYTES)
            ?.trim()?.split(Regex("\\s+"))?.filter { it.isNotBlank() }.orEmpty()
        val v1Text = fileSystem.readText("/proc/cgroups", MAX_READ_BYTES)
        val selfCgroup = fileSystem.readText("/proc/self/cgroup", MAX_READ_BYTES)
        val v1Controllers = v1Text?.lines().orEmpty()
            .mapNotNull { line -> line.trim().takeIf { it.isNotBlank() && !it.startsWith("#") }?.substringBefore('\t')?.substringBefore(' ') }
            .filter { it.isNotBlank() }
        val v2 = v2Controllers.isNotEmpty() || selfCgroup?.lines()?.any { it.startsWith("0::") } == true
        val version = when {
            v2 && v2Controllers.isEmpty() && v1Controllers.isNotEmpty() ->
                "v2 root (controllers visible in v1 via /proc/cgroups)"
            v2 -> "v2"
            fileSystem.isDirectory(CGROUP_ROOT) || selfCgroup != null -> "v1-or-unknown"
            else -> null
        }
        // Android may mount a v2 root with no delegated controllers while v1
        // controllers remain visible. Report what is actually observable.
        val controllers = if (v2) v2Controllers.ifEmpty { v1Controllers } else v1Controllers
        return CgroupProbe(
            inspectable = fileSystem.isDirectory(CGROUP_ROOT) || selfCgroup != null || v1Text != null,
            version = version,
            controllers = controllers
        )
    }

    // ── Facts ──────────────────────────────────────────────────────────────

    private fun deviceFacts(status: Map<String, String>): ProbeDeviceFacts {
        val kernel = deviceContext.kernelRelease ?: fileSystem.readText("/proc/version", MAX_READ_BYTES)
            ?.substringAfter("Linux version ", "")
            ?.substringBefore(' ')
            ?.takeIf { it.isNotBlank() }
        val selinux = when (fileSystem.readText(SELINUX_ENFORCE, 64)?.trim()) {
            "1" -> "enforcing"
            "0" -> "permissive"
            else -> if (fileSystem.exists(SELINUX_ROOT)) "interface present, state unavailable" else null
        }
        val seccomp = when (status["Seccomp"]?.trim()) {
            "0" -> "disabled"
            "1" -> "strict"
            "2" -> "filter"
            else -> null
        }
        val uid = status["Uid"]?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        val gid = status["Gid"]?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
        return ProbeDeviceFacts(
            sdk = deviceContext.sdk,
            abi = deviceContext.abi,
            kernelRelease = kernel,
            effectiveUid = uid,
            effectiveGid = gid,
            selinuxStatus = selinux,
            seccompMode = seccomp,
            noNewPrivs = status["NoNewPrivs"]?.trim(),
            effectiveCapabilities = status["CapEff"]?.trim(),
            cgroupVersion = inspectCgroups().version
        )
    }

    private fun readProcStatus(): Map<String, String> {
        val text = fileSystem.readText("/proc/self/status", MAX_READ_BYTES) ?: return emptyMap()
        return text.lines().mapNotNull { line ->
            val i = line.indexOf(':')
            if (i < 0) null else line.substring(0, i).trim() to line.substring(i + 1).trim()
        }.toMap()
    }

    // ── Disposable lifecycle ───────────────────────────────────────────────

    /**
     * Opt-in only: proves that a disposable directory under app-private cache
     * can be created and, critically, removed. Cleanup runs in `finally`, and a
     * failure is recorded rather than silently treated as success.
     */
    private fun addDisposableScratchCheck(results: MutableList<CapabilityProbeResult>) {
        if (!allowPrivilegedExecution) {
            add(
                results, CapabilityGroup.SECURITY, "probe.disposable_scratch",
                ProbeResult.NOT_TESTED,
                method = "create/remove a disposable directory in app-private cache (opt-in)",
                reason = "not attempted in the default read-only Diagnostics run"
            )
            return
        }
        var path: String? = null
        var created = false
        var cleanup = CleanupStatus.NOT_REQUIRED
        try {
            path = fileSystem.createDisposableDir("linexa-capability-probe-")
            created = path != null
        } finally {
            if (path != null) {
                cleanup = if (fileSystem.deleteDisposableDir(path)) CleanupStatus.CLEAN else CleanupStatus.FAILED
            }
        }
        val result = when {
            !created -> ProbeResult.NOT_TESTED
            cleanup == CleanupStatus.FAILED -> ProbeResult.UNKNOWN
            else -> ProbeResult.PASS
        }
        add(
            results, CapabilityGroup.SECURITY, "probe.disposable_scratch", result,
            method = "create then finally-remove a disposable app-private cache directory",
            reason = when {
                !created -> "no disposable cache root available"
                cleanup == CleanupStatus.FAILED -> "cleanup failed for $path"
                else -> null
            },
            executed = created,
            cleanup = cleanup,
            evidence = listOfNotNull(path?.let { "path: $it" })
        )
    }

    // ── Command execution and classification ───────────────────────────────

    private fun runFixed(argv: List<String>): ProbeCommandResult =
        runner.run(argv, COMMAND_TIMEOUT_MS, MAX_OUTPUT_BYTES)

    private data class Classification(
        val result: ProbeResult,
        val reason: String?,
        val executed: Boolean,
        val output: String,
        val evidence: List<String>
    )

    private fun classify(outcome: ProbeCommandResult): Classification {
        if (outcome.thrown != null) {
            return Classification(ProbeResult.UNKNOWN, "execution error: ${outcome.thrown}", false, "", emptyList())
        }
        val combined = buildString {
            append(outcome.stdout)
            if (outcome.stderr.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                append(outcome.stderr)
            }
        }
        val evidence = listOfNotNull(combined.take(MAX_EVIDENCE_CHARS).takeIf { it.isNotBlank() }?.let { "output: $it" })
        if (outcome.timedOut || outcome.exitCode == null) {
            return Classification(
                ProbeResult.UNKNOWN,
                if (outcome.timedOut) "timed out after ${COMMAND_TIMEOUT_MS}ms; process forcibly terminated" else "no exit status",
                true, combined, evidence
            )
        }
        if (outcome.exitCode == 0) return Classification(ProbeResult.PASS, null, true, combined, evidence)
        val low = combined.lowercase()
        val reason = when {
            "authorization" in low || "auth" in low && "denied" in low -> "root authorization required or denied"
            "permission denied" in low || "eperm" in low || "operation not permitted" in low || "denied" in low -> "permission denied"
            "function not implemented" in low || "enosys" in low -> "syscall not implemented (ENOSYS)"
            "no such file" in low || "not found" in low || outcome.exitCode == 127 -> "utility not found"
            else -> "command exited ${outcome.exitCode}"
        }
        val result = when {
            reason.startsWith("syscall") -> ProbeResult.UNKNOWN
            reason.startsWith("utility") -> ProbeResult.FAIL
            else -> ProbeResult.BLOCKED
        }
        return Classification(result, reason, true, combined, evidence)
    }

    // ── Result helpers ─────────────────────────────────────────────────────

    private fun add(
        results: MutableList<CapabilityProbeResult>,
        group: CapabilityGroup,
        capability: String,
        result: ProbeResult,
        method: String,
        reason: String? = null,
        executed: Boolean = false,
        requiredPrivilege: String? = null,
        cleanup: CleanupStatus = CleanupStatus.NOT_REQUIRED,
        evidence: List<String> = emptyList()
    ) {
        results += CapabilityProbeResult(
            capability = capability,
            group = group,
            method = method,
            result = result,
            reason = reason,
            executed = executed,
            requiredPrivilege = requiredPrivilege,
            cleanup = cleanup,
            evidence = evidence.map { it.take(MAX_EVIDENCE_CHARS) },
            timestampMillis = clock.nowMillis()
        )
    }

    private fun addFact(
        results: MutableList<CapabilityProbeResult>,
        capability: String,
        value: Any?,
        method: String
    ) {
        val display = when (value) {
            null -> null
            is List<*> -> value.joinToString(", ")
            else -> value.toString()
        }
        add(
            results, CapabilityGroup.SECURITY, capability,
            if (display != null) ProbeResult.PASS else ProbeResult.UNKNOWN,
            method = method,
            reason = if (display == null) "information unavailable; not inferred" else null,
            evidence = listOfNotNull(display?.let { "observed: ${it.take(MAX_EVIDENCE_CHARS)}" })
        )
    }

    private fun firstExisting(paths: List<String>): String? = paths.firstOrNull { fileSystem.exists(it) }

    private companion object {
        const val COMMAND_TIMEOUT_MS = 4_000L
        const val MAX_OUTPUT_BYTES = 8 * 1024
        const val MAX_READ_BYTES = 16 * 1024
        const val MAX_LIST = 200
        const val MAX_EVIDENCE_CHARS = 240

        val SU_PATHS = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su")
        val CHROOT_PATHS = listOf("/system/bin/chroot", "/system/xbin/chroot", "/sbin/chroot")
        val UNSHARE_PATHS = listOf("/system/bin/unshare", "/system/xbin/unshare", "/sbin/unshare")
        val MOUNT_PATHS = listOf("/system/bin/mount", "/system/xbin/mount", "/sbin/mount")
        const val TRUE_BINARY = "/system/bin/true"
        const val NS_DIR = "/proc/self/ns"
        const val MOUNTINFO = "/proc/self/mountinfo"
        const val CGROUP_ROOT = "/sys/fs/cgroup"
        const val SELINUX_ROOT = "/sys/fs/selinux"
        const val SELINUX_ENFORCE = "$SELINUX_ROOT/enforce"

        /** key -> unshare flags, /proc namespace entry. */
        val NAMESPACES: List<Triple<String, List<String>, String>> = listOf(
            Triple("user", listOf("--user", "--map-root-user"), "user"),
            Triple("mount", listOf("--mount"), "mnt"),
            Triple("pid", listOf("--pid"), "pid"),
            Triple("net", listOf("--net"), "net"),
            Triple("ipc", listOf("--ipc"), "ipc"),
            Triple("uts", listOf("--uts"), "uts")
        )
    }
}

/** Default JVM filesystem adapter. The UI supplies an app-private cache root. */
class JvmProbeFileSystem(private val disposableRoot: String? = null) : ProbeFileSystem {
    override fun exists(path: String): Boolean =
        runCatching { Files.exists(Paths.get(path)) }.getOrDefault(false)

    override fun isDirectory(path: String): Boolean =
        runCatching { Files.isDirectory(Paths.get(path), LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)

    override fun readText(path: String, maxBytes: Int): String? = runCatching {
        Files.newInputStream(Paths.get(path)).use { stream ->
            // API 28-compatible bounded read (InputStream.readNBytes needs 33).
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(minOf(4096, maxBytes))
            var remaining = maxBytes
            while (remaining > 0) {
                val n = stream.read(buffer, 0, minOf(buffer.size, remaining))
                if (n < 0) break
                out.write(buffer, 0, n)
                remaining -= n
            }
            out.toString("UTF-8")
        }
    }.getOrNull()

    override fun list(path: String, maxEntries: Int): List<String>? = runCatching {
        Files.newDirectoryStream(Paths.get(path)).use { stream ->
            val names = mutableListOf<String>()
            for (entry in stream) {
                if (names.size >= maxEntries) break
                names += entry.fileName.toString()
            }
            names
        }
    }.getOrNull()

    override fun createDisposableDir(prefix: String): String? = runCatching {
        val root = disposableRoot ?: System.getProperty("java.io.tmpdir")
        val base = Paths.get(root)
        if (!Files.isDirectory(base)) return@runCatching null
        Files.createTempDirectory(base, prefix).toAbsolutePath().toString()
    }.getOrNull()

    override fun deleteDisposableDir(path: String): Boolean = runCatching {
        val file = File(path)
        if (!file.exists()) true else file.deleteRecursively()
    }.getOrDefault(false)
}

/** Default argv-only process runner with bounded output and strict timeout. */
class ProcessBuilderProbeCommandRunner : ProbeCommandRunner {
    override fun run(argv: List<String>, timeoutMs: Long, maxOutputBytes: Int): ProbeCommandResult {
        if (argv.isEmpty()) return ProbeCommandResult(null, "", "", thrown = "empty argv")
        val drain = Executors.newSingleThreadExecutor { r ->
            Thread(r, "linexa-capability-probe-drain").apply { isDaemon = true }
        }
        return try {
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            val output = StringBuilder()
            val collector = drain.submit {
                val buffer = ByteArray(4096)
                try {
                    while (output.length < maxOutputBytes) {
                        val n = process.inputStream.read(buffer)
                        if (n < 0) break
                        val remaining = maxOutputBytes - output.length
                        output.append(String(buffer, 0, minOf(n, remaining), Charsets.UTF_8))
                    }
                } catch (_: Exception) {
                    // Stream closed on timeout/termination; partial output is evidence.
                }
            }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                drain.shutdownNow()
                ProbeCommandResult(null, output.toString(), "", timedOut = true)
            } else {
                runCatching { collector.get(1, TimeUnit.SECONDS) }
                drain.shutdownNow()
                ProbeCommandResult(process.exitValue(), output.toString(), "")
            }
        } catch (t: Throwable) {
            drain.shutdownNow()
            ProbeCommandResult(null, "", "", thrown = "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            drain.shutdownNow()
        }
    }
}

