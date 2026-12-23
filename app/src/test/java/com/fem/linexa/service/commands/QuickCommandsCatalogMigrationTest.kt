package com.fem.linexa.service.commands

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  golden migration: the v2 `variants` catalog must resolve to EXACTLY
 * the tree the v1 catalog resolved, for every distribution and version —
 * including order, ids, names, icons, action kinds, `as_root` and the
 * distribution-specific version patches.
 *
 * The comparison uses the real parser + loader + resolver on both files. The
 * v1 snapshot under `src/test/resources` is frozen; the shipped file under
 * `src/main/assets` is the migrated one.
 */
class QuickCommandsCatalogMigrationTest {

    private fun resolverFor(file: File) =
        QuickCommandsResolver(QuickCommandsCatalogLoader { file.readBytes() })

    private val v1 by lazy { resolverFor(File("src/test/resources/commands/v1-shipped-2026-12-06.yaml")) }
    private val v2 by lazy { resolverFor(File("src/main/assets/commands/quick_commands.yaml")) }

    /**
     * Every branch with the selectors that exercise default, exact-version,
     * prefix-version and non-matching persisted prose. The point is to cover
     * patch targets (`system-info`, `python3`, `python3-install`) as well.
     */
    private val versionsByDistro = linkedMapOf(
        "common" to listOf(null, "1.0"),
        "debian" to listOf(null, "13", "13.1", "12 (Bookworm)"),
        "ubuntu" to listOf(null, "24.04", "24.04.5", "24.04.1 LTS (Jammy)"),
        "fedora" to listOf(null, "40", "41.1"),
        "arch" to listOf(null, "rolling"),
        "alpine" to listOf(null, "3.20", "3.20.3")
    )

    @Test
    fun everyDistributionAndVersionResolvesIdentically() {
        for ((distro, versions) in versionsByDistro) {
            for (version in versions) {
                assertEquals(
                    "$distro@$version must resolve identically",
                    normalizeP408(v1.resolve(distro, version)),
                    normalizeP408(normalizeP406(normalizeP404(v2.resolve(distro, version)), distro))
                )
            }
        }
    }

    @Test
    fun unknownAndAliasedDistributionsResolveIdentically() {
        for (distro in listOf("windows95", "debian ", " Arch ", null)) {
            // `"debian "` normalizes to Debian, so this loop also covers a
            // real branch — apply the same documented normalization the
            // exhaustive test uses.
            assertEquals(
                "distro=$distro",
                normalizeP408(v1.resolve(distro, null)),
                normalizeP408(normalizeP406(normalizeP404(v2.resolve(distro, null)), distro))
            )
        }
        // The alias path maps Arch spellings to the same catalog key.
        assertEquals(
            v1.resolve(QuickDistroKeys.distroKey("Arch Linux ARM", null, null), null),
            v2.resolve(QuickDistroKeys.distroKey("Arch Linux ARM", null, null), null)
        )
    }

    @Test
    fun theMigratedTreeCarriesNoUnresolvedVariants() {
        for ((distro, versions) in versionsByDistro) {
            for (version in versions) {
                fun walk(nodes: List<QuickCommandNode>) {
                    for (node in nodes) {
                        assertTrue(
                            "${node.id} in $distro@$version still carries variants",
                            node.variants.isEmpty()
                        )
                        walk(node.children)
                    }
                }
                walk(v2.resolve(distro, version))
            }
        }
    }

    @Test
    fun migrationPreservesTheApplicationInventoryPerBranch() {
        fun appsOf(nodes: List<QuickCommandNode>): List<String> =
            nodes.flatMap { node ->
                if (node.type == QuickNodeType.APPLICATION) listOf(node.id) else appsOf(node.children)
            }

        for (distro in versionsByDistro.keys - "common") {
            assertEquals(
                "app inventory for $distro",
                appsOf(v1.resolve(distro, null)),
                appsOf(normalizeP406(v2.resolve(distro, null), distro))
            )
        }
        assertFalse("the shipped catalog must actually offer apps", appsOf(v2.resolve("debian", null)).isEmpty())
    }

