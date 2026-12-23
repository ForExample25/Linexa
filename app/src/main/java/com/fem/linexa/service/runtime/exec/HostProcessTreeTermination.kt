package com.fem.linexa.service.runtime.exec

import android.system.Os
import android.system.OsConstants
import com.fem.linexa.core.filesystem.ProcessSignal
import com.fem.linexa.core.filesystem.ProcessSignalSender
import com.fem.linexa.core.filesystem.ProcessTreeTerminator
import com.fem.linexa.core.filesystem.captureProcessIdentity
import com.fem.linexa.core.logging.Logger

/**
 * Production [ProcessTermination]: reuses the component-scoped
 * `ProcessTreeContainment` model (identity snapshot, SIGTERM, grace, SIGKILL,
 * verified gone) instead of signalling only the direct child.
 *
 * That distinction is the whole point for PRoot: its tracees are separate
 * host processes and survive a SIGKILL to the PRoot host. A timed-out smoke
 * test must not leave a guest shell or package-manager probe running.
 *
 * Kept in its own file so plain JVM tests of [DefaultProcessRunner] never load
 * `android.system.Os`; they inject a fake [ProcessTermination].
 */
internal class HostProcessTreeTermination : ProcessTermination {

    override fun terminate(process: Process): Boolean {
        val identity = captureProcessIdentity(process)
        if (identity == null) {
            Logger.w(
                TAG,
                "no /proc identity for ${process}; killing the direct child only (tree unconfirmed)"
            )
            process.destroyForcibly()
            return false
        }
        val report = terminator().terminate(listOf(identity))
        if (!report.confirmed) {
            Logger.w(
                TAG,
                "process tree still alive after containment: survivors=${report.survivors}"
            )
            process.destroyForcibly()
        }
        return report.confirmed
    }

    private fun terminator(): ProcessTreeTerminator = terminator ?: ProcessTreeTerminator(
        expectedUid = runCatching { android.os.Process.myUid() }.getOrNull(),
        sender = ProcessSignalSender { target, signal ->
            try {
                Os.kill(
                    target,
                    if (signal == ProcessSignal.TERM) OsConstants.SIGTERM else OsConstants.SIGKILL
                )
                true
            } catch (e: Exception) {
                // ESRCH is normal after a race; the poll decides.
                Logger.w(TAG, "containment signal $signal to $target failed: ${e.message}")
                false
            }
        },
        selfPid = runCatching { android.os.Process.myPid() }.getOrNull()
    ).also { terminator = it }

    private var terminator: ProcessTreeTerminator? = null

    private companion object {
        const val TAG = "ProcessRunner"
    }
}
