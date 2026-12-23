package com.fem.linexa.architecture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Stage 1 write-path ownership guard.
 *
 * The unit tests prove the runtime checks; this test proves the checks are
 * actually wired and that no second production writer exists. It reads the
 * sources because the defect would be a new textual call site, not a changed
 * runtime behaviour.
 */
class GrantWritePathWiringSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/domain/workspace/WorkspaceAttributeOwnership.kt")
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
    fun theGrantKeyIsNamedByItsOwnerAndItsTwoGuardsOnlyInCode() {
        val allowed = setOf(
            "src/main/java/com/fem/linexa/domain/workspace/WorkspaceAttributeOwnership.kt",
            "src/main/java/com/fem/linexa/data/repository/WorkspaceRepositoryImpl.kt",
            "src/main/java/com/fem/linexa/data/repository/FolderGrantRepositoryImpl.kt"
        )

        val mentions = mainSources()
            .filter { (_, text) ->
                text.lineSequence()
                    .map(String::trim)
                    .any { line ->
                        line.contains("FolderGrantCodec.KEY_GRANTS") &&
                            !line.startsWith("*") &&
                            !line.startsWith("//")
                    }
            }
            .map { (file, _) -> file.relativeTo(moduleRoot).invariantSeparatorsPath }
            .toSet()

        assertEquals(
            "a new production file names the reserved grant key in code; route it through FolderGrantRepository",
            allowed,
            mentions
        )
    }

    @Test
    fun theAtomicReservedWriteHasExactlyOneProductionCaller() {
        val callers = mainSources()
            .filter { (_, text) -> text.contains(".mutateReservedAttribute(") }
            .map { (file, _) -> file.relativeTo(moduleRoot).invariantSeparatorsPath }
            .toSet()

        assertEquals(
            setOf("src/main/java/com/fem/linexa/data/repository/FolderGrantRepositoryImpl.kt"),
            callers
        )
    }

    @Test
    fun everyGenericWritePathCallsItsGuard() {
        val impl = source(
            "src/main/java/com/fem/linexa/data/repository/WorkspaceRepositoryImpl.kt"
        )
        assertTrue(impl.contains("requireInsertAllowed("))
        assertTrue(impl.contains("requireMergeAllowed("))
        assertTrue(impl.contains("requireGenericMutationAllowed("))
    }

    @Test
    fun theGrantRepositoryUsesTheRuntimeAuthoritySource() {
        val impl = source(
            "src/main/java/com/fem/linexa/data/repository/FolderGrantRepositoryImpl.kt"
        )
        assertTrue(impl.contains("ProviderAuthoritySource"))
        assertTrue(impl.contains("providerAuthoritySource.authority()"))
    }

    @Test
    fun noProductionSourceHardcodesTheProductionProviderAuthority() {
        val offenders = mainSources()
            .filter { (_, text) -> text.contains("\"com.fem.linexa.docs\"") }
            .map { (file, _) -> file.relativeTo(moduleRoot).invariantSeparatorsPath }

        assertTrue(
            "hardcoded own-provider authority in $offenders; resolve it from Context.packageName",
            offenders.isEmpty()
        )
    }

    private fun source(relativePath: String): String =
        File(moduleRoot, relativePath).readText()

    private fun mainSources(): List<Pair<File, String>> {
        val root = File(moduleRoot, "src/main/java")
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to it.readText() }
            .toList()
    }
}
