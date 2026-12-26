package com.fem.linexa.ui.screens.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.launcher.AppLaunchProfile
import com.fem.linexa.domain.launcher.AppRunSettings
import com.fem.linexa.domain.launcher.AppRunSettingsDraft
import com.fem.linexa.domain.launcher.AppRunSettingsRules
import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.launcher.LauncherApps
import com.fem.linexa.domain.launcher.LauncherSecurity
import com.fem.linexa.domain.terminal.TerminalWindowIdentity
import com.fem.linexa.domain.terminal.TerminalWindowIdentityRegistry
import com.fem.linexa.data.Workspace
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.commands.QuickDistroKeys
import com.fem.linexa.service.installer.AppInstallCoordinator
import com.fem.linexa.service.installer.AppPendingMarkerStore
import com.fem.linexa.service.installer.AppVersionVerifier
import com.fem.linexa.service.installer.PendingAppOperation
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.pty.PtySession
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The App Launcher's ViewModel (App Launcher redesign): the app corpus from the
 * resolved catalog, measured install states, one-tap install/uninstall through
 * the screen-independent [AppInstallCoordinator], and app launching.
 *
 * ## Tap semantics (the launcher's contract)
 *
 *  - **Installed app with a launch command** → opens a NEW terminal session in
 *    the workspace and runs the launch command there (the same tier the
 *    Commands grid uses: package commands stay inline, interactive tools get a
 *    real pty). The one-shot `launchedTerminal` carries the id for the overlay
 *    to focus — published only after the command was written, so the overlay
 *    never opens onto a session that received nothing.
 *  - **Installed app with NO launch command** → opens NO terminal at all.
 *    [AppLaunchState.NoLaunchAction] is published and the UI routes the tap to
 *    the app's details/actions surface; the user may then choose Commands or a
 *    terminal deliberately. Guessing a command (or opening an empty shell) is
 *  what removed.
 *  - **Not-installed app** → the UI confirms, then [install] runs in the
 *    background; the user stays on the launcher.
 *  - **Unknown state** → tapping opens the app's action sheet (the grid's
 *    context menu), which offers Install with its measured state, never a
 *    guessed one.
 *
 * ## Separation of duties
 *
 * Install-state MEASUREMENT lives in [AppInstallTracker] (a peer ViewModel the
 * screen wires); this class only reads its flow so the launcher's list state
 * stays single-sourced. Nothing here fabricates states: `apps` carries exactly
 * what [LauncherApps.fromCatalog] derived.
 */