    /**
     *  deliberately changes Claude Code: it declares its Node/npm
     * prerequisites and no longer installs them inside the app's `&&` chain.
     * / add one reviewed `meta` block to the same app
     * (`kind: cli`, `category_tags: [ai-agent]`, `requires: [network, account]`),
     * which the frozen v1 snapshot predates. The structural golden restores
     * exactly those documented differences before comparing; the explicit
     * tests below assert the new command, prerequisites and metadata instead
     * of hiding them.
     */
    private fun normalizeP404(nodes: List<QuickCommandNode>): List<QuickCommandNode> =
        nodes.map { node ->
            val children = normalizeP404(node.children)
            if (node.id == "claude-code") {
                node.copy(
                    prerequisites = emptyList(),
                    // v1 has no `meta:` block; / add this one.
                    meta = null,
                    children = children
                        //  added the reviewed npm update action; v1 had none.
                        .filterNot { it.actionKind == QuickActionKind.UPDATE }
                        .map { child ->
                            if (child.actionKind == QuickActionKind.INSTALL) {
                                child.copy(command = V1_CLAUDE_INSTALL)
                            } else {
                                child
                            }
                        }
                )
            } else {
                node.copy(children = children)
            }
        }

    @Test
    fun claudeCodeDeclaresItsPrerequisitesInsteadOfInstallingThemInTheAppCommand() {
        fun findApp(nodes: List<QuickCommandNode>): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == "claude-code" && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children)
            }

        val claude = findApp(v2.resolve("debian", null))
        assertEquals(listOf("nodejs>=18", "npm"), claude?.prerequisites)
        val install = claude?.children?.firstOrNull { it.actionKind == QuickActionKind.INSTALL }
        assertEquals(
            "npm install -g @anthropic-ai/claude-code",
            install?.command
        )
        assertFalse(
            "the app command must not install its own prerequisite packages",
            install?.command.orEmpty().contains("apt-get install")
        )
        // No other shipped app may silently grow a prerequisite claim.
        fun prerequisitesExceptClaude(nodes: List<QuickCommandNode>): List<String> =
            nodes.flatMap { node ->
                val own = if (node.id != "claude-code" && node.prerequisites.isNotEmpty()) listOf(node.id) else emptyList()
                own + prerequisitesExceptClaude(node.children)
            }
        assertTrue(prerequisitesExceptClaude(v2.resolve("debian", null)).isEmpty())
    }

    @Test
    fun claudeCodeCarriesTheReviewedAgentMetadataInV2() {
        fun findApp(nodes: List<QuickCommandNode>): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == "claude-code" && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children)
            }

        assertNull(
            "the frozen v1 snapshot predates the metadata block",
            findApp(v1.resolve("debian", null))?.meta
        )

        val meta = findApp(v2.resolve("debian", null))?.meta
        assertEquals(QuickAppKind.CLI, meta?.kind)
        assertEquals(listOf("ai-agent"), meta?.categoryTags)
        assertEquals(
            listOf(QuickAppRequirement.NETWORK, QuickAppRequirement.ACCOUNT),
            meta?.requires
        )
    }

    @Test
    fun claudeCodeGainsTheReviewedUpdateActionInV2() {
        fun findApp(nodes: List<QuickCommandNode>): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == "claude-code" && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children)
            }

        val v1Claude = findApp(v1.resolve("debian", null))
        assertTrue(
            "the frozen v1 snapshot has no update action",
            v1Claude?.children.orEmpty().none { it.actionKind == QuickActionKind.UPDATE }
        )

        val update = findApp(v2.resolve("debian", null))
            ?.children
            ?.firstOrNull { it.actionKind == QuickActionKind.UPDATE }
        assertEquals(
            "P4-05 adds exactly the reviewed npm update command",
            "npm install -g @anthropic-ai/claude-code@latest",
            update?.command
        )
    }

    /**
     *  deliberately adds the verified CLI parity set (core-tools, htop,
     * vim, btop) to the Ubuntu and Alpine branches. The v1 snapshot is frozen
     * and predates those apps, so this removes exactly the added applications
     * (not categories, not other distros) before the structural comparison.
     * [p406OnlyVerifiedCliToolsAreAdvertised] asserts the real additions.
     */
    private fun normalizeP406(nodes: List<QuickCommandNode>, distro: String?): List<QuickCommandNode> {
        if (distro != "ubuntu" && distro != "alpine") return nodes
        return nodes.mapNotNull { node ->
            if (node.type == QuickNodeType.CATEGORY && node.id == "shell-utilities") {
                null
            } else {
                val children = normalizeP406(node.children, distro)
                    .filterNot { it.type == QuickNodeType.APPLICATION && it.id in P406_APP_IDS }
                node.copy(children = children)
            }
        }
    }

    @Test
    fun p406OnlyVerifiedCliToolsAreAdvertised() {
        fun findApp(nodes: List<QuickCommandNode>, id: String): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == id && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children, id)
            }

        fun ids(nodes: List<QuickCommandNode>): List<String> =
            nodes.flatMap { node ->
                (if (node.type == QuickNodeType.APPLICATION) listOf(node.id) else emptyList()) +
                    ids(node.children)
            }

        // Every command below was executed on the real guest: Ubuntu 22.04.5
        // (apt 2.4.15) and Alpine 3.24.1 (apk-tools 3.0.6). No other Debian-only
        // tool is exposed: GUI apps stay Debian-only until their install is
        // verified, and claude-code belongs to the agent boundary.
        val expected = mapOf(
            "ubuntu" to mapOf(
                "core-tools" to
                    "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y " +
                    "curl wget git nano htop unzip zip less man-db bash-completion",
                "htop" to "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y htop",
                "vim" to "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y vim && vim --version | head -1",
                "btop" to "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y btop && btop --version"
            ),
            "alpine" to mapOf(
                "core-tools" to "apk add coreutils curl wget git nano htop unzip zip less mandoc bash-completion",
                "htop" to "apk add htop && htop --version",
                "vim" to "apk add vim && vim --version | head -1",
                "btop" to "apk add btop && btop --version"
            )
        )

        for ((distro, commands) in expected) {
            val tree = v2.resolve(distro, null)
            assertEquals(
                "$distro must expose exactly the verified CLI parity set",
                commands.keys.sorted(),
                ids(tree).filter { it in commands.keys }.distinct().sorted()
            )
            assertTrue(
                "$distro must group them under shell-utilities",
                tree.any { it.id == "shell-utilities" }
            )
            for ((id, command) in commands) {
                val app = findApp(tree, id)
                // Resolution replaces `variants` with synthesized actions:
                // the install command is the INSTALL child, not a variant map.
                val install = app?.children?.firstOrNull { it.actionKind == QuickActionKind.INSTALL }
                assertEquals("$distro/$id install command", command, install?.command)
            }
            val absent = when (distro) {
                "ubuntu" -> listOf("onlyoffice", "kdenlive", "pycharm", "chromium-browser", "wine", "claude-code")
                else -> listOf("onlyoffice", "kdenlive", "pycharm", "wine", "visual-studio-code", "claude-code")
            }
            for (id in absent) {
                assertNull("$distro must not advertise unverified $id", findApp(tree, id))
            }
        }
    }

    /**
     *  deliberately drops wine's second `remove` action (the old
     * "Wipe Wine data" entry, which made the launcher's "first child wins"
     * lookup ambiguous) and moves VS Code's arm64 assumption from the URL
     * alone into `meta.arch`. The v1 snapshot is frozen and predates both
     * decisions, so both sides are normalized for exactly those differences
     * before the structural comparison; the explicit test below asserts the
     * real result.
     */
    private fun normalizeP408(nodes: List<QuickCommandNode>): List<QuickCommandNode> =
        nodes.map { node ->
            val children = normalizeP408(node.children)
            when (node.id) {
                "wine" -> node.copy(children = children.filterNot { it.id == "wine-wipe-data" })
                "visual-studio-code" -> node.copy(children = children, meta = null)
                else -> node.copy(children = children)
            }
        }

    @Test
    fun p408RemovesWineDuplicateAndDeclaresVsCodeArch() {
        fun findApp(nodes: List<QuickCommandNode>, id: String): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == id && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children, id)
            }

        val v1Wine = findApp(v1.resolve("debian", null), "wine")
        assertEquals(
            "the frozen v1 snapshot has two remove actions",
            2,
            v1Wine?.children?.count { it.actionKind == QuickActionKind.REMOVE }
        )

        val wine = findApp(v2.resolve("debian", null), "wine")
        assertEquals(
            "P4-08 leaves exactly one remove action",
            1,
            wine?.children?.count { it.actionKind == QuickActionKind.REMOVE }
        )
        assertNull("the ambiguous wipe action must be gone", wine?.children?.firstOrNull { it.id == "wine-wipe-data" })

        for (distro in listOf("debian", "ubuntu")) {
            val app = findApp(v2.resolve(distro, null), "visual-studio-code")
            assertEquals(
                "$distro VS Code must declare arm64 in metadata",
                listOf("aarch64"),
                app?.meta?.arch
            )
            val install = app?.children?.firstOrNull { it.actionKind == QuickActionKind.INSTALL }
            assertTrue(
                "$distro still uses the vendor's arm64 .deb; URL pinning needs a real fetch",
                install?.command.orEmpty().contains("linux-arm64-deb")
            )
        }
    }

    private companion object {
        val P406_APP_IDS = setOf("core-tools", "htop", "vim", "btop")
        const val V1_CLAUDE_INSTALL =
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y nodejs npm " +
                "&& npm install -g @anthropic-ai/claude-code && claude --version"
    }
}
