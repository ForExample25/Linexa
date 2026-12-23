package com.fem.linexa.service.rootfs.integrity

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * source pins for the recovery boundary.
 *
 * Package journal reconciliation is a record-keeping operation. It must never
 * run a guest command, delete a native package-manager lock, or kill a
 * process: repair remains the runtime's idle-gated `dpkg --configure -a`
 * preflight, which is the only place that consults native locks and live
 * activity.
 */
class PackageOperationRecoveryPolicyTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/service/rootfs/integrity/PackageOperationJournal.kt"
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

    private fun src(name: String): String =
        File(root, "src/main/java/com/fem/linexa/service/rootfs/integrity/$name").readText()

    @Test
    fun `package journal recovery never executes or deletes anything`() {
        for (name in listOf("PackageOperationJournal.kt", "PackageOperationRecoveryManager.kt")) {
            val text = src(name)
            assertFalse("$name must not spawn a process", text.contains("ProcessBuilder"))
            assertFalse("$name must not invoke the host runtime", text.contains("Runtime.getRuntime"))
            assertFalse("$name must not run dpkg recovery", text.contains("\"dpkg\""))
            assertFalse("$name must not delete a tree", text.contains("deleteRecursively"))
            assertFalse("$name must not delete a lock file", text.contains(".delete()"))
            assertFalse("$name must not signal a process", text.contains("killProcess"))
        }
    }
}
