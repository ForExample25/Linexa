package com.fem.linexa.service.installer

import android.app.Application
import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.distro.DownloadService
import com.fem.linexa.service.rootfs.BundledRootfsMetadataProvider
import com.fem.linexa.service.rootfs.RootFsInspector
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.workspaceconfig.WorkspaceConfigParser
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * R2: recovery-side declaration rediscovery. The critical property is that a
 * source that exists but cannot be read is `Invalid`, never `None` — a silent
 * `None` would remove the check that should have blocked `Ready`.
 */
class RootFsDeclarationResolverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var fileManager: WorkspaceFileManager
    private lateinit var resolver: RootFsDeclarationResolver
    private lateinit var bundled: BundledRootfsMetadataProvider

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        val app = Mockito.mock(Application::class.java)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))
        fileManager = WorkspaceFileManager(app)
        bundled = BundledRootfsMetadataProvider { null }
        resolver = RootFsDeclarationResolver(
            fileManager = fileManager,
            inspector = RootFsInspector(WorkspaceConfigParser()),
            bundledProfiles = bundled
        )
    }

    private fun metadata(
        id: String,
        distroVersion: String = "13",
        attributes: Map<String, String> = emptyMap()
    ): WorkspaceMetadata = WorkspaceMetadata(
        id = id,
        status = WorkspaceStatus.Importing(0.5f),
        distro = DistroInfo("Debian", distroVersion, "arm64-v8a"),
        displayName = id,
        avatarLetter = "D",
        avatarColorHex = "#000000",
        rootfsPath = fileManager.getRootfsPath(id).absolutePath,
        createdAt = 1_700_000_000_000L,
        runtimeConfig = RuntimeConfig(),
        terminalSettings = TerminalSettings(),
        featureToggles = emptyMap(),
        attributes = attributes
    )

    private fun yaml(command: String) = """
        linexa:
          schema_version: 1
          distro:
            id: debian
            name: Debian GNU/Linux
            version: 13
          architecture: arm64
          health_check:
            command: $command
    """.trimIndent()

    private fun writeWorkspaceConfig(id: String, command: String) {
        val file = fileManager.getWorkspaceConfigPath(id)
        file.parentFile?.mkdirs()
        file.writeText(yaml(command))
    }

    private fun writeRootfsFile(id: String, name: String, command: String) {
        val rootfs = fileManager.getRootfsPath(id)
        rootfs.mkdirs()
        File(rootfs, name).writeText(yaml(command))
    }

    @Test
    fun workspaceConfigIsTheFirstSource() {
        val id = "workspace-config-ws"
        writeWorkspaceConfig(id, "test -x /bin/sh")
        writeRootfsFile(id, ".linexa.yaml", "must-not-win")

        val declaration = resolver.resolve(metadata(id)) as RootFsDeclaration.Declared

        assertEquals(RootFsDeclarationSource.WORKSPACE_CONFIG, declaration.source)
        assertEquals("test -x /bin/sh", declaration.healthCheck?.command)
    }

    @Test
    fun rootfsDotLinexaIsUsedWhenTheWorkspaceConfigIsAbsent() {
        val id = "rootfs-dot-ws"
        writeRootfsFile(id, ".linexa.yaml", "test -x /usr/bin/apt-get")

        val declaration = resolver.resolve(metadata(id)) as RootFsDeclaration.Declared

        assertEquals(RootFsDeclarationSource.ROOTFS_DOT_LINEXA, declaration.source)
        assertEquals("test -x /usr/bin/apt-get", declaration.healthCheck?.command)
    }

    @Test
    fun dotLinexaWinsOverTheOlderLinexaSpelling() {
        val id = "both-spellings-ws"
        writeRootfsFile(id, ".linexa.yaml", "dot-wins")
        writeRootfsFile(id, "linexa.yaml", "old-loses")

        val declaration = resolver.resolve(metadata(id)) as RootFsDeclaration.Declared

        assertEquals(RootFsDeclarationSource.ROOTFS_DOT_LINEXA, declaration.source)
        assertEquals("dot-wins", declaration.healthCheck?.command)
    }

    @Test
    fun bundledProfileIsUsedWhenNoFileExists() {
        val id = "bundled-ws"
        val bytes = File("src/main/assets/rootfs/metadata/debian.linexa.yaml").readBytes()
        val provider = BundledRootfsMetadataProvider { fileName ->
            if (fileName.endsWith("debian.linexa.yaml")) bytes else null
        }
        val resolverWithAssets = RootFsDeclarationResolver(
            fileManager = fileManager,
            inspector = RootFsInspector(WorkspaceConfigParser()),
            bundledProfiles = provider
        )

        val declaration = resolverWithAssets.resolve(
            metadata(id, attributes = mapOf(DownloadService.ATTR_DISTRO_ID to "debian"))
        ) as RootFsDeclaration.Declared

        assertEquals(RootFsDeclarationSource.BUNDLED_PROFILE, declaration.source)
        assertEquals(
            "test -x /bin/bash && test -x /usr/bin/apt-get",
            declaration.healthCheck?.command
        )
    }

    @Test
    fun noFileAndNoBundledProfileIsNone() {
        assertEquals(RootFsDeclaration.None, resolver.resolve(metadata("nothing-ws")))
    }

    @Test
    fun malformedWorkspaceConfigIsInvalidNeverNone() {
        val id = "malformed-ws"
        val file = fileManager.getWorkspaceConfigPath(id)
        file.parentFile?.mkdirs()
        file.writeText("linexa: [unterminated")

        val declaration = resolver.resolve(metadata(id))

        assertTrue("an unreadable declaration must fail closed", declaration is RootFsDeclaration.Invalid)
        assertEquals(
            RootFsDeclarationSource.WORKSPACE_CONFIG,
            (declaration as RootFsDeclaration.Invalid).source
        )
        assertTrue(declaration.reason.isNotBlank())
    }

    @Test
    fun oversizeWorkspaceConfigIsInvalid() {
        val id = "oversize-ws"
        val file = fileManager.getWorkspaceConfigPath(id)
        file.parentFile?.mkdirs()
        file.writeText("linexa:\n" + "x".repeat(WorkspaceConfigParser.MAX_CONFIG_BYTES))

        val declaration = resolver.resolve(metadata(id))

        assertTrue(declaration is RootFsDeclaration.Invalid)
        assertTrue((declaration as RootFsDeclaration.Invalid).reason.contains("exceeds"))
    }

    @Test
    fun aGuestRootfsConfigYamlIsNeverReadAsADeclaration() {
        val id = "guest-config-ws"
        val rootfs = fileManager.getRootfsPath(id)
        rootfs.mkdirs()
        File(rootfs, "config.yaml").writeText(
            """
            linexa:
              schema_version: 1
              distro:
                id: debian
                name: Debian
                version: 13
              architecture: arm64
              health_check:
                command: must-not-run
            """.trimIndent()
        )

        val declaration = resolver.resolve(metadata(id))

        assertFalse(
            "rootfs/config.yaml is an ordinary guest file after installation",
            declaration is RootFsDeclaration.Declared
        )
        assertEquals(RootFsDeclaration.None, declaration)
    }

    @Test
    fun aSymlinkedCandidateIsInvalidNotFollowed() {
        val id = "symlink-ws"
        val rootfs = fileManager.getRootfsPath(id)
        rootfs.mkdirs()
        val target = File(tmp.root, "outside.yaml").apply { writeText(yaml("echo unsafe")) }
        val link = File(rootfs, ".linexa.yaml").toPath()
        java.nio.file.Files.createSymbolicLink(link, target.toPath())

        val declaration = resolver.resolve(metadata(id))

        assertTrue(declaration is RootFsDeclaration.Invalid)
        assertEquals(
            RootFsDeclarationSource.ROOTFS_DOT_LINEXA,
            (declaration as RootFsDeclaration.Invalid).source
        )
    }
}
