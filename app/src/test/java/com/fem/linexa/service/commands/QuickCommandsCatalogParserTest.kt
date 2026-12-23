package com.fem.linexa.service.commands

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Quick Commands catalog parser: shape + semantic rules, and — most
 * importantly — the SHIPPED catalog itself, which must parse with zero issues
 * (a bundled file that fails here is a build defect, not a runtime fallback:
 * same philosophy as the bundled rootfs profiles' tests).
 */
class QuickCommandsCatalogParserTest {

    private fun parse(yaml: String): QuickCommandsCatalogParser.Result =
        QuickCommandsCatalogParser.parse(yaml.trimIndent().toByteArray())

    private fun parsed(yaml: String): QuickCommandsCatalog =
        (parse(yaml) as QuickCommandsCatalogParser.Result.Parsed).catalog

    private fun parsedWithIssues(yaml: String): Pair<QuickCommandsCatalog, List<String>> {
        val result = parse(yaml) as QuickCommandsCatalogParser.Result.Parsed
        return result.catalog to result.issues
    }

    /**
     * All applications in the `debian` default branch. A rejected application
     * leaves its parent category empty, and the parser then drops the category
     * too, so this is empty when no application survived.
     */
    private fun debianApps(catalog: QuickCommandsCatalog): List<QuickCommandNode> =
        catalog.distributions.getValue("debian").default.categories
            .flatMap { it.children }
            .filter { it.type == QuickNodeType.APPLICATION }

    /**
     * Builds a schema-v2 catalog whose `ai` category contains [apps]. Each app
     * block is written at its natural indentation; this helper indents it
     * under `children:`.
     */
    private fun v2Catalog(vararg apps: String): String {
        val header = """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                debian:
                  default:
                    categories:
                      - id: ai
                        type: category
                        name: AI
                        children:
        """.trimIndent()
        val body = apps.joinToString("\n") { app ->
            app.trimIndent().lines().joinToString("\n") { "              $it" }
        }
        return header + "\n" + body
    }

    // ── the shipped file ────────────────────────────────────────────────

    @Test
    fun theShippedCatalogParsesWithZeroIssues() {
        val file = File("src/main/assets/commands/quick_commands.yaml")
        assertTrue("the shipped catalog must exist at $file", file.isFile)
        val result = QuickCommandsCatalogParser.parse(file.readBytes())
        val parsed = result as? QuickCommandsCatalogParser.Result.Parsed
        assertNotNull("shipped catalog must parse: $result", parsed)
        assertEquals("the shipped file must be issue-free", emptyList<String>(), parsed!!.issues)
        // Every distribution the product supports is present, plus common.
        for (key in listOf("common", "ubuntu", "debian", "fedora", "arch", "alpine")) {
            assertTrue("branch '$key' must exist", parsed.catalog.distributions.containsKey(key))
        }
        // Every branch's default categories parse into a usable tree.
        for (distro in parsed.catalog.distributions.values) {
            assertTrue("branch ${distro.key} must have categories", distro.default.categories.isNotEmpty())
        }
    }

    @Test
    fun theShippedCatalogCarriesItsVersionRules() {
        val catalog = parsed(File("src/main/assets/commands/quick_commands.yaml").readText())
        // debian@13 patches system-info; ubuntu@24.04 patches python3.
        assertTrue(catalog.distributions.getValue("debian").versions.containsKey("13"))
        assertTrue(catalog.distributions.getValue("ubuntu").versions.containsKey("24.04"))
    }

    // ── structural failures: the whole load fails ───────────────────────

    @Test
    fun notYamlFailsTheWholeLoad() {
        assertTrue(parse("this is: [not\n\ta mapping") is QuickCommandsCatalogParser.Result.Invalid)
    }

    @Test
    fun aMissingRootKeyFailsTheWholeLoad() {
        assertTrue(parse("something_else: {}") is QuickCommandsCatalogParser.Result.Invalid)
    }

    @Test
    fun anUnsupportedSchemaVersionFailsTheWholeLoad() {
        val result = parse(
            """
            linexa_quick_commands:
              schema_version: 99
              distributions:
                common:
                  default:
                    categories: []
            """
        )
        assertTrue(result is QuickCommandsCatalogParser.Result.Invalid)
    }

    @Test
    fun anUnknownDistributionOrNodeKeyIsRejectedAndDropped() {
        val (catalog, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: a
                        type: action
                        name: A
                        command: a
                        bogus_key: 1
                obsoleteos:
                  default:
                    categories:
                      - id: b
                        type: action
                        name: B
                        command: b
            """
        )
        assertTrue("unsupported distribution key detected", issues.any { it.contains("obsoleteos") })
        assertTrue("unknown key detected", issues.any { it.contains("bogus_key") })
        // The unsupported distribution is DROPPED — never resolvable.
        assertNull(catalog.distributions["obsoleteos"])
        // The known branch survives (its node was skipped, its issue recorded).
        assertTrue(catalog.distributions.containsKey("ubuntu"))
    }

    // ── per-node rejections: deterministic skips ────────────────────────

    @Test
    fun aBadNodeIsSkippedWhileItsSiblingsSurvive() {
        val (catalog, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: good
                        type: action
                        name: Good
                        command: good
                      - type: action
                        name: No Id
                        command: x
                      - id: no-name
                        type: action
                        command: x
                      - id: no-type
                        name: No Type
                        command: x
                      - id: bad-type
                        name: Bad Type
                        type: script
                        command: x
                      - id: empty-command
                        name: Empty
                        type: action
                        command: "   "
                      - id: no-command
                        name: No Command
                        type: action
                      - id: also-good
                        type: action
                        name: Also Good
                        command: also-good
            """
        )
        assertEquals(6, issues.size)
        val system = catalog.distributions.getValue("debian").default.categories
        assertEquals(listOf("Good", "Also Good"), system.map { it.name })
    }

    @Test
    fun duplicateIdsAreDetectedAcrossTheWholeBranchTree() {
        val (catalog, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: system
                        type: category
                        name: System
                        children:
                          - id: dup
                            type: action
                            name: First
                            command: first
                      - id: software
                        type: category
                        name: Software
                        children:
                          - id: dup
                            type: action
                            name: Second
                            command: second
                          - id: ok
                            type: action
                            name: OK
                            command: ok
            """
        )
        assertTrue(issues.any { it.contains("duplicate id 'dup'") })
        val names = catalog.distributions.getValue("debian").default.categories
            .flatMap { it.children }.map { it.name }
        // First wins; the second occurrence is skipped, its sibling survives.
        assertEquals(listOf("First", "OK"), names)
    }

    @Test
    fun anActionWithChildrenIsRejected() {
        val (_, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: sneaky
                        type: action
                        name: Sneaky
                        command: run
                        children:
                          - id: child
                            type: action
                            name: Child
                            command: child
            """
        )
        assertTrue(issues.any { it.contains("must not declare 'children'") })
    }

    @Test
    fun aNavigationalNodeWithACommandOrActionIsRejected() {
        val (_, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: exec-category
                        type: category
                        name: Exec
                        command: run
                        children:
                          - id: ok
                            type: action
                            name: OK
                            command: ok
                      - id: tagged-group
                        type: group
                        name: Tagged
                        action: install
                        children:
                          - id: ok2
                            type: action
                            name: OK2
                            command: ok2
            """
        )
        assertTrue(issues.any { it.contains("a category must not declare 'command'") })
        assertTrue(issues.any { it.contains("a group must not declare 'action'") })
    }

    @Test
    fun anApplicationRequiresChildrenAndAPatchNeedsAnEffect() {
        val (_, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: empty-app
                        type: application
                        name: Empty
                      - id: ok
                        type: action
                        name: OK
                        command: ok
                  versions:
                    "13":
                      patches:
                        - id: no-op-patch
            """
        )
        assertTrue(issues.any { it.contains("a application needs 'children'") })
        assertTrue(issues.any { it.contains("patch changes nothing") })
    }

    @Test
    fun aMalformedVersionSelectorIsSkipped() {
        val (catalog, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: ok
                        type: action
                        name: OK
                        command: ok
                  versions:
                    "has space!":
                      categories: []
                    "13":
                      patches:
                        - id: ok
                          description: patched
            """
        )
        assertTrue(issues.any { it.contains("malformed version selector") })
        assertNotNull(catalog.distributions.getValue("debian").versions["13"])
    }

    @Test
    fun anActionTagMustBeFromTheClosedVocabulary() {
        val (_, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: bad-tag
                        type: action
                        name: Bad
                        action: uninstall-everything
                        command: x
            """
        )
        assertTrue(issues.any { it.contains("unknown 'action' tag") })
    }

    @Test
    fun aControlCharacterInACommandIsRejected() {
        val (_, issues) = parsedWithIssues(
            "linexa_quick_commands:\n" +
                "  schema_version: 1\n" +
                "  distributions:\n" +
                "    debian:\n" +
                "      default:\n" +
                "        categories:\n" +
                "          - id: sneaky\n" +
                "            type: action\n" +
                "            name: Sneaky\n" +
                "            command: \"echo hi\\u0003rm -rf /\"\n"
        )
        assertTrue(issues.any { it.contains("control characters") })
    }

    // ── the happy path keeps order and every field ──────────────────────

    @Test
    fun aWellFormedTreeParsesWithItsStructureAndOrderIntact() {
        val catalog = parsed(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: system
                        type: category
                        name: System
                        description: Package operations.
                        children:
                          - id: update
                            type: action
                            name: Check for updates and upgrade
                            action: update
                            icon: refresh
                            command: apt-get update && apt-get upgrade -y
                      - id: software
                        type: category
                        name: Software Management
                        children:
                          - id: chromium-browser
                            type: application
                            name: Chromium Browser
                            children:
                              - id: chromium-install
                                type: action
                                name: Install
                                action: install
                                command: apt-get install -y chromium
                              - id: chromium-remove
                                type: action
                                name: Uninstall
                                action: remove
                                command: apt-get autoremove --purge -y chromium
                      - id: jetbrains
                        type: group
                        name: JetBrains IDEs
                        children:
                          - id: pycharm
                            type: application
                            name: PyCharm
                            children:
                              - id: pycharm-install
                                type: action
                                name: Install
                                action: install
                                command: install-pycharm
            """
        )
        val categories = catalog.distributions.getValue("debian").default.categories
        assertEquals(listOf("System", "Software Management", "JetBrains IDEs"), categories.map { it.name })
        assertEquals(QuickNodeType.CATEGORY, categories[0].type)
        val chromium = categories[1].children.single()
        assertEquals(QuickNodeType.APPLICATION, chromium.type)
        assertEquals(listOf("Install", "Uninstall"), chromium.children.map { it.name })
        assertEquals(
            QuickActionKind.INSTALL,
            chromium.children.first { it.name == "Install" }.actionKind
        )
        // The explicit type is what lets the UI map without guessing — the
        // application is NOT executable and its children ARE.
        assertNull(chromium.command)
        assertTrue(chromium.children.all { !it.command.isNullOrBlank() })
    }

    // v1 golden tree + v2 model/parser ─────────────────────────

    @Test
    fun `the shipped catalog is v2 variants with only custom apps keeping children`() {
        val catalog = parsed(File("src/main/assets/commands/quick_commands.yaml").readText())
        assertEquals(2, catalog.schemaVersion)

        val variantApps = mutableListOf<String>()
        val childApps = mutableListOf<String>()

        fun walk(nodes: List<QuickCommandNode>, family: String?) {
            for (node in nodes) {
                if (node.type == QuickNodeType.APPLICATION) {
                    assertTrue(
                        "${node.id} must carry variants or children",
                        node.variants.isNotEmpty() || node.children.isNotEmpty()
                    )
                    assertFalse(
                        "${node.id} must not mix variants with explicit children",
                        node.variants.isNotEmpty() && node.children.isNotEmpty()
                    )
                    if (node.variants.isNotEmpty()) {
                        // Variants are keyed by FAMILY, and the app may only
                        // carry the family of the branch that declares it —
                        // never another manager's command (ADR-31).
                        assertEquals(
                            "${node.id} must declare exactly its branch family",
                            setOf(family),
                            node.variants.keys
                        )
                        node.variants.values.forEach { variant ->
                            assertFalse("${node.id} has an empty variant", variant.isEmpty())
                        }
                        variantApps += node.id
                    } else {
                        childApps += node.id
                    }
                }
                walk(node.children, family)
            }
        }

        catalog.distributions.forEach { (key, distribution) ->
            val family = QuickPackageManagerFamily.of(key)
            walk(distribution.default.categories, family)
            distribution.versions.values.forEach { rule -> walk(rule.categories, family) }
        }

        //  adds the verified CLI parity set (core-tools, htop, vim,
        // btop) to the Ubuntu and Alpine branches: +8 occurrences, all with
        // variants. Anything beyond that must be a deliberate catalog edit.
        assertEquals("the catalog must still define every app occurrence", 115, variantApps.size + childApps.size)
        assertEquals("standard apps must migrate to variants", 108, variantApps.size)
        assertEquals(
            "only the custom action sets keep explicit children",
            listOf(
                "chromium-browser", "chromium-browser", "chromium-browser", "chromium-browser",
                "visual-studio-code", "visual-studio-code",
                "wine"
            ),
            childApps.sorted()
        )
        // Claude Code is the first (and currently only) app that
        // declares prerequisites. was the first to claim `meta` (VS
        // Code's architecture); adds Claude Code's agent tag and
        // requirements to `meta` without an arch claim. Only nodes that DO
        // claim an architecture must claim arm64-v8a, and data_paths remain
        // unclaimed: a new claim must be a deliberate catalog decision, not
        // an unnoticed edit.
        val prerequisiteApps = mutableListOf<String>()
        val metaApps = mutableListOf<String>()
        val archApps = mutableListOf<String>()
        fun claims(nodes: List<QuickCommandNode>) {
            for (node in nodes) {
                if (node.meta != null) {
                    metaApps += node.id
                    if (!node.meta?.arch.isNullOrEmpty()) {
                        archApps += node.id
                        assertEquals(
                            "${node.id} declares the only supported arm64-v8a target",
                            listOf("aarch64"),
                            node.meta?.arch
                        )
                    }
                }
                if (node.prerequisites.isNotEmpty()) prerequisiteApps += node.id
                assertTrue("${node.id} must not carry data_paths yet", node.dataPaths.isEmpty())
                claims(node.children)
            }
        }
        catalog.distributions.values.forEach { claims(it.default.categories) }
        assertEquals(listOf("claude-code"), prerequisiteApps)
        assertEquals(
            listOf("visual-studio-code", "claude-code", "visual-studio-code"),
            metaApps
        )
        assertEquals(listOf("visual-studio-code", "visual-studio-code"), archApps)

        fun findApp(nodes: List<QuickCommandNode>, id: String): QuickCommandNode? =
            nodes.firstNotNullOfOrNull { node ->
                if (node.id == id && node.type == QuickNodeType.APPLICATION) node
                else findApp(node.children, id)
            }
        val claude = findApp(catalog.distributions.getValue("debian").default.categories, "claude-code")
        assertNotNull("the shipped catalog must still contain Claude Code", claude)
        assertEquals(listOf("nodejs>=18", "npm"), claude!!.prerequisites)
        // the install command must not also install its own
        // prerequisites through an ambiguous `&&` package-manager step.
        val install = claude.variants.getValue("apt").install
        assertNotNull("the apt variant must declare an install command", install)
        assertFalse("Claude Code must not install nodejs/npm itself", install!!.contains("nodejs"))
        assertFalse("Claude Code must not install nodejs/npm itself", install.contains("apt-get install"))
        assertEquals("npm install -g @anthropic-ai/claude-code", install)
    }

    @Test
    fun `p408 shipped apps have single action kinds and VS Code declares arm64`() {
        val catalog = parsed(File("src/main/assets/commands/quick_commands.yaml").readText())

        fun apps(nodes: List<QuickCommandNode>): List<QuickCommandNode> =
            nodes.flatMap { node ->
                (if (node.type == QuickNodeType.APPLICATION) listOf(node) else emptyList()) +
                    apps(node.children)
            }

        catalog.distributions.forEach { (distro, distribution) ->
            for (app in apps(distribution.default.categories)) {
                val kinds = app.children.mapNotNull { it.actionKind }
                assertEquals(
                    "$distro/${app.id} may not repeat an action kind",
                    kinds.size,
                    kinds.toSet().size
                )
            }
        }

        val wine = apps(catalog.distributions.getValue("debian").default.categories)
            .single { it.id == "wine" }
        assertEquals(
            "P4-08 removes the ambiguous second remove action",
            listOf(QuickActionKind.INSTALL, QuickActionKind.REMOVE),
            wine.children.mapNotNull { it.actionKind }
        )
        assertNull(wine.children.firstOrNull { it.id == "wine-wipe-data" })

        for (distro in listOf("debian", "ubuntu")) {
            val vscode = apps(catalog.distributions.getValue(distro).default.categories)
                .single { it.id == "visual-studio-code" }
            assertEquals(
                "$distro VS Code must declare its architecture in meta, not only the URL",
                listOf("aarch64"),
                vscode.meta?.arch
            )
        }
    }

    @Test
    fun `v1 golden fixture yields the exact legacy tree and no v2 fields`() {
        val catalog = parsed(File("src/test/resources/commands/v1-golden.yaml").readText())
        assertEquals(1, catalog.schemaVersion)
        assertEquals(setOf("debian"), catalog.distributions.keys)

        val debian = catalog.distributions.getValue("debian")
        val default = debian.default.categories
        assertEquals(listOf("system", "apps"), default.map { it.id })
        assertEquals(listOf(QuickNodeType.CATEGORY, QuickNodeType.GROUP), default.map { it.type })
        assertEquals(listOf("System", "Applications"), default.map { it.name })
        assertEquals("Package database operations.", default[0].description)

        val update = default[0].children.single()
        assertEquals("update", update.id)
        assertEquals(QuickNodeType.ACTION, update.type)
        assertEquals("Check for updates", update.name)
        assertEquals("Updates the package index.", update.description)
        assertEquals(QuickActionKind.UPDATE, update.actionKind)
        assertEquals("refresh", update.icon)
        assertEquals("apt-get update", update.command)
        assertFalse(update.asRoot)
        assertNull(update.meta)
        assertEquals(emptyList<String>(), update.prerequisites)
        assertEquals(emptyList<String>(), update.dataPaths)
        assertEquals(emptyMap<String, QuickCommandVariant>(), update.variants)

        val demo = default[1].children.single()
        assertEquals("demo", demo.id)
        assertEquals(QuickNodeType.APPLICATION, demo.type)
        assertEquals("Demo App", demo.name)
        assertEquals("A demo application.", demo.description)
        assertEquals("terminal", demo.icon)
        assertNull(demo.command)
        assertNull(demo.meta)
        assertEquals(emptyList<String>(), demo.prerequisites)
        assertEquals(emptyList<String>(), demo.dataPaths)
        assertEquals(emptyMap<String, QuickCommandVariant>(), demo.variants)

        val (install, remove) = demo.children
        assertEquals(listOf("demo-install", "demo-remove"), demo.children.map { it.id })
        assertEquals(listOf("Install", "Uninstall"), demo.children.map { it.name })
        assertEquals(
            listOf(QuickActionKind.INSTALL, QuickActionKind.REMOVE),
            demo.children.map { it.actionKind }
        )
        assertEquals("apt-get install -y demo", install.command)
        assertFalse(install.asRoot)
        assertEquals("apt-get remove -y demo", remove.command)
        assertTrue(remove.asRoot)

        val rule = debian.versions.getValue("13")
        assertEquals("13", rule.selector)
        assertEquals(
            QuickCommandPatch(
                id = "update",
                description = "Updates the package index (Debian 13)."
            ),
            rule.patches.single()
        )
        val extra = rule.categories.single()
        assertEquals("extra", extra.id)
        assertEquals(QuickNodeType.ACTION, extra.type)
        assertEquals("Extra", extra.name)
        assertEquals("echo extra", extra.command)
    }

    @Test
    fun `v2 fixture parses metadata prerequisites variants-only and mixed applications`() {
        val (catalog, issues) = parsedWithIssues(
            File("src/test/resources/commands/v2-full.yaml").readText()
        )
        assertEquals("the v2 fixture must be issue-free", emptyList<String>(), issues)
        assertEquals(2, catalog.schemaVersion)

        val ai = catalog.distributions.getValue("debian").default.categories.single()
        assertEquals("ai", ai.id)
        assertEquals(QuickNodeType.CATEGORY, ai.type)

        val claude = ai.children[0]
        assertNotNull(claude.meta)
        val meta = claude.meta!!
        assertEquals(QuickAppKind.CLI, meta.kind)
        assertEquals("Anthropic", meta.publisher)
        assertEquals("https://example.com/claude", meta.homepage)
        assertEquals(listOf("ai-agent", "cli"), meta.categoryTags)
        assertEquals(
            listOf(QuickAppRequirement.NETWORK, QuickAppRequirement.ACCOUNT),
            meta.requires
        )
        assertEquals(listOf(QuickLibc.GLIBC), meta.libc)
        assertEquals(listOf("aarch64"), meta.arch)
        assertEquals(12.5, meta.sizeEstimateMb!!, 0.0)
        assertEquals("MIT", meta.license)
        assertEquals(listOf("bash", "nodejs>=18"), claude.prerequisites)
        assertEquals(listOf("~/.claude", "/opt/claude"), claude.dataPaths)
        assertTrue("a variants-only application has no children", claude.children.isEmpty())
        assertEquals(setOf("apt", "apk", "dnf", "pacman"), claude.variants.keys)
        assertEquals("apt-get install -y claude", claude.variants.getValue("apt").install)
        assertEquals("apt-get remove -y claude", claude.variants.getValue("apt").remove)
        assertEquals(
            "apt-get install -y --only-upgrade claude",
            claude.variants.getValue("apt").update
        )
        assertEquals("claude", claude.variants.getValue("apt").launch)
        assertEquals("apk add claude", claude.variants.getValue("apk").install)
        assertNull(claude.variants.getValue("apk").remove)
        assertEquals("dnf install -y claude", claude.variants.getValue("dnf").install)
        assertEquals("pacman -S --noconfirm claude", claude.variants.getValue("pacman").install)

        val editor = ai.children[1]
        assertEquals(listOf("editor-install"), editor.children.map { it.id })
        assertEquals("apt-get install -y editor", editor.children.single().command)
        assertEquals(QuickAppKind.GUI, editor.meta?.kind)
        assertEquals(listOf(QuickAppRequirement.DESKTOP), editor.meta?.requires)
        assertEquals("pacman -S --noconfirm editor", editor.variants.getValue("pacman").install)
    }

    @Test
    fun `v1 rejects v2 application keys instead of silently accepting them`() {
        val (catalog, issues) = parsedWithIssues(
            """
            linexa_quick_commands:
              schema_version: 1
              distributions:
                debian:
                  default:
                    categories:
                      - id: v2app
                        type: application
                        name: V2 App
                        meta:
                          kind: cli
                        children:
                          - id: v2app-install
                            type: action
                            name: Install
                            action: install
                            command: echo install
            """
        )
        assertTrue(issues.any { it.contains("unknown key 'meta'") })
        assertTrue(
            "the v1 node carrying a v2 key must be skipped",
            catalog.distributions.getValue("debian").default.categories.isEmpty()
        )
    }

    @Test
    fun `v2 unknown node key rejects only that node with a clear reason`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: bad
                  type: action
                  name: Bad
                  command: echo bad
                  bogus_key: 1
                """,
                """
                - id: ok
                  type: action
                  name: OK
                  command: echo ok
                """
            )
        )
        assertTrue(issues.any { it.contains("unknown key 'bogus_key'") })
        assertEquals(listOf("OK"), catalog.distributions.getValue("debian").default.categories
            .single().children.map { it.name })
    }

    @Test
    fun `v2 application-only keys on an action are rejected`() {
        val (_, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: tagged
                  type: action
                  name: Tagged
                  command: echo tagged
                  prerequisites: [bash]
                """
            )
        )
        assertTrue(issues.any { it.contains("an action must not declare 'prerequisites'") })
    }

    @Test
    fun `v2 unknown meta key rejects the application`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: bad-meta
                  type: application
                  name: Bad Meta
                  meta:
                    kind: cli
                    unknown_field: 1
                  children:
                    - id: bad-meta-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """
            )
        )
        assertTrue(issues.any { it.contains("unknown key 'unknown_field'") })
        assertTrue("the skipped application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `v2 unknown variant manager or command key rejects the application`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: bad-manager
                  type: application
                  name: Bad Manager
                  variants:
                    zypper:
                      install: zypper in app
                """,
                """
                - id: bad-command
                  type: application
                  name: Bad Command
                  variants:
                    apt:
                      upgrade: apt-get upgrade
                """
            )
        )
        assertTrue(issues.any { it.contains("unknown package manager") })
        assertTrue(issues.any { it.contains("unknown key 'upgrade'") })
        assertTrue("the skipped application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `v2 variants must override at least one command`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: no-effect
                  type: application
                  name: No Effect
                  variants:
                    apt: {}
                """
            )
        )
        assertTrue(issues.any { it.contains("variant overrides nothing") })
        assertTrue("the skipped application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `v2 an application may not declare the same action kind twice`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: ambiguous
                  type: application
                  name: Ambiguous
                  children:
                    - id: ambiguous-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                    - id: ambiguous-remove
                      type: action
                      name: Uninstall
                      action: remove
                      command: echo remove
                    - id: ambiguous-wipe
                      type: action
                      name: Wipe
                      action: remove
                      command: echo wipe
                """
            )
        )
        assertTrue(issues.any { it.contains("duplicate action kind(s) remove") })
        assertTrue("the ambiguous application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `v2 metadata vocabularies are closed and arch is arm64 only`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: bad-kind
                  type: application
                  name: Bad Kind
                  meta:
                    kind: agent
                  children:
                    - id: bad-kind-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """,
                """
                - id: bad-requires
                  type: application
                  name: Bad Requires
                  meta:
                    requires: [camera]
                  children:
                    - id: bad-requires-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """,
                """
                - id: bad-libc
                  type: application
                  name: Bad Libc
                  meta:
                    libc: [uclibc]
                  children:
                    - id: bad-libc-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """,
                """
                - id: bad-arch
                  type: application
                  name: Bad Arch
                  meta:
                    arch: [x86_64]
                  children:
                    - id: bad-arch-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """
            )
        )
        assertTrue(issues.any { it.contains("unknown value 'agent'") })
        assertTrue(issues.any { it.contains("unknown 'requires' value 'camera'") })
        assertTrue(issues.any { it.contains("unknown 'libc' value 'uclibc'") })
        assertTrue(issues.any { it.contains("unsupported architecture 'x86_64'") })
        assertTrue("the skipped application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `v2 size estimate accepts only a measured positive number`() {
        for (raw in listOf("0", "-3", ".nan")) {
            val (catalog, issues) = parsedWithIssues(
                v2Catalog(
                    """
                    - id: bad-size
                      type: application
                      name: Bad Size
                      meta:
                        size_estimate_mb: $raw
                      children:
                        - id: bad-size-install
                          type: action
                          name: Install
                          action: install
                          command: echo install
                    """
                )
            )
            assertTrue(
                "size '$raw' must be rejected",
                issues.any { it.contains("positive finite number") }
            )
            assertTrue(
                "the skipped application must not survive",
                debianApps(catalog).isEmpty()
            )
        }

        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: unmeasured
                  type: application
                  name: Unmeasured
                  meta:
                    size_estimate_mb: null
                  children:
                    - id: unmeasured-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """
            )
        )
        assertEquals(emptyList<String>(), issues)
        val app = catalog.distributions.getValue("debian").default.categories
            .single().children.single()
        assertNull("explicit null means not measured", app.meta?.sizeEstimateMb)
    }

    @Test
    fun `v2 data paths must be owned guest paths without traversal`() {
        for (path in listOf("relative/path", "/", "~/", "/opt/../etc", "~user/app")) {
            val (catalog, issues) = parsedWithIssues(
                v2Catalog(
                    """
                    - id: bad-path
                      type: application
                      name: Bad Path
                      data_paths: ["$path"]
                      children:
                        - id: bad-path-install
                          type: action
                          name: Install
                          action: install
                          command: echo install
                    """
                )
            )
            assertTrue(
                "path '$path' must be rejected",
                issues.any { it.contains("absolute or '~/' path") }
            )
            assertTrue(
                "the skipped application must not survive",
                debianApps(catalog).isEmpty()
            )
        }

        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: good-paths
                  type: application
                  name: Good Paths
                  data_paths: ["~/.config/app", "/var/lib/app"]
                  children:
                    - id: good-paths-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """
            )
        )
        assertEquals(emptyList<String>(), issues)
        val app = catalog.distributions.getValue("debian").default.categories
            .single().children.single()
        assertEquals(listOf("~/.config/app", "/var/lib/app"), app.dataPaths)
    }

    @Test
    fun `v2 prerequisites reject duplicates and control characters`() {
        val (catalog, issues) = parsedWithIssues(
            v2Catalog(
                """
                - id: duplicate
                  type: application
                  name: Duplicate
                  prerequisites: [bash, bash]
                  children:
                    - id: duplicate-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """,
                """
                - id: control
                  type: application
                  name: Control
                  prerequisites: ["bash\u0003"]
                  children:
                    - id: control-install
                      type: action
                      name: Install
                      action: install
                      command: echo install
                """
            )
        )
        assertTrue(issues.any { it.contains("duplicate 'prerequisites' entry") })
        assertTrue(issues.any { it.contains("control characters") })
        assertTrue("the skipped application must not survive", debianApps(catalog).isEmpty())
    }

    @Test
    fun `an unsupported schema version names the supported set 1 and 2`() {
        val result = parse(
            """
            linexa_quick_commands:
              schema_version: 3
              distributions:
                common:
                  default:
                    categories: []
            """
        )
        val invalid = result as? QuickCommandsCatalogParser.Result.Invalid
        assertNotNull("schema 3 must be rejected", invalid)
        assertTrue(invalid!!.reason.contains("1, 2"))
    }
}
