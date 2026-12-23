package com.fem.linexa.architecture

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Stage 2 wiring guard: the picker, persisted-permission check and ancestry
 * adapter are platform code, so the properties that matter are textual.
 */
class SafGrantLifecycleWiringSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/domain/workspace/grants/GrantLifecycle.kt")
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    @Test
    fun thePickerUsesTheSystemTreeActionWithEveryRequiredFlag() {
        val picker = source("src/main/java/com/fem/linexa/data/provider/SafTreePickerContract.kt")
        assertTrue(picker.contains("Intent.ACTION_OPEN_DOCUMENT_TREE"))
        assertTrue(picker.contains("FLAG_GRANT_READ_URI_PERMISSION"))
        assertTrue(picker.contains("FLAG_GRANT_WRITE_URI_PERMISSION"))
        assertTrue(picker.contains("FLAG_GRANT_PERSISTABLE_URI_PERMISSION"))
        assertTrue(picker.contains("FLAG_GRANT_PREFIX_URI_PERMISSION"))
        assertTrue(picker.contains("Activity.RESULT_OK"))
    }

    @Test
    fun thePermissionGatewayRequiresBothReadAndWritePersisted() {
        val gateway =
            source("src/main/java/com/fem/linexa/data/provider/AndroidGrantPermissionGateway.kt")
        assertTrue(gateway.contains("takePersistableUriPermission"))
        assertTrue(gateway.contains("persistedUriPermissions"))
        assertTrue(gateway.contains("permission.isReadPermission"))
        assertTrue(gateway.contains("permission.isWritePermission"))
        assertTrue(gateway.contains("releasePersistableUriPermission"))
    }

    @Test
    fun theAncestryAdapterUsesProviderDocumentIdsRatherThanUriPrefixes() {
        val source =
            source("src/main/java/com/fem/linexa/data/provider/AndroidProviderAncestrySource.kt")
        assertTrue(source.contains("DocumentsContract.findDocumentPath"))
        assertTrue(source.contains("DocumentsContract.buildRootsUri"))
        assertTrue(source.contains("buildChildDocumentsUriUsingTree"))
        assertTrue(source.contains("COLUMN_DOCUMENT_ID"))
        assertFalse(source.contains(".startsWith("))
        assertFalse(source.contains("lastPathSegment"))
    }

    @Test
    fun theLifecycleNeverCallsThePickerOrAndroidFromTheDomain() {
        val domain = source("src/main/java/com/fem/linexa/domain/workspace/grants/GrantLifecycle.kt")
        assertFalse(domain.contains("import android."))
        assertFalse(domain.contains("Intent"))
        assertFalse(domain.contains("ContentResolver"))
    }

    @Test
    fun theLifecycleDoesNotReachIntoRuntimeMirrorOrServiceCode() {
        val domain = source("src/main/java/com/fem/linexa/domain/workspace/grants/GrantLifecycle.kt")
        assertFalse(domain.contains("import com.fem.linexa.service"))
        assertFalse(domain.contains("import com.fem.linexa.data"))
        assertFalse(domain.contains("ContainerRuntime"))
        assertFalse(domain.contains("MirrorEngine"))
    }

    private fun source(relativePath: String): String =
        File(moduleRoot, relativePath).readText()
}
