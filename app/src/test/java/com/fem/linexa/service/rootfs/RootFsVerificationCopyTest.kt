package com.fem.linexa.service.rootfs

import com.fem.linexa.service.installer.DefaultRootFsFinalizer
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The null-runtime failure copy is user-visible and must match both resource
 * files exactly. It is a JVM contract test because I7's null-runtime branch
 * cannot be exercised on a healthy production device (Hilt always binds the
 * runtime).
 */
class RootFsVerificationCopyTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = "src/main/res/values/strings.xml"
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, marker).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun stringResource(path: String, name: String): String {
        val xml = File(moduleRoot, path).readText()
        val match = Regex(
            """<string name="${Regex.escape(name)}">(.*?)</string>""",
            RegexOption.DOT_MATCHES_ALL
        ).find(xml)
        assertTrue("$name must exist in $path", match != null)
        return match!!.groupValues[1]
    }

    @Test
    fun englishCopyMatchesTheFinalizerConstant() {
        assertEquals(
            DefaultRootFsFinalizer.ENGLISH_RUNTIME_UNAVAILABLE,
            stringResource("src/main/res/values/strings.xml", "rootfs_verify_runtime_unavailable")
        )
    }

    @Test
    fun persianCopyIsPresentAndNotAccidentallyEnglish() {
        val persian = stringResource(
            "src/main/res/values-fa/strings.xml",
            "rootfs_verify_runtime_unavailable"
        )

        assertTrue("the Persian copy must not be empty", persian.isNotBlank())
        assertTrue(
            "the Persian copy must be localized, not the English fallback",
            persian != DefaultRootFsFinalizer.ENGLISH_RUNTIME_UNAVAILABLE
        )
    }

    @Test
    fun persianCopyIsTheExactApprovedTranslation() {
        assertEquals(
            "بررسی سلامت اعلام‌شده اجرا نشد: زمان اجرای کانتینر در دسترس نیست. " +
                "فضای کار به‌عنوان «آماده» علامت‌گذاری نشد. " +
                "Linexa را دوباره راه‌اندازی کنید و نصب را دوباره امتحان کنید.",
            stringResource("src/main/res/values-fa/strings.xml", "rootfs_verify_runtime_unavailable")
        )
    }

    @Test
    fun englishAndPersianCopiesStayInSync() {
        // Both locales must carry the same three-part promise: the check did
        // not run, the workspace was not marked Ready, and the user should
        // restart + retry. A future edit to one locale alone fails here.
        val english = stringResource("src/main/res/values/strings.xml", "rootfs_verify_runtime_unavailable")
        val persian = stringResource("src/main/res/values-fa/strings.xml", "rootfs_verify_runtime_unavailable")

        listOf(english, persian).forEach { copy ->
            assertTrue("must say the workspace was not marked Ready: $copy", copy.contains("Ready") || copy.contains("آماده"))
            assertTrue("must tell the user to restart: $copy", copy.contains("Restart") || copy.contains("راه‌اندازی"))
            assertTrue("must tell the user to retry: $copy", copy.contains("retry") || copy.contains("امتحان کنید"))
        }
    }
}
