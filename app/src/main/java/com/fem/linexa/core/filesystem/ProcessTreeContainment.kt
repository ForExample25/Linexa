package com.fem.linexa.core.filesystem

import com.fem.linexa.core.logging.Logger
import java.io.File

/**
 * Result of reading one `/proc` file.
 *
 * A missing file means the process vanished between listing and reading; a
 * present-but-unreadable file is an incomplete observation and must never be
 * mistaken for "gone".
 */
internal sealed class ProcFileRead {
    data class Text(val value: String) : ProcFileRead()
    object Missing : ProcFileRead()
    object Unreadable : ProcFileRead()
}

internal fun readProcFile(file: File): ProcFileRead = try {
    ProcFileRead.Text(file.readText())
} catch (_: Exception) {
    if (file.exists()) ProcFileRead.Unreadable else ProcFileRead.Missing
}

/**
 * One row of the `/proc` process table.
 *
 * [startTimeTicks] is field 22 of `/proc/<pid>/stat` (kernel start time). A
 * PID is never an identity on its own: Android recycles PIDs aggressively, so
 * a signal is only safe while the start time still matches the value captured
 * when the process was observed.
 */
data class ProcessTreeEntry(
    val pid: Int,
    val parentPid: Int,
    val processGroupId: Int,
    val startTimeTicks: Long,
    val state: Char,
    /**
     * `TracerPid` from `/proc/<pid>/status`, or 0 when the process is not
     * traced. PRoot traces every guest process, so this relation survives a
     * `setsid` + reparent: the tracee's parent is init and its process group
     * is its own, but its tracer is still the PRoot host.
     */
    val tracerPid: Int = 0,
    /**
     * Effective UID from `/proc/<pid>/status`. Null only on rows built by
     * callers that did not read status (e.g. [ProcessTableReader.readEntry]);
     * a full [ProcessTableReader.read] always fills it.
     */
    val uid: Int? = null
) {
    /** A zombie has already exited; signalling it would be a no-op on a recycled PID. */
    val isLive: Boolean get() = state != 'Z'
}

/**
 * An immutable snapshot of the own-UID-visible `/proc` table.
 *
 * ## Why a snapshot
 *
 * Component ownership must be decided in one pass and **before** anything is
 * signalled. Once a PRoot host is killed its tracees are reparented to init;
 * a later PPID walk can no longer find them. The snapshot is therefore the
 * authoritative membership list for one termination operation.
 *
 * [complete] is false when any row could not be read (unreadable `/proc`,
 * unparseable stat, missing `Uid`/`TracerPid`). [unresolvedPids] names those
 * rows. A failed scan is never evidence that a process is gone.
 */
class ProcessTable internal constructor(
    private val entries: Map<Int, ProcessTreeEntry>,
    val complete: Boolean = true,
    val unresolvedPids: Set<Int> = emptySet()
) {

    fun entry(pid: Int): ProcessTreeEntry? = entries[pid]

    /** Every parsed row, including zombies. */
    fun allEntries(): Collection<ProcessTreeEntry> = entries.values

    /**
     * True when a live process still names [pid] as its parent or kernel
     * tracer. Such a process must not be signalled before its dependents.
     */
    fun hasLiveDependent(pid: Int): Boolean =
        entries.values.any { it.isLive && (it.parentPid == pid || it.tracerPid == pid) }

    /** Every live descendant of [rootPid], breadth-first, never including the root. */
    fun descendantsOf(rootPid: Int): List<ProcessTreeEntry> {
        val childrenByParent = entries.values.filter { it.isLive }.groupBy { it.parentPid }
        val result = ArrayList<ProcessTreeEntry>()
        val seen = HashSet<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(rootPid)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            childrenByParent[current].orEmpty().forEach { child ->
                if (seen.add(child.pid)) {
                    result += child
                    queue.add(child.pid)
                }
            }
        }
        return result
    }

    /**
     * Every live member of [processGroupId].
     *
     * Used as a hardening layer when the root is a session/group leader
     * (`pgid == pid`, e.g. a PTY child): a member that double-forks and is
     * reparented stays in the group, so the group is still addressable after
     * the PPID chain is broken.
     */
    fun membersOfGroup(processGroupId: Int): List<ProcessTreeEntry> =
        entries.values.filter { it.isLive && it.processGroupId == processGroupId }

    /**
     * Every live process whose kernel tracer is one of [tracers].
     *
     * The third ownership relation, after the parent tree and the process
     * group. PRoot is the tracer of every guest process, so a tracee that
     * called `setsid`, reparented to init and now leads its own group is
     * still addressable while the PRoot host lives. A tracer that already
     * died clears `TracerPid` in the kernel, so this relation cannot recover
     * that case — see the residual-risk note on [ProcessTreeTerminator].
     */
    fun traceesOf(tracers: Set<Int>): List<ProcessTreeEntry> {
        if (tracers.isEmpty()) return emptyList()
        return entries.values.filter { it.isLive && it.tracerPid > 0 && it.tracerPid in tracers }
    }
}

