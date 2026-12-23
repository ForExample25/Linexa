package com.fem.linexa.service.distro

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Lifecycle contract for RootFS downloads after the foreground-service rework.
 *
 * A previous gap: the install flow downloaded into the transient workspace
 * (`{workspace}/.download-cache`) from [com.fem.linexa.service.installer.InstallCoordinator]'s
 * own coroutine, so it had no foreground notification and the archive was
 * deleted when the user left the flow. These source-level properties pin the
 * replacement contract (DownloadService cannot be constructed in a pure JVM
 * test — it is an Android `Service` with injected dependencies):
 *
 * 1. the install flow starts [DownloadService] and waits for
 *    [RootFsDownloadHub], never downloading in the Activity/ViewModel scope;
 * 2. the service keeps resumable partial bytes on an ordinary failure and only
 *    discards them on an explicit cancel;
 * 3. a validated archive is durable and is NOT deleted by installing,
 *    cancelling an analysis, or leaving the flow; only an explicit
 *    `deleteArchive` or a failed analysis invalidates it;
 * 4. progress notifications expose downloading/paused/completed/failed states
 *    with Pause/Resume/Cancel actions.
 */
class DownloadServiceCacheLifecycleSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = "src/main/java/com/fem/linexa/service/distro/DownloadService.kt"
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, marker).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun sourceOf(relative: String): String =
        File(moduleRoot, "src/main/java/$relative").readText()

    private val serviceSource: String
        get() = sourceOf("com/fem/linexa/service/distro/DownloadService.kt")

    private val coordinatorSource: String
        get() = sourceOf("com/fem/linexa/service/installer/InstallCoordinator.kt")

    private val storeSource: String
        get() = sourceOf("com/fem/linexa/service/distro/RootFsDownloadStore.kt")

    private val moduleSource: String
        get() = sourceOf("com/fem/linexa/di/RootFsDownloadModule.kt")

    /** Lines of [text] with comments removed. */
    private fun code(text: String): String = text
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        .lineSequence()
        .filterNot { it.trimStart().startsWith("//") }
        .joinToString("\n")

    private val analyzeFailureBranch: String
        get() = code(
            serviceSource
                .substringAfter("when (analysis) {")
                .substringAfter("is AnalyzeResult.Failure -> {")
                .substringBefore("is AnalyzeResult.Success -> {")
        )

    private val archiveDownloadFailureBranch: String
        get() = code(
            serviceSource
                .substringAfter("when (archiveOutcome) {")
                .substringAfter("is RootFsDownloadHub.Outcome.Failure -> {")
                .substringBefore("RootFsDownloadHub.Outcome.Cancelled -> {")
        )

    private fun countOccurrences(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    @Test
    fun anUnusableArchiveIsInvalidatedBeforeTheWorkspaceIsMarkedBroken() {
        val invalidate = "archiveStore.invalidate(archiveIdentity, analysis.reason)"
        val broken = "WorkspaceStatus.Broken(analysis.reason)"
        val failed = "DownloadEvent.Failed(workspaceId, analysis.reason)"
        assertTrue(
            "an analyzed-but-unusable archive must be invalidated so it is never offered for " +
                "reuse again\n$analyzeFailureBranch",
            analyzeFailureBranch.contains(invalidate)
        )
        val invalidateIndex = analyzeFailureBranch.indexOf(invalidate)
        val brokenIndex = analyzeFailureBranch.indexOf(broken)
        val failedIndex = analyzeFailureBranch.indexOf(failed)
        assertTrue(
            "the workspace must be marked Broken with the analysis reason\n$analyzeFailureBranch",
            brokenIndex >= 0
        )
        assertTrue(
            "the order must be invalidate -> Broken -> Failed\n$analyzeFailureBranch",
            invalidateIndex < brokenIndex && brokenIndex < failedIndex
        )
    }

    @Test
    fun aDownloadFailureKeepsTheResumablePartial() {
        assertTrue(
            "the download-failure branch must mark the workspace Broken with the download reason",
            archiveDownloadFailureBranch.contains("WorkspaceStatus.Broken(archiveOutcome.reason)")
        )
        assertFalse(
            "a download failure must NOT delete the archive or the partial bytes: they are the " +
                "Range/If-Range resume input (HttpDistroDownloaderResumeTest pins the protocol)\n" +
                archiveDownloadFailureBranch,
            archiveDownloadFailureBranch.contains("deleteDownloadCache") ||
                archiveDownloadFailureBranch.contains("cancelActive") ||
                archiveDownloadFailureBranch.contains("discardActive") ||
                archiveDownloadFailureBranch.contains("deleteArchive")
        )
    }

    @Test
    fun completedArchivesAreNeverDeletedByTheServiceOrTheCoordinator() {
        assertEquals(
            "the download service must never delete a completed archive — only the user's explicit " +
                "delete action may do that",
            0,
            countOccurrences(serviceSource, "archiveStore.deleteArchive")
        )
        assertEquals(
            "the install flow must never delete a completed archive on cancel/failure/success",
            0,
            countOccurrences(coordinatorSource, "archiveStore.deleteArchive")
        )
        assertEquals(
            "the install flow must never discard an active partial from the UI layer; that is " +
                "the service's job and only on explicit cancel",
            0,
            countOccurrences(coordinatorSource, "archiveStore.cancelActive") +
                countOccurrences(coordinatorSource, "archiveStore.discardActive")
        )
    }

    @Test
    fun theInstallFlowHandsTheTransferToTheForegroundService() {
        assertTrue(
            "InstallCoordinator must start the foreground service rather than download in its " +
                "own coroutine",
            coordinatorSource.contains("DownloadService.archiveIntent(application, request, force)") &&
                coordinatorSource.contains("ContextCompat.startForegroundService")
        )
        assertTrue(
            "the install flow must await the service/hub outcome",
            coordinatorSource.contains("archiveHub.expect(identity)") &&
                coordinatorSource.contains("outcome.await()")
        )
        assertTrue(
            "a non-forced transfer must be redelivered after a process kill so it resumes",
            serviceSource.contains("START_REDELIVER_INTENT")
        )
        assertTrue(
            "the service must have a dedicated archive-transport action",
            serviceSource.contains("ACTION_ARCHIVE_DOWNLOAD")
        )
    }

    @Test
    fun theStoreIsPersistentInternalStorageNotCacheDir() {
        assertTrue(
            "the archive store must be created under Application.filesDir",
            moduleSource.contains("context.filesDir") &&
                moduleSource.contains("RootFsDownloadStore.ROOT_DIR_NAME")
        )
        assertTrue(
            "the store directory name must be rootfs-downloads",
            storeSource.contains("ROOT_DIR_NAME = \"rootfs-downloads\"")
        )
        assertFalse(
            "the archive store must never be based on cacheDir",
            code(storeSource).contains("cacheDir") || code(moduleSource).contains("cacheDir")
        )
    }

    @Test
    fun theNotificationCarriesEveryStateAndControl() {
        assertTrue(
            "downloading progress must include bytes, total, speed and percent",
            serviceSource.contains("download_notification_progress") &&
                serviceSource.contains("download_notification_progress_eta")
        )
        assertTrue(
            "paused must have its own text and a Resume action",
            serviceSource.contains("download_notification_paused") &&
                serviceSource.contains("ACTION_ARCHIVE_RESUME")
        )
        assertTrue(
            "the notification must offer Pause and Cancel while downloading",
            serviceSource.contains("ACTION_ARCHIVE_PAUSE") &&
                serviceSource.contains("ACTION_ARCHIVE_CANCEL")
        )
        assertTrue(
            "completed and failed have dedicated notifications",
            serviceSource.contains("postArchiveFinalNotification") &&
                serviceSource.contains("download_notification_complete_title") &&
                serviceSource.contains("download_notification_failed_title")
        )
        assertTrue(
            "tapping the notification must reopen the install flow",
            serviceSource.contains("linexa://install?distroId=")
        )
    }

    @Test
    fun cancellingADownloadDiscardsOnlyUnfinishedBytes() {
        val cancelBody = code(
            storeSource
                .substringAfter("fun cancelActive(identity: String)")
                .substringBefore("fun discardActive(identity: String)")
        )
        assertTrue(
            "cancelActive must discard the active partial",
            cancelBody.contains("discardActive(identity)")
        )
        assertFalse(
            "cancelActive must not delete a completed archive",
            cancelBody.contains("deleteArchive") || cancelBody.contains("completedFileFor")
        )
    }

    @Test
    fun aCancelThatOutlivesTheServiceStillDiscardsOnlyTheNamedPartial() {
        val cancelBody = code(
            serviceSource
                .substringAfter("private fun cancelArchive(operationId: String?)")
                .substringBefore("// ── controls")
        )
        assertTrue(
            "a notification cancel can arrive after the process was rebuilt; it must still " +
                "discard the unfinished transfer named by the action",
            cancelBody.contains("archiveStore.cancelActive(operationId)")
        )
        assertFalse(
            "a stale cancel must never delete a completed archive",
            cancelBody.contains("deleteArchive")
        )
    }

    @Test
    fun tappingTheDownloadNotificationCanLaunchTheActivityFromTheService() {
        val contentIntent = code(
            serviceSource
                .substringAfter("private fun archiveContentIntent")
                .substringBefore("private fun archiveActionIntent")
        )
        assertTrue(
            "a PendingIntent created by a Service needs FLAG_ACTIVITY_NEW_TASK",
            contentIntent.contains("Intent.FLAG_ACTIVITY_NEW_TASK") &&
                contentIntent.contains("linexa://install?distroId=")
        )
    }

    @Test
    fun aStaleNotificationActionNeverStopsAnotherLiveTransfer() {
        val reject = code(
            serviceSource
                .substringAfter("private fun rejectStaleAction()")
                .substringBefore("private fun beginDownload(")
        )
        assertTrue(
            "a stale notification action must not replace or stop a live transfer",
            reject.contains("if (session != null || archiveSession != null)") &&
                reject.indexOf("if (session != null || archiveSession != null)") <
                reject.indexOf("startForeground(")
        )
    }

    @Test
    fun pausingAndResumingQuicklyDoesNotInterruptTheResumedTransfer() {
        val transfer = code(
            serviceSource
                .substringAfter("private suspend fun runArchiveTransfer(current: ArchiveSession)")
                .substringBefore("private fun finishArchiveTransfer(")
        )
        assertTrue(
            "each transfer run must capture the run it belongs to",
            transfer.contains("val runId = current.runId")
        )
        val cancellation = transfer
            .substringAfter("catch (e: CancellationException)")
            .substringBefore("throw e")
        assertTrue(
            "a cancellation superseded by a resume must be recognised before the " +
                "pause/interruption branches",
            cancellation.contains("current.runId != runId") &&
                cancellation.indexOf("current.runId != runId") <
                cancellation.indexOf("RootFsArchiveState.INTERRUPTED")
        )
        val resume = code(
            serviceSource
                .substringAfter("private fun resumeArchive(operationId: String?)")
                .substringBefore("private fun cancelArchive(operationId: String?)")
        )
        assertTrue(
            "resume must invalidate the paused run's cancellation handler",
            resume.contains("current.runId += 1L")
        )
        assertTrue(
            "the paused handler must not overwrite state published by the resumed run",
            cancellation.substringAfter("archivePaused -> {")
                .substringBefore("else -> {")
                .contains("if (current.runId == runId)")
        )
    }
}
