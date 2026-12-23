package com.fem.linexa.data.resource

import com.fem.linexa.domain.resource.ProcMetricParsers

/**
 * SIGTERM only if [pid] is still the process the user saw: same kernel start
 * time and same UID, re-read immediately before signalling. Rows are samples
 * that can be seconds old, and Android recycles pids. Fails closed when the
 * identity was never recorded or cannot be read.
 */
fun ProcessSignals.terminateIfSameProcess(
    procFs: ProcFsReader,
    pid: Int,
    expectedStartTimeTicks: Long
): Boolean {
    if (pid <= 0 || expectedStartTimeTicks <= 0L || pid == procFs.selfPid()) return false
    val selfUid = procFs.selfUid() ?: return false
    val stat = procFs.readText(pid, "stat")?.let(ProcMetricParsers::pidStatSample) ?: return false
    if (stat.startTimeTicks != expectedStartTimeTicks) return false
    val uid = procFs.readText(pid, "status")?.let(ProcMetricParsers::statusUid) ?: return false
    return uid == selfUid && terminate(pid)
}
