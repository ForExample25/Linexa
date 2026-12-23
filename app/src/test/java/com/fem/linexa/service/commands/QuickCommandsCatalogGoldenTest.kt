package com.fem.linexa.service.commands

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * resolved-catalog goldens.
 *
 * The migration suite compares v2 against the frozen v1 tree, which catches a
 * change on ONE side. These goldens pin the RESOLVED output of every shipped
 * branch (and every declared version rule) as reviewable text, so a change in
 * the parser, resolver, or catalog cannot slip through unnoticed even when
 * both sides of the migration comparison would move together.
 *
 * Update procedure (only after an intentional catalog change):
 *
 * ```sh
 * LINEXA_UPDATE_GOLDEN=1 ./gradlew :app:testDebugUnitTest \
 *   --tests 'com.fem.linexa.service.commands.QuickCommandsCatalogGoldenTest'
 * ```
 *
 * then review the golden diff and re-run WITHOUT the variable so the
 * comparison — not the writer — is what the recorded evidence shows.
 */
class QuickCommandsCatalogGoldenTest {

    private val goldenDir = File("src/test/resources/commands/golden")

    private val resolver = QuickCommandsResolver(
        QuickCommandsCatalogLoader {
            File("src/main/assets/commands/quick_commands.yaml").readBytes()
        }
    )

    /** Every shipped branch plus the two declared version rules. */
    private val snapshots: List<Triple<String, String?, String>> = listOf(
        Triple("common", null, "common-default"),
        Triple("debian", null, "debian-default"),
        Triple("debian", "13", "debian-13"),
        Triple("ubuntu", null, "ubuntu-default"),
        Triple("ubuntu", "24.04", "ubuntu-24.04"),
        Triple("fedora", null, "fedora-default"),
        Triple("arch", null, "arch-default"),
        Triple("alpine", null, "alpine-default")
    )

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

    private fun fields(node: QuickCommandNode): List<String> {
        val out = mutableListOf("id=${node.id}", "name=${node.name}")
        node.description?.let { out += "description=$it" }
        node.icon?.let { out += "icon=$it" }
        node.actionKind?.let { out += "kind=${it.yaml}" }
        if (node.asRoot) out += "as_root=true"
        node.command?.let { out += "command=$it" }
        node.meta?.let { meta ->
            meta.kind?.let { out += "meta.kind=${it.yaml}" }
            meta.publisher?.let { out += "meta.publisher=$it" }
            meta.homepage?.let { out += "meta.homepage=$it" }
            if (meta.categoryTags.isNotEmpty()) {
                out += "meta.category_tags=${meta.categoryTags.joinToString(",")}"
            }
            if (meta.requires.isNotEmpty()) {
                out += "meta.requires=${meta.requires.joinToString(",") { it.yaml }}"
            }
            if (meta.libc.isNotEmpty()) {
                out += "meta.libc=${meta.libc.joinToString(",") { it.yaml }}"
            }
            if (meta.arch.isNotEmpty()) {
                out += "meta.arch=${meta.arch.joinToString(",")}"
            }
            meta.sizeEstimateMb?.let { out += "meta.size_estimate_mb=$it" }
            meta.license?.let { out += "meta.license=$it" }
        }
        if (node.prerequisites.isNotEmpty()) {
            out += "prerequisites=${node.prerequisites.joinToString(",")}"
        }
        if (node.dataPaths.isNotEmpty()) {
            out += "data_paths=${node.dataPaths.joinToString(",")}"
        }
        return out
    }

    private fun serialize(distro: String, version: String?, nodes: List<QuickCommandNode>): String {
        val out = StringBuilder()
        out.append("# linexa resolved-catalog golden v1\n")
        out.append("# distro=$distro version=${version ?: "default"}\n")
        out.append("# generated from app/src/main/assets/commands/quick_commands.yaml\n")

        fun walk(list: List<QuickCommandNode>, depth: Int) {
            for (node in list) {
                val indent = "  ".repeat(depth)
                val line = (listOf(node.type.name.lowercase()) + fields(node))
                    .joinToString("\t") { escape(it) }
                out.append(indent).append(line).append('\n')
                walk(node.children, depth + 1)
            }
        }

        walk(nodes, 0)
        return out.toString()
    }

    @Test
    fun everyShippedBranchMatchesItsGoldenFile() {
        val update = System.getenv("LINEXA_UPDATE_GOLDEN") == "1"
        assertTrue("the golden directory is missing", goldenDir.isDirectory || update)

        for ((distro, version, name) in snapshots) {
            val actual = serialize(distro, version, resolver.resolve(distro, version))
            val file = File(goldenDir, "$name.golden")
            if (update) {
                file.parentFile?.mkdirs()
                file.writeText(actual)
            }
            assertTrue("missing golden ${file.path}", file.isFile)
            assertEquals(
                "$distro@${version ?: "default"} drifted from $name.golden — review the " +
                    "catalog/resolver change, then regenerate with LINEXA_UPDATE_GOLDEN=1",
                file.readText(),
                actual
            )
        }
    }

    @Test
    fun resolvedTreesNeverLeakUnresolvedVariants() {
        fun check(nodes: List<QuickCommandNode>) {
            for (node in nodes) {
                assertTrue(
                    "resolved node ${node.id} still carries variants",
                    node.variants.isEmpty()
                )
                check(node.children)
            }
        }
        for ((distro, version, _) in snapshots) {
            check(resolver.resolve(distro, version))
        }
    }

    /**
     * The comparison is on the serialized text, not on object identity: the
     * fields a user sees (name, command) are actually part of the golden, so a
     * rename or command change cannot pass. This is the negative half of
     * "an unwanted catalog change breaks the test".
     */
    @Test
    fun aUserVisibleCatalogEditChangesTheGoldenText() {
        val distro = "debian"
        val original = resolver.resolve(distro, null)
        val originalText = serialize(distro, null, original)

        var renamed = false
        fun renameFirst(list: List<QuickCommandNode>): List<QuickCommandNode> = list.map { node ->
            if (!renamed && node.type == QuickNodeType.APPLICATION) {
                renamed = true
                node.copy(name = node.name + " (edited)")
            } else {
                node.copy(children = renameFirst(node.children))
            }
        }
        val renamedText = serialize(distro, null, renameFirst(original))
        assertNotEquals("a renamed application must change the golden", originalText, renamedText)

        var reissued = false
        fun repointFirstCommand(list: List<QuickCommandNode>): List<QuickCommandNode> =
            list.map { node ->
                if (!reissued && node.type == QuickNodeType.ACTION && node.command != null) {
                    reissued = true
                    node.copy(command = node.command + " --edited")
                } else {
                    node.copy(children = repointFirstCommand(node.children))
                }
            }
        val reissuedText = serialize(distro, null, repointFirstCommand(original))
        assertNotEquals("a changed action command must change the golden", originalText, reissuedText)
        assertFalse(originalText.isBlank())
    }
}
