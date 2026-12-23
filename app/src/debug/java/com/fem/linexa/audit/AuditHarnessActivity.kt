package com.fem.linexa.audit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.fem.linexa.domain.launcher.LauncherApps
import com.fem.linexa.domain.distro.DistroCatalog
import com.fem.linexa.domain.packagemanager.PackageManagerRegistry
import com.fem.linexa.domain.packagemanager.PackageOperation
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallProbe
import com.fem.linexa.service.installer.AppPendingMarkerStore
import com.fem.linexa.service.installer.InstallCoordinator
import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallSelection
import com.fem.linexa.service.rootfs.integrity.DpkgRecoveryPhase
import com.fem.linexa.service.rootfs.integrity.DpkgRecoveryService
import com.fem.linexa.service.rootfs.integrity.RootfsIntegrityManager
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeService
import com.fem.linexa.ui.screens.packagemanager.OperationStatus
import com.fem.linexa.ui.screens.packagemanager.PackageOperationSession
import com.fem.linexa.ui.screens.workspace.AppInstallTracker
import com.fem.linexa.ui.screens.workspace.InstalledStates
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * DEBUG-ONLY audit harness (never packaged in release: lives in src/debug).
 *
 * Runs the closure measurements on a real device without UI automation or a
 * test APK:
 *
 *   adb shell am start -n com.fem.linexa/.audit.AuditHarnessActivity \
 *     --es mode terminal --es workspace_id <id>
 *   adb shell am start -n com.fem.linexa/.audit.AuditHarnessActivity \
 *     --es mode probe --es workspace_id <id>
 *
 * Terminal mode: normal/root open latency, close latency, natural `exit`
 * latency, and a 4 ms main-looper heartbeat around every operation.
 * Probe mode: throttle/dedupe/corpus-change/correctness checks against the
 * real guest package manager.
 *
 * Safety: the workspace must carry `.linexa-audit-fixture`; otherwise the
 * harness refuses. It never closes T0 and stops the runtime only if it started
 * it itself.
 */
class AuditHarnessActivity : ComponentActivity() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AuditEntryPoint {
        fun installCoordinator(): AppInstallCoordinator
        fun installProbe(): AppInstallProbe
        fun appPendingMarkerStore(): AppPendingMarkerStore
        fun quickCommandsResolver(): QuickCommandsResolver

        /** Production distro installer the Add-distro screen uses. */
        fun distroInstallCoordinator(): InstallCoordinator

        /** Production DPKG recovery service the Package Manager uses. */
        fun dpkgRecoveryService(): DpkgRecoveryService

        /** Process-wide package-operation owner the Package Manager uses. */
        fun packageOperationSession(): PackageOperationSession

        /** Resolves the real package provider (apt/apk/...) for a workspace. */
        fun packageManagerRegistry(): PackageManagerRegistry

