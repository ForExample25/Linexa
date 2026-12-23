package com.fem.linexa.core.i18n

import com.fem.linexa.domain.settings.AppLanguage
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element

/**
 * Structural guard for the eleven-language localization contract (English,
 * Persian, Chinese, Hindi, Russian, Arabic, German, French, Spanish, Portuguese
 * and Japanese).
 *
 * The parts that can regress silently are not the translations themselves but
 * the *plumbing*: a new English key with no Persian counterpart, a translated
 * string that drops a `%1$s`, a language selector that stops offering one of the
 * three states, or the root composition reverting to an activity recreation.
 * Each would still compile and would still render English-looking text.
 *
 * This test reads the real resources from the module, so it fails on the same
 * commit that introduces the defect rather than at runtime in a Persian locale.
 */
class LocalizationSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/res/values/strings.xml")
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        error("Could not locate the app module from ${File(".").absolutePath}")
    }

    private fun resFile(relative: String): File = File(moduleRoot, "src/main/res/$relative")

    private fun source(relative: String): String = File(moduleRoot, "src/main/$relative").readText()

    /** `name -> every string/plural item text`, in resource-file order. */
    private fun strings(path: String): LinkedHashMap<String, List<String>> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path)
        val root = document.documentElement
        val result = LinkedHashMap<String, List<String>>()
        for (node in 0 until root.childNodes.length) {
            val element = root.childNodes.item(node) as? Element ?: continue
            when (element.tagName) {
                "string" -> result[element.getAttribute("name")] = listOf(element.textContent)
                "plurals" -> {
                    val items = mutableListOf<String>()
                    for (i in 0 until element.childNodes.length) {
                        val item = element.childNodes.item(i) as? Element ?: continue
                        if (item.tagName == "item") items += item.textContent
                    }
                    result[element.getAttribute("name")] = items
                }
            }
        }
        return result
    }

    private val english: LinkedHashMap<String, List<String>>
        get() = strings(resFile("values/strings.xml").path)

    private val persian: LinkedHashMap<String, List<String>>
        get() = strings(resFile("values-fa/strings.xml").path)

    private fun localized(folder: String): LinkedHashMap<String, List<String>> =
        strings(resFile("$folder/strings.xml").path)

    /** CLDR plural categories each language needs (Android lint: MissingQuantity). */
    private val pluralQuantities = mapOf(
        "values-fa" to listOf("one", "other"),
        "values-zh" to listOf("other"),
        "values-hi" to listOf("one", "other"),
        "values-ru" to listOf("one", "few", "many", "other"),
        "values-ar" to listOf("zero", "one", "two", "few", "many", "other"),
        "values-de" to listOf("one", "other"),
        "values-fr" to listOf("one", "other"),
        "values-es" to listOf("one", "other"),
        "values-pt" to listOf("one", "other"),
        "values-ja" to listOf("other")
    )

    private val languageFolders = listOf(
        "values-fa", "values-zh", "values-hi", "values-ru",
        "values-ar", "values-de", "values-fr", "values-es", "values-pt", "values-ja"
    )

    private val languageTags = listOf("en", "fa", "zh", "hi", "ru", "ar", "de", "fr", "es", "pt", "ja")

    private fun pluralQuantitiesOf(path: String, name: String): List<String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path)
        val plurals = document.getElementsByTagName("plurals")
        for (i in 0 until plurals.length) {
            val element = plurals.item(i) as Element
            if (element.getAttribute("name") != name) continue
            val items = element.getElementsByTagName("item")
            return (0 until items.length).map { (items.item(it) as Element).getAttribute("quantity") }
        }
        error("plural $name not found in $path")
    }

    private fun pluralForms(path: String, name: String): Map<String, String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path)
        val plurals = document.getElementsByTagName("plurals")
        for (i in 0 until plurals.length) {
            val element = plurals.item(i) as Element
            if (element.getAttribute("name") != name) continue
            val items = element.getElementsByTagName("item")
            return (0 until items.length).associate {
                val item = items.item(it) as Element
                item.getAttribute("quantity") to item.textContent
            }
        }
        error("plural $name not found in $path")
    }

    private fun placeholders(text: String): List<String> =
        Regex("""%(?:\d+\$)?[sd]""").findAll(text).map { it.value }.sorted().toList()

    @Test
    fun `every english resource has a persian counterpart and vice versa`() {
        val en = english
        val fa = persian
        assertEquals("Persian resource key set must match English", en.keys, fa.keys)
        for ((key, values) in en) {
            assertTrue("$key must not be empty in values-fa", fa.getValue(key).all { it.isNotBlank() })
            assertEquals("$key must keep the same plural item count", values.size, fa.getValue(key).size)
        }
    }

    @Test
    fun `persian resources preserve every format placeholder`() {
        val fa = persian
        for ((key, values) in english) {
            val translated = fa.getValue(key)
            values.zip(translated).forEachIndexed { index, (source, target) ->
                assertEquals(
                    "placeholder mismatch in $key[$index]: '$source' -> '$target'",
                    placeholders(source),
                    placeholders(target)
                )
            }
        }
    }

    @Test
    fun `persian resources are translated rather than copied english`() {
        val fa = persian
        val persianLetters = Regex("""[\u0600-\u06FF]""")
        // Proper names and unit labels are intentionally identical; the vast
        // majority of resources must contain Persian text.
        val translated = fa.values.count { values -> values.any { persianLetters.containsMatchIn(it) } }
        assertTrue(
            "Only $translated/${fa.size} Persian resources contain Persian text",
            translated >= fa.size * 9 / 10
        )
    }

    @Test
    fun `every language covers every english key with matching placeholders`() {
        val en = english
        for (folder in languageFolders) {
            val translated = localized(folder)
            assertEquals("$folder key set must match English", en.keys, translated.keys)
            for ((key, values) in en) {
                val target = translated.getValue(key)
                assertTrue("$key must not be blank in $folder", target.all { it.isNotBlank() })
                if (values.size == 1) {
                    assertEquals(
                        "placeholder mismatch in $folder/$key",
                        placeholders(values[0]),
                        placeholders(target[0])
                    )
                } else {
                    // Plural item counts differ by CLDR category: zh has one
                    // form, Arabic six. Compare each target form against the
                    // English form with the same quantity, or against `other`
                    // for categories English does not use, instead of zipping.
                    val englishForms = pluralForms(resFile("values/strings.xml").path, key)
                    val targetForms = pluralForms(resFile("$folder/strings.xml").path, key)
                    for ((quantity, destination) in targetForms) {
                        val source = englishForms[quantity] ?: englishForms.getValue("other")
                        assertEquals(
                            "placeholder mismatch in $folder/$key[$quantity]",
                            placeholders(source),
                            placeholders(destination)
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `every language declares the plural categories its grammar needs`() {
        val en = english
        val pluralNames = en.entries.filter { it.value.size > 1 }.map { it.key }
        assertTrue("English must declare plurals", pluralNames.isNotEmpty())
        for ((folder, expected) in pluralQuantities) {
            val path = resFile("$folder/strings.xml").path
            for (name in pluralNames) {
                assertEquals(
                    "$folder/$name must use exactly the CLDR categories $expected",
                    expected,
                    pluralQuantitiesOf(path, name)
                )
            }
        }
    }

    @Test
    fun `non latin languages actually use their own script`() {
        val scripts = mapOf(
            "values-fa" to Regex("""[\u0600-\u06FF]"""),
            "values-ar" to Regex("""[\u0600-\u06FF]"""),
            "values-zh" to Regex("""[\u4E00-\u9FFF]"""),
            "values-hi" to Regex("""[\u0900-\u097F]"""),
            "values-ru" to Regex("""[\u0400-\u04FF]"""),
            "values-ja" to Regex("""[\u3040-\u30FF\u4E00-\u9FFF]""")
        )
        for ((folder, letters) in scripts) {
            val strings = localized(folder)
            val translated = strings.values.count { values -> values.any { letters.containsMatchIn(it) } }
            assertTrue(
                "Only $translated/${strings.size} $folder resources contain their own script",
                translated >= strings.size * 9 / 10
            )
        }
    }

    @Test
    fun `latin script languages are translated rather than copied english`() {
        val en = english
        for (folder in listOf("values-de", "values-fr", "values-es", "values-pt")) {
            val strings = localized(folder)
            val differ = en.keys.count { key -> strings.getValue(key) != en.getValue(key) }
            assertTrue(
                "Only $differ/${strings.size} $folder resources differ from English",
                differ >= strings.size * 4 / 5
            )
        }
    }

    @Test
    fun `all languages use native endonyms for every language selector row`() {
        val nativeNames = mapOf(
            "english" to "English",
            "persian" to "فارسی",
            "chinese" to "简体中文",
            "hindi" to "हिन्दी",
            "russian" to "Русский",
            "arabic" to "العربية",
            "german" to "Deutsch",
            "french" to "Français",
            "spanish" to "Español",
            "portuguese" to "Português",
            "japanese" to "日本語"
        )
        for (folder in listOf("values") + languageFolders) {
            val strings = localized(folder)
            for ((language, endonym) in nativeNames) {
                val key = "global_settings_language_$language"
                assertEquals("$folder/$key must stay in its native writing system", endonym, strings.getValue(key).single())
            }
        }
    }

    @Test
    fun `language selector is present before appearance and offers every language`() {
        val settings = source("java/com/fem/linexa/ui/screens/settings/SettingsScreen.kt")
        for (required in listOf(
            "global_settings_language_group",
            "AppLanguage.SYSTEM",
            "AppLanguage.ENGLISH",
            "AppLanguage.PERSIAN",
            "AppLanguage.CHINESE",
            "AppLanguage.HINDI",
            "AppLanguage.RUSSIAN",
            "AppLanguage.ARABIC",
            "AppLanguage.GERMAN",
            "AppLanguage.FRENCH",
            "AppLanguage.SPANISH",
            "AppLanguage.PORTUGUESE",
            "AppLanguage.JAPANESE",
            "global_settings_language_arabic",
            "global_settings_language_german",
            "global_settings_language_french",
            "global_settings_language_spanish",
            "global_settings_language_portuguese",
            "global_settings_language_japanese",
            "LanguageOptionRow("
        )) {
            assertTrue("SettingsScreen must contain $required", settings.contains(required))
        }
        assertTrue(
            "Language must be the first settings group",
            settings.indexOf("global_settings_language_group") <
                settings.indexOf("global_settings_appearance_group")
        )
        val viewModel = source("java/com/fem/linexa/ui/settings/AppSettingsState.kt")
        assertTrue(viewModel.contains("setAppLanguage(language)"))
        assertTrue(viewModel.contains("observeAppLanguage()"))
    }

    @Test
    fun `root composition derives layout direction from the resolved language`() {
        val main = source("java/com/fem/linexa/MainActivity.kt")
        for (required in listOf(
            "CompositionLocalProvider(",
            "LocalContext provides localizedContext",
            "LocalConfiguration provides localizedContext.resources.configuration",
            "LocalLayoutDirection provides layoutDirection",
            "AppLocale.effectiveLanguage(baseContext, appLanguage)",
            "AppLocale.localizedContext(baseContext, effectiveLanguage)",
            "AppLocale.layoutDirectionFor(effectiveLanguage)",
            "AppLayoutDirection.RTL -> LayoutDirection.Rtl"
        )) {
            assertTrue("MainActivity must contain $required", main.contains(required))
        }
        assertFalse(
            "A language switch must not recreate the activity",
            main.contains("recreate()")
        )
        assertFalse(
            "The root must not pin a hardcoded LTR layout",
            main.contains("LocalLayoutDirection provides LayoutDirection.Ltr")
        )
    }

    @Test
    fun `arabic and persian resolve to RTL while every other shipped language resolves to LTR`() {
        for (language in listOf(AppLanguage.PERSIAN, AppLanguage.ARABIC)) {
            assertEquals(
                "$language must use RTL",
                AppLayoutDirection.RTL,
                AppLocale.layoutDirectionFor(language)
            )
        }
        for (language in listOf(
            AppLanguage.ENGLISH,
            AppLanguage.CHINESE,
            AppLanguage.HINDI,
            AppLanguage.RUSSIAN,
            AppLanguage.GERMAN,
            AppLanguage.FRENCH,
            AppLanguage.SPANISH,
            AppLanguage.PORTUGUESE,
            AppLanguage.JAPANESE,
            AppLanguage.SYSTEM
        )) {
            assertEquals(
                "$language must use LTR (SYSTEM is resolved before this mapping)",
                AppLayoutDirection.LTR,
                AppLocale.layoutDirectionFor(language)
            )
        }

        val appLocale = source("java/com/fem/linexa/core/i18n/AppLocale.kt")
        assertTrue(
            "The localized configuration must take its direction from the locale",
            Regex("""setLayoutDirection\(locale\)""").containsMatchIn(appLocale)
        )
        assertFalse(
            "The old global LTR opt-out must be gone",
            appLocale.contains("setLayoutDirection(Locale.ROOT)")
        )
        assertFalse(
            "Direction must not be duplicated as a per-screen boolean helper",
            appLocale.contains("fun isRtl(")
        )

        val manifest = source("AndroidManifest.xml")
        assertTrue(
            "RTL support must be enabled for Persian",
            manifest.contains("""android:supportsRtl="true"""")
        )
    }

    @Test
    fun `LTR is a scoped island and never a global override`() {
        val mainRoot = File(moduleRoot, "src/main")
        val javaFiles = File(mainRoot, "java").walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java") }
            .toList()

        val globalLtrProviders = javaFiles.filter { file ->
            file.readText().contains("LocalLayoutDirection provides LayoutDirection.Ltr")
        }.map { it.relativeTo(mainRoot).path }
        assertEquals(
            "Only EmbeddedLinuxSurface may provide a hardcoded LTR layout",
            listOf("java/com/fem/linexa/ui/i18n/EmbeddedLinuxSurface.kt"),
            globalLtrProviders
        )

        val rootProviders = javaFiles.filter { file ->
            file.readText().contains("LocalLayoutDirection provides")
        }.map { it.relativeTo(mainRoot).path }.toSet()
        assertEquals(
            "MainActivity resolves the app direction and EmbeddedLinuxSurface scopes the exception",
            setOf(
                "java/com/fem/linexa/MainActivity.kt",
                "java/com/fem/linexa/ui/i18n/EmbeddedLinuxSurface.kt"
            ),
            rootProviders
        )

        val staleOptOuts = javaFiles.filter { file ->
            file.readText().contains("setLayoutDirection(Locale.ROOT)")
        }.map { it.relativeTo(mainRoot).path }
        assertTrue("No source may force the RTL bit off. Offenders: $staleOptOuts", staleOptOuts.isEmpty())

        val resXml = File(mainRoot, "res").walkTopDown()
            .filter { it.isFile && it.extension == "xml" }
            .filter { file ->
                file.readText().let { text ->
                    text.contains("android:layoutDirection=") ||
                        text.contains("android:textDirection=")
                }
            }
            .map { it.relativeTo(mainRoot).path }
            .toList()
        assertTrue(
            "No XML resource may pin a layout direction. Offenders: $resXml",
            resXml.isEmpty()
        )
    }

    @Test
    fun `manifest declares the supported per-app locales`() {
        val manifest = source("AndroidManifest.xml")
        assertTrue(manifest.contains("""android:localeConfig="@xml/locales_config""""))
        assertTrue(
            "Persian needs the platform RTL layout bit",
            manifest.contains("""android:supportsRtl="true"""")
        )

        // The XML parser helper is string/plural-shaped; read locale names directly.
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(resFile("xml/locales_config.xml").path)
        val locales = document.getElementsByTagName("locale")
        val tags = (0 until locales.length).map {
            (locales.item(it) as Element).getAttribute("android:name")
        }.toSet()
        assertEquals(languageTags.toSet(), tags)
    }

    @Test
    fun `system language detection resolves every supported locale and falls back to english`() {
        val appLocale = source("java/com/fem/linexa/core/i18n/AppLocale.kt")
        val detection = mapOf(
            "fa" to "PERSIAN_TAG", "zh" to "CHINESE_TAG", "hi" to "HINDI_TAG",
            "ru" to "RUSSIAN_TAG", "ar" to "ARABIC_TAG", "de" to "GERMAN_TAG",
            "fr" to "FRENCH_TAG", "es" to "SPANISH_TAG", "pt" to "PORTUGUESE_TAG",
            "ja" to "JAPANESE_TAG"
        )
        for ((tag, constant) in detection) {
            assertTrue(
                "effectiveLanguage must map device locale $tag",
                appLocale.contains("$constant -> return AppLanguage.")
            )
        }
        assertTrue(
            "unsupported device languages must fall back to English",
            Regex("return AppLanguage\\.ENGLISH\\s*\\n\\s*\\}").containsMatchIn(appLocale)
        )
        assertTrue(
            "explicit choices must bypass system detection",
            appLocale.contains("if (preference.isExplicit) return preference")
        )
        // localeFor has an arm for every concrete language.
        for (name in listOf("PERSIAN", "CHINESE", "HINDI", "RUSSIAN", "ARABIC",
                "GERMAN", "FRENCH", "SPANISH", "PORTUGUESE", "JAPANESE")) {
            assertTrue(
                "localeFor must handle $name",
                appLocale.contains("AppLanguage.$name -> Locale(")
            )
        }
    }

    @Test
    fun `persisted language keys remain readable alongside the new languages`() {
        val appLocale = source("java/com/fem/linexa/core/i18n/AppLocale.kt")
        assertTrue(appLocale.contains("KEY_APP_LANGUAGE = \"app_language\""))
        assertTrue(appLocale.contains("AppLanguage.fromKey("))
        val languageKt = source("java/com/fem/linexa/domain/settings/AppLanguage.kt")
        assertTrue(
            "unknown persisted keys still degrade to SYSTEM",
            languageKt.contains("entries.firstOrNull { it.key == key } ?: DEFAULT")
        )
    }

    @Test
    fun `locale config folders folders and enum keys are all synchronized`() {
        val folders = languageFolders.map { it.removePrefix("values-") }.toSet()
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(resFile("xml/locales_config.xml").path)
        val declared = (0 until document.getElementsByTagName("locale").length)
            .map { (document.getElementsByTagName("locale").item(it) as Element)
                .getAttribute("android:name") }.toSet()
        assertEquals("locales_config must match the resource folders", folders + "en", declared)
        for (folder in languageFolders) {
            assertTrue(
                "$folder must be a valid Android locale folder",
                Regex("^values-[a-z]{2}$").matches(folder)
            )
        }
    }

    @Test
    fun `technical text styles stay left-to-right while prose keeps bidi direction`() {
        val colors = source("java/com/fem/linexa/ui/theme/haven/HavenColors.kt")
        val ltrStyles = Regex("""textDirection\s*=\s*TextDirection\.Ltr""")
            .findAll(colors)
            .count()
        assertTrue(
            "Mono/numeric styles (paths, commands, IDs, terminal) must pin LTR; found $ltrStyles",
            ltrStyles >= 6
        )

        // Body/heading styles must stay TextDirection.Unspecified: Compose then
        // applies first-strong bidi, so Persian prose keeps its own bidi runs
        // inside the mirrored RTL chrome. Pinning Ltr here would force Persian
        // text itself to LTR.
        for (style in listOf(
            "h1", "h2", "h3", "title", "titleLg", "rowTitle", "body", "desc", "small"
        )) {
            val declaration = Regex("""val $style = TextStyle\([^\n]*\)""").find(colors)
            assertTrue("$style style declaration must exist", declaration != null)
            assertFalse(
                "$style is prose and must not pin a text direction",
                declaration!!.value.contains("TextDirection.")
            )
        }
    }

    @Test
    fun `saf provider and workspace features route user-visible text through resources`() {
        val provider = source("java/com/fem/linexa/ui/misc/LinexaDocumentsProvider.kt")
        assertFalse(
            "SAF failures must not hardcode English prose",
            provider.contains("FileNotFoundException(\"")
        )
        assertTrue(provider.contains("saf_error_cannot_open"))
        assertTrue(provider.contains("saf_error_invalid_name"))

        val content = source("java/com/fem/linexa/data/WorkspaceContent.kt")
        assertTrue(content.contains("feature_audio_title"))
        assertFalse(content.contains("title = \"Audio\""))
        assertTrue(
            source("java/com/fem/linexa/ui/screens/workspace/FeaturesTab.kt")
                .contains("feature.titleRes")
        )
    }

    @Test
    fun `device info prose resolves through device info labels`() {
        val mapper = source("java/com/fem/linexa/ui/screens/device/DeviceInfoMapper.kt")
        assertTrue(mapper.contains("DeviceInfoLabels"))
        assertFalse(mapper.contains("\"max \$it\""))

        val labels = source("java/com/fem/linexa/ui/screens/device/DeviceInfoLabels.kt")
        assertTrue(labels.contains("R.string.device_summary_cores"))
        assertTrue(labels.contains("R.string.device_thermal_shutdown"))

        assertTrue(
            source("java/com/fem/linexa/di/DeviceInfoLabelsModule.kt")
                .contains("DeviceInfoLabels.from(context)")
        )
    }

    @Test
    fun `shell chrome and terminal menu no longer hardcode english labels`() {
        assertFalse(
            source("java/com/fem/linexa/ui/components/haven/HavenChrome.kt")
                .contains("""NavItem(HavenDestination.WORKSPACES, com.fem.linexa.R.drawable.ic_haven_grid, "Workspaces")""")
        )
        assertTrue(
            source("java/com/fem/linexa/ui/components/haven/HavenChrome.kt")
                .contains("R.string.haven_nav_workspaces")
        )
        assertTrue(
            source("java/com/fem/linexa/ui/components/haven/HavenTerminal.kt")
                .contains("R.string.haven_terminal_all_sessions")
        )
        assertTrue(
            source("java/com/fem/linexa/ui/screens/activity/ActivityScreen.kt")
                .contains("stringResource(R.string.haven_nav_activity)")
        )
    }
}
