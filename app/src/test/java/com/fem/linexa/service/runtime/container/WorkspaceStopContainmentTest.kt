package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.filesystem.ProcessIdentity
import com.fem.linexa.core.filesystem.ProcessSignal
import com.fem.linexa.core.filesystem.ProcessSignalSender
import com.fem.linexa.core.filesystem.ProcessTreeTerminator
import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager.TerminfoTestSeam
import com.fem.linexa.test.support.ControllableStubPtySession
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import com.fem.linexa.test.support.TerminfoTestFixture
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 *  (safety half) — workspace stop containment tests.
 *
 * `closeWorkspaceSessions` used to destroy each pty and rely on the workspace
 * sweep afterwards. Destroying the pty kills only the direct child; PRoot's
 * tracees (guest bash and every job it started) reparent and survive. The
 * runtime now snapshots and terminates each recorded component tree before
 * `destroy()`. These tests drive the REAL runtime with a fake `/proc` and a
 * recording signal sender, and assert the exact set of signalled PIDs.
 */
class WorkspaceStopContainmentTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness
    private lateinit var procRoot: File
    private var nowMs = 0L
    private val signals = Collections.synchronizedList(mutableListOf<Pair<Int, ProcessSignal>>())

    private val selfPid: Int by lazy { File("/proc/self").canonicalFile.name.toInt() }
    private val selfUid: Int by lazy {
        File("/proc/self/status").readLines()
            .first { it.startsWith("Uid:") }
            .removePrefix("Uid:").trim().split(Regex("\\s+")).first().toInt()
    }

    /** Real-signal terminator: the only substitution is `Os.kill`. */
    private fun realHostTerminator(): ProcessTreeTerminator =
        ProcessTreeTerminator(
            expectedUid = selfUid,
            sender = ProcessSignalSender { target, signal ->
                if (target <= 0) {
                    false
                } else {
                    val sig = if (signal == ProcessSignal.TERM) "TERM" else "KILL"
                    runCatching {
                        val p = ProcessBuilder("/bin/sh", "-c", "kill -$sig $target").start()
                        p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
                    }.getOrDefault(false)
                }
            },
            selfPid = selfPid
        )

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        ProotRuntimeTestHarness.markSeccompProbeDone()
        prootDir = FakeProot.install(tmp.newFolder("fake-proot-root"), FakeProot.Scenario.CLEAN_ALWAYS)
        harness = ProotRuntimeTestHarness(
            prootDir = prootDir,
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache")
        )
        TerminfoTestSeam.overrideBytes = TerminfoTestFixture.validEntries
        harness.create()
        harness.ptyFactory.controllable = true
        procRoot = tmp.newFolder("proc")
    }

    @After
    fun tearDown() {
        TerminfoTestSeam.overrideBytes = null
    }

    private fun statLine(pid: Int, ppid: Int, pgrp: Int, start: Long): String =
        listOf(
            pid, "(proot)", 'S', ppid, pgrp, pid, 0, 4194304, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            20, 0, 1, 0, start, 0
        ).joinToString(" ")

    private fun addProcess(pid: Int, ppid: Int = 1, pgrp: Int = pid, start: Long = 100L, tracer: Int = 0) {
        val dir = File(procRoot, pid.toString())
        require(dir.mkdirs()) { "could not create $dir" }
        File(dir, "stat").writeText(statLine(pid, ppid, pgrp, start))
        File(dir, "status").writeText("Name:\tproot\nUid:\t1000\t1000\t1000\t1000\nTracerPid:\t$tracer\n")
    }

    private fun removeProcess(pid: Int) {
        File(procRoot, pid.toString()).deleteRecursively()
    }

    private fun terminator(
        removeOnTerm: Boolean,
        onSignal: (pid: Int, signal: ProcessSignal) -> Unit = { _, _ -> }
    ): ProcessTreeTerminator =
        ProcessTreeTerminator(
            expectedUid = null,
            sender = ProcessSignalSender { pid, signal ->
                signals += pid to signal
                onSignal(pid, signal)
                if (removeOnTerm && signal == ProcessSignal.TERM) removeProcess(pid)
                true
            },
            procRoot = procRoot,
            clockMs = { nowMs },
            sleep = { nowMs += 100 },
            selfPid = 999_999
        )

    private fun openSession(workspaceId: String, rootfs: File): ControllableStubPtySession {
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 2000, startTimeTicks = 100, processGroupId = 2000)
        }
        return runBlocking {
            harness.runtime.openTerminal(workspaceId, rootfs.absolutePath, DEFAULT_TERMINAL_ID, asRoot = false)
        } as ControllableStubPtySession
    }

    @Test
    fun `workspace stop terminates the recorded component tree before destroying the pty`() {
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        addProcess(2001, ppid = 2000, pgrp = 2000)
        addProcess(2002, ppid = 2001, pgrp = 2000)
        addProcess(3000, ppid = 1, pgrp = 3000)
        addProcess(3001, ppid = 3000, pgrp = 3000)
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = true)

        val session = openSession("ws-stop-1", rootfs)
        runBlocking { harness.runtime.closeWorkspaceSessions("ws-stop-1") }

        assertEquals(
            "every member of the terminal's PRoot tree must be signalled",
            setOf(2000, 2001, 2002),
            signals.map { it.first }.toSet()
        )
        assertTrue("the unrelated workspace tree must survive", File(procRoot, "3000").exists())
        assertTrue(File(procRoot, "3001").exists())
        assertFalse("the terminal itself must be closed", session.isAlive)
    }

    @Test
    fun `stop reaps a setsid-detached tracee through its PRoot tracer`() {
        // EX-2026-12-14-3 / s10: `setsid sleep` in a terminal. The
        // tracee has ppid=1 and its own group, so it used to survive Stop.
        // The real stop path must contain it through TracerPid, not through a
        // workspace-wide cmdline sweep (the fake row has no cmdline).
        val workspaceId = "ws-stop-detached"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        addProcess(2100, ppid = 1, pgrp = 2100, tracer = 2000)
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = true)

        openSession(workspaceId, rootfs)
        runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }

        assertTrue(
            "the detached tracee must be signalled with the terminal tree, got ${signals.map { it.first }}",
            signals.map { it.first }.contains(2100)
        )
        assertFalse(
            "a setsid-detached tracee must not survive Stop",
            File(procRoot, "2100").exists()
        )
    }

    @Test
    fun `stop escalates to SIGKILL when the tree ignores SIGTERM and fails closed on survivors`() {
        val workspaceId = "ws-stop-2"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        addProcess(2001, ppid = 2000, pgrp = 2000)
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = false) { pid, signal ->
            // Tracee-first containment: the child exits when it receives
            // SIGTERM, while the host ignores both TERM and KILL and stays
            // alive. The host must not be signalled until its tracee is gone.
            if (pid == 2001 && signal == ProcessSignal.TERM) removeProcess(pid)
        }

        val session = openSession(workspaceId, rootfs)
        val failure = runCatching {
            runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
        }.exceptionOrNull()

        val term = signals.filter { it.second == ProcessSignal.TERM }.map { it.first }
        val kill = signals.filter { it.second == ProcessSignal.KILL }.map { it.first }
        assertEquals(
            "the child tracee must receive SIGTERM before the host",
            listOf(2001, 2000),
            term
        )
        assertEquals(
            "only the surviving host must receive the bounded SIGKILL escalation",
            listOf(2000),
            kill
        )
        assertTrue(
            "unconfirmed survivors must fail closed, got $failure",
            failure is ShutdownIncompleteException
        )
        assertTrue("the PTY must not be declared closed", session.isAlive)
        assertTrue("the terminal session record must be retained", harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID))
        assertTrue(
            "the shutdown gate must remain closed until teardown is confirmed",
            harness.runtime.isWorkspaceStoppingForTest(workspaceId)
        )

        // Once the surviving host is provably gone, a retry confirms teardown
        // and releases the gate/session.
        removeProcess(2000)
        runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
        assertFalse("a confirmed retry must destroy the PTY", session.isAlive)
        assertFalse(
            "a confirmed retry must release the shutdown gate",
            harness.runtime.isWorkspaceStoppingForTest(workspaceId)
        )
    }

    @Test
    fun `workspace stop during an in-flight package operation preserves locks and recovers afterwards`() {
        // stale-lock recovery only runs against a canonical,
        // generation-verified workspace tree.
        val rootfs = harness.verifiedRootfs("ws-stop-3")
        val dpkgDir = File(rootfs, "var/lib/dpkg")
        dpkgDir.mkdirs()
        val lock = File(dpkgDir, "lock")
        val frontend = File(dpkgDir, "lock-frontend")
        lock.writeText("held")
        frontend.writeText("held")

        // A live dpkg holds the advisory lock. The runtime probe must see the
        // lock itself, because the in-memory activity registry is idle at the
        // instant the package operation starts.
        FileChannel.open(
            lock.toPath(),
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        ).use { channel ->
            val held = channel.lock()
            try {
                FakeProot.setScenario(prootDir, FakeProot.Scenario.SLOW_EXIT)
                // The live exec host is a real child process: stopping the
                // workspace must actually signal its tree, not a JVM stub.
                harness.runtime.processTerminatorForTest = realHostTerminator()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val execJob = scope.launch {
                    harness.runtime.exec("ws-stop-3", rootfs.absolutePath, "apt-get install -y big-package")
                }
                val marker = File(prootDir, FakeProot.SLOW_STARTED_FILE)
                runBlocking {
                    withTimeout(30_000) {
                        while (!marker.exists()) delay(50)
                    }
                }

                // Stop while the package operation is still running: the stop
                // path must never delete the locks the live operation owns.
                runBlocking { harness.runtime.closeWorkspaceSessions("ws-stop-3") }
                assertTrue("the stop path must preserve the held lock", lock.exists())
                assertTrue("the stop path must preserve the sibling lock", frontend.exists())

                held.release()
                runBlocking { withTimeout(30_000) { execJob.join() } }
            } finally {
                runCatching { if (held.isValid) held.release() }
            }
        }

        // Once every guest process is gone and the holder released, the next
        // health check may recover the now-provably-stale locks.
        FakeProot.setScenario(prootDir, FakeProot.Scenario.CLEAN_ALWAYS)
        runBlocking {
            withTimeout(20_000) {
                while (lock.exists()) {
                    harness.runtime.exec("ws-stop-3", rootfs.absolutePath, "true")
                    delay(50)
                }
            }
        }
        assertFalse(lock.exists())
        assertFalse(frontend.exists())
    }

    @Test
    fun `session without a host identity fails closed and preserves the session`() {
        val workspaceId = "ws-stop-4"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = true)
        harness.ptyFactory.identityForPid = null

        val session = runBlocking {
            harness.runtime.openTerminal(workspaceId, rootfs.absolutePath, DEFAULT_TERMINAL_ID, asRoot = false)
        } as ControllableStubPtySession
        val failure = runCatching {
            runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
        }.exceptionOrNull()

        assertTrue(
            "without an identity teardown cannot be confirmed, got $failure",
            failure is ShutdownIncompleteException
        )
        assertTrue(
            "without an identity the runtime must not signal an unrelated tree",
            signals.isEmpty()
        )
        assertTrue("the untracked process is untouched", File(procRoot, "2000").exists())
        assertTrue("the PTY must remain alive until confirmed", session.isAlive)
        assertTrue(
            "the terminal must remain registered",
            harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID)
        )
        assertTrue(
            "the shutdown gate must remain closed",
            harness.runtime.isWorkspaceStoppingForTest(workspaceId)
        )
    }

    /**
     * 2026-12-07 (terminal replacement lifecycle) — reopening an existing
     * terminal id must retire the OLD PRoot tree, not just its host.
     *
     * Replace-on-open (`restartTerminal`, the no-output banner's explicit
     * restart) removes the previous session from the runtime map before the
     * new one is created. A bare `destroy()` there SIGHUPs/KILLs only the PRoot
     * host; its tracees are ordinary host processes that reparent to init, and
     * with the old session no longer in the map nothing can ever find them
     * again — a shell surviving the terminal it belonged to.
     */
    @Test
    fun `reopening a terminal retires the previous PRoot tree instead of only killing the host`() {
        val workspaceId = "ws-replace"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        addProcess(2001, ppid = 2000, pgrp = 2000)
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 2000, startTimeTicks = 100, processGroupId = 2000)
        }
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = true)

        val first = openSession(workspaceId, rootfs)
        val second = openSession(workspaceId, rootfs)

        assertTrue(
            "the replaced session's whole tree must be signalled, got ${signals.map { it.first }.toSet()}",
            signals.map { it.first }.toSet().containsAll(setOf(2000, 2001))
        )
        assertFalse("the replaced pty must be destroyed", first.isAlive)
        assertTrue("the replacement must be live", second.isAlive)
    }

    /**
     * Real-time terminator whose target tree never disappears: it must spend
     * its full grace window and then its full post-SIGKILL verification window
     * (~2.25 s). Used to make a teardown outlive a caller's bound without any
     * artificial sleep in production code.
     */
    private fun realTimeTerminator(): ProcessTreeTerminator =
        ProcessTreeTerminator(
            expectedUid = null,
            sender = ProcessSignalSender { pid, signal ->
                signals += pid to signal
                true
            },
            procRoot = procRoot,
            selfPid = 999_999
        )

    /**
     * 2026-12-07 (workspace stop lifecycle) — a caller's time bound must never
     * skip a workspace-level teardown phase.
     *
     * Reproduces the reported "processes survive Stop": the terminal's own
     * containment was already inside a NonCancellable region, but everything
     * after it — `killTmuxServer`, `stopAllDaemons`, the GPU host stop and the
     * workspace `/proc` sweep — was not. When the lifecycle budget fired while
     * a tree was still being reaped, those phases were never reached: the
     * workspace showed as failed while the desktop daemon host (Xvnc/XFCE) kept
     * running. The whole sequence is cancellation-insulated now, so even a
     * caller that gives up sees its processes reaped.
     */
    @Test
    fun `a caller bound firing mid-teardown cannot skip daemon and sweep phases`() {
        val workspaceId = "ws-stop-slow"
        val rootfs = harness.fakeRootfs()
        FakeProot.setScenario(prootDir, FakeProot.Scenario.DAEMON_STAYS_ALIVE)
        ProotRuntimeTestHarness.markSeccompProbeDone()

        addProcess(2000, ppid = 1, pgrp = 2000)
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 2000, startTimeTicks = 100, processGroupId = 2000)
        }
        harness.runtime.processTerminatorForTest = realTimeTerminator()
        val session = openSession(workspaceId, rootfs)

        try {
            assertTrue(
                "the desktop daemon must be live before the stop",
                runBlocking {
                    harness.runtime.startDaemon(workspaceId, rootfs.absolutePath, "xvnc", "Xvnc :1")
                }
            )
            assertTrue(harness.runtime.isDaemonAlive(workspaceId, "xvnc"))

            val startedAt = System.currentTimeMillis()
            val failure = runBlocking {
                // A bound far below the ~2.25 s containment window: it fires
                // while the terminal tree is still being reaped. Unconfirmed
                // survivors now surface as ShutdownIncompleteException.
                runCatching {
                    withTimeoutOrNull(300) { harness.runtime.closeWorkspaceSessions(workspaceId) }
                }.exceptionOrNull()
            }
            val elapsed = System.currentTimeMillis() - startedAt
            assertTrue(
                "the teardown must have outlived the caller's 300 ms bound (took ${elapsed}ms)",
                elapsed >= 2_000
            )
            assertTrue(
                "survivors after the bound must surface as unconfirmed teardown, got $failure",
                failure is ShutdownIncompleteException
            )

            assertTrue(
                "an unconfirmed teardown must not destroy the pty as if it were gone",
                session.isAlive
            )
            assertFalse(
                "a bound that fires mid-teardown must not skip stopAllDaemons — the desktop daemon host must be reaped",
                harness.runtime.isDaemonAlive(workspaceId, "xvnc")
            )
            assertTrue(
                "an unconfirmed teardown must keep the shutdown gate closed",
                harness.runtime.isWorkspaceStoppingForTest(workspaceId)
            )

            // Confirming the survivors are gone makes the retry succeed and
            // release the retained gate.
            removeProcess(2000)
            runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
            assertFalse("the confirmed retry must destroy the pty", session.isAlive)
            assertFalse(
                "the confirmed retry must reopen the shutdown gate",
                harness.runtime.isWorkspaceStoppingForTest(workspaceId)
            )
        } finally {
            runBlocking { harness.runtime.stopAllDaemons(workspaceId) }
        }
    }

    /**
     * 2026-12-07 — a stop already in progress must refuse to fork new hosts.
     *
     * Without the shutdown gate, a concurrent "New terminal", Package Manager
     * command or feature reconcile could fork a PRoot tree after the teardown's
     * membership snapshot, leaving an orphan owned by a workspace the UI already
     * reports as stopped.
     */
    @Test
    fun `no new process can be launched once a workspace teardown has begun`() {
        val workspaceId = "ws-stop-gate"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 2000, startTimeTicks = 100, processGroupId = 2000)
        }
        harness.runtime.processTerminatorForTest = realTimeTerminator()
        openSession(workspaceId, rootfs)

        runBlocking {
            val close = async(Dispatchers.Default) { harness.runtime.closeWorkspaceSessions(workspaceId) }
            withTimeout(5_000) {
                while (!harness.runtime.isWorkspaceStoppingForTest(workspaceId)) delay(10)
            }

            val refusal = runCatching {
                harness.runtime.openTerminal(workspaceId, rootfs.absolutePath, "T1", asRoot = false)
            }.exceptionOrNull()
            assertTrue(
                "a terminal open during teardown must be refused, got: $refusal",
                refusal is IllegalStateException
            )

            val exec = harness.runtime.exec(workspaceId, rootfs.absolutePath, "true")
            assertEquals("an exec during teardown must not run", -1, exec.exitCode)
            assertTrue(
                "the refusal must name the reason: '${exec.error}'",
                exec.error.contains("stopping")
            )

            assertFalse(
                "a guest daemon must not be started during teardown",
                harness.runtime.startDaemon(workspaceId, rootfs.absolutePath, "sshd", "sshd -D")
            )

            // Let the terminator confirm the tree is gone so the in-flight
            // teardown actually succeeds and releases the gate.
            removeProcess(2000)
            close.await()
            assertFalse(
                "the gate must reopen once the teardown is confirmed",
                harness.runtime.isWorkspaceStoppingForTest(workspaceId)
            )
        }
    }

    /**
     *  validation gap: an incomplete `/proc` observation is not evidence
     * that the PTY tree is gone. The runtime must retain the session, slot,
     * scratch scope and shutdown gate; once the table is readable again, the
     * same stop must complete and release all of them.
     */
    @Test
    fun `an incomplete proc scan retains the pty slot and scratch until a confirmed retry`() {
        val workspaceId = "ws-stop-incomplete"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        // A second row is visible but its status cannot be read (a directory
        // makes readText fail while File.exists() stays true). That is an
        // incomplete observation, not a vanished process.
        addProcess(2500, ppid = 1, pgrp = 2500)
        File(procRoot, "2500/status").delete()
        require(File(procRoot, "2500/status").mkdirs()) {
            "could not make the fake /proc status unreadable"
        }
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = true)

        val session = openSession(workspaceId, rootfs)
        val scratch = File(
            harness.bootstrapManager.prootTmpDir,
            "$workspaceId/$DEFAULT_TERMINAL_ID"
        )
        val sentinel = File(scratch, "incomplete-scan-sentinel")
        sentinel.writeText("retained")

        val failure = runCatching {
            runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
        }.exceptionOrNull()

        assertTrue(
            "an incomplete scan must fail closed, got $failure",
            failure is ShutdownIncompleteException
        )
        assertTrue(
            "an incomplete scan must not signal any process, got ${signals.map { it.first }}",
            signals.isEmpty()
        )
        assertTrue("the PTY must remain alive until confirmed", session.isAlive)
        assertTrue(
            "the terminal session record must be retained",
            harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID)
        )
        assertTrue(
            "the shutdown gate must remain closed",
            harness.runtime.isWorkspaceStoppingForTest(workspaceId)
        )
        assertTrue("the scratch scope must be retained", scratch.exists())
        assertTrue("the scratch sentinel must be retained", sentinel.exists())

        // Remove the unreadable row so the next scan is complete. The original
        // PTY host is then gone and the retry can confirm the teardown.
        removeProcess(2500)
        removeProcess(2000)
        runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }

        assertFalse("a confirmed retry must destroy the PTY", session.isAlive)
        assertFalse(
            "a confirmed retry must release the shutdown gate",
            harness.runtime.isWorkspaceStoppingForTest(workspaceId)
        )
        assertFalse("a confirmed retry must release the scratch scope", scratch.exists())
    }

    /**
     *  validation gap: replacement is confirmed-only. If the old PTY
     * tree cannot be retired, the old session/slot/scratch stay owned and no
     * replacement PTY may be forked.
     */
    @Test
    fun `an unconfirmed terminal replacement keeps the old pty slot and creates no replacement`() {
        val workspaceId = "ws-replace-unconfirmed"
        val rootfs = harness.fakeRootfs()
        addProcess(2000, ppid = 1, pgrp = 2000)
        harness.ptyFactory.identityForPid = {
            ProcessIdentity(pid = 2000, startTimeTicks = 100, processGroupId = 2000)
        }
        harness.runtime.processTerminatorForTest = terminator(removeOnTerm = false)

        val first = openSession(workspaceId, rootfs)
        val scratch = File(
            harness.bootstrapManager.prootTmpDir,
            "$workspaceId/$DEFAULT_TERMINAL_ID"
        )
        val sentinel = File(scratch, "replacement-sentinel")
        sentinel.writeText("retained")

        val failure = runCatching {
            runBlocking {
                harness.runtime.openTerminal(
                    workspaceId,
                    rootfs.absolutePath,
                    DEFAULT_TERMINAL_ID,
                    asRoot = false
                )
            }
        }.exceptionOrNull()

        assertTrue(
            "an unconfirmed replacement must fail closed, got $failure",
            failure is ShutdownIncompleteException
        )
        assertEquals("no replacement may be forked", 1, harness.createCalls.size)
        assertTrue("the old PTY must remain alive", first.isAlive)
        assertTrue(
            "the old session must remain registered",
            harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID)
        )
        assertTrue("the old scratch scope must be retained", scratch.exists())
        assertTrue("the old scratch sentinel must be retained", sentinel.exists())

        // Once the old host is provably gone, the same replacement retires it
        // and only then opens the new PTY.
        removeProcess(2000)
        val second = openSession(workspaceId, rootfs)

        assertEquals("the confirmed retry must fork exactly one replacement", 2, harness.createCalls.size)
        assertFalse("the retired PTY must be destroyed", first.isAlive)
        assertTrue("the replacement must be live", second.isAlive)
        assertTrue(
            "the replacement must be registered",
            harness.runtime.isTerminalAlive(workspaceId, DEFAULT_TERMINAL_ID)
        )

        runBlocking { harness.runtime.closeWorkspaceSessions(workspaceId) }
    }
}