@HiltViewModel
class AppLauncherViewModel @Inject constructor(
    private val quickCommandsResolver: QuickCommandsResolver,
    private val coordinator: AppInstallCoordinator,
    private val windowIdentities: TerminalWindowIdentityRegistry,
    private val pendingMarkers: AppPendingMarkerStore,
    private val workspaceRepository: WorkspaceRepository,
    /** the real `--version` probe behind the installed-version row. */
    private val versionVerifier: AppVersionVerifier
) : ViewModel() {

    companion object {
        private const val TAG = "AppLauncherViewModel"

        /** Run-state key prefix for app-launch operations (namespaced away from shortcut ids). */
        const val LAUNCH_KEY_PREFIX = "applaunch:"

        /** Synthetic window identity for the terminal menu's Root shell action. */
        const val ROOT_SHELL_APP_ID = "linexa:root-shell"

        /** Synthetic window identity for the optional normal-user (linexa) shell. */
        const val NORMAL_USER_SHELL_APP_ID = "linexa:normal-user-shell"

        private const val PTY_ATTEMPTS = 20
        private const val PTY_RETRY_MS = 100L
    }

    /** One app row: the app plus everything the tile renders measured at runtime. */
    data class AppRow(
        val app: LauncherApp,
        val installed: AppInstallTracker.InstalledState,
        /**
         * the stored per-app experimental tmux request, shown as the
         * agent sheet's initial toggle state. Only this boolean leaves the
         * repository; the attribute map (and any decrypted env value) never
         * enters the UI model.
         */
        val keepSessionAlive: Boolean = false
    )

    data class LauncherState(
        /** The app corpus in catalog order (empty before the catalog resolves). */
        val apps: List<AppRow> = emptyList(),
        /**
         * True once the corpus was resolved from the catalog at least once.
         *
         * An empty [apps] list is ambiguous on its own: a workspace that
         * declares no applications is a valid catalog result, while a
         * workspace whose catalog has not been resolved yet is still loading.
         * The app-detail destination distinguishes those states through this
         * flag instead of guessing from the list size.
         */
        val catalogReady: Boolean = false,
        /** Live install/uninstall jobs for THIS workspace, for the indicator area. */
        val jobs: List<AppInstallCoordinator.JobState> = emptyList(),
        /**
         * durable markers left by an operation whose process died.
         * Their presence (with no active job) maps to [AppState.Interrupted]
         * until the tracker's probe resolves them.
         */
        val pending: Map<String, PendingAppOperation> = emptyMap(),
        /**
         * appId → representative live terminal id, derived from the
         * terminal identity registry plus the runtime's per-terminal state.
         * Only `Starting`/`Running` terminals appear; a closed, stopped or
         * errored terminal drops out, returning the app to its measured state.
         */
        val running: Map<String, String> = emptyMap()
    )

    private val _state = MutableStateFlow(LauncherState())
    val state: StateFlow<LauncherState> = _state.asStateFlow()

    /** Run states for app launches (Opening/Launched/Failed), keyed by app id. */
    private val _launchStates = MutableStateFlow<Map<String, AppLaunchState>>(emptyMap())
    val launchStates: StateFlow<Map<String, AppLaunchState>> = _launchStates.asStateFlow()

    /** One-shot: the terminal session an app launch opened, for the overlay to focus. */
    private val _launchedTerminal = MutableStateFlow<String?>(null)
    val launchedTerminal: StateFlow<String?> = _launchedTerminal.asStateFlow()

    /**
     * 2026-11-13: the explicit Root shell action's state (opened from the
     * terminal's Recent Sessions menu since). Separate from the per-app
     * map because it has no catalog tile; the terminal surface shows its
     * failure reason instead of silently logging it.
     */
    private val _rootShellState = MutableStateFlow<AppLaunchState>(AppLaunchState.Idle)
    val rootShellState: StateFlow<AppLaunchState> = _rootShellState.asStateFlow()

    private var rootShellJob: Job? = null

    /**
     * Optional normal-user (`linexa`) shell action state. Root is the default
     * terminal identity; this explicit menu action is the only UI path that
     * opens the preserved UID-1000 account.
     */
    private val _normalShellState = MutableStateFlow<AppLaunchState>(AppLaunchState.Idle)
    val normalShellState: StateFlow<AppLaunchState> = _normalShellState.asStateFlow()

    private var normalShellJob: Job? = null

    private var binder: RuntimeBinder? = null
    private var workspaceId: String? = null
    private var distroKey: String? = null
    private var distroVersion: String? = null

    /**
     * One in-flight launch PER app id. A rapid double-tap on the same app is
     * ignored (it cannot open two windows or write the command twice), while
     * different apps may open their own independent windows concurrently.
     */
    private val launchJobs = mutableMapOf<String, Job>()

    /** The most recent install-state map measured by the tracker (kept in sync by [adoptStates]). */
    private var installStates: Map<String, AppInstallTracker.InstalledState> = emptyMap()

    /**
     * the workspace's revealed attribute snapshot, used ONLY to derive
     * the `keepSessionAlive` boolean for the agent sheet. The map itself never
     * leaves this ViewModel; launch-time profile reads still happen fresh
     * inside [launch].
     */
    private var launchAttributes: Map<String, String> = emptyMap()
    private var launchObserver: Job? = null
    private var launchWorkspace: String? = null

    fun attach(wsId: String, runtimeBinder: RuntimeBinder) {
        val same = workspaceId == wsId && runtimeBinder === binder
        workspaceId = wsId
        binder = runtimeBinder
        coordinator.attachBinder(runtimeBinder)
        if (!same) {
            _state.value = LauncherState()
            installStates = emptyMap()
        }
        observeJobs()
        observePendingMarkers()
        observeRunningTerminals()
        observeLaunchAttributes()
    }

    /**
     * the idempotent attach used by BOTH Apps surfaces.
     *
     * The Apps tab used to own the whole attach sequence (runtime + distro
     * resolution) because it was the only consumer. The app-detail
     * destination is now a second consumer, and a process-restored detail
     * screen can compose before (or without) the grid ever doing it. Sharing
     * this helper keeps the two entry points on the same resolved catalog
     * branch: the detail page must never show a different app corpus from the
     * tile that opened it.
     *
     * Attaching the same workspace+binder twice is safe. [setDistro] returns
     * early on an unchanged identity, so the explicit `reloadApps` for an
     * unresolved catalog is what covers the empty-distro case (`setDistro(null,
     * null)` would otherwise never load).
     */
    fun attachWorkspace(workspace: Workspace, runtimeBinder: RuntimeBinder) {
        attach(workspace.id, runtimeBinder)
        setDistro(
            QuickDistroKeys.distroKey(
                declaredDistroId = workspace.distroCode,
                catalogId = workspace.distroId,
                probedName = workspace.distroName
            ),
            QuickDistroKeys.versionKey(
                declaredVersion = workspace.distroVersion,
                persistedVersion = workspace.distroVersion
            )
        )
        if (!_state.value.catalogReady) reloadApps()
    }

    /** The workspace's distro identity, for resolving the catalog branch. */
    fun setDistro(key: String?, version: String?) {
        if (key == distroKey && version == distroVersion) return
        distroKey = key
        distroVersion = version
        reloadApps()
    }

    /** Resolves the app corpus from the catalog (pure) and publishes it. */
    fun reloadApps() {
        val apps = LauncherApps.fromCatalog(
            quickCommandsResolver.resolve(distroKey, distroVersion)
        )
        _state.update {
            it.copy(
                catalogReady = true,
                apps = apps.map { app ->
                    AppRow(app, stateOf(app), keepSessionAliveOf(app))
                }
            )
        }
    }

    /**
     * loads the workspace attributes once so each agent row can show
     * its stored experimental tmux choice. The full map stays private; only
     * the derived boolean reaches [LauncherState].
     */
    private fun observeLaunchAttributes() {
        val ws = workspaceId ?: return
        if (launchWorkspace == ws && launchObserver?.isActive == true) return
        launchObserver?.cancel()
        launchWorkspace = ws
        launchAttributes = emptyMap()
        launchObserver = viewModelScope.launch {
            val attributes = try {
                workspaceRepository.getById(ws)?.attributes.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "Could not read the workspace's launch attributes", e)
                emptyMap()
            }
            if (workspaceId != ws) return@launch
            launchAttributes = attributes
            refreshKeepSessionAlive()
        }
    }

    private fun keepSessionAliveOf(app: LauncherApp): Boolean =
        AppLaunchProfile.fromAttributes(launchAttributes, app.id).keepSessionAlive

    /** Re-derives only the toggle bits; install/job/running state is untouched. */
    private fun refreshKeepSessionAlive() {
        _state.update { current ->
            current.copy(
                apps = current.apps.map {
                    it.copy(keepSessionAlive = keepSessionAliveOf(it.app))
                }
            )
        }
    }

    /**
     * the run-settings editor's initial state.
     *
     * Only env NAMES leave the repository. A stored value never enters the
     * returned object, and an unreadable ciphertext is reported by name so the
     * editor preserves it instead of replacing it with an empty value.
     */
    suspend fun readRunSettings(app: LauncherApp): AppRunSettings {
        val ws = workspaceId ?: return AppRunSettings()
        val attributes = try {
            workspaceRepository.getById(ws)?.attributes.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Could not read run settings for '${app.id}'", e)
            emptyMap()
        }
        return AppRunSettings.fromAttributes(attributes, app.id)
    }

    /** The suggested isolated folder for [app] (`~/projects/<slug>`). */
    fun suggestedRunDirectory(app: LauncherApp): String =
        AppLaunchProfile.isolatedWorkingDirectory(app)

    /**
     * persists the editor's changes atomically.
     *
     * The save re-validates every rule the form enforces. Stored env values the
     * editor did not touch are preserved; values typed here go through the
     * repository's secret envelope like every other app env value.
     */
    suspend fun saveRunSettings(
        app: LauncherApp,
        draft: AppRunSettingsDraft
    ): RunSettingsOutcome {
        val ws = workspaceId ?: return RunSettingsOutcome.NO_WORKSPACE
        val trimmedCwd = draft.cwd.trim()
        if (trimmedCwd.isNotEmpty() &&
            AppRunSettingsRules.cwdProblem(trimmedCwd) != null
        ) {
            return RunSettingsOutcome.INVALID
        }
        if (AppRunSettingsRules.argsProblem(draft.argsText)) {
            return RunSettingsOutcome.INVALID
        }
        for ((name, value) in draft.envWrites) {
            if (AppRunSettingsRules.envNameProblem(name, emptyList()) != null) {
                return RunSettingsOutcome.INVALID
            }
            if (AppRunSettingsRules.envValueProblem(value) != null) {
                return RunSettingsOutcome.INVALID
            }
        }
        return try {
            val row = workspaceRepository.mutate(ws) { current ->
                val profile = AppLaunchProfile.fromAttributes(current.attributes, app.id)
                current.copy(
                    attributes = AppLaunchProfile.applyEditorChanges(
                        attributes = current.attributes,
                        appId = app.id,
                        draft = draft,
                        keepSessionAlive = profile.keepSessionAlive
                    )
                )
            } ?: return RunSettingsOutcome.NO_WORKSPACE
            if (workspaceId == ws) {
                launchAttributes = row.attributes
                refreshKeepSessionAlive()
            }
            RunSettingsOutcome.SAVED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Could not save run settings for '${app.id}'", e)
            RunSettingsOutcome.FAILED
        }
    }

    /**
     * measures the version an INSTALLED app's own executable reports.
     *
     * This delegates to [AppVersionVerifier]: `command -v <exe>` then
     * `<exe> --version`, with the executable taken from the catalog's launch
     * command. Null means "not measured" for every honest failure — no
     * executable declared, executable missing, non-zero exit, unparseable
     * output, or no attached workspace. The caller renders that as "Unknown";
     * it must never fall back to a catalog-supplied number.
     */
    suspend fun measureInstalledVersion(app: LauncherApp): String? {
        val runtime = binder ?: return null
        val ws = workspaceId ?: return null
        return try {
            when (val measurement = versionVerifier.measure(runtime, ws, app)) {
                is AppVersionVerifier.Measurement.Measured -> measurement.version.toString()
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Could not measure the version of '${app.id}'", e)
            null
        }
    }

    /**
     * "Reset to defaults": removes this app's launch profile and every
     * stored env entry. An unreadable ciphertext is removed too, because the
     * user asked for the reset explicitly and confirmed it.
     */
    suspend fun resetRunSettings(app: LauncherApp): RunSettingsOutcome {
        val ws = workspaceId ?: return RunSettingsOutcome.NO_WORKSPACE
        return try {
            val row = workspaceRepository.mutate(ws) { current ->
                current.copy(
                    attributes = AppLaunchProfile.clearProfile(current.attributes, app.id)
                )
            } ?: return RunSettingsOutcome.NO_WORKSPACE
            if (workspaceId == ws) {
                launchAttributes = row.attributes
                refreshKeepSessionAlive()
            }
            RunSettingsOutcome.SAVED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Could not reset run settings for '${app.id}'", e)
            RunSettingsOutcome.FAILED
        }
    }

    /** Adopts a re-measured install-state map from the tracker. */
    fun adoptStates(states: Map<String, AppInstallTracker.InstalledState>) {
        installStates = states
        _state.update { current ->
            current.copy(apps = current.apps.map { it.copy(installed = states[it.app.id] ?: AppInstallTracker.InstalledState.UNKNOWN) })
        }
    }

    /**
     * Adopts live coordinator jobs for this workspace (the indicator area's
     * data). Re-subscribes when the workspace changes — the old guard returned
     * early forever, so a new workspace kept showing nothing.
     */
    private fun observeJobs() {
        val ws = workspaceId ?: return
        if (jobsWorkspace == ws && jobsObserver?.isActive == true) return
        jobsObserver?.cancel()
        jobsWorkspace = ws
        jobsObserver = viewModelScope.launch {
            coordinator.jobs.collect { jobs ->
                val mine = jobs.filterKeys { it.startsWith("$ws::") }
                    .map { it.value }
                    .sortedWith(
                        compareByDescending<AppInstallCoordinator.JobState> { it.isActive }
                            .thenBy { it.app.name }
                    )
                _state.update { it.copy(jobs = mine) }
            }
        }
    }

    private var jobsObserver: Job? = null
    private var jobsWorkspace: String? = null

    /**
     * observes the durable `app.pending` attribute for this workspace.
     * The marker is written by [AppInstallCoordinator] before a package
     * command starts; if the process dies, this flow still emits it after the
     * restart and the tile renders [AppState.Interrupted] instead of Unknown.
     */
    private fun observePendingMarkers() {
        val ws = workspaceId ?: return
        if (pendingWorkspace == ws && pendingObserver?.isActive == true) return
        pendingObserver?.cancel()
        pendingWorkspace = ws
        pendingObserver = viewModelScope.launch {
            pendingMarkers.observe(ws).collect { markers ->
                _state.update { it.copy(pending = markers) }
            }
        }
    }

    private var pendingObserver: Job? = null
    private var pendingWorkspace: String? = null

    /**
     * observes the runtime's per-terminal lifecycle together with the
     * identity registry. Identities say WHICH app opened a terminal; the
     * runtime's [com.fem.linexa.domain.runtime.TerminalState] says whether that
     * terminal's process is alive. [AppRunningTracker] joins the two and keeps
     * only `Starting`/`Running`, so a close/stop/exit removes the app from the
     * map and the tile falls back to its measured Installed state.
     */
    private fun observeRunningTerminals() {
        val ws = workspaceId ?: return
        val b = binder ?: return
        if (runningWorkspace == ws && runningBinder === b && runningObserver?.isActive == true) return
        runningObserver?.cancel()
        runningWorkspace = ws
        runningBinder = b
        runningObserver = viewModelScope.launch {
            combine(b.terminalStates, windowIdentities.revision) { states, _ ->
                AppRunningTracker.map(
                    identities = windowIdentities.snapshot(ws),
                    terminalStates = states[ws].orEmpty()
                )
            }.collect { running ->
                _state.update { it.copy(running = running) }
            }
        }
    }

    private var runningObserver: Job? = null
    private var runningWorkspace: String? = null
    private var runningBinder: RuntimeBinder? = null

    fun detach() {
        binder = null
        workspaceId = null
        jobsObserver?.cancel()
        jobsObserver = null
        jobsWorkspace = null
        pendingObserver?.cancel()
        pendingObserver = null
        pendingWorkspace = null
        runningObserver?.cancel()
        runningObserver = null
        runningWorkspace = null
        runningBinder = null
        launchJobs.values.forEach { it.cancel() }
        launchJobs.clear()
        rootShellJob?.cancel()
        rootShellJob = null
        _rootShellState.value = AppLaunchState.Idle
        normalShellJob?.cancel()
        normalShellJob = null
        _normalShellState.value = AppLaunchState.Idle
        _state.value = LauncherState()
        _launchStates.value = emptyMap()
        _launchedTerminal.value = null
    }

    // ── one-tap install / uninstall ──────────────────────────────────────────

    /**
     * Starts the background install of [app] (post-confirmation). The
     * coordinator owns the job; the tracker re-measures when it finishes.
     *
     * Guarded by [AppStatePolicy.canStartInstall] on the combined [AppStates]
     * value: an installed/running app, any in-flight operation, or a pending
     * reconciliation never starts another package operation.
     */
    fun install(app: LauncherApp) {
        val ws = workspaceId ?: return
        val job = jobOf(app.id)
        val installed = installStates[app.id] ?: AppInstallTracker.InstalledState.UNKNOWN
        val pending = _state.value.pending[app.id]
        val runningTerminal = _state.value.running[app.id]?.let(::RunningTerminal)
        if (!AppStatePolicy.canStartInstall(AppStates.map(installed, job, runningTerminal, pending = pending))) return
        if (coordinator.isJobActive(ws, app.id)) return
        coordinator.install(ws, app)
    }

    /**
     * Starts the background uninstall of [app] (post-confirmation).
     *
     *  guard: [AppStatePolicy.canUninstall] rejects an app with a live
     * session even if a stale confirmation dialog is still open, so removing
     * packages can never race a running terminal.
     */
    fun uninstall(app: LauncherApp) {
        val ws = workspaceId ?: return
        if (coordinator.isJobActive(ws, app.id)) return
        val state = AppStates.map(
            installed = installStates[app.id] ?: AppInstallTracker.InstalledState.UNKNOWN,
            job = jobOf(app.id),
            runningTerminal = _state.value.running[app.id]?.let(::RunningTerminal),
            pending = _state.value.pending[app.id]
        )
        if (!AppStatePolicy.canUninstall(state)) return
        coordinator.remove(ws, app)
    }

    /** The current workspace's job for [appId], if any. */
    private fun jobOf(appId: String): AppInstallCoordinator.JobState? =
        _state.value.jobs.firstOrNull { it.app.id == appId }

    /** Dismisses a finished job's indicator row. */
    fun dismissJob(app: LauncherApp) {
        val ws = workspaceId ?: return
        coordinator.dismiss(ws, app.id)
    }

    /** Cancels [app]'s job where technically safe (see [AppInstallCoordinator.cancelIfSafe]). */
    fun cancelJob(app: LauncherApp) {
        val ws = workspaceId ?: return
        coordinator.cancelIfSafe(ws, app.id)
    }

    // ── app launching ───────────────────────────────────────────────────────

    /**
     * Launches [app] in a NEW terminal session of the workspace.
     *
     * The session comes from the existing terminal infrastructure
     * ([RuntimeBinder.openTerminal] / [RuntimeBinder.openRootTerminal]) — the
     * same hop the Commands grid's leaf launch uses, so session ids are
     * allocated by the one manager that never re-opens a live session. A tap is
     * serialized per app id: a double tap cannot open two sessions, while two
     * different apps open two independent windows.
     *
     * The app's own catalog identity (name/icon/launch command) is recorded
     * against the allocated terminal id BEFORE the pty is awaited, so the
     * desktop title and overview card carry the app identity from their first
     * frame. A launch that never reaches a usable pty closes the session it
     * opened and reports failure rather than leaking an orphan shell.
     */
    fun launch(
        app: LauncherApp,
        isolatedWorkingDirectory: Boolean = false,
        /**
         * the agent sheet's experimental tmux choice. `null` means
         * "no explicit choice" — the stored profile is used unchanged. A
         * non-null value is persisted to this app's profile and applied to
         * this launch, so a sheet that simply reopens cannot silently flip a
         * stored preference off.
         */
        keepSessionAlive: Boolean? = null
    ) {
        val b = binder ?: run {
            Logger.w(TAG, "launch('${app.id}') ignored: no binder attached")
            return
        }
        val ws = workspaceId ?: return
        if (launchJobs[app.id]?.isActive == true) {
            Logger.d(TAG, "launch('${app.id}') ignored: this app is already launching")
            return
        }
        val key = app.id
        launchJobs[key] = viewModelScope.launch {
            try {
                _launchStates.update { it + (key to AppLaunchState.Opening) }
                // read the workspace's revealed attributes at launch
                // time. The decrypted env values never enter the screen's UI
                // model; the profile lives only for this launch. A repository
                // failure is a refusal, never a launch with partial settings.
                val attributes = try {
                    workspaceRepository.getById(ws)?.attributes.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.e(TAG, "launch('${app.id}') could not read its launch profile", e)
                    _launchStates.update {
                        it + (key to AppLaunchState.Failed("Could not read the app's launch settings"))
                    }
                    return@launch
                }
                val profile = AppLaunchProfile.fromAttributes(attributes, app.id)
                // persist an explicit sheet choice before launching.
                // `mutate` is the atomic read-transform-write path and can
                // also REMOVE the key when the toggle is turned off (a merge
                // write could only add it). The in-memory override still
                // applies for this launch if the write fails: a preference
                // failure must not make the app unlaunchable.
                val effectiveProfile = if (
                    keepSessionAlive != null && keepSessionAlive != profile.keepSessionAlive
                ) {
                    val updated = profile.copy(keepSessionAlive = keepSessionAlive)
                    try {
                        val row = workspaceRepository.mutate(ws) { current ->
                            current.copy(
                                // Narrow write: an unrelated toggle must never
                                // drop an env value the profile could not read.
                                attributes = AppLaunchProfile.withKeepSessionAlive(
                                    current.attributes,
                                    app.id,
                                    keepSessionAlive
                                )
                            )
                        }
                        if (row != null && workspaceId == ws) {
                            launchAttributes = row.attributes
                            refreshKeepSessionAlive()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Logger.e(
                            TAG,
                            "launch('${app.id}') could not persist keepSessionAlive; using it for this launch",
                            e
                        )
                    }
                    updated
                } else {
                    profile
                }
                // 's isolated-cwd request is the explicit override; a
                // malformed cwd/env/args refuses the launch BEFORE a pty is
                // allocated.
                val resolved = when (val resolution = AppLaunchProfile.resolve(
                    app = app,
                    profile = effectiveProfile,
                    isolatedWorkingDirectory = isolatedWorkingDirectory
                )) {
                    is AppLaunchProfile.Resolution.Ready -> resolution
                    AppLaunchProfile.Resolution.NoCommand -> {
                        // a catalog app may have no executable launch entry. Opening
                        // a pty would show an empty shell and report a successful launch;
                        // neither is true. Publish the explicit state and stop before any
                        // session is allocated. The UI opens the details/actions surface
                        // for this same case, so the user still has a deliberate path.
                        Logger.i(TAG, "launch('${app.id}') has no launch command; no terminal opened")
                        _launchStates.update { it + (key to AppLaunchState.NoLaunchAction) }
                        return@launch
                    }
                    is AppLaunchProfile.Resolution.Invalid -> {
                        Logger.w(TAG, "launch('${app.id}') refused: ${resolution.reason}")
                        _launchStates.update { it + (key to AppLaunchState.Failed(resolution.reason)) }
                        return@launch
                    }
                }
                val identity = TerminalWindowIdentity(
                    title = app.name,
                    appId = app.id,
                    iconKey = app.iconKey,
                    // Window identity uses the SAME resolution as the tile, so the
                    // desktop title's glyph and the launcher badge can never disagree.
                    iconRes = LauncherIconCatalog.resolve(app).drawableRes,
                    command = resolved.command
                )
                openTerminalForLaunch(
                    binder = b,
                    ws = ws,
                    asRoot = resolved.asRoot,
                    identity = identity,
                    command = resolved.command,
                    label = "App '${app.name}'",
                    persistenceRequest = resolved.keepSessionAlive
                ) { state -> _launchStates.update { it + (key to state) } }
            } finally {
                launchJobs.remove(key)
            }
        }
    }

    /**
     * 2026-11-13: opens an explicit root-emulated terminal from the terminal's
     * Recent Sessions menu (formerly an Apps toolbar button). Root
     * Shell is the interactive counterpart of the guest `sudo` bridge: both
     * use the runtime's `-0` launch, never a fake uid change in the caller's
     * session.
     *
     * [title] is supplied by the composable so the window title is localized.
     */
    fun launchRootShell(title: String) {
        val b = binder ?: run {
            Logger.w(TAG, "Root shell ignored: no binder attached")
            _rootShellState.value = AppLaunchState.Failed("The runtime is not connected yet")
            return
        }
        val ws = workspaceId ?: run {
            _rootShellState.value = AppLaunchState.Failed("No workspace is attached")
            return
        }
        if (rootShellJob?.isActive == true) {
            Logger.d(TAG, "Root shell ignored: a launch is already in flight")
            return
        }
        val identity = TerminalWindowIdentity(
            title = title,
            appId = ROOT_SHELL_APP_ID,
            iconKey = "terminal",
            iconRes = WorkspaceShortcuts.iconFor("terminal"),
            command = null
        )
        _rootShellState.value = AppLaunchState.Opening
        rootShellJob = viewModelScope.launch {
            openTerminalForLaunch(
                binder = b,
                ws = ws,
                asRoot = true,
                identity = identity,
                command = null,
                label = "Root shell",
                persistenceRequest = false
            ) { state -> _rootShellState.value = state }
        }
    }

    /**
     * Root-first (2026-12-23): explicit OPTIONAL normal-user (`linexa`)
     * terminal from the Recent Sessions menu. Default terminals are always
     * guest root; this path calls the runtime's explicit `--change-id` launch
     * so the preserved normal account stays genuinely available.
     */
    fun launchNormalUserShell(title: String) {
        val b = binder ?: run {
            Logger.w(TAG, "Normal user shell ignored: no binder attached")
            _normalShellState.value = AppLaunchState.Failed("The runtime is not connected yet")
            return
        }
        val ws = workspaceId ?: run {
            _normalShellState.value = AppLaunchState.Failed("No workspace is attached")
            return
        }
        if (normalShellJob?.isActive == true) {
            Logger.d(TAG, "Normal user shell ignored: a launch is already in flight")
            return
        }
        val identity = TerminalWindowIdentity(
            title = title,
            appId = NORMAL_USER_SHELL_APP_ID,
            iconKey = "terminal",
            iconRes = WorkspaceShortcuts.iconFor("terminal"),
            command = null
        )
        _normalShellState.value = AppLaunchState.Opening
        normalShellJob = viewModelScope.launch {
            openTerminalForLaunch(
                binder = b,
                ws = ws,
                asRoot = false,
                normalUser = true,
                identity = identity,
                command = null,
                label = "Normal user shell",
                persistenceRequest = false
            ) { state -> _normalShellState.value = state }
        }
    }

    /**
     * Shared terminal-launch choreography for a catalog app, Root Shell, and
     * the optional Normal user shell. Publishes [AppLaunchState] through
     * [onState]; [label] only shapes the diagnostic log.
     */
    private suspend fun openTerminalForLaunch(
        binder: RuntimeBinder,
        ws: String,
        asRoot: Boolean,
        normalUser: Boolean = false,
        identity: TerminalWindowIdentity,
        command: String?,
        label: String,
        persistenceRequest: Boolean,
        onState: (AppLaunchState) -> Unit
    ) {
        var openedTerminalId: String? = null
        var handedOff = false
        try {
            val terminalId = when {
                normalUser -> binder.openNormalUserTerminal(ws, persistenceRequest = persistenceRequest)
                asRoot -> binder.openRootTerminal(ws, persistenceRequest = persistenceRequest)
                else -> binder.openTerminal(ws, persistenceRequest = persistenceRequest)
            }
            openedTerminalId = terminalId
            windowIdentities.record(ws, terminalId, identity)
            val pty = awaitPty(ws, terminalId)
            if (pty == null) {
                Logger.e(TAG, "Opened $ws/$terminalId but its pty never resolved")
                windowIdentities.remove(ws, terminalId)
                runCatching { binder.closeTerminal(ws, terminalId) }
                onState(AppLaunchState.Failed("Terminal session did not start"))
                return
            }
            // Root Shell intentionally passes null here (the interactive shell
            // IS the launch); catalog apps never reach this method without a
            // command because launch() refuses them above.
            command?.let { pty.write(it + "\n") }
            handedOff = true
            Logger.i(TAG, "$label sent to terminal $ws/$terminalId")
            onState(AppLaunchState.Launched(terminalId))
            _launchedTerminal.value = terminalId
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to launch $label", e)
            val failedTerminalId = openedTerminalId
            if (!handedOff && failedTerminalId != null) {
                windowIdentities.remove(ws, failedTerminalId)
                runCatching { binder.closeTerminal(ws, failedTerminalId) }
            }
            onState(
                when (e) {
                    // both caps are typed outcomes; the launcher
                    // must explain which budget was hit, not show an English
                    // exception string.
                    is com.fem.linexa.domain.runtime.TerminalLimitReachedException ->
                        AppLaunchState.CapReached(e.limit)
                    is com.fem.linexa.domain.runtime.GlobalTerminalLimitReachedException ->
                        AppLaunchState.CapReached(e.limit, global = true)
                    else ->
                        AppLaunchState.Failed(e.message ?: "Could not open a terminal")
                }
            )
        }
    }

    /** Consumes the one-shot launched-terminal id once the UI focused it. */
    fun consumeLaunchedTerminal() {
        _launchedTerminal.value = null
    }

    /**
     * whether this app currently owns a live terminal session in this
     * workspace. The uninstall dialog uses this to warn that removing the
     * packages may break the running session. The check is derived from the
     * identity registry plus the runtime pty, never from a remembered
     * `Launched` state alone: a terminal that has already exited must not keep
     * producing a stale warning, and an app launched before the registry was
     * populated is still found by its pty.
     */
    fun hasLiveSession(appId: String): Boolean {
        val ws = workspaceId ?: return false
        val b = binder ?: return false
        return windowIdentities.snapshot(ws).any { (terminalId, identity) ->
            identity.appId == appId &&
                b.getPtySession(ws, terminalId)?.isAlive == true
        }
    }

    /**
     * Consumes a successful root-shell launch after the terminal surface
     * focused its window. Keeps a [AppLaunchState.Failed] visible until the
     * user dismisses it, so a refusal is never swallowed.
     */
    fun consumeRootShellState() {
        if (_rootShellState.value is AppLaunchState.Launched) {
            _rootShellState.value = AppLaunchState.Idle
        }
    }

    /** Dismisses a failed root-shell launch's visible reason. */
    fun dismissRootShellError() {
        if (_rootShellState.value is AppLaunchState.Failed) {
            _rootShellState.value = AppLaunchState.Idle
        }
    }

    /** Consumes a successful optional normal-user shell launch. */
    fun consumeNormalShellState() {
        if (_normalShellState.value is AppLaunchState.Launched) {
            _normalShellState.value = AppLaunchState.Idle
        }
    }

    /** Dismisses a failed optional normal-user shell launch's reason. */
    fun dismissNormalShellError() {
        if (_normalShellState.value is AppLaunchState.Failed) {
            _normalShellState.value = AppLaunchState.Idle
        }
    }

    /**
     * Requests the app's launch command edit — the context menu's "Edit
     * command" action.
     *
     * Editing a CATALOG app's launch command would mutate project data on the
     * fly, which nothing in this app does (the catalog is the app's own
     * declaration). The honest equivalent the launcher offers: saving the
     * edited command as the workspace's own custom command — the same store
     * the Commands grid's Edit writes to.
     */
    fun editCommandFor(app: LauncherApp): LauncherEditRequest =
        LauncherEditRequest(
            appId = app.id,
            appName = app.name,
            initialCommand = app.launchCommand ?: ""
        )

    /** One "edit command" request for the screen's dialog. */
    data class LauncherEditRequest(
        val appId: String,
        val appName: String,
        val initialCommand: String
    )

    /**
     * Requests an Android home-screen shortcut for [app] — the context menu's
     * "Add to home screen" action. The screen layer owns the platform
     * [android.content.pm.ShortcutManager] call (needs a Context + the
     * workspace's deep-link intent); this layer only emits the request
     * object so it stays testable.
     */
    fun requestHomeShortcut(app: LauncherApp): HomeShortcutRequest =
        HomeShortcutRequest(
            appId = app.id,
            appName = app.name,
            launchCommand = app.launchCommand
        )

    /** One "add to home screen" request for the screen's platform call. */
    data class HomeShortcutRequest(
        val appId: String,
        val appName: String,
        val launchCommand: String?
    )

    /** Clears a terminal launch's settled state (the tile's dismiss). */
    fun clearLaunchState(appId: String) {
        _launchStates.update { it - appId }
    }

    private suspend fun awaitPty(workspaceId: String, terminalId: String): PtySession? {
        var attempts = 0
        var pty = binder?.getPtySession(workspaceId, terminalId)
        while (pty == null && attempts < PTY_ATTEMPTS) {
            delay(PTY_RETRY_MS)
            attempts++
            pty = binder?.getPtySession(workspaceId, terminalId)
        }
        return pty
    }

    private fun stateOf(app: LauncherApp): AppInstallTracker.InstalledState =
        installStates[app.id] ?: AppInstallTracker.InstalledState.UNKNOWN

    override fun onCleared() {
        launchJobs.values.forEach { it.cancel() }
        launchJobs.clear()
        jobsObserver?.cancel()
        pendingObserver?.cancel()
        super.onCleared()
    }
}

/** Terminal-launch states for one app, mirroring the Commands grid's contract. */
sealed interface AppLaunchState {
    data object Idle : AppLaunchState
    data object Opening : AppLaunchState
    data class Launched(val terminalId: String) : AppLaunchState
    data class Failed(val reason: String) : AppLaunchState

    /**
     * a terminal cap refused this launch, so no session was
     * allocated and no command ran. [limit] is the cap that was hit and
     * [global] distinguishes the all-workspaces ceiling from the current
     * workspace's setting; the UI picks the matching localized explanation.
     */
    data class CapReached(val limit: Int, val global: Boolean = false) : AppLaunchState

    /**
     * the app has no executable launch command, so no terminal was
     * opened and nothing ran. The UI shows the localized explanation and the
     * app's details/actions surface; this state never represents a launch.
     */
    data object NoLaunchAction : AppLaunchState
}

/** the outcome of a run-settings write or reset. */
enum class RunSettingsOutcome {
    SAVED,
    NO_WORKSPACE,
    INVALID,
    FAILED
}
