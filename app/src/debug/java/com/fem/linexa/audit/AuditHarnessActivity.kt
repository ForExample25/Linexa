package com.fem.linexa.audit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import com.fem.linexa.domain.launcher.LauncherApps
import com.fem.linexa.domain.distro.DistroCatalog
import com.fem.linexa.domain.packagemanager.PackageManagerRegistry
import com.fem.linexa.domain.packagemanager.PackageOperation
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallProbe
import com.fem.linexa.service.installer.AppPendingMarkerStore
import com.fem.linexa.service.installer.InstallCoordinator
import com.fem.linexa.service.installer.InstallFlowState
import com.fem.linexa.service.installer.InstallSelection
import com.fem.linexa.service.installer.PrepareOutcome
import com.fem.linexa.service.rootfs.integrity.DpkgRecoveryPhase
import com.fem.linexa.service.rootfs.integrity.DpkgRecoveryService
import com.fem.linexa.service.rootfs.WorkspaceRootFsMetadata
import com.fem.linexa.service.workspace.WorkspaceDeleter
import com.fem.linexa.service.rootfs.integrity.RootfsIntegrityManager
import com.fem.linexa.service.runtime.HostForegroundState
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeService
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.desktop.X11SessionManager
import com.fem.linexa.service.runtime.desktop.TermuxX11
import com.fem.linexa.service.runtime.desktop.X11SessionState
import com.fem.linexa.service.runtime.features.AudioBridgeProvisioner
import com.fem.linexa.service.runtime.features.AudioCapture
import com.fem.linexa.service.runtime.features.AudioFeatureState
import com.fem.linexa.service.runtime.features.AudioSink
import com.fem.linexa.service.runtime.features.DesktopInstallationService
import com.fem.linexa.service.runtime.features.DesktopPreset
import com.fem.linexa.service.runtime.features.DesktopResolution
import com.fem.linexa.service.runtime.features.DesktopRunMode
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.service.runtime.features.GuiBackend
import com.fem.linexa.service.runtime.features.MicBridgeProvisioner
import com.fem.linexa.service.runtime.features.MicFeatureState
import com.fem.linexa.service.runtime.features.WorkspaceAudioSupervisor
import com.fem.linexa.service.runtime.features.WorkspaceClipboardSupervisor
import com.fem.linexa.service.runtime.features.WorkspaceMicSupervisor
import com.fem.linexa.ui.permissions.microphonePermissionGranted
import com.fem.linexa.ui.screens.desktop.DesktopPortRegistry
import com.fem.linexa.ui.screens.desktop.DesktopSessionProvisioner
import com.fem.linexa.ui.screens.desktop.DesktopVncAuthProvisioner
import com.fem.linexa.ui.screens.desktop.DesktopUiState
import com.fem.linexa.ui.screens.desktop.DesktopViewModel
import com.fem.linexa.ui.screens.desktop.VncClient
import com.fem.linexa.ui.screens.desktop.VncFrame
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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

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

        // Desktop validation (2026-12-24): the production @Singleton dependencies
        // injected into DesktopViewModel, so the harness can construct the real
        // ViewModel without a Hilt ViewModel factory.
        fun workspaceRootFsMetadata(): WorkspaceRootFsMetadata
        fun runtimeTrace(): RuntimeTrace
        fun desktopPortRegistry(): DesktopPortRegistry
        fun x11SessionManager(): X11SessionManager
        fun workspaceFileManager(): WorkspaceFileManager
        fun desktopInstallationService(): DesktopInstallationService
        fun hostForegroundState(): HostForegroundState
        fun workspaceClipboardSupervisor(): WorkspaceClipboardSupervisor
        fun workspaceDeleter(): WorkspaceDeleter

        // Microphone device validation (2026-12-25): the same production
        // capture/supervisor singletons the Features tab injects.
        fun audioCapture(): AudioCapture
        fun workspaceMicSupervisor(): WorkspaceMicSupervisor

        // Audio playback device validation (2026-12-25): independent of mic.
        fun audioSink(): AudioSink
        fun workspaceAudioSupervisor(): WorkspaceAudioSupervisor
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
        if (mode == "desktop" || mode == "desktop-stop") {
            // One fresh log per desktop validation invocation (other modes keep
            // their historical append behaviour).
            File(filesDir, "audit/audit_$mode.log").delete()
        }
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
                if (mode == "importlocal") {
                    // Offline validation: import an archive already staged
                    // inside the debug app's private files/local_archives.
                    // Same production InstallCoordinator path as a SAF pick.
                    runImportLocal()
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
                    "desktop" -> runDesktop(workspaceId)
                    "desktop-stop" -> runDesktopStop(workspaceId)
                    "audio" -> runAudio(workspaceId)
                    "mic" -> runMic(workspaceId)
                    "delete" -> runDelete(workspaceId)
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

    private val hostForegroundState: HostForegroundState by lazy(LazyThreadSafetyMode.NONE) {
        EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
            .hostForegroundState()
    }

    /**
     * Production MainActivity forwards window focus to HostForegroundState
     * (the API 29+ clipboard-read prerequisite). AuditHarnessActivity does the
     * same so the clipboard bridge can be validated through its real host
     * path on a debug-only device without MainActivity.
     */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        runCatching { hostForegroundState.onWindowFocusChanged(hasFocus) }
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

    /**
     * Offline variant of [runProvision]: imports a local archive that was
     * staged at `files/local_archives/<file>` (for example via `run-as`
     * streaming, because the validation host is offline). Runs the same
     * production [InstallCoordinator] prepare/Ready/confirm/Completed path as
     * the SAF file picker. The optional expected SHA-256 is checked before the
     * coordinator is invoked; the hash of the analyzed archive is logged.
     *
     *   am start ... --es mode importlocal --es file alpine.tar.gz \
     *     --es distro alpine --es version 3.24.1 --es name ws-a \
     *     --es sha256 <hex> [--es profile recommended]
     */
    private suspend fun runImportLocal() {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val coordinator = ep.distroInstallCoordinator()
        val fileName = intent.getStringExtra("file")
        val name = intent.getStringExtra("name")
        val distroName = intent.getStringExtra("distro") ?: "Local RootFS"
        val distroVersion = intent.getStringExtra("version") ?: "unknown"
        if (fileName.isNullOrBlank() || name.isNullOrBlank()) {
            out("REFUSED: importlocal needs --es file <name-in-files/local_archives> --es name <workspace-name>")
            return
        }
        val archiveRoot = File(filesDir, "local_archives").canonicalFile
        val archive = File(archiveRoot, fileName).canonicalFile
        if (!archive.path.startsWith(archiveRoot.path + File.separator) || !archive.isFile) {
            out("REFUSED: local archive not found under files/local_archives: $fileName")
            return
        }
        val actualSha = sha256(archive)
        val expectedSha = intent.getStringExtra("sha256")?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        if (expectedSha != null && expectedSha != actualSha) {
            out("REFUSED: checksum mismatch expected=$expectedSha actual=$actualSha")
            return
        }
        val profile = when (intent.getStringExtra("profile")?.lowercase()) {
            "extended" -> WorkspaceAccessProfile.EXTENDED
            "legacy" -> WorkspaceAccessProfile.LEGACY
            else -> WorkspaceAccessProfile.RECOMMENDED
        }
        out(
            "importlocal_prepare file=$fileName bytes=${archive.length()} sha256=$actualSha " +
                "checksum=${if (expectedSha != null) "verified" else "recorded"} " +
                "distro=<$distroName> version=<$distroVersion> name=<$name> profile=${profile.id}"
        )
        val t0 = SystemClock.elapsedRealtime()
        var confirmed = false
        val terminal = withTimeout(45 * 60_000L) {
            val outcome = coordinator.prepare(
                InstallSelection.File(
                    uri = Uri.fromFile(archive),
                    distroName = distroName,
                    distroVersion = distroVersion
                )
            )
            out(
                "importlocal_prepare_invoked outcome=${outcome::class.java.simpleName} " +
                    "state=${coordinator.state.value::class.java.simpleName}"
            )
            if (outcome is PrepareOutcome.Busy) {
                out("importlocal_result=FAIL busy reason=${outcome.state.reason} phase=${outcome.state.activePhase}")
                return@withTimeout InstallFlowState.Failed(outcome.state.reason)
            }
            coordinator.state
                .onEach { state ->
                    when (state) {
                        is InstallFlowState.Preparing -> {
                            val pct = state.progress?.let { " progress=${(it * 100).toInt()}%" } ?: ""
                            out("importlocal_state preparing step=${state.step}$pct")
                        }
                        is InstallFlowState.Ready -> {
                            out(
                                "importlocal_state ready container=${state.summary.containerCode} " +
                                    "distro=${state.summary.distroName} version=${state.summary.version} " +
                                    "arch=${state.summary.archAbi} archiveBytes=${state.summary.archiveBytes} " +
                                    "archiveVerified=${state.summary.archiveVerified} " +
                                    "requiredFreeBytes=${state.summary.requiredFreeBytes} " +
                                    "overwritesExisting=${state.summary.overwritesExisting} " +
                                    "metadataSource=${state.summary.metadataSource}"
                            )
                            if (!confirmed) {
                                confirmed = true
                                out("importlocal_confirm name=$name profile=${profile.id}")
                                coordinator.confirm(name, profile)
                            }
                        }
                        is InstallFlowState.Installing ->
                            out("importlocal_state installing step=${state.step}")
                        is InstallFlowState.Completed ->
                            out(
                                "importlocal_state completed workspace=${state.workspaceId} " +
                                    "elapsed_ms=${SystemClock.elapsedRealtime() - t0}"
                            )
                        is InstallFlowState.Failed ->
                            out(
                                "importlocal_state failed reason=${state.reason} " +
                                    "workspace=${state.workspaceId}"
                            )
                        else -> out("importlocal_state ${state::class.java.simpleName}")
                    }
                }
                .first { it is InstallFlowState.Completed || it is InstallFlowState.Failed }
        }
        when (terminal) {
            is InstallFlowState.Completed -> reportWorkspace(terminal.workspaceId)
            is InstallFlowState.Failed -> out("importlocal_result=FAIL reason=${terminal.reason}")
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


    // ── desktop lifecycle validation (2026-12-24) ───────────────────────

    /**
     * Real desktop validation through the production [DesktopViewModel] and
     * production [VncClient] on a disposable Lab workspace:
     *
     * 1. fail-closed auth gate (empty password, no explicit no-auth consent)
     * 2. authenticated VNC start (P720) + daemon/port/display/bind evidence
     * 3. production RFB connect / VncAuth / framebuffer decode / PPM evidence
     * 4. guest X checks + xev pointer click + xterm keyboard input
     * 5. host↔guest clipboard bridge (production supervisor + guest shims)
     * 6. same-client reconnect and second-ViewModel resume (no restart)
     * 7. stop cleanup + second start/stop cycle
     *
     * Every step records raw observed values plus an explicit PASS/FAIL line.
     */
    private suspend fun runDesktop(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val registry = ep.desktopPortRegistry()
        val x11 = ep.x11SessionManager()
        val fileManager = ep.workspaceFileManager()
        val supervisor = ep.workspaceClipboardSupervisor()
        val binder = bindRuntime()
        val startedHere = binder.getState(workspaceId) !is RuntimeState.Running
        if (startedHere) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        out(
            "desktop_workspace started_here=$startedHere state=${binder.getState(workspaceId)::class.java.simpleName} " +
                "session_active=${binder.hasActiveSession(workspaceId)}"
        )
        val cm = getSystemService(ClipboardManager::class.java)
        val originalClip = runCatching {
            cm?.primaryClip?.getItemAt(0)?.coerceToText(applicationContext)?.toString()
        }.getOrNull()
        val stores = mutableListOf<ViewModelStore>()
        val vms = mutableListOf<DesktopViewModel>()
        val clients = mutableListOf<VncClient>()
        try {
            val focused = awaitCondition(5_000, 100) { hostForegroundState.isWindowFocused.value }
            out(
                "desktop_host_focus isForeground=${hostForegroundState.isForeground.value} " +
                    "windowFocused=${hostForegroundState.isWindowFocused.value} waited=$focused"
            )

            // Clean any stale desktop daemons through the production stop path
            // before asserting the fail-closed auth gate starts nothing.
            if (binder.isDaemonAlive(workspaceId, "xvnc") ||
                binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
            ) {
                val (cleanupStore, cleanupVm) = newDesktopViewModel(ep)
                cleanupVm.configure(
                    FeatureSettings(
                        desktopMode = DesktopRunMode.VNC,
                        desktopBackend = GuiBackend.VNC
                    )
                )
                cleanupVm.attachBinder(workspaceId, binder)
                cleanupVm.stopDesktop(workspaceId)
                val cleaned = awaitCondition(20_000, 200) {
                    !binder.isDaemonAlive(workspaceId, "xvnc") &&
                        !binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
                }
                out("desktop_preexisting_cleanup ok=$cleaned")
                clearDesktopViewModel(cleanupStore)
            }

            val resolution = when (intent.getStringExtra("resolution")?.lowercase()) {
                "900p", "p900" -> DesktopResolution.P900
                "1080p", "p1080" -> DesktopResolution.P1080
                "auto", "p720", "720p", null, "" -> DesktopResolution.P720
                else -> DesktopResolution.P720
            }
            val expectedWidth = resolution.geometry?.substringBefore('x')?.toIntOrNull()
            val expectedHeight = resolution.geometry?.substringAfter('x')?.toIntOrNull()
            val password = "LnxLab24" // disposable Lab fixture credential (8 chars), never logged

            // 1) fail-closed auth gate
            val (store1, vm) = newDesktopViewModel(ep)
            stores += store1
            vms += vm
            vm.configure(
                FeatureSettings(
                    desktopMode = DesktopRunMode.VNC,
                    desktopBackend = GuiBackend.VNC,
                    desktopResolution = resolution,
                    desktopVncPreferZrle = false,
                    desktopVncPassword = "",
                    desktopVncAllowUnauthenticated = false,
                    desktopPreset = DesktopPreset.NONE
                )
            )
            vm.attachBinder(workspaceId, binder)
            val gateT0 = SystemClock.elapsedRealtime()
            vm.startDesktop(workspaceId, GuiBackend.VNC)
            val gateState = awaitDesktopTerminal(vm, 120_000)
            // releaseFailedStart runs right after the Error transition; wait for
            // the port/display it releases before asserting the fail-closed cleanup.
            val gateClean = awaitCondition(5_000, 100) {
                !binder.isDaemonAlive(workspaceId, "xvnc") &&
                    !binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME) &&
                    registry.vncPortFor(workspaceId, -1) == -1 &&
                    x11.displayFor(workspaceId) == null
            }
            val gateMs = SystemClock.elapsedRealtime() - gateT0
            val gateXvnc = binder.isDaemonAlive(workspaceId, "xvnc")
            val gateXsession = binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
            val gatePortRecorded = registry.vncPortFor(workspaceId, -1)
            val gateDisplay = x11.displayFor(workspaceId)
            val gateOk = gateState is DesktopUiState.Error && gateClean
            out(
                "desktop_auth_gate elapsed_ms=$gateMs state=${desktopStateLabel(gateState)} " +
                    "xvnc_alive=$gateXvnc xsession_alive=$gateXsession port_recorded=$gatePortRecorded " +
                    "display=$gateDisplay clean=$gateClean result=${if (gateOk) "PASS" else "FAIL"}"
            )

            // 2) authenticated start
            vm.configure(
                FeatureSettings(
                    desktopMode = DesktopRunMode.VNC,
                    desktopBackend = GuiBackend.VNC,
                    desktopResolution = resolution,
                    desktopVncPreferZrle = false,
                    desktopVncPassword = password,
                    desktopVncAllowUnauthenticated = false,
                    desktopPreset = DesktopPreset.NONE
                )
            )
            val startT0 = SystemClock.elapsedRealtime()
            vm.startDesktop(workspaceId, GuiBackend.VNC)
            val startState = awaitDesktopTerminal(vm, 180_000)
            val startMs = SystemClock.elapsedRealtime() - startT0
            val port = vm.vncPort
            val recordedPort = registry.vncPortFor(workspaceId, -1)
            val display = x11.displayFor(workspaceId)
            val xvncAlive = binder.isDaemonAlive(workspaceId, "xvnc")
            val xsessionAlive = binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
            val startOk = startState is DesktopUiState.Running && display != null &&
                recordedPort == port && xvncAlive && xsessionAlive
            out(
                "desktop_start elapsed_ms=$startMs state=${desktopStateLabel(startState)} " +
                    "resolution=${resolution.id}${if (expectedWidth != null && expectedHeight != null) "(${expectedWidth}x$expectedHeight)" else ""} " +
                    "port=$port recorded_port=$recordedPort display=$display " +
                    "daemons=(xvnc=$xvncAlive,xsession=$xsessionAlive,x11server=${binder.isDaemonAlive(workspaceId, TermuxX11.DAEMON_NAME)},webserver=${binder.isDaemonAlive(workspaceId, "webserver")}) " +
                    "x11_state=${x11.stateFor(workspaceId)} result=${if (startOk) "PASS" else "FAIL"}"
            )
            if (!startOk || display == null) {
                out("desktop_start_abort reason=not_running_or_missing_display")
                return
            }

            // 3) production bind proof + guest X evidence
            val bindProbe = runCatching {
                binder.execCommand(workspaceId, DesktopVncAuthProvisioner.BIND_PROBE_COMMAND)
            }.getOrNull()
            val proof = DesktopVncAuthProvisioner.loopbackProof(bindProbe?.output, port)
            val proofLabel = when (proof) {
                DesktopVncAuthProvisioner.LoopbackProof.Verified -> "Verified"
                DesktopVncAuthProvisioner.LoopbackProof.Unverified -> "Unverified"
                is DesktopVncAuthProvisioner.LoopbackProof.Violation -> "Violation(${proof.offenders})"
            }
            out(
                "desktop_vnc_bind_proof port=$port proof=$proofLabel raw_bytes=${bindProbe?.output?.length ?: -1} " +
                    "raw=<${oneLine(bindProbe?.output.orEmpty(), 160)}>"
            )
            guestExec(
                binder, workspaceId, "xdpyinfo",
                "env DISPLAY=$display xdpyinfo 2>&1 | grep -E 'dimensions:|depth of root window|version number|vendor string' | head -6"
            )
            guestExec(binder, workspaceId, "xrandr", "env DISPLAY=$display xrandr 2>&1 | head -8")
            guestExec(binder, workspaceId, "xwininfo_tree", "env DISPLAY=$display xwininfo -root -tree 2>&1 | head -25")
            guestExec(
                binder, workspaceId, "desktop_processes",
                "ps -eo pid,args 2>/dev/null || ps -ef 2>/dev/null || ps -A 2>/dev/null | grep -E '[X]vnc|[x]fce4|[x]fwm4|[s]tartxfce4' | head -20"
            )
            guestExec(
                binder, workspaceId, "desktop_session_procs",
                "ps -eo pid,args 2>/dev/null | grep -E '[x]fce4-session|[x]fwm4|[x]fdesktop|[x]fce4-panel|[s]tartxfce4|[x]-session-manager|[d]bus-daemon' | cut -c1-70 | head -8"
            )
            guestExec(
                binder, workspaceId, "desktop_session_bins",
                "for c in x-session-manager x-window-manager startxfce4 xfce4-session; do p=\$(command -v \$c 2>/dev/null); [ -n \"\$p\" ] && echo \"\$c=\$p->\$(readlink -f \"\$p\" 2>/dev/null)\"; done"
            )

            // 4) production VncClient: RFB handshake, VncAuth, framebuffer decode
            val client = VncClient()
            clients += client
            val connectT0 = SystemClock.elapsedRealtime()
            val connectFinished = withTimeoutOrNull(25_000) {
                client.connect(vm.vncHost, vm.vncPort, vm.vncPassword, vm.preferZrle)
                true
            } ?: false
            val connected = client.isConnected.value
            val frame = if (connected) {
                withTimeoutOrNull(25_000) { client.frame.filterNotNull().first() }
            } else null
            out(
                "desktop_vnc_connect elapsed_ms=${SystemClock.elapsedRealtime() - connectT0} " +
                    "finished=$connectFinished connected=$connected width=${client.frameWidth.value} " +
                    "height=${client.frameHeight.value} frame_present=${frame != null} " +
                    "generation=${frame?.generation} error=<${oneLine(client.error.value.orEmpty(), 200)}>"
            )
            if (!connected || frame == null) {
                out("desktop_vnc_connect_result=FAIL")
                return
            }
            // The first frame after connect can predate desktop paint (XFCE
            // starts asynchronously behind Xvnc). Wait up to 30 s for a frame
            // with sampled non-black, multi-colour content before recording
            // evidence; a still-blank frame remains a FAIL.
            var evidenceFrame = frame
            val initialGeneration = frame.generation
            val paintedInitially = frameLooksPainted(frame)
            val frameWaitT0 = SystemClock.elapsedRealtime()
            if (!paintedInitially) {
                val painted = withTimeoutOrNull(30_000) {
                    client.frame.filterNotNull().first {
                        it.generation > initialGeneration && frameLooksPainted(it)
                    }
                }
                if (painted != null) {
                    evidenceFrame = painted
                } else {
                    client.frame.value?.let { latest ->
                        if (latest.generation > initialGeneration) evidenceFrame = latest
                    }
                }
            }
            val frameWaitMs = SystemClock.elapsedRealtime() - frameWaitT0
            val evidence = saveFrameEvidence("desktop_frame", evidenceFrame)
            val dimsOk = expectedWidth == null || expectedHeight == null ||
                (evidenceFrame.width == expectedWidth && evidenceFrame.height == expectedHeight)
            val contentOk = evidenceFrame.generation > initialGeneration || paintedInitially
            out(
                "desktop_frame generation=${evidenceFrame.generation} initial_generation=$initialGeneration " +
                    "wait_ms=$frameWaitMs painted_initially=$paintedInitially width=${evidenceFrame.width} " +
                    "height=${evidenceFrame.height} file=${evidence.file} bytes=${evidence.bytes} " +
                    "sha256=${evidence.sha256} distinct_sampled=${evidence.distinctSampled} " +
                    "non_black_sampled=${evidence.nonBlackSampled}/${evidence.sampled} " +
                    "dims_match=$dimsOk content_changed=$contentOk " +
                    "result=${if (dimsOk && evidence.nonBlackSampled > 0 && evidence.distinctSampled > 1) "PASS" else "FAIL"}"
            )
            out(
                "desktop_vnc_connect_result=${if (dimsOk) "PASS" else "FAIL"} " +
                    "expected=${expectedWidth ?: "auto"}x${expectedHeight ?: "auto"} " +
                    "actual=${evidenceFrame.width}x${evidenceFrame.height}"
            )

            // 5) clipboard bridge (host↔guest) through production supervisor
            validateDesktopClipboard(
                workspaceId,
                binder,
                supervisor,
                File(fileManager.getRootfsPath(workspaceId), "var/spool/linexa-clip/in/clipboard")
            )

            // 6) pointer + keyboard input via VncClient into real guest windows
            validateDesktopInput(
                workspaceId, binder, display, client, evidenceFrame.width, evidenceFrame.height
            )

            // 7) same VncClient reconnect (no restart)
            val genBeforeDisconnect = client.frame.value?.generation ?: evidenceFrame.generation
            client.disconnect()
            out("desktop_vnc_disconnect connected=${client.isConnected.value}")
            val reconnectT0 = SystemClock.elapsedRealtime()
            withTimeoutOrNull(25_000) {
                client.connect(vm.vncHost, vm.vncPort, vm.vncPassword, vm.preferZrle)
            }
            val reconnected = client.isConnected.value
            val reFrame = if (reconnected) {
                withTimeoutOrNull(15_000) {
                    client.frame.filterNotNull().first { it.generation > genBeforeDisconnect }
                }
            } else null
            out(
                "desktop_vnc_reconnect elapsed_ms=${SystemClock.elapsedRealtime() - reconnectT0} " +
                    "connected=$reconnected width=${client.frameWidth.value} height=${client.frameHeight.value} " +
                    "frame_generation=${reFrame?.generation} prev_generation=$genBeforeDisconnect " +
                    "error=<${oneLine(client.error.value.orEmpty(), 160)}> " +
                    "result=${if (reconnected && reFrame != null) "PASS" else "FAIL"}"
            )
            client.disconnect()

            // 8) second ViewModel resume must reattach without restarting daemons
            val (store2, vm2) = newDesktopViewModel(ep)
            stores += store2
            vms += vm2
            vm2.configure(
                FeatureSettings(
                    desktopMode = DesktopRunMode.VNC,
                    desktopBackend = GuiBackend.VNC,
                    desktopResolution = resolution,
                    desktopVncPreferZrle = false,
                    desktopVncPassword = password,
                    desktopVncAllowUnauthenticated = false,
                    desktopPreset = DesktopPreset.NONE
                )
            )
            val resumeT0 = SystemClock.elapsedRealtime()
            vm2.attachBinder(workspaceId, binder)
            val resumed = awaitCondition(5_000, 100) { vm2.desktopState.value is DesktopUiState.Running }
            val resumeMs = SystemClock.elapsedRealtime() - resumeT0
            val resumePort = vm2.vncPort
            val resumeDisplay = x11.displayFor(workspaceId)
            val daemonXvncAfterResume = binder.isDaemonAlive(workspaceId, "xvnc")
            val daemonXsessionAfterResume = binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
            val resumeOk = resumed && resumePort == port && resumeDisplay == display &&
                daemonXvncAfterResume && daemonXsessionAfterResume
            out(
                "desktop_resume elapsed_ms=$resumeMs state=${desktopStateLabel(vm2.desktopState.value)} " +
                    "port=$resumePort same_port=${resumePort == port} display=$resumeDisplay " +
                    "same_display=${resumeDisplay == display} xvnc_alive=$daemonXvncAfterResume " +
                    "xsession_alive=$daemonXsessionAfterResume result=${if (resumeOk) "PASS" else "FAIL"}"
            )
            val client2 = VncClient()
            clients += client2
            withTimeoutOrNull(20_000) {
                client2.connect(vm2.vncHost, vm2.vncPort, vm2.vncPassword, vm2.preferZrle)
            }
            val client2Frame = if (client2.isConnected.value) {
                withTimeoutOrNull(15_000) { client2.frame.filterNotNull().first() }
            } else null
            out(
                "desktop_resume_vnc connected=${client2.isConnected.value} " +
                    "width=${client2.frameWidth.value} height=${client2.frameHeight.value} " +
                    "frame_present=${client2Frame != null} " +
                    "error=<${oneLine(client2.error.value.orEmpty(), 120)}> " +
                    "result=${if (client2.isConnected.value && client2Frame != null) "PASS" else "FAIL"}"
            )
            client2.disconnect()

            // 9) stop + cleanup assertions
            val stopT0 = SystemClock.elapsedRealtime()
            vm.stopDesktop(workspaceId)
            // stopDesktop emits Stopped immediately, then stops daemons and
            // clears port/display in the same coroutine. Wait for the complete
            // teardown rather than sampling between those steps.
            val stopOk = awaitCondition(20_000, 100) {
                !binder.isDaemonAlive(workspaceId, "xvnc") &&
                    !binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME) &&
                    vm.desktopState.value is DesktopUiState.Stopped &&
                    registry.vncPortFor(workspaceId, -1) == -1 &&
                    x11.displayFor(workspaceId) == null
            }
            val stopPortRecorded = registry.vncPortFor(workspaceId, -1)
            val stopDisplay = x11.displayFor(workspaceId)
            out(
                "desktop_stop elapsed_ms=${SystemClock.elapsedRealtime() - stopT0} " +
                    "state=${desktopStateLabel(vm.desktopState.value)} xvnc_alive=${binder.isDaemonAlive(workspaceId, "xvnc")} " +
                    "xsession_alive=${binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)} " +
                    "port_recorded=$stopPortRecorded display=$stopDisplay " +
                    "x11_state=${x11.stateFor(workspaceId)} result=${if (stopOk) "PASS" else "FAIL"}"
            )

            // 10) second full start/stop cycle
            val (store3, vm3) = newDesktopViewModel(ep)
            stores += store3
            vms += vm3
            vm3.configure(
                FeatureSettings(
                    desktopMode = DesktopRunMode.VNC,
                    desktopBackend = GuiBackend.VNC,
                    desktopResolution = resolution,
                    desktopVncPreferZrle = false,
                    desktopVncPassword = password,
                    desktopVncAllowUnauthenticated = false,
                    desktopPreset = DesktopPreset.NONE
                )
            )
            vm3.attachBinder(workspaceId, binder)
            val cycleT0 = SystemClock.elapsedRealtime()
            vm3.startDesktop(workspaceId, GuiBackend.VNC)
            val cycleState = awaitDesktopTerminal(vm3, 180_000)
            val cyclePort = vm3.vncPort
            val cycleDisplay = x11.displayFor(workspaceId)
            val cycleRunning = cycleState is DesktopUiState.Running
            out(
                "desktop_cycle2_start elapsed_ms=${SystemClock.elapsedRealtime() - cycleT0} " +
                    "state=${desktopStateLabel(cycleState)} port=$cyclePort display=$cycleDisplay " +
                    "recorded_port=${registry.vncPortFor(workspaceId, -1)} " +
                    "daemons=(xvnc=${binder.isDaemonAlive(workspaceId, "xvnc")},xsession=${binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)}) " +
                    "result=${if (cycleRunning && cycleDisplay != null && binder.isDaemonAlive(workspaceId, "xvnc") && binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)) "PASS" else "FAIL"}"
            )
            if (cycleRunning) {
                val vc = VncClient()
                clients += vc
                withTimeoutOrNull(20_000) {
                    vc.connect(vm3.vncHost, vm3.vncPort, vm3.vncPassword, vm3.preferZrle)
                }
                val cf = if (vc.isConnected.value) {
                    withTimeoutOrNull(15_000) { vc.frame.filterNotNull().first() }
                } else null
                out(
                    "desktop_cycle2_vnc connected=${vc.isConnected.value} width=${vc.frameWidth.value} " +
                        "height=${vc.frameHeight.value} frame_present=${cf != null} " +
                        "error=<${oneLine(vc.error.value.orEmpty(), 120)}> " +
                        "result=${if (vc.isConnected.value && cf != null) "PASS" else "FAIL"}"
                )
                vc.disconnect()
                val stop2T0 = SystemClock.elapsedRealtime()
                vm3.stopDesktop(workspaceId)
                val clean2 = awaitCondition(20_000, 100) {
                    !binder.isDaemonAlive(workspaceId, "xvnc") &&
                        !binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME) &&
                        vm3.desktopState.value is DesktopUiState.Stopped &&
                        registry.vncPortFor(workspaceId, -1) == -1 &&
                        x11.displayFor(workspaceId) == null
                }
                out(
                    "desktop_cycle2_stop elapsed_ms=${SystemClock.elapsedRealtime() - stop2T0} " +
                        "state=${desktopStateLabel(vm3.desktopState.value)} clean=$clean2 " +
                        "port_recorded=${registry.vncPortFor(workspaceId, -1)} display=${x11.displayFor(workspaceId)} " +
                        "result=${if (clean2) "PASS" else "FAIL"}"
                )
            }
            out("desktop_validation_completed=true")
        } finally {
            for (c in clients) runCatching { c.disconnect() }
            for (vm in vms) runCatching { vm.stopDesktop(workspaceId) }
            withTimeoutOrNull(20_000) {
                while (binder.isDaemonAlive(workspaceId, "xvnc") ||
                    binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)
                ) {
                    delay(200)
                }
            }
            for (name in listOf("audit-xev", "audit-xterm")) {
                runCatching { binder.stopDaemon(workspaceId, name) }
            }
            for (store in stores.reversed()) clearDesktopViewModel(store)
            runCatching { supervisor.releaseHostState(workspaceId) }
            runCatching {
                cm?.setPrimaryClip(ClipData.newPlainText("linexa-audit-restore", originalClip ?: ""))
            }
            if (startedHere) runCatching { startService(RuntimeService.stopIntent(this, workspaceId)) }
            out(
                "desktop_cleanup xvnc_alive=${runCatching { binder.isDaemonAlive(workspaceId, "xvnc") }.getOrDefault(false)} " +
                    "xsession_alive=${runCatching { binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME) }.getOrDefault(false)} " +
                    "workspace_stopped_here=$startedHere"
            )
            runCatching { unbindService(connection) }
        }
    }

    /** Lab-only deletion validation: production WorkspaceDeleter path on a fixture workspace. */
    private suspend fun runDelete(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val deleter = ep.workspaceDeleter()
        val fileManager = ep.workspaceFileManager()
        val binder = bindRuntime()
        val base = File(filesDir, "workspaces/$workspaceId")
        val rootfs = fileManager.getRootfsPath(workspaceId)
        val marker = File(base, ".linexa-audit-fixture")
        if (!marker.isFile) {
            out("delete_refused reason=missing_fixture workspace=$workspaceId")
            runCatching { unbindService(connection) }
            return
        }
        val siblingsBefore = File(filesDir, "workspaces").list()?.filter { it != workspaceId }?.sorted() ?: emptyList()
        val wasRunning = binder.getState(workspaceId) is RuntimeState.Running
        out(
            "delete_before workspace=$workspaceId runtime=${binder.getState(workspaceId)::class.java.simpleName} " +
                "was_running=$wasRunning base_exists=${base.isDirectory} rootfs_exists=${rootfs.isDirectory} " +
                "config_exists=${File(base, "config.yaml").isFile} " +
                "other_workspace_dirs=${siblingsBefore.size}"
        )
        val t0 = SystemClock.elapsedRealtime()
        val outcome = runCatching { deleter.delete(workspaceId) }
            .getOrElse { WorkspaceDeleter.Outcome.DeleteFailed("${it::class.java.simpleName}: ${it.message}") }
        val elapsed = SystemClock.elapsedRealtime() - t0
        val siblingsAfter = File(filesDir, "workspaces").list()?.filter { it != workspaceId }?.sorted() ?: emptyList()
        val stateAfter = binder.getState(workspaceId)
        val baseExists = base.exists()
        val rootfsExists = rootfs.exists()
        val siblingsIntact = siblingsBefore == siblingsAfter
        val outcomeName = when (outcome) {
            WorkspaceDeleter.Outcome.Deleted -> "Deleted"
            is WorkspaceDeleter.Outcome.StopFailed -> "StopFailed(${outcome.reason})"
            is WorkspaceDeleter.Outcome.DeleteFailed -> "DeleteFailed(${outcome.reason})"
        }
        val ok = outcome is WorkspaceDeleter.Outcome.Deleted && !baseExists && !rootfsExists &&
            stateAfter is RuntimeState.Stopped && siblingsIntact
        out(
            "delete_result elapsed_ms=$elapsed outcome=$outcomeName base_exists=$baseExists " +
                "rootfs_exists=$rootfsExists runtime_after=${stateAfter::class.java.simpleName} " +
                "siblings_intact=$siblingsIntact other_workspace_dirs=${siblingsAfter.size} " +
                "result=${if (ok) "PASS" else "FAIL"}"
        )
        runCatching { unbindService(connection) }
    }

    /** Explicit desktop-stop cleanup mode (also usable if a desktop run was interrupted). */
    private suspend fun runDesktopStop(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val registry = ep.desktopPortRegistry()
        val x11 = ep.x11SessionManager()
        val binder = bindRuntime()
        var store: ViewModelStore? = null
        try {
            val pair = newDesktopViewModel(ep)
            store = pair.first
            val vm = pair.second
            vm.configure(
                FeatureSettings(
                    desktopMode = DesktopRunMode.VNC,
                    desktopBackend = GuiBackend.VNC
                )
            )
            vm.attachBinder(workspaceId, binder)
            out(
                "desktop_stop_before runtime_state=${binder.getState(workspaceId)::class.java.simpleName} " +
                    "state=${desktopStateLabel(vm.desktopState.value)} xvnc_alive=${binder.isDaemonAlive(workspaceId, "xvnc")} " +
                    "xsession_alive=${binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME)} " +
                    "x11server_alive=${binder.isDaemonAlive(workspaceId, TermuxX11.DAEMON_NAME)} " +
                    "webserver_alive=${binder.isDaemonAlive(workspaceId, "webserver")} " +
                    "port_recorded=${registry.vncPortFor(workspaceId, -1)} display=${x11.displayFor(workspaceId)}"
            )
            val t0 = SystemClock.elapsedRealtime()
            vm.stopDesktop(workspaceId)
            val stoppedClean = awaitCondition(20_000, 100) {
                !binder.isDaemonAlive(workspaceId, "xvnc") &&
                    !binder.isDaemonAlive(workspaceId, DesktopSessionProvisioner.DAEMON_NAME) &&
                    !binder.isDaemonAlive(workspaceId, TermuxX11.DAEMON_NAME) &&
                    !binder.isDaemonAlive(workspaceId, "webserver") &&
                    vm.desktopState.value is DesktopUiState.Stopped &&
                    registry.vncPortFor(workspaceId, -1) == -1 &&
                    x11.displayFor(workspaceId) == null
            }
            out(
                "desktop_stop_result elapsed_ms=${SystemClock.elapsedRealtime() - t0} state=${desktopStateLabel(vm.desktopState.value)} " +
                    "clean=$stoppedClean port_recorded=${registry.vncPortFor(workspaceId, -1)} display=${x11.displayFor(workspaceId)} " +
                    "x11_state=${x11.stateFor(workspaceId)} result=${if (stoppedClean) "PASS" else "FAIL"}"
            )
        } finally {
            store?.let { clearDesktopViewModel(it) }
            runCatching { unbindService(connection) }
        }
    }

    /**
     * Microphone validation (2026-12-25): drives the production
     * [AudioCapture] (Android `AudioRecord`) + [WorkspaceMicSupervisor]
     * singletons inside a disposable fixture workspace.
     *
     * Run once before granting `RECORD_AUDIO` (expects PermissionDenied, no
     * guest FIFO/config changes, `open()` returning null) and again after
     * `pm grant` (expects Active(ALSA), a real guest read from the capture
     * FIFO delivering stereo-aligned PCM, and clean disable). Debug-only.
     */
    private suspend fun runAudio(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val sink = ep.audioSink()
        val supervisor = ep.workspaceAudioSupervisor()
        val fileManager = ep.workspaceFileManager()
        val binder = bindRuntime()
        val startedHere = binder.getState(workspaceId) !is RuntimeState.Running
        if (startedHere) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        val rootfs = fileManager.getRootfsPath(workspaceId)
        val sinkFifoHost = File(rootfs, AudioBridgeProvisioner.SINK_RELATIVE_PATH)
        val micFifoHost = File(rootfs, MicBridgeProvisioner.SOURCE_RELATIVE_PATH)
        val asoundHost = File(rootfs, AudioBridgeProvisioner.ASOUND_CONF_GUEST_PATH.trimStart('/'))
        val probeStream = runCatching { sink.open() }.getOrNull()
        var probeBytes = -1
        if (probeStream != null) {
            val silence = ByteArray(AudioBridgeProvisioner.READ_BUFFER_BYTES)
            probeBytes = runCatching { probeStream.write(silence, 0, silence.size) }.getOrDefault(-1)
            runCatching { probeStream.close() }
        }
        out(
            "audio_workspace started_here=$startedHere state=${binder.getState(workspaceId)::class.java.simpleName} " +
                "sink_available=${probeStream != null} probe_write_bytes=$probeBytes"
        )
        suspend fun exec(label: String, command: String): CommandResult {
            val result = runCatching { binder.execCommand(workspaceId, command) }
                .getOrElse { CommandResult(-1, "", "${it::class.java.simpleName}: ${it.message}") }
            out(
                "audio_exec label=$label exit=${result.exitCode} outcome=${result.outcome} " +
                    "output=<${oneLine(result.output, 500)}> error=<${oneLine(result.error, 200)}>"
            )
            return result
        }
        fun stateLabel(state: AudioFeatureState): String = when (state) {
            is AudioFeatureState.Active -> "Active(${state.mechanisms.joinToString("+")})"
            is AudioFeatureState.Failed -> "Failed(${state.reason})"
            else -> state::class.java.simpleName
        }
        suspend fun guestState() = exec(
            "state",
            "test -p /var/spool/linexa-audio/sink && echo fifo=present || echo fifo=absent; " +
                "grep -q 'Linexa audio' /etc/asound.conf 2>/dev/null && echo asound=linexa || echo asound=absent"
        )
        try {
            val pre = guestState()
            val enabled = supervisor.reconcileAudio(workspaceId, enabled = true)
            out(
                "audio_enable state=${stateLabel(enabled)} fifo_host_exists=${sinkFifoHost.exists()} " +
                    "asound_host_exists=${asoundHost.isFile} mic_source_fifo_exists=${micFifoHost.exists()}"
            )
            if (probeStream == null) {
                val post = guestState()
                val guestUnchanged = !post.output.contains("fifo=present") &&
                    !post.output.contains("asound=linexa")
                val clean = enabled is AudioFeatureState.Unsupported &&
                    !sinkFifoHost.exists() && guestUnchanged
                out(
                    "audio_unsupported_gate state=${stateLabel(enabled)} open_returned_null=true " +
                        "fifo_absent=${!sinkFifoHost.exists()} guest_unchanged=$guestUnchanged " +
                        "pre=<${oneLine(pre.output, 120)}> result=${if (clean) "PASS" else "FAIL"}"
                )
                return
            }
            if (enabled !is AudioFeatureState.Active) {
                out("audio_enable_result result=FAIL reason=not_active state=${stateLabel(enabled)}")
                return
            }
            val fifoCheck = exec(
                "fifo",
                "test -p /var/spool/linexa-audio/sink && echo fifo=present || echo fifo=absent"
            )
            val asoundCheck = exec(
                "asound",
                "grep -E 'Linexa audio|file |infile|pcm.!default' /etc/asound.conf 2>&1 | head -12"
            )
            val fifoPresent = fifoCheck.output.contains("fifo=present")
            val asoundHasSink = asoundCheck.output.contains("file \"/var/spool/linexa-audio/sink\"")
            val asoundHasCapture = asoundCheck.output.contains("infile") ||
                asoundCheck.output.contains("source")
            val independent = !micFifoHost.exists() && !asoundHasCapture
            val routingOk = fifoPresent && asoundHasSink
            out(
                "audio_routing alsa_ok=$routingOk fifo_present=$fifoPresent " +
                    "asound_has_file=$asoundHasSink mic_source_absent=$independent " +
                    "result=${if (routingOk && independent) "PASS" else "FAIL"}"
            )
            // Guest writes 32 KiB of s16le silence through the production FIFO;
            // completing within 15 s proves the host pump opened the reader and
            // accepted the stream (AudioTrack or explicit drain on sink failure).
            val played: CommandResult? = withContext(Dispatchers.IO) {
                runCatching {
                    binder.execCommand(
                        workspaceId,
                        "timeout 15 dd if=/dev/zero of=/var/spool/linexa-audio/sink " +
                            "bs=4096 count=8 2>/dev/null; echo dd_rc=\$?"
                    )
                }.getOrNull()
            }
            val playOut = played?.output.orEmpty()
            val ddRc = Regex("""dd_rc=(\d+)""").find(playOut)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            out(
                "audio_guest_playback exit=${played?.exitCode} dd_rc=$ddRc bytes=32768 " +
                    "probe_write_bytes=$probeBytes error=<${oneLine(played?.error.orEmpty(), 150)}> " +
                    "result=${if (ddRc == 0) "PASS" else "FAIL"}"
            )
            val disabled = supervisor.reconcileAudio(workspaceId, enabled = false)
            val post = guestState()
            val guestClean = post.output.contains("fifo=absent") && !post.output.contains("asound=linexa")
            val disableOk = disabled is AudioFeatureState.Disabled && !sinkFifoHost.exists() && guestClean
            out(
                "audio_disable state=${stateLabel(disabled)} fifo_host_absent=${!sinkFifoHost.exists()} " +
                    "guest_clean=$guestClean result=${if (disableOk) "PASS" else "FAIL"}"
            )
        } finally {
            runCatching { supervisor.reconcileAudio(workspaceId, enabled = false) }
            runCatching { supervisor.releaseHostState(workspaceId) }
            if (startedHere) {
                runCatching { startService(RuntimeService.stopIntent(this, workspaceId)) }
                runCatching {
                    awaitCondition(20_000, 100) { binder.getState(workspaceId) !is RuntimeState.Running }
                }
            }
            runCatching { unbindService(connection) }
        }
    }

    private suspend fun runMic(workspaceId: String) {
        val ep = EntryPointAccessors.fromApplication(applicationContext, AuditEntryPoint::class.java)
        val capture = ep.audioCapture()
        val supervisor = ep.workspaceMicSupervisor()
        val fileManager = ep.workspaceFileManager()
        val binder = bindRuntime()
        val startedHere = binder.getState(workspaceId) !is RuntimeState.Running
        if (startedHere) {
            startService(RuntimeService.startIntent(this, workspaceId))
            awaitWorkspace(binder, workspaceId) { it is RuntimeState.Running }
        }
        val rootfs = fileManager.getRootfsPath(workspaceId)
        val micFifoHost = File(rootfs, MicBridgeProvisioner.SOURCE_RELATIVE_PATH)
        val sinkFifoHost = File(rootfs, AudioBridgeProvisioner.SINK_RELATIVE_PATH)
        val asoundHost = File(rootfs, MicBridgeProvisioner.ASOUND_CONF_GUEST_PATH.trimStart('/'))
        val granted = microphonePermissionGranted(this)
        val availability = capture.availability()
        out(
            "mic_workspace started_here=$startedHere state=${binder.getState(workspaceId)::class.java.simpleName} " +
                "permission_granted=$granted availability=$availability"
        )
        suspend fun exec(label: String, command: String): CommandResult {
            val result = runCatching { binder.execCommand(workspaceId, command) }
                .getOrElse { CommandResult(-1, "", "${it::class.java.simpleName}: ${it.message}") }
            out(
                "mic_exec label=$label exit=${result.exitCode} outcome=${result.outcome} " +
                    "output=<${oneLine(result.output, 500)}> error=<${oneLine(result.error, 200)}>"
            )
            return result
        }
        fun stateLabel(state: MicFeatureState): String = when (state) {
            is MicFeatureState.Active -> "Active(${state.mechanisms.joinToString("+")})"
            is MicFeatureState.Failed -> "Failed(${state.reason})"
            else -> state::class.java.simpleName
        }
        try {
            val pre = exec(
                "pre",
                "test -p /var/spool/linexa-audio/source && echo fifo=present || echo fifo=absent; " +
                    "grep -q 'Linexa audio' /etc/asound.conf 2>/dev/null && echo asound=linexa || echo asound=absent"
            )
            val enabled = supervisor.reconcileMic(workspaceId, enabled = true)
            out(
                "mic_enable state=${stateLabel(enabled)} fifo_host_exists=${micFifoHost.exists()} " +
                    "asound_host_exists=${asoundHost.isFile} sink_fifo_exists=${sinkFifoHost.exists()}"
            )
            if (enabled is MicFeatureState.PermissionDenied || enabled is MicFeatureState.Unsupported) {
                val deniedStream = runCatching { capture.open() }.getOrNull()
                deniedStream?.close()
                val post = exec(
                    "denied_post",
                    "test -p /var/spool/linexa-audio/source && echo fifo=present || echo fifo=absent; " +
                        "grep -q 'Linexa audio' /etc/asound.conf 2>/dev/null && echo asound=linexa || echo asound=absent"
                )
                val fifoPresent = post.output.contains("fifo=present")
                val asoundLinexa = post.output.contains("asound=linexa")
                val noGuestChange = !fifoPresent && !asoundLinexa
                val gateOk = enabled is MicFeatureState.PermissionDenied &&
                    deniedStream == null && !micFifoHost.exists() && noGuestChange
                out(
                    "mic_permission_gate state=${stateLabel(enabled)} open_returned_null=${deniedStream == null} " +
                        "fifo_absent=${!micFifoHost.exists()} guest_unchanged=$noGuestChange " +
                        "pre=<${oneLine(pre.output, 120)}> result=${if (gateOk) "PASS" else "FAIL"}"
                )
                return
            }
            if (enabled !is MicFeatureState.Active) {
                out("mic_enable_result result=FAIL reason=not_active state=${stateLabel(enabled)}")
                return
            }
            val fifoCheck = exec(
                "fifo",
                "test -p /var/spool/linexa-audio/source && echo fifo=present || echo fifo=absent"
            )
            val asoundCheck = exec(
                "asound",
                "grep -E 'Linexa audio|infile|pcm.!default' /etc/asound.conf 2>&1 | head -12"
            )
            val fifoPresent = fifoCheck.output.contains("fifo=present")
            val asoundHasInfile = asoundCheck.output.contains("infile \"/var/spool/linexa-audio/source\"")
            val routingOk = fifoPresent &&
                asoundCheck.output.contains("Linexa audio") &&
                asoundHasInfile
            val independent = !sinkFifoHost.exists()
            out(
                "mic_routing alsa_ok=$routingOk fifo_present=$fifoPresent " +
                    "asound_has_infile=$asoundHasInfile playback_sink_absent=$independent " +
                    "result=${if (routingOk && independent) "PASS" else "FAIL"}"
            )
            // Guest opens the capture FIFO for reading; the host pump then
            // opens AudioRecord and feeds real PCM through the production path.
            val captured: CommandResult? = withContext(Dispatchers.IO) {
                runCatching {
                    binder.execCommand(
                        workspaceId,
                        "rm -f /tmp/linexa-mic-test.raw; " +
                            "timeout 15 dd if=/var/spool/linexa-audio/source of=/tmp/linexa-mic-test.raw bs=4096 count=4 2>/dev/null; " +
                            "bytes=\$(wc -c < /tmp/linexa-mic-test.raw 2>/dev/null || echo 0); " +
                            "hex=\$(od -An -tx1 -N 64 /tmp/linexa-mic-test.raw 2>/dev/null | tr -d ' \\n'); " +
                            "echo bytes=\$bytes; echo sample_hex=\$hex; rm -f /tmp/linexa-mic-test.raw"
                    )
                }.getOrNull()
            }
            val capOut = captured?.output.orEmpty()
            val bytes = Regex("""bytes=(\d+)""").find(capOut)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val hex = Regex("""sample_hex=([0-9a-fA-F]*)""").find(capOut)?.groupValues?.get(1).orEmpty()
            val nonZeroSample = hex.any { it != '0' }
            val aligned = bytes > 0 && bytes % 4 == 0
            val captureOk = aligned
            out(
                "mic_guest_capture exit=${captured?.exitCode} bytes=$bytes aligned_stereo=$aligned " +
                    "sample_hex_len=${hex.length} sample_nonzero=$nonZeroSample " +
                    "error=<${oneLine(captured?.error.orEmpty(), 150)}> " +
                    "result=${if (captureOk) "PASS" else "FAIL"}"
            )
            val disabled = supervisor.reconcileMic(workspaceId, enabled = false)
            val post = exec(
                "post_disable",
                "test -p /var/spool/linexa-audio/source && echo fifo=present || echo fifo=absent; " +
                    "grep -q 'Linexa audio' /etc/asound.conf 2>/dev/null && echo asound=linexa || echo asound=absent"
            )
            val guestClean = post.output.contains("fifo=absent") && !post.output.contains("asound=linexa")
            val disableOk = disabled is MicFeatureState.Disabled && !micFifoHost.exists() && guestClean
            out(
                "mic_disable state=${stateLabel(disabled)} fifo_host_absent=${!micFifoHost.exists()} " +
                    "guest_clean=$guestClean result=${if (disableOk) "PASS" else "FAIL"}"
            )
        } finally {
            runCatching { supervisor.reconcileMic(workspaceId, enabled = false) }
            runCatching { supervisor.releaseHostState(workspaceId) }
            if (startedHere) {
                runCatching { startService(RuntimeService.stopIntent(this, workspaceId)) }
                runCatching {
                    awaitCondition(20_000, 100) { binder.getState(workspaceId) !is RuntimeState.Running }
                }
            }
            runCatching { unbindService(connection) }
        }
    }

    private suspend fun awaitDesktopTerminal(vm: DesktopViewModel, timeoutMs: Long): DesktopUiState =
        withTimeoutOrNull(timeoutMs) {
            vm.desktopState.first {
                it is DesktopUiState.Running ||
                    it is DesktopUiState.RunningExternal ||
                    it is DesktopUiState.WebRunning ||
                    it is DesktopUiState.Error ||
                    it is DesktopUiState.X11Failed ||
                    it is DesktopUiState.NoSession ||
                    it is DesktopUiState.Stopped
            }
        } ?: vm.desktopState.value

    private fun desktopStateLabel(state: DesktopUiState): String = when (state) {
        DesktopUiState.Unbound -> "Unbound"
        DesktopUiState.Connected -> "Connected"
        DesktopUiState.Starting -> "Starting"
        DesktopUiState.InstallingDependencies -> "InstallingDependencies"
        DesktopUiState.NoSession -> "NoSession"
        is DesktopUiState.Running -> "Running(${state.workspaceId})"
        is DesktopUiState.RunningExternal -> "RunningExternal(${state.provider})"
        is DesktopUiState.WebRunning -> "WebRunning(${state.url})"
        is DesktopUiState.X11Failed -> "X11Failed(${state.reason})"
        is DesktopUiState.Error -> "Error(${state.reason})"
        DesktopUiState.Stopped -> "Stopped"
    }

    private fun newDesktopViewModel(ep: AuditEntryPoint): Pair<ViewModelStore, DesktopViewModel> {
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(DesktopViewModel::class.java)) {
                    "Unexpected ViewModel class ${modelClass.name}"
                }
                return DesktopViewModel(
                    application,
                    ep.workspaceRootFsMetadata(),
                    ep.runtimeTrace(),
                    ep.desktopPortRegistry(),
                    ep.x11SessionManager(),
                    ep.workspaceFileManager(),
                    ep.desktopInstallationService()
                ) as T
            }
        }
        return store to ViewModelProvider(store, factory)[DesktopViewModel::class.java]
    }

    private suspend fun clearDesktopViewModel(store: ViewModelStore) {
        withContext(Dispatchers.Main) { runCatching { store.clear() } }
    }

    private suspend fun awaitCondition(
        timeoutMs: Long,
        pollMs: Long = 200,
        condition: suspend () -> Boolean
    ): Boolean {
        suspend fun check(): Boolean = try {
            condition()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (check()) return true
            delay(pollMs)
        }
        return check()
    }

    private suspend fun guestExec(
        binder: RuntimeBinder,
        workspaceId: String,
        label: String,
        command: String
    ): CommandResult {
        val result = runCatching { binder.execCommand(workspaceId, command) }
            .getOrElse {
                CommandResult(-1, "", "${it::class.java.simpleName}: ${it.message}")
            }
        out(
            "desktop_exec label=$label exit=${result.exitCode} outcome=${result.outcome} " +
                "output=<${oneLine(result.output, 500)}> error=<${oneLine(result.error, 200)}>"
        )
        return result
    }

    private fun oneLine(value: String, max: Int = 400): String =
        value.replace('\n', '|').replace('\r', ' ').trim().take(max)

    private data class FrameEvidence(
        val file: String,
        val bytes: Long,
        val sha256: String,
        val distinctSampled: Int,
        val nonBlackSampled: Int,
        val sampled: Int
    )

    /**
     * Fast sampled check used while waiting for the guest desktop to paint:
     * at least one non-black pixel and at least two distinct RGB values in the
     * same 20k-point grid [saveFrameEvidence] samples.
     */
    private fun frameLooksPainted(frame: VncFrame): Boolean {
        val pixels = frame.pixels
        val total = minOf(frame.width * frame.height, pixels.size)
        if (total <= 0) return false
        val step = maxOf(1, total / 20_000)
        var first = -1
        var sawDifferent = false
        var nonBlack = 0
        var idx = 0
        while (idx < total) {
            val rgb = pixels[idx] and 0xFFFFFF
            if (first == -1) first = rgb
            if (rgb != 0) nonBlack++
            if (rgb != first) sawDifferent = true
            if (sawDifferent && nonBlack > 0) return true
            idx += step
        }
        return false
    }

    private fun saveFrameEvidence(prefix: String, frame: VncFrame): FrameEvidence {
        val snapshot = frame.pixels.copyOf()
        val w = frame.width
        val h = frame.height
        val dir = File(filesDir, "audit").apply { mkdirs() }
        val name = "${prefix}_${frame.generation}_${w}x${h}_${System.currentTimeMillis()}.ppm"
        val file = File(dir, name)
        file.outputStream().buffered().use { out ->
            out.write("P6\n$w $h\n255\n".toByteArray(Charsets.US_ASCII))
            val row = ByteArray(w * 3)
            for (y in 0 until h) {
                var offset = 0
                val base = y * w
                for (x in 0 until w) {
                    val p = snapshot[base + x]
                    row[offset++] = ((p shr 16) and 0xFF).toByte()
                    row[offset++] = ((p shr 8) and 0xFF).toByte()
                    row[offset++] = (p and 0xFF).toByte()
                }
                out.write(row)
            }
        }
        val total = minOf(w * h, snapshot.size)
        val step = maxOf(1, total / 20_000)
        var distinct = HashSet<Int>()
        var nonBlack = 0
        var sampled = 0
        var idx = 0
        while (idx < total) {
            val rgb = snapshot[idx] and 0xFFFFFF
            distinct.add(rgb)
            if (rgb != 0) nonBlack++
            sampled++
            idx += step
        }
        return FrameEvidence(
            file = name,
            bytes = file.length(),
            sha256 = sha256(file),
            distinctSampled = distinct.size,
            nonBlackSampled = nonBlack,
            sampled = sampled
        )
    }

    private suspend fun validateDesktopClipboard(
        workspaceId: String,
        binder: RuntimeBinder,
        supervisor: WorkspaceClipboardSupervisor,
        mirrorFile: File
    ) {
        val cm = getSystemService(ClipboardManager::class.java)
        val hostMarker = "linexa-host-clip-20261224"
        val guestMarker = "linexa-guest-clip-20261224"
        out(
            "desktop_clipboard_focus isForeground=${hostForegroundState.isForeground.value} " +
                "windowFocused=${hostForegroundState.isWindowFocused.value}"
        )
        runCatching { cm?.setPrimaryClip(ClipData.newPlainText("linexa-audit", hostMarker)) }
        val state = runCatching {
            supervisor.reconcileClipboard(
                workspaceId,
                enabled = true,
                aliases = FeatureSettings().selectedAliases
            )
        }.getOrElse { "Failed(${it.javaClass.simpleName}: ${it.message})" }
        out(
            "desktop_clipboard_reconcile state=${state::class.java.simpleName} " +
                "detail=<${oneLine(state.toString(), 220)}>"
        )
        val mirrorWritten = awaitCondition(10_000, 150) {
            mirrorFile.isFile && runCatching { mirrorFile.readText() }.getOrNull() == hostMarker
        }
        val paste = runCatching {
            binder.execCommand(workspaceId, "/usr/local/bin/linexa-clip-paste 2>/dev/null || true")
        }.getOrNull()
        val pasteOut = paste?.output?.trim().orEmpty()
        val h2gOk = mirrorWritten && pasteOut == hostMarker
        out(
            "desktop_clipboard_host_to_guest mirror_written=$mirrorWritten " +
                "guest_match=${pasteOut == hostMarker} guest_exit=${paste?.exitCode} " +
                "value_len=${pasteOut.length} result=${if (h2gOk) "PASS" else "FAIL"}"
        )

        val copy = runCatching {
            binder.execCommand(
                workspaceId,
                "printf %s '$guestMarker' | /usr/local/bin/linexa-clip-copy"
            )
        }.getOrNull()
        delay(300)
        runCatching { supervisor.drainOnce(workspaceId) }
        out(
            "desktop_clipboard_guest_focus isForeground=${hostForegroundState.isForeground.value} " +
                "windowFocused=${hostForegroundState.isWindowFocused.value}"
        )
        val hostReached = awaitCondition(4_000, 250) {
            val text = runCatching {
                cm?.primaryClip?.getItemAt(0)?.coerceToText(applicationContext)?.toString()
            }.getOrNull()
            text == guestMarker
        }
        val hostText = runCatching {
            cm?.primaryClip?.getItemAt(0)?.coerceToText(applicationContext)?.toString()
        }.getOrNull()
        val g2hOk = copy?.exitCode == 0 && hostReached && hostText == guestMarker
        out(
            "desktop_clipboard_guest_to_host copy_exit=${copy?.exitCode} " +
                "copy_error=<${oneLine(copy?.error.orEmpty(), 120)}> " +
                "host_match=${hostText == guestMarker} value_len=${hostText?.length ?: -1} " +
                "result=${if (g2hOk) "PASS" else "FAIL"}"
        )
    }

    private data class XWindowGeometry(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int
    )

    private fun parseXWindowGeometry(text: String): XWindowGeometry? {
        val x = Regex("""Absolute upper-left X:\s+(-?\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val y = Regex("""Absolute upper-left Y:\s+(-?\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val w = Regex("""Width:\s+(\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val h = Regex("""Height:\s+(\d+)""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return if (w > 0 && h > 0) XWindowGeometry(x, y, w, h) else null
    }

    private suspend fun validateDesktopInput(
        workspaceId: String,
        binder: RuntimeBinder,
        display: String,
        client: VncClient,
        frameWidth: Int,
        frameHeight: Int
    ) {
        val xevDaemon = "audit-xev"
        val xtermDaemon = "audit-xterm"
        val stdbuf = runCatching {
            binder.execCommand(workspaceId, "command -v stdbuf 2>/dev/null || true")
        }.getOrNull()?.output?.trim().orEmpty()
        val xevRunner = if (stdbuf.isNotBlank()) "stdbuf -oL -eL xev" else "xev"
        out("desktop_xev_tool stdbuf=<${oneLine(stdbuf, 80)}> runner=<$xevRunner>")
        runCatching { binder.stopDaemon(workspaceId, xevDaemon) }
        guestExec(binder, workspaceId, "xev_cleanup", "rm -f /tmp/linexa-xev.log")
        val xevCmd = """env DISPLAY=$display $xevRunner -geometry 300x200+40+40 > /tmp/linexa-xev.log 2>&1"""
        val xevStarted = runCatching {
            binder.startDaemon(workspaceId, xevDaemon, xevCmd)
        }.getOrDefault(false)
        delay(2_000)
        out(
            "desktop_xev started=$xevStarted alive=${binder.isDaemonAlive(workspaceId, xevDaemon)}"
        )
        var xevGeom: XWindowGeometry? = null
        repeat(4) {
            if (xevGeom == null) {
                val r = runCatching {
                    binder.execCommand(workspaceId, """env DISPLAY=$display xwininfo -name 'Event Tester' 2>&1""")
                }.getOrNull()
                xevGeom = parseXWindowGeometry(r?.output.orEmpty())
                if (xevGeom == null) delay(1_200)
            }
        }
        val g = xevGeom ?: XWindowGeometry(40, 40, 300, 200)
        val px = (g.x + g.width / 2).coerceIn(1, maxOf(1, frameWidth - 2))
        val py = (g.y + g.height / 2).coerceIn(1, maxOf(1, frameHeight - 2))
        out(
            "desktop_pointer_target source=${if (xevGeom != null) "xwininfo" else "fallback"} " +
                "rect=${g.x},${g.y},${g.width}x${g.height} click=$px,$py " +
                "xev_alive=${binder.isDaemonAlive(workspaceId, xevDaemon)}"
        )
        client.sendPointerEvent(px, py, 0)
        delay(150)
        client.sendPointerEvent(px, py, 1)
        delay(120)
        client.sendPointerEvent(px, py, 0)
        delay(1_500)
        val xevGrep = runCatching {
            binder.execCommand(workspaceId, "grep -m1 'ButtonPress' /tmp/linexa-xev.log 2>/dev/null || true")
        }.getOrNull()
        val buttonPress = xevGrep?.output.orEmpty().contains("ButtonPress")
        out(
            "desktop_pointer_result button_press=$buttonPress " +
                "line=<${oneLine(xevGrep?.output.orEmpty(), 200)}> " +
                "result=${if (buttonPress) "PASS" else "FAIL"}"
        )
        if (!buttonPress) {
            val xevLog = runCatching {
                binder.execCommand(workspaceId, "tail -8 /tmp/linexa-xev.log 2>/dev/null || true")
            }.getOrNull()
            out("desktop_pointer_debug log=<${oneLine(xevLog?.output.orEmpty(), 300)}>")
        }
        runCatching { binder.stopDaemon(workspaceId, xevDaemon) }
        out("desktop_xev_stopped alive=${binder.isDaemonAlive(workspaceId, xevDaemon)}")

        // xterm keyboard input proof
        runCatching { binder.stopDaemon(workspaceId, xtermDaemon) }
        guestExec(
            binder, workspaceId, "xterm_cleanup",
            "rm -f /tmp/linexa-vnc-input.txt /tmp/linexa-xterm.log"
        )
        val xtermCmd = """env DISPLAY=$display xterm -T LinexaAuditTerm -geometry 80x24+420+260 -e sh -c 'IFS= read -r line; printf "%s" "${'$'}line" > /tmp/linexa-vnc-input.txt; sleep 30' > /tmp/linexa-xterm.log 2>&1"""
        val xtermStarted = runCatching {
            binder.startDaemon(workspaceId, xtermDaemon, xtermCmd)
        }.getOrDefault(false)
        delay(2_500)
        out(
            "desktop_xterm started=$xtermStarted alive=${binder.isDaemonAlive(workspaceId, xtermDaemon)}"
        )
        var xtermGeom: XWindowGeometry? = null
        repeat(4) {
            if (xtermGeom == null) {
                val r = runCatching {
                    binder.execCommand(
                        workspaceId,
                        """env DISPLAY=$display xwininfo -name 'LinexaAuditTerm' 2>&1"""
                    )
                }.getOrNull()
                xtermGeom = parseXWindowGeometry(r?.output.orEmpty())
                if (xtermGeom == null) delay(1_200)
            }
        }
        val tg = xtermGeom ?: XWindowGeometry(420, 260, 520, 380)
        val tx = (tg.x + tg.width / 2).coerceIn(1, maxOf(1, frameWidth - 2))
        val ty = (tg.y + tg.height / 2).coerceIn(1, maxOf(1, frameHeight - 2))
        out(
            "desktop_keyboard_target source=${if (xtermGeom != null) "xwininfo" else "fallback"} " +
                "rect=${tg.x},${tg.y},${tg.width}x${tg.height} click=$tx,$ty " +
                "xterm_alive=${binder.isDaemonAlive(workspaceId, xtermDaemon)}"
        )
        client.sendPointerEvent(tx, ty, 0)
        delay(150)
        client.sendPointerEvent(tx, ty, 1)
        delay(120)
        client.sendPointerEvent(tx, ty, 0)
        delay(400)
        val text = "linexa24"
        text.forEach { ch ->
            client.sendKeysymPress(ch.code)
            delay(90)
        }
        client.sendKeysymPress(0xFF0D) // Return
        var inputActual = ""
        val inputOk = awaitCondition(10_000, 800) {
            val r = runCatching {
                binder.execCommand(
                    workspaceId,
                    "cat /tmp/linexa-vnc-input.txt 2>/dev/null || true"
                )
            }.getOrNull()
            inputActual = r?.output?.trim().orEmpty()
            inputActual == text
        }
        out(
            "desktop_keyboard_result expected=$text actual=<${oneLine(inputActual, 80)}> " +
                "result=${if (inputOk) "PASS" else "FAIL"}"
        )
        // A visible xterm window proves the VNC framebuffer paints even when a
        // guest desktop session leaves the root background black.
        var xtermFrame = client.frame.value
        if (xtermFrame == null || !frameLooksPainted(xtermFrame)) {
            val painted = withTimeoutOrNull(10_000) {
                client.frame.filterNotNull().first { frameLooksPainted(it) }
            }
            if (painted != null) xtermFrame = painted
        }
        if (xtermFrame != null) {
            val xev = saveFrameEvidence("desktop_frame_xterm", xtermFrame)
            out(
                "desktop_frame_xterm generation=${xtermFrame.generation} " +
                    "distinct_sampled=${xev.distinctSampled} non_black_sampled=${xev.nonBlackSampled}/${xev.sampled} " +
                    "file=${xev.file} result=${if (xev.nonBlackSampled > 0 && xev.distinctSampled > 1) "PASS" else "FAIL"}"
            )
        } else {
            out("desktop_frame_xterm result=FAIL reason=no_frame")
        }
        guestExec(
            binder, workspaceId, "xterm_log",
            "tail -5 /tmp/linexa-xterm.log 2>/dev/null || true"
        )
        runCatching { binder.stopDaemon(workspaceId, xtermDaemon) }
        out("desktop_xterm_stopped alive=${binder.isDaemonAlive(workspaceId, xtermDaemon)}")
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
