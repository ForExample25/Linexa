package com.fem.linexa.core.security

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 *  source pins for the diagnostic boundaries that carry a launch command.
 *
 * `SecretRedactionTest` proves the mask itself. These pins prove the runtime
 * actually calls it at every place a launch command is logged, including the
 * debug session-open line, which truncates its argv and would otherwise hide the
 * problem from the post-fix device search until the proot arguments got shorter.
 */
class SecretRedactionSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/core/security/SecretRedaction.kt"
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

    private fun main(path: String) = File(root, "src/main/java/com/fem/linexa/$path").readText()

    @Test
    fun bothCompactArgvLogLinesRedactBeforeTheLengthCut() {
        val runtime = main("service/runtime/container/PRootContainerRuntime.kt")
        val redactedArgv = "SecretRedaction.redact(spec.args.joinToString(\" \")).take(384)"

        assertEquals(
            "both compact argv lines must mask before truncating",
            2,
            Regex(Regex.escape(redactedArgv)).findAll(runtime).count()
        )
        assertFalse(
            "an unredacted compact argv line remains",
            runtime.contains("args=\${spec.args.joinToString(\" \").take(384)}")
        )
    }

    @Test
    fun theForensicArgvHelperRedactsEnvironmentAssignments() {
        val runtime = main("service/runtime/container/PRootContainerRuntime.kt")

        assertTrue(runtime.contains("val redactedAssignments = SecretRedaction.redact(arg)"))
        assertTrue(runtime.contains("VNC_PASSWD_SECRET_REGEX.replace(redactedAssignments)"))
    }

    @Test
    fun thePtyTailAndTraceUseTheRedactedText() {
        val pty = main("service/runtime/pty/TermuxPtySession.kt")

        assertTrue(pty.contains("val safeTail = SecretRedaction.redact(outputTail)"))
        assertTrue(pty.contains("childOutput=\${transcriptTailPreview(safeTail)}"))
        assertFalse(
            "the raw tail reaches the runtime trace",
            pty.contains("childOutput=\${transcriptTailPreview(outputTail)}")
        )
    }
}
