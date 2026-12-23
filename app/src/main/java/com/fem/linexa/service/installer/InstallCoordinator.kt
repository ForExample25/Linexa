package com.fem.linexa.service.installer

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.core.filesystem.deleteRecursivelyAllowingReadOnly
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.data.WorkspaceContent
import com.fem.linexa.data.resolveFeatureToggles
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.distro.DistroSource
import com.fem.linexa.domain.distro.LrsProvenance
import com.fem.linexa.domain.distro.ResolvedDownload
import com.fem.linexa.domain.distro.staticDownload
import com.fem.linexa.domain.process.OperationRegistry
import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.domain.workspace.WorkspaceDeletionResult
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.service.distro.DistroSourceResolverRegistry
import com.fem.linexa.service.distro.DownloadService
import com.fem.linexa.service.distro.RootFsArchiveDownloader
import com.fem.linexa.service.distro.RootFsArchiveRecord
import com.fem.linexa.service.distro.RootFsArchiveRequest
import com.fem.linexa.service.distro.RootFsArchiveState
import com.fem.linexa.service.distro.RootFsDownloadHub
import com.fem.linexa.service.distro.RootFsDownloadStore
import com.fem.linexa.service.importservice.ImportService
import com.fem.linexa.service.rootfs.BundledRootfsMetadataProvider
import com.fem.linexa.service.rootfs.RootFsDescriptor
import com.fem.linexa.service.rootfs.RootFsMetadata
import com.fem.linexa.service.rootfs.RootFsMetadataFile
import com.fem.linexa.service.rootfs.profile.RootFsProfileResolver
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.workspaceconfig.WorkspaceConfigParser
import com.fem.linexa.service.workspaceconfig.launchSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * the user-facing install flow, orchestrated as ONE singleton state
 * machine so the screen is a thin observer and the installation logic has a
 * single owner (no two installs thrashing the same directories).
 *
 * Flow: [prepare] (download-if-needed + analyze/validate the archive, with
 * real progress events) → [InstallFlowState.Ready] (a summary the UI shows
 * on a confirmation card) → [confirm] (create the workspace record + run the
 * destructive extraction/fixup/activation, with real phase events) →
 * [InstallFlowState.Completed]/[Failed]. [cancel] aborts a not-yet-confirmed
 * flow and removes its temp data.
 *
 * Everything here is installation logic: UI logic lives in
 * [com.fem.linexa.ui.screens.install.InstallFlowViewModel]/`InstallFlowScreen`,
 * which only collect [state] and forward [prepare]/[confirm]/[cancel].
 *
 * The workspace record is deliberately NOT created until [confirm] — a
 * cancelled preparation leaves no half-`Importing` row behind.
 */
