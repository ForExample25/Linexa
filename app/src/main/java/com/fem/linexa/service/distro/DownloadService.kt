package com.fem.linexa.service.distro

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.fem.linexa.MainActivity
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.core.perf.ProgressPersistThrottle
import com.fem.linexa.data.WorkspaceContent
import com.fem.linexa.data.resolveFeatureToggles
import com.fem.linexa.domain.distro.ChecksumFormat
import com.fem.linexa.domain.distro.DistroManifest
import com.fem.linexa.domain.distro.DistroSource
import com.fem.linexa.domain.distro.LrsProvenance
import com.fem.linexa.domain.distro.ResolvedDownload
import com.fem.linexa.domain.distro.RootfsMirrorResolver
import com.fem.linexa.domain.distro.staticDownload
import com.fem.linexa.domain.process.OperationRegistry
import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.NetworkSettings
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.installer.AnalyzeResult
import com.fem.linexa.service.installer.InstallPhase
import com.fem.linexa.service.installer.InstallResult
import com.fem.linexa.service.installer.RootFsCapabilityProbe
import com.fem.linexa.service.installer.RootFsFinalizationResult
import com.fem.linexa.service.installer.RootFsFinalizer
import com.fem.linexa.service.installer.RootFsInstaller
import com.fem.linexa.service.installer.RootFsVerificationPlan
import com.fem.linexa.service.installer.StagedProgressTracker
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.workspaceconfig.WorkspaceConfigParser
import com.fem.linexa.service.workspaceconfig.launchSnapshot
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * RootFS-management "Download" workflow (the audit's item 4): downloads a
 * cataloged distro's archive, resolves its checksum where the source offers
 * one, then hands the local file to the exact same [RootFsInstaller] the
 * Import workflow uses — extraction, staged/atomic activation and validation
 * are one implementation either way.
 *
 * ## Background lifecycle (process-manager rework)
 *
 * Download is the one RootFS stage allowed to continue off-screen, so this
 * service owns it rather than a screen ViewModel:
 *
 *  - it claims the single global RootFS slot in [OperationRegistry] and
 *    publishes honest phase/byte/progress state there;
 *  - the foreground notification is live (bytes, total, percentage, speed,
 *    Paused), with Pause/Resume/Cancel actions whose PendingIntents carry the
 *    operation id so a stale action cannot touch a newer download;
 *  - Pause is cancellation of the *worker*, never deletion: the partial file
 *    and its ETag/Last-Modified sidecar stay, and Resume re-enters
 *    [HttpDistroDownloader], which validates the range before appending;
 *  - Cancel stops the worker, waits for it to stop, deletes the uncommitted
 *    workspace tree, then releases the slot. Ownership is released only after
 *    that cleanup.
 *
 * The installation stages (analyze → extract → fix → finalize) stay attached
 * to this foreground service while the user is in the workflow; the service
 * never promotes a committed install into an unattended job.
 */
@AndroidEntryPoint
class DownloadService : Service() {

    @Inject lateinit var repository: WorkspaceRepository
    @Inject lateinit var fileManager: WorkspaceFileManager
    @Inject lateinit var installer: RootFsInstaller
    @Inject lateinit var rootFsFinalizer: RootFsFinalizer
    @Inject lateinit var resolverRegistry: DistroSourceResolverRegistry
    @Inject lateinit var configParser: WorkspaceConfigParser
    @Inject lateinit var bundledRootfsMetadata: com.fem.linexa.service.rootfs.BundledRootfsMetadataProvider
    @Inject lateinit var operationRegistry: OperationRegistry
    @Inject lateinit var archiveStore: RootFsDownloadStore
    @Inject lateinit var archiveDownloader: RootFsArchiveDownloader
    @Inject lateinit var archiveHub: RootFsDownloadHub
    @Inject lateinit var lrsCatalog: LrsCatalogRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<DownloadEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<DownloadEvent> = _events.asSharedFlow()

    /** F5: workspace ids (or distro ids for fresh installs) with a download currently running. */
    private val inFlightDownloads = ConcurrentHashMap.newKeySet<String>()

    /** The one active RootFS download session (the registry enforces rootfs exclusivity too). */
    private var session: Session? = null
    private var activeJob: Job? = null
    private var paused = false
    private var cancelRequested = false
    private var lastNotificationAt = 0L
    private var lastSpeedAt = 0L
    private var lastSpeedBytes = 0L
    private var speedBytesPerSecond = 0L

    /**
     * The foreground-service transfer used by the install flow. It is
     * deliberately independent of [session]: the install flow has not created
     * a workspace yet, and the archive must survive that flow being closed.
     */
    // Written by the download coroutine and read by notification actions on
    // the main thread (and vice versa). Volatile keeps pause/cancel decisions
    // and progress visible without a lock in the transfer loop.
    @Volatile private var archiveSession: ArchiveSession? = null
    @Volatile private var archiveJob: Job? = null
    @Volatile private var archivePaused = false
    @Volatile private var archiveCancelRequested = false
    @Volatile private var archiveTimedOut = false
    @Volatile private var legacyTimedOut = false
    @Volatile private var archiveBytesDone = 0L
    @Volatile private var archiveBytesTotal: Long? = null
    @Volatile private var archiveLastNotificationAt = 0L
    @Volatile private var archiveLastSpeedAt = 0L
    @Volatile private var archiveLastSpeedBytes = 0L
    @Volatile private var archiveSpeedBytesPerSecond = 0L

    private class ArchiveSession(
        val request: RootFsArchiveRequest,
        val identity: String,
        val force: Boolean
    ) {
        /**
         * Identifies the current transfer run. A pause cancels the running
         * job; if the user resumes before that job observes the cancellation,
         * the new run increments the id. The stale cancellation handler then
         * knows it was superseded and must not mark the live transfer as
         * interrupted (which would stop the service mid-download).
         */
        @Volatile var runId: Long = 0L
    }

    private class Session(
        val operationId: String,
        val ownerToken: String,
        val distroId: String,
        val manifest: DistroManifest,
        val workspaceId: String,
        val isRetry: Boolean,
        val bundledMetadataBytes: ByteArray?,
        var workspacePrepared: Boolean = false,
        var bytesDone: Long = 0L,
        var bytesTotal: Long? = null,
        var phase: OperationRegistry.Phase = OperationRegistry.Phase.DOWNLOADING
    )

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            // startForeground() still runs (and the transfer still continues),
            // but the user will not see progress outside the app. Keep an
            // explicit log line instead of pretending the notification exists.
            Logger.w(
                TAG,
                "Notifications are disabled for Linexa — download notifications will not be visible " +
                    "until the user enables them (API ${android.os.Build.VERSION.SDK_INT})"
            )
        }
        Logger.i(TAG, "DownloadService created")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_ARCHIVE_DOWNLOAD) {
            val request = archiveRequestFrom(intent)
            if (request == null) {
                Logger.w(TAG, "Archive download intent is missing required fields")
                // A startForegroundService() caller requires startForeground()
                // before the service stops, even for a rejected request.
                rejectStaleAction()
                // Never stop a service that another (legacy) transfer owns.
                if (session == null && archiveSession == null) stopSelf()
                return START_NOT_STICKY
            }
            val force = intent.getBooleanExtra(EXTRA_FORCE_DOWNLOAD, false)
            val accepted = beginArchiveDownload(request, force)
            return if (accepted && !force) START_REDELIVER_INTENT else START_NOT_STICKY
        }
        if (action == ACTION_ARCHIVE_PAUSE) {
            pauseArchive(intent.getStringExtra(EXTRA_OPERATION_ID))
            return START_NOT_STICKY
        }
        if (action == ACTION_ARCHIVE_RESUME) {
            resumeArchive(intent.getStringExtra(EXTRA_OPERATION_ID))
            return START_NOT_STICKY
        }
        if (action == ACTION_ARCHIVE_CANCEL) {
            cancelArchive(intent.getStringExtra(EXTRA_OPERATION_ID))
            return START_NOT_STICKY
        }
        if (action == ACTION_DOWNLOAD) {
            val distroId = intent.getStringExtra(EXTRA_DISTRO_ID) ?: return START_NOT_STICKY
            if (session != null || archiveSession != null) {
                Logger.i(TAG, "Download session already active — duplicate start ignored")
                // A startForegroundService() caller requires this call even
                // when the request is rejected as a duplicate.
                val current = session
                if (current != null) {
                    startForeground(NOTIFICATION_ID, buildNotification(current))
                } else {
                    startForeground(NOTIFICATION_ID, buildArchiveNotification())
                }
                return START_NOT_STICKY
            }
            beginDownload(
                distroId = distroId,
                existingWorkspaceId = intent.getStringExtra(EXTRA_EXISTING_WORKSPACE_ID)
            )
            return START_NOT_STICKY
        }
        when (action) {
            ACTION_PAUSE -> {
                if (session == null) rejectStaleAction() else pause(intent.getStringExtra(EXTRA_OPERATION_ID))
            }
            ACTION_RESUME -> {
                if (session == null) rejectStaleAction() else resume(intent.getStringExtra(EXTRA_OPERATION_ID))
            }
            ACTION_CANCEL -> {
                if (session == null) rejectStaleAction() else cancelFromUser(intent.getStringExtra(EXTRA_OPERATION_ID))
            }
            else -> Unit
        }
        return START_NOT_STICKY
    }

    /**
     * A stale notification action may be delivered after its service stopped.
     * A foreground-service start still has to call startForeground() before it
     * can stop itself, otherwise Android raises the "did not call
     * startForeground" crash.
     */
    private fun rejectStaleAction() {
        if (session != null || archiveSession != null) {
            // A notification action can arrive after the transfer it names
            // finished, while another transfer already owns the service.
            // Replacing that transfer's foreground notification (or stopping
            // the service) would abort it.
            Logger.w(TAG, "Stale download action ignored: another transfer is active")
            return
        }
        runCatching {
            startForeground(
                NOTIFICATION_ID,
                NotificationCompat.Builder(this, CHANNEL_ID)
                    .setContentTitle(linexaString(R.string.download_notification_title))
                    .setContentText(linexaString(R.string.download_notification_inactive))
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setOnlyAlertOnce(true)
                    .build()
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
        }.onFailure { Logger.w(TAG, "Could not dismiss stale download action: ${it.message}") }
        stopSelf()
    }

    private fun beginDownload(distroId: String, existingWorkspaceId: String?) {
        val guardKey = existingWorkspaceId ?: distroId
        if (!inFlightDownloads.add(guardKey)) {
            Logger.i(TAG, "Download already in flight for $guardKey — duplicate start ignored")
            return
        }
        val manifest = lrsCatalog.findById(distroId)
        if (manifest == null || !manifest.enabled) {
            Logger.w(TAG, "Distro '$distroId' is unknown or locked — download refused")
            existingWorkspaceId?.let { id ->
                // `beginDownload` is a plain (non-suspend) Intent handler;
                // updateStatus is a suspend Room write, so it must run on the
                // service's own IO scope.
                serviceScope.launch {
                    repository.updateStatus(id, WorkspaceStatus.Broken(
                        linexaString(R.string.operation_error_distro_unavailable, distroId)
                    ))
                }
            }
            inFlightDownloads.remove(guardKey)
            stopSelf()
            return
        }
        val workspaceId = existingWorkspaceId ?: UUID.randomUUID().toString()
        val operationId = "rootfs-download-${UUID.randomUUID()}"
        val ownerToken = UUID.randomUUID().toString()
        val claim = operationRegistry.claim(
            OperationRegistry.OperationSpec(
                id = operationId,
                ownerToken = ownerToken,
                type = OperationRegistry.Type.ROOTFS_DOWNLOAD,
                policy = OperationRegistry.Policy.BACKGROUND_ALLOWED,
                title = listOf(manifest.displayName, manifest.version)
                    .filter { it.isNotBlank() }
                    .joinToString(" "),
                description = "RootFS download",
                workspaceId = workspaceId,
                slot = OperationRegistry.ROOTFS_SLOT,
                phase = OperationRegistry.Phase.DOWNLOADING,
                cancellable = true,
                background = true
            )
        )
        if (claim is OperationRegistry.Claim.Busy) {
            // The active operation is untouched. A retry for the SAME
            // workspace is a duplicate, not a new request; neither is queued.
            Logger.w(TAG, "RootFS slot is busy (${claim.active.title}) — download request rejected")
            if (existingWorkspaceId != null && claim.active.workspaceId == existingWorkspaceId) {
                Logger.i(TAG, "Duplicate retry for $existingWorkspaceId ignored")
            }
            inFlightDownloads.remove(guardKey)
            stopSelf()
            return
        }
        val created = Session(
            operationId = operationId,
            ownerToken = ownerToken,
            distroId = distroId,
            manifest = manifest,
            workspaceId = workspaceId,
            isRetry = existingWorkspaceId != null,
            bundledMetadataBytes = bundledRootfsMetadata.forDistro(manifest.id)
        )
        session = created
        paused = false
        cancelRequested = false
        legacyTimedOut = false
        operationRegistry.registerCancelHandler(operationId, ownerToken) {
            cancelFromUser(operationId)
            true
        }
        startForegroundNotification(created)
        Logger.i(TAG, "Starting download for workspace $workspaceId (${manifest.id})")
        launchPipeline(created)
    }

    private fun launchPipeline(current: Session) {
        activeJob = serviceScope.launch {
            runPipeline(current)
        }
    }

    private suspend fun runPipeline(current: Session) {
        val operationId = current.operationId
        val token = current.ownerToken
        val workspaceId = current.workspaceId
        var keepForeground = false
        // Declared outside the try so an explicit cancel can discard only this
        // source's unfinished bytes even if the pipeline stops later.
        var archiveIdentityForCancel: String? = null
        try {
            if (!current.workspacePrepared) {
                if (current.isRetry) {
                    repository.updateStatus(workspaceId, WorkspaceStatus.Importing(0f))
                } else {
                    repository.insert(newWorkspaceMetadata(workspaceId, current.manifest))
                }
                _events.emit(DownloadEvent.Started(workspaceId))
                current.workspacePrepared = true
            }

            val resolvedSource = resolveSource(current.manifest, workspaceId)
            if (resolvedSource == null) {
                val reason = linexaString(
                    R.string.operation_error_resolve_url,
                    current.manifest.displayName
                )
                Logger.w(TAG, reason)
                repository.updateStatus(workspaceId, WorkspaceStatus.Broken(reason))
                _events.emit(DownloadEvent.Failed(workspaceId, reason))
                finish(OperationRegistry.State.FAILED, error = reason)
                return
            }
            val (resolved, resolvedChecksumFileName) = resolvedSource
            val archiveFileName = resolved.downloadUrl.substringAfterLast('/')
            val checksumLookupName = resolvedChecksumFileName ?: archiveFileName
            val archiveRequest = RootFsArchiveRequest(
                distroId = current.manifest.id,
                displayName = current.manifest.displayName,
                version = current.manifest.version,
                architecture = "arm64-v8a",
                downloadUrl = resolved.downloadUrl,
                checksumUrl = resolved.checksumUrl,
                checksumFormat = resolved.checksumFormat,
                checksumLookupName = checksumLookupName,
                sha256 = resolved.sha256,
                expectedSizeBytes = resolved.sizeBytes
            )
            val archiveIdentity = archiveStore.identityFor(archiveRequest)
            archiveIdentityForCancel = archiveIdentity

            val tracker = StagedProgressTracker(
                listOf(
                    StagedProgressTracker.Stage(STAGE_DOWNLOAD, 0.50f),
                    StagedProgressTracker.Stage(STAGE_ANALYZE, 0.10f),
                    StagedProgressTracker.Stage(STAGE_EXTRACT, 0.35f),
                    StagedProgressTracker.Stage(STAGE_FIX, 0.03f),
                    StagedProgressTracker.Stage(STAGE_FINALIZE, 0.02f)
                )
            )

            val statusPersistThrottle = ProgressPersistThrottle()

            suspend fun emitProgress(
                phase: OperationRegistry.Phase,
                fraction: Float?,
                done: Long? = null,
                total: Long? = null,
                activity: String? = null
            ) {
                val value = (fraction ?: 0f).coerceIn(0f, 0.99f)
                // Throttle durable status writes (phase changes/first call stay
                // immediate); OperationRegistry/events/notification remain live.
                if (statusPersistThrottle.shouldPersist(phase)) {
                    repository.updateStatus(workspaceId, WorkspaceStatus.Importing(value))
                }
                current.phase = phase
                if (done != null) current.bytesDone = done
                if (total != null) current.bytesTotal = total
                operationRegistry.publish(
                    id = operationId,
                    ownerToken = token,
                    state = OperationRegistry.State.RUNNING,
                    phase = phase,
                    progress = fraction ?: tracker.overallNullable,
                    bytesDone = done,
                    bytesTotal = total,
                    currentActivity = activity,
                    cancellable = true
                )
                fraction?.let { _events.emit(DownloadEvent.Progress(workspaceId, it)) }
                updateNotification(current)
            }

            emitProgress(OperationRegistry.Phase.DOWNLOADING, null)
            val archiveOutcome = archiveDownloader.download(
                request = archiveRequest,
                force = false
            ) { downloaded, total ->
                if (paused || cancelRequested) throw CancellationException("download interrupted")
                val fraction = tracker.update(
                    STAGE_DOWNLOAD,
                    total?.takeIf { it > 0 }?.let { downloaded.toFloat() / it.toFloat() }
                )
                emitProgress(
                    OperationRegistry.Phase.DOWNLOADING,
                    fraction,
                    done = downloaded,
                    total = total
                )
            }

            if (paused || cancelRequested) throw CancellationException("download interrupted")

            when (archiveOutcome) {
                is RootFsDownloadHub.Outcome.Failure -> {
                    Logger.w(TAG, "Download failed for $workspaceId: ${archiveOutcome.reason}")
                    repository.updateStatus(workspaceId, WorkspaceStatus.Broken(archiveOutcome.reason))
                    _events.emit(DownloadEvent.Failed(workspaceId, archiveOutcome.reason))
                    finish(OperationRegistry.State.FAILED, error = archiveOutcome.reason)
                }
                RootFsDownloadHub.Outcome.Cancelled -> {
                    throw CancellationException("download cancelled")
                }
                is RootFsDownloadHub.Outcome.Success -> {
                    val expectedSha256 = archiveOutcome.expectedSha256
                    if (expectedSha256 != null) {
                        Logger.i(TAG, "Archive checksum verified for ${current.manifest.id}")
                    } else {
                        Logger.w(TAG, "No published checksum for ${current.manifest.id} — proceeding unverified")
                    }

                    emitProgress(OperationRegistry.Phase.ANALYZING, tracker.overallNullable, activity = null)
                    val analysis = installer.analyze(
                        workspaceId = workspaceId,
                        sourceUri = Uri.fromFile(archiveOutcome.file),
                        expectedSha256 = expectedSha256,
                        bundledMetadata = current.bundledMetadataBytes,
                        onProgress = { progress ->
                            val fraction = tracker.update(
                                STAGE_ANALYZE,
                                progress.totalBytes?.takeIf { it > 0 }
                                    ?.let { progress.bytesRead.toFloat() / it.toFloat() }
                            )
                            emitProgress(OperationRegistry.Phase.ANALYZING, fraction)
                        }
                    )
                    when (analysis) {
                        is AnalyzeResult.Failure -> {
                            Logger.w(TAG, "Analysis failed for $workspaceId: ${analysis.reason}")
                            // A completed-but-unusable archive must not be
                            // offered for reuse on the next attempt.
                            archiveStore.invalidate(archiveIdentity, analysis.reason)
                            fileManager.deleteDownloadCache(workspaceId)
                            repository.updateStatus(workspaceId, WorkspaceStatus.Broken(analysis.reason))
                            _events.emit(DownloadEvent.Failed(workspaceId, analysis.reason))
                            finish(OperationRegistry.State.FAILED, error = analysis.reason)
                        }
                        is AnalyzeResult.Success -> {
                            emitProgress(OperationRegistry.Phase.EXTRACTING, tracker.overallNullable)
                            val installResult = installer.install(workspaceId, analysis) { progress ->
                                val phase = when (progress.phase) {
                                    InstallPhase.EXTRACTING -> OperationRegistry.Phase.EXTRACTING
                                    InstallPhase.FIXING -> OperationRegistry.Phase.FIXING
                                    InstallPhase.FINALIZING -> OperationRegistry.Phase.FINALIZING
                                    InstallPhase.ANALYZING -> OperationRegistry.Phase.ANALYZING
                                }
                                val fraction = when (progress.phase) {
                                    InstallPhase.EXTRACTING -> tracker.update(STAGE_EXTRACT, progress.fraction)
                                    InstallPhase.FIXING -> tracker.complete(STAGE_FIX)
                                    InstallPhase.FINALIZING -> tracker.complete(STAGE_FINALIZE)
                                    InstallPhase.ANALYZING -> tracker.overallNullable
                                }
                                emitProgress(phase, fraction, activity = progress.currentEntryName)
                            }
                            when (installResult) {
                                is InstallResult.Success -> {
                                    fileManager.deleteDownloadCache(workspaceId)
                                    val pre = repository.getById(workspaceId)
                                    if (pre == null) {
                                        val reason = linexaString(
                                            R.string.operation_error_workspace_persist_failed
                                        )
                                        Logger.e(
                                            TAG,
                                            "Workspace row for $workspaceId vanished before finalization — not reporting success"
                                        )
                                        _events.emit(DownloadEvent.Failed(workspaceId, reason))
                                        finish(OperationRegistry.State.FAILED, error = reason)
                                    } else {
                                        val mirrored = mirrorLaunchConfig(workspaceId, pre.runtimeConfig)
                                        val initialToggles = resolveInitialFeatureToggles(workspaceId)
                                        val desktopCapable = RootFsCapabilityProbe
                                            .hasDesktopCapability(fileManager.getRootfsPath(workspaceId))
                                        val metadata: (WorkspaceMetadata) -> WorkspaceMetadata = { row ->
                                            row.copy(
                                                runtimeConfig = mirrored,
                                                featureToggles = initialToggles,
                                                attributes = row.attributes +
                                                    ("sha256" to installResult.sha256) +
                                                    ("sha256Verified" to (expectedSha256 != null).toString()) +
                                                    (WorkspaceCapabilities.ATTR_DESKTOP to desktopCapable.toString())
                                            )
                                        }
                                        when (
                                            val outcome = rootFsFinalizer.finalize(
                                                RootFsVerificationPlan.forInstall(workspaceId, analysis),
                                                metadata
                                            )
                                        ) {
                                            is RootFsFinalizationResult.Ready -> {
                                                _events.emit(DownloadEvent.Completed(workspaceId))
                                                Logger.i(
                                                    TAG,
                                                    "Download+install completed for $workspaceId " +
                                                        "(sha256=${installResult.sha256})"
                                                )
                                                finish(
                                                    OperationRegistry.State.COMPLETED,
                                                    result = workspaceId
                                                )
                                            }
                                            is RootFsFinalizationResult.Failed -> {
                                                Logger.w(
                                                    TAG,
                                                    "Finalization failed for $workspaceId: ${outcome.reason}"
                                                )
                                                _events.emit(
                                                    DownloadEvent.Failed(workspaceId, outcome.reason)
                                                )
                                                finish(
                                                    OperationRegistry.State.FAILED,
                                                    error = outcome.reason
                                                )
                                            }
                                            RootFsFinalizationResult.WorkspaceMissing -> {
                                                val reason = linexaString(
                                                    R.string.operation_error_workspace_persist_failed
                                                )
                                                Logger.e(
                                                    TAG,
                                                    "Workspace row for $workspaceId vanished during finalization"
                                                )
                                                _events.emit(DownloadEvent.Failed(workspaceId, reason))
                                                finish(
                                                    OperationRegistry.State.FAILED,
                                                    error = reason
                                                )
                                            }
                                            is RootFsFinalizationResult.StatusConflict -> {
                                                val reason = linexaString(
                                                    R.string.operation_error_installation_failed
                                                )
                                                Logger.w(
                                                    TAG,
                                                    "Workspace $workspaceId moved to ${outcome.current} " +
                                                        "during finalization — not overwriting it"
                                                )
                                                _events.emit(DownloadEvent.Failed(workspaceId, reason))
                                                finish(
                                                    OperationRegistry.State.FAILED,
                                                    error = reason
                                                )
                                            }
                                        }
                                    }
                                }
                                is InstallResult.Failure -> {
                                    Logger.w(TAG, "Extraction failed for $workspaceId: ${installResult.reason}")
                                    repository.updateStatus(workspaceId, WorkspaceStatus.Broken(installResult.reason))
                                    _events.emit(DownloadEvent.Failed(workspaceId, installResult.reason))
                                    finish(OperationRegistry.State.FAILED, error = installResult.reason)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            when {
                cancelRequested -> {
                    Logger.i(TAG, "Download pipeline cancelled for $workspaceId — cleaning up")
                    withContext(NonCancellable) {
                        // An explicit cancel discards only the unfinished bytes;
                        // a completed archive of the same source stays reusable.
                        archiveIdentityForCancel?.let { archiveStore.cancelActive(it) }
                        // The worker has stopped. Only now is it safe to remove
                        // the uncommitted workspace tree and release the slot.
                        repository.deleteWorkspace(workspaceId)
                        finish(OperationRegistry.State.CANCELLED)
                    }
                }
                paused -> {
                    keepForeground = true
                    Logger.i(TAG, "Download paused for $workspaceId — partial file retained")
                    operationRegistry.publish(
                        id = operationId,
                        ownerToken = token,
                        state = OperationRegistry.State.PAUSED,
                        phase = OperationRegistry.Phase.DOWNLOADING,
                        cancellable = true,
                        currentActivity = linexaString(R.string.operation_state_paused)
                    )
                    withContext(NonCancellable) {
                        repository.updateStatus(workspaceId, WorkspaceStatus.Importing(0f))
                        updateNotification(current, force = true)
                    }
                }
                legacyTimedOut -> {
                    // Android 15+ dataSync timeout: [onTimeout] already
                    // recorded the terminal failure with the timeout reason
                    // and released the slot. The archive partial + sidecar
                    // remain intact for the next Retry.
                    Logger.i(TAG, "Download pipeline stopped by foreground-service timeout for $workspaceId")
                }
                else -> {
                    // Service teardown is not a download failure: keep the
                    // partial + sidecar so the next Retry resumes safely.
                    Logger.i(TAG, "Download pipeline stopped for $workspaceId (service teardown)")
                    withContext(NonCancellable) {
                        finish(OperationRegistry.State.CANCELLED, error = linexaString(R.string.operation_error_download_interrupted))
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Download pipeline failed for $workspaceId", e)
            repository.updateStatus(workspaceId, WorkspaceStatus.Broken(e.message ?: linexaString(R.string.operation_error_unknown)))
            _events.emit(DownloadEvent.Failed(workspaceId, e.message ?: linexaString(R.string.operation_error_unknown)))
            finish(OperationRegistry.State.FAILED, error = e.message ?: linexaString(R.string.operation_error_unknown))
        } finally {
            activeJob = null
            if (!keepForeground) {
                inFlightDownloads.remove(current.distroId)
                inFlightDownloads.remove(workspaceId)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    // ── install-flow archive transport ─────────────────────────────────────

    /**
     * Starts the install flow's transfer. The service, not the screen's
     * ViewModel or [InstallCoordinator]'s coroutine, owns its lifetime.
     */
    private fun beginArchiveDownload(request: RootFsArchiveRequest, force: Boolean): Boolean {
        val identity = archiveStore.identityFor(request)
        val active = archiveSession
        if (active != null) {
            if (active.identity == identity) {
                Logger.i(TAG, "Archive download $identity already active — attaching duplicate start")
                startForeground(NOTIFICATION_ID, buildArchiveNotification())
                // A paused transfer is attached by resuming it: the caller is
                // waiting for this archive, not asking for a second transfer.
                if (archivePaused && !archiveCancelRequested) resumeArchive(identity)
                return true
            }
            val reason = "Another RootFS download (${active.request.displayName}) is already running"
            Logger.w(TAG, reason)
            archiveHub.complete(identity, RootFsDownloadHub.Outcome.Failure(reason))
            startForeground(NOTIFICATION_ID, buildArchiveNotification())
            return false
        }
        val legacy = session
        if (legacy != null) {
            val reason = "A RootFS installation (${legacy.manifest.displayName}) is already running"
            Logger.w(TAG, reason)
            archiveHub.complete(identity, RootFsDownloadHub.Outcome.Failure(reason))
            startForeground(NOTIFICATION_ID, buildNotification(legacy))
            return false
        }

        val created = ArchiveSession(request, identity, force)
        created.runId = 1L
        archiveSession = created
        archivePaused = false
        archiveCancelRequested = false
        archiveTimedOut = false
        archiveBytesDone = 0L
        archiveBytesTotal = null
        archiveLastSpeedAt = System.currentTimeMillis()
        archiveLastSpeedBytes = 0L
        archiveSpeedBytesPerSecond = 0L
        startForeground(NOTIFICATION_ID, buildArchiveNotification())
        archiveHub.publish(
            identity,
            RootFsDownloadHub.Transfer(identity, RootFsArchiveState.DOWNLOADING)
        )
        Logger.i(TAG, "Starting foreground RootFS archive download $identity (${request.downloadUrl})")
        archiveJob = serviceScope.launch { runArchiveTransfer(created) }
        return true
    }

    private suspend fun runArchiveTransfer(current: ArchiveSession) {
        val runId = current.runId
        var terminal = false
        try {
            val outcome = archiveDownloader.download(
                request = current.request,
                force = current.force
            ) { downloaded, total ->
                archiveBytesDone = downloaded
                archiveBytesTotal = total
                updateArchiveNotification()
            }
            terminal = true
            finishArchiveTransfer(current, outcome)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                when {
                    // The user paused and resumed before this job observed the
                    // cancellation. The resumed run already owns the session;
                    // treating this stale cancellation as an interruption would
                    // stop the service and fail the live download.
                    current.runId != runId -> {
                        Logger.i(
                            TAG,
                            "Archive download ${current.identity} pause was superseded by a resume"
                        )
                    }
                    archiveCancelRequested -> {
                        Logger.i(TAG, "Archive download ${current.identity} cancelled by user")
                        archiveStore.cancelActive(current.identity)
                        archiveHub.complete(current.identity, RootFsDownloadHub.Outcome.Cancelled)
                        terminal = true
                        finishArchiveTransfer(current, RootFsDownloadHub.Outcome.Cancelled, postNotification = false)
                    }
                    archivePaused -> {
                        // Re-check: the resume may have bumped [runId] after the
                        // `when` was evaluated. The paused-run handler must not
                        // overwrite the state the resumed run already published.
                        if (current.runId == runId) {
                            Logger.i(TAG, "Archive download ${current.identity} paused — partial retained")
                            archiveStore.markState(current.identity, RootFsArchiveState.PAUSED)
                            archiveHub.publish(
                                current.identity,
                                RootFsDownloadHub.Transfer(
                                    current.identity,
                                    RootFsArchiveState.PAUSED,
                                    archiveBytesDone,
                                    archiveBytesTotal
                                )
                            )
                            updateArchiveNotification(force = true)
                        }
                    }
                    archiveTimedOut -> {
                        // Android 15+ dataSync timeout: [onTimeout] already
                        // persisted INTERRUPTED and completed the hub with the
                        // timeout reason; just retire the cancelled run.
                        Logger.i(
                            TAG,
                            "Archive download ${current.identity} stopped by foreground-service timeout"
                        )
                        terminal = true
                    }
                    else -> {
                        // Service teardown / system kill is not a user cancel:
                        // keep the partial + sidecar for the next attempt.
                        Logger.i(TAG, "Archive download ${current.identity} interrupted (service teardown)")
                        archiveStore.markState(current.identity, RootFsArchiveState.INTERRUPTED)
                        archiveHub.complete(
                            current.identity,
                            RootFsDownloadHub.Outcome.Failure(
                                linexaString(R.string.operation_error_download_interrupted)
                            )
                        )
                        terminal = true
                        finishArchiveTransfer(
                            current,
                            RootFsDownloadHub.Outcome.Failure(
                                linexaString(R.string.operation_error_download_interrupted)
                            )
                        )
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            Logger.e(TAG, "Archive download ${current.identity} failed", e)
            val reason = e.message ?: linexaString(R.string.operation_error_unknown)
            withContext(NonCancellable) {
                archiveStore.markState(current.identity, RootFsArchiveState.FAILED, reason)
                archiveHub.complete(current.identity, RootFsDownloadHub.Outcome.Failure(reason))
                terminal = true
                finishArchiveTransfer(current, RootFsDownloadHub.Outcome.Failure(reason))
            }
        } finally {
            if (terminal || archivePaused) {
                archiveJob = null
            }
        }
    }

    private fun finishArchiveTransfer(
        current: ArchiveSession,
        outcome: RootFsDownloadHub.Outcome,
        postNotification: Boolean = true
    ) {
        if (archiveSession?.identity != current.identity) return
        archiveSession = null
        archivePaused = false
        archiveCancelRequested = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (postNotification) postArchiveFinalNotification(current.request, outcome)
        stopSelf()
    }

    private fun pauseArchive(operationId: String?) {
        val current = archiveSession ?: return rejectStaleAction()
        if (operationId != null && operationId != current.identity) {
            Logger.w(TAG, "Stale archive pause intent ignored")
            return
        }
        if (archivePaused || archiveCancelRequested) return
        archivePaused = true
        Logger.i(TAG, "Pause requested for archive download ${current.identity}")
        archiveStore.markState(current.identity, RootFsArchiveState.PAUSED)
        archiveHub.publish(
            current.identity,
            RootFsDownloadHub.Transfer(
                current.identity,
                RootFsArchiveState.PAUSED,
                archiveBytesDone,
                archiveBytesTotal
            )
        )
        updateArchiveNotification(force = true)
        archiveJob?.cancel()
    }

    private fun resumeArchive(operationId: String?) {
        val current = archiveSession ?: return rejectStaleAction()
        if (operationId != null && operationId != current.identity) return
        if (!archivePaused || archiveCancelRequested) return
        if (archiveJob?.isActive == true) return
        // Invalidate the paused run's cancellation handler before the pause
        // flag is cleared; see ArchiveSession.runId. If the handler already
        // read the old id it re-checks inside the paused branch.
        current.runId += 1L
        archivePaused = false
        Logger.i(TAG, "Resume requested for archive download ${current.identity}")
        // Do not count the paused interval as transfer time: restart the
        // speed window so the notification does not show a fake low rate.
        archiveLastSpeedAt = System.currentTimeMillis()
        archiveLastSpeedBytes = archiveBytesDone
        archiveSpeedBytesPerSecond = 0L
        archiveStore.markState(current.identity, RootFsArchiveState.DOWNLOADING)
        archiveHub.publish(
            current.identity,
            RootFsDownloadHub.Transfer(
                current.identity,
                RootFsArchiveState.DOWNLOADING,
                archiveBytesDone,
                archiveBytesTotal
            )
        )
        updateArchiveNotification(force = true)
        archiveJob = serviceScope.launch { runArchiveTransfer(current) }
    }

    private fun cancelArchive(operationId: String?) {
        val current = archiveSession
        if (current == null) {
            // The notification outlives the process that created it. If the
            // service was rebuilt (or never restored its session) the action
            // still names the unfinished transfer: discard only that partial.
            // [RootFsDownloadStore.cancelActive] never touches a completed
            // archive, so a stale tap cannot destroy a reusable download.
            if (!operationId.isNullOrBlank()) {
                archiveStore.cancelActive(operationId)
                Logger.i(TAG, "Discarded unfinished archive partial $operationId after service restart")
            }
            return rejectStaleAction()
        }
        if (operationId != null && operationId != current.identity) {
            Logger.w(TAG, "Stale archive cancel intent ignored")
            return
        }
        if (archiveCancelRequested) return
        archiveCancelRequested = true
        archivePaused = false
        Logger.i(TAG, "Cancel requested for archive download ${current.identity}")
        updateArchiveNotification(force = true)
        val job = archiveJob
        if (job != null && job.isActive) {
            job.cancel()
        } else {
            serviceScope.launch {
                withContext(NonCancellable) {
                    archiveStore.cancelActive(current.identity)
                    archiveHub.complete(current.identity, RootFsDownloadHub.Outcome.Cancelled)
                    finishArchiveTransfer(current, RootFsDownloadHub.Outcome.Cancelled, postNotification = false)
                }
            }
        }
    }

    // ── controls ───────────────────────────────────────────────────────────

    private fun pause(operationId: String?) {
        val current = session ?: return
        if (operationId != null && operationId != current.operationId) {
            Logger.w(TAG, "Stale pause intent ignored")
            return
        }
        val snapshot = operationRegistry.snapshot(current.operationId) ?: return
        if (snapshot.phase != OperationRegistry.Phase.DOWNLOADING ||
            snapshot.state != OperationRegistry.State.RUNNING
        ) {
            Logger.i(TAG, "Pause ignored: current phase ${snapshot.phase}")
            return
        }
        val job = activeJob ?: return
        paused = true
        Logger.i(TAG, "Pause requested for ${current.operationId}")
        job.cancel()
        operationRegistry.publish(
            id = current.operationId,
            ownerToken = current.ownerToken,
            state = OperationRegistry.State.PAUSED,
            cancellable = true,
            currentActivity = linexaString(R.string.operation_state_paused)
        )
        updateNotification(current, force = true)
    }

    private fun resume(operationId: String?) {
        val current = session ?: return
        if (operationId != null && operationId != current.operationId) return
        if (!paused || cancelRequested) return
        if (activeJob?.isActive == true) return
        paused = false
        Logger.i(TAG, "Resume requested for ${current.operationId}")
        operationRegistry.publish(
            id = current.operationId,
            ownerToken = current.ownerToken,
            state = OperationRegistry.State.RUNNING,
            phase = OperationRegistry.Phase.DOWNLOADING,
            cancellable = true,
            currentActivity = null
        )
        updateNotification(current, force = true)
        launchPipeline(current)
    }

    private fun cancelFromUser(operationId: String?): Boolean {
        val current = session ?: return false
        if (operationId != null && operationId != current.operationId) return false
        if (cancelRequested) return false
        cancelRequested = true
        paused = false
        operationRegistry.publish(
            id = current.operationId,
            ownerToken = current.ownerToken,
            state = OperationRegistry.State.CANCELLING,
            cancellable = false,
            currentActivity = linexaString(R.string.operation_state_cancelling)
        )
        updateNotification(current, force = true)
        val job = activeJob
        if (job != null && job.isActive) {
            job.cancel()
        } else {
            // Paused (no worker) — clean up without waiting for a job.
            serviceScope.launch {
                withContext(NonCancellable) {
                    repository.deleteWorkspace(current.workspaceId)
                    finish(OperationRegistry.State.CANCELLED)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return true
    }

    private fun finish(state: OperationRegistry.State, error: String? = null, result: String? = null) {
        val current = session ?: return
        operationRegistry.finish(
            current.operationId,
            current.ownerToken,
            state,
            error = error,
            result = result
        )
        inFlightDownloads.remove(current.distroId)
        inFlightDownloads.remove(current.workspaceId)
        session = null
    }

    // ── notification ───────────────────────────────────────────────────────

    private fun startForegroundNotification(current: Session) {
        val notification = buildNotification(current)
        startForeground(NOTIFICATION_ID, notification)
        lastNotificationAt = System.currentTimeMillis()
    }

    private fun updateNotification(current: Session, force: Boolean = false) {
        if (session == null || session?.operationId != current.operationId) return
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationAt < NOTIFICATION_INTERVAL_MS) return
        lastNotificationAt = now

        val bytes = current.bytesDone
        val total = current.bytesTotal
        if (now - lastSpeedAt >= SPEED_WINDOW_MS) {
            val elapsed = (now - lastSpeedAt).coerceAtLeast(1L)
            speedBytesPerSecond = ((bytes - lastSpeedBytes) * 1000L / elapsed).coerceAtLeast(0L)
            lastSpeedAt = now
            lastSpeedBytes = bytes
        }
        // Permission denial (API 33+) must not crash a download; the service
        // still runs and the in-app Process Manager remains the source of truth.
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(current))
        }.onFailure { Logger.w(TAG, "Notification update failed: ${it.message}") }
    }

    private fun buildNotification(current: Session): android.app.Notification {
        val snapshot = operationRegistry.snapshot(current.operationId)
        val state = snapshot?.state ?: OperationRegistry.State.RUNNING
        val phase = snapshot?.phase ?: current.phase
        val title = listOf(current.manifest.displayName, current.manifest.version)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val downloading = phase == OperationRegistry.Phase.DOWNLOADING

        val text = when {
            state == OperationRegistry.State.PAUSED ->
                linexaString(
                    R.string.download_notification_paused,
                    FileSizeFormatter.format(current.bytesDone)
                )
            state == OperationRegistry.State.CANCELLING ->
                linexaString(R.string.download_notification_cancelling)
            !downloading -> linexaString(
                when (phase) {
                    OperationRegistry.Phase.ANALYZING -> R.string.download_notification_analyzing
                    OperationRegistry.Phase.EXTRACTING -> R.string.download_notification_extracting
                    OperationRegistry.Phase.FIXING,
                    OperationRegistry.Phase.FINALIZING,
                    OperationRegistry.Phase.VERIFYING -> R.string.download_notification_finalizing
                    else -> R.string.download_notification_title
                }
            )
            current.bytesTotal != null && current.bytesTotal!! > 0 -> {
                val total = current.bytesTotal!!.coerceAtLeast(1L)
                val percent = (current.bytesDone * 100L / total).coerceIn(0L, 100L)
                val speed = FileSizeFormatter.format(speedBytesPerSecond)
                linexaString(
                    R.string.download_notification_progress,
                    FileSizeFormatter.format(current.bytesDone),
                    FileSizeFormatter.format(total),
                    speed,
                    percent
                )
            }
            else -> linexaString(
                R.string.download_notification_progress_unknown,
                FileSizeFormatter.format(current.bytesDone),
                FileSizeFormatter.format(speedBytesPerSecond)
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(linexaString(R.string.download_notification_distro, title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(current))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (downloading && state != OperationRegistry.State.PAUSED) {
            val total = current.bytesTotal
            if (total != null && total > 0) {
                val percent = (current.bytesDone * 100L / total).toInt().coerceIn(0, 100)
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            builder.addAction(0, linexaString(R.string.download_action_pause), actionIntent(current, ACTION_PAUSE, 1))
        } else if (state == OperationRegistry.State.PAUSED) {
            builder.addAction(0, linexaString(R.string.download_action_resume), actionIntent(current, ACTION_RESUME, 2))
        }
        if (state != OperationRegistry.State.CANCELLING) {
            builder.addAction(0, linexaString(R.string.download_action_cancel), actionIntent(current, ACTION_CANCEL, 3))
        }
        if (phase != OperationRegistry.Phase.DOWNLOADING) {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun updateArchiveNotification(force: Boolean = false) {
        val current = archiveSession ?: return
        val now = System.currentTimeMillis()
        if (!force && now - archiveLastNotificationAt < NOTIFICATION_INTERVAL_MS) return
        archiveLastNotificationAt = now
        if (now - archiveLastSpeedAt >= SPEED_WINDOW_MS) {
            val elapsed = (now - archiveLastSpeedAt).coerceAtLeast(1L)
            archiveSpeedBytesPerSecond =
                ((archiveBytesDone - archiveLastSpeedBytes) * 1000L / elapsed).coerceAtLeast(0L)
            archiveLastSpeedAt = now
            archiveLastSpeedBytes = archiveBytesDone
        }
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildArchiveNotification())
        }.onFailure {
            Logger.w(TAG, "Archive notification update failed (${current.identity}): ${it.message}")
        }
    }

    private fun buildArchiveNotification(): android.app.Notification {
        val current = archiveSession
        val title = current?.request?.let {
            listOf(it.displayName, it.version)
                .filter { value -> value.isNotBlank() }
                .joinToString(" ")
        } ?: linexaString(R.string.download_notification_title)
        val total = archiveBytesTotal
        val percent = total?.takeIf { it > 0 }
            ?.let { (archiveBytesDone * 100L / it).coerceIn(0L, 100L) }

        val text = when {
            archiveCancelRequested -> linexaString(R.string.download_notification_cancelling)
            archivePaused -> linexaString(
                R.string.download_notification_paused,
                FileSizeFormatter.format(archiveBytesDone)
            )
            total != null && total > 0 -> {
                val speed = FileSizeFormatter.format(archiveSpeedBytesPerSecond)
                val remainingSeconds = if (archiveSpeedBytesPerSecond > 0) {
                    (total - archiveBytesDone).coerceAtLeast(0L) / archiveSpeedBytesPerSecond
                } else {
                    null
                }
                if (remainingSeconds != null) {
                    linexaString(
                        R.string.download_notification_progress_eta,
                        FileSizeFormatter.format(archiveBytesDone),
                        FileSizeFormatter.format(total),
                        speed,
                        percent ?: 0L,
                        linexaString(
                            R.string.download_notification_eta,
                            DateUtils.formatElapsedTime(remainingSeconds)
                        )
                    )
                } else {
                    linexaString(
                        R.string.download_notification_progress,
                        FileSizeFormatter.format(archiveBytesDone),
                        FileSizeFormatter.format(total),
                        speed,
                        percent ?: 0L
                    )
                }
            }
            else -> linexaString(
                R.string.download_notification_progress_unknown,
                FileSizeFormatter.format(archiveBytesDone),
                FileSizeFormatter.format(archiveSpeedBytesPerSecond)
            )
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(linexaString(R.string.download_notification_distro, title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(archiveContentIntent(current?.request))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        if (!archivePaused && !archiveCancelRequested) {
            if (total != null && total > 0) {
                builder.setProgress(100, (percent ?: 0L).toInt(), false)
            } else {
                builder.setProgress(0, 0, true)
            }
        } else if (total != null && total > 0) {
            builder.setProgress(100, (percent ?: 0L).toInt(), false)
        }

        if (!archiveCancelRequested) {
            if (archivePaused) {
                builder.addAction(
                    0,
                    linexaString(R.string.download_action_resume),
                    archiveActionIntent(current?.identity.orEmpty(), ACTION_ARCHIVE_RESUME, 2)
                )
            } else {
                builder.addAction(
                    0,
                    linexaString(R.string.download_action_pause),
                    archiveActionIntent(current?.identity.orEmpty(), ACTION_ARCHIVE_PAUSE, 1)
                )
            }
            builder.addAction(
                0,
                linexaString(R.string.download_action_cancel),
                archiveActionIntent(current?.identity.orEmpty(), ACTION_ARCHIVE_CANCEL, 3)
            )
        }
        return builder.build()
    }

    private fun postArchiveFinalNotification(
        request: RootFsArchiveRequest,
        outcome: RootFsDownloadHub.Outcome
    ) {
        val title = listOf(request.displayName, request.version)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val notification = when (outcome) {
            is RootFsDownloadHub.Outcome.Success -> NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(linexaString(R.string.download_notification_complete_title, title))
                .setContentText(linexaString(R.string.download_notification_complete_text))
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(archiveContentIntent(request))
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build()

            is RootFsDownloadHub.Outcome.Failure -> NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(linexaString(R.string.download_notification_failed_title, title))
                .setContentText(outcome.reason)
                .setStyle(NotificationCompat.BigTextStyle().bigText(outcome.reason))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(archiveContentIntent(request))
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .build()

            RootFsDownloadHub.Outcome.Cancelled -> return
        }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
            Logger.i(TAG, "Posted final RootFS download notification for ${request.distroId} (${outcome::class.simpleName})")
        }.onFailure {
            Logger.w(TAG, "Could not post final RootFS download notification: ${it.message}")
        }
    }

    /**
     * Opens the install flow for this distro. Navigation-compose consumes the
     * same URI on a cold start; MainActivity handles the warm path.
     */
    private fun archiveContentIntent(request: RootFsArchiveRequest?): PendingIntent? {
        val distroId = request?.distroId ?: return null
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse("linexa://install?distroId=${Uri.encode(distroId)}")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            requestCode(distroId, 9),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun archiveActionIntent(identity: String, action: String, slot: Int): PendingIntent {
        val intent = Intent(this, DownloadService::class.java).apply {
            this.action = action
            putExtra(EXTRA_OPERATION_ID, identity)
        }
        return PendingIntent.getForegroundService(
            this,
            requestCode(identity, slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun contentIntent(current: Session): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_OPERATION_ID, current.operationId)
        }
        return PendingIntent.getActivity(
            this,
            requestCode(current.operationId, 0),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun actionIntent(current: Session, action: String, slot: Int): PendingIntent {
        val intent = Intent(this, DownloadService::class.java).apply {
            this.action = action
            putExtra(EXTRA_OPERATION_ID, current.operationId)
        }
        return PendingIntent.getService(
            this,
            requestCode(current.operationId, slot),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Unique per operation + action: a stale notification cannot hit a newer one. */
    private fun requestCode(operationId: String, slot: Int): Int =
        (operationId.hashCode() * 31 + slot) and 0x0FFFFFFF

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            linexaString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = linexaString(R.string.download_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * Android 15+ dataSync foreground-service lifetime limit. Once the
     * cumulative six-hour background budget is exhausted the system calls this
     * method, the service stops being foreground, and it must call
     * [stopSelf] within a few seconds or the system throws a
     * RemoteServiceException. Preserve resumable partial data and mark the
     * operation interrupted instead of deleting it.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Logger.w(
            TAG,
            "Foreground-service timeout (startId=$startId, fgsType=$fgsType) — preserving partial data"
        )
        val reason = linexaString(R.string.operation_error_download_timeout)
        val current = session
        if (current != null) {
            paused = false
            cancelRequested = false
            legacyTimedOut = true
            activeJob?.cancel()
            activeJob = null
            // Mark the operation FAILED (not silently CANCELLED) with the
            // timeout reason; partial bytes and the sidecar stay resumable.
            finish(OperationRegistry.State.FAILED, error = reason)
        }
        val archive = archiveSession
        if (archive != null) {
            archiveTimedOut = true
            archiveSession = null
            archivePaused = false
            archiveCancelRequested = false
            archiveJob?.cancel()
            archiveJob = null
            archiveStore.markState(archive.identity, RootFsArchiveState.INTERRUPTED, reason)
            archiveHub.complete(archive.identity, RootFsDownloadHub.Outcome.Failure(reason))
            postArchiveFinalNotification(archive.request, RootFsDownloadHub.Outcome.Failure(reason))
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        val archive = archiveSession
        if (archive != null) {
            archiveStore.markState(archive.identity, RootFsArchiveState.INTERRUPTED)
            archiveHub.complete(
                archive.identity,
                RootFsDownloadHub.Outcome.Failure(
                    linexaString(R.string.operation_error_download_interrupted)
                )
            )
            archiveSession = null
            archivePaused = false
            archiveCancelRequested = false
            archiveTimedOut = false
            Logger.i(TAG, "Archive download ${archive.identity} interrupted by service destruction")
        }
        activeJob?.cancel()
        archiveJob?.cancel()
        serviceScope.cancel()
        Logger.i(TAG, "DownloadService destroyed")
    }

    /**
     * mirrors the persisted config.yaml's `linexa.launch` overrides.
     * Fail-open; never throws.
     */
    private fun mirrorLaunchConfig(workspaceId: String, base: RuntimeConfig): RuntimeConfig {
        return try {
            val config = configParser.load(File(fileManager.getWorkspaceBasePath(workspaceId), "config.yaml"))
            if (config?.launch?.hasOverrides == true) config.launchSnapshot() else base
        } catch (e: Exception) {
            Logger.w(TAG, "Could not mirror launch config for $workspaceId: ${e.message}")
            base
        }
    }

    private fun resolveInitialFeatureToggles(workspaceId: String): Map<String, Boolean> {
        return try {
            val config = configParser.load(File(fileManager.getWorkspaceBasePath(workspaceId), "config.yaml"))
            resolveFeatureToggles(
                defaults = WorkspaceContent.builtinFeatureDefaults,
                overrides = config?.features.orEmpty()
            )
        } catch (e: Exception) {
            Logger.w(TAG, "Could not resolve feature defaults for $workspaceId: ${e.message}")
            resolveFeatureToggles(defaults = WorkspaceContent.builtinFeatureDefaults, overrides = emptyMap())
        }
    }

    private fun newWorkspaceMetadata(workspaceId: String, manifest: DistroManifest): WorkspaceMetadata {
        return WorkspaceMetadata(
            id = workspaceId,
            status = WorkspaceStatus.Importing(0f),
            distro = DistroInfo(manifest.displayName, manifest.version, "arm64-v8a"),
            displayName = "${manifest.displayName} ${manifest.version}",
            avatarLetter = manifest.avatarLetter,
            avatarColorHex = manifest.avatarColorHex,
            rootfsPath = fileManager.getRootfsPath(workspaceId).absolutePath,
            createdAt = Instant.now().toEpochMilli(),
            runtimeConfig = RuntimeConfig(),
            terminalSettings = TerminalSettings(),
            featureToggles = emptyMap(),
            attributes = mapOf(ATTR_DISTRO_ID to manifest.id) +
                LrsProvenance.attributesFor(manifest)
        )
    }

    /**
     * Mirror Configuration: resolves the distro source, applying the
     * workspace's persisted RootFS download mirror override when present.
     */
    private suspend fun resolveSource(
        manifest: DistroManifest,
        workspaceId: String
    ): Pair<ResolvedDownload, String?>? {
        var officialFileName: String? =
            manifest.source.staticDownload()?.downloadUrl?.substringAfterLast('/')
        val base = when (val source = manifest.source) {
            is DistroSource.Resolved -> {
                val resolver = resolverRegistry.resolverFor(source.resolverId)
                if (resolver == null) {
                    Logger.w(TAG, "No resolver registered for id: ${source.resolverId}")
                    return null
                }
                try {
                    val r = resolver.resolve(source)
                    if (officialFileName == null) {
                        officialFileName = r.downloadUrl.substringAfterLast('/')
                    }
                    r
                } catch (e: Exception) {
                    Logger.w(TAG, "Resolver '${source.resolverId}' failed for ${manifest.id}: ${e.message}")
                    return null
                }
            }
            // Direct and LRS sources need no lookup; the shared mapping keeps
            // the catalog's inline SHA-256 attached to the request.
            else -> source.staticDownload() ?: return null
        }
        val override = repository.getById(workspaceId)?.attributes
            ?.get(NetworkSettings.KEY_ROOTFS_MIRROR_URL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (override != null) {
            Logger.i(TAG, "RootFS mirror override for $workspaceId: $override")
        }
        val resolved = RootfsMirrorResolver.resolve(manifest, base, override)
        return resolved to officialFileName
    }

    companion object {
        private const val TAG = "DownloadService"
        const val CHANNEL_ID = "download_service"
        const val NOTIFICATION_ID = 3
        const val ACTION_DOWNLOAD = "com.fem.linexa.ACTION_DOWNLOAD"
        const val ACTION_PAUSE = "com.fem.linexa.ACTION_PAUSE_DOWNLOAD"
        const val ACTION_RESUME = "com.fem.linexa.ACTION_RESUME_DOWNLOAD"
        const val ACTION_CANCEL = "com.fem.linexa.ACTION_CANCEL_DOWNLOAD"
        const val ACTION_ARCHIVE_DOWNLOAD = "com.fem.linexa.ACTION_ARCHIVE_DOWNLOAD"
        const val ACTION_ARCHIVE_PAUSE = "com.fem.linexa.ACTION_ARCHIVE_PAUSE"
        const val ACTION_ARCHIVE_RESUME = "com.fem.linexa.ACTION_ARCHIVE_RESUME"
        const val ACTION_ARCHIVE_CANCEL = "com.fem.linexa.ACTION_ARCHIVE_CANCEL"
        const val EXTRA_DISTRO_ID = "distro_id"
        const val EXTRA_EXISTING_WORKSPACE_ID = "existing_workspace_id"
        const val EXTRA_OPERATION_ID = "operation_id"
        const val EXTRA_OPEN_OPERATION_ID = "open_operation_id"
        const val EXTRA_DISPLAY_NAME = "display_name"
        const val EXTRA_VERSION = "distro_version"
        const val EXTRA_ARCHITECTURE = "architecture"
        const val EXTRA_DOWNLOAD_URL = "download_url"
        const val EXTRA_CHECKSUM_URL = "checksum_url"
        const val EXTRA_SHA256 = "sha256"
        const val EXTRA_EXPECTED_BYTES = "expected_bytes"
        const val EXTRA_CHECKSUM_FORMAT = "checksum_format"
        const val EXTRA_CHECKSUM_LOOKUP_NAME = "checksum_lookup_name"
        const val EXTRA_FORCE_DOWNLOAD = "force_download"

        /** Workspace-attribute key recording which catalog distro this workspace came from. */
        const val ATTR_DISTRO_ID = "distroId"

        private const val STAGE_DOWNLOAD = "download"
        private const val STAGE_ANALYZE = "analyze"
        private const val STAGE_EXTRACT = "extract"
        private const val STAGE_FIX = "fix"
        private const val STAGE_FINALIZE = "finalize"

        private const val NOTIFICATION_INTERVAL_MS = 1_000L
        private const val SPEED_WINDOW_MS = 1_000L

        fun downloadIntent(context: Context, distroId: String): Intent {
            return Intent(context, DownloadService::class.java).apply {
                action = ACTION_DOWNLOAD
                putExtra(EXTRA_DISTRO_ID, distroId)
            }
        }

        fun retryIntent(context: Context, workspaceId: String, distroId: String): Intent {
            return downloadIntent(context, distroId).apply {
                putExtra(EXTRA_EXISTING_WORKSPACE_ID, workspaceId)
            }
        }

        /** Start (or reattach to) a foreground archive transfer for the install flow. */
        fun archiveIntent(
            context: Context,
            request: RootFsArchiveRequest,
            force: Boolean
        ): Intent = Intent(context, DownloadService::class.java).apply {
            action = ACTION_ARCHIVE_DOWNLOAD
            putExtra(EXTRA_DISTRO_ID, request.distroId)
            putExtra(EXTRA_DISPLAY_NAME, request.displayName)
            putExtra(EXTRA_VERSION, request.version)
            putExtra(EXTRA_ARCHITECTURE, request.architecture)
            putExtra(EXTRA_DOWNLOAD_URL, request.downloadUrl)
            putExtra(EXTRA_CHECKSUM_URL, request.checksumUrl)
            putExtra(EXTRA_CHECKSUM_FORMAT, request.checksumFormat.name)
            putExtra(EXTRA_CHECKSUM_LOOKUP_NAME, request.checksumLookupName)
            putExtra(EXTRA_SHA256, request.sha256)
            putExtra(EXTRA_EXPECTED_BYTES, request.expectedSizeBytes ?: -1L)
            putExtra(EXTRA_FORCE_DOWNLOAD, force)
        }

        fun archivePauseIntent(context: Context, identity: String): Intent =
            archiveActionIntent(context, ACTION_ARCHIVE_PAUSE, identity)

        fun archiveResumeIntent(context: Context, identity: String): Intent =
            archiveActionIntent(context, ACTION_ARCHIVE_RESUME, identity)

        fun archiveCancelIntent(context: Context, identity: String): Intent =
            archiveActionIntent(context, ACTION_ARCHIVE_CANCEL, identity)

        private fun archiveActionIntent(context: Context, action: String, identity: String): Intent =
            Intent(context, DownloadService::class.java).apply {
                this.action = action
                putExtra(EXTRA_OPERATION_ID, identity)
            }

        private fun archiveRequestFrom(intent: Intent): RootFsArchiveRequest? {
            val distroId = intent.getStringExtra(EXTRA_DISTRO_ID) ?: return null
            val downloadUrl = intent.getStringExtra(EXTRA_DOWNLOAD_URL) ?: return null
            val format = intent.getStringExtra(EXTRA_CHECKSUM_FORMAT)
                ?.let { runCatching { ChecksumFormat.valueOf(it) }.getOrNull() }
                ?: ChecksumFormat.NONE
            return RootFsArchiveRequest(
                distroId = distroId,
                displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME) ?: distroId,
                version = intent.getStringExtra(EXTRA_VERSION).orEmpty(),
                architecture = intent.getStringExtra(EXTRA_ARCHITECTURE) ?: "arm64-v8a",
                downloadUrl = downloadUrl,
                checksumUrl = intent.getStringExtra(EXTRA_CHECKSUM_URL),
                checksumFormat = format,
                checksumLookupName = intent.getStringExtra(EXTRA_CHECKSUM_LOOKUP_NAME)
                    ?: downloadUrl.substringAfterLast('/'),
                sha256 = intent.getStringExtra(EXTRA_SHA256),
                expectedSizeBytes = intent.getLongExtra(EXTRA_EXPECTED_BYTES, -1L)
                    .takeIf { it > 0L }
            )
        }
    }

    private fun archiveRequestFrom(intent: Intent): RootFsArchiveRequest? =
        Companion.archiveRequestFrom(intent)
}

sealed interface DownloadEvent {
    data class Started(val workspaceId: String) : DownloadEvent
    data class Progress(val workspaceId: String, val progress: Float) : DownloadEvent
    data class Completed(val workspaceId: String) : DownloadEvent
    data class Failed(val workspaceId: String, val reason: String) : DownloadEvent
}
