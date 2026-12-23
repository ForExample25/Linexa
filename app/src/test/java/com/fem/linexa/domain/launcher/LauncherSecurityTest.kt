package com.fem.linexa.domain.launcher

import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.commands.QuickCommandsCatalogLoader
import com.fem.linexa.service.commands.QuickCommandsResolver
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the pure facts behind the AI-agent warning.
 *
 * These tests pin the two things the UI must never get wrong: which apps are
 * agents (only the catalog `ai-agent` tag), and what the warning may claim
 * about `/mnt/shared`/clipboard/notifications (only a measured toggle; an
 * absent value is unknown, never "off"). The isolated-cwd helper is checked
 * against hostile app ids because its output is interpolated into a shell
 * command.
 */
class LauncherSecurityTest {

    private fun app(
        id: String = "builtin:claude-code",
        launchCommand: String? = "claude",
        meta: QuickCommandMeta? = null
    ) = LauncherApp(
        id = id,
        name = "Claude Code",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = launchCommand,
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false,
        meta = meta
    )

    private fun agentMeta(vararg tags: String) = QuickCommandMeta(categoryTags = tags.toList())

    @Test
    fun onlyTheCatalogTagMarksAnAppAsAnAgent() {
        assertTrue(LauncherSecurity.isAiAgent(app(meta = agentMeta("ai-agent"))))
        assertTrue(LauncherSecurity.isAiAgent(app(meta = agentMeta("cli", "AI-AGENT"))))
        assertTrue(LauncherSecurity.isAiAgent(app(meta = agentMeta(" ai-agent "))))

        assertFalse("no metadata means no claim", LauncherSecurity.isAiAgent(app()))
        assertFalse(LauncherSecurity.isAiAgent(app(meta = agentMeta("cli", "developer-tool"))))
        assertFalse(
            "a name that looks like an agent is not evidence",
            LauncherSecurity.isAiAgent(app(id = "builtin:my-agent", meta = null))
        )
    }

    @Test
    fun requiresSharedStorageComesFromTheCatalogNotTheId() {
        assertFalse(LauncherSecurity.requiresSharedStorage(app()))

        val requiring = app(
            meta = QuickCommandMeta(requires = listOf(QuickAppRequirement.STORAGE))
        )
        assertTrue(LauncherSecurity.requiresSharedStorage(requiring))

        val otherRequirements = app(
            meta = QuickCommandMeta(
                requires = listOf(QuickAppRequirement.NETWORK, QuickAppRequirement.ACCOUNT)
            )
        )
        assertFalse(LauncherSecurity.requiresSharedStorage(otherRequirements))
    }

    @Test
    fun theIsolatedWorkingDirectoryIsDerivedFromTheIdAndStaysShellSafe() {
        assertEquals(
            "~/projects/claude-code",
            LauncherSecurity.isolatedWorkingDirectory(app())
        )
        // The display name is never used, so a translated name cannot move the
        // folder between locales.
        assertEquals(
            "~/projects/opencode",
            LauncherSecurity.isolatedWorkingDirectory(
                app(id = "builtin:opencode").copy(name = "OpenCode — نسخهٔ فارسی")
            )
        )

        val hostile = LauncherSecurity.isolatedWorkingDirectory(
            app(id = "builtin:../../bin/rm -rf; $(whoami)")
        )
        assertTrue("no path traversal: $hostile", !hostile.contains(".."))
        // Exactly the two slashes of `~/projects/<slug>`; none can come from the id.
        assertTrue("no slash beyond the prefix: $hostile", hostile.count { it == '/' } == 2)
        assertFalse("no space: $hostile", hostile.contains(' '))
        assertFalse("no shell metacharacters: $hostile", hostile.contains('$'))
        assertFalse(hostile.contains(';'))
        assertTrue(
            "the slug is restricted to the catalog alphabet: $hostile",
            hostile.substringAfterLast('/').matches(Regex("[a-z0-9._-]+"))
        )
    }

    @Test
    fun anEmptyOrPunctuationOnlyIdStillGetsAUsableFolder() {
        assertEquals("~/projects/app", LauncherSecurity.isolatedWorkingDirectory(app(id = "builtin:")))
        assertEquals("~/projects/app", LauncherSecurity.isolatedWorkingDirectory(app(id = "builtin:...")))
        assertEquals("~/projects/app", LauncherSecurity.isolatedWorkingDirectory(app(id = "")))
    }

    @Test
    fun bridgeStatusesReportMeasuredValuesAndKeepUnknownNull() {
        val measured = LauncherSecurity.bridgeStatuses(
            AppEnvironment(
                sharedStorageEnabled = true,
                clipboardEnabled = false,
                notificationsEnabled = true
            )
        )
        assertEquals(
            listOf(
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.SHARED_STORAGE, true),
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.CLIPBOARD, false),
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.NOTIFICATIONS, true)
            ),
            measured
        )

        val unmeasured = LauncherSecurity.bridgeStatuses(AppEnvironment())
        assertEquals(
            listOf(
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.SHARED_STORAGE, null),
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.CLIPBOARD, null),
                LauncherSecurity.BridgeStatus(LauncherSecurity.Bridge.NOTIFICATIONS, null)
            ),
            unmeasured
        )
    }

    /**
     * End-to-end catalog proof: the shipped YAML marks Claude Code as an agent.
     * Without this, the UI tests would pass against a fabricated fixture while
     * the real app showed no warning.
     */
    @Test
    fun theShippedCatalogMarksClaudeCodeAsAnAgent() {
        val catalog = File("src/main/assets/commands/quick_commands.yaml")
        assertTrue("the catalog asset is missing: ${catalog.absolutePath}", catalog.isFile)

        val nodes = QuickCommandsResolver(
            QuickCommandsCatalogLoader { catalog.readBytes() }
        ).resolve("debian", null)
        val claude = LauncherApps.fromCatalog(nodes).single { it.id == "builtin:claude-code" }

        assertTrue("Claude Code must carry the ai-agent tag", LauncherSecurity.isAiAgent(claude))
        assertEquals(
            listOf("network", "account"),
            claude.meta?.requires?.map { it.yaml }
        )
        assertFalse("it does not declare a storage requirement", LauncherSecurity.requiresSharedStorage(claude))
    }
}