/**
 * Reads and parses `/proc` without depending on `android.os.Process`.
 *
 * Kept as a pure object so the whole ownership model is testable against a
 * fake `/proc` root on the JVM.
 */
object ProcessTableReader {

    /**
     * Reads one complete snapshot. Every visible row must expose a readable
     * `stat` and `status` with `Uid` and `TracerPid`; any row that cannot be
     * read marks the snapshot incomplete and is listed in
     * [ProcessTable.unresolvedPids].
     */
    fun read(procRoot: File = File("/proc")): ProcessTable {
        val entries = HashMap<Int, ProcessTreeEntry>()
        val unresolved = LinkedHashSet<Int>()
        val dirs = procRoot.listFiles { file -> file.name.isNotEmpty() && file.name.all(Char::isDigit) }
            ?: return ProcessTable(entries, complete = false, unresolvedPids = emptySet())
        dirs.forEach { dir ->
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid <= 0) return@forEach
            val stat = when (val read = readProcFile(File(dir, "stat"))) {
                is ProcFileRead.Text -> read.value
                is ProcFileRead.Missing -> return@forEach
                is ProcFileRead.Unreadable -> {
                    unresolved += pid
                    return@forEach
                }
            }
            val parsed = parse(pid, stat)
            if (parsed == null) {
                unresolved += pid
                return@forEach
            }
            val status = when (val read = readProcFile(File(dir, "status"))) {
                is ProcFileRead.Text -> read.value
                is ProcFileRead.Missing -> return@forEach
                is ProcFileRead.Unreadable -> {
                    unresolved += pid
                    return@forEach
                }
            }
            val uid = statusField(status, "Uid")?.split(WHITESPACE)?.firstOrNull()?.toIntOrNull()
            val tracer = statusField(status, "TracerPid")?.toIntOrNull()
            if (uid == null || tracer == null) {
                unresolved += pid
                return@forEach
            }
            entries[pid] = parsed.copy(uid = uid, tracerPid = tracer)
        }
        return ProcessTable(entries, complete = unresolved.isEmpty(), unresolvedPids = unresolved)
    }

    fun readEntry(pid: Int, procRoot: File = File("/proc")): ProcessTreeEntry? {
        if (pid <= 0) return null
        val stat = (readProcFile(File(procRoot, "$pid/stat")) as? ProcFileRead.Text)?.value ?: return null
        return parse(pid, stat)
    }

    /**
     * Parses `/proc/<pid>/stat`. `comm` (field 2) may contain spaces and
     * parentheses, so every later field is indexed from the **last** `)`:
     * index 0 = state (field 3), index 1 = ppid (field 4),
     * index 2 = pgrp (field 5), index 19 = starttime (field 22).
     */
    internal fun parse(pid: Int, stat: String): ProcessTreeEntry? {
        val close = stat.lastIndexOf(')')
        if (close < 0 || close + 1 >= stat.length) return null
        val fields = stat.substring(close + 1).trim()
            .split(WHITESPACE)
            .filter { it.isNotEmpty() }
        val state = fields.getOrNull(0)?.firstOrNull() ?: return null
        val parentPid = fields.getOrNull(1)?.toIntOrNull() ?: return null
        val processGroupId = fields.getOrNull(2)?.toIntOrNull() ?: return null
        val startTimeTicks = fields.getOrNull(19)?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return ProcessTreeEntry(pid, parentPid, processGroupId, startTimeTicks, state)
    }

    private val WHITESPACE = Regex("\\s+")
}

