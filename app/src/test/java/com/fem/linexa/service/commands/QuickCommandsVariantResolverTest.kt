package com.fem.linexa.service.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Schema-v2 `variants` resolution: distribution → package-manager
 * family → variant, then deterministic synthesis of ordinary ACTION children.
 *
 * These tests go through the real loader/parser by feeding raw v2 YAML, so a
 * parser rule and a resolver rule cannot silently disagree.
 */
class QuickCommandsVariantResolverTest {

    private fun resolver(yaml: String) =
        QuickCommandsResolver(QuickCommandsCatalogLoader { yaml.toByteArray() })

    // ── family mapping ─────────────────────────────────────────────────

    @Test
    fun everyShippedDistributionMapsToItsFamily() {
        assertEquals(QuickPackageManagerFamily.APT, QuickPackageManagerFamily.of("ubuntu"))
        assertEquals(QuickPackageManagerFamily.APT, QuickPackageManagerFamily.of("debian"))
        assertEquals(QuickPackageManagerFamily.APK, QuickPackageManagerFamily.of("alpine"))
        assertEquals(QuickPackageManagerFamily.DNF, QuickPackageManagerFamily.of("fedora"))
        assertEquals(QuickPackageManagerFamily.PACMAN, QuickPackageManagerFamily.of("arch"))
    }

    @Test
    fun familyMappingNormalizesCaseAndWhitespaceButNeverGuesses() {
        assertEquals(QuickPackageManagerFamily.APT, QuickPackageManagerFamily.of("  UBUNTU "))
        assertNull(QuickPackageManagerFamily.of("common"))
        assertNull(QuickPackageManagerFamily.of("archlinux"))
        assertNull(QuickPackageManagerFamily.of(null))
    }

    @Test
    fun parserVocabularyAndFamiliesAreTheSameSet() {
        assertEquals(QuickPackageManagerFamily.ALL, QuickCommandsCatalog.KNOWN_VARIANT_KEYS)
        // The analyzer's alias path maps Arch spellings onto the catalog key
        // first; the family mapper itself stays exact.
        assertEquals("arch", QuickDistroKeys.distroKey("Arch Linux ARM", null, null))
    }

    // ── synthesis ──────────────────────────────────────────────────────

