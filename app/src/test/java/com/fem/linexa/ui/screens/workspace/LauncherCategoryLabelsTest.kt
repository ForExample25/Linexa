package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.service.commands.QuickCommandNode
import com.fem.linexa.service.commands.QuickCommandsCatalogParser
import com.fem.linexa.service.commands.QuickNodeType
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the category chip labels.
 *
 * Two halves matter: every shipped category/group id has a label that is
 * actually translated in EVERY shipped locale (a missing Hindi/Russian/Chinese
 * string is exactly what lint's MissingTranslation error caught, and a missing
 * Persian one is the regression this feature exists for), and the shipped
 * catalog never introduces an id this build cannot label. The XML is parsed
 * directly rather than through Robolectric so the check runs in the plain JVM
 * suite.
 */
class LauncherCategoryLabelsTest {

    private fun strings(path: String): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(File(path))
        val elements = document.getElementsByTagName("string")
        val out = LinkedHashMap<String, String>()
        for (index in 0 until elements.length) {
            val element = elements.item(index)
            val name = element.attributes.getNamedItem("name")?.nodeValue ?: continue
            out[name] = element.textContent
        }
        return out
    }

    /** `values-fa`, `values-hi`… — locale qualifiers only, never `values-night`. */
    private fun localeDirectories(): List<File> =
        File("src/main/res").listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.matches(Regex("values-[a-z]{2}")) }
            .sortedBy { it.name }

    @Test
    fun everyKnownIdIsTranslatedInEveryShippedLocale() {
        val en = strings("src/main/res/values/strings.xml")
        val locales = localeDirectories()
        assertTrue("the fa locale must be present", locales.any { it.name == "values-fa" })
        assertTrue("the label table must not be empty", LauncherCategoryLabels.knownIds().isNotEmpty())

        for (locale in locales) {
            val translated = strings("${locale.path}/strings.xml")
            for (id in LauncherCategoryLabels.knownIds()) {
                val key = "launcher_category_" + id.replace('-', '_')
                assertTrue("${locale.name} is missing $key", translated.containsKey(key))
                assertFalse(
                    "$key is identical to English in ${locale.name}",
                    translated[key] == en[key]
                )
            }
        }
    }

    @Test
    fun theShippedCatalogOnlyUsesIdsThisBuildTranslates() {
        val parsed = QuickCommandsCatalogParser.parse(
            File("src/main/assets/commands/quick_commands.yaml").readBytes()
        ) as QuickCommandsCatalogParser.Result.Parsed

        fun collect(nodes: List<QuickCommandNode>, into: MutableSet<String>) {
            for (node in nodes) {
                if (node.type == QuickNodeType.CATEGORY || node.type == QuickNodeType.GROUP) {
                    into += node.id
                }
                collect(node.children, into)
            }
        }

        val shippedIds = linkedSetOf<String>()
        parsed.catalog.distributions.values.forEach { collect(it.default.categories, shippedIds) }

        assertEquals("the catalog must parse cleanly", emptyList<String>(), parsed.issues)
        assertEquals(
            "a shipped category id has no chip label (add the resource and an entry)",
            LauncherCategoryLabels.knownIds(),
            shippedIds
        )
    }

    @Test
    fun anUnknownOrAbsentIdFallsBackInsteadOfInventingALabel() {
        assertNull(LauncherCategoryLabels.resourceFor(null))
        assertNull(LauncherCategoryLabels.resourceFor("unknown-category"))
        assertNotNull(LauncherCategoryLabels.resourceFor("browsers"))
    }

    @Test
    fun noTwoCategoriesShareTheSameLabelResource() {
        val resources = LauncherCategoryLabels.knownIds()
            .mapNotNull { LauncherCategoryLabels.resourceFor(it) }
        assertEquals(resources.size, resources.toSet().size)
    }
}
