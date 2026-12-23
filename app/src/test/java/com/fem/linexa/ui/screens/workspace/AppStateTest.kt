package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppInstallJobLifecycle
import com.fem.linexa.service.installer.PendingAppOperation
import com.fem.linexa.service.installer.PendingOperation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the mapper from (measured state, job, running terminal, pending
 * marker) to the combined [AppState] is pure and total.
 *
 * The tests pin the precedence the launcher depends on: an active job wins,
 * then a durable pending marker, then a live terminal, then a terminal job
 * result, and only then the measurement.
 */
class AppStateTest {

    private fun app() = LauncherApp(
        id = "builtin:python",
        name = "Python",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = "python3",
        installCommand = "apt-get install -y python3",
        removeCommand = "apt-get remove -y python3",
        verificationPackages = listOf("python3"),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private fun job(
        operation: AppInstallCoordinator.JobState.Operation =
            AppInstallCoordinator.JobState.Operation.INSTALL,
        phase: AppInstallCoordinator.JobState.Phase =
            AppInstallCoordinator.JobState.Phase.INSTALLING,
        result: AppInstallCoordinator.JobState.Result? = null,
        message: String? = null,
        output: String = ""
    ): AppInstallCoordinator.JobState {
        val started = AppInstallJobLifecycle.started("job-1", app(), operation)
        val phased = AppInstallJobLifecycle.withPhase(started, phase)
        val withOutput = if (output.isBlank()) {
            phased
        } else {
            AppInstallJobLifecycle.withOutput(phased, output)
        }
        return if (result == null) {
            withOutput
        } else {
            AppInstallJobLifecycle.finished(withOutput, result, message)
        }
    }

    private fun map(
        installed: AppInstallTracker.InstalledState = AppInstallTracker.InstalledState.UNKNOWN,
        job: AppInstallCoordinator.JobState? = null,
        runningTerminalId: String? = null,
        pending: PendingAppOperation? = null
    ): AppState = AppStates.map(
        installed = installed,
        job = job,
        runningTerminal = runningTerminalId?.let(::RunningTerminal),
        pending = pending
    )

    @Test
    fun `measured states map one to one without a job`() {
        assertEquals(
            AppState.Installed,
            map(AppInstallTracker.InstalledState.INSTALLED)
        )
        assertEquals(
            AppState.NotInstalled,
            map(AppInstallTracker.InstalledState.NOT_INSTALLED)
        )
        assertEquals(
            AppState.Unknown,
            map(AppInstallTracker.InstalledState.UNKNOWN)
        )
    }

    @Test
    fun `the model covers every requested lifecycle state`() {
        val states: List<AppState> = listOf(
            AppState.Unknown,
            AppState.NotInstalled,
            AppState.Installing(AppState.Phase.QUEUED, canCancel = true),
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            AppState.Verifying,
            AppState.Installed,
            AppState.Running("T1"),
            AppState.Failed("boom"),
            AppState.Cancelled("cancelled"),
            AppState.Interrupted,
            AppState.Updating(AppState.Phase.INSTALLING),
            AppState.Uninstalling
        )
        assertEquals("the matrix covers each state once", states.size, states.toSet().size)
    }

    @Test
    fun `a queued install can be cancelled until it produces output`() {
        assertEquals(
            AppState.Installing(AppState.Phase.QUEUED, canCancel = true),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(phase = AppInstallCoordinator.JobState.Phase.QUEUED)
            )
        )
        assertEquals(
            AppState.Installing(AppState.Phase.QUEUED, canCancel = false),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(
                    phase = AppInstallCoordinator.JobState.Phase.QUEUED,
                    output = "Reading package lists…"
                )
            )
        )
    }

    @Test
    fun `an active install maps to installing then verifying`() {
        assertEquals(
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            map(job = job(phase = AppInstallCoordinator.JobState.Phase.INSTALLING))
        )
        assertEquals(
            AppState.Verifying,
            map(job = job(phase = AppInstallCoordinator.JobState.Phase.VERIFYING))
        )
    }

    @Test
    fun `an active removal maps to uninstalling regardless of its phase`() {
        assertEquals(
            AppState.Uninstalling,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.REMOVE,
                    phase = AppInstallCoordinator.JobState.Phase.REMOVING
                )
            )
        )
    }

    @Test
    fun `a verified install wins over a stale not-installed measurement`() {
        assertEquals(
            AppState.Installed,
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(result = AppInstallCoordinator.JobState.Result.INSTALLED)
            )
        )
    }

    @Test
    fun `a verified removal wins over a stale installed measurement`() {
        assertEquals(
            AppState.NotInstalled,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(result = AppInstallCoordinator.JobState.Result.REMOVED)
            )
        )
    }

    @Test
    fun `a failed install is retryable and carries the manager message`() {
        assertEquals(
            AppState.Failed("partial install"),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(
                    result = AppInstallCoordinator.JobState.Result.FAILED,
                    message = "partial install"
                )
            )
        )
    }

    @Test
    fun `a failed removal keeps a measured installed app installed`() {
        assertEquals(
            AppState.Installed,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.REMOVE,
                    result = AppInstallCoordinator.JobState.Result.FAILED
                )
            )
        )
    }

    @Test
    fun `a cancelled install is explicit and never installed`() {
        assertEquals(
            AppState.Cancelled("Cancelled before output"),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(
                    result = AppInstallCoordinator.JobState.Result.CANCELLED,
                    message = "Cancelled before output"
                )
            )
        )
    }

    @Test
    fun `a cancelled removal of a measured installed app stays installed`() {
        assertEquals(
            AppState.Installed,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.REMOVE,
                    result = AppInstallCoordinator.JobState.Result.CANCELLED
                )
            )
        )
    }

    @Test
    fun `a pending marker maps to interrupted`() {
        assertEquals(
            AppState.Interrupted,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                pending = PendingAppOperation(
                    appId = "builtin:python",
                    operation = PendingOperation.INSTALL,
                    sinceEpochMs = 1L
                )
            )
        )
    }

    @Test
    fun `an active job outranks a pending marker and a running terminal`() {
        val active = job(phase = AppInstallCoordinator.JobState.Phase.INSTALLING)
        assertEquals(
            AppState.Installing(AppState.Phase.INSTALLING, canCancel = false),
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = active,
                runningTerminalId = "T1",
                pending = PendingAppOperation(
                    appId = "builtin:python",
                    operation = PendingOperation.INSTALL,
                    sinceEpochMs = 1L
                )
            )
        )
    }

    @Test
    fun `a pending marker outranks a running terminal`() {
        assertEquals(
            AppState.Interrupted,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                runningTerminalId = "T1",
                pending = PendingAppOperation(
                    appId = "builtin:python",
                    operation = PendingOperation.REMOVE,
                    sinceEpochMs = 1L
                )
            )
        )
    }

    @Test
    fun `a running terminal outranks the measurement and counts as installed`() {
        assertEquals(
            AppState.Running("T7"),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                runningTerminalId = "T7"
            )
        )
        assertTrue(
            "running is installed for action purposes",
            AppStatePolicy.isInstalled(map(runningTerminalId = "T7"))
        )
    }

    @Test
    fun `a running terminal outranks a finished install job`() {
        assertEquals(
            AppState.Running("T1"),
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(result = AppInstallCoordinator.JobState.Result.INSTALLED),
                runningTerminalId = "T1"
            )
        )
    }

    @Test
    fun `a running terminal outranks a finished removal job`() {
        assertEquals(
            AppState.Running("T1"),
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.REMOVE,
                    result = AppInstallCoordinator.JobState.Result.REMOVED
                ),
                runningTerminalId = "T1"
            )
        )
    }

    @Test
    fun `a running terminal outranks a failed install job`() {
        assertEquals(
            AppState.Running("T1"),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(
                    result = AppInstallCoordinator.JobState.Result.FAILED,
                    message = "partial install"
                ),
                runningTerminalId = "T1"
            )
        )
    }

    @Test
    fun `an active update maps to updating with its phase`() {
        assertEquals(
            AppState.Updating(AppState.Phase.QUEUED),
            map(
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    phase = AppInstallCoordinator.JobState.Phase.QUEUED
                )
            )
        )
        assertEquals(
            AppState.Updating(AppState.Phase.INSTALLING),
            map(
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    phase = AppInstallCoordinator.JobState.Phase.UPDATING
                )
            )
        )
        assertEquals(
            AppState.Updating(AppState.Phase.VERIFYING),
            map(
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    phase = AppInstallCoordinator.JobState.Phase.VERIFYING
                )
            )
        )
    }

    @Test
    fun `a verified update maps to installed`() {
        assertEquals(
            AppState.Installed,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    result = AppInstallCoordinator.JobState.Result.UPDATED
                )
            )
        )
    }

    @Test
    fun `a failed update keeps a measured installed app installed`() {
        assertEquals(
            AppState.Installed,
            map(
                installed = AppInstallTracker.InstalledState.INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    result = AppInstallCoordinator.JobState.Result.FAILED,
                    message = "version verification failed"
                )
            )
        )
    }

    @Test
    fun `a failed update surfaces when the app is not measured installed`() {
        assertEquals(
            AppState.Failed("version verification failed"),
            map(
                installed = AppInstallTracker.InstalledState.NOT_INSTALLED,
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    result = AppInstallCoordinator.JobState.Result.FAILED,
                    message = "version verification failed"
                )
            )
        )
    }

    @Test
    fun `every state is produced by at least one mapper input`() {
        val produced = listOf(
            map(AppInstallTracker.InstalledState.UNKNOWN),
            map(AppInstallTracker.InstalledState.NOT_INSTALLED),
            map(job = job(phase = AppInstallCoordinator.JobState.Phase.QUEUED)),
            map(job = job(phase = AppInstallCoordinator.JobState.Phase.INSTALLING)),
            map(job = job(phase = AppInstallCoordinator.JobState.Phase.VERIFYING)),
            map(AppInstallTracker.InstalledState.INSTALLED),
            map(runningTerminalId = "T1"),
            map(job = job(result = AppInstallCoordinator.JobState.Result.FAILED)),
            map(
                job = job(
                    result = AppInstallCoordinator.JobState.Result.CANCELLED,
                    message = null
                )
            ),
            map(
                pending = PendingAppOperation(
                    appId = "builtin:python",
                    operation = PendingOperation.INSTALL,
                    sinceEpochMs = 1L
                )
            ),
            map(
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.REMOVE,
                    phase = AppInstallCoordinator.JobState.Phase.REMOVING
                )
            ),
            map(
                job = job(
                    operation = AppInstallCoordinator.JobState.Operation.UPDATE,
                    phase = AppInstallCoordinator.JobState.Phase.QUEUED
                )
            )
        ).toSet()
        assertEquals(
            "every state the mapper can produce (install, update, remove, pending, running)",
            12,
            produced.size
        )
    }
}