/**
 * Reads one `name: value` field from `/proc/<pid>/status`, or null when the
 * file is unreadable or the field is absent. Used for `TracerPid` and `Uid`.
 */
internal fun readStatusField(pid: Int, name: String, procRoot: File): String? {
    val status = (readProcFile(File(procRoot, "$pid/status")) as? ProcFileRead.Text)?.value ?: return null
    return statusField(status, name)
}

internal fun statusField(status: String, name: String): String? =
    status.lineSequence()
        .firstOrNull { it.startsWith("$name:") }
        ?.substringAfter(':')
        ?.trim()

/** Outcome of one component termination. */
data class ProcessTreeTerminationReport(
    /** Processes in the target set (roots + descendants + group members + tracees). */
    val targets: Int,
    /** Successful SIGTERM sends. */
    val signalled: Int,
    /** Successful SIGKILL sends during escalation. */
    val escalated: Int,
    /** PIDs still alive and start-time-identical after the hard limit. */
    val survivors: List<Int>,
    /**
     * PIDs whose ownership or liveness could not be established: unreadable
     * rows, UID mismatch, missing/incomplete identity, or unverifiable rows.
     */
    val unresolved: List<Int> = emptyList(),
    /** False when any snapshot used for a decision or confirmation was incomplete. */
    val scansComplete: Boolean = true
) {
    /** True only when every target is confirmed gone or reused with complete scans. */
    val confirmed: Boolean get() = scansComplete && unresolved.isEmpty() && survivors.isEmpty()
}

/**
 * Terminates exactly one component's process tree — never a workspace.
 *
 * ## Contract
 *
 * 1. **Fail-closed observation.** A process is gone only when a fresh,
 *    complete scan shows it absent, a zombie, or start-time-reused. An
 *    unreadable `/proc` row, missing `Uid`/`TracerPid`, UID mismatch, or
 *    incomplete root identity is unresolved and never counts as success.
 * 2. **Snapshot before signalling.** The tree is computed while the root is
 *    still alive; PRoot's tracees are ordinary children of the PRoot host, so
 *    the PPID chain identifies them. After the host dies the chain is broken.
 * 3. **Identity, not PID.** Every member carries its start time; a member
 *    whose `/proc/<pid>/stat` start time changed (PID reuse) is never
 *    signalled, and counts as already gone.
 * 4. **UID guard.** Only own-UID processes are signalled.
 * 5. **Tracee-first termination.** Only targets with no live dependents
 *    (fresh `PPid` or `TracerPid` relation) receive a signal. The table is
 *    rescanned between stages and after each pass, adding descendants, root
 *    group members and `TracerPid`-closed tracees, and a root is rechecked
 *    with a fresh complete scan immediately before it is signalled. A PRoot
 *    host is never signalled while a tracee remains.
 * 6. **Verified termination.** SIGTERM, bounded grace, SIGKILL, bounded hard
 *    limit, then a final identity check. Success is only reported when every
 *    scan was complete, nothing is unresolved, and the target set is
 *    confirmed gone.
 *
 * ## Residual risk
 *
 * `TracerPid` is cleared by the kernel when the tracer exits. A tracee that
 * was forked and detached after the last complete observation cannot be
 * identified by user space; this is why an incomplete scan aborts rather
 * than guessing, and why the process is never reported confirmed.
 *
 * All platform interaction is injected so the model is asserted on the JVM
 * with a fake `/proc` and a recording sender.
 */
