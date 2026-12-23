package com.fem.linexa.domain.launcher

import com.fem.linexa.service.commands.QuickActionKind
import com.fem.linexa.service.commands.QuickAppKind
import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.commands.QuickCommandNode
import com.fem.linexa.service.commands.QuickNodeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherAppTest {

    private fun action(id: String, kind: QuickActionKind?, command: String) = QuickCommandNode(
        id = id, name = id, type = QuickNodeType.ACTION,
        command = command, actionKind = kind
    )

    private fun app(id: String, children: List<QuickCommandNode>) = QuickCommandNode(
        id = id, name = id, type = QuickNodeType.APPLICATION, children = children
    )

    @Test
    fun `only application nodes become apps`() {
        val tree = listOf(
            QuickCommandNode("cat", "Cat", QuickNodeType.CATEGORY, children = listOf(
                app("a", listOf(action("a-install", QuickActionKind.INSTALL, "apt-get install -y a"))),
                action("bare", null, "ls")
            ))
        )
        val apps = LauncherApps.fromCatalog(tree)
        assertEquals(listOf("builtin:a"), apps.map { it.id })
    }

    @Test
    fun `category attribution walks the parent chain`() {
        val tree = listOf(
            QuickCommandNode("dev", "Dev", QuickNodeType.CATEGORY, children = listOf(
                QuickCommandNode("langs", "Langs", QuickNodeType.GROUP, children = listOf(
                    app("python3", listOf(action("python3-install", QuickActionKind.INSTALL, "apt-get install -y python3 python3-pip")))
                )),
                app("git", listOf(action("git-install", QuickActionKind.INSTALL, "apt-get install -y git")))
            ))
        )
        val apps = LauncherApps.fromCatalog(tree)
        assertEquals("Langs", apps[0].category)
        assertEquals("Dev", apps[1].category)
        // the stable key follows the same winner — the group inside a
        // category is the more specific label, so its id is the translation key.
        assertEquals("langs", apps[0].categoryId)
        assertEquals("dev", apps[1].categoryId)
    }

    @Test
    fun `install command packages are extracted not invented`() {
        val app = LauncherApps.fromCatalog(listOf(
            app("p", listOf(action("p-install", QuickActionKind.INSTALL,
                "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y python3 python3-pip python3-venv")))
        )).single()
        assertEquals(listOf("python3", "python3-pip", "python3-venv"), app.verificationPackages)
    }

    @Test
    fun `wget deb installs yield no package names`() {
        val app = LauncherApps.fromCatalog(listOf(
            app("v", listOf(action("v-install", QuickActionKind.INSTALL,
                "wget -O /tmp/v.deb https://example.com/v.deb && apt-get install -y /tmp/v.deb")))
        )).single()
        assertTrue(app.verificationPackages.isEmpty())
    }

    @Test
    fun `launch action supplies launch command and executables`() {
        val app = LauncherApps.fromCatalog(listOf(
            app("htop", listOf(
                action("htop-launch", QuickActionKind.LAUNCH, "htop"),
                action("htop-install", QuickActionKind.INSTALL, "apt-get install -y htop")
            ))
        )).single()
        assertEquals("htop", app.launchCommand)
        assertEquals(listOf("htop"), app.verificationExecutables)
    }

    @Test
    fun `no launch action leaves null launch`() {
        val app = LauncherApps.fromCatalog(listOf(
            app("x", listOf(action("x-install", QuickActionKind.INSTALL, "apt-get install -y x")))
        )).single()
        assertNull(app.launchCommand)
        assertTrue(app.verificationExecutables.isEmpty())
    }

    @Test
    fun `command -v prefix executables skip the flag`() {
        assertEquals(listOf("fastfetch"), InstallCommandParser.executablesOf("command -v fastfetch && fastfetch || cat /etc/os-release"))
        assertEquals(listOf("python3"), InstallCommandParser.executablesOf("python3"))
    }

    @Test
    fun `multi-manager package mining across segments`() {
        val pkgs = InstallCommandParser.packagesOf(
            "apt-get update && apt-get install -y curl wget && pacman -S vim btop"
        )
        assertTrue(pkgs.containsAll(listOf("curl", "wget", "vim", "btop")))
    }

    @Test
    fun `remove commands are not mined for verification`() {
        val pkgs = InstallCommandParser.packagesOf("apt-get autoremove --purge -y python3")
        assertTrue(pkgs.isEmpty())
    }

    @Test
    fun `option values are skipped so the package after them is mined`() {
        // EX-2026-12-14-1: jammy's Firefox command puts the PPA release between
        // -t and the package. The release is not a package name, and treating
        // it as one ended the scan before firefox-esr was seen.
        assertEquals(
            listOf("firefox-esr"),
            InstallCommandParser.packagesOf(
                "apt-get install -y -t 'o=LP-PPA-mozillateam' firefox-esr"
            )
        )
        // -o takes a value; the value starts with a dash and is not a package.
        assertEquals(
            listOf("curl"),
            InstallCommandParser.packagesOf(
                "apt-get install -y -o Dpkg::Options::=--force-confnew curl"
            )
        )
        // --opt=value needs no separate skip; the flag itself is skipped.
        assertEquals(
            listOf("vim"),
            InstallCommandParser.packagesOf(
                "apt-get install -y --target-release=jammy-backports vim"
            )
        )
        assertEquals(
            listOf("git"),
            InstallCommandParser.packagesOf("apt-get install -y -c /tmp/apt.conf git")
        )
    }

    @Test
    fun `jammy firefox verifies only the app package not its prerequisite`() {
        val command =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y " +
                "software-properties-common && add-apt-repository -y ppa:mozillateam/ppa && " +
                "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y " +
                "-t 'o=LP-PPA-mozillateam' firefox-esr"

        assertEquals(
            listOf("firefox-esr"),
            InstallCommandParser.verificationPackagesOf(command)
        )
        assertEquals(
            "the install-time view still includes the prerequisite",
            listOf("software-properties-common", "firefox-esr"),
            InstallCommandParser.packagesOf(command)
        )
    }

    @Test
    fun `launcher verification packages come from the last install segment`() {
        val command =
            "apt-get install -y software-properties-common && " +
                "apt-get install -y -t 'o=LP-PPA-mozillateam' firefox-esr"
        val app = LauncherApps.fromCatalog(listOf(
            app("firefox-esr", listOf(
                action("firefox-esr-install", QuickActionKind.INSTALL, command)
            ))
        )).single()

        assertEquals(listOf("firefox-esr"), app.verificationPackages)
    }

    @Test
    fun `catalog prerequisites are carried verbatim and default empty`() {
        val withPrerequisites = QuickCommandNode(
            id = "claude",
            name = "Claude",
            type = QuickNodeType.APPLICATION,
            children = listOf(
                action("claude-install", QuickActionKind.INSTALL, "npm install -g @anthropic-ai/claude-code")
            ),
            prerequisites = listOf("nodejs>=18", "npm")
        )
        assertEquals(
            listOf("nodejs>=18", "npm"),
            LauncherApps.fromCatalog(listOf(withPrerequisites)).single().prerequisites
        )

        val without = app(
            "plain",
            listOf(action("plain-install", QuickActionKind.INSTALL, "apt-get install -y plain"))
        )
        assertTrue(LauncherApps.fromCatalog(listOf(without)).single().prerequisites.isEmpty())
    }

    @Test
    fun `update action supplies the update command and defaults to null`() {
        val withUpdate = LauncherApps.fromCatalog(listOf(
            app("claude", listOf(
                action("claude-launch", QuickActionKind.LAUNCH, "claude"),
                action("claude-install", QuickActionKind.INSTALL, "npm install -g @anthropic-ai/claude-code"),
                action("claude-update", QuickActionKind.UPDATE, "npm install -g @anthropic-ai/claude-code@latest"),
                action("claude-remove", QuickActionKind.REMOVE, "npm uninstall -g @anthropic-ai/claude-code")
            ))
        )).single()
        assertEquals(
            "npm install -g @anthropic-ai/claude-code@latest",
            withUpdate.updateCommand
        )

        val without = LauncherApps.fromCatalog(listOf(
            app("plain", listOf(action("plain-install", QuickActionKind.INSTALL, "apt-get install -y plain")))
        )).single()
        assertNull("an app without an update action must not invent one", without.updateCommand)
    }

    @Test
    fun `update commands are not mined for verification packages`() {
        // The update command in the fixture installs the same npm package; a
        // mistaken fallback to it must not change the verification packages.
        val pkgs = InstallCommandParser.packagesOf("npm install -g @anthropic-ai/claude-code@latest")
        assertTrue("npm is not a package-manager install the parser knows", pkgs.isEmpty())
    }

    @Test
    fun `catalog metadata is carried verbatim and v1 entries stay null`() {
        val meta = QuickCommandMeta(
            kind = QuickAppKind.CLI,
            publisher = "Anthropic",
            sizeEstimateMb = 12.5,
            requires = listOf(QuickAppRequirement.NETWORK)
        )
        val withMeta = QuickCommandNode(
            id = "claude",
            name = "Claude",
            type = QuickNodeType.APPLICATION,
            children = listOf(
                action("claude-install", QuickActionKind.INSTALL, "apt-get install -y claude")
            ),
            meta = meta
        )
        assertEquals(meta, LauncherApps.fromCatalog(listOf(withMeta)).single().meta)

        val v1 = app(
            "plain",
            listOf(action("plain-install", QuickActionKind.INSTALL, "apt-get install -y plain"))
        )
        assertNull(LauncherApps.fromCatalog(listOf(v1)).single().meta)
    }
}
