package com.fem.linexa.wpl

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import com.fem.linexa.MainActivity
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.runtime.TerminalState
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeService
import com.fem.linexa.service.runtime.pty.PtySession
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * REAL-DEVICE validation of the workspace/terminal process lifecycle.
 *
 * Everything here runs against the real app process, the real
 * [RuntimeService], real PRoot hosts and real guest processes on a real
 * device. Nothing is faked: no `FakeProot`, no fake `/proc`, no JVM
 * substitute. That is the whole point — was verified on the JVM, and
 * this suite exists to find what only a device can show.
 *
 * ## How scenarios are driven
 *
 * The suite uses exactly the surfaces the UI uses:
 * `RuntimeService.startIntent/stopIntent` → the service's shared lifecycle
 * path, and [RuntimeBinder.openTerminal]/[closeTerminal] → the same manager
 * the terminal screen calls. Commands are typed into the real pty.
 *
 * ## How ownership is observed
 *
 * From the host side (`/proc`), not from the guest's `ps`. A process is
 * "owned by a workspace" when it runs under the app's UID **and**
 *   - its `cmdline` names the rootfs as a path (PRoot host: `-r <rootfs>`), or
 *   - an ancestor within 12 hops is owned for that reason.
 *
 * `/proc/<pid>/exe` is deliberately NOT an ownership signal: measured on this
 * device, every PRoot tracee's `exe` resolves to the app's
 * `lib__bin__loader__.so`, never to a rootfs path (see `s01` evidence). Using
 * `exe` therefore cannot identify guest processes; `cmdline` and ancestry can.
 *
 * Zombies (`state == 'Z'`) are reported separately from actively executing
 * processes, exactly as the task requires. `TracerPid` is recorded for every
 * owned row because PRoot is a ptrace supervisor: a non-zero tracer means the
 * process is still under a PRoot host.
 *
 * ## Evidence
 *
 * Every step writes a host-side snapshot to
 * `files/wpl02/<test>.<step>.txt` (internal storage, pulled with
 * `adb exec-out run-as com.fem.linexa cat`) and a line to `wpl02/all.log`.
 * The files contain pids, ppids, states, tracer pids, thread/FD/RSS counts,
 * cmdlines and exe paths; the report quotes them. An independent shell-UID
 * sampler records the same app-UID `/proc` view every second from outside the
 * app, so the evidence does not depend on the app's own accounting.
 *
 * ## Provisioning
 *
 * Workspaces are passed as instrumentation arguments and default to the
 * workspaces that exist on the validation device:
 *
 *   -e wpl.a <alpine workspace id>   (scenarios 1–5, 8, 9, 10)
 *   -e wpl.b <second alpine id>      (multi-workspace isolation)
 *   -e wpl.c <debian/ubuntu id>      (offline package operation)
 *
 * The suite skips (with a named assumption) rather than fabricating a
 * workspace when an id/rootfs is absent.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class WorkspaceLifecycleDeviceTest {

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val testName = TestName()

    private var binder: RuntimeBinder? = null
    private var connection: ServiceConnection? = null
    private var currentTest: String = "unknown"

    private val wsA: String by lazy { wsArg("wpl.a", "3ce56d16-d91b-4e39-819c-4bad264a8b8b") }
    private val wsB: String by lazy { wsArg("wpl.b", "358d49f7-c7eb-454c-b97b-351eda1de574") }
    private val wsC: String by lazy { wsArg("wpl.c", "cf4076a9-8be6-45a6-9b6c-7e59f95fbef5") }

    // ── fixtures ────────────────────────────────────────────────────────────

    @Before
    fun setUp() {
        currentTest = testName.methodName
        ensureForeground()
        bindRuntime()
        log("begin device=${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} abi=${Build.SUPPORTED_ABIS.firstOrNull()}")
        log("app=${versionName()} pid=${android.os.Process.myPid()} uid=${android.os.Process.myUid()}")
        writeDeviceFileOnce()
    }

    @After
    fun tearDown() {
        runBlocking {
            runCatching { tryStop(wsA) }
            runCatching { tryStop(wsB) }
            runCatching { tryStop(wsC) }
            delay(500)
        }
        unbindRuntime()
        log("end")
    }

    // ── 1. empty terminal ───────────────────────────────────────────────────

    @Test
    fun s01_emptyTerminalCloseLeavesNoProcess(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        record("01-baseline", snapshot("baseline", rootfs))

        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        val opened = awaitOwned(rootfs, 20_000, "after-open") { rows -> rows.any { it.active } }
        record("02-open", snapshot("after open terminal=$terminalId", rootfs))
        assertTrue("open must create at least one owned process", opened.any { it.active })

        binder!!.closeTerminal(wsA, terminalId)
        val after = awaitOwned(rootfs, 25_000, "after-close") { rows -> rows.none { it.active } }
        record("03-closed", snapshot("after close", rootfs))
        assertEquals(
            "Terminal Close must leave zero active owned processes; leftovers=" +
                after.filter { it.active }.joinToString { "${it.pid}:${it.cmdline}" },
            0,
            after.count { it.active }
        )
        assertTrue(
            "closing the last terminal must not stop the workspace",
            binder!!.getState(wsA) is RuntimeState.Running
        )

        val stopMs = stopWorkspace(wsA)
        record("04-stopped", snapshot("after workspace stop (${stopMs}ms)", rootfs))
    }

    // ── 2. foreground command ───────────────────────────────────────────────

    @Test
    fun s02_foregroundCommandCloseKillsItsTree(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)

        type(wsA, terminalId, "sleep 300")
        val running = awaitOwned(rootfs, 20_000, "foreground-sleep") { rows ->
            rows.any { it.cmdline.contains("sleep 300") }
        }
        record("01-running", snapshot("foreground sleep running", rootfs))
        assertTrue(
            "the foreground command must be visible host-side; owned=" +
                running.joinToString { "${it.pid}:${it.cmdline}" },
            running.any { it.cmdline.contains("sleep 300") }
        )

        binder!!.closeTerminal(wsA, terminalId)
        val after = awaitOwned(rootfs, 25_000, "after-close") { rows ->
            rows.none { it.active && it.cmdline.contains("sleep 300") }
        }
        record("02-closed", snapshot("after close", rootfs))
        assertEquals(
            "closing the terminal must kill the foreground command",
            0,
            after.count { it.active && it.cmdline.contains("sleep 300") }
        )

        stopWorkspace(wsA)
    }

    // ── 3. background processes ─────────────────────────────────────────────

    @Test
    fun s03_backgroundJobCloseKillsIt(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)

        // Default policy: feature.terminal.persistence is NOT set on this
        // workspace, so closing the terminal must end the whole session,
        // background jobs included.
        type(wsA, terminalId, "sleep 300 &")
        awaitOwned(rootfs, 20_000, "background-sleep") { rows ->
            rows.any { it.cmdline.contains("sleep 300") }
        }
        record("01-running", snapshot("background sleep running", rootfs))

        binder!!.closeTerminal(wsA, terminalId)
        val after = awaitOwned(rootfs, 30_000, "after-close") { rows -> rows.none { it.active } }
        record("02-closed", snapshot("after close", rootfs))
        assertEquals(
            "closing the terminal must kill background jobs of that session; leftovers=" +
                after.filter { it.active }.joinToString { "${it.pid}:${it.ppid}:${it.cmdline}" },
            0,
            after.count { it.active }
        )

        stopWorkspace(wsA)
    }

    // ── 4. one of several terminals ─────────────────────────────────────────

    @Test
    fun s04_closingOneTerminalKeepsSiblingsAlive(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val first = openTerminal(wsA)
        val second = openTerminal(wsA)
        assertTrue("two terminals must get distinct ids: $first / $second", first != second)

        type(wsA, second, "sleep 300")
        awaitOwned(rootfs, 20_000, "second-terminal-sleep") { rows ->
            rows.any { it.cmdline.contains("sleep 300") }
        }
        record("01-both", snapshot("both terminals before close", rootfs))

        binder!!.closeTerminal(wsA, second)
        val after = awaitOwned(rootfs, 25_000, "after-closing-second") { rows ->
            rows.none { it.active && it.cmdline.contains("sleep 300") }
        }
        record("02-second-closed", snapshot("second terminal closed", rootfs))

        assertEquals(
            "the closed terminal's command must be gone",
            0,
            after.count { it.active && it.cmdline.contains("sleep 300") }
        )
        val firstPty = binder!!.getPtySession(wsA, first)
        assertNotNull("the sibling terminal must still have its pty", firstPty)
        assertTrue("the sibling pty must still be alive", firstPty!!.isAlive)
        assertTrue(
            "the sibling terminal's own tree must still be present",
            after.any { it.active && !it.cmdline.contains("sleep 300") }
        )

        binder!!.closeTerminal(wsA, first)
        awaitOwned(rootfs, 25_000, "after-both-closed") { rows -> rows.none { it.active } }
        stopWorkspace(wsA)
    }

    // ── 5. workspace stop with child processes ──────────────────────────────

    @Test
    fun s05_workspaceStopKillsChildProcesses(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)

        type(wsA, terminalId, "sh -c 'sleep 310 & sleep 311 & wait'")
        awaitOwned(rootfs, 20_000, "children") { rows ->
            rows.count { it.cmdline.contains("sleep 31") } >= 2
        }
        record("01-children", snapshot("two children running", rootfs))

        val stopMs = stopWorkspace(wsA)
        val after = awaitOwned(rootfs, 30_000, "after-stop") { rows -> rows.none { it.active } }
        record("02-stopped", snapshot("after stop (${stopMs}ms)", rootfs))
        assertEquals(
            "Stop must kill every child of the workspace; leftovers=" +
                after.filter { it.active }.joinToString { "${it.pid}:${it.ppid}:${it.cmdline}" },
            0,
            after.count { it.active }
        )
        log("stop duration with children: ${stopMs}ms")
    }

    // ── 6. package operation + stop ─────────────────────────────────────────

    @Test
    fun s06_stopDuringPackageOperation(): Unit = runBlocking {
        val rootfs = rootfsOf(wsC)
        assumeWorkspace(wsC)
        startWorkspace(wsC)
        val terminalId = openTerminal(wsC)
        record("01-start", snapshot("ubuntu workspace started", rootfs))

        // Driven through the TERMINAL, deliberately not through
        // execCommandStreaming: the streaming surface runs a coordinator
        // `dpkg --configure -a` pre-step, and a stop during that pre-step is
        // not "stop during a package operation" — it is a stop during
        // maintenance. The terminal path executes exactly the command below.
        //
        // Offline on purpose: the validation device has no network. These debs
        // are cached inside the rootfs (157 files, including gcc-11, g++-11,
        // cpp-11 and build-essential), so this is a REAL apt/dpkg operation —
        // dpkg lock, file unpacking, maintainer scripts — not a sleep.
        //
        // The test waits for the pty transcript to prove unpacking STARTED
        // before it stops the workspace. A stop that lands before dpkg wrote
        // anything would prove nothing about interrupting a package operation.
        type(wsC, terminalId, "export DEBIAN_FRONTEND=noninteractive LC_ALL=C")
        delay(500)
        type(
            wsC,
            terminalId,
            "apt-get install --reinstall -y --no-download gcc-11 g++-11 cpp-11 build-essential"
        )
        val pty = requireNotNull(binder!!.getPtySession(wsC, terminalId)) {
            "no pty for $wsC/$terminalId"
        }
        val transcript = awaitOutput(pty, 180_000) { out ->
            out.contains("Unpacking") || out.contains("Setting up")
        }
        record(
            "02-during",
            snapshot("during package operation", rootfs) +
                "\n--- pty transcript tail ---\n" + transcript.takeLast(4_000) + "\n"
        )
        val during = ownedBy(procRows(), rootfs)
        log(
            "package op host-side: " +
                during.filter { it.active }.joinToString { "${it.pid}:${it.cmdline.take(100)}" }
        )
        assumeTrue(
            "apt never reached an unpack/setup phase on this image; transcript tail=" +
                transcript.takeLast(800),
            transcript.contains("Unpacking") || transcript.contains("Setting up")
        )
        assertTrue(
            "the package operation must be visible host-side before stopping; owned=" +
                during.joinToString { "${it.pid}:${it.cmdline}" },
            during.any { it.active && (it.cmdline.contains("dpkg") || it.cmdline.contains("apt-get")) }
        )

        val stopMs = stopWorkspace(wsC)
        val after = awaitOwned(rootfs, 30_000, "after-stop") { rows -> rows.none { it.active } }
        record("03-stopped", snapshot("after stop during package operation (${stopMs}ms)", rootfs))
        assertEquals(
            "Stop must kill the whole apt/dpkg tree; leftovers=" +
                after.filter { it.active }.joinToString { "${it.pid}:${it.ppid}:${it.cmdline}" },
            0,
            after.count { it.active }
        )
        log("package operation stop duration: ${stopMs}ms")
    }

    // ── 7. second workspace start (single-active gate) ─────────────────────

    @Test
    fun s07_startingSecondWorkspaceStopsTheFirst(): Unit = runBlocking {
        val rootfsA = rootfsOf(wsA)
        val rootfsB = rootfsOf(wsB)
        assumeWorkspace(wsA)
        assumeWorkspace(wsB)
        startWorkspace(wsA)
        val termA = openTerminal(wsA)
        type(wsA, termA, "sleep 301")
        awaitOwned(rootfsA, 20_000, "A-sleep") { rows -> rows.any { it.cmdline.contains("sleep 301") } }
        record("01-A-running", snapshot("A running before B starts", rootfsA))
        assertTrue(
            "A must be Running before B is started",
            binder!!.getState(wsA) is RuntimeState.Running
        )

        // Product behavior, verified in RuntimeLifecycleManager.requestStart and
        // on device: Linexa's runtime is SINGLE-ACTIVE. Starting B first calls
        // stopWorkspaceLocked(active) and only then starts B
        // ("gate: stopping active <A> before starting <B>"). So this scenario
        // asserts the documented gate plus isolation — NOT concurrent runtimes:
        //   1. A reaches Stopped and loses every process (the gate ran),
        //   2. B reaches Running and keeps its own process,
        //   3. A's teardown does not kill B's process (workspace isolation).
        startWorkspace(wsB)
        val aState = awaitState(wsA, 30_000) { it is RuntimeState.Stopped }
        val termB = openTerminal(wsB)
        type(wsB, termB, "sleep 302")
        awaitOwned(rootfsB, 20_000, "B-sleep") { rows -> rows.any { it.cmdline.contains("sleep 302") } }
        record(
            "02-B-started",
            snapshot("B after starting it (A auto-stopped)", rootfsB) +
                snapshot("A after B start", rootfsA)
        )

        val stateA = binder!!.getState(wsA)
        val stateB = binder!!.getState(wsB)
        log("states after single-active switch: A=$stateA B=$stateB")

        assertTrue("starting B must stop A (single-active gate); A=$stateA", aState is RuntimeState.Stopped)
        assertTrue("B must be Running", stateB is RuntimeState.Running)
        val leftoversA = ownedBy(procRows(), rootfsA)
        assertTrue(
            "A's teardown must leave no active owned process; leftovers=" +
                leftoversA.filter { it.active }.joinToString { "${it.pid}:${it.cmdline}" },
            leftoversA.none { it.active }
        )
        // Host-wide, not only rootfs-attributed: the unique A marker must be
        // gone. This catches a tracee whose PRoot host died but which survived.
        assertTrue(
            "A's command must be gone from the app's whole process table",
            procRows().none { it.cmdline.contains("sleep 301") }
        )

        val bPty = binder!!.getPtySession(wsB, termB)
        assertNotNull("B's terminal must exist after A's teardown", bPty)
        assertTrue("B's pty must be alive", bPty!!.isAlive)
        val ownedB = ownedBy(procRows(), rootfsB)
        assertTrue(
            "B's own command must still be running",
            ownedB.any { it.active && it.cmdline.contains("sleep 302") }
        )
        assertTrue(
            "A's stop must not kill B's processes",
            ownedB.none { it.cmdline.contains("sleep 301") }
        )

        val stopMs = stopWorkspace(wsB)
        val afterB = awaitOwned(rootfsB, 30_000, "B-stopped") { rows -> rows.none { it.active } }
        record("03-B-stopped", snapshot("B after stop (${stopMs}ms)", rootfsB))
        assertEquals("B's stop must leave no active process", 0, afterB.count { it.active })
        log("B stop duration after single-active switch: ${stopMs}ms")
    }

    // ── 8. idle resources ───────────────────────────────────────────────────

    @Test
    fun s08_idleTerminalResources(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        delay(5_000) // let the shell settle after its prompt

        val idle0 = sample(rootfs)
        delay(30_000)
        val idle1 = sample(rootfs)
        val idle = Metrics(idle0, idle1)
        record("01-idle", idle.format("idle 30s"))
        log("idle: cpu=${"%.2f".format(idle.cpuPercent)}% threads=${idle1.threads} fds=${idle1.fds} rssKb=${idle1.rssKb} procs=${idle1.ownedActive}")

        type(wsA, terminalId, "yes > /dev/null")
        awaitOwned(rootfs, 20_000, "yes-running") { rows -> rows.any { it.cmdline.contains("yes") } }
        delay(2_000)
        val busy0 = sample(rootfs)
        delay(10_000)
        val busy1 = sample(rootfs)
        val busy = Metrics(busy0, busy1)
        record("02-busy", busy.format("active 10s"))
        log("active: cpu=${"%.2f".format(busy.cpuPercent)}% threads=${busy1.threads} fds=${busy1.fds} rssKb=${busy1.rssKb} procs=${busy1.ownedActive}")

        type(wsA, terminalId, "\u0003")
        delay(1_000)
        binder!!.closeTerminal(wsA, terminalId)
        awaitOwned(rootfs, 25_000, "after-close") { rows -> rows.none { it.active } }
        stopWorkspace(wsA)

        assertTrue(
            "an idle terminal must not burn CPU (measured ${"%.2f".format(idle.cpuPercent)}% of one core)",
            idle.cpuPercent < 10.0
        )
        assertTrue(
            "a busy terminal must show real CPU usage (measured ${"%.2f".format(busy.cpuPercent)}%)",
            busy.cpuPercent > 20.0
        )
        // App-wide thread/fd counts include Compose, OkHttp and the test
        // runner, so an absolute cap is not a product property and differs per
        // build. What must hold is STABILITY across the idle window: an idle
        // PTY may not spawn threads or leak FDs. (Measured 2026-12-07:
        // 63 -> 62 threads, 240 -> 240 fds over 30 s at 0.00 % CPU.)
        assertTrue(
            "an idle terminal must not grow the app's thread count " +
                "(${idle0.threads} -> ${idle1.threads})",
            idle1.threads <= idle0.threads + 2
        )
        assertTrue(
            "an idle terminal must not leak file descriptors (${idle0.fds} -> ${idle1.fds})",
            idle1.fds <= idle0.fds + 4
        )
        assertEquals(
            "the idle terminal's own process tree must stay stable",
            idle0.ownedActive,
            idle1.ownedActive
        )
    }

    // ── 9. stop is bounded + idempotent ─────────────────────────────────────

    @Test
    fun s09_stopIsBoundedAndIdempotent(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        type(wsA, terminalId, "sleep 314")
        awaitOwned(rootfs, 20_000, "sleep") { rows -> rows.any { it.cmdline.contains("sleep 314") } }

        val first = stopWorkspace(wsA)
        val afterFirst = awaitOwned(rootfs, 30_000, "after-first") { rows -> rows.none { it.active } }
        record("01-first", snapshot("first stop (${first}ms)", rootfs))

        // A second stop must be a fast no-op, not a second teardown attempt
        // that re-enters every phase.
        val secondStart = SystemClock.elapsedRealtime()
        bindRuntime()
        context.startService(RuntimeService.stopIntent(context, wsA))
        val secondState = awaitState(wsA, 30_000) { it is RuntimeState.Stopped }
        val second = SystemClock.elapsedRealtime() - secondStart
        record("02-second", "second stop: state=$secondState durationMs=$second\n")
        log("stop durations: first=${first}ms second=${second}ms")

        assertEquals("first stop must leave no active process", 0, afterFirst.count { it.active })
        assertTrue("a repeated stop must not take a full teardown (${second}ms)", second < 15_000)
        assertTrue("a repeated stop must be a no-op damage-wise", binder!!.getState(wsA) is RuntimeState.Stopped)
    }

    // ── 10. residual risk probe: detached process with a non-marker cmdline ─

    /**
     * True for the exact detached-probe identity (`sleep 313`, optionally
     * `/bin/sleep 313`) and nothing else. The typed command text itself also
     * contains "sleep 313", so a substring match is NOT safe: it would match
     * the PRoot host's giant cmdline and the shell that wrote the script.
     * A short argv whose last token is exactly `313` and which names `sleep`
     * can only be the probe process (or a host `sleep` we did not start).
     */
    private fun isProbeSleep(cmdline: String): Boolean {
        val tokens = cmdline.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size !in 1..4) return false
        if (tokens.last() != "313") return false
        return tokens.any { it == "sleep" || it.endsWith("/sleep") }
    }

    @Test
    fun s10_detachedProcessRiskProbe(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)

        // A guest process that (a) leaves the terminal's session via setsid and
        // (b) does not carry the rootfs path in its cmdline. This is exactly the
        // residual risk documented: the /proc sweep matches
        // cmdlines, so a reparented guest process is invisible to it.
        //
        // The launcher script backgrounds the sleep and exits immediately, so
        // the sleep is reparented away from the pty's process tree — the honest
        // worst case (a `setsid` child that the shell still parents would be
        // captured by the descendant snapshot and prove nothing).
        //
        // Detected by EXACT cmdline, not by ownership: measured on this device,
        // a PRoot tracee's `exe` is the loader and its cmdline carries no
        // rootfs, so no ownership predicate can see it. The probe is found, its
        // pid+startTicks identity is recorded, the workspace is stopped, and
        // then the SAME pid is re-read. Survivors are reported as a finding and
        // removed by identity (never by name); they do not fail this probe,
        // because documented the limitation and must not change
        // teardown behavior.
        type(
            wsA,
            terminalId,
            "printf '#!/bin/sh\\nsleep 313 >/dev/null 2>&1 &\\n' > /tmp/wpl02detached && " +
                "chmod +x /tmp/wpl02detached && setsid /tmp/wpl02detached"
        )
        val deadline = SystemClock.elapsedRealtime() + 25_000
        var probe: ProcRow? = null
        var lastRows: List<ProcRow> = emptyList()
        while (SystemClock.elapsedRealtime() < deadline && probe == null) {
            lastRows = procRows()
            probe = lastRows.firstOrNull { isProbeSleep(it.cmdline) }
            if (probe == null) delay(500)
        }
        record(
            "01-before",
            snapshot("detached probe running", rootfs) +
                "\n--- exact-cmdline probe scan (app UID) ---\n" +
                lastRows.filter { it.cmdline.contains("313") }.joinToString("\n") {
                    "pid=${it.pid} ppid=${it.ppid} state=${it.state} tracer=${it.tracerPid} " +
                        "cmd=${it.cmdline} exe=${it.exe}"
                } + "\n"
        )
        assumeTrue(
            "the detached `sleep 313` probe never appeared host-side; app-UID rows mentioning 313=" +
                lastRows.filter { it.cmdline.contains("313") }
                    .joinToString { "${it.pid}:${it.cmdline.take(120)}" },
            probe != null
        )
        val probeRow = requireNotNull(probe)
        val pid = probeRow.pid
        val startTicks = probeRow.startTicks
        delay(3_000) // let it reparent / leave the pty tree
        val detached = procRows().firstOrNull { it.pid == pid && it.startTicks == startTicks }
        record(
            "01b-detached",
            "detached probe pid=$pid startTicks=$startTicks " +
                "ppidNow=${detached?.ppid} state=${detached?.state} tracer=${detached?.tracerPid} " +
                "cmd=${detached?.cmdline} exe=${detached?.exe} " +
                "(ppid != the app pid means it left the pty's own tree)\n"
        )

        val stopMs = stopWorkspace(wsA)
        val afterStop = awaitOwned(rootfs, 30_000, "proot-hosts-gone") { rows -> rows.none { it.active } }
        delay(2_000)
        val now = procRows()
        val sameIdentity = now.firstOrNull { it.pid == pid && it.startTicks == startTicks }
        val survivor = sameIdentity?.takeIf { isProbeSleep(it.cmdline) && it.state != 'Z' }
        val otherProbes = now.filter { it.pid != pid && isProbeSleep(it.cmdline) }
        record(
            "02-after",
            snapshot("after stop (${stopMs}ms)", rootfs) +
                "\n--- recorded pid re-check ---\n" +
                "pid=$pid startTicks=$startTicks present=${sameIdentity != null} " +
                "state=${sameIdentity?.state} ppid=${sameIdentity?.ppid} tracer=${sameIdentity?.tracerPid} " +
                "cmd=${sameIdentity?.cmdline} exe=${sameIdentity?.exe} active=${sameIdentity?.active}\n" +
                "\n--- other exact-cmdline probe matches ---\n" +
                otherProbes.joinToString("\n") { "pid=${it.pid} state=${it.state} cmd=${it.cmdline}" } + "\n"
        )
        log(
            "detached probe after stop: recordedPidPresent=${sameIdentity != null} " +
                "survivor=${survivor?.pid} state=${sameIdentity?.state} " +
                "ownedAfter=${afterStop.count { it.active }}"
        )

        assertTrue(
            "the workspace stop must leave no active PRoot host/owned process",
            afterStop.none { it.active }
        )

        if (survivor != null) {
            log(
                "FINDING (documented residual risk): detached `sleep 313` survived stop " +
                    "(pid=${survivor.pid} ppid=${survivor.ppid} state=${survivor.state} " +
                    "tracer=${survivor.tracerPid} exe=${survivor.exe})"
            )

            record(
                "03-survivors",
                "detached survivor after stop (WPL-01 §6.3 risk CONFIRMED on device):\n" +
                    "pid=${survivor.pid} ppid=${survivor.ppid} state=${survivor.state} " +
                    "tracer=${survivor.tracerPid} startTicks=${survivor.startTicks} " +
                    "cmd=${survivor.cmdline} exe=${survivor.exe}\n"
            )
            // Identity-guarded cleanup: re-read the same pid and require the
            // same startTicks + cmdline before signalling, so a recycled PID can
            // never be killed.
            val verify = procRows().firstOrNull {
                it.pid == survivor.pid && it.startTicks == survivor.startTicks &&
                    isProbeSleep(it.cmdline) && it.state != 'Z'
            }
            if (verify != null) {
                android.os.Process.killProcess(survivor.pid)
                delay(1_000)
            }
            record("04-cleanup", snapshot("after identity-guarded test cleanup", rootfs))
            assertTrue(
                "the recorded survivor must be gone after identity-guarded cleanup",
                procRows().none {
                    it.pid == survivor.pid && it.startTicks == survivor.startTicks &&
                        isProbeSleep(it.cmdline) && it.state != 'Z'
                }
            )
        } else {
            log("PASS: no detached `sleep 313` survived the workspace stop")
        }

        // Sweep any duplicate probe the same identity rule can prove is ours.
        for (p in procRows().filter { isProbeSleep(it.cmdline) && it.state != 'Z' }) {
            val verify = procRows().firstOrNull { it.pid == p.pid && it.startTicks == p.startTicks }
            if (verify != null && isProbeSleep(verify.cmdline)) {
                android.os.Process.killProcess(p.pid)
            }
        }
    }

    // ── 11.: ten-minute idle terminal ────────────────────────────────

    /**
     * 's missing measurement: an empty terminal held idle for ten
     * minutes, sampled every 30 s, then the workspace held Running with no
     * terminal for five minutes. Both windows must show no busy loop and no
     * monotonic growth of threads/FDs/owned processes.
     *
     * CPU is reported twice: `appCpuPercent` is the app process's own
     * utime+stime (the service, ticker and test runner), while `cpuPercent`
     * is the guest tree's CPU (PRoot host + shell). The previous 30 s run only
     * reported the tree, which is zero for a workspace without terminals.
     *
     * `s13` attributes the app CPU while a terminal is open: ~2.8% in
     * `DefaultDispatch` and ~0.4% in `DefaultExecutor`, 0.00% on main and
     * RenderThread. That is the designed 2 s session/process poll
     * (`ProcessPolling.INTERVAL_MS`), not a terminal repaint or a busy loop.
     * The bound below therefore separates "no busy loop" (a runaway loop pegs
     * a core) from the measured cost of live process monitoring; the exact
     * cost is reported, not hidden.
     */
    @Test
    fun s11_tenMinuteIdleTerminal(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        delay(5_000) // prompt settle

        val idle0 = sample(rootfs)
        requireForeground("idle-start")
        val idleSeries = StringBuilder()
        idleSeries.appendLine("step seconds appThreads appFds ownedActive rssKb appTicks treeTicks")
        var maxThreads = idle0.threads
        var maxFds = idle0.fds
        var maxOwned = idle0.ownedActive
        var maxRss = idle0.rssKb
        repeat(20) { i ->
            delay(30_000)
            requireForeground("idle-step-${i + 1}")
            val s = sample(rootfs)
            maxThreads = maxOf(maxThreads, s.threads)
            maxFds = maxOf(maxFds, s.fds)
            maxOwned = maxOf(maxOwned, s.ownedActive)
            maxRss = maxOf(maxRss, s.rssKb)
            idleSeries.appendLine(
                "${i + 1} ${(i + 1) * 30} ${s.threads} ${s.fds} ${s.ownedActive} " +
                    "${s.rssKb} ${s.appTicks} ${s.treeTicks}"
            )
        }
        val idle1 = sample(rootfs)
        val idle = Metrics(idle0, idle1)
        record(
            "01-idle-10m",
            idle.format("idle 10m") +
                "appCpuPercent=${"%.2f".format(idle.appCpuPercent)}\n" +
                "maxThreads=$maxThreads maxFds=$maxFds maxOwnedActive=$maxOwned maxRssKb=$maxRss\n" +
                idleSeries
        )
        log(
            "idle 10m: appCpu=${"%.2f".format(idle.appCpuPercent)}% " +
                "treeCpu=${"%.2f".format(idle.cpuPercent)}% " +
                "threads=${idle0.threads}->${idle1.threads} fds=${idle0.fds}->${idle1.fds} " +
                "owned=${idle0.ownedActive}->${idle1.ownedActive} " +
                "rss=${idle0.rssKb}->${idle1.rssKb} " +
                "maxThreads=$maxThreads maxFds=$maxFds maxOwned=$maxOwned"
        )

        assertTrue(
            "an idle terminal must not busy-loop the app (measured " +
                "${"%.2f".format(idle.appCpuPercent)}% over ${"%.0f".format(idle.seconds)}s; " +
                "the designed 2 s poll measured 3.3-3.7%, s13 attributes it)",
            idle.appCpuPercent < 10.0
        )
        assertTrue(
            "an idle terminal's guest tree must not burn CPU (measured " +
                "${"%.2f".format(idle.cpuPercent)}%)",
            idle.cpuPercent < 1.0
        )
        assertTrue(
            "an idle terminal must not grow app threads over 10 min " +
                "(${idle0.threads} -> $maxThreads)",
            maxThreads <= idle0.threads + 2
        )
        assertTrue(
            "an idle terminal must not leak FDs over 10 min (${idle0.fds} -> $maxFds)",
            maxFds <= idle0.fds + 4
        )
        assertEquals(
            "the idle terminal's owned tree must stay stable",
            idle0.ownedActive,
            maxOwned
        )

        // Close the only terminal; the workspace itself stays Running.
        type(wsA, terminalId, "\u0003")
        delay(1_000)
        binder!!.closeTerminal(wsA, terminalId)
        val afterClose = awaitOwned(rootfs, 25_000, "after-close") { rows -> rows.none { it.active } }
        assertEquals(
            "closing the last terminal must kill its whole tree",
            0,
            afterClose.count { it.active }
        )
        delay(2_000)

        val none0 = sample(rootfs)
        requireForeground("no-terminal-start")
        val noneSeries = StringBuilder()
        noneSeries.appendLine("step seconds appThreads appFds ownedActive rssKb appTicks treeTicks")
        var noneMaxThreads = none0.threads
        var noneMaxFds = none0.fds
        var noneMaxOwned = none0.ownedActive
        repeat(10) { i ->
            delay(30_000)
            requireForeground("no-terminal-step-${i + 1}")
            val s = sample(rootfs)
            noneMaxThreads = maxOf(noneMaxThreads, s.threads)
            noneMaxFds = maxOf(noneMaxFds, s.fds)
            noneMaxOwned = maxOf(noneMaxOwned, s.ownedActive)
            noneSeries.appendLine(
                "${i + 1} ${(i + 1) * 30} ${s.threads} ${s.fds} ${s.ownedActive} " +
                    "${s.rssKb} ${s.appTicks} ${s.treeTicks}"
            )
        }
        val none1 = sample(rootfs)
        val none = Metrics(none0, none1)
        record(
            "02-no-terminal-5m",
            none.format("workspace running without terminal 5m") +
                "appCpuPercent=${"%.2f".format(none.appCpuPercent)}\n" +
                "maxThreads=$noneMaxThreads maxFds=$noneMaxFds maxOwnedActive=$noneMaxOwned\n" +
                noneSeries
        )
        log(
            "no-terminal 5m: appCpu=${"%.2f".format(none.appCpuPercent)}% " +
                "threads=${none0.threads}->${none1.threads} fds=${none0.fds}->${none1.fds} " +
                "owned=${none0.ownedActive}->${none1.ownedActive} " +
                "maxOwned=$noneMaxOwned"
        )

        assertEquals("a running workspace without terminals must own zero processes", 0, none0.ownedActive)
        assertEquals("no guest process may appear during the no-terminal window", 0, noneMaxOwned)
        assertTrue(
            "a running workspace without terminals must not busy-loop the app (measured " +
                "${"%.2f".format(none.appCpuPercent)}%; the foreground 2 s poll is the " +
                "same cost measured with a terminal open)",
            none.appCpuPercent < 10.0
        )
        assertTrue(
            "closing the last terminal must not raise app CPU (idle-terminal " +
                "${"%.2f".format(idle.appCpuPercent)}%, no-terminal " +
                "${"%.2f".format(none.appCpuPercent)}%)",
            none.appCpuPercent <= idle.appCpuPercent + 2.0
        )
        assertTrue(
            "a running workspace without terminals must not grow app threads " +
                "(${none0.threads} -> $noneMaxThreads)",
            noneMaxThreads <= none0.threads + 2
        )
        assertTrue(
            "a running workspace without terminals must not leak FDs " +
                "(${none0.fds} -> $noneMaxFds)",
            noneMaxFds <= none0.fds + 4
        )

        stopWorkspace(wsA)
    }

    // ── 12.: sustained active CPU ────────────────────────────────────

    @Test
    fun s12_sustainedActiveCpu(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        delay(3_000)
        type(wsA, terminalId, "yes > /dev/null")
        awaitOwned(rootfs, 20_000, "yes-running") { rows -> rows.any { it.cmdline.contains("yes") } }
        delay(2_000)

        val busy0 = sample(rootfs)
        requireForeground("active-start")
        delay(30_000)
        requireForeground("active-end")
        val busy1 = sample(rootfs)
        val busy = Metrics(busy0, busy1)
        record(
            "01-active-30s",
            busy.format("active 30s") +
                "appCpuPercent=${"%.2f".format(busy.appCpuPercent)}\n"
        )
        log(
            "active 30s: treeCpu=${"%.2f".format(busy.cpuPercent)}% " +
                "appCpu=${"%.2f".format(busy.appCpuPercent)}% " +
                "owned=${busy0.ownedActive}->${busy1.ownedActive}"
        )
        assertTrue(
            "a busy terminal must show real CPU usage (measured " +
                "${"%.2f".format(busy.cpuPercent)}%)",
            busy.cpuPercent > 20.0
        )
        assertEquals("the active tree must stay stable", busy0.ownedActive, busy1.ownedActive)

        type(wsA, terminalId, "\u0003")
        delay(1_000)
        binder!!.closeTerminal(wsA, terminalId)
        awaitOwned(rootfs, 25_000, "after-close") { rows -> rows.none { it.active } }
        stopWorkspace(wsA)
    }

    // ── 13. diagnostic: idle-terminal CPU attribution ────────────────

    /**
     * s11 measured ~3.3% app CPU while a terminal is open, dropping to ~0.00%
     * within 5 s of closing it. This 60 s window names the threads that burn
     * that CPU, so the report can distinguish a runaway loop from the designed
     * 2 s session/process poll (`ProcessPolling.INTERVAL_MS`).
     */
    @Test
    fun s13_idleCpuAttribution(): Unit = runBlocking {
        val rootfs = rootfsOf(wsA)
        assumeWorkspace(wsA)
        startWorkspace(wsA)
        val terminalId = openTerminal(wsA)
        delay(5_000)
        requireForeground("attribution-start")

        val a = sample(rootfs)
        val t0 = threadTicks()
        delay(60_000)
        requireForeground("attribution-end")
        val b = sample(rootfs)
        val t1 = threadTicks()

        val hz = Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
        val seconds = (b.at - a.at) / 1000.0
        val rows = t1.mapNotNull { (tid, now) ->
            val before = t0[tid] ?: return@mapNotNull null
            val delta = now.first - before.first
            if (delta <= 0) null else Triple(tid, delta, now.second)
        }.sortedByDescending { it.second }
        record(
            "01-attribution-60s",
            buildString {
                appendLine("=== idle terminal CPU attribution")
                appendLine("windowSeconds=${"%.1f".format(seconds)}")
                appendLine(
                    "appCpuPercent=${
                        "%.2f".format((b.appTicks - a.appTicks) / hz / seconds * 100.0)
                    }"
                )
                appendLine("threads=${a.threads}->${b.threads} fds=${a.fds}->${b.fds}")
                appendLine("tid ticks percent name")
                for ((tid, delta, name) in rows.take(20)) {
                    appendLine("$tid $delta ${"%.2f".format(delta / hz / seconds * 100.0)} $name")
                }
            }
        )
        log(
            "attribution 60s: appCpu=${
                "%.2f".format((b.appTicks - a.appTicks) / hz / seconds * 100.0)
            }% top=" +
                rows.take(4).joinToString { "${it.third}=${"%.2f".format(it.second / hz / seconds * 100.0)}%" }
        )

        type(wsA, terminalId, "\u0003")
        delay(1_000)
        binder!!.closeTerminal(wsA, terminalId)
        awaitOwned(rootfs, 25_000, "after-close") { r -> r.none { it.active } }
        stopWorkspace(wsA)
    }

    private fun threadTicks(): Map<Int, Pair<Long, String>> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull()
                ?: return@mapNotNull null
            val close = stat.lastIndexOf(')')
            if (close < 0) return@mapNotNull null
            val f = stat.substring(close + 1).trim().split(Regex("\\s+"))
            val utime = f.getOrNull(11)?.toLongOrNull() ?: 0L
            val stime = f.getOrNull(12)?.toLongOrNull() ?: 0L
            val comm = runCatching { File(dir, "comm").readText().trim() }.getOrDefault("?")
            tid to ((utime + stime) to comm)
        }.toMap()

    // ── host-side /proc model ───────────────────────────────────────────────

    private data class ProcRow(
        val pid: Int,
        val ppid: Int,
        val state: Char,
        val cmdline: String,
        val exe: String,
        val startTicks: Long,
        val cpuTicks: Long,
        val threads: Int,
        val rssKb: Long,
        val fds: Int,
        val tracerPid: Int,
    ) {
        val active: Boolean get() = state != 'Z'
    }

    private fun procRows(): List<ProcRow> {
        val selfUid = android.os.Process.myUid()
        return File("/proc").listFiles { f -> f.name.toIntOrNull() != null }.orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val status = runCatching { File(dir, "status").readText() }.getOrNull() ?: return@mapNotNull null
            val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
                ?.removePrefix("Uid:")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
                ?: return@mapNotNull null
            if (uid != selfUid) return@mapNotNull null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@mapNotNull null
            val close = stat.lastIndexOf(')')
            if (close < 0) return@mapNotNull null
            val f = stat.substring(close + 1).trim().split(Regex("\\s+"))
            val state = f.getOrNull(0)?.firstOrNull() ?: '?'
            val ppid = f.getOrNull(1)?.toIntOrNull() ?: 0
            val utime = f.getOrNull(11)?.toLongOrNull() ?: 0L
            val stime = f.getOrNull(12)?.toLongOrNull() ?: 0L
            val start = f.getOrNull(19)?.toLongOrNull() ?: 0L
            val cmdline = runCatching {
                File(dir, "cmdline").readBytes().toString(Charsets.UTF_8)
                    .replace('\u0000', ' ').trim()
            }.getOrDefault("")
            val exe = runCatching { File(dir, "exe").canonicalPath }.getOrNull().orEmpty()
                .removeSuffix(" (deleted)")
            val threads = status.lineSequence().firstOrNull { it.startsWith("Threads:") }
                ?.removePrefix("Threads:")?.trim()?.toIntOrNull() ?: 0
            val rss = status.lineSequence().firstOrNull { it.startsWith("VmRSS:") }
                ?.removePrefix("VmRSS:")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toLongOrNull() ?: 0L
            val fds = runCatching { File(dir, "fd").list()?.size ?: 0 }.getOrDefault(0)
            val tracerPid = status.lineSequence().firstOrNull { it.startsWith("TracerPid:") }
                ?.removePrefix("TracerPid:")?.trim()?.toIntOrNull() ?: 0
            ProcRow(pid, ppid, state, cmdline, exe, start, utime + stime, threads, rss, fds, tracerPid)
        }
    }

    private fun ownedBy(rows: List<ProcRow>, rootfs: String): List<ProcRow> {
        val byPid = rows.associateBy { it.pid }
        fun isOwned(row: ProcRow, depth: Int): Boolean {
            if (row.exe.isNotEmpty() && (row.exe == rootfs || row.exe.startsWith("$rootfs/"))) return true
            if (row.cmdline.split(' ', '\t').any { it.trim('"', '\'') == rootfs || it.startsWith("$rootfs/") }) return true
            if (depth == 0) return false
            val parent = byPid[row.ppid] ?: return false
            return isOwned(parent, depth - 1)
        }
        return rows.filter { isOwned(it, 12) }
    }

    private fun snapshot(label: String, rootfs: String): String {
        val rows = procRows()
        val owned = ownedBy(rows, rootfs)
        val sb = StringBuilder()
        sb.appendLine("=== $label @ ${System.currentTimeMillis()}")
        sb.appendLine("rootfs=$rootfs uid=${android.os.Process.myUid()} appPid=${android.os.Process.myPid()}")
        sb.appendLine(
            "ownedTotal=${owned.size} ownedActive=${owned.count { it.active }} " +
                "zombies=${owned.count { it.state == 'Z' }} " +
                "appThreads=${threadsOf(android.os.Process.myPid())} appFds=${fdsOf(android.os.Process.myPid())}"
        )
        for (p in owned.sortedBy { it.pid }) {
            sb.appendLine(
                "pid=${p.pid} ppid=${p.ppid} state=${p.state} tracer=${p.tracerPid} threads=${p.threads} " +
                    "rssKb=${p.rssKb} fds=${p.fds} startTicks=${p.startTicks} cmd=${p.cmdline} exe=${p.exe}"
            )
        }
        val other = rows.filter { r -> r.active && r !in owned }
        sb.appendLine("sameUidNotOwned=${other.size}")
        for (p in other.take(12)) sb.appendLine("  other pid=${p.pid} cmd=${p.cmdline}")
        return sb.toString()
    }

    private fun threadsOf(pid: Int): Int =
        runCatching { File("/proc/$pid/status").readText() }
            .getOrNull()?.lineSequence()?.firstOrNull { it.startsWith("Threads:") }
            ?.removePrefix("Threads:")?.trim()?.toIntOrNull() ?: 0

    private fun fdsOf(pid: Int): Int = runCatching { File("/proc/$pid/fd").list()?.size ?: 0 }.getOrDefault(0)

    // ── measurements ────────────────────────────────────────────────────────

    private data class Sample(
        val at: Long,
        val appTicks: Long,
        val treeTicks: Long,
        val threads: Int,
        val fds: Int,
        val rssKb: Long,
        val ownedActive: Int,
        val ownedThreads: Int,
    )

    private data class Metrics(val a: Sample, val b: Sample) {
        val seconds: Double get() = (b.at - a.at) / 1000.0
        val cpuPercent: Double
            get() {
                val hz = Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
                val ticks = (b.treeTicks - a.treeTicks).toDouble()
                return if (seconds <= 0) 0.0 else ticks / hz / seconds * 100.0
            }

        /** CPU of the app process itself (service, ticker, test runner). */
        val appCpuPercent: Double
            get() {
                val hz = Os.sysconf(OsConstants._SC_CLK_TCK).toDouble()
                val ticks = (b.appTicks - a.appTicks).toDouble()
                return if (seconds <= 0) 0.0 else ticks / hz / seconds * 100.0
            }

        fun format(label: String): String = buildString {
            appendLine("=== $label")
            appendLine("windowSeconds=${"%.1f".format(seconds)}")
            appendLine("cpuPercent=${"%.2f".format(cpuPercent)}")
            appendLine("appThreads=${a.threads}->${b.threads} appFds=${a.fds}->${b.fds}")
            appendLine("treeThreads=${a.ownedThreads}->${b.ownedThreads} ownedActive=${a.ownedActive}->${b.ownedActive}")
            appendLine("rssKb=${a.rssKb}->${b.rssKb}")
            appendLine("appTicks=${a.appTicks}->${b.appTicks} treeTicks=${a.treeTicks}->${b.treeTicks}")
        }
    }

    private fun sample(rootfs: String): Sample {
        val rows = procRows()
        val owned = ownedBy(rows, rootfs)
        val appPid = android.os.Process.myPid()
        val self = rows.firstOrNull { it.pid == appPid }
        return Sample(
            at = SystemClock.elapsedRealtime(),
            appTicks = self?.cpuTicks ?: 0,
            treeTicks = owned.sumOf { it.cpuTicks },
            threads = self?.threads ?: threadsOf(appPid),
            fds = self?.fds ?: fdsOf(appPid),
            rssKb = self?.rssKb ?: 0,
            ownedActive = owned.count { it.active },
            ownedThreads = owned.sumOf { it.threads },
        )
    }

    // ── app surfaces ────────────────────────────────────────────────────────

    private fun ensureForeground() {
        if (activity == null) {
            activity = ActivityScenario.launch(MainActivity::class.java)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    /**
     * A long idle window is only meaningful while the activity is actually
     * RESUMED. On the test device, opening another app backgrounds Linexa and
     * freezes it, which stretches `delay()` and lowers CPU — the first
     *  attempt measured a 1224.7 s window instead of 600 s because
     * Reddit became the top activity. Abort and record instead of reporting a
     * contaminated window.
     */
    private fun requireForeground(step: String) {
        val state = activity?.state
        if (state != Lifecycle.State.RESUMED) {
            record("00-contaminated", "activityState=$state at $step\n")
            error("activity left RESUMED at $step (state=$state); measurement discarded")
        }
    }

    private fun bindRuntime(): RuntimeBinder {
        unbindRuntime()
        val latch = CountDownLatch(1)
        var local: RuntimeBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                local = service as? RuntimeBinder
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        assertTrue(
            "RuntimeService must bind",
            context.bindService(Intent(context, RuntimeService::class.java), conn, Context.BIND_AUTO_CREATE)
        )
        assertTrue("RuntimeService did not return its binder within 20 s", latch.await(20, TimeUnit.SECONDS))
        connection = conn
        binder = requireNotNull(local) { "RuntimeService returned no RuntimeBinder" }
        return local!!
    }

    private fun unbindRuntime() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        binder = null
    }

    private suspend fun startWorkspace(workspaceId: String) {
        log("start workspace $workspaceId")
        context.startService(RuntimeService.startIntent(context, workspaceId))
        val state = awaitState(workspaceId, 180_000) { it is RuntimeState.Running || it is RuntimeState.Error }
        assertTrue("workspace $workspaceId failed to start: $state", state is RuntimeState.Running)
    }

    private suspend fun stopWorkspace(workspaceId: String): Long {
        log("stop workspace $workspaceId")
        val start = SystemClock.elapsedRealtime()
        context.startService(RuntimeService.stopIntent(context, workspaceId))
        val state = awaitState(workspaceId, 120_000) { it is RuntimeState.Stopped || it is RuntimeState.Error }
        val ms = SystemClock.elapsedRealtime() - start
        log("stopped workspace $workspaceId in ${ms}ms (state=$state)")
        assertTrue("workspace $workspaceId stopped in a bad state: $state", state is RuntimeState.Stopped)
        return ms
    }

    private suspend fun tryStop(workspaceId: String) {
        val state = binder?.getState(workspaceId)
        if (state is RuntimeState.Running || state is RuntimeState.Starting || state is RuntimeState.Stopping) {
            context.startService(RuntimeService.stopIntent(context, workspaceId))
            awaitState(workspaceId, 120_000) { it is RuntimeState.Stopped || it is RuntimeState.Error }
        }
    }

    /**
     * Waits for a workspace state transition.
     *
     * Reads through [RuntimeBinder.getState], NOT the raw `sessionStates` map:
     * `SessionManager.removeSession` deletes the map entry at the end of a
     * teardown, and `getState` is the documented accessor that maps "no entry"
     * to [RuntimeState.Stopped]. Reading the raw map made a *successful* stop
     * look like `null` and cost 120 s per scenario on the device.
     */
    private suspend fun awaitState(
        workspaceId: String,
        timeoutMs: Long,
        predicate: (RuntimeState?) -> Boolean,
    ): RuntimeState? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: RuntimeState? = binder?.getState(workspaceId)
        while (SystemClock.elapsedRealtime() < deadline) {
            last = binder?.getState(workspaceId)
            if (predicate(last)) return last
            delay(200)
        }
        return last
    }

    private suspend fun openTerminal(workspaceId: String): String {
        val id = binder!!.openTerminal(workspaceId)
        awaitTerminal(workspaceId, id) { it is TerminalState.Running }
        val pty = requireNotNull(binder!!.getPtySession(workspaceId, id)) { "no pty for $workspaceId/$id" }
        awaitOutput(pty, 30_000) { it.isNotBlank() }
        log("opened terminal $workspaceId/$id")
        return id
    }

    private suspend fun type(workspaceId: String, terminalId: String, command: String) {
        val pty = requireNotNull(binder!!.getPtySession(workspaceId, terminalId)) {
            "no pty for $workspaceId/$terminalId"
        }
        pty.write(command + "\n")
        log("typed into $workspaceId/$terminalId: $command")
    }

    private suspend fun awaitTerminal(
        workspaceId: String,
        terminalId: String,
        predicate: (TerminalState?) -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate(binder?.terminalStates?.value?.get(workspaceId)?.get(terminalId))) return
            delay(200)
        }
        error("terminal $workspaceId/$terminalId never reached the expected state")
    }

    private suspend fun awaitOutput(pty: PtySession, timeoutMs: Long, predicate: (String) -> Boolean): String {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var output = pty.recentOutput(64_000)
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate(output)) return output
            delay(200)
            output = pty.recentOutput(64_000)
        }
        return output
    }

    private suspend fun awaitOwned(
        rootfs: String,
        timeoutMs: Long,
        label: String,
        predicate: (List<ProcRow>) -> Boolean,
    ): List<ProcRow> {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var last: List<ProcRow> = emptyList()
        while (SystemClock.elapsedRealtime() < deadline) {
            last = ownedBy(procRows(), rootfs)
            if (predicate(last)) return last
            delay(200)
        }
        log("awaitOwned($label) timed out after ${timeoutMs}ms (${last.size} rows)")
        return last
    }

    // ── evidence ────────────────────────────────────────────────────────────

    private val evidenceDir: File by lazy {
        // Internal storage on purpose: `adb exec-out run-as com.fem.linexa cat`
        // can read it unconditionally, while Android/data needs a mount
        // namespace the shell UID does not have.
        // `-e wpl.evidenceDir wpl03` keeps a new measurement separate from the
        //  run without touching the older evidence on the device.
        val dirName = InstrumentationRegistry.getArguments()
            .getString("wpl.evidenceDir")?.takeIf { it.isNotBlank() } ?: "wpl02"
        File(context.filesDir, dirName).apply { mkdirs() }
    }

    private fun record(step: String, body: String) {
        File(evidenceDir, "$currentTest.$step.txt").writeText(body)
        log("recorded $currentTest.$step.txt (${body.length} chars)")
    }

    private fun log(line: String) {
        android.util.Log.i(TAG, "[$currentTest] $line")
        runCatching { File(evidenceDir, "all.log").appendText("${System.currentTimeMillis()} [$currentTest] $line\n") }
    }

    private fun writeDeviceFileOnce() {
        val file = File(evidenceDir, "device.txt")
        if (file.exists()) return
        file.writeText(
            """
            model=${Build.MODEL}
            manufacturer=${Build.MANUFACTURER}
            android=${Build.VERSION.RELEASE}
            sdk=${Build.VERSION.SDK_INT}
            incremental=${Build.VERSION.INCREMENTAL}
            abis=${Build.SUPPORTED_ABIS.joinToString()}
            kernel=${System.getProperty("os.version")}
            app=${versionName()}
            appUid=${android.os.Process.myUid()}
            """.trimIndent() + "\n"
        )
    }

    private fun versionName(): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "unknown"

    private fun rootfsOf(workspaceId: String): String =
        File(File(context.filesDir, "workspaces"), workspaceId).resolve("rootfs").absolutePath

    private fun assumeWorkspace(workspaceId: String) {
        assumeTrue(
            "skip: workspace $workspaceId is not provisioned on this device (${rootfsOf(workspaceId)})",
            File(rootfsOf(workspaceId)).isDirectory
        )
    }

    private fun wsArg(key: String, fallback: String): String =
        InstrumentationRegistry.getArguments().getString(key)?.takeIf { it.isNotBlank() } ?: fallback

    companion object {
        private const val TAG = "WPL02"
        private var activity: ActivityScenario<MainActivity>? = null

        @AfterClass
        @JvmStatic
        fun closeActivity() {
            runCatching { activity?.close() }
            activity = null
        }
    }
}
