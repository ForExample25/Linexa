package com.fem.linexa.service.installer

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * regression tests for [DpkgLockSafety].
 *
 * The audit's core finding was that the in-memory activity registry cannot see
 * daemons, SSH-started package operations, orphans, or processes that outlived
 * their terminal. These tests exercise the actual lock probe with a fake
 * `/proc` inventory and a real fcntl lock, and assert the conservative policy:
 * only a positively-stale lock is deleted; LIVE and UNKNOWN preserve it.
 */
class DpkgLockSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val selfUid = 10125
    private val lockPath = "var/lib/dpkg/lock"

    private class FakeInventory(
        var snapshots: List<DpkgLockSafety.ProcessSnapshot>?,
        var holders: Set<Int>? = emptySet()
    ) : DpkgLockSafety.ProcessInventory {
        override fun snapshot(rootfs: Path): List<DpkgLockSafety.ProcessSnapshot>? = snapshots
        override fun openFileHolders(target: Path): Set<Int>? = holders
    }

    private fun snapshot(
        pid: Int,
        argv: List<String> = listOf("dpkg", "--configure", "-a"),
        uid: Int = 10125,
        ppid: Int = 1,
        state: String = "S",
        packageManager: Boolean = true,
        associated: Boolean = true
    ) = DpkgLockSafety.ProcessSnapshot(
        pid = pid,
        uid = uid,
        argv = argv,
        cwd = "/",
        exe = argv.firstOrNull(),
        ppid = ppid,
        state = state,
        isPackageManager = packageManager,
        associatedWithRootfs = associated
    )

    private fun rootfsWithLock(content: String = ""): Pair<File, File> {
        val rootfs = tmp.newFolder("rootfs")
        val lock = File(rootfs, lockPath)
        require(lock.parentFile.mkdirs()) { "could not create ${lock.parentFile}" }
        lock.writeText(content)
        return rootfs to lock
    }

    private fun safety(inventory: DpkgLockSafety.ProcessInventory) =
        DpkgLockSafety(inventory = inventory, currentUid = selfUid)

    @Test
    fun `stale lock with no holder is positively stale and deletable`() {
        val (rootfs, lock) = rootfsWithLock()
        val report = safety(FakeInventory(emptyList())).probe(rootfs, listOf(lockPath))

        assertEquals(DpkgLockSafety.LockState.STALE, report.probes.single().state)
        assertTrue(report.allExistingLocksStale)
        assertTrue(safety(FakeInventory(emptyList())).deleteIfStale(rootfs, lockPath))
        assertFalse(lock.exists())
    }

    @Test
    fun `absent lock is not a reason to fail recovery`() {
        val rootfs = tmp.newFolder("rootfs")
        val report = safety(FakeInventory(emptyList())).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.ABSENT, report.probes.single().state)
        assertTrue(report.allExistingLocksStale)
        assertTrue(safety(FakeInventory(emptyList())).deleteIfStale(rootfs, lockPath))
    }

    @Test
    fun `live dpkg process prevents deletion even when the lock file is unlocked`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(listOf(snapshot(pid = 4242)))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.LIVE, report.probes.single().state)
        assertTrue(report.hasLiveHolder)
        assertFalse(report.allExistingLocksStale)
        assertFalse(safety(inventory).deleteIfStale(rootfs, lockPath))
        assertTrue("the live operation's lock must be preserved", lock.exists())
    }

    @Test
    fun `package process started from an SSH session is treated as live`() {
        val (rootfs, lock) = rootfsWithLock()
        // The sshd session itself is not a package manager, but its child
        // apt-get is associated with the rootfs and is live.
        val inventory = FakeInventory(
            listOf(
                snapshot(
                    pid = 5001,
                    argv = listOf("sshd: linexa@pts/0"),
                    packageManager = false,
                    ppid = 1
                ),
                snapshot(
                    pid = 5002,
                    argv = listOf("/bin/bash", "-c", "apt-get install -y openssh-server"),
                    packageManager = true,
                    ppid = 5001
                )
            )
        )

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.LIVE, report.probes.single().state)
        assertEquals(listOf(5002), report.livePackageProcesses.map { it.pid })
        assertTrue(lock.exists())
    }

    @Test
    fun `orphaned guest package process with ppid 1 is still live`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(listOf(snapshot(pid = 6001, ppid = 1)))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.LIVE, report.probes.single().state)
        assertTrue(lock.exists())
    }

    @Test
    fun `multiple package processes are all reported`() {
        val (rootfs, _) = rootfsWithLock()
        val inventory = FakeInventory(
            listOf(
                snapshot(pid = 7001, argv = listOf("apt-get", "update")),
                snapshot(pid = 7002, argv = listOf("dpkg", "--configure", "-a")),
                snapshot(pid = 7003, argv = listOf("bash"), packageManager = false)
            )
        )

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(setOf(7001, 7002), report.livePackageProcesses.map { it.pid }.toSet())
        assertTrue(report.hasLiveHolder)
    }

    @Test
    fun `unknown process inventory preserves the lock`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(snapshots = null)

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.UNKNOWN, report.probes.single().state)
        assertTrue(report.hasUnknown)
        assertFalse(report.allExistingLocksStale)
        assertFalse(safety(inventory).deleteIfStale(rootfs, lockPath))
        assertTrue(lock.exists())
    }

    @Test
    fun `open file descriptor holder is treated as live`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(emptyList(), holders = setOf(8080))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.LIVE, report.probes.single().state)
        assertTrue(lock.exists())
    }

    @Test
    fun `unavailable open file scan is unknown and preserves the lock`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(emptyList(), holders = null)

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.UNKNOWN, report.probes.single().state)
        assertTrue(lock.exists())
    }

    @Test
    fun `a real fcntl lock held by another process is detected as live`() {
        val (rootfs, lock) = rootfsWithLock()
        FileChannel.open(
            lock.toPath(),
            StandardOpenOption.READ,
            StandardOpenOption.WRITE
        ).use { channel ->
            val held = channel.lock()
            try {
                val report = safety(FakeInventory(emptyList())).probe(rootfs, listOf(lockPath))
                assertEquals(DpkgLockSafety.LockState.LIVE, report.probes.single().state)
                assertTrue(report.hasLiveHolder)
                assertFalse(safety(FakeInventory(emptyList())).deleteIfStale(rootfs, lockPath))
                assertTrue(lock.exists())
            } finally {
                held.release()
            }
        }
    }

    @Test
    fun `symlink lock path is unknown and preserved`() {
        val rootfs = tmp.newFolder("rootfs")
        val real = File(rootfs, "real-lock")
        real.writeText("held")
        val lock = File(rootfs, lockPath)
        require(lock.parentFile.mkdirs())
        Files.createSymbolicLink(lock.toPath(), Path.of("../../../real-lock"))

        val report = safety(FakeInventory(emptyList())).probe(rootfs, listOf(lockPath))
        assertEquals(DpkgLockSafety.LockState.UNKNOWN, report.probes.single().state)
        assertFalse(safety(FakeInventory(emptyList())).deleteIfStale(rootfs, lockPath))
        assertTrue(Files.isSymbolicLink(lock.toPath()))
    }

    @Test
    fun `traversal lock path is unknown`() {
        val (rootfs, _) = rootfsWithLock()
        val report = safety(FakeInventory(emptyList())).probe(rootfs, listOf("../outside/lock"))
        assertEquals(DpkgLockSafety.LockState.UNKNOWN, report.probes.single().state)
    }

    @Test
    fun `package process of another uid is not treated as the workspace holder`() {
        val (rootfs, _) = rootfsWithLock()
        val inventory = FakeInventory(listOf(snapshot(pid = 9001, uid = selfUid + 1)))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertTrue(report.livePackageProcesses.isEmpty())
        assertEquals(DpkgLockSafety.LockState.STALE, report.probes.single().state)
    }

    @Test
    fun `zombie package process is not live`() {
        val (rootfs, _) = rootfsWithLock()
        val inventory = FakeInventory(listOf(snapshot(pid = 9002, state = "Z")))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertTrue(report.livePackageProcesses.isEmpty())
        assertEquals(DpkgLockSafety.LockState.STALE, report.probes.single().state)
    }

    @Test
    fun `unassociated package process of the same uid is not treated as a holder`() {
        val (rootfs, _) = rootfsWithLock()
        val inventory = FakeInventory(listOf(snapshot(pid = 9003, associated = false)))

        val report = safety(inventory).probe(rootfs, listOf(lockPath))
        assertTrue(report.livePackageProcesses.isEmpty())
        assertEquals(DpkgLockSafety.LockState.STALE, report.probes.single().state)
    }

    @Test
    fun `two lock paths are probed independently`() {
        val rootfs = tmp.newFolder("rootfs")
        val frontend = File(rootfs, "var/lib/dpkg/lock-frontend")
        require(frontend.parentFile.mkdirs())
        frontend.writeText("")
        val inventory = FakeInventory(emptyList())

        val report = safety(inventory).probe(
            rootfs,
            listOf("var/lib/dpkg/lock", "var/lib/dpkg/lock-frontend")
        )
        assertEquals(
            listOf(DpkgLockSafety.LockState.ABSENT, DpkgLockSafety.LockState.STALE),
            report.probes.map { it.state }
        )
        assertTrue(report.allExistingLocksStale)
    }

    @Test
    fun `concurrent health checks do not corrupt state or throw`() {
        val (rootfs, lock) = rootfsWithLock()
        val inventory = FakeInventory(emptyList())
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val futures = (1..8).map {
            executor.submit {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(20) {
                        val report = safety(inventory).probe(rootfs, listOf(lockPath))
                        val state = report.probes.single().state
                        // Concurrent probes in the SAME JVM can overlap on the
                        // advisory fcntl lock: one thread's transient probe
                        // lock makes another see LIVE. That is conservative
                        // and must never be treated as a stale/delete signal.
                        // A real guest holder is a different process, so the
                        // production probe distinguishes it exactly.
                        if (state != DpkgLockSafety.LockState.STALE &&
                            state != DpkgLockSafety.LockState.LIVE
                        ) {
                            error("unexpected state $state")
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        failure.get()?.let { throw AssertionError("concurrent probe failed", it) }
        assertTrue("concurrent probes must never delete the lock", lock.exists())
    }
}