class ProcessTreeTerminator(
    private val expectedUid: Int?,
    private val sender: ProcessSignalSender,
    private val procRoot: File = File("/proc"),
    // Grace/hard-limit deadlines are relative durations. The default is
    // monotonic so a wall-clock step (NTP/manual) cannot shorten the TERM
    // grace window or extend the post-SIGKILL wait; injected fake clocks in
    // tests keep their own millisecond base.
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val selfPid: Int? = null
) {

    fun terminate(
        roots: List<ProcessIdentity>,
        graceMs: Long = DEFAULT_GRACE_MS,
        hardLimitMs: Long = DEFAULT_HARD_LIMIT_MS
    ): ProcessTreeTerminationReport {
        val targets = LinkedHashMap<Int, ProcessIdentity>()
        val unresolved = LinkedHashSet<Int>()
        var scansComplete = true
        var signalled = 0
        var escalated = 0

        fun report(survivors: List<Int> = emptyList()): ProcessTreeTerminationReport =
            ProcessTreeTerminationReport(
                targets = targets.size,
                signalled = signalled,
                escalated = escalated,
                survivors = survivors,
                unresolved = unresolved.toList(),
                scansComplete = scansComplete
            )

        fun accept(table: ProcessTable): Boolean {
            if (table.complete) return true
            scansComplete = false
            unresolved += table.unresolvedPids
            return false
        }

        // One snapshot decides membership for the whole operation. Root
        // identity is checked inside that snapshot, so there is no window
        // between an "is it alive?" probe and the tree read.
        val initial = ProcessTableReader.read(procRoot)
        if (!accept(initial)) {
            Logger.w(
                TAG,
                "containment: initial /proc scan incomplete (unresolved=${initial.unresolvedPids}); refusing to signal"
            )
            return report()
        }

        val liveRoots = ArrayList<ProcessIdentity>()
        for (root in roots) {
            if (!root.isComplete) {
                scansComplete = false
                if (root.pid > 0) unresolved += root.pid
                Logger.w(TAG, "containment: incomplete root identity pid=${root.pid} start=${root.startTimeTicks}")
                continue
            }
            val entry = initial.entry(root.pid) ?: continue
            if (entry.startTimeTicks != root.startTimeTicks) continue
            if (!entry.isLive) continue
            if (expectedUid != null && entry.uid != expectedUid) {
                unresolved += root.pid
                continue
            }
            liveRoots += root
            addTarget(targets, entry)
        }
        if (liveRoots.isEmpty()) {
            return report()
        }
        expandTargets(initial, targets, liveRoots)
        if (targets.isEmpty()) {
            return report()
        }

        Logger.i(
            TAG,
            "containment: terminating ${targets.size} process(es) " +
                "roots=${liveRoots.joinToString { "${it.pid}@${it.startTimeTicks}" }}"
        )

        val rootPids = liveRoots.map { it.pid }.toSet()
        val termSent = HashSet<Int>()
        val killSent = HashSet<Int>()
        var table = initial

        // SIGTERM stage. Signal only childless nodes, rescan after each pass,
        // and add anything newly visible (descendants, group members, tracees).
        while (true) {
            val candidates = leafTargets(table, targets, termSent)
            if (candidates.isEmpty()) break
            var progressed = false
            for (identity in candidates) {
                when (val outcome = signalLeaf(identity, ProcessSignal.TERM, table, rootPids, termSent)) {
                    SignalOutcome.SIGNALLED -> {
                        termSent += identity.pid
                        signalled++
                        progressed = true
                    }
                    SignalOutcome.UNRESOLVED -> unresolved += identity.pid
                    SignalOutcome.UNREADABLE -> {
                        unresolved += identity.pid
                        scansComplete = false
                    }
                    SignalOutcome.SCAN_INCOMPLETE -> {
                        scansComplete = false
                        Logger.w(TAG, "containment: /proc scan incomplete during SIGTERM; refusing further signals")
                        return report()
                    }
                    SignalOutcome.BLOCKED -> Unit
                    SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> termSent += identity.pid
                }
            }
            val next = ProcessTableReader.read(procRoot)
            if (!accept(next)) {
                Logger.w(TAG, "containment: /proc scan incomplete during SIGTERM; refusing further signals")
                return report()
            }
            table = next
            expandTargets(table, targets, liveRoots)
            if (allGone(table, targets)) {
                Logger.i(TAG, "containment: component tree gone after SIGTERM (targets=${targets.size})")
                return report()
            }
            if (!progressed) break
        }

        // Grace window: keep rescanning so late tracees are included, then
        // confirm with a fresh complete scan before escalating.
        val graceDeadline = clockMs() + graceMs.coerceAtLeast(0)
        while (clockMs() < graceDeadline) {
            sleep(pollIntervalMs)
            val next = ProcessTableReader.read(procRoot)
            if (!accept(next)) {
                Logger.w(TAG, "containment: /proc scan incomplete while awaiting SIGTERM; refusing further signals")
                return report()
            }
            table = next
            expandTargets(table, targets, liveRoots)
            for (identity in leafTargets(table, targets, termSent)) {
                when (val outcome = signalLeaf(identity, ProcessSignal.TERM, table, rootPids, termSent)) {
                    SignalOutcome.SIGNALLED -> {
                        termSent += identity.pid
                        signalled++
                    }
                    SignalOutcome.UNRESOLVED -> unresolved += identity.pid
                    SignalOutcome.UNREADABLE -> {
                        unresolved += identity.pid
                        scansComplete = false
                    }
                    SignalOutcome.SCAN_INCOMPLETE -> {
                        scansComplete = false
                        return report()
                    }
                    SignalOutcome.BLOCKED -> Unit
                    SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> termSent += identity.pid
                }
            }
            if (allGone(table, targets)) {
                Logger.i(TAG, "containment: component tree gone after SIGTERM (targets=${targets.size})")
                return report()
            }
        }

        // SIGKILL stage. Nodes discovered after the grace window receive one
        // TERM before KILL; nodes that already ignored TERM are killed directly.
        val hardDeadline = clockMs() + hardLimitMs.coerceAtLeast(0)
        while (true) {
            val candidates = leafTargets(table, targets, killSent)
            if (candidates.isEmpty()) break
            var progressed = false
            for (identity in candidates) {
                if (identity.pid !in termSent) {
                    when (val outcome = signalLeaf(identity, ProcessSignal.TERM, table, rootPids, termSent)) {
                        SignalOutcome.SIGNALLED -> {
                            termSent += identity.pid
                            signalled++
                            progressed = true
                        }
                        SignalOutcome.UNRESOLVED -> {
                            unresolved += identity.pid
                            continue
                        }
                        SignalOutcome.UNREADABLE -> {
                            unresolved += identity.pid
                            scansComplete = false
                            continue
                        }
                        SignalOutcome.SCAN_INCOMPLETE -> {
                            scansComplete = false
                            Logger.w(TAG, "containment: /proc scan incomplete during SIGKILL; refusing further signals")
                            return report()
                        }
                        SignalOutcome.BLOCKED -> continue
                        SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> {
                            termSent += identity.pid
                            continue
                        }
                    }
                }
                when (val outcome = signalLeaf(identity, ProcessSignal.KILL, table, rootPids, killSent)) {
                    SignalOutcome.SIGNALLED -> {
                        killSent += identity.pid
                        escalated++
                        progressed = true
                    }
                    SignalOutcome.UNRESOLVED -> unresolved += identity.pid
                    SignalOutcome.UNREADABLE -> {
                        unresolved += identity.pid
                        scansComplete = false
                    }
                    SignalOutcome.SCAN_INCOMPLETE -> {
                        scansComplete = false
                        Logger.w(TAG, "containment: /proc scan incomplete during SIGKILL; refusing further signals")
                        return report()
                    }
                    SignalOutcome.BLOCKED -> Unit
                    SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> killSent += identity.pid
                }
            }
            val next = ProcessTableReader.read(procRoot)
            if (!accept(next)) {
                Logger.w(TAG, "containment: /proc scan incomplete during SIGKILL; refusing further signals")
                return report()
            }
            table = next
            expandTargets(table, targets, liveRoots)
            if (allGone(table, targets)) {
                Logger.i(TAG, "containment: component tree gone after SIGKILL (targets=${targets.size})")
                return report()
            }
            if (!progressed) break
        }

        // Bounded wait for SIGKILL, still rescanning for late tracees.
        while (clockMs() < hardDeadline) {
            sleep(pollIntervalMs)
            val next = ProcessTableReader.read(procRoot)
            if (!accept(next)) {
                Logger.w(TAG, "containment: /proc scan incomplete while awaiting SIGKILL; refusing further signals")
                return report()
            }
            table = next
            expandTargets(table, targets, liveRoots)
            for (identity in leafTargets(table, targets, killSent)) {
                if (identity.pid !in termSent) {
                    when (val outcome = signalLeaf(identity, ProcessSignal.TERM, table, rootPids, termSent)) {
                        SignalOutcome.SIGNALLED -> {
                            termSent += identity.pid
                            signalled++
                        }
                        SignalOutcome.UNRESOLVED -> {
                            unresolved += identity.pid
                            continue
                        }
                        SignalOutcome.UNREADABLE -> {
                            unresolved += identity.pid
                            scansComplete = false
                            continue
                        }
                        SignalOutcome.SCAN_INCOMPLETE -> {
                            scansComplete = false
                            return report()
                        }
                        SignalOutcome.BLOCKED -> continue
                        SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> {
                            termSent += identity.pid
                            continue
                        }
                    }
                }
                when (val outcome = signalLeaf(identity, ProcessSignal.KILL, table, rootPids, killSent)) {
                    SignalOutcome.SIGNALLED -> {
                        killSent += identity.pid
                        escalated++
                    }
                    SignalOutcome.UNRESOLVED -> unresolved += identity.pid
                    SignalOutcome.UNREADABLE -> {
                        unresolved += identity.pid
                        scansComplete = false
                    }
                    SignalOutcome.SCAN_INCOMPLETE -> {
                        scansComplete = false
                        return report()
                    }
                    SignalOutcome.BLOCKED -> Unit
                    SignalOutcome.GONE, SignalOutcome.SEND_FAILED -> killSent += identity.pid
                }
            }
            if (allGone(table, targets)) {
                Logger.i(TAG, "containment: component tree gone after SIGKILL (targets=${targets.size})")
                return report()
            }
        }

        val survivors = liveSurvivors(table, targets)
        Logger.e(
            TAG,
            "containment FAILED: still alive after SIGKILL: $survivors unresolved=${unresolved.toList()}"
        )
        return report(survivors)
    }

    private enum class SignalOutcome {
        SIGNALLED,
        GONE,
        BLOCKED,
        UNRESOLVED,
        UNREADABLE,
        SEND_FAILED,
        SCAN_INCOMPLETE
    }

    private sealed class ProbeResult {
        data class Alive(val entry: ProcessTreeEntry) : ProbeResult()
        object Gone : ProbeResult()
        data class ForeignUid(val uid: Int) : ProbeResult()
        object Unreadable : ProbeResult()
    }

    /**
     * Re-verifies one target immediately before a signal. Any unreadable
     * field is unresolved; a vanished, zombie, or reused process is gone.
     * A root additionally gets a fresh full-table check for live dependents.
     */
    private fun signalLeaf(
        identity: ProcessIdentity,
        signal: ProcessSignal,
        table: ProcessTable,
        rootPids: Set<Int>,
        sent: Set<Int>
    ): SignalOutcome {
        if (!table.hasLiveDependent(identity.pid)) {
            // Proceed only when the leaf check passed for this snapshot.
        } else {
            return SignalOutcome.BLOCKED
        }
        var current = table
        if (identity.pid in rootPids) {
            // A PRoot host must never be signalled while a tracee is live.
            val fresh = ProcessTableReader.read(procRoot)
            if (!fresh.complete) return SignalOutcome.SCAN_INCOMPLETE
            if (fresh.hasLiveDependent(identity.pid)) return SignalOutcome.BLOCKED
            current = fresh
        }
        return when (val probe = probe(identity.pid)) {
            ProbeResult.Gone -> SignalOutcome.GONE
            ProbeResult.Unreadable -> SignalOutcome.UNREADABLE
            is ProbeResult.ForeignUid -> SignalOutcome.UNRESOLVED
            is ProbeResult.Alive -> {
                if (probe.entry.startTimeTicks != identity.startTimeTicks) {
                    return SignalOutcome.GONE
                }
                if (identity.pid in rootPids && current.hasLiveDependent(identity.pid)) {
                    return SignalOutcome.BLOCKED
                }
                if (sent.contains(identity.pid)) return SignalOutcome.BLOCKED
                if (sender.send(identity.pid, signal)) {
                    SignalOutcome.SIGNALLED
                } else {
                    SignalOutcome.SEND_FAILED
                }
            }
        }
    }

    /**
     * Fresh single-PID read of `stat` and `status`, failing closed on any
     * unreadable field. UID mismatch is a complete observation (the process
     * is simply not ours) but stays unresolved for confirmation.
     */
    private fun probe(pid: Int): ProbeResult {
        if (pid <= 0) return ProbeResult.Gone
        val stat = when (val read = readProcFile(File(procRoot, "$pid/stat"))) {
            is ProcFileRead.Text -> read.value
            is ProcFileRead.Missing -> return ProbeResult.Gone
            is ProcFileRead.Unreadable -> return ProbeResult.Unreadable
        }
        val entry = ProcessTableReader.parse(pid, stat) ?: return ProbeResult.Unreadable
        if (!entry.isLive) return ProbeResult.Gone
        val status = when (val read = readProcFile(File(procRoot, "$pid/status"))) {
            is ProcFileRead.Text -> read.value
            is ProcFileRead.Missing -> return ProbeResult.Gone
            is ProcFileRead.Unreadable -> return ProbeResult.Unreadable
        }
        val uid = statusField(status, "Uid")?.split(WHITESPACE)?.firstOrNull()?.toIntOrNull()
            ?: return ProbeResult.Unreadable
        if (expectedUid != null && uid != expectedUid) return ProbeResult.ForeignUid(uid)
        return ProbeResult.Alive(entry.copy(uid = uid))
    }

    /**
     * Adds [entry] to [targets] unless it is dead, invalid, or the process
     * running this termination. Returns true only when the entry was new.
     */
    private fun addTarget(targets: MutableMap<Int, ProcessIdentity>, entry: ProcessTreeEntry): Boolean {
        if (!entry.isLive) return false
        if (entry.pid <= 0) return false
        if (selfPid != null && entry.pid == selfPid) return false
        return targets.putIfAbsent(
            entry.pid,
            ProcessIdentity(entry.pid, entry.startTimeTicks, entry.processGroupId)
        ) == null
    }

    private fun isLiveMatch(table: ProcessTable, identity: ProcessIdentity): Boolean {
        val entry = table.entry(identity.pid) ?: return false
        return entry.isLive && entry.startTimeTicks == identity.startTimeTicks
    }

    /** Targets with no live dependent in [table] and not yet signalled for this stage. */
    private fun leafTargets(
        table: ProcessTable,
        targets: Map<Int, ProcessIdentity>,
        sent: Set<Int>
    ): List<ProcessIdentity> = targets.values.filter { identity ->
        identity.pid !in sent &&
            isLiveMatch(table, identity) &&
            !table.hasLiveDependent(identity.pid)
    }

    private fun allGone(table: ProcessTable, targets: Map<Int, ProcessIdentity>): Boolean =
        targets.values.none { isLiveMatch(table, it) }

    private fun liveSurvivors(table: ProcessTable, targets: Map<Int, ProcessIdentity>): List<Int> =
        targets.values
            .filter { isLiveMatch(table, it) }
            .map { it.pid }

    /**
     * Expands [targets] to a fixed point from a fresh snapshot: live
     * descendants of live targets, group members of live roots, and the
     * kernel-tracer closure of every live target.
     */
    private fun expandTargets(
        table: ProcessTable,
        targets: MutableMap<Int, ProcessIdentity>,
        roots: List<ProcessIdentity>
    ) {
        var changed: Boolean
        do {
            changed = false
            val liveTargets = targets.values.filter { isLiveMatch(table, it) }
            for (identity in liveTargets) {
                table.descendantsOf(identity.pid).forEach { entry ->
                    if (addTarget(targets, entry)) changed = true
                }
            }
            for (root in roots) {
                val entry = table.entry(root.pid) ?: continue
                if (!entry.isLive || entry.startTimeTicks != root.startTimeTicks) continue
                root.processGroupId
                    ?.takeIf { it > 1 && it == root.pid }
                    ?.let { group ->
                        table.membersOfGroup(group).forEach { member ->
                            if (addTarget(targets, member)) changed = true
                        }
                    }
            }
            if (addTraceeClosure(table, targets) > 0) changed = true
        } while (changed)
    }

    /**
     * Closes [targets] over the kernel tracer relation to a fixed point and
     * returns how many entries this added.
     *
     * Only live identity-matching targets seed the frontier; a tracee that
     * itself traces (nested PRoot) extends the frontier, while an
     * already-present member is never expanded twice.
     */
    private fun addTraceeClosure(
        table: ProcessTable,
        targets: MutableMap<Int, ProcessIdentity>
    ): Int {
        var frontier = targets.values
            .filter { isLiveMatch(table, it) }
            .map { it.pid }
            .toSet()
        var added = 0
        while (frontier.isNotEmpty()) {
            val next = LinkedHashSet<Int>()
            table.traceesOf(frontier).forEach { entry ->
                if (addTarget(targets, entry)) {
                    added++
                    next += entry.pid
                }
            }
            frontier = next
        }
        return added
    }

    companion object {
        private const val TAG = "ProcessContainment"
        const val DEFAULT_GRACE_MS = 3_000L
        const val DEFAULT_HARD_LIMIT_MS = 10_000L
        private const val DEFAULT_POLL_INTERVAL_MS = 100L
        private val WHITESPACE = Regex("\\s+")
    }
}

/**
 * Captures the identity of a freshly started [Process] for later containment.
 *
 * Returns null when the host PID cannot be read or `/proc/<pid>/stat` is
 * unavailable; callers must then treat the identity as unknown (fail closed)
 * and never fall back to a workspace sweep.
 */
internal fun captureProcessIdentity(
    process: Process,
    procRoot: File = File("/proc")
): ProcessIdentity? {
    val pid = processHostPid(process) ?: return null
    val entry = ProcessTableReader.readEntry(pid, procRoot) ?: return null
    return ProcessIdentity(
        pid = pid,
        startTimeTicks = entry.startTimeTicks,
        processGroupId = entry.processGroupId
    )
}
