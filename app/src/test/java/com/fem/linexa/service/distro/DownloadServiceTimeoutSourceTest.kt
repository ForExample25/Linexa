package com.fem.linexa.service.distro

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.NodeList

/**
 * Android 15+ enforces a six-hour background budget for `dataSync` foreground
 * services. When it is exhausted the platform calls `Service.onTimeout(int,
 * int)`; the service must call `stopSelf()` within seconds or the system
 * throws `RemoteServiceException`. These source/manifest contracts pin the
 * fix so a future refactor cannot silently drop the override or start
 * deleting resumable partial data on timeout.
 */
class DownloadServiceTimeoutSourceTest {

    private lateinit var manifest: Element

    @Before
    fun loadInputs() {
        val marker = "src/main/java/com/fem/linexa/service/distro/DownloadService.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                val document = DocumentBuilderFactory.newInstance()
                    .newDocumentBuilder()
                    .parse(File(dir, "src/main/AndroidManifest.xml"))
                manifest = document.documentElement
                return
            }
            dir = dir.parentFile
        }
        error("Could not locate app module from ${File(".").absolutePath}")
    }

    private fun serviceSource(): String {
        val marker = "src/main/java/com/fem/linexa/service/distro/DownloadService.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            val file = File(dir, marker)
            if (file.exists()) return file.readText()
            dir = dir.parentFile
        }
        error("Could not locate DownloadService.kt from ${File(".").absolutePath}")
    }

    private fun timeoutBody(source: String): String {
        val start = source.indexOf("override fun onTimeout(startId: Int, fgsType: Int)")
        assertTrue("DownloadService must override Android 15+ onTimeout", start >= 0)
        val end = source.indexOf("override fun onDestroy()", start)
        assertTrue("onTimeout must be followed by onDestroy in this source", end > start)
        return source.substring(start, end)
            .lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
    }

    @Test
    fun timeoutOverrideStopsTheServicePromptly() {
        val body = timeoutBody(serviceSource())
        assertTrue(
            "onTimeout must call stopSelf() so the system does not throw RemoteServiceException\n$body",
            body.contains("stopSelf()")
        )
        assertTrue(
            "onTimeout should remove the foreground notification before stopping",
            body.contains("stopForeground(STOP_FOREGROUND_REMOVE)")
        )
    }

    @Test
    fun timeoutPreservesPartialArchiveDataInsteadOfDeletingIt() {
        val body = timeoutBody(serviceSource())
        assertTrue(
            "timeout must persist INTERRUPTED so the next attempt can resume\n$body",
            body.contains("RootFsArchiveState.INTERRUPTED")
        )
        assertTrue(
            "timeout must publish a terminal failure through the hub",
            body.contains("RootFsDownloadHub.Outcome.Failure(reason)")
        )
        assertFalse(
            "timeout must not discard resumable partial bytes",
            body.contains("cancelActive") || body.contains("discardActive")
        )
    }

    @Test
    fun timeoutHandlesTheLegacyPipelineAndPreservesItsPartialToo() {
        val source = serviceSource()
        val body = timeoutBody(source)
        assertTrue(
            "onTimeout must cancel and terminally fail an active legacy DownloadService session\n$body",
            body.contains("legacyTimedOut = true") &&
                body.contains("activeJob?.cancel()") &&
                body.contains("OperationRegistry.State.FAILED")
        )
        val timedOutBranch = source.substringAfter("legacyTimedOut -> {")
            .substringBefore("else -> {")
        assertTrue(
            "the legacy cancellation catch must recognize the timeout instead of the teardown path",
            timedOutBranch.contains("Download pipeline stopped by foreground-service timeout")
        )
        assertFalse(
            "timeout cleanup must not delete a workspace or resumable partial bytes",
            body.contains("deleteWorkspace") || body.contains("cancelActive")
        )
    }

    @Test
    fun manifestDeclaresDataSyncForegroundServiceAndPermission() {
        val services = manifest.getElementsByTagName("service")
        val download = (0 until services.length)
            .mapNotNull { services.item(it) as? Element }
            .firstOrNull {
                it.getAttribute("android:name") == ".service.distro.DownloadService"
            }
        assertNotNull("manifest must declare DownloadService", download)
        assertTrue(
            "DownloadService must declare foregroundServiceType=dataSync",
            download!!.getAttribute("android:foregroundServiceType")
                .split('|')
                .map(String::trim)
                .contains("dataSync")
        )
        val permissions = manifest.getElementsByTagName("uses-permission")
        val names = (0 until permissions.length)
            .mapNotNull { permissions.item(it) as? Element }
            .map { it.getAttribute("android:name") }
        assertTrue(
            "targetSdk 36 needs FOREGROUND_SERVICE_DATA_SYNC for the dataSync FGS",
            names.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC")
        )
        assertTrue(
            "DownloadService is exported=false as it only receives app PendingIntents",
            download.getAttribute("android:exported") == "false"
        )
        assertEquals(
            "DownloadService must not declare a specialUse subtype without specialUse",
            "",
            download.getElementsByTagName("property").let { nodes: NodeList ->
                (0 until nodes.length)
                    .mapNotNull { nodes.item(it) as? Element }
                    .firstOrNull {
                        it.getAttribute("android:name") ==
                            "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                    }?.getAttribute("android:value") ?: ""
            }
        )
    }
}