        /** Production small-text fetcher the Debian/Fedora resolver uses. */
        fun simpleHttpTextFetcher(): com.fem.linexa.service.distro.SimpleHttpTextFetcher
    }

    private val heartbeat = MainThreadHeartbeat()
    // Audit runs must survive the activity leaving the foreground (the
    // physical device can be touched while a multi-minute install runs).
    // This debug-only scope lives as long as the app process.
    private val harnessScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var bound: RuntimeBinder? = null
    private val connected = CountDownLatch(1)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            bound = service as? RuntimeBinder
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra("mode") ?: "terminal"
        val workspaceId = intent.getStringExtra("workspace_id") ?: fixtureWorkspaceId()
        harnessScope.launch {
            val started = SystemClock.elapsedRealtime()
            out("HARNESS START mode=$mode workspace=$workspaceId")
            try {
                if (mode == "provision") {
                    // creating a new lab workspace has no fixture yet.
                    // Every other mode keeps the fixture gate unchanged.
                    runProvision()
                    return@launch
                }
                if (workspaceId == null || !File(filesDir, "workspaces/$workspaceId/.linexa-audit-fixture").exists()) {
                    out("REFUSED: no .linexa-audit-fixture workspace")
                    return@launch
                }
                when (mode) {
                    "terminal" -> runTerminal(workspaceId)
                    "batch" -> runTerminalBatch(workspaceId)
                    "probe" -> runProbe(workspaceId)
                    "stop" -> runStop(workspaceId)
                    "exec" -> runExec(workspaceId)
                    "exec2" -> runExecTwo(workspaceId)
                    "fetch" -> runFetch()
                    "pty" -> runPty(workspaceId)
                    "pkgop" -> runPkgOp(workspaceId)
                    "pkgop2" -> runPkgOpPair(workspaceId)
                    "verify" -> runVerify(workspaceId)
                    "recovery" -> runRecovery(workspaceId)
                    "affinity2" -> runAffinity(2)
                    "affinity_reset" -> runAffinity(8)
                    else -> out("REFUSED: unknown mode $mode")
                }
            } catch (t: Throwable) {
                out("FAILED ${t::class.java.simpleName}: ${t.message}")
                Log.e("AUDIT_METRIC", "FAILED", t)
            } finally {
                out("HARNESS DONE mode=$mode elapsed=${SystemClock.elapsedRealtime() - started}ms")
                withContext(Dispatchers.Main) { runCatching { finish() } }
            }
        }
    }

    // ── terminal latency ────────────────────────────────────────────────

    private suspend fun runTerminal(workspaceId: String) {
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        out("workspace_started_here=${!initiallyRunning}")
        heartbeat.start()
        val opened = mutableListOf<String>()
        try {
            val opens = mutableListOf<Long>()
            repeat(10) {
                heartbeat.reset()
                val t0 = System.nanoTime()
                val id = binder.openTerminal(workspaceId)
                val ms = (System.nanoTime() - t0) / 1_000_000
                opened += id
                opens += ms
                awaitTerminal(binder, workspaceId, id) { it is TerminalState.Running }
                out("open_ms=$ms open_heartbeat_max_ms=${heartbeat.snapshot()}")
            }
            out("open_p50_ms=${percentile(opens, 50)} open_p90_ms=${percentile(opens, 90)} " +
                "open_p95_ms=${percentile(opens, 95)} open_p99_ms=${percentile(opens, 99)}")

            heartbeat.reset()
            val rt0 = System.nanoTime()
            val rootId = binder.openRootTerminal(workspaceId)
            val rootMs = (System.nanoTime() - rt0) / 1_000_000
            opened += rootId
            awaitTerminal(binder, workspaceId, rootId) { it is TerminalState.Running }
            out("root_open_ms=$rootMs root_open_heartbeat_max_ms=${heartbeat.snapshot()}")

            val closes = mutableListOf<Long>()
            opened.take(5).forEach { id ->
                heartbeat.reset()
                val t0 = System.nanoTime()
                binder.closeTerminal(workspaceId, id)
                val ms = (System.nanoTime() - t0) / 1_000_000
                closes += ms
                opened.remove(id)
                out("close_ms=$ms close_heartbeat_max_ms=${heartbeat.snapshot()}")
            }
            out("close_p50_ms=${percentile(closes, 50)} close_p90_ms=${percentile(closes, 90)}")

            repeat(5) { i ->
                val id = binder.openTerminal(workspaceId)
                opened += id
                awaitTerminal(binder, workspaceId, id) { it is TerminalState.Running }
                val pty = binder.getPtySession(workspaceId, id)
                if (pty == null) {
                    out("exit_$i SKIPPED: no pty")
                } else {
                    heartbeat.reset()
                    val t0 = System.nanoTime()
                    pty.write("exit\n")
                    awaitTerminal(binder, workspaceId, id) {
                        it == null || it is TerminalState.Stopped || it is TerminalState.Error
                    }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    opened.remove(id)
                    out("exit_ms=$ms exit_heartbeat_max_ms=${heartbeat.snapshot()} index=$i")
                }
            }
            opened.forEach { id -> runCatching { binder.closeTerminal(workspaceId, id) } }
        } finally {
            out("heartbeat_global_max_ms=${heartbeat.stop()}")
            runCatching { unbindService(connection) }
            if (!initiallyRunning) {
                startService(RuntimeService.stopIntent(this, workspaceId))
            }
        }
    }

    // ── ───────────────────────────────────────

    private suspend fun runTerminalBatch(workspaceId: String) {
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        heartbeat.start()
        val opened = mutableListOf<String>()
        try {
            // Recreation: open -> ready -> close, five times. This is the
            // "closed a terminal and opened a new one" user path.
            val recreationOpen = mutableListOf<Long>()
            val recreationClose = mutableListOf<Long>()
            repeat(5) {
                heartbeat.reset()
                val o0 = System.nanoTime()
                val id = binder.openTerminal(workspaceId)
                val openMs = (System.nanoTime() - o0) / 1_000_000
                awaitTerminal(binder, workspaceId, id) { it is TerminalState.Running }
                recreationOpen += openMs
                out("recreation_open_ms=$openMs recreation_open_heartbeat_max_ms=${heartbeat.snapshot()}")

                heartbeat.reset()
                val c0 = System.nanoTime()
                binder.closeTerminal(workspaceId, id)
                val closeMs = (System.nanoTime() - c0) / 1_000_000
                recreationClose += closeMs
                out("recreation_close_ms=$closeMs recreation_close_heartbeat_max_ms=${heartbeat.snapshot()}")
            }
            out("recreation_open_p50_ms=${percentile(recreationOpen, 50)} " +
                "recreation_open_p90_ms=${percentile(recreationOpen, 90)} " +
                "recreation_close_p50_ms=${percentile(recreationClose, 50)}")

            // Multiple-terminal creation: five concurrent requests (the
            // runtime serializes per workspace, so wall time is the queue).
            heartbeat.reset()
            val wall0 = System.nanoTime()
            val ids = coroutineScope {
                (1..5).map {
                    async {
                        val t0 = System.nanoTime()
                        val id = binder.openTerminal(workspaceId)
                        Triple(id, (System.nanoTime() - t0) / 1_000_000, System.nanoTime())
                    }
                }.awaitAll()
            }
            val wallMs = (System.nanoTime() - wall0) / 1_000_000
            ids.forEach { (id, ms, _) ->
                opened += id
                awaitTerminal(binder, workspaceId, id) { it is TerminalState.Running }
                out("concurrent_open_ms=$ms")
            }
            out("concurrent_open_wall_ms=$wallMs concurrent_open_heartbeat_max_ms=${heartbeat.snapshot()}")

            heartbeat.reset()
            val closeWall0 = System.nanoTime()
            coroutineScope {
                opened.map { id -> async { binder.closeTerminal(workspaceId, id) } }.awaitAll()
            }
            val closeWallMs = (System.nanoTime() - closeWall0) / 1_000_000
            opened.clear()
            out("concurrent_close_wall_ms=$closeWallMs concurrent_close_heartbeat_max_ms=${heartbeat.snapshot()}")
            out("batch_audit=PASS")
        } finally {
            out("heartbeat_global_max_ms=${heartbeat.stop()}")
            runCatching { unbindService(connection) }
            if (!initiallyRunning) {
                startService(RuntimeService.stopIntent(this, workspaceId))
            }
        }
    }

    // ── ───────────────────────────────────────

    /**
     * Controlled low-core simulation: restrict every thread of THIS app process
     * to [cores] CPUs (0..cores-1) via sched_setaffinity. No root, no other app
     * is touched, and the restriction dies with the process. Debug-only and
     * explicitly a simulation, not a low-end physical device.
     */
    private fun runAffinity(cores: Int) {
        val mask = ((1 shl cores) - 1).toString(16)
        val pid = android.os.Process.myPid()
        val result = runCatching {
            val p = ProcessBuilder("/system/bin/taskset", "-ap", mask, pid.toString())
                .redirectErrorStream(true)
                .start()
            val text = p.inputStream.bufferedReader().readText().trim()
            val code = p.waitFor()
            "exit=$code output=${text.take(200)}"
        }.getOrElse { "threw=${it.message}" }
        val allowed = runCatching {
            File("/proc/self/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list:") }
        }.getOrNull()
        out("affinity_set cores=0-${cores - 1} mask=$mask $result $allowed")
    }

    private suspend fun runStop(workspaceId: String) {
        val binder = bindRuntime()
        val before = binder.getState(workspaceId)
        out("stop_state_initial=${before::class.simpleName}")
        val spawnCmd = intent.getStringExtra("spawn_cmd")
        val stopDelayS = intent.getStringExtra("stop_delay_s")?.toLongOrNull() ?: 2L
        if (!spawnCmd.isNullOrBlank()) {
            if (before !is RuntimeState.Running) {
                startService(RuntimeService.startIntent(this, workspaceId))
                awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
            }
            val tid = binder.openTerminal(workspaceId)
            out("stop_terminal_open id=$tid")
            awaitTerminal(binder, workspaceId, tid) { it is TerminalState.Running }
            val pty = binder.getPtySession(workspaceId, tid)
            if (pty == null) {
                out("stop_terminal_missing id=$tid")
            } else {
                pty.write(spawnCmd + "\n")
                out("stop_terminal_spawned id=$tid pid=${pty.pid} cmd=<$spawnCmd> alive=${pty.isAlive}")
                delay(stopDelayS * 1000)
                out(
                    "stop_terminal_before_stop id=$tid alive=${pty.isAlive} " +
                        "exit=${pty.exitCode} state=${binder.terminalStates.value[workspaceId]?.get(tid)}"
                )
            }
        }
        val beforeStop = binder.getState(workspaceId)
        out("stop_state_before=${beforeStop::class.simpleName}")
        if (beforeStop is RuntimeState.Running || beforeStop is RuntimeState.Starting) {
            startService(RuntimeService.stopIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Stopped }
        }
        out("stop_state_after=${binder.getState(workspaceId)::class.simpleName}")
        delay(1_000)
        out("stop_terminal_states_after=${binder.terminalStates.value[workspaceId]}")
        runCatching { unbindService(connection) }
    }

    private suspend fun runProbe(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val resolver = ep.quickCommandsResolver()
        // The portable branch alone can be empty; resolve the catalog for a
        // known distribution so the corpus is the real launcher corpus.
        val nodes = sequenceOf(
            "debian" to "12",
            "debian" to "13",
            "ubuntu" to "22.04",
            "alpine" to "3.24.1",
            "arch" to null,
            "fedora" to null
        ).map { (d, v) -> resolver.resolve(d, v) }
            .firstOrNull { it.isNotEmpty() }
            ?: resolver.resolve(null, null)
        val apps = LauncherApps.fromCatalog(nodes)
        if (apps.isEmpty()) {
            out("REFUSED: empty catalog")
            return
        }
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        val tracker = AppInstallTracker(
            ep.installCoordinator(),
            ep.installProbe(),
            ep.appPendingMarkerStore()
        )
        try {
            tracker.attach(workspaceId, binder)
            tracker.setApps(apps)
            awaitProbeIdle(tracker, 1)
            out("initial_probe_count=${tracker.probeCountForTest()} apps=${apps.size} states=${tracker.states.value.size}")

            tracker.refresh(); tracker.refresh(); delay(150)
            out("after_rapid_refresh_count=${tracker.probeCountForTest()} expected=1")

            tracker.refresh(force = true)
            tracker.refresh()
            delay(50)
            out("inflight_count=${tracker.probeCountForTest()} expected=2")
            awaitProbeIdle(tracker, 2)

            delay(5_200)
            tracker.refresh()
            awaitProbeIdle(tracker, 3)
            out("after_window_count=${tracker.probeCountForTest()} expected=3")

            val half = apps.take(max(1, apps.size / 2))
            tracker.setApps(half)
            awaitProbeIdle(tracker, 4)
            tracker.setApps(half)
            delay(200)
            out("corpus_change_count=${tracker.probeCountForTest()} expected=4 states=${tracker.states.value.size}")

            val installed = ep.installProbe().installedNames(binder, workspaceId)
            if (installed == null) {
                out("CORRECTNESS_FAILED: guest package set unavailable")
            } else {
                val expected = InstalledStates.mergeStates(half, installed, emptyMap())
                var checked = 0
                var mismatches = 0
                half.filter { it.verificationPackages.isNotEmpty() }.forEach { app ->
                    checked++
                    if (expected[app.id] != tracker.states.value[app.id]) {
                        mismatches++
                        out("MISMATCH ${app.name} expected=${expected[app.id]} actual=${tracker.states.value[app.id]}")
                    }
                }
                val hit = half.firstOrNull { app ->
                    app.verificationPackages.any { it in installed }
                }
                val miss = half.firstOrNull { app ->
                    app.verificationPackages.isNotEmpty() && app.verificationPackages.none { it in installed }
                }
                out("correctness checked=$checked mismatches=$mismatches installed_packages=${installed.size}")
                out("known_hit=${hit?.name} state=${hit?.let { tracker.states.value[it.id] }}")
                out("known_miss=${miss?.name} state=${miss?.let { tracker.states.value[it.id] }}")
            }
            out("probe_audit=${if (tracker.probeCountForTest() == 4L) "PASS" else "FAIL"}")
        } finally {
            tracker.detach()
            runCatching { unbindService(connection) }
            if (!initiallyRunning) {
                startService(RuntimeService.stopIntent(this, workspaceId))
            }
        }
    }

    // ── ──────────────────────────────────

    /**
     * Provisions one catalog distro through the real [InstallCoordinator] —
     * the same singleton `InstallFlowViewModel` drives for the Add-distro
     * screen. No fixture gate: the workspace does not exist yet. The caller
     * supplies the exact display name; the coordinator owns the row,
     * download, SHA-256 check, extraction, initialization and integrity
     * capture.
     *
     *   adb shell am start -n <pkg>/.audit.AuditHarnessActivity \
     *     --es mode provision --es distro ubuntu --es name ubuntu-22-04
     */
    private suspend fun runProvision() {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val coordinator = ep.distroInstallCoordinator()
        val distroId = intent.getStringExtra("distro")
        val name = intent.getStringExtra("name")
        if (distroId.isNullOrBlank() || name.isNullOrBlank()) {
            out("REFUSED: provision needs --es distro <id> --es name <workspace-name>")
            return
        }
        val manifest = DistroCatalog.findById(distroId)
        if (manifest == null) {
            out("REFUSED: unknown distro id '$distroId'")
            return
        }

        out("provision_prepare distro=${manifest.id} version=${manifest.version} name=$name")
        val t0 = SystemClock.elapsedRealtime()
        var confirmed = false
        // Real production entry point: download + checksum + analysis. The
        // state flow is a StateFlow, so subscribing after this call still
        // replays the current Preparing/Ready/Failed state.
        coordinator.prepare(InstallSelection.Distro(manifest))
        out("provision_prepare_invoked state=${coordinator.state.value::class.java.simpleName}")
        val terminal = withTimeout(45 * 60_000L) {
            coordinator.state
                .onEach { state ->
                    when (state) {
                        is InstallFlowState.Preparing -> {
                            val pct = state.progress?.let { " progress=${(it * 100).toInt()}%" } ?: ""
                            out("provision_state preparing step=${state.step}$pct")
                        }
                        is InstallFlowState.ReuseAvailable -> {
                            out(
                                "provision_state reuse_available identity=${state.archive.identity} " +
                                    "label=${state.archive.distroLabel} version=${state.archive.version} " +
                                    "bytes=${state.archive.bytes} verified=${state.archive.verified}"
                            )
                            val accepted = coordinator.useExistingArchive()
                            out("provision_reuse_existing accepted=$accepted")
                        }
                        is InstallFlowState.Ready -> {
                            out(
                                "provision_state ready container=${state.summary.containerCode} " +
                                    "distro=${state.summary.distroName} version=${state.summary.version} " +
                                    "arch=${state.summary.archAbi} archiveBytes=${state.summary.archiveBytes} " +
                                    "requiredFreeBytes=${state.summary.requiredFreeBytes} " +
                                    "overwritesExisting=${state.summary.overwritesExisting}"
                            )
                            if (!confirmed) {
                                confirmed = true
                                out("provision_confirm name=$name")
                                coordinator.confirm(name)
                            }
                        }
                        is InstallFlowState.Installing ->
                            out("provision_state installing step=${state.step}")
                        is InstallFlowState.Completed ->
                            out(
                                "provision_state completed workspace=${state.workspaceId} " +
                                    "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                            )
                        is InstallFlowState.Failed ->
                            out(
                                "provision_state failed reason=${state.reason} " +
                                    "workspace=${state.workspaceId}"
                            )
                        else -> out("provision_state ${state::class.java.simpleName}")
                    }
                }
                .first { it is InstallFlowState.Completed || it is InstallFlowState.Failed }
        }

        when (terminal) {
            is InstallFlowState.Completed -> reportWorkspace(terminal.workspaceId)
            is InstallFlowState.Failed -> out("provision_result=FAIL reason=${terminal.reason}")
            else -> Unit
        }
        runCatching { unbindService(connection) }
    }

    /** Filesystem evidence after a successful install; hashes, not full dumps. */
    private fun reportWorkspace(workspaceId: String) {
        val base = File(filesDir, "workspaces/$workspaceId")
        val linexa = File(base, ".linexa")
        val rootfs = File(base, "rootfs")
        out("workspace_base=$base exists=${base.isDirectory}")
        out("workspace_rootfs exists=${rootfs.isDirectory} entries=${rootfs.list()?.size ?: -1}")
        out("workspace_linexa exists=${linexa.isDirectory} entries=${linexa.list()?.sorted()}")
        File(linexa, "generation.json").takeIf { it.isFile }?.let {
            out("generation_sha256=${sha256(it)} bytes=${it.length()}")
        }
        File(linexa, "manifest.json").takeIf { it.isFile }?.let {
            out("manifest_sha256=${sha256(it)} bytes=${it.length()}")
        }
        File(base, "config.yaml").takeIf { it.isFile }?.let {
            out("config_bytes=${it.length()}")
        }
    }

    private data class ExecRun(
        val id: String,
        val start: Long,
        val end: Long,
        val exit: Int,
        val output: String = ""
    )

    /**
     * Runs the app's real package-operation exec path
     * ([RuntimeBinder.execCommandStreaming] → `PRootContainerRuntime` →
     * `PackageOperationCoordinator`), optionally two conflicting commands
     * staggered by 250 ms to observe per-rootfs serialization.
     *
     *   --es mode exec --es workspace_id <id> --es cmd "apt-get update"
     *   --es cmd2 "apt-get install -y htop" --es timeout_s 900
     */
    private suspend fun runExec(workspaceId: String) {
        val cmd = intent.getStringExtra("cmd")
        val cmd2 = intent.getStringExtra("cmd2")
        val timeout = intent.getStringExtra("timeout_s")?.toLongOrNull() ?: 900L
        if (cmd.isNullOrBlank()) {
            out("REFUSED: exec needs --es cmd <command>")
            return
        }
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        out("exec_started_by_harness=${!initiallyRunning}")
        try {
            if (cmd2.isNullOrBlank()) {
                val t0 = SystemClock.elapsedRealtime()
                var lines = 0
                var last = ""
                val result = binder.execCommandStreaming(workspaceId, cmd, timeout) { line ->
                    lines++
                    last = line
                }
                out(
                    "exec_done cmd=<$cmd> exit=${result.exitCode} outcome=${result.outcome} " +
                        "elapsed_ms=${SystemClock.elapsedRealtime() - t0} lines=$lines " +
                        "last=<${last.take(300)}>"
                )
                dumpExecOutput(workspaceId, "exec", cmd, result)
            } else {
                val t0 = SystemClock.elapsedRealtime()
                val runs = coroutineScope {
                    val a = async {
                        val start = SystemClock.elapsedRealtime()
                        val r = binder.execCommandStreaming(workspaceId, cmd, timeout) { }
                        ExecRun("A", start, SystemClock.elapsedRealtime(), r.exitCode, r.output)
                    }
                    delay(250)
                    val b = async {
                        val start = SystemClock.elapsedRealtime()
                        val r = binder.execCommandStreaming(workspaceId, cmd2, timeout) { }
                        ExecRun("B", start, SystemClock.elapsedRealtime(), r.exitCode, r.output)
                    }
                    listOf(a.await(), b.await())
                }.sortedBy { it.start }
                val overlap = runs.size == 2 && runs[0].end > runs[1].start
                runs.forEach {
                    out(
                        "exec_parallel id=${it.id} start_ms=${it.start - t0} end_ms=${it.end - t0} " +
                            "exit=${it.exit}"
                    )
                    val path = File(File(filesDir, "audit"), "exec_parallel_${it.id}.txt")
                    path.parentFile?.mkdirs()
                    path.writeText(it.output)
                    out("exec_parallel_output id=${it.id} file=${path.name} bytes=${it.output.length}")
                }
                out("exec_parallel_overlap=$overlap expected=false")
            }
        } finally {
            if (!initiallyRunning) startService(RuntimeService.stopIntent(this, workspaceId))
            runCatching { unbindService(connection) }
        }
    }

    /**
     * Runs one package operation on each of two DIFFERENT
     * workspaces concurrently, through the same binder path as [runExec].
     * The per-rootfs queue must not become a global lock, so both commands
     * must overlap. Evidence: per-run start/end offsets and outputs.
     *
     *   --es mode exec2 --es workspace_id <id1> --es cmd "dpkg --audit; sleep 12"
     *   --es workspace_id2 <id2> --es cmd2 "apk info -e bash; sleep 12"
     */
    private suspend fun runExecTwo(workspaceId: String) {
        val workspaceId2 = intent.getStringExtra("workspace_id2")
        val cmd = intent.getStringExtra("cmd")
        val cmd2 = intent.getStringExtra("cmd2")
        val timeout = intent.getStringExtra("timeout_s")?.toLongOrNull() ?: 900L
        if (workspaceId2.isNullOrBlank() || cmd.isNullOrBlank() || cmd2.isNullOrBlank()) {
            out("REFUSED: exec2 needs --es workspace_id2 <id> --es cmd <command> --es cmd2 <command>")
            return
        }
        if (!File(filesDir, "workspaces/$workspaceId2/.linexa-audit-fixture").exists()) {
            out("REFUSED: no .linexa-audit-fixture workspace for $workspaceId2")
            return
        }
        val binder = bindRuntime()
        val started = mutableListOf<String>()
        for (id in listOf(workspaceId, workspaceId2)) {
            if (binder.getState(id) !is RuntimeState.Running) {
                startService(RuntimeService.startIntent(this, id))
                awaitWorkspace(binder, id) { it is RuntimeState.Running }
                started += id
            }
        }
        out("exec2_started_by_harness=${started.joinToString(",")}")
        try {
            val t0 = SystemClock.elapsedRealtime()
            val runs = coroutineScope {
                val a = async {
                    val start = SystemClock.elapsedRealtime()
                    val r = binder.execCommandStreaming(workspaceId, cmd, timeout) { }
                    ExecRun(workspaceId, start, SystemClock.elapsedRealtime(), r.exitCode, r.output)
                }
                val b = async {
                    val start = SystemClock.elapsedRealtime()
                    val r = binder.execCommandStreaming(workspaceId2, cmd2, timeout) { }
                    ExecRun(workspaceId2, start, SystemClock.elapsedRealtime(), r.exitCode, r.output)
                }
                listOf(a.await(), b.await())
            }.sortedBy { it.start }
            val overlap = runs.size == 2 && runs[0].end > runs[1].start
            runs.forEach {
                out(
                    "exec2_run workspace=${it.id} start_ms=${it.start - t0} end_ms=${it.end - t0} " +
                        "exit=${it.exit}"
                )
                val path = File(File(filesDir, "audit"), "exec2_${it.id}.txt")
                path.parentFile?.mkdirs()
                path.writeText(it.output)
                out("exec2_output workspace=${it.id} file=${path.name} bytes=${it.output.length}")
            }
            out("exec2_overlap=$overlap expected=true")
        } finally {
            started.forEach { startService(RuntimeService.stopIntent(this, it)) }
            runCatching { unbindService(connection) }
        }
    }

    /**
     * Opens a real PTY through [RuntimeBinder.openTerminal], types a command
     * exactly as a user would, optionally closes the terminal after
     * `close_after_s`, then probes whether the guest writer survived. Typed
     * terminal input deliberately bypasses the package coordinator (the
     * native dpkg lock is the authority), so this is the terminal-close
     * scenario, not the serialization one.
     *
     *   --es mode pty --es workspace_id <id> --es cmd "apt-get install -y htop"
     *   [--es close_after_s 5]
     */
    private suspend fun runPty(workspaceId: String) {
        val cmd = intent.getStringExtra("cmd")
        if (cmd.isNullOrBlank()) {
            out("REFUSED: pty needs --es cmd <command>")
            return
        }
        val closeAfter = intent.getStringExtra("close_after_s")?.toLongOrNull() ?: 5L
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        val tid = binder.openTerminal(workspaceId)
        out("pty_open id=$tid started_by_harness=${!initiallyRunning}")
        awaitTerminal(binder, workspaceId, tid) { it is TerminalState.Running }
        val pty = binder.getPtySession(workspaceId, tid)
        if (pty == null) {
            out("pty_missing id=$tid")
            return
        }
        out("pty_pid=${pty.pid} alive=${pty.isAlive}")
        pty.write(cmd + "\n")
        out("pty_wrote cmd=<$cmd>")
        delay(closeAfter * 1000)
        val before = runCatching { pty.currentTranscript() }.getOrDefault("")
        out("pty_before_close alive=${pty.isAlive} exit=${pty.exitCode} tail=<${before.takeLast(300)}>")
        out("pty_transcript_before ${dumpAuditText("pty_before_$tid", before)}")
        val replacement = binder.closeTerminal(workspaceId, tid)
        out(
            "pty_closed id=$tid replacement=$replacement alive_after=${pty.isAlive} " +
                "exit_after=${pty.exitCode}"
        )
        delay(2_000)
        out("pty_after_2s alive=${pty.isAlive} exit=${pty.exitCode}")
        val ps = binder.execCommandStreaming(
            workspaceId,
            "ps -A 2>/dev/null | grep -E 'apt-get|dpkg|apk' | grep -v grep || true",
            60
        ) { }
        out("pty_guest_writers exit=${ps.exitCode} out=<${ps.output.trim().take(400)}>")
        if (!initiallyRunning) startService(RuntimeService.stopIntent(this, workspaceId))
    }

    /**
     * Starts a real controlled package operation through
     * [PackageOperationSession] — the same singleton the Package Manager
     * screen uses — then optionally cancels it after N seconds. This is the
     * path that exercises `PackageOperationCoordinator` serialization, the
     * operation journal and the cancellation handle; typed terminal input
     * bypasses all three by design.
     *
     *   --es mode pkgop --es manager apt --es op install --es package htop
     *   [--es cancel_after_s 20] [--es timeout_s 1800]
     */
    private suspend fun runPkgOp(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val session = ep.packageOperationSession()
        val registry = ep.packageManagerRegistry()
        val managerKey = intent.getStringExtra("manager") ?: "apt"
        val opName = intent.getStringExtra("op") ?: "install"
        val packageName = intent.getStringExtra("package")?.trim().orEmpty()
        val cancelAfter = intent.getStringExtra("cancel_after_s")?.toLongOrNull()
        val timeoutS = intent.getStringExtra("timeout_s")?.toLongOrNull() ?: 1_800L
        val provider = registry.providerFor(managerKey)
        if (provider == null) {
            out("REFUSED: no package provider '$managerKey'")
            return
        }
        val operation = when (opName) {
            "install" -> PackageOperation.INSTALL
            "remove" -> PackageOperation.REMOVE
            "refresh" -> PackageOperation.REFRESH
            "upgrade" -> PackageOperation.UPGRADE
            else -> {
                out("REFUSED: unknown op '$opName'")
                return
            }
        }
        if (operation != PackageOperation.REFRESH && operation != PackageOperation.UPGRADE &&
            packageName.isBlank()
        ) {
            out("REFUSED: op $opName needs --es package <name>")
            return
        }
        val binder = bindRuntime()
        val initiallyRunning = binder.getState(workspaceId) is RuntimeState.Running
        if (!initiallyRunning) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        val label = "$opName $packageName".trim()
        val opId = session.start(workspaceId, operation, packageName.ifBlank { null }, label) {
            when (operation) {
                PackageOperation.INSTALL -> provider.install(binder, workspaceId, packageName)
                PackageOperation.REMOVE -> provider.remove(binder, workspaceId, packageName)
                PackageOperation.REFRESH -> provider.refreshSources(binder, workspaceId)
                PackageOperation.UPGRADE, PackageOperation.UPDATE ->
                    provider.upgrade(binder, workspaceId)
            }
        }
        if (opId == null) {
            out("pkgop_refused reason=another operation is already active for $workspaceId")
            return
        }
        out("pkgop_started id=$opId manager=$managerKey op=$operation package=$packageName label=<$label>")
        val t0 = SystemClock.elapsedRealtime()
        var cancelJob: Job? = null
        if (cancelAfter != null) {
            cancelJob = lifecycleScope.launch {
                delay(cancelAfter * 1000)
                val accepted = session.cancel(opId)
                out("pkgop_cancel_requested accepted=$accepted at_ms=${SystemClock.elapsedRealtime() - t0}")
            }
        }
        var last: OperationStatus? = null
        val final = withTimeout(timeoutS * 1000) {
            session.stateFor(workspaceId)
                .filterNotNull()
                .onEach { snap ->
                    if (snap.operationId == opId && snap.status != last) {
                        last = snap.status
                        out("pkgop_state status=${snap.status} elapsed_ms=${SystemClock.elapsedRealtime() - t0}")
                    }
                }
                .first { it.operationId == opId && !it.status.isActive }
        }
        cancelJob?.cancel()
        out(
            "pkgop_done status=${final.status} elapsed_ms=${SystemClock.elapsedRealtime() - t0} " +
                "output_tail=<${final.output.takeLast(600)}>"
        )
        out("pkgop_output ${dumpAuditText("pkgop_${final.status.name.lowercase()}", final.output)}")
        if (!initiallyRunning) startService(RuntimeService.stopIntent(this, workspaceId))
    }

    /**
     * Two production PackageOperationSession callers. The second
     * start is issued after [delay_ms] against either the same workspace or
     * [workspace_id2]. Same-workspace starts are expected to be refused by
     * the session while the first is active; independent workspaces are
     * expected to run concurrently. This drives the process-wide singleton
     * behind the Package Manager screen, not a shell and not a second
     * coordinator.
     *
     *   --es mode pkgop2 --es workspace_id <id> [--es workspace_id2 <id>]
     *     [--es op refresh] [--es package <name>] [--es manager apt]
     *     [--es op2 refresh] [--es package2 <name>] [--es manager2 apk]
     *     [--es delay_ms 500] [--es timeout_s 1800]
     */
    private suspend fun runPkgOpPair(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val session = ep.packageOperationSession()
        val registry = ep.packageManagerRegistry()
        val workspaceId2 = intent.getStringExtra("workspace_id2") ?: workspaceId
        if (!File(filesDir, "workspaces/$workspaceId2/.linexa-audit-fixture").exists()) {
            out("REFUSED: no .linexa-audit-fixture workspace $workspaceId2")
            return
        }
        val delayMs = intent.getStringExtra("delay_ms")?.toLongOrNull() ?: 500L
        val timeoutS = intent.getStringExtra("timeout_s")?.toLongOrNull() ?: 1_800L
        val binder = bindRuntime()
        val startedHere = mutableListOf<String>()
        for (ws in listOf(workspaceId, workspaceId2).distinct()) {
            if (binder.getState(ws) !is RuntimeState.Running) {
                startService(RuntimeService.startIntent(this, ws))
                awaitWorkspace(binder, ws) { it is RuntimeState.Running }
                startedHere += ws
            }
        }

        suspend fun startOne(
            slot: String,
            ws: String,
            managerKey: String,
            opName: String,
            packageName: String
        ): String? {
            val provider = registry.providerFor(managerKey)
            if (provider == null) {
                out("pkgop2_refused slot=$slot reason=no package provider '$managerKey'")
                return null
            }
            val operation = when (opName) {
                "install" -> PackageOperation.INSTALL
                "remove" -> PackageOperation.REMOVE
                "refresh" -> PackageOperation.REFRESH
                "upgrade" -> PackageOperation.UPGRADE
                else -> {
                    out("pkgop2_refused slot=$slot reason=unknown op '$opName'")
                    return null
                }
            }
            if (operation != PackageOperation.REFRESH && operation != PackageOperation.UPGRADE &&
                packageName.isBlank()
            ) {
                out("pkgop2_refused slot=$slot reason=op $opName needs --es package <name>")
                return null
            }
            val label = "$opName $packageName".trim()
            val opId = session.start(ws, operation, packageName.ifBlank { null }, label) {
                when (operation) {
                    PackageOperation.INSTALL -> provider.install(binder, ws, packageName)
                    PackageOperation.REMOVE -> provider.remove(binder, ws, packageName)
                    PackageOperation.REFRESH -> provider.refreshSources(binder, ws)
                    PackageOperation.UPGRADE, PackageOperation.UPDATE ->
                        provider.upgrade(binder, ws)
                }
            }
            if (opId == null) {
                out(
                    "pkgop2_refused slot=$slot workspace=$ws manager=$managerKey " +
                        "op=$operation package=$packageName " +
                        "reason=another operation is already active"
                )
            } else {
                out(
                    "pkgop2_started slot=$slot id=$opId workspace=$ws manager=$managerKey " +
                        "op=$operation package=$packageName label=<$label>"
                )
            }
            return opId
        }

        suspend fun observe(slot: String, ws: String, opId: String) {
            val t0 = SystemClock.elapsedRealtime()
            var last: OperationStatus? = null
            val final = withTimeout(timeoutS * 1000) {
                session.stateFor(ws)
                    .filterNotNull()
                    .onEach { snap ->
                        if (snap.operationId == opId && snap.status != last) {
                            last = snap.status
                            out(
                                "pkgop2_state slot=$slot status=${snap.status} " +
                                    "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                            )
                        }
                    }
                    .first { it.operationId == opId && !it.status.isActive }
            }
            out(
                "pkgop2_done slot=$slot status=${final.status} " +
                    "elapsed_ms=${SystemClock.elapsedRealtime() - t0} " +
                    "output_tail=<${final.output.takeLast(600)}>"
            )
            out(
                "pkgop2_output slot=$slot " +
                    dumpAuditText("pkgop2_${slot.lowercase()}_${final.status.name.lowercase()}", final.output)
            )
        }

        val idA = startOne(
            "A",
            workspaceId,
            intent.getStringExtra("manager") ?: "apt",
            intent.getStringExtra("op") ?: "refresh",
            intent.getStringExtra("package")?.trim().orEmpty()
        )
        if (idA == null) {
            startedHere.forEach { startService(RuntimeService.stopIntent(this, it)) }
            return
        }
        delay(delayMs)
        val idB = startOne(
            "B",
            workspaceId2,
            intent.getStringExtra("manager2") ?: (intent.getStringExtra("manager") ?: "apt"),
            intent.getStringExtra("op2") ?: (intent.getStringExtra("op") ?: "refresh"),
            intent.getStringExtra("package2")?.trim()
                ?: intent.getStringExtra("package")?.trim().orEmpty()
        )
        coroutineScope {
            val jobA = launch { observe("A", workspaceId, idA) }
            val jobB = idB?.let { id -> launch { observe("B", workspaceId2, id) } }
            jobA.join()
            jobB?.join()
        }
        startedHere.forEach { startService(RuntimeService.stopIntent(this, it)) }
    }

    /**
     * Fetches one or two URLs through the exact production text fetcher used
     * by the linuxcontainers resolver and the checksum sidecar reader. Used to
     * tell a network-path failure apart from a parse failure without guessing.
     *
     *   --es mode fetch --es url <url> [--es url2 <url>]
     */
    private suspend fun runFetch() {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val fetcher = ep.simpleHttpTextFetcher()
        val urls = listOfNotNull(
            intent.getStringExtra("url"),
            intent.getStringExtra("url2")
        )
        if (urls.isEmpty()) {
            out("REFUSED: fetch needs --es url <url>")
            return
        }
        urls.forEachIndexed { index, url ->
            val t0 = SystemClock.elapsedRealtime()
            runCatching { fetcher.getText(url) }
                .onSuccess {
                    out(
                        "fetch_ok index=$index url=<$url> bytes=${it.length} " +
                            "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                    )
                }
                .onFailure {
                    out(
                        "fetch_fail index=$index url=<$url> error=${it.javaClass.name}: ${it.message} " +
                            "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                    )
                }
        }
    }

    /** Runs the production integrity verifier against a workspace rootfs. */
    private fun runVerify(workspaceId: String) {
        val base = File(filesDir, "workspaces/$workspaceId")
        val manager = RootfsIntegrityManager(base)
        out("verify_generation=${manager.generation(workspaceId)::class.java.simpleName}")
        val t0 = SystemClock.elapsedRealtime()
        when (val result = manager.verify(workspaceId, File(base, "rootfs"))) {
            is com.fem.linexa.service.rootfs.integrity.RootfsIntegrityVerifier.Result.Success -> {
                val v = result.verification
                out(
                    "verify_result=${if (v.isTrusted) "PASS" else "FAIL"} level=${v.level} " +
                        "generation=${v.generationId} trustedBaseline=${v.trustedBaseline} " +
                        "coverageComplete=${v.coverageComplete} legacy=${v.legacy} " +
                        "differences=${v.differences.size} launchPermitted=${v.launchPermitted} " +
                        "recoveryPermitted=${v.recoveryPermitted} reason=<${v.reason}> " +
                        "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                )
                v.differences.take(20).forEach { d ->
                    out("verify_difference kind=${d.kind} severity=${d.severity} path=${d.path} detail=<${d.detail}>")
                }
            }
            is com.fem.linexa.service.rootfs.integrity.RootfsIntegrityVerifier.Result.Failure ->
                out("verify_result=FAIL reason=<${result.reason}> elapsed_ms=${SystemClock.elapsedRealtime() - t0}")
        }
    }

    /**
     * Calls the real [DpkgRecoveryService] — the object the Package Manager
     * screen uses — without any UI. `inspect` never runs a repair; `repair`
     * passes the explicit consent flag.
     *
     *   --es mode recovery --es action inspect
     *   --es mode recovery --es action repair --es allow_repair true
     */
    private suspend fun runRecovery(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val service = ep.dpkgRecoveryService()
        val action = intent.getStringExtra("action") ?: "inspect"
        val allow = intent.getStringExtra("allow_repair")?.toBoolean() ?: false
        val t0 = SystemClock.elapsedRealtime()
        val snapshot = when (action) {
            "inspect" -> service.inspect(workspaceId)
            "repair" -> service.recover(workspaceId, allowRepair = allow)
            else -> {
                out("REFUSED: unknown recovery action '$action'")
                return
            }
        }
        out(
            "recovery action=$action allow=$allow phase=${snapshot.phase} " +
                "canCheck=${snapshot.canCheck} canRepair=${snapshot.canRepair} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
        )
        out("recovery_reason=<${snapshot.reason}>")
        out(
            "recovery_context operation=${snapshot.operationId} generation=${snapshot.generationId} " +
                "journal=${snapshot.journalState} lock=<${snapshot.lockSummary}> evidence=<${snapshot.evidenceDir}>"
        )
        snapshot.findings.forEach { out("recovery_finding=<$it>") }
        snapshot.proposedCommands.forEach { out("recovery_proposed=<$it>") }
    }

    private fun sha256(file: File): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrElse { "error:${it.message}" }

    // ── helpers ─────────────────────────────────────────────────────────

    private fun fixtureWorkspaceId(): String? =
        File(filesDir, "workspaces").listFiles().orEmpty()
            .filter { it.isDirectory }
            .firstOrNull { File(it, ".linexa-audit-fixture").exists() }
            ?.name

    private fun bindRuntime(): RuntimeBinder {
        val intent = Intent(this, RuntimeService::class.java)
        check(bindService(intent, connection, Context.BIND_AUTO_CREATE)) { "RuntimeService bind failed" }
        check(connected.await(15, TimeUnit.SECONDS)) { "RuntimeService bind timeout" }
        return requireNotNull(bound) { "no RuntimeBinder" }
    }

    private suspend fun awaitWorkspace(
        binder: RuntimeBinder,
        workspaceId: String,
        predicate: (RuntimeState?) -> Boolean
    ) = withTimeout(90_000) {
        while (!predicate(binder.getState(workspaceId))) delay(100)
    }

    private suspend fun awaitTerminal(
        binder: RuntimeBinder,
        workspaceId: String,
        terminalId: String,
        predicate: (TerminalState?) -> Boolean
    ) = withTimeout(60_000) {
        while (!predicate(binder.terminalStates.value[workspaceId]?.get(terminalId))) delay(50)
    }

    private suspend fun awaitProbeIdle(tracker: AppInstallTracker, expected: Long) =
        withTimeout(60_000) {
            while (tracker.probeCountForTest() < expected || tracker.probing.value) delay(50)
            delay(100)
        }

    private fun percentile(values: List<Long>, p: Int): Long {
        if (values.isEmpty()) return -1
        val sorted = values.sorted()
        return sorted[((p / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.lastIndex)]
    }

    private fun out(line: String) {
        Log.i("AUDIT_METRIC", line)
        runCatching {
            val dir = File(filesDir, "audit")
            dir.mkdirs()
            File(dir, "audit_${intent.getStringExtra("mode") ?: "terminal"}.log")
                .appendText("${SystemClock.elapsedRealtime()} $line\n")
        }
    }

    /**
     * Writes the full stdout/stderr of a one-shot exec to the app's audit
     * directory so it can be pulled verbatim (`run-as … cat`). Logcat only
     * carries a digest, because `dpkg -l` and apt output are long.
     */
    /**
     * Writes a text artefact into the app's audit directory and returns the
     * `name bytes=N` fragment for the metric line.
     */
    private fun dumpAuditText(prefix: String, text: String): String {
        val name = "${prefix}_${System.currentTimeMillis()}.txt"
        val file = File(File(filesDir, "audit"), name)
        file.parentFile?.mkdirs()
        file.writeText(text)
        return "file=$name bytes=${file.length()}"
    }

    private fun dumpExecOutput(
        workspaceId: String,
        mode: String,
        cmd: String,
        result: CommandResult
    ) {
        val safe = cmd.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').take(40)
        val name = "${mode}_${safe}_${System.currentTimeMillis()}.txt"
        val file = File(File(filesDir, "audit"), name)
        file.parentFile?.mkdirs()
        file.writeText(
            buildString {
                appendLine("# cmd: $cmd")
                appendLine("# workspace: $workspaceId")
                appendLine("# exit=${result.exitCode} outcome=${result.outcome}")
                appendLine("# --- stdout ---")
                append(result.output)
                if (result.error.isNotEmpty()) {
                    appendLine()
                    appendLine("# --- stderr ---")
                    append(result.error)
                }
            }
        )
        out("exec_output file=$name bytes=${file.length()} exit=${result.exitCode} outcome=${result.outcome}")
    }

    /** 4 ms main-looper heartbeat; returns the largest callback gap. */
    private class MainThreadHeartbeat {
        private val handler = Handler(Looper.getMainLooper())
        private var maxGap = 0L
        private var last = 0L
        private var running = false
        private val tick = object : Runnable {
            override fun run() {
                val now = SystemClock.uptimeMillis()
                if (last != 0L) maxGap = max(maxGap, now - last)
                last = now
                if (running) handler.postDelayed(this, 4)
            }
        }

        fun start() = onMain {
            running = true
            last = SystemClock.uptimeMillis()
            handler.postDelayed(tick, 4)
        }

        fun reset() = onMain {
            maxGap = 0L
            last = SystemClock.uptimeMillis()
        }

        fun snapshot(): Long {
            var v = 0L
            onMain { v = maxGap }
            return v
        }

        fun stop(): Long {
            var v = 0L
            onMain {
                running = false
                handler.removeCallbacks(tick)
                v = maxGap
            }
            return v
        }

        private fun onMain(block: () -> Unit) {
            val latch = CountDownLatch(1)
            handler.post {
                try { block() } finally { latch.countDown() }
            }
            check(latch.await(5, TimeUnit.SECONDS)) { "main looper unavailable" }
        }
    }
}