@Singleton
class InstallCoordinator @Inject constructor(
    private val application: Application,
    private val repository: WorkspaceRepository,
    private val fileManager: WorkspaceFileManager,
    private val installer: RootFsInstaller,
    private val resolverRegistry: DistroSourceResolverRegistry,
    private val configParser: WorkspaceConfigParser,
    /**
     * 2026-09-01: the Linexa-bundled `linexa.yaml` install profiles (Debian/
     * Ubuntu). Nullable with a default so plain constructor call sites (JVM
     * tests) that do not exercise the download flow stay valid; Hilt injects
     * the real provider in production.
     */
    private val bundledRootfsMetadata: BundledRootfsMetadataProvider? = null,
    /**
     * R2: the shared finalizer. It owns structural verification, recovery's
     * boot proof, and the declared health check, then writes `Ready` plus the
     * post-install metadata in one atomic mutation. The coordinator no longer
     * has a private verification path or a container-runtime dependency.
     */
    private val rootFsFinalizer: RootFsFinalizer,
    /**
     * The process-wide operation registry. Optional only so JVM tests that do
     * not exercise cross-screen coordination can keep their plain constructor
     * call; production injects the singleton and every real RootFS workflow
     * holds its global slot for its whole lifetime.
     */
    private val operationRegistry: OperationRegistry? = null,
    /**
     * Persistent archive repository. The install flow asks the foreground
     * [DownloadService] to fill it; the screen only observes progress.
     */
    private val archiveStore: RootFsDownloadStore,
    private val archiveHub: RootFsDownloadHub,
    private val archiveDownloader: RootFsArchiveDownloader
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Local archive → installer source URI. `android.net.Uri.fromFile` is a
     * stub in plain JVM tests, so the reuse path goes through this seam; the
     * production value is the framework factory.
     */
    internal var fileUriFactory: (File) -> Uri = { Uri.fromFile(it) }

    private val _state = MutableStateFlow<InstallFlowState>(InstallFlowState.Idle)
    val state: StateFlow<InstallFlowState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var activeWorkspaceId: String? = null
    private var pending: Pending? = null

    /**
     * Process-registry identity of the active flow. [activeOwnerToken] is the
     * coordinator's own write capability — screens never receive it, so a stale
     * ViewModel cannot release or overwrite a newer flow's slot.
     */
    private var activeFlowId: String? = null
    private var activeOwnerToken: String? = null

    /**
     * The selection currently owned by this coordinator. Kept separately from
     * [pending] because [pending] only exists after analysis; without it a
     * recreated screen during download/analysis would look like a *different*
     * request and be rejected instead of reattaching.
     */
    private var activeSelection: InstallSelection? = null

    /**
     * Identity of the archive transfer this flow is waiting on (or of the
     * completed archive it is reusing). Set as soon as a catalog archive is
     * resolved, so cancellation can stop the *unfinished* transfer without
     * ever touching a validated completed archive.
     */
    private var activeArchiveIdentity: String? = null

    /**
     * Set while the screen is being asked "use the existing download?".
     * Completing it resumes [prepareDistroSource]; it is never used to make
     * the download itself survive anything (that is the service's job).
     */
    private var reuseDecision: CompletableDeferred<ArchiveReuseDecision>? = null

    /**
     * Observer tokens (one per InstallFlowViewModel). A screen leaving does not
     * cancel a committed install; for an uncommitted Preparing/Ready flow the
     * coordinator waits [DETACH_CANCEL_GRACE_MS] so an Activity recreation can
     * reattach before the flow is abandoned.
     */
    private val observers = mutableMapOf<String, String>()
    private val detachJobs = mutableMapOf<String, Job>()

    /**
     * every flow gets a generation. Cancelling (or starting a new
     * flow) bumps it, so a cancelled job that is still winding down — or a
     * progress callback already queued on the dispatcher — cannot overwrite
     * the newer flow's state or the post-cancel [InstallFlowState.Idle].
     */
    private var flowGeneration: Long = 0L

    /**
     * Publishes [state] only while [generation] is still the active flow.
     * All job-internal state writes go through this; terminal teardown
     * ([abortActive]) does not, because it is the one that invalidates the
     * generation deliberately.
     */
    private fun publishState(generation: Long, state: InstallFlowState) {
        if (generation == flowGeneration) _state.value = state
    }

    /**
     * The single state-write path for a flow job. A stale generation is
     * discarded before it can reach either the screen or the process registry;
     * terminal states settle ownership exactly once.
     */
    private fun publishFlow(generation: Long, state: InstallFlowState) {
        if (generation != flowGeneration) return
        _state.value = state
        if (state is InstallFlowState.Completed) {
            finishRegistry(
                OperationRegistry.State.COMPLETED,
                result = state.workspaceId
            )
        } else if (state is InstallFlowState.Failed) {
            finishRegistry(
                OperationRegistry.State.FAILED,
                error = state.reason
            )
        } else {
            syncRegistry(state)
        }
    }

    /** Mirrors the flow's real step/progress into the process registry. */
    private fun syncRegistry(state: InstallFlowState) {
        val registry = operationRegistry ?: return
        val id = activeFlowId ?: return
        val token = activeOwnerToken ?: return
        val phase: OperationRegistry.Phase
        val progress: Float?
        val activity: String?
        val cancellable: Boolean
        when (state) {
            is InstallFlowState.Preparing -> {
                phase = phaseOf(state.step)
                progress = state.progress
                activity = state.currentEntryName
                cancellable = true
            }
            is InstallFlowState.Ready -> {
                phase = OperationRegistry.Phase.WAITING_CONFIRMATION
                progress = 1f
                activity = null
                cancellable = true
            }
            is InstallFlowState.ReuseAvailable -> {
                // Not downloading yet: the user has to choose between the
                // validated archive on disk and a fresh transfer.
                phase = OperationRegistry.Phase.WAITING_CONFIRMATION
                progress = null
                activity = null
                cancellable = true
            }
            is InstallFlowState.Installing -> {
                phase = phaseOf(state.step)
                progress = state.progress
                activity = state.currentEntryName
                // Verification is the post-extraction atomic consistency
                // boundary: it must not be interrupted half-way. Earlier
                // stages (download/analyze/extract/fix/finalize) remain
                // cancellable through the explicit confirmation flow.
                cancellable = state.step != InstallStep.VERIFYING
            }
            else -> return
        }
        registry.publish(
            id = id,
            ownerToken = token,
            state = OperationRegistry.State.RUNNING,
            phase = phase,
            progress = progress,
            currentActivity = activity,
            cancellable = cancellable
        )
    }

    private fun finishRegistry(
        state: OperationRegistry.State,
        error: String? = null,
        result: String? = null
    ) {
        val id = activeFlowId
        val token = activeOwnerToken
        if (operationRegistry != null && id != null && token != null) {
            operationRegistry.finish(id, token, state, error = error, result = result)
        }
        // Keep [activeFlowId] until the next prepare: it is the identity an
        // observing screen uses to show its own terminal Completed/Failed
        // state. Ownership itself is gone (token cleared, slot released).
        activeOwnerToken = null
        activeSelection = null
        activeArchiveIdentity = null
        reuseDecision = null
    }

    private fun phaseOf(step: InstallStep): OperationRegistry.Phase = when (step) {
        InstallStep.DOWNLOADING -> OperationRegistry.Phase.DOWNLOADING
        InstallStep.ANALYZING -> OperationRegistry.Phase.ANALYZING
        InstallStep.EXTRACTING -> OperationRegistry.Phase.EXTRACTING
        InstallStep.FIXING -> OperationRegistry.Phase.FIXING
        InstallStep.FINALIZING -> OperationRegistry.Phase.FINALIZING
        InstallStep.VERIFYING -> OperationRegistry.Phase.VERIFYING
    }

    private fun observe(observerToken: String, flowId: String) {
        observers[observerToken] = flowId
        detachJobs.remove(observerToken)?.cancel()
    }

    private fun hasObservers(): Boolean {
        val flowId = activeFlowId ?: return false
        return observers.values.any { it == flowId }
    }

    /**
     * Releases a completed preparation nobody is looking at (e.g. a download
     * finished after the user left the screen). The validated archive stays in
     * [RootFsDownloadStore]; only the transient workspace/analysis staging and
     * the process-registry slot are released, so the next install request is
     * not rejected as Busy.
     */
    private fun releaseUnobservedReady(state: InstallFlowState.Ready) {
        val flowId = activeFlowId ?: return
        if (observers.values.any { it == flowId }) return
        val ownerToken = activeOwnerToken
        flowGeneration++
        activeJob = null
        pending = null
        progressTracker = null
        activeWorkspaceId = null
        activeFlowId = null
        activeOwnerToken = null
        activeSelection = null
        activeArchiveIdentity = null
        reuseDecision?.cancel()
        reuseDecision = null
        _state.value = InstallFlowState.Idle
        // Staging can contain a partially copied archive: delete it off the
        // caller's thread (prepare() runs on the UI thread).
        scope.launch { cleanupWorkspace(state.summary.workspaceId) }
        if (ownerToken != null) {
            operationRegistry?.finish(flowId, ownerToken, OperationRegistry.State.CANCELLED)
        }
        Logger.i(TAG, "Released unobserved Ready flow $flowId; the completed archive was kept")
    }

    /**
     * Issue #5 (2026-09-03): the shared weighted monotonic progress tracker
     * for the active flow. Recreated by [prepare]; read by the download,
     * analyze, extract, fix, finalize and verify event mappers so every
     * stage reports on ONE scale and the bar never moves backwards.
     */
    private var progressTracker: StagedProgressTracker? = null

    /**
     * Starts the flow, attaches to the already-running identical flow, or
     * reports Busy without touching the active operation.
     *
     * This is the RootFS exclusivity contract: a different RootFS request is
     * rejected immediately (never queued, never auto-started later), and the
     * active workflow keeps its state, its screen and its reservation.
     */
    fun prepare(
        selection: InstallSelection,
        observerToken: String = ""
    ): PrepareOutcome {
        val current = _state.value
        val sameSelection = activeSelection?.sameAs(selection) == true
        val active = current is InstallFlowState.Preparing ||
            current is InstallFlowState.ReuseAvailable ||
            current is InstallFlowState.Ready ||
            current is InstallFlowState.Installing

        if (active && sameSelection) {
            // A recreated screen (rotation, back-stack restore) attaches to the
            // SAME operation. It never restarts the download or re-analyzes.
            val flowId = activeFlowId ?: activeWorkspaceId.orEmpty()
            if (observerToken.isNotBlank()) observe(observerToken, flowId)
            return PrepareOutcome.Attached(flowId)
        }
        // A background download that completed while the user was away leaves
        // a Ready summary nobody observes. It must not block a NEW install:
        // release the preparation slot/workspace, but keep the archive (the
        // whole point of the durable store) so it is offered for reuse.
        if (active && current is InstallFlowState.Ready && !hasObservers()) {
            releaseUnobservedReady(current)
        }
        val afterRelease = _state.value
        if (afterRelease is InstallFlowState.Preparing ||
            afterRelease is InstallFlowState.ReuseAvailable ||
            afterRelease is InstallFlowState.Ready ||
            afterRelease is InstallFlowState.Installing
        ) {
            val busy = busyFrom(afterRelease)
            Logger.w(TAG, "prepare() rejected: another RootFS operation is active (${busy.activeTitle})")
            // The coordinator's state belongs to the ACTIVE flow and is never
            // overwritten by a rejected request. The requesting ViewModel owns
            // its own busy projection, so screen A keeps showing real progress.
            return PrepareOutcome.Busy(busy)
        }
        // A cancellation cleanup may still be finishing on disk. The registry
        // still owns the slot; claim() below rejects with an honest busy state.
        val flowId = UUID.randomUUID().toString()
        val ownerToken = UUID.randomUUID().toString()
        val operation = operationRegistry?.claim(
            OperationRegistry.OperationSpec(
                id = flowId,
                ownerToken = ownerToken,
                type = flowType(selection),
                policy = OperationRegistry.Policy.FOREGROUND_ONLY,
                title = selectionTitle(selection) ?: "RootFS",
                description = selectionDescription(selection),
                slot = OperationRegistry.ROOTFS_SLOT,
                phase = if (selection is InstallSelection.Distro) {
                    OperationRegistry.Phase.DOWNLOADING
                } else {
                    OperationRegistry.Phase.ANALYZING
                },
                cancellable = true
            )
        )
        if (operation is OperationRegistry.Claim.Busy) {
            val busy = busyFrom(operation.active)
            Logger.w(TAG, "prepare() rejected: RootFS slot held by ${operation.active.id}")
            return PrepareOutcome.Busy(busy)
        }

        activeFlowId = flowId
        activeOwnerToken = ownerToken
        activeSelection = selection
        if (observerToken.isNotBlank()) observe(observerToken, flowId)
        operationRegistry?.registerCancelHandler(flowId, ownerToken) { cancelOwned(flowId) }

        pending = null
        activeArchiveIdentity = null
        reuseDecision = null
        val workspaceId = UUID.randomUUID().toString()
        activeWorkspaceId = workspaceId
        // Issue #5 (2026-09-03): one weighted monotonic tracker for the WHOLE
        // flow (download → analyze → extract → fix → finalize → verify), so
        // stage transitions no longer restart the bar at 0. Fresh per flow.
        progressTracker = newProgressTracker()
        val generation = ++flowGeneration
        _state.value = InstallFlowState.Preparing(initialStep(selection), 0f)
        syncRegistry(_state.value)

        activeJob = scope.launch {
            fun publish(state: InstallFlowState) = publishFlow(generation, state)
            try {
                val source = when (selection) {
                    is InstallSelection.Distro -> {
                        publish(InstallFlowState.Preparing(InstallStep.DOWNLOADING, 0f))
                        prepareDistroSource(selection.manifest, generation)
                    }
                    is InstallSelection.File -> {
                        tryTakePersistableUriPermission(selection.uri)
                        PreparedSource(selection.uri, null)
                    }
                }

                // A catalog archive has a real transfer stage. A local file
                // has none: completing that weight unconditionally would push
                // analysis/extraction past their bands on the UI bar.
                if (selection is InstallSelection.Distro) {
                    progressTracker?.complete(STAGE_DOWNLOADING)
                }
                publish(InstallFlowState.Preparing(InstallStep.ANALYZING, progressTracker?.update(STAGE_ANALYZING, null) ?: 0f))
                val analysis = installer.analyze(
                    workspaceId = workspaceId,
                    sourceUri = source.uri,
                    expectedSha256 = source.expectedSha256,
                    onProgress = { progress ->
                        // Issue #5: the analyzer's fraction rides the shared
                        // weighted scale; a null (unknown content length) leaves
                        // the bar where it is instead of inventing a value.
                        publish(
                            InstallFlowState.Preparing(
                                InstallStep.ANALYZING,
                                progressTracker?.update(STAGE_ANALYZING, analyzeFraction(progress)),
                                progress.currentEntryName
                            )
                        )
                    },
                    // 2026-09-01: hand the installer the distro's bundled
                    // linexa.yaml (Debian/Ubuntu) — applied only when the
                    // archive carries no NATIVE Linexa metadata of its own
                    // (a legacy .tiny.yaml stays a lower-priority compat
                    // source). 2026-09-03: version-aware selection — a
                    // `<distro>-<version>.linexa.yaml` asset is preferred
                    // over the generic `<distro>.linexa.yaml` when the
                    // catalog's version matches (issue #10/#11 precedence).
                    bundledMetadata = when (selection) {
                        is InstallSelection.Distro ->
                            bundledRootfsMetadata?.forDistro(
                                selection.manifest.id,
                                selection.manifest.version
                            )
                        is InstallSelection.File -> null
                    }
                )

                when (analysis) {
                    is AnalyzeResult.Failure -> {
                        // An archive that cannot be analyzed is not installable:
                        // never offer it again as a reusable download. The
                        // persistent artifact is the only thing invalidated —
                        // no unrelated partial is touched.
                        source.archiveIdentity?.let { identity ->
                            archiveStore.invalidate(identity, analysis.reason)
                        }
                        cleanupWorkspace(workspaceId)
                        publish(InstallFlowState.Failed(analysis.reason))
                    }
                    is AnalyzeResult.Success -> {
                        val summary = buildSummary(
                            workspaceId,
                            selection,
                            analysis,
                            reusedArchive = source.reused,
                            archiveVerified = source.expectedSha256 != null
                        )
                        pending = Pending(selection, workspaceId, summary, analysis, source.expectedSha256 != null)
                        publish(InstallFlowState.Ready(summary))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(TAG, "Install preparation failed", e)
                cleanupWorkspace(workspaceId)
                publish(
                    InstallFlowState.Failed(
                        e.message ?: localized(
                            R.string.operation_error_preparation_failed,
                            "Preparation failed"
                        )
                    )
                )
            }
        }
        return PrepareOutcome.Started(flowId)
    }

    /**
     * User confirmed the [InstallFlowState.Ready] summary, optionally with an
     * edited [containerName] (the display name of the new workspace), and
     * chose an access [accessProfile].
     *
     * The profile default is [WorkspaceAccessProfile.LEGACY] on purpose: a
     * caller that does not know about profiles must not silently assign a new
     * one. The interactive confirmation UI always passes the user's explicit
     * choice (Recommended is only its initial selection). The profile is
     * carried in [Pending] and written in the same insert as the rest of the
     * workspace metadata.
     */
    fun confirm(
        containerName: String,
        accessProfile: WorkspaceAccessProfile = WorkspaceAccessProfile.LEGACY
    ) {
        val current = _state.value
        if (current !is InstallFlowState.Ready) return
        val base = pending ?: return
        val name = containerName.trim().ifBlank { current.summary.containerCode }
        val p = base.copy(containerName = name, accessProfile = accessProfile)
        pending = p

        // Transition out of Ready SYNCHRONOUSLY: the confirmation screen pops
        // itself immediately after calling this, and its `onCleared` must not
        // cancel a flow the user just committed (cancel() only aborts
        // non-terminal flows now that Installing is cancellable too).
        _state.value = InstallFlowState.Installing(InstallStep.EXTRACTING, null)
        val generation = ++flowGeneration
        syncRegistry(_state.value)

        activeJob = scope.launch {
            fun publish(state: InstallFlowState) = publishFlow(generation, state)
            // R2 hardening: once the finalizer has persisted Ready, this flow
            // is committed. A later cleanup/logging failure must not reach the
            // outer catch and rewrite the row as Broken. Declared outside the
            // try so the catch can see it.
            var finalizedReady = false
            try {
                // re-verify free space at the moment of commit — time
                // has passed since the analysis estimate and other installs may
                // have consumed space since. Fails BEFORE the workspace row is
                // created (no half-Importing row for a storage-rejected install).
                val availableBytes = application.filesDir.usableSpace
                val requiredFreeBytes = p.summary.requiredFreeBytes
                if (requiredFreeBytes > 0 && availableBytes < requiredFreeBytes) {
                    Logger.w(TAG, "Disk space re-check failed at confirm: need ${FileSizeFormatter.format(requiredFreeBytes)}, have ${FileSizeFormatter.format(availableBytes)}")
                    cleanupWorkspace(p.workspaceId)
                    publish(
                        InstallFlowState.Failed(
                            localized(
                                R.string.operation_error_insufficient_space,
                                "Insufficient disk space to install: need ~%1\$s, have %2\$s",
                                FileSizeFormatter.format(requiredFreeBytes),
                                FileSizeFormatter.format(availableBytes)
                            )
                        )
                    )
                    return@launch
                }

                createWorkspaceRow(p)

                // 2026-09-02 ("Now processing" fix): the extractor emits two
                // interleaved event kinds on the EXTRACTING phase — checkpoint
                // fraction events (entry = null) and tar `-v` entry events
                // (fraction = null). Neither may clobber the other's last value
                // in the UI state, so this mapper keeps the entry channel's
                // latest value and feeds BOTH through the shared weighted
                // tracker (issue #5): the fraction channel advances the bar;
                // entry-only events leave the bar exactly where it was instead
                // of dropping it to a stage boundary.
                var lastEntry: String? = null
                when (val result = installer.install(p.workspaceId, p.analysis) { progress ->
                    when (progress.phase) {
                        InstallPhase.EXTRACTING -> {
                            progressTracker?.update(STAGE_EXTRACTING, progress.fraction)
                            progress.currentEntryName?.let { lastEntry = it }
                        }
                        InstallPhase.FIXING -> progressTracker?.complete(STAGE_FIXING)
                        InstallPhase.FINALIZING -> progressTracker?.complete(STAGE_FINALIZING)
                        InstallPhase.ANALYZING -> Unit // analyze owns its own stage; install never re-runs it
                    }
                    publish(
                        InstallFlowState.Installing(
                            stepOf(progress.phase),
                            progressTracker?.overallNullable,
                            progress.currentEntryName ?: lastEntry
                        )
                    )
                }) {
                    is InstallResult.Success -> {
                        // R2: never show a success card before the rootfs has
                        // passed the shared finalizer and `Ready` + the
                        // post-install metadata were persisted in ONE atomic
                        // mutation. A dead DB row or a status conflict must
                        // surface as failure, never as a completed install.
                        publish(
                            InstallFlowState.Installing(
                                InstallStep.VERIFYING,
                                progressTracker?.update(STAGE_VERIFYING, 0f) ?: 0.98f,
                                null
                            )
                        )
                        val currentRow = repository.getById(p.workspaceId)
                        if (currentRow == null) {
                            Logger.e(
                                TAG,
                                "Workspace row for ${p.workspaceId} vanished before finalization — not showing success"
                            )
                            publish(
                                InstallFlowState.Failed(
                                    persistenceFailureCopy(),
                                    workspaceId = p.workspaceId
                                )
                            )
                        } else {
                            val metadata = successMetadataTransform(
                                p = p,
                                sha256 = result.sha256,
                                baseRuntimeConfig = currentRow.runtimeConfig
                            )
                            when (
                                val outcome = rootFsFinalizer.finalize(
                                    RootFsVerificationPlan.forInstall(p.workspaceId, p.analysis),
                                    metadata
                                )
                            ) {
                                is RootFsFinalizationResult.Ready -> {
                                    finalizedReady = true
                                    // Best-effort: Ready is the committed
                                    // truth. Reclaiming the archive cache must
                                    // never turn a verified install into a
                                    // failure (audit finding: the outer catch
                                    // used to downgrade Ready to Broken here).
                                    deleteDownloadCacheBestEffort(p.workspaceId)
                                    publish(InstallFlowState.Completed(p.workspaceId))
                                    Logger.i(
                                        TAG,
                                        "Install completed for ${p.workspaceId} " +
                                            "(sha256=${result.sha256}, verified=${p.sha256Verified})"
                                    )
                                }
                                is RootFsFinalizationResult.Failed -> {
                                    Logger.w(
                                        TAG,
                                        "Rootfs finalization failed for ${p.workspaceId}: ${outcome.reason}"
                                    )
                                    publish(
                                        InstallFlowState.Failed(
                                            outcome.reason,
                                            workspaceId = p.workspaceId
                                        )
                                    )
                                }
                                RootFsFinalizationResult.WorkspaceMissing -> {
                                    Logger.e(
                                        TAG,
                                        "Workspace row for ${p.workspaceId} vanished during finalization"
                                    )
                                    publish(
                                        InstallFlowState.Failed(
                                            persistenceFailureCopy(),
                                            workspaceId = p.workspaceId
                                        )
                                    )
                                }
                                is RootFsFinalizationResult.StatusConflict -> {
                                    Logger.w(
                                        TAG,
                                        "Workspace ${p.workspaceId} moved to ${outcome.current} " +
                                            "during finalization — not overwriting it"
                                    )
                                    publish(
                                        InstallFlowState.Failed(
                                            localized(
                                                R.string.operation_error_installation_failed,
                                                "Installation failed"
                                            ),
                                            workspaceId = p.workspaceId
                                        )
                                    )
                                }
                            }
                        }
                    }
                    is InstallResult.Failure -> {
                        Logger.w(TAG, "Install failed for ${p.workspaceId}: ${result.reason}")
                        repository.updateStatus(p.workspaceId, WorkspaceStatus.Broken(result.reason))
                        publish(InstallFlowState.Failed(result.reason, workspaceId = p.workspaceId))
                    }
                }
            } catch (e: CancellationException) {
                // a user cancel during Installing. abortActive owns
                // the teardown (it joins this job, then deletes the workspace
                // row + directory) — the job itself must not write a Broken
                // status or a Failed state on the way out.
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: localized(
                    R.string.operation_error_installation_failed,
                    "Installation failed"
                )
                if (finalizedReady) {
                    // The finalizer already committed Ready. Everything after
                    // that point (cache reclamation, logging) is best-effort;
                    // downgrading the row here would falsely mark a verified
                    // workspace Broken.
                    Logger.e(
                        TAG,
                        "Post-finalization step failed for ${p.workspaceId}; " +
                            "the workspace is already Ready and is not downgraded",
                        e
                    )
                    publish(InstallFlowState.Completed(p.workspaceId))
                    return@launch
                }
                val current = try {
                    repository.getById(p.workspaceId)
                } catch (readError: Exception) {
                    Logger.e(TAG, "Could not re-read ${p.workspaceId} after failure", readError)
                    null
                }
                if (current?.status is WorkspaceStatus.Ready) {
                    // A concurrent writer (or a finalizer that committed before
                    // the exception) owns a verified row; never overwrite it.
                    Logger.e(
                        TAG,
                        "Not downgrading Ready workspace ${p.workspaceId} after a failure",
                        e
                    )
                    publish(InstallFlowState.Failed(reason, workspaceId = p.workspaceId))
                    return@launch
                }
                Logger.e(TAG, "Install failed for ${p.workspaceId}", e)
                repository.updateStatus(p.workspaceId, WorkspaceStatus.Broken(reason))
                publish(InstallFlowState.Failed(reason, workspaceId = p.workspaceId))
            }
        }
    }

    /**
     * Aborts a flow the user has not committed, or one they explicitly cancel
     * while it is installing. The cancelled job keeps running
     * until its next suspension/cancellation check, so the workspace is
     * deleted only after the job has finished: deleting the
     * directory underneath a still-running writer can orphan paths and
     * resurrect files inside a tree being removed.
     */
    fun cancel() = cancelOwned(flowId = null)

    /**
     * Explicit, owner-checked cancellation from the install screen.
     *
     * [flowId] null is the compatibility path used by older call sites; it
     * cancels whatever is active. The UI always passes the flow it is looking
     * at, so a stale screen cannot cancel a newer operation.
     */
    fun cancelOwned(flowId: String?): Boolean {
        val currentFlow = activeFlowId
        if (flowId != null && currentFlow != null && flowId != currentFlow) {
            Logger.w(TAG, "cancelOwned($flowId) ignored: active flow is $currentFlow")
            return false
        }
        return when (_state.value) {
            is InstallFlowState.Preparing,
            is InstallFlowState.ReuseAvailable,
            is InstallFlowState.Ready,
            is InstallFlowState.Installing -> {
                abortActive()
                true
            }
            else -> false
        }
    }

    /**
     * The current flow id, for an observing ViewModel. Null when this screen
     * is showing a rejected/missing flow.
     */
    fun flowId(): String? = activeFlowId

    /**
     * Attaches a screen opened from the Activity Process Manager (install
     * route with no selection) to the currently active flow. Returns null when
     * there is nothing active to return to.
     */
    fun attachObservedFlow(observerToken: String): String? {
        val id = activeFlowId ?: return null
        val current = _state.value
        if (current !is InstallFlowState.Preparing &&
            current !is InstallFlowState.ReuseAvailable &&
            current !is InstallFlowState.Ready &&
            current !is InstallFlowState.Installing
        ) {
            return null
        }
        if (observerToken.isNotBlank()) observe(observerToken, id)
        return id
    }

    /**
     * A screen is leaving. An uncommitted flow is abandoned only after a short
     * grace period with no observer left — that grace is what makes Activity
     * recreation (old ViewModel clears, new one prepares the same selection)
     * safe. A committed Installing flow is never cancelled by navigation.
     */
    fun detach(observerToken: String) {
        val flowId = observers.remove(observerToken) ?: return
        detachJobs.remove(observerToken)?.cancel()
        if (observers.values.any { it == flowId }) return
        val current = _state.value
        if (current !is InstallFlowState.Preparing &&
            current !is InstallFlowState.ReuseAvailable &&
            current !is InstallFlowState.Ready
        ) {
            return
        }
        // The transfer belongs to the foreground DownloadService, not to this
        // coroutine or the screen. Losing the last observer during DOWNLOADING
        // must NOT cancel it: that is exactly what lets the user leave the
        // install flow and keep downloading. An explicit Back/cancel still
        // stops it through cancelOwned().
        if (current is InstallFlowState.Preparing &&
            current.step == InstallStep.DOWNLOADING &&
            activeArchiveIdentity != null
        ) {
            return
        }
        if (activeFlowId != flowId) return
        detachJobs[observerToken] = scope.launch {
            kotlinx.coroutines.delay(DETACH_CANCEL_GRACE_MS)
            if (observers.values.none { it == flowId }) {
                cancelOwned(flowId)
            }
        }
    }

    /**
     * Localize an operation message without letting resource resolution break
     * the workflow.
     *
     * This class is also constructed in plain JVM tests with a mocked
     * `Application` that has no resources. Localization is a presentation
     * concern; a failure to resolve it must never abort an install or replace a
     * real state transition with an exception. Production resolves through
     * [linexaString]; the English fallback is only the last-resort safety net.
     */
    private fun localized(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        runCatching { application.linexaString(resId, *args) }
            .getOrElse { String.format(Locale.ROOT, fallback, *args) }

    private fun busyFrom(state: InstallFlowState): InstallFlowState.Busy = when (state) {
        is InstallFlowState.Preparing -> InstallFlowState.Busy(
            reason = reasonFor(state),
            activeTitle = selectionTitle(pending?.selection),
            activePhase = state.step.name
        )
        is InstallFlowState.Ready -> InstallFlowState.Busy(
            reason = localized(
                R.string.operation_busy_analysis_confirm,
                "RootFS analysis is waiting for confirmation"
            ),
            activeTitle = state.summary.distroLabel,
            activePhase = "CONFIRM"
        )
        is InstallFlowState.ReuseAvailable -> InstallFlowState.Busy(
            reason = localized(
                R.string.operation_busy_analysis_confirm,
                "RootFS download is waiting for a choice"
            ),
            activeTitle = state.archive.distroLabel,
            activePhase = "REUSE"
        )
        is InstallFlowState.Installing -> InstallFlowState.Busy(
            reason = localized(
                R.string.operation_busy_install_running,
                "A RootFS installation is already running"
            ),
            activeTitle = pending?.summary?.distroLabel,
            activePhase = state.step.name
        )
        else -> InstallFlowState.Busy(
            reason = localized(
                R.string.operation_busy_operation_running,
                "A RootFS operation is already running"
            )
        )
    }

    private fun busyFrom(active: OperationRegistry.OperationSnapshot): InstallFlowState.Busy =
        InstallFlowState.Busy(
            reason = localized(
                R.string.operation_busy_slot_owned,
                "Another RootFS operation owns the installation slot"
            ),
            activeTitle = active.title,
            activePhase = active.phase.name
        )

    private fun reasonFor(state: InstallFlowState.Preparing): String = when (state.step) {
        InstallStep.DOWNLOADING -> localized(
            R.string.operation_busy_downloading,
            "A RootFS download is already running"
        )
        InstallStep.ANALYZING -> localized(
            R.string.operation_busy_analyzing,
            "A RootFS archive is already being analyzed"
        )
        InstallStep.EXTRACTING -> localized(
            R.string.operation_busy_install_running,
            "A RootFS installation is already running"
        )
        InstallStep.FIXING -> localized(
            R.string.operation_busy_install_running,
            "A RootFS installation is already running"
        )
        InstallStep.FINALIZING -> localized(
            R.string.operation_busy_install_running,
            "A RootFS installation is already running"
        )
        InstallStep.VERIFYING -> localized(
            R.string.operation_busy_verifying,
            "A RootFS installation is already being verified"
        )
    }

    // ── preparation helpers ─────────────────────────────────────────────

    private suspend fun prepareDistroSource(
        manifest: DistroManifest,
        generation: Long
    ): PreparedSource {
        val resolved = resolveSource(manifest)
            ?: throw IllegalStateException("Could not resolve a download URL for ${manifest.displayName}")
        val archiveFileName = resolved.downloadUrl.substringAfterLast('/').substringBefore('?')
        val request = RootFsArchiveRequest(
            distroId = manifest.id,
            displayName = manifest.displayName,
            version = manifest.version,
            downloadUrl = resolved.downloadUrl,
            checksumUrl = resolved.checksumUrl,
            checksumFormat = resolved.checksumFormat,
            checksumLookupName = archiveFileName,
            sha256 = resolved.sha256,
            expectedSizeBytes = resolved.sizeBytes
        )
        val identity = archiveStore.identityFor(request)
        activeArchiveIdentity = identity
        Logger.i(TAG, "Preparing RootFS archive $identity (${manifest.displayName} ${manifest.version})")

        // A transfer already running for this identity is attached to, not
        // restarted: the service owns it and will complete the same future.
        val transfer = archiveHub.state.value[identity]
        val transferRunning = transfer?.state == RootFsArchiveState.DOWNLOADING ||
            transfer?.state == RootFsArchiveState.PAUSED

        val requestDigest = request.sha256?.trim()?.takeIf { it.isNotEmpty() }

        var force = false
        if (!transferRunning) {
            val record = archiveStore.findReady(identity)
            // This prompt returns the completed file directly, so it must
            // apply the same digest rule as the downloader's reuse path.
            val digestMatches = record?.isVerifiedFor(requestDigest) ?: (requestDigest == null)
            if (record != null && !digestMatches) {
                Logger.w(
                    TAG,
                    "Cached archive $identity was verified against a different digest — downloading again"
                )
            }
            if (record != null && digestMatches) {
                val completed = archiveStore.completedFileFor(record)
                if (completed == null) {
                    // Metadata says ready but the file vanished underneath us.
                    archiveStore.invalidate(identity, "Completed archive file is missing")
                } else {
                    publishFlow(
                        generation,
                        InstallFlowState.ReuseAvailable(record.toReusableArchive())
                    )
                    val decision = CompletableDeferred<ArchiveReuseDecision>()
                    reuseDecision = decision
                    val choice = try {
                        decision.await()
                    } finally {
                        reuseDecision = null
                    }
                    if (choice == ArchiveReuseDecision.USE_EXISTING) {
                        Logger.i(TAG, "Reusing validated RootFS archive $identity")
                        return PreparedSource(
                            uri = fileUriFactory(completed),
                            expectedSha256 = record.expectedSha256.takeIf { record.checksumVerified },
                            archiveIdentity = identity,
                            reused = true
                        )
                    }
                    force = true
                }
            }
        }

        val outcome = downloadArchive(request, identity, force, generation)
        return when (outcome) {
            is RootFsDownloadHub.Outcome.Success -> PreparedSource(
                uri = Uri.fromFile(outcome.file),
                expectedSha256 = outcome.expectedSha256,
                archiveIdentity = identity,
                reused = outcome.reused
            )
            is RootFsDownloadHub.Outcome.Failure -> throw IllegalStateException(outcome.reason)
            RootFsDownloadHub.Outcome.Cancelled -> throw IllegalStateException(
                localized(
                    R.string.install_download_cancelled,
                    "Download cancelled"
                )
            )
        }
    }

    /**
     * Hands the transfer to the foreground service and waits for its outcome.
     *
     * The service is the executor: this coroutine is only a rendezvous waiter,
     * so closing the install screen (or an Activity recreation) cannot cancel
     * the transfer. If a device refuses a background foreground-service start,
     * the exact same [RootFsArchiveDownloader] runs in-process instead of
     * losing the download.
     */
    private suspend fun downloadArchive(
        request: RootFsArchiveRequest,
        identity: String,
        force: Boolean,
        generation: Long
    ): RootFsDownloadHub.Outcome = coroutineScope {
        publishDownloadProgress(generation, 0L, null)
        // A live transfer is attached to — resetting the hub would drop the
        // progress/waiters of the service that is already doing the work.
        val live = archiveHub.state.value[identity]
        val attach = live != null && (
            live.state == RootFsArchiveState.DOWNLOADING ||
                live.state == RootFsArchiveState.PAUSED
            )
        if (!attach) archiveHub.reset(identity)
        val outcome = archiveHub.expect(identity)
        val started = runCatching {
            ContextCompat.startForegroundService(
                application,
                DownloadService.archiveIntent(application, request, force)
            )
        }.onFailure {
            Logger.w(
                TAG,
                "Could not start the foreground download service (${it.message}); " +
                    "continuing in-process so the archive is not lost"
            )
        }.isSuccess

        if (!started) {
            return@coroutineScope archiveDownloader.download(request, force) { downloaded, total ->
                publishDownloadProgress(generation, downloaded, total)
            }
        }

        val progressObserver = launch {
            archiveHub.state.collect { transfers ->
                val transfer = transfers[identity] ?: return@collect
                if (transfer.state != RootFsArchiveState.DOWNLOADING) return@collect
                publishDownloadProgress(generation, transfer.bytesDone, transfer.bytesTotal)
            }
        }
        try {
            outcome.await()
        } finally {
            progressObserver.cancel()
            archiveHub.forget(identity)
        }
    }

    private fun publishDownloadProgress(generation: Long, downloaded: Long, total: Long?) {
        val fraction = total?.takeIf { it > 0L }
            ?.let { (downloaded.toDouble() / it.toDouble()).toFloat().coerceIn(0f, 1f) }
        publishFlow(
            generation,
            InstallFlowState.Preparing(
                step = InstallStep.DOWNLOADING,
                progress = progressTracker?.update(STAGE_DOWNLOADING, fraction)
            )
        )
    }

    /** "Use existing download" on the [InstallFlowState.ReuseAvailable] card. */
    fun useExistingArchive(): Boolean = resolveReuseDecision(ArchiveReuseDecision.USE_EXISTING)

    /** "Download again" on the [InstallFlowState.ReuseAvailable] card. */
    fun downloadAgain(): Boolean = resolveReuseDecision(ArchiveReuseDecision.DOWNLOAD_AGAIN)

    private fun resolveReuseDecision(decision: ArchiveReuseDecision): Boolean {
        if (_state.value !is InstallFlowState.ReuseAvailable) return false
        val waiter = reuseDecision ?: return false
        if (!waiter.complete(decision)) return false
        if (decision == ArchiveReuseDecision.DOWNLOAD_AGAIN) {
            // Leave the choice card immediately; downloadArchive publishes the
            // real transfer progress as soon as the service reports it.
            publishFlow(
                flowGeneration,
                InstallFlowState.Preparing(
                    InstallStep.DOWNLOADING,
                    progressTracker?.update(STAGE_DOWNLOADING, 0f) ?: 0f
                )
            )
        }
        return true
    }

    /**
     * Stops an unfinished transfer from the notification's service. Only the
     * partial file is discarded by the service; a completed archive is never
     * touched here (see [abortActive]).
     */
    private fun requestForegroundArchiveCancel(identity: String) {
        runCatching {
            ContextCompat.startForegroundService(
                application,
                DownloadService.archiveCancelIntent(application, identity)
            )
        }.onFailure {
            // The service may already be gone; its partial download still
            // resumes on the next attempt, which is safer than guessing at a
            // file deletion from here.
            Logger.w(
                TAG,
                "Could not deliver cancel to the download service for $identity: ${it.message}"
            )
        }
    }

    private suspend fun resolveSource(manifest: DistroManifest): ResolvedDownload? {
        return when (val source = manifest.source) {
            is DistroSource.Resolved -> {
                val resolver = resolverRegistry.resolverFor(source.resolverId)
                if (resolver == null) {
                    Logger.w(TAG, "No resolver registered for id: ${source.resolverId}")
                    return null
                }
                try {
                    resolver.resolve(source)
                } catch (e: Exception) {
                    Logger.w(TAG, "Resolver '${source.resolverId}' failed for ${manifest.id}: ${e.message}")
                    null
                }
            }
            // Direct and LRS sources need no lookup; one shared mapping keeps
            // the inline digest on the same path as a sidecar checksum.
            else -> source.staticDownload()
        }
    }

    /**
     * resolves the display identity from the probe result (falling
     * back to the user's selection when detection failed) and collects every
     * number the confirmation card needs — detected distro/arch, required
     * storage, required free space (extracted + archive + slack), archive
     * size, entry count, and the current free space.
     *
     * when the archive declared its own metadata, that declaration is
     * already what `analysis.identity` carries (the installer prefers it over
     * the probe), and the author's suggested presentation
     * ([DeclaredPresentation]) becomes the pre-filled container name — the
     * user can still edit it, so a declaration influences the default and
     * never overrides the person installing.
     *
     * presentation is read from [RootFsDescriptor.presentation], not
     * from `descriptor.metadata`, so a legacy `.tiny.yaml` image gets its name
     * and description too. That is the *only* thing a legacy file contributes:
     * [declaredMetadata] below stays null for it, so the identity row, the
     * "read from the archive" note and every fact-consuming stage still come
     * from the probe. Reading `metadata?.presentation` here would have left
     * 's one user-visible benefit unreachable.
     */
    private suspend fun buildSummary(
        workspaceId: String,
        selection: InstallSelection,
        analysis: AnalyzeResult.Success,
        reusedArchive: Boolean = false,
        archiveVerified: Boolean = false
    ): InstallSummary {
        val identity = analysis.identity
        val (fallbackName, fallbackVersion) = when (selection) {
            is InstallSelection.Distro -> selection.manifest.displayName to selection.manifest.version
            is InstallSelection.File -> selection.distroName to selection.distroVersion
        }
        val detected = identity.detected
        val distroName = if (detected) identity.distroName else fallbackName
        val version = if (detected && identity.version != "unknown") identity.version else fallbackVersion
        val archAbi = if (detected) identity.arch.abi else "arm64-v8a"
        val versionForLabel = version.takeIf { !it.isBlank() && !it.equals("unknown", ignoreCase = true) }.orEmpty()
        val declared = analysis.descriptor.metadata
        // whichever format supplied it (native `linexa.metadata` or a
        // legacy `.tiny.yaml`) — see RootFsDescriptor.presentation.
        val presentation = analysis.descriptor.presentation
        val label = presentation?.displayName?.takeIf { it.isNotBlank() }
            ?: listOf(distroName, versionForLabel).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "workspace" }
        val containerCode = slugify(label)
        return InstallSummary(
            workspaceId = workspaceId,
            containerCode = containerCode,
            distroLabel = label,
            distroName = distroName,
            version = version,
            archAbi = archAbi,
            identity = identity,
            detected = detected,
            requiredStorageBytes = analysis.requiredStorageBytes,
            requiredFreeBytes = analysis.requiredFreeBytes,
            archiveBytes = analysis.archiveBytes,
            totalEntries = analysis.totalEntries,
            availableBytes = application.filesDir.usableSpace,
            overwritesExisting = containerNameInUse(containerCode),
            declaredMetadata = declared,
            declarationWarnings = analysis.descriptor.warnings,
            description = presentation?.description,
            metadataSource = analysis.descriptor.source,
            reusedArchive = reusedArchive,
            archiveVerified = archiveVerified
        )
    }

    /** True if any existing workspace's display name slugifies to [containerCode]. */
    private suspend fun containerNameInUse(containerCode: String): Boolean {
        val code = containerCode.lowercase(Locale.ROOT)
        return repository.observeAll().first().any { ws -> slugify(ws.displayName).lowercase(Locale.ROOT) == code }
    }

    // ── confirm helpers ─────────────────────────────────────────────────

    private suspend fun createWorkspaceRow(p: Pending) {
        val summary = p.summary
        val installAttributes = when (val selection = p.selection) {
            is InstallSelection.Distro ->
                mapOf(DownloadService.ATTR_DISTRO_ID to selection.manifest.id) +
                    LrsProvenance.attributesFor(selection.manifest)
            is InstallSelection.File -> mapOf(ImportService.ATTR_SOURCE_URI to selection.uri.toString()) +
                detectedDistroIdAttributes(p.analysis)
        }
        // Workspace Permission Profiles,: the profile is part of the
        // SAME row insert as every other install attribute — never a second
        // write and never a half-created workspace carrying the choice. The
        // codec owns the only keys written; unrelated attributes are merged,
        // not replaced.
        val attributes = installAttributes + WorkspaceAccessPolicy.attributesFor(p.accessProfile)
        val avatarLetter = when (val selection = p.selection) {
            is InstallSelection.Distro -> selection.manifest.avatarLetter
            is InstallSelection.File -> summary.distroName.firstOrNull()?.toString()?.uppercase() ?: "W"
        }
        val avatarColorHex = when (val selection = p.selection) {
            is InstallSelection.Distro -> selection.manifest.avatarColorHex
            is InstallSelection.File -> "#E8734A"
        }
        val metadata = WorkspaceMetadata(
            id = p.workspaceId,
            status = WorkspaceStatus.Importing(0f),
            // persist the PROBE-RESOLVED identity, not a hardcoded
            // "arm64-v8a" guess — the confirmation card showed it, so the
            // stored record must match.
            distro = DistroInfo(summary.distroName, summary.version, summary.archAbi),
            displayName = p.containerName,
            avatarLetter = avatarLetter,
            avatarColorHex = avatarColorHex,
            rootfsPath = fileManager.getRootfsPath(p.workspaceId).absolutePath,
            createdAt = Instant.now().toEpochMilli(),
            runtimeConfig = RuntimeConfig(),
            terminalSettings = TerminalSettings(),
            // A profiled workspace stores only explicit overrides, so creation
            // starts empty; Legacy keeps its historical empty-at-creation map
            // and receives the full defaults-merged map after extraction.
            // Profile defaults are NEVER seeded here (ADR-40).
            featureToggles = WorkspaceAccessPolicy.initialFeatureToggles(
                profile = p.accessProfile,
                legacyDefaults = emptyMap()
            ),
            attributes = attributes
        )
        repository.insert(metadata)
    }

    /**
     * The distro identity the confirmation card showed, persisted as a stable
     * catalog/profile reference under the same
     * [DownloadService.ATTR_DISTRO_ID] key every consumer already reads.
     *
     * The analysis resolved the archive's distro (embedded profile › built-in
     * profile › probe — 's precedence) and the confirmation screen
     * rendered its branded logo from exactly that identity. The installed row
     * must carry the same reference, or the installed list drops the profile
     * the user just saw and only the next process start's backfill would
     * repair it ([WorkspaceMetadataBackfillManager] runs at startup, not
     * after an in-session install).
     *
     * The governing profile's own id is the stable reference — it is what the
     * profile system resolved, and what the UI's icon registry re-resolves at
     * render time (with its alias handling, e.g. profile "arch" and catalog
     * "archlinux" select the same logo). The probe enum's existing catalog
     * mapping ([RootFsIdentityReader.catalogIdFor]) is the fallback. Empty
     * when the archive could not be identified — the row keeps its letter
     * avatar, never a fake brand.
     */
    private fun detectedDistroIdAttributes(analysis: AnalyzeResult.Success): Map<String, String> {
        val profileId = analysis.profileId
            .takeIf { it.isNotBlank() && it != RootFsProfileResolver.GENERIC_PROFILE.id }
        val catalogId = profileId
            ?: RootFsIdentityReader.catalogIdFor(analysis.identity.distroId)
            ?: return emptyMap()
        return mapOf(DownloadService.ATTR_DISTRO_ID to catalogId)
    }

    /**
     * Post-install metadata mirror — same shape as ImportService/DownloadService
     * (launch-config snapshot, feature-toggle defaults, sha256
     * attributes), so workspaces created through the confirmed UI flow carry
     * the same records as background/retry installs.
     *
     * The transform is pure: every file read and capability probe above it runs
     * OUTSIDE the row mutex, and the returned lambda only copies already-computed
     * values into the row the finalizer passes in. The finalizer applies it in
     * the same atomic mutation that writes `Ready`, so a concurrent writer can
     * never be reverted by a separate whole-row write.
     */
    private fun successMetadataTransform(
        p: Pending,
        sha256: String,
        baseRuntimeConfig: RuntimeConfig
    ): (WorkspaceMetadata) -> WorkspaceMetadata {
        val verifiedAttr = if (p.sha256Verified) mapOf("sha256Verified" to "true") else emptyMap()
        val mirrored = mirrorLaunchConfig(p.workspaceId, baseRuntimeConfig)
        val declaredFeatures = readDeclaredFeatureOverrides(p.workspaceId)
        // Workspace Permission Profiles,: a Legacy workspace keeps
        // the historical full defaults-merged map; a profiled workspace stores
        // ONLY explicit overrides, so the resolved profile defaults must not
        // be copied into `featureToggles` (ADR-40).
        val legacyToggles = resolveFeatureToggles(
            defaults = WorkspaceContent.builtinFeatureDefaults,
            overrides = declaredFeatures
        )
        val initialToggles = WorkspaceAccessPolicy.initialFeatureToggles(
            profile = p.accessProfile,
            legacyDefaults = legacyToggles
        )
        // Align the confirmed install with ImportService: an explicit
        // `linexa.features.desktop` in the archive is a real intent, not the
        // defaults-merged `desktop=false` every workspace carries. Desktop
        // stays capability-driven; this marker only records that a choice was
        // made (the profile never forces or invents desktop).
        val desktopIntent = WorkspaceCapabilities.desktopIntentAttribute(declaredFeatures)
        val desktopCapable = RootFsCapabilityProbe
            .hasDesktopCapability(fileManager.getRootfsPath(p.workspaceId))
        val catalogProvenance = (p.selection as? InstallSelection.Distro)
            ?.let { LrsProvenance.attributesFor(it.manifest, sha256) }
            .orEmpty()
        return { row ->
            row.copy(
                runtimeConfig = mirrored,
                featureToggles = initialToggles,
                attributes = row.attributes +
                    ("sha256" to sha256) +
                    verifiedAttr +
                    catalogProvenance +
                    (WorkspaceCapabilities.ATTR_DESKTOP to desktopCapable.toString()) +
                    (desktopIntent?.let {
                        mapOf(WorkspaceCapabilities.ATTR_DESKTOP_INTENT to it)
                    } ?: emptyMap())
            )
        }
    }

    private fun persistenceFailureCopy(): String = localized(
        R.string.operation_error_workspace_persist_failed,
        "Workspace record could not be persisted"
    )

    /**
     * R2 hardening: `.download-cache` is legacy scratch storage, not part of
     * the install's success contract (cf. `RootFsDownloadStore`, which owns
     * completed archives outside the workspace). Reclaiming it after a
     * verified `Ready` write is best-effort: a failure is logged and the
     * install still completes. Cancellation is never swallowed.
     */
    private fun deleteDownloadCacheBestEffort(workspaceId: String) {
        try {
            fileManager.deleteDownloadCache(workspaceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(
                TAG,
                "Could not reclaim .download-cache for $workspaceId; workspace remains Ready: ${e.message}"
            )
        }
    }

    private fun mirrorLaunchConfig(workspaceId: String, base: RuntimeConfig): RuntimeConfig {
        return try {
            val config = configParser.load(File(fileManager.getWorkspaceBasePath(workspaceId), "config.yaml"))
            if (config?.launch?.hasOverrides == true) config.launchSnapshot() else base
        } catch (e: Exception) {
            Logger.w(TAG, "Could not mirror launch config for $workspaceId: ${e.message}")
            base
        }
    }

    /**
     * The raw `linexa.features` entries declared by the installed archive's
     * `config.yaml`, or an empty map when the file is absent/unreadable.
     *
     * Raw on purpose: [WorkspaceAccessPolicy.initialFeatureToggles] decides
     * whether those values become the Legacy defaults-merged map or are
     * ignored in favour of an explicit profile, and
     * [WorkspaceCapabilities.desktopIntentAttribute] needs the declared
     * desktop choice rather than the defaults-merged value.
     */
    private fun readDeclaredFeatureOverrides(workspaceId: String): Map<String, Boolean> {
        return try {
            val config = configParser.load(File(fileManager.getWorkspaceBasePath(workspaceId), "config.yaml"))
            config?.features.orEmpty()
        } catch (e: Exception) {
            Logger.w(TAG, "Could not read declared feature overrides for $workspaceId: ${e.message}")
            emptyMap()
        }
    }

    // ── teardown helpers ────────────────────────────────────────────────

    private fun abortActive() {
        val job = activeJob
        val workspaceId = activeWorkspaceId
        val flowId = activeFlowId
        val ownerToken = activeOwnerToken
        val currentState = _state.value
        val archiveIdentity = activeArchiveIdentity
        // Only an UNFINISHED transfer is stopped. Cancelling an analysis or a
        // confirmed install must never delete the validated archive on disk.
        val downloading = currentState is InstallFlowState.Preparing &&
            currentState.step == InstallStep.DOWNLOADING
        // invalidate every state write the cancelled job (or a
        // progress callback it already queued) might still perform.
        flowGeneration++
        activeJob = null
        pending = null
        progressTracker = null
        activeWorkspaceId = null
        activeFlowId = null
        activeOwnerToken = null
        activeSelection = null
        activeArchiveIdentity = null
        reuseDecision?.cancel()
        reuseDecision = null
        if (downloading && archiveIdentity != null) {
            requestForegroundArchiveCancel(archiveIdentity)
        }
        // The screen is left immediately (existing UX contract), but the
        // registry slot stays owned until the cancelled worker has actually
        // stopped and disk cleanup has finished. The next RootFS request is
        // therefore rejected as Busy rather than racing a half-deleted tree.
        if (flowId != null && ownerToken != null) {
            operationRegistry?.publish(
                id = flowId,
                ownerToken = ownerToken,
                state = OperationRegistry.State.CANCELLING,
                cancellable = false,
                currentActivity = "Cancelling and cleaning up"
            )
        }
        _state.value = InstallFlowState.Idle
        job?.cancel()
        if (job == null && workspaceId == null) {
            if (flowId != null && ownerToken != null) {
                operationRegistry?.finish(
                    flowId,
                    ownerToken,
                    OperationRegistry.State.CANCELLED
                )
            }
            return
        }
        scope.launch {
            // The job's blocking loops observe cancellation only at their next
            // suspension/ensureActive point; join before touching the tree it
            // is still writing into.
            job?.join()
            if (workspaceId != null) {
                // deleteWorkspace removes the DB row (if any) and the workspace
                // dir (download cache / import cache / staging), tolerating
                // read-only directories left by a partial extraction.
                val result = repository.deleteWorkspace(workspaceId)
                if (result is WorkspaceDeletionResult.DiskFailure) {
                    Logger.w(TAG, "abortActive: cleanup of $workspaceId failed: ${result.reason}")
                }
            }
            if (flowId != null && ownerToken != null) {
                operationRegistry?.finish(
                    flowId,
                    ownerToken,
                    OperationRegistry.State.CANCELLED
                )
            }
        }
    }

    /** Removes a prepared-but-not-confirmed workspace's temp data (no DB row yet). */
    private fun cleanupWorkspace(workspaceId: String) {
        val base = fileManager.getWorkspaceBasePath(workspaceId)
        val removed = base.deleteRecursivelyAllowingReadOnly()
        if (!removed && base.exists()) {
            // A partial extraction can contain 0555 directories; if even the
            // widening delete failed, leave a durable marker instead of
            // pretending the staging tree is gone. The marker is diagnostic
            // and is swept by InstallRecoveryManager in a later phase.
            Logger.w(
                TAG,
                "cleanupWorkspace($workspaceId): could not remove ${base.absolutePath}; " +
                    "leaving .cleanup-pending marker"
            )
            runCatching {
                File(base, ".cleanup-pending").apply {
                    parentFile?.mkdirs()
                    writeText("workspaceId=$workspaceId\n")
                }
            }.onFailure {
                Logger.w(TAG, "cleanupWorkspace($workspaceId): marker write failed: ${it.message}")
            }
        }
    }

    private fun tryTakePersistableUriPermission(uri: Uri) {
        try {
            application.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Logger.w(TAG, "URI does not support a persistable grant, Retry will need a fresh pick: $uri")
        }
    }

    // ── mapping / formatting ────────────────────────────────────────────

    private fun analyzeFraction(progress: InstallProgress): Float? {
        val total = progress.totalBytes ?: return null
        return (progress.bytesRead.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    private fun stepOf(phase: InstallPhase): InstallStep = when (phase) {
        InstallPhase.ANALYZING -> InstallStep.ANALYZING
        InstallPhase.EXTRACTING -> InstallStep.EXTRACTING
        InstallPhase.FIXING -> InstallStep.FIXING
        InstallPhase.FINALIZING -> InstallStep.FINALIZING
    }

    private fun selectionTitle(selection: InstallSelection?): String? = when (selection) {
        is InstallSelection.Distro -> listOf(selection.manifest.displayName, selection.manifest.version)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        is InstallSelection.File -> selection.distroName.takeIf { it.isNotBlank() }
        null -> null
    }

    private fun selectionDescription(selection: InstallSelection): String = when (selection) {
        is InstallSelection.Distro -> "RootFS download and installation"
        is InstallSelection.File -> "Local RootFS archive analysis and installation"
    }

    private fun flowType(selection: InstallSelection): OperationRegistry.Type = when (selection) {
        is InstallSelection.Distro -> OperationRegistry.Type.ROOTFS_DOWNLOAD
        is InstallSelection.File -> OperationRegistry.Type.ROOTFS_ANALYZE
    }

    /**
     * Issue #5: the flow's stage weights. Download 40% (network-bound, the
     * longest measurable stretch), analyze 15% (a full read of the archive),
     * extract 40% (the native tar pass, checkpoint-measured), fix 2%,
     * finalize 2%, verify 1% (bounded host-side checks + the declared health
     * check). The sum must be 1 — pinned by StagedProgressTracker's require.
     */
    private fun newProgressTracker(): StagedProgressTracker = StagedProgressTracker(
        listOf(
            StagedProgressTracker.Stage(STAGE_DOWNLOADING, 0.40f),
            StagedProgressTracker.Stage(STAGE_ANALYZING, 0.15f),
            StagedProgressTracker.Stage(STAGE_EXTRACTING, 0.40f),
            StagedProgressTracker.Stage(STAGE_FIXING, 0.02f),
            StagedProgressTracker.Stage(STAGE_FINALIZING, 0.02f),
            StagedProgressTracker.Stage(STAGE_VERIFYING, 0.01f)
        )
    )

    private fun initialStep(selection: InstallSelection): InstallStep = when (selection) {
        is InstallSelection.Distro -> InstallStep.DOWNLOADING
        is InstallSelection.File -> InstallStep.ANALYZING
    }

    private fun slugify(input: String): String =
        input.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "workspace" }

    private data class PreparedSource(
        val uri: Uri,
        val expectedSha256: String?,
        /** Store identity when the source is a catalog archive; null for a local file. */
        val archiveIdentity: String? = null,
        /** True when the bytes came from a validated archive already on disk. */
        val reused: Boolean = false
    )

    private enum class ArchiveReuseDecision { USE_EXISTING, DOWNLOAD_AGAIN }

    private data class Pending(
        val selection: InstallSelection,
        val workspaceId: String,
        val summary: InstallSummary,
        val analysis: AnalyzeResult.Success,
        val sha256Verified: Boolean,
        /** User-editable display name; defaults to [InstallSummary.containerCode]. */
        val containerName: String = "",
        /**
         * Workspace Permission Profiles,: chosen at confirmation and
         * written with the row. Defaults to Legacy so preparation alone never
         * assigns a profile.
         */
        val accessProfile: WorkspaceAccessProfile = WorkspaceAccessProfile.LEGACY
    )

    companion object {
        private const val TAG = "InstallCoordinator"

        /**
         * How long a detached uncommitted flow waits for another observer
         * (Activity recreation) before it is abandoned and cleaned up.
         */
        private const val DETACH_CANCEL_GRACE_MS = 750L

        // Issue #5: stage keys shared by every event mapper in this class.
        private const val STAGE_DOWNLOADING = "downloading"
        private const val STAGE_ANALYZING = "analyzing"
        private const val STAGE_EXTRACTING = "extracting"
        private const val STAGE_FIXING = "fixing"
        private const val STAGE_FINALIZING = "finalizing"
        private const val STAGE_VERIFYING = "verifying"
    }
}

/** What the user asked to install — a catalog distro or a local archive. */
sealed interface InstallSelection {
    data class Distro(val manifest: DistroManifest) : InstallSelection
    data class File(val uri: Uri, val distroName: String, val distroVersion: String) : InstallSelection

    fun sameAs(other: InstallSelection): Boolean = when (this) {
        is Distro -> other is Distro && other.manifest.id == manifest.id
        is File -> other is File && other.uri == uri
    }
}

/** Pipeline stage the UI renders a status text for. */
enum class InstallStep {
    DOWNLOADING, ANALYZING, EXTRACTING, FIXING, FINALIZING, VERIFYING
}

/** What the confirmation card shows once preparation finished. */
data class InstallSummary(
    val workspaceId: String,
    /** Short, stable identifier for the container (e.g. `debian-12`). */
    val containerCode: String,
    val distroLabel: String,
    /** Resolved distro identity for persistence (probe result or selection fallback). */
    val distroName: String,
    val version: String,
    /** Arch ABI to persist (probe result or `arm64-v8a` fallback). */
    val archAbi: String,
    /** Raw probe result — `detected=false` means the UI should note the fallback. */
    val identity: RootFsProbe.Identity,
    val detected: Boolean,
    /** Sum of entry data sizes — the extracted-size estimate. */
    val requiredStorageBytes: Long,
    /** True requirement: extracted + compressed archive + slack, checked at confirm. */
    val requiredFreeBytes: Long,
    /** Compressed archive size (teed in the import cache). */
    val archiveBytes: Long,
    /** Non-directory entry count. */
    val totalEntries: Long,
    /** Free space on the install partition at summary time. */
    val availableBytes: Long,
    /** True when a workspace with this container name already exists. */
    val overwritesExisting: Boolean,
    /**
     * the archive's own validated declaration, or null when it
     * carried none (the normal case for third-party rootfs tarballs).
     */
    val declaredMetadata: RootFsMetadata? = null,
    /**
     * declaration-vs-reality disagreements worth showing the user
     * (wrong `compressed_format`, an architecture this device can't run).
     * Never fatal — see [RootFsDescriptor].
     */
    val declarationWarnings: List<String> = emptyList(),
    /**
     * the author's `linexa.metadata.description`, or a legacy
     * `.tiny.yaml` `description:`. Presentation is format-independent text, so
     * this is populated from either — unlike [declaredMetadata].
     */
    val description: String? = null,
    /**
     * which root-level file described this image, or null when none
     * did. Lets the confirmation screen say *which* format was read rather
     * than only that something was, and is what distinguishes a legacy image
     * (non-null [metadataSource], null [declaredMetadata]) from an undeclared
     * one (both null).
     */
    val metadataSource: RootFsMetadataFile? = null,
    /**
     * True when the analyzed bytes came from a previously completed download
     * that was reused instead of transferred again.
     */
    val reusedArchive: Boolean = false,
    /**
     * True when a published SHA-256 was verified for this archive. False is
     * honest, not suspicious: some catalogs publish no checksum at all.
     */
    val archiveVerified: Boolean = false
)

/**
 * What the "already downloaded" card shows before any analysis has run.
 * Deliberately small: it is metadata from the durable store, not install
 * facts (those only exist after [InstallSummary]).
 */
data class ReusableArchive(
    val identity: String,
    val distroLabel: String,
    val version: String,
    val fileName: String,
    val bytes: Long,
    /** True only when a published SHA-256 was verified at commit time. */
    val verified: Boolean,
    val completedAtMillis: Long?
)

internal fun RootFsArchiveRecord.toReusableArchive(): ReusableArchive = ReusableArchive(
    identity = identity,
    distroLabel = listOf(displayName, version)
        .filter { it.isNotBlank() }
        .joinToString(" ")
        .ifBlank { displayName.ifBlank { fileName } },
    version = version,
    fileName = fileName,
    bytes = completedBytes ?: bytesDownloaded,
    verified = checksumVerified,
    completedAtMillis = completedAtMillis
)

/** The install flow state machine, driven by [InstallCoordinator]. */
sealed interface InstallFlowState {
    data object Idle : InstallFlowState
    data class Preparing(val step: InstallStep, val progress: Float?, val currentEntryName: String? = null) : InstallFlowState
    /**
     * A validated archive for this exact distro/version/architecture/source is
     * already on disk. No bytes are transferred until the user chooses.
     */
    data class ReuseAvailable(val archive: ReusableArchive) : InstallFlowState
    data class Ready(val summary: InstallSummary) : InstallFlowState
    data class Installing(val step: InstallStep, val progress: Float?, val currentEntryName: String? = null) : InstallFlowState
    data class Completed(val workspaceId: String) : InstallFlowState
    data class Failed(val reason: String, val workspaceId: String? = null) : InstallFlowState

    /**
     * A different RootFS workflow owns the global slot. This screen is a
     * read-only explanation; it never retries automatically and never mutates
     * the active operation.
     */
    data class Busy(
        val reason: String,
        val activeTitle: String? = null,
        /** Stable phase code; the UI maps it to localized text. */
        val activePhase: String? = null
    ) : InstallFlowState
}

/** Result of [InstallCoordinator.prepare]. */
sealed interface PrepareOutcome {
    data class Started(val flowId: String) : PrepareOutcome
    data class Attached(val flowId: String) : PrepareOutcome
    data class Busy(val state: InstallFlowState.Busy) : PrepareOutcome
}
