package com.fem.linexa.service.runtime

import android.app.Application
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * F14 (R2): a retry must not inherit the previous attempt's declaration.
 * `deleteWorkspaceConfigIfPresent` removes both the live config and the staged
 * copy without touching unrelated install scratch.
 */
class WorkspaceFileManagerConfigClearTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun manager(): WorkspaceFileManager {
        val app = Mockito.mock(Application::class.java)
        Mockito.`when`(app.filesDir).thenReturn(tmp.newFolder("files"))
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))
        return WorkspaceFileManager(app)
    }

    @Test
    fun clearsBothTheLiveAndStagedConfig() {
        val fileManager = manager()
        val id = "retry-ws"
        fileManager.getWorkspaceConfigPath(id).apply {
            parentFile?.mkdirs()
            writeText("linexa:\n  schema_version: 1\n")
        }
        fileManager.getStagedConfigPath(id).apply {
            parentFile?.mkdirs()
            writeText("stale staged declaration\n")
        }
        val scratch = File(fileManager.getWorkspaceBasePath(id), ".import-cache").apply { mkdirs() }

        assertTrue(fileManager.deleteWorkspaceConfigIfPresent(id))

        assertFalse(fileManager.getWorkspaceConfigPath(id).exists())
        assertFalse(fileManager.getStagedConfigPath(id).exists())
        assertTrue("unrelated install scratch must survive", scratch.exists())
    }

    @Test
    fun reportsFalseWhenNeitherFileExists() {
        val fileManager = manager()
        val id = "fresh-ws"

        assertFalse(fileManager.deleteWorkspaceConfigIfPresent(id))
    }
}
