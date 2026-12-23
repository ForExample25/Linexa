package com.fem.linexa.service.runtime.exec

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  / TH-02 — runtime executors must be named and uniquely numbered.
 *
 * The production sites for T10 (`PRootContainerRuntime` one-shot exec reader)
 * and T11 (`RootfsExtractor`'s two drain threads) are pinned at source level;
 * the readable-name property itself is exercised with real executors and a
 * JVM thread census, since a device thread dump is unavailable without ADB.
 */
class LinexaThreadFactoriesTest {

    private fun uniquePrefix(): String = "linexa-test-${System.nanoTime()}"

    @Test
    fun `names are sequential and unique per prefix`() {
        val prefix = uniquePrefix()
        val factory = LinexaThreadFactories.named(prefix)

        val first = factory.newThread {}
        val second = factory.newThread {}

        assertTrue(first.name, first.name.startsWith("$prefix-"))
        assertTrue(second.name, second.name.startsWith("$prefix-"))
        assertNotEquals(first.name, second.name)
        assertEquals(1, first.name.substringAfterLast('-').toInt())
        assertEquals(2, second.name.substringAfterLast('-').toInt())
    }

    @Test
    fun `a later factory for the same prefix keeps numbering unique`() {
        val prefix = uniquePrefix()
        val first = LinexaThreadFactories.named(prefix).newThread {}
        val second = LinexaThreadFactories.named(prefix).newThread {}

        assertNotEquals(
            "two executors for one purpose must not both claim -1",
            first.name,
            second.name
        )
    }

    @Test
    fun `daemon defaults to non-daemon and can be requested`() {
        val prefix = uniquePrefix()
        assertFalse(LinexaThreadFactories.named(prefix).newThread {}.isDaemon)
        assertTrue(LinexaThreadFactories.named(prefix, daemon = true).newThread {}.isDaemon)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a prefix with spaces is rejected`() {
        LinexaThreadFactories.named("Bad Name")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an uppercase prefix is rejected`() {
        LinexaThreadFactories.named("Linexa-Reader")
    }

    @Test
    fun `executor threads carry the factory name`() {
        val prefix = uniquePrefix()
        val executor = Executors.newSingleThreadExecutor(LinexaThreadFactories.named(prefix))
        try {
            val name = executor.submit<String> { Thread.currentThread().name }
                .get(5, TimeUnit.SECONDS)
            assertTrue(name, name.startsWith("$prefix-"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a JVM thread census shows the exec and extraction readers`() {
        val readerExecutor = Executors.newSingleThreadExecutor(
            LinexaThreadFactories.named("linexa-exec-reader")
        )
        val extractExecutor = Executors.newFixedThreadPool(
            2,
            LinexaThreadFactories.named("linexa-exec-extract")
        )
        val started = CountDownLatch(3)
        val release = CountDownLatch(1)
        try {
            repeat(2) {
                extractExecutor.execute {
                    started.countDown()
                    release.await()
                }
            }
            readerExecutor.execute {
                started.countDown()
                release.await()
            }
            assertTrue("reader threads did not start", started.await(5, TimeUnit.SECONDS))

            val names = Thread.getAllStackTraces().keys.map { it.name }
            assertTrue(
                "thread dump must name the exec reader, saw: $names",
                names.any { it.startsWith("linexa-exec-reader-") }
            )
            assertEquals(
                "thread dump must name both extraction drains, saw: $names",
                2,
                names.count { it.startsWith("linexa-exec-extract-") }
            )
            assertFalse(
                "no bare pool-N-thread-M may represent the exec path, saw: $names",
                names.any { it.matches(Regex("pool-\\d+-thread-\\d+")) && it.contains("exec") }
            )
        } finally {
            release.countDown()
            readerExecutor.shutdownNow()
            extractExecutor.shutdownNow()
        }
    }

    @Test
    fun `production wiring names the remaining T10 and T11 executors`() {
        val root = File("src/main/java")
        assertTrue("missing ${root.absolutePath}", root.isDirectory)

        val proot = File(
            root,
            "com/fem/linexa/service/runtime/container/PRootContainerRuntime.kt"
        ).readText()
        assertTrue(
            "the per-exec reader must use the named factory",
            proot.contains("LinexaThreadFactories.named(\"linexa-exec-reader\")")
        )

        val extractor = File(
            root,
            "com/fem/linexa/service/installer/RootfsExtractor.kt"
        ).readText()
        assertTrue(
            "the extractor drains must use the named factory",
            extractor.contains("LinexaThreadFactories.named(\"linexa-exec-extract\")")
        )

        // A bare default-factory executor re-introduces `pool-N-thread-M`.
        // Strip comments first: KDoc examples such as the ones in
        // LinexaThreadFactories.kt describe the old shape without using it.
        val bareSingle = Regex("""newSingleThreadExecutor\s*\(\s*\)""")
        val bareFixed = Regex("""newFixedThreadPool\s*\(\s*\d+\s*\)""")
        fun codeOnly(text: String): String = text.lineSequence()
            .filterNot { line ->
                val trimmed = line.trimStart()
                trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")
            }
            .joinToString("\n")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val text = codeOnly(file.readText())
                bareSingle.containsMatchIn(text) || bareFixed.containsMatchIn(text)
            }
            .map { it.relativeTo(root).path }
            .toList()
        assertEquals("unnamed runtime executors remain: $offenders", emptyList<String>(), offenders)
    }
}
