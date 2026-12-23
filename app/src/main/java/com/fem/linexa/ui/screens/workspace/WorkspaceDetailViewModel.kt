package com.fem.linexa.ui.screens.workspace

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.core.logging.DiagnosticLogManager
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.data.AndroidCapabilityStateProvider
import com.fem.linexa.data.Feature
import com.fem.linexa.data.Workspace
import com.fem.linexa.data.WorkspaceContent
import com.fem.linexa.data.WorkspaceFeatureResolution
import com.fem.linexa.domain.commands.CustomCommand
import com.fem.linexa.domain.commands.CustomCommandsCodec
import com.fem.linexa.domain.commands.CustomCommandsStore
import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.domain.workspace.NetworkSettings
import com.fem.linexa.domain.workspace.WorkspaceLaunchValidator
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceReadiness
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.access.FeatureToggleGovernance
import com.fem.linexa.domain.workspace.access.ProfileResolutionResult
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.domain.settings.SettingsRepository
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.commands.QuickDistroKeys
import com.fem.linexa.service.distro.DownloadService
import com.fem.linexa.service.importservice.ImportService
import com.fem.linexa.service.rootfs.WorkspaceRootFsMetadata
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.installer.RootFsCapabilityProbe
import com.fem.linexa.domain.runtime.FEATURE_DESKTOP
import com.fem.linexa.service.runtime.features.DesktopRunMode
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.service.workspace.WorkspaceDeleter
import com.fem.linexa.ui.screens.desktop.DesktopVncAuthProvisioner
import com.fem.linexa.ui.theme.LinexaColors
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * ViewModel for the workspace detail screen (WorkspaceScreen / WorkspaceNavGraph).
 *
 * Replaces FakeData lookups with real repository data and extension-point-
 * sourced shortcuts/features (audit fix).
 *
 * Workspace validation gate fix: this is the one place every route under
 * `workspace/{id}` passes through (Shortcuts/Features/Settings/Terminal/
 * Desktop all live inside the nested graph this drives — see
 * WorkspaceNavGraph), so it's the natural chokepoint to ask "is this
 * workspace actually usable?" before showing any of those tabs.
 * [WorkspaceLaunchValidator] answers that; a non-Ready result now produces
 * [WorkspaceDetailUiState.Blocked] instead of [WorkspaceDetailUiState.Success],
 * and this class exposes [retry]/[delete] for the UI that state renders.
 * Uses `observeById` (not a one-shot `getById`) so a successful Retry is
 * reflected here automatically, without re-navigating.
 */