    @Test
    fun variantsOnlyAppSynthesizesActionsInV1OrderWithV1Identity() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Development
                        children:
                          - id: python3
                            type: application
                            name: Python 3
                            variants:
                              apt:
                                launch: python3
                                install: apt-get install -y python3
                                remove: apt-get purge -y python3
            """.trimIndent()
        ).resolve("ubuntu", null)

        val app = resolved.first().children.single()
        assertEquals("python3", app.id)
        assertEquals(
            listOf("python3-launch", "python3-install", "python3-remove"),
            app.children.map { it.id }
        )
        assertEquals(
            listOf(QuickActionKind.LAUNCH, QuickActionKind.INSTALL, QuickActionKind.REMOVE),
            app.children.map { it.actionKind }
        )
        assertEquals(listOf("Launch", "Install", "Uninstall"), app.children.map { it.name })
        assertEquals("terminal", app.children[0].icon)
        assertNull(app.children[1].icon)
        assertEquals("python3", app.children[0].command)
        assertEquals("apt-get install -y python3", app.children[1].command)
        assertEquals("apt-get purge -y python3", app.children[2].command)
        assertTrue(app.children.all { it.type == QuickNodeType.ACTION })
        // Variants are an input to resolution, never part of the resolved tree.
        assertTrue(app.variants.isEmpty())
    }

    @Test
    fun updateVariantBecomesAnUpdateActionInTheSameOrder() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                fedora:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Development
                        children:
                          - id: nodejs
                            type: application
                            name: Node.js
                            variants:
                              dnf:
                                update: dnf upgrade -y nodejs
                                remove: dnf remove -y nodejs
                                install: dnf install -y nodejs
            """.trimIndent()
        ).resolve("fedora", null)

        val app = resolved.first().children.single()
        assertEquals(
            listOf("nodejs-install", "nodejs-update", "nodejs-remove"),
            app.children.map { it.id }
        )
        assertEquals("Update", app.children[1].name)
    }

    // ── family isolation ───────────────────────────────────────────────

    @Test
    fun eachDistributionUsesOnlyItsOwnFamilyVariant() {
        val yaml = """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - &tool
                            id: tool
                            type: application
                            name: Tool
                            variants:
                              apt: { install: apt-get install -y tool }
                              apk: { install: apk add tool }
                              dnf: { install: dnf install -y tool }
                              pacman: { install: pacman -S --noconfirm tool }
                debian:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - *tool
                fedora:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - *tool
                arch:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - *tool
                alpine:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - *tool
        """.trimIndent()
        val r = resolver(yaml)

        assertEquals("apt-get install -y tool", r.installOf("ubuntu"))
        assertEquals("apt-get install -y tool", r.installOf("debian"))
        assertEquals("dnf install -y tool", r.installOf("fedora"))
        assertEquals("pacman -S --noconfirm tool", r.installOf("arch"))
        assertEquals("apk add tool", r.installOf("alpine"))
    }

    @Test
    fun variantsOnlyAppWithoutTheWorkspaceFamilyIsOmittedNeverBorrowed() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - id: alacritty
                            type: application
                            name: Alacritty
                            variants:
                              apk: { install: apk add alacritty }
                          - id: kept
                            type: application
                            name: Kept
                            variants:
                              apt: { install: apt-get install -y kept }
            """.trimIndent()
        ).resolve("ubuntu", null)

        val ids = resolved.first().children.map { it.id }
        assertEquals(listOf("kept"), ids)
        // The apk command must not leak into an apt workspace.
        val commands = flatten(resolved)
        assertFalse(commands.any { it.contains("apk add alacritty") })
    }

    @Test
    fun aCategoryThatMaterializesToNothingIsDropped() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: empty
                        type: category
                        name: Empty
                        children:
                          - id: only-apk
                            type: application
                            name: Only APK
                            variants:
                              apk: { install: apk add only-apk }
                      - id: kept
                        type: category
                        name: Kept
                        children:
                          - id: tool
                            type: application
                            name: Tool
                            variants:
                              apt: { install: apt-get install -y tool }
            """.trimIndent()
        ).resolve("ubuntu", null)

        assertEquals(listOf("kept"), resolved.map { it.id })
    }

    @Test
    fun commonBranchKeepsExplicitChildrenAndOmitsVariantOnlyApps() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                common:
                  default:
                    categories:
                      - id: portable
                        type: category
                        name: Portable
                        children:
                          - id: with-children
                            type: application
                            name: With Children
                            children:
                              - id: with-children-install
                                type: action
                                name: Install
                                action: install
                                command: echo install
                          - id: variants-only
                            type: application
                            name: Variants Only
                            variants:
                              apt: { install: apt-get install -y x }
            """.trimIndent()
        ).resolve("windows95", null)

        assertEquals(listOf("with-children"), resolved.first().children.map { it.id })
        assertEquals("echo install", resolved.first().children.single().children.single().command)
    }

    // ── children + variants precedence ─────────────────────────────────

    @Test
    fun explicitChildrenKeepTheirActionSetAndOrderAndVariantsOnlyOverrideCommands() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - id: custom
                            type: application
                            name: Custom
                            children:
                              - id: custom-uninstall
                                type: action
                                name: Uninstall
                                action: remove
                                command: old-remove
                              - id: custom-launch
                                type: action
                                name: Launch
                                action: launch
                                icon: terminal
                                command: custom
                            variants:
                              apt:
                                remove: new-remove
                                install: apt-get install -y custom
            """.trimIndent()
        ).resolve("ubuntu", null)

        val app = resolved.first().children.single()
        // The explicit child list stays authoritative: order, ids and the
        // absence of a synthesized Install action are all preserved.
        assertEquals(listOf("custom-uninstall", "custom-launch"), app.children.map { it.id })
        assertEquals("new-remove", app.children[0].command)
        assertEquals("custom", app.children[1].command)
        assertTrue(app.variants.isEmpty())
    }

    // ── distribution override via version patches ──────────────────────

    @Test
    fun versionPatchWinsOverTheMaterializedVariant() {
        val resolved = resolver(
            """
            linexa_quick_commands:
              schema_version: 2
              distributions:
                ubuntu:
                  default:
                    categories:
                      - id: dev
                        type: category
                        name: Dev
                        children:
                          - id: python3
                            type: application
                            name: Python 3
                            description: generic
                            variants:
                              apt:
                                install: apt-get install -y python3
                  versions:
                    "24.04":
                      patches:
                        - id: python3
                          description: 24.04 description
                        - id: python3-install
                          command: apt-get install -y python3 python3-venv
            """.trimIndent()
        )

        val generic = resolved.resolve("ubuntu", null).first().children.single()
        assertEquals("generic", generic.description)
        assertEquals("apt-get install -y python3", generic.children[0].command)

        val patched = resolved.resolve("ubuntu", "24.04").first().children.single()
        assertEquals("24.04 description", patched.description)
        assertEquals("apt-get install -y python3 python3-venv", patched.children[0].command)
        // The patch targets the synthesized id; it did not replace the node.
        assertEquals("python3-install", patched.children[0].id)
    }

    // ── helpers ────────────────────────────────────────────────────────

    private fun QuickCommandsResolver.installOf(distro: String): String =
        flatten(resolve(distro, null))
            .single { it.contains("install") || it.contains("add ") || it.contains("-S ") }

    private fun flatten(nodes: List<QuickCommandNode>): List<String> =
        nodes.flatMap { node ->
            listOfNotNull(node.command) + flatten(node.children)
        }
}
