package com.fem.linexa.service.installer

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F14 (R2): the stale-declaration clear must run before extraction starts, not
 * after the tree exists. A retry reuses the workspace id, so ordering is the
 * whole safety property.
 */
class StagedRootFsInstallerConfigClearSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = "src/main/java/com/fem/linexa/service/installer/StagedRootFsInstaller.kt"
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

    @Test
    fun thePreviousDeclarationIsClearedBeforeTheExtractorRuns() {
        val text = File(
            moduleRoot,
            "src/main/java/com/fem/linexa/service/installer/StagedRootFsInstaller.kt"
        ).readText()
        val code = text
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        val installStaged = code.substringAfter("private suspend fun installStaged(")

        val clearAt = installStaged.indexOf("fileManager.deleteWorkspaceConfigIfPresent(workspaceId)")
        val extractAt = installStaged.indexOf("rootfsExtractor.extractWithOutcome(")

        assertTrue("the F14 clear must exist in installStaged", clearAt >= 0)
        assertTrue("the extraction call must exist in installStaged", extractAt >= 0)
        assertTrue(
            "a stale declaration must be cleared BEFORE extraction, not after",
            clearAt < extractAt
        )
    }
}
