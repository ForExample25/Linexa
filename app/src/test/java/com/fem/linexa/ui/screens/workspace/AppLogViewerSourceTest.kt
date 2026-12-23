package com.fem.linexa.ui.screens.workspace

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins — the log viewer's wiring.
 *
 * The JVM model tests prove redaction and the bounded label; these pins cover
 * what a model test cannot see:
 *
 *  - the details page appends the log as one keyed item of its single
 *    `LazyColumn` and never introduces a second vertical scroller;
 *  - the log output itself lives in a fixed-height scrollable window so it
 *    cannot grow the page without bound;
 *  - the card is selectable, copyable, and technical content stays LTR;
 *  - follow-at-bottom flips only at the end of a scroll and is guarded;
 *  - the peek sheet opens the same card;
 *  - all five locales carry the new strings with the same placeholder.
 */
class AppLogViewerSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/ui/screens/workspace/AppDetailScreen.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                root = dir
                return
            }
            dir = dir.parentFile
        }
        root = File(".")
    }

    private fun ws(name: String) =
        File(root, "src/main/java/com/fem/linexa/ui/screens/workspace/$name").readText()

    @Test
    fun `the details page appends one keyed logs item to the single list`() {
        val detail = ws("AppDetailScreen.kt")
        assertTrue(detail.contains("item(key = \"logs\")"))
        assertTrue(detail.contains("AppLogsCard("))
        assertTrue(
            "logs come after the overview",
            detail.indexOf("item(key = \"logs\")") >
                detail.indexOf("item(key = \"overview\")")
        )
        assertTrue(
            "logs come before the recoverable status section",
            detail.indexOf("item(key = \"logs\")") <
                detail.indexOf("item(key = \"status-action\")")
        )
        assertEquals(
            "the page still has exactly one LazyColumn",
            1,
            Regex("""\bLazyColumn\(""").findAll(detail).count()
        )
        assertFalse("no nested vertical scroller", detail.contains("verticalScroll("))
        assertTrue("the list owns its state", detail.contains("state = listState"))
    }

    @Test
    fun `the log is selectable copyable and explicitly bounded`() {
        val viewer = ws("AppLogViewer.kt")
        assertTrue(viewer.contains("SelectionContainer"))
        assertTrue(viewer.contains("EmbeddedLinuxSurface"))
        assertTrue(viewer.contains("HMonoBlock"))
        assertTrue(viewer.contains("LocalClipboardManager"))
        assertTrue(viewer.contains("clipboard.setText(AnnotatedString(copyText))"))
        assertTrue(viewer.contains("R.string.common_copy"))
        assertTrue(viewer.contains("R.string.common_copied"))
        assertTrue(viewer.contains("R.string.app_detail_logs_bounded_note"))
        assertTrue(viewer.contains("AppLogModel.BOUNDED_TAIL_CHARS"))
        assertTrue(viewer.contains("AppLogModel.recentOutput(job)"))
        assertTrue(viewer.contains("AppLogModel.reason(job)"))
        assertFalse(
            "no full-log label",
            viewer.contains("label = \"Full log\"")
        )
        assertFalse(
            "no full-log resource",
            viewer.contains("app_detail_full_log")
        )
        assertTrue(
            "the log output must be a fixed-height scrollable window",
            viewer.contains("LOG_WINDOW_HEIGHT = 220.dp") &&
                viewer.contains("height(LOG_WINDOW_HEIGHT)") &&
                viewer.contains("verticalScroll(rememberScrollState())")
        )
    }

    @Test
    fun `the failure reason is shown in red and copy carries it`() {
        val viewer = ws("AppLogViewer.kt")
        assertTrue(viewer.contains("reason?.let"))
        assertTrue(viewer.contains("color = h.red"))
        val model = ws("AppLogModel.kt")
        assertTrue(model.contains("AppLogRedactor.redact(job?.output"))
        assertTrue(model.contains("job?.message"))
        assertTrue(model.contains("copyText"))
        // Retry is still the matrix primary; the log adds no duplicate.
        assertTrue(ws("AppDetailScreen.kt").contains("R.string.common_retry"))
    }

    @Test
    fun `follow happens only while the page is already at its end`() {
        val detail = ws("AppDetailScreen.kt")
        assertTrue(detail.contains("snapshotFlow { listState.isScrollInProgress }"))
        assertTrue(detail.contains("followLog = !listState.canScrollForward"))
        assertTrue(detail.contains("if (followLog && !job?.output.isNullOrBlank())"))
        assertTrue(detail.contains("logAnchor.bringIntoView()"))
        assertTrue(detail.contains("Modifier.bringIntoViewRequester(logAnchor)"))
        val guard = detail.substringAfter("LaunchedEffect(job?.output)")
        assertTrue("the effect has a body", guard.trimStart().startsWith("{"))
        assertTrue("bringIntoView sits behind the follow guard", guard.contains("if (followLog"))
    }

    @Test
    fun `the peek sheet opens the same bounded log`() {
        val sheet = ws("AppLauncherSegment.kt")
        assertTrue(sheet.contains("var showLog by rememberSaveable(app.id)"))
        assertTrue(sheet.contains("R.string.app_detail_view_log"))
        assertTrue(sheet.contains("R.string.app_detail_hide_log"))
        assertTrue(sheet.contains("if (job != null)"))
        assertTrue(sheet.contains("AppLogsCard("))
    }

    @Test
    fun `every new string exists in all five locales with the same placeholder`() {
        val keys = listOf(
            "app_detail_logs",
            "app_detail_logs_bounded_note",
            "app_detail_logs_empty",
            "app_detail_view_log",
            "app_detail_hide_log"
        )
        for (locale in listOf("values", "values-fa", "values-hi", "values-ru", "values-zh")) {
            val strings = File(root, "src/main/res/$locale/strings.xml").readText()
            keys.forEach { key ->
                assertTrue("$locale is missing $key", strings.contains("name=\"$key\""))
            }
            val note = strings.substringAfter("name=\"app_detail_logs_bounded_note\"")
                .substringBefore("</string>")
            assertTrue(
                "$locale note must state the real bound",
                note.contains("%1\$d")
            )
        }
    }

    @Test
    fun `the card never reads raw job output around the redactor`() {
        val viewer = ws("AppLogViewer.kt")
        assertFalse(viewer.contains("job?.output"))
        assertFalse(viewer.contains("job!!.output"))
        val model = ws("AppLogModel.kt")
        listOf(
            "PRIVATE_KEY_BLOCK",
            "URL_USERINFO",
            "BEARER",
            "ENV_SECRET",
            "KEY_VALUE_SECRET",
            "CLI_SECRET_FLAG",
            "GITHUB_TOKEN",
            "AWS_ACCESS_KEY",
            "JWT"
        ).forEach { pattern ->
            assertTrue("redactor lost $pattern", model.contains(pattern))
        }
    }
}