@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class WorkspaceDetailViewModel @Inject constructor(
    application: Application,
    savedStateHandle: SavedStateHandle,
    private val repository: WorkspaceRepository,
    private val fileManager: WorkspaceFileManager,
    private val launchValidator: WorkspaceLaunchValidator,
    private val bootstrapManager: BootstrapManager,
    private val diagnosticLogManager: DiagnosticLogManager,
    private val runtimeTrace: RuntimeTrace,
    private val settingsRepository: SettingsRepository,
    private val workspaceDeleter: WorkspaceDeleter,
    /**
     * the installed image's own declaration, read from the workspace's
     * persisted `config.yaml`. Fail-open by contract (returns null for absent,
     * unreadable or invalid), which is exactly the input
     * [WorkspaceShortcuts.declaredShortcut] maps to cards.
     */
    private val rootFsMetadata: WorkspaceRootFsMetadata,
    /**
     * The built-in Quick Commands source: resolves the ONE project catalog
     * for this workspace's distribution/version. Every distribution/version
     * decision lives there — none of them in this ViewModel or the UI.
     */
    private val quickCommandsResolver: QuickCommandsResolver,
    /** Persistent storage for the workspace's own saved commands. */
    private val customCommandsStore: CustomCommandsStore,
    /**
     * the real Android facts (SDK level and the notification grant)
     * behind the pure access resolver. Injected as the concrete adapter so
     * Hilt needs no extra binding for a one-implementation port.
     */
    private val androidCapabilityState: AndroidCapabilityStateProvider
) : AndroidViewModel(application) {

    private val workspaceId: String = savedStateHandle["workspaceId"]
        ?: throw IllegalArgumentException("workspaceId is required")

    /**
     *  (NAV-): memoizes the expensive half of [buildUiState] by
     * [WorkspaceDetailKey]. Confined to the single `mapLatest` collector in
     * [init]; nothing else touches it.
     */
    private val factsCache = WorkspaceDetailFactsCache()

    private val _uiState = MutableStateFlow<WorkspaceDetailUiState>(WorkspaceDetailUiState.Loading)
    val uiState: StateFlow<WorkspaceDetailUiState> = _uiState.asStateFlow()

    private val _runtimeTraceText = MutableStateFlow("")
    val runtimeTraceText: StateFlow<String> = _runtimeTraceText.asStateFlow()

    private val _debugEnabled = MutableStateFlow(false)
    val debugEnabled: StateFlow<Boolean> = _debugEnabled.asStateFlow()

    /**
     * a refused delete's reason (teardown could not be confirmed, so
     * nothing was deleted). Null when there is nothing to report.
     */
    private val _deleteError = MutableStateFlow<String?>(null)
    val deleteError: StateFlow<String?> = _deleteError.asStateFlow()

    /**
     * a refused or failed toggle write. Transient, so a Room
     * re-emission can never make a failed save look successful.
     */
    private val _featureToggleError = MutableStateFlow<FeatureToggleError?>(null)
    val featureToggleError: StateFlow<FeatureToggleError?> = _featureToggleError.asStateFlow()

    /**
     * capabilities whose change is persisted but only takes effect on
     * the next workspace start. The workspace is never restarted implicitly.
     */
    private val _restartRequired = MutableStateFlow<Set<WorkspaceCapability>>(emptySet())
    val restartRequired: StateFlow<Set<WorkspaceCapability>> = _restartRequired.asStateFlow()

    init {
        viewModelScope.launch {
            settingsRepository.observeDebugEnabled().collect { enabled ->
                _debugEnabled.value = enabled
            }
        }
        // UI/UX: the trace is rendered only while debug info is ON, and at
        // a controlled rate.
        //
        // Two defects are fixed here, and both were invisible. (i) This collector
        // ran unconditionally: `RuntimeTrace.revision` bumps on every traced hop,
        // and each bump re-joined the whole 400-line buffer into a StateFlow that
        // a hidden panel was the only reader of — so a user with debug off paid a
        // string build plus a state write per hop, forever. `flatMapLatest` on the
        // setting means there is no subscription at all while the toggle is off
        // (and the previous inner collector is cancelled the moment it flips), and
        // the state is reset to "" so nothing stale is retained.
        // (ii) Even with debug on, one render per hop is far more than a human can
        // read: startup bursts dozens of lines in a few hundred milliseconds, and
        // each one recomposed a 180dp scrolling text box. `sample` collapses a
        // burst into one render per [TRACE_REFRESH_INTERVAL_MS] — the plan's
        // "low/controlled refresh rate" — while still being live, because `sample`
        // always emits the *latest* value of the window rather than dropping the
        // tail like a debounce would.
        //
        // `onStart` emits once so opening the panel shows whatever was already
        // captured, instead of an empty box until the next hop happens to fire.
        viewModelScope.launch {
            settingsRepository.observeDebugEnabled()
                .flatMapLatest { enabled ->
                    if (!enabled) {
                        flowOf("")
                    } else {
                        runtimeTrace.revision
                            .sample(TRACE_REFRESH_INTERVAL_MS)
                            .onStart { emit(0L) }
                            .map { runtimeTrace.render(workspaceId) }
                    }
                }
                .distinctUntilChanged()
                .collect { text -> _runtimeTraceText.value = text }
        }
        viewModelScope.launch {
            // run every expensive step — the disk-usage walk, the
            // launch validation (which itself walks the rootfs) and the
            // diagnostic collection/logging — on the IO dispatcher instead of
            // the main thread that this collector otherwise runs on.
            //
            // Tab-switch jank fix: the debounce used to delay the FIRST
            // emission too, so every entry into this screen held the full-screen
            // Loading spinner for ≥120ms before the content replaced it — a
            // visible two-step jump and a delayed first interaction, on top of
            // the enter transition. The first arrival now paints immediately;
            // subsequent flips (the status-flip storms the debounce exists to
            // coalesce) still wait [STATE_DEBOUNCE_MS]. `mapLatest` also cancels
            // an in-flight build when a newer row lands, so a burst converges on
            // the latest row exactly like the debounce did.
            var firstEmission = true
            repository.observeById(workspaceId)
                .distinctUntilChanged()
                .mapLatest { metadata ->
                    if (firstEmission) {
                        firstEmission = false
                    } else {
                        delay(STATE_DEBOUNCE_MS)
                    }
                    val state = withContext(Dispatchers.IO) {
                        buildUiState(metadata)
                    }
                    _uiState.value = state
                }
                .collect {}
        }
    }

    /**
     * Builds the full [WorkspaceDetailUiState] for [metadata].
     *
     *  (NAV-): the derivation is split in two so an unrelated Room
     * emission cannot re-walk the filesystem. [deriveFacts] is the expensive
     * half — disk usage, launch validation, the live desktop-capability probe
     * and the blocked diagnosis — and it is memoized by [WorkspaceDetailKey].
     * [render] is the cheap half and runs on every emission, because the fields
     * it reads (display name, avatar, custom commands, network settings) are
     * exactly the ones the key ignores. Both halves run on [Dispatchers.IO]
     * from [init]'s collector. A null [metadata] (row deleted while this screen
     * was open) bypasses the cache and maps to the "not found" error state.
     */
    private fun buildUiState(metadata: WorkspaceMetadata?): WorkspaceDetailUiState {
        if (metadata == null) {
            return WorkspaceDetailUiState.Error(getApplication<Application>().linexaString(R.string.workspace_not_found))
        }
        val facts = factsCache.get(WorkspaceDetailKey.of(metadata)) {
            deriveFacts(metadata)
        }
        return render(metadata, facts)
    }

    /**
     *  (NAV-): every filesystem and subprocess call behind the
     * detail state lives here, so [WorkspaceDetailKey] is the single place that
     * decides whether they run.
     */
    private fun deriveFacts(metadata: WorkspaceMetadata): WorkspaceDetailFacts {
        val (label, fraction) = getDiskUsage(workspaceId)
        val readiness = launchValidator.evaluate(metadata)

        if (readiness !is WorkspaceReadiness.Ready) {
            return deriveNotReadyFacts(metadata, readiness, label, fraction)
        }

        //  + UI/UX: read the declaration once and use
        // it for both halves of the Commands list — which commands exist,
        // and which distribution to attribute them to. Two reads would risk
        // the two halves disagreeing after a reinstall between them.
        val descriptor = rootFsMetadata.descriptorOf(workspaceId)
        // 2026-09-02 (desktop prerequisites): the effective Desktop
        // condition. VNC mode needs an actual desktop session launcher
        // (intent AND capability); the WebView run mode has no such
        // requirement — its "desktop" is the guest web stack — so intent
        // alone governs there. Intent resolution is the pinned
        // desktopEnabled semantics; capability is probed LIVE from the rootfs
        // whenever this derivation runs. narrowed "runs" to keyed
        // changes: a desktop installed in the guest terminal is picked up on
        // the next attributes/status change or the next entry into this
        // screen, not on an unrelated row write (see [WorkspaceDetailKey]).
        // Workspace Permission Profiles,: the single profile-aware
        // read path. A Legacy workspace reproduces the historical merge; a
        // profiled workspace resolves its profile defaults plus explicit
        // overrides. Desktop remains capability-driven: the profile table
        // never contains it.
        val resolvedToggles = WorkspaceFeatureResolution.effectiveToggles(metadata)
        val resolvedSettings = FeatureSettings.from(metadata.attributes)
        val effectiveDesktopEnabled = if (resolvedSettings.desktopMode == DesktopRunMode.WEBVIEW) {
            // Web activation is explicit intent only — no RootFS desktop probe.
            // The canonical resolver reads the persisted toggle plus the
            // explicit-choice marker, so a defaults-merged `false` cannot
            // shadow a valid imported activation.
            WorkspaceCapabilities.webDesktopEnabled(
                persistedToggles = metadata.featureToggles,
                attributes = metadata.attributes
            )
        } else {
            // Auto-detection: a rootfs that really contains a desktop is
            // available without the user having to find and flip an
            // intent toggle first. An explicit toggle/config choice still
            // wins (see [WorkspaceCapabilities.desktopAvailable]).
            WorkspaceCapabilities.desktopAvailable(
                persistedToggles = metadata.featureToggles,
                attributes = metadata.attributes,
                capable = RootFsCapabilityProbe.hasDesktopCapability(
                    fileManager.getRootfsPath(workspaceId)
                )
            )
        }
        return WorkspaceDetailFacts.Ready(
            storageUsedLabel = label,
            storageUsedFraction = fraction,
            readiness = readiness,
            descriptor = descriptor,
            desktopEnabled = effectiveDesktopEnabled
        )
    }

    /**
     *  (NAV-): the blocked-workspace half of [deriveFacts].
     *
     * UI/UX: this report is NOT gated on the debug toggle, and that is
     * deliberate — it is the Broken-workspace diagnosis surface, the
     * only thing that explains why a workspace will not start. Building it once
     * per [WorkspaceDetailKey] is what keeps it affordable: `diagnoseAll()`
     * stats and reads every bundled binary, symlink, loader and manifest, and
     * the old code called it TWICE per emission — once for the on-screen report
     * and again for the persisted copy — on every debounced Room re-emission of
     * the row, even when nothing that affects the diagnosis had changed.
     *
     * The runtime trace inside the report is a snapshot taken at derivation
     * time. It is not in [WorkspaceDetailKey] on purpose: re-deriving the whole
     * diagnosis for every traced hop would reintroduce exactly the work this
     * cache exists to remove, and the report is an error explanation, not a
     * live log view ([WorkspaceDetailViewModel.runtimeTraceText] is that).
     */
    private fun deriveNotReadyFacts(
        metadata: WorkspaceMetadata,
        readiness: WorkspaceReadiness,
        storageUsedLabel: String,
        storageUsedFraction: Float
    ): WorkspaceDetailFacts.NotReady {
        val bootstrapDiagnostics = try {
            bootstrapManager.diagnoseAll()
        } catch (e: Exception) {
            "Failed to collect diagnostics: ${e.message}"
        }
        val diagnostics = buildString {
            appendLine("=== Linexa Error Report ===")
            appendLine("Timestamp: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("Workspace: ${metadata.displayName} (${metadata.id})")
            appendLine("Distro: ${metadata.distro.name} ${metadata.distro.version}")
            appendLine("Status: ${metadata.status}")
            appendLine()
            appendLine("--- Error ---")
            val reason = (readiness as? WorkspaceReadiness.Blocked)?.reason
                ?: readiness.toString()
            appendLine(reason)
            appendLine()
            appendLine("--- Runtime Trace ---")
            // Empty unless the user had debug info on when the failure happened.
            // Honest either way: the rest of the report stands on its own.
            appendLine(runtimeTrace.render(workspaceId))
            appendLine()
            appendLine("--- Bootstrap Diagnostics ---")
            appendLine(bootstrapDiagnostics)
        }

        // Persist the error report to workspace logs
        val logPath = diagnosticLogManager.getLogPathDisplay(workspaceId)
        try {
            diagnosticLogManager.logError(workspaceId, diagnostics)
            diagnosticLogManager.logBootstrapDiagnostics(workspaceId, bootstrapDiagnostics)
        } catch (_: Exception) {
            // Best effort
        }

        return WorkspaceDetailFacts.NotReady(
            storageUsedLabel = storageUsedLabel,
            storageUsedFraction = storageUsedFraction,
            readiness = readiness,
            diagnostics = diagnostics,
            logPath = logPath
        )
    }

    /**
     *  (NAV-): the cheap half, re-run for every emission.
     *
     * Everything here reads the row directly and costs a map lookup or a small
     * string build. The Commands tree is assembled here rather than in
     * [deriveFacts] on purpose: it reads `metadata.distro`, which is not part of
     * [WorkspaceDetailKey] because no disk work depends on it — moving it into
     * the memo would let a distro rename serve a stale command list.
     */
    private fun render(
        metadata: WorkspaceMetadata,
        facts: WorkspaceDetailFacts
    ): WorkspaceDetailUiState {
        val workspace = metadata.toUiWorkspace(facts.storageUsedLabel, facts.storageUsedFraction)
        // one resolution for both the compatibility toggle map and the
        // typed capability rows. The real Android adapter is passed here (and
        // nowhere in the pure domain), so the Features tab renders the same
        // facts the resolver used.
        val accessResolution = WorkspaceFeatureResolution.resolve(metadata, androidCapabilityState)

        return when (facts) {
            is WorkspaceDetailFacts.Ready -> {
                // The saved user commands, decoded once and used for both halves
                // of the Success state (the tree's My Commands section and the
                // edit/delete surface).
                val customCommands = CustomCommandsCodec.decode(
                    metadata.attributes[CustomCommandsStore.ATTR_CUSTOM_COMMANDS]
                )
                WorkspaceDetailUiState.Success(
                    workspace,
                    //  → catalog era: the Commands tree is assembled from
                    // its three sources — the image's declared shortcuts when the
                    // image declares any (replacing the built-ins, the
                    // contract), otherwise the project Quick Commands catalog
                    // resolved for THIS workspace's distribution/version; plus
                    // the user's own saved section, always last. Which commands
                    // exist is decided here (data), never in the UI.
                    assembleCommands(metadata, facts.descriptor, customCommands),
                    customCommands,
                    WorkspaceContent.builtinFeatures,
                    //  +: effective toggle state through the
                    // single profile-aware resolver. For Legacy it is the
                    // historical built-in < config.yaml < persisted merge; for
                    // a profiled workspace it is profile defaults < explicit
                    // overrides (never seeded into `featureToggles`).
                    accessResolution.effectiveToggles,
                    // UI/UX: the per-feature configuration, read from the // same record through the same total resolver the launch path
                    // uses (FeatureSettings.from is fail-open, so a pre-Phase-6
                    // workspace with no attributes resolves to the old defaults).
                    FeatureSettings.from(metadata.attributes),
                    // resolved from the workspace's real
                    // persisted metadata (feature toggles / attributes), never
                    // guessed from a name. Defaults off — no fake Desktop button.
                    // 2026-09-02 (desktop prerequisites): the *button* condition
                    // is intent AND actual rootfs capability (VNC mode) — a
                    // persisted toggle alone no longer lights it. The Features
                    // tab still resolves raw intent for its own toggle row.
                    facts.desktopEnabled,
                    // the workspace's network settings, resolved through
                    // the same total, fail-open attribute read the runtime's own
                    // WorkspaceNetworkProvisioner performs at start — the tab and
                    // the launch path cannot disagree.
                    NetworkSettings.from(metadata.attributes),
                    accessResolution = accessResolution
                )
            }
            is WorkspaceDetailFacts.NotReady -> WorkspaceDetailUiState.Blocked(
                workspace = workspace,
                readiness = facts.readiness,
                canRetry = metadata.attributes.containsKey(ImportService.ATTR_SOURCE_URI) ||
                    metadata.attributes.containsKey(DownloadService.ATTR_DISTRO_ID),
                diagnostics = facts.diagnostics,
                logPath = facts.logPath
            )
        }
    }

    /**
     * Builds the Commands screen's presentation tree from its three sources:
     *
     *  1. **Declared** — the installed image's own `linexa.shortcuts`. An
     *     image that declares commands replaces the built-in branch entirely
     *     (the author's statement wins; `shortcuts: []` means "deliberately
     *     none"). Attributed to the distribution THE IMAGE declared — a probed
     *     identity is not a declaration about the commands.
     *  2. **Built-in** — otherwise the project Quick Commands catalog,
     *     resolved for this workspace's distribution/version. The identity
     *     inputs reuse what the app already knows: the image's DECLARED distro
     *     id/version first, then the persisted catalog id attribute, then the
     *     probed `DistroInfo` — no second detection pass, and an unknown
     *     distribution gets the catalog's portable branch only, never another
     *     distribution's commands (that decision lives in
     *     [QuickCommandsResolver]; nothing here inspects distro keys).
     *  3. **Custom** — the user's own saved commands (their own section,
     *     last), decoded fail-open from the workspace attributes.
     */
    private fun assembleCommands(
        metadata: WorkspaceMetadata,
        descriptor: com.fem.linexa.service.rootfs.RootFsDescriptor,
        custom: List<CustomCommand>
    ): List<CommandNode> {
        val declared = descriptor.declaredShortcuts
        val declaredCards = declared?.map { declaredShortcut ->
            WorkspaceShortcuts.declaredShortcut(
                declaredShortcut,
                descriptor.metadata?.distro?.displayLabel
            )
        }
        val builtinNodes = if (declared != null) {
            emptyList()
        } else {
            val distroKey = QuickDistroKeys.distroKey(
                declaredDistroId = descriptor.metadata?.distro?.id,
                catalogId = metadata.attributes[DownloadService.ATTR_DISTRO_ID],
                probedName = metadata.distro.name
            )
            val versionKey = QuickDistroKeys.versionKey(
                declaredVersion = descriptor.metadata?.distro?.version,
                persistedVersion = metadata.distro.version
            )
            quickCommandsResolver.resolve(distroKey, versionKey)
        }
        return WorkspaceCommandsAssembler.assemble(
            builtinNodes = builtinNodes,
            declaredShortcuts = declaredCards,
            custom = custom,
            customSectionTitle = getApplication<Application>().linexaString(R.string.workspace_commands_mine),
            customIconRes = com.fem.linexa.R.drawable.ic_haven_terminal
        )
    }

    /** Adds a user command; the Room re-emission refreshes the screen. */
    fun addCustomCommand(name: String, command: String) {
        viewModelScope.launch {
            customCommandsStore.save(workspaceId, currentCustomCommands(), name, command)
        }
    }

    /** Updates the saved command with [id] IN PLACE — no duplicate record. */
    fun updateCustomCommand(id: String, name: String, command: String) {
        viewModelScope.launch {
            customCommandsStore.save(workspaceId, currentCustomCommands(), name, command, editId = id)
        }
    }

    /** Deletes the saved command with [id]; built-ins and other data are untouched. */
    fun deleteCustomCommand(id: String) {
        viewModelScope.launch {
            customCommandsStore.delete(workspaceId, currentCustomCommands(), id)
        }
    }

    private suspend fun currentCustomCommands(): List<CustomCommand> {
        val metadata = repository.getById(workspaceId) ?: return emptyList()
        return CustomCommandsCodec.decode(
            metadata.attributes[CustomCommandsStore.ATTR_CUSTOM_COMMANDS]
        )
    }

    /**
     * Re-runs whichever pipeline originally installed this workspace,
     * using whatever it persisted to retry with: a picked file's URI
     * ([ImportService.ATTR_SOURCE_URI]) or a catalog distro id
     * ([DownloadService.ATTR_DISTRO_ID]). If neither attribute is present
     * (workspace predates both, or the URI grant couldn't be made
     * persistable), there's nothing safe to retry with —
     * [WorkspaceDetailUiState.Blocked.canRetry] should already be false in
     * that case so the UI won't offer this action, but this guards the
     * call directly too.
     */
    fun retry() {
        viewModelScope.launch {
            val metadata = repository.getById(workspaceId) ?: return@launch
            val context = getApplication<Application>()
            val sourceUriString = metadata.attributes[ImportService.ATTR_SOURCE_URI]
            val distroId = metadata.attributes[DownloadService.ATTR_DISTRO_ID]

            when {
                sourceUriString != null -> context.startService(
                    ImportService.retryIntent(
                        context = context,
                        workspaceId = workspaceId,
                        uri = Uri.parse(sourceUriString),
                        distroName = metadata.distro.name,
                        distroVersion = metadata.distro.version,
                        expectedSha256 = metadata.attributes["sha256"]
                    )
                )
                distroId != null -> context.startService(
                    DownloadService.retryIntent(context, workspaceId, distroId)
                )
                else -> Logger.w(
                    "WorkspaceDetailViewModel",
                    "Retry requested for $workspaceId but no source URI or distro id was persisted"
                )
            }
        }
    }

    /**
     * Deletes this workspace's DB record and on-disk contents, then notifies
     * the caller.
     *
     * goes through [WorkspaceDeleter], which **stops the runtime
     * before touching disk**. This path is reachable only from inside a live
     * workspace (Settings → Danger Zone, and the Blocked screen), and entering
     * a workspace always starts its session — so deleting directly used to
     * unlink `{workspace}/` while PRoot was still executing inside it, leaking
     * anything the guest recreated behind `deleteRecursively`'s walk.
     *
     * [onDeleted] fires only on a confirmed delete. A refused delete (teardown
     * could not be confirmed) leaves the workspace untouched and surfaces the
     * reason through [deleteError] instead of navigating away.
     */
    fun delete(onDeleted: () -> Unit) {
        viewModelScope.launch {
            when (val outcome = workspaceDeleter.delete(workspaceId)) {
                is WorkspaceDeleter.Outcome.Deleted -> onDeleted()
                is WorkspaceDeleter.Outcome.StopFailed -> {
                    Logger.w("WorkspaceDetailViewModel", "delete refused: ${outcome.reason}")
                    _deleteError.value = outcome.reason
                }
                is WorkspaceDeleter.Outcome.DeleteFailed -> {
                    Logger.w("WorkspaceDetailViewModel", "delete failed: ${outcome.reason}")
                    _deleteError.value = outcome.reason
                }
            }
        }
    }

    /** Clears a surfaced [deleteError] once the UI has shown it. */
    fun clearDeleteError() {
        _deleteError.value = null
    }

    /**
     * persists a feature-toggle change for this workspace. The
     * `observeById` collector in [init] re-emits on the Room update, so the
     * Features tab converges on the new state without a manual refresh.
     * Toggles are intentionally stored as a full map (not a delta) — the
     * workspace record is the single source of truth.
     *
     * 2026-09-02 (desktop prerequisites,): enabling **desktop**
     * first re-checks the rootfs LIVE — cached capability data is never
     * trusted at the moment of intent. When no desktop session exists (VNC
     * mode), the enable is refused, the cached capability attribute is
     * refreshed from the probe, and the Desktop panel's guided installer is
     * the route to fix it. The WebView run mode needs no desktop environment:
     * it persists explicit intent only and never touches VNC credentials.
     */
    fun setFeatureToggle(featureId: String, enabled: Boolean, workspaceRunning: Boolean = false) {
        // a switch may only write a toggle-governed, implemented
        // capability. `custom_bind_mounts` is PROFILE_POLICY and must never
        // gain a bypass; planned hardware must never look writable.
        val refusal = FeatureToggleGovernance.refusalFor(featureId)
        if (refusal != null) {
            _featureToggleError.value = FeatureToggleError.NOT_TOGGLEABLE
            Logger.w(TAG, "Refused feature toggle '$featureId' for $workspaceId: $refusal")
            return
        }
        viewModelScope.launch {
            try {
                persistFeatureToggle(featureId, enabled)
                _featureToggleError.value = null
                // Only a change made while the workspace is live creates a
                // pending restart: a stopped workspace applies the persisted
                // value on its next start and needs no second restart.
                if (FeatureToggleGovernance.restartRequiredAfterToggle(featureId, workspaceRunning)) {
                    WorkspaceCapability.forFeatureId(featureId)?.let { capability ->
                        _restartRequired.value = _restartRequired.value + capability
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Room write failed, so the controlled UI keeps its old
                // value. Saying "saved" here would be a false success.
                _featureToggleError.value = FeatureToggleError.PERSISTENCE_FAILED
                Logger.e(TAG, "Failed to persist feature toggle '$featureId' for $workspaceId", e)
            }
        }
    }

    private suspend fun persistFeatureToggle(featureId: String, enabled: Boolean) {
        val current = repository.getById(workspaceId) ?: return
        if (featureId == FEATURE_DESKTOP_ID) {
            val needsDesktop =
                FeatureSettings.from(current.attributes).desktopMode != DesktopRunMode.WEBVIEW
            if (enabled && needsDesktop) {
                val capable = withContext(Dispatchers.IO) {
                    RootFsCapabilityProbe.hasDesktopCapability(fileManager.getRootfsPath(workspaceId))
                }
                // Refresh the persisted capability from the live probe —
                // the cache is never the sole source of truth.
                repository.updateAttributes(
                    workspaceId,
                    mapOf(WorkspaceCapabilities.ATTR_DESKTOP to capable.toString())
                )
                if (!capable) {
                    Logger.i(
                        TAG,
                        "Desktop enable refused for $workspaceId — no desktop session in rootfs; offering the install flow"
                    )
                    return
                }
            }
            // Record the explicit choice. Import persists the
            // defaults-merged toggle map, so a bare `desktop=false` is
            // indistinguishable from the default; this marker is what
            // lets auto-detection tell "never chose" from "chose off".
            // Written only when the toggle is actually applied (a refused
            // enable leaves no intent behind, so a later guided install
            // auto-detects instead of resurrecting a stale refusal).
            repository.updateAttributes(
                workspaceId,
                mapOf(WorkspaceCapabilities.ATTR_DESKTOP_INTENT to enabled.toString())
            )
            // WebView has no VNC session: enabling Web Desktop must not touch
            // VNC credentials. Finding 007's fail-closed default applies only
            // to a VNC-mode enable, where the secure default is that a
            // password exists before the first desktop start.
            if (needsDesktop) {
                val settings = FeatureSettings.from(current.attributes)
                DesktopVncAuthProvisioner.passwordToGenerateOnEnable(
                    password = settings.desktopVncPassword,
                    unreadable = settings.desktopVncPasswordUnreadable,
                    allowUnauthenticated = settings.desktopVncAllowUnauthenticated
                )?.let { generated ->
                    repository.updateAttributes(
                        workspaceId,
                        mapOf(FeatureSettings.KEY_DESKTOP_VNC_PASSWORD to generated)
                    )
                    Logger.i(TAG, "Generated a default VNC password while enabling desktop for $workspaceId")
                }
            }
        }
        // atomic single-toggle write — two rapid toggles both
        // persist. The old read here + full-map write in
        // updateFeatureToggles meant the second toggle overwrote the
        // first one's key (the row it read was already stale).
        repository.setFeatureToggle(workspaceId, featureId, enabled)
    }

    /** dismiss a transient toggle error banner. */
    fun clearFeatureToggleError() {
        _featureToggleError.value = null
    }

    /**
     * a replacement runtime process has started, so every change that
     * was waiting for one is now applied. Clearing here is what keeps the
     * "restart required" note from outliving the restart it asked for; nothing
     * is restarted by this method.
     */
    fun onWorkspaceRestarted() {
        _restartRequired.value = emptySet()
    }

    /**
     * Android permission state is not a Room row, so returning from
     * the system dialog/settings must explicitly rebuild the typed resolution.
     * Only the access decision is recomputed — no disk walk, no workspace
     * restart — and the already-rendered Success keeps the rest of its state.
     */
    fun refreshAccessState() {
        viewModelScope.launch {
            val metadata = repository.getById(workspaceId) ?: return@launch
            val resolution = withContext(Dispatchers.IO) {
                WorkspaceFeatureResolution.resolve(metadata, androidCapabilityState)
            }
            val current = _uiState.value
            if (current is WorkspaceDetailUiState.Success) {
                _uiState.value = current.copy(
                    featureToggles = resolution.effectiveToggles,
                    accessResolution = resolution
                )
            }
        }
    }

    /**
     * Direct desktop launch (secure default): makes sure a VNC password exists
     * before the first start of an auto-detected desktop. Same rule and same
     * persistence as the enable toggle ([setFeatureToggle]) — never overwrites
     * a chosen password, an unreadable secret, or an explicit no-auth consent.
     */
    fun ensureDesktopVncPassword() {
        viewModelScope.launch {
            val current = repository.getById(workspaceId) ?: return@launch
            val settings = FeatureSettings.from(current.attributes)
            DesktopVncAuthProvisioner.passwordToGenerateOnEnable(
                password = settings.desktopVncPassword,
                unreadable = settings.desktopVncPasswordUnreadable,
                allowUnauthenticated = settings.desktopVncAllowUnauthenticated
            )?.let { generated ->
                repository.updateAttributes(
                    workspaceId,
                    mapOf(FeatureSettings.KEY_DESKTOP_VNC_PASSWORD to generated)
                )
                Logger.i(TAG, "Generated a default VNC password for direct desktop launch of $workspaceId")
            }
        }
    }

    /**
     * UI/UX: persists this workspace's per-feature configuration.
     *
     * Symmetric with [setFeatureToggle] — same single source of truth, same
     * convergence through the `observeById` collector — but writes into
     * `attributes` via [WorkspaceRepository.updateAttributes], which **merges**
     * so the install-source/distro-id/desktop-capability entries sharing that map
     * survive (see that method's KDoc).
     *
     * Takes the whole [FeatureSettings] rather than one field: the value is
     * already resolved and held by the state, and a per-field API would have to
     * re-read and re-merge, which is where two concurrent edits lose one.
     */
    fun setFeatureSettings(settings: FeatureSettings) {
        viewModelScope.launch {
            repository.updateAttributes(workspaceId, settings.toAttributes())
        }
    }

    /**
     * persists this workspace's network settings (DNS mode/servers,
     * guest package mirror, RootFS download mirror).
     *
     * Symmetric with [setFeatureSettings] — the same merge-write into
     * `attributes` (so the install-source/desktop-capability entries survive),
     * the same convergence through the `observeById` collector. The consumer
     * is the workspace **start** path (`WorkspaceNetworkProvisioner` reads
     * `NetworkSettings.from(attributes)`), so the write never touches a
     * running runtime; the panel states when the change applies.
     *
     * Takes the whole [NetworkSettings] rather than one field, for the same
     * reason [setFeatureSettings] does: the value is already resolved and held
     * by the state, and per-field writes are where concurrent edits lose one.
     */
    fun setNetworkSettings(settings: NetworkSettings) {
        viewModelScope.launch {
            repository.updateAttributes(workspaceId, settings.toAttributes())
        }
    }

    /**
     * persists the terminal session-persistence opt-in.
     *
     * It lives on [FeatureSettings] (one attribute key beside the others), but
     * the row that edits it sits on the Settings tab, where the rest of the
     * FeatureSettings state is not otherwise needed — so this reads the
     * current record, overlays the one field, and writes the full encoding
     * back through the same **merge** path as [setFeatureSettings]. Re-reading
     * instead of reusing the UI state's copy keeps this correct even if the
     * collector's emission is still in flight when the toggle is hit.
     */
    fun setTerminalPersistence(enabled: Boolean) {
        viewModelScope.launch {
            val current = repository.getById(workspaceId) ?: return@launch
            repository.updateAttributes(
                workspaceId,
                FeatureSettings.from(current.attributes)
                    .copy(terminalPersistence = enabled)
                    .toAttributes()
            )
        }
    }

    /** Toggles the global Debug setting (Settings → Debug). */
    fun setDebugEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setDebugEnabled(enabled)
        }
    }

    private fun getDiskUsage(workspaceId: String): Pair<String, Float> {
        val size = fileManager.getRootfsSize(workspaceId)
        val sizeLabel = FileSizeFormatter.format(size)
        val fraction = (size.toFloat() / (10 * 1024 * 1024 * 1024)).coerceIn(0f, 1f)
        return Pair(sizeLabel, fraction)
    }

    companion object {
        private const val TAG = "WorkspaceDetailViewModel"

        /** The feature id [setFeatureToggle] gates with a live capability probe. */
        private const val FEATURE_DESKTOP_ID = FEATURE_DESKTOP

        /**
         * UI/UX: the trace panel's refresh window, in milliseconds.
         *
         * 500 ms is chosen against what the panel is for rather than for
         * smoothness: it is a log being read by a person, so a sub-second lag is
         * imperceptible, while startup emits dozens of hops in a few hundred
         * milliseconds and each render re-joins up to 400 lines and recomposes a
         * scrolling text box. Sampling collapses that burst into one render.
         *
         * Not a `delay`-driven poll: `sample` only emits while lines are actually
         * arriving, so an idle workspace with the panel open does no work at all.
         */
        const val TRACE_REFRESH_INTERVAL_MS: Long = 500L

        /**
         * The debounce window for Room re-emissions (status flips during
         * runtime startup burst several writes in quick succession). Applied to
         * *subsequent* rows only — the first arrival renders immediately so
         * entering the screen is never delayed by the window itself.
         */
        const val STATE_DEBOUNCE_MS: Long = 120L
    }
}

sealed interface WorkspaceDetailUiState {
    data object Loading : WorkspaceDetailUiState
    data class Error(val message: String) : WorkspaceDetailUiState

    /** Workspace exists but isn't launchable right now — see [WorkspaceLaunchValidator]. */
    data class Blocked(
        val workspace: Workspace,
        val readiness: WorkspaceReadiness,
        val canRetry: Boolean,
        val diagnostics: String,
        val logPath: String? = null
    ) : WorkspaceDetailUiState

    data class Success(
        val workspace: Workspace,
        /** The assembled Commands tree: built-in/declared sections + My Commands. */
        val commands: List<CommandNode>,
        /** The workspace's saved user commands (storage order) — the edit/delete surface. */
        val customCommands: List<CustomCommand>,
        val features: List<Feature>,
        val featureToggles: Map<String, Boolean>,
        /** UI/UX — the effective per-feature configuration. */
        val featureSettings: FeatureSettings = FeatureSettings(),
        val desktopEnabled: Boolean = false,
        /** the effective network settings (fail-open defaults when nothing is persisted). */
        val networkSettings: NetworkSettings = NetworkSettings(),
        /** the full typed access resolution (profile, overrides, Android state). */
        val accessResolution: ProfileResolutionResult
    ) : WorkspaceDetailUiState
}

private fun WorkspaceMetadata.toUiWorkspace(
    storageUsedLabel: String,
    storageUsedFraction: Float
): Workspace {
    val color = try {
        androidx.compose.ui.graphics.Color(
            android.graphics.Color.parseColor(avatarColorHex)
        )
    } catch (_: IllegalArgumentException) {
        LinexaColors.Primary
    }
    return Workspace(
        id = id,
        name = displayName,
        description = "${distro.name} ${distro.version}".trim(),
        storageUsedLabel = storageUsedLabel,
        storageUsedFraction = storageUsedFraction,
        avatarLetter = avatarLetter,
        avatarColor = color,
        isRunning = false,
        status = status,
        // Distro icon: catalog installs persist their DistroCatalog id as a
        // workspace attribute ("distroId"); imported workspaces don't, so
        // they keep the letter-avatar fallback in the Home workspace card.
        distroId = attributes[DownloadService.ATTR_DISTRO_ID]
    )
}
