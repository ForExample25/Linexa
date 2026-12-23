package com.fem.linexa.domain.filemanager

import com.fem.linexa.domain.packagemanager.PackageOperationClassifier
import com.fem.linexa.test.support.FakeSettingsRepository
import com.fem.linexa.service.runtime.WorkspaceHealthRegistry
import com.fem.linexa.service.runtime.RuntimeBinder
import com.fem.linexa.service.runtime.RuntimeTrace
import com.fem.linexa.service.runtime.SessionManager
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.WorkspaceTerminalManager
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.service.runtime.container.ContainerRuntime
import com.fem.linexa.service.runtime.container.RecoverySweepReport
import com.fem.linexa.service.runtime.features.RuntimeGuestFeatureHost
import com.fem.linexa.service.runtime.pty.PtySession
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito

/**
 * JVM tests for [WorkspaceFileManagerImpl]: the exact guest commands
 * it issues, and the fact that a guest failure is now *returned* rather than
 * disguised as a plausible success value.
 *
 * The pre- implementation had no tests at all. Its failure mode was not
 * a crash but a lie: `listFiles` turned a failed `ls` into an empty directory,
 * `readFile` turned a failed `cat` into a blank file, and `delete` reported
 * success for a path that never existed (`rm -rf` exits 0 on a missing path).
 * Each of those is pinned below.
 *
 * Commands are asserted verbatim because their exact shape is the security
 * boundary: single-quoted paths ('s injection fix) plus `--`
 * end-of-options, so a file literally named `-rf` cannot become a flag.
 */
class WorkspaceFileManagerImplTest {

    private val subject = WorkspaceFileManagerImpl(WorkspaceRootfsLocator.None)
    private val fileManager = Mockito.mock(WorkspaceFileManager::class.java)

    private fun binder(runtime: ScriptedRuntime): RuntimeBinder {
        Mockito.`when`(fileManager.getRootfsPath(anyString())).thenReturn(File("/tmp/rootfs"))
        val sessionManager = Mockito.mock(SessionManager::class.java)
        return RuntimeBinder(
            sessionManager = sessionManager,
            containerRuntime = runtime,
            fileManager = fileManager,
            workspaceTerminalManager = WorkspaceTerminalManager(
                containerRuntime = runtime,
                runtimeTrace = RuntimeTrace(),
                settingsRepository = FakeSettingsRepository()
            ),
            guestFeatureHost = RuntimeGuestFeatureHost(sessionManager, runtime, fileManager),
            events = MutableSharedFlow(),
            healthRegistry = WorkspaceHealthRegistry()
        )
    }

    // ── listFiles ───────────────────────────────────────────────────────────

    @Test
    fun listFilesPinsTheGuestCommand() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        subject.listFiles(binder(runtime), "ws1", "/etc/apt")
        // LC_ALL=C pins the month names the parser matches; -A hides ./..;
        // -- stops a path beginning with '-' from being read as an option.
        assertEquals("LC_ALL=C ls -lA -- '/etc/apt'", runtime.commands.single())
    }

    @Test
    fun listFilesSingleQuotesAndEscapesAPathWithAQuote() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        subject.listFiles(binder(runtime), "ws1", "/tmp/it's here")
        assertEquals("LC_ALL=C ls -lA -- '/tmp/it'\\''s here'", runtime.commands.single())
    }

    @Test
    fun listFilesReturnsParsedEntries() = runBlocking {
        val output = "-rw-r--r-- 1 root root 12 Aug 10 19:31 hosts"
        val runtime = ScriptedRuntime { CommandResult(0, output) }
        val result = subject.listFiles(binder(runtime), "ws1", "/etc")
        val entries = (result as FileOpResult.Ok).value
        assertEquals("hosts", entries.single().name)
        assertEquals("/etc/hosts", entries.single().path)
    }

    @Test
    fun aFailedListIsAFailureNotAnEmptyDirectory() = runBlocking {
        // THE bug this class exists for: the old code returned emptyList(), so
        // a permission error rendered as an empty folder.
        val runtime = ScriptedRuntime {
            CommandResult(2, "ls: cannot open directory '/root': Permission denied")
        }
        val result = subject.listFiles(binder(runtime), "ws1", "/root")
        val failure = result as FileOpResult.Failure
        assertEquals(2, failure.exitCode)
        assertTrue(failure.message.contains("Permission denied"))
    }

    @Test
    fun aTimeoutIsReportedAsATimeoutNotAsAGuestError() = runBlocking {
        // PRootContainerRuntime encodes a timeout as exit -1 with no output;
        // reporting the (empty) guest message would say nothing at all.
        val runtime = ScriptedRuntime { CommandResult(-1, "") }
        val failure = subject.listFiles(binder(runtime), "ws1", "/") as FileOpResult.Failure
        assertTrue(failure.message.endsWith("timed out"))
    }

    @Test
    fun aFailureWithNoGuestMessageStillCarriesContext() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "") }
        val failure = subject.listFiles(binder(runtime), "ws1", "/etc") as FileOpResult.Failure
        assertTrue(failure.message.contains("/etc"))
    }

    @Test
    fun aGuestErrorMessageIsBounded() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "x".repeat(5_000)) }
        val failure = subject.listFiles(binder(runtime), "ws1", "/etc") as FileOpResult.Failure
        assertTrue("message was ${failure.message.length} chars", failure.message.length < 400)
    }

    @Test
    fun stderrIsPreferredOverStdoutForTheReason() = runBlocking {
        val runtime = ScriptedRuntime {
            CommandResult(exitCode = 1, output = "partial listing", error = "ls: No such file or directory")
        }
        val failure = subject.listFiles(binder(runtime), "ws1", "/nope") as FileOpResult.Failure
        assertTrue(failure.message.contains("No such file"))
    }

    // ── readFile ────────────────────────────────────────────────────────────

    /**
     * The exec bridge captures one-shot output as a trimmed string, so plain
     * `cat` cannot round-trip trailing whitespace. readFile therefore ships
     * the bytes base64-encoded and decodes on the host — these helpers build
     * the guest payload the real `base64` command would print (76-column
     * wrapping included, since wrapping must not change the answer).
     */
    private fun base64Of(content: String): String =
        java.util.Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8))
            .chunked(76)
            .joinToString("\n")
            .plus("\n")

    @Test
    fun readFilePinsTheGuestCommand() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, base64Of("content\n")) }
        val result = subject.readFile(binder(runtime), "ws1", "/etc/hosts")
        assertTrue(result is FileOpResult.Ok)
        assertEquals("base64 -- '/etc/hosts'", runtime.commands.single())
    }

    @Test
    fun readFileIsByteExactIncludingTrailingNewlines() = runBlocking {
        // The old `cat` read came back trimmed, losing exactly what a save had
        // just written when the content ended in blank lines — and the next
        // save persisted that loss. base64 cannot be trimmed destructively.
        val content = "Hello from Linexa\nTest line 2\nSave verification\n\n"
        val runtime = ScriptedRuntime { CommandResult(0, base64Of(content)) }
        val result = subject.readFile(binder(runtime), "ws1", "/home/user/notes.txt") as FileOpResult.Ok
        assertEquals(content, result.value)
    }

    @Test
    fun readFileOfAnEmptyFileIsEmpty() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        val result = subject.readFile(binder(runtime), "ws1", "/tmp/empty") as FileOpResult.Ok
        assertEquals("", result.value)
    }

    @Test
    fun readFilePreservesUnicode() = runBlocking {
        val content = "héllo — ünïcode\n\temoji: 🐧 ✓\n"
        val runtime = ScriptedRuntime { CommandResult(0, base64Of(content)) }
        assertEquals(content, (subject.readFile(binder(runtime), "ws1", "/p") as FileOpResult.Ok).value)
    }

    @Test
    fun readRejectsGarbageInsteadOfSurfacingCorruptContent() = runBlocking {
        // A successful exit with invalid payload (binaried stderr pollution is
        // the only realistic route) must fail loudly, never render as text.
        val runtime = ScriptedRuntime { CommandResult(0, "!!! not base64 !!!") }
        val result = subject.readFile(binder(runtime), "ws1", "/p")
        assertTrue(result is FileOpResult.Failure)
    }

    @Test
    fun readFileToleratesUnwrappedBase64() = runBlocking {
        // busybox wraps at 76 columns like GNU, but a payload that arrives in
        // one line decodes identically — the decoder is whitespace-agnostic.
        val runtime = ScriptedRuntime {
            CommandResult(0, java.util.Base64.getEncoder().encodeToString("one line\n".toByteArray()))
        }
        assertEquals("one line\n", (subject.readFile(binder(runtime), "ws1", "/p") as FileOpResult.Ok).value)
    }

    @Test
    fun aFailedReadIsAFailureNotABlankFile() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "cat: /x: Is a directory") }
        val failure = subject.readFile(binder(runtime), "ws1", "/x") as FileOpResult.Failure
        assertTrue(failure.message.contains("Is a directory"))
    }

    // ── writeFile (guest route) ─────────────────────────────────────────────
    //
    // These run the generated script in the host's own `sh`, so they assert
    // what lands on disk rather than the spelling of the command.

    @get:Rule
    val tmp = TemporaryFolder()

    private fun hostShell(command: String): CommandResult {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        return CommandResult(process.waitFor(), output)
    }

    private fun writeThroughShell(target: File, content: String): ScriptedRuntime {
        val runtime = ScriptedRuntime(::hostShell)
        val result = runBlocking {
            subject.writeFile(binder(runtime), "ws1", target.absolutePath, content)
        }
        assertEquals(FileOpResult.Ok(Unit), result)
        return runtime
    }

    @Test
    fun writeIsByteExactAndNeverAddsANewline() {
        val cases = listOf(
            "",
            "abc",
            "already\n",
            "a\n\n",
            "crlf\r\nline",
            "\$HOME `id` \\n '\"",
            "a\nLINEXA_EOF\nLINEXA_EOF_2\nLINEXA_EOF_3_9f2c1b\nb"
        )
        cases.forEachIndexed { index, content ->
            val target = File(tmp.root, "f$index")
            writeThroughShell(target, content)
            assertArrayEquals("case $index", content.toByteArray(), target.readBytes())
        }
    }

    @Test
    fun writeHandlesContentAboveTheKernelArgumentLimit() {
        // LIN-AUD-001: one argument is capped at 128 KiB.
        listOf(127, 128, 200, 512).forEach { kib ->
            val content = "x".repeat(kib * 1024)
            val target = File(tmp.root, "big$kib")
            val runtime = writeThroughShell(target, content)
            assertEquals(content, target.readText())
            assertTrue(runtime.commands.all { it.toByteArray().size < 128 * 1024 })
        }
        val persian = "سلام دنیا\n".repeat(20_000)
        val target = File(tmp.root, "persian")
        writeThroughShell(target, persian)
        assertEquals(persian, target.readText())
    }

    @Test
    fun aSaveIsNeverClassifiedAsAPackageOperation() {
        // LIN-AUD-004: neither the content nor the path may reach the classifier.
        val target = File(tmp.root, "my apt notes")
        val runtime = writeThroughShell(target, "apt-get install x\napk add y\npacman -S z\n")
        assertTrue(runtime.commands.none { PackageOperationClassifier.isPackageOperation(it) })
    }

    @Test
    fun writeKeepsTheModeAndFollowsASymlink() {
        val real = File(tmp.root, "script.sh").apply { writeText("old") }
        Files.setPosixFilePermissions(real.toPath(), PosixFilePermissions.fromString("rwxr-x---"))
        val link = File(tmp.root, "link")
        Files.createSymbolicLink(link.toPath(), real.toPath())

        writeThroughShell(link, "new")

        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("new", real.readText())
        assertEquals(
            "rwxr-x---",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(real.toPath()))
        )
        assertEquals(setOf("script.sh", "link"), tmp.root.list()!!.toSet())
    }

    @Test
    fun aFailedChunkLeavesTheOriginalUntouched() = runBlocking {
        val target = File(tmp.root, "keep").apply { writeText("original") }
        var calls = 0
        val runtime = ScriptedRuntime { command ->
            if (++calls == 2) CommandResult(1, "No space left on device") else hostShell(command)
        }
        val result = subject.writeFile(binder(runtime), "ws1", target.absolutePath, "y".repeat(200_000))

        assertTrue((result as FileOpResult.Failure).message.contains("No space left"))
        assertEquals("original", target.readText())
        assertEquals(2, calls)
    }

    @Test
    fun writingOverADirectoryFails() = runBlocking {
        val runtime = ScriptedRuntime(::hostShell)
        val result = subject.writeFile(binder(runtime), "ws1", tmp.root.absolutePath, "x")
        assertTrue(result is FileOpResult.Failure)
    }

    @Test
    fun editingRefusesBytesThatAreNotUtf8ButPreviewStillReads() = runBlocking {
        // LIN-AUD-003: 0xE9 alone is Latin-1, not UTF-8.
        val latin1 = java.util.Base64.getEncoder()
            .encodeToString(byteArrayOf('c'.code.toByte(), 0xE9.toByte()))
        val runtime = ScriptedRuntime { CommandResult(0, latin1) }
        val b = binder(runtime)

        val edit = subject.readTextForEditing(b, "ws1", "/p") as FileOpResult.Failure
        assertEquals(FileManager.EXIT_NOT_UTF8, edit.exitCode)
        assertEquals("c\uFFFD", (subject.readFile(b, "ws1", "/p") as FileOpResult.Ok).value)
    }

    // ── createDirectory ─────────────────────────────────────────────────────

    @Test
    fun createDirectoryDoesNotUseDashPSoAnExistingFolderIsNotClaimedAsCreated() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        subject.createDirectory(binder(runtime), "ws1", "/tmp/new")
        assertEquals("mkdir -- '/tmp/new'", runtime.commands.single())
    }

    @Test
    fun createDirectoryReportsTheGuestReasonOnFailure() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "mkdir: can't create directory 'x': File exists") }
        val failure = subject.createDirectory(binder(runtime), "ws1", "/tmp/x") as FileOpResult.Failure
        assertTrue(failure.message.contains("File exists"))
    }

    // ── delete ──────────────────────────────────────────────────────────────

    @Test
    fun deleteChecksExistenceFirstBecauseRmMinusFExitsZeroOnAMissingPath() = runBlocking {
        // The listing bug made every path wrong, and `rm -rf` on a wrong
        // path exits 0 — so the UI reported "Deleted" while nothing happened.
        val runtime = ScriptedRuntime { command ->
            if (command.startsWith("test ")) CommandResult(1, "") else CommandResult(0, "")
        }
        val result = subject.delete(binder(runtime), "ws1", "/tmp/gone")
        assertTrue(result is FileOpResult.Failure)
        assertTrue("commands: ${runtime.commands}", runtime.commands.none { it.startsWith("rm ") })
    }

    @Test
    fun deleteRunsRmWhenThePathExists() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        val result = subject.delete(binder(runtime), "ws1", "/tmp/f")
        assertTrue(result is FileOpResult.Ok)
        assertEquals("rm -rf -- '/tmp/f'", runtime.commands.last())
    }

    @Test
    fun deleteQuotesAndTerminatesOptionsForAFileNamedLikeAFlag() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        subject.delete(binder(runtime), "ws1", "/tmp/-rf")
        assertEquals("rm -rf -- '/tmp/-rf'", runtime.commands.last())
    }

    // ── rename ──────────────────────────────────────────────────────────────

    @Test
    fun renameRefusesToOverwriteAndConfirmsTheMoveHappened() = runBlocking {
        // busybox `mv -n` exits 0 when it declines, so exit status alone would
        // report a rename that silently did not occur.
        val runtime = ScriptedRuntime { command ->
            if (command.startsWith("test ")) CommandResult(0, "") else CommandResult(0, "")
        }
        val result = subject.rename(binder(runtime), "ws1", "/tmp/a", "/tmp/b")
        assertTrue("expected failure when the source still exists, got $result", result is FileOpResult.Failure)
        assertTrue(runtime.commands.any { it == "mv -n -- '/tmp/a' '/tmp/b'" })
    }

    @Test
    fun renameSucceedsWhenTheSourceIsGoneAfterwards() = runBlocking {
        val runtime = ScriptedRuntime { command ->
            if (command.startsWith("test ")) CommandResult(1, "") else CommandResult(0, "")
        }
        val result = subject.rename(binder(runtime), "ws1", "/tmp/a", "/tmp/b")
        assertTrue(result is FileOpResult.Ok)
    }

    // ── copy ────────────────────────────────────────────────────────────────

    @Test
    fun copyPinsTheGuestCommand() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        subject.copy(binder(runtime), "ws1", "/tmp/a", "/tmp/b")
        assertEquals("cp -r -- '/tmp/a' '/tmp/b'", runtime.commands.single())
    }

    // ── exists / getSize ────────────────────────────────────────────────────

    @Test
    fun existsAlsoMatchesADanglingSymlink() = runBlocking {
        // -e follows the link, so a dangling symlink would read as absent and
        // become undeletable through the UI.
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        assertTrue(subject.exists(binder(runtime), "ws1", "/tmp/link"))
        assertEquals("test -e '/tmp/link' -o -L '/tmp/link'", runtime.commands.single())
    }

    @Test
    fun existsIsFalseOnNonZeroExit() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "") }
        assertFalse(subject.exists(binder(runtime), "ws1", "/tmp/x"))
    }

    @Test
    fun getSizeUsesThePosixDuFlagsBusyboxAlsoHas() = runBlocking {
        // `du -sb` is GNU-only; busybox du has no -b, so the old command
        // failed outright on an Alpine rootfs.
        val runtime = ScriptedRuntime { CommandResult(0, "12\t/tmp/d") }
        val result = subject.getSize(binder(runtime), "ws1", "/tmp/d")
        assertEquals("du -sk -- '/tmp/d'", runtime.commands.single())
        assertEquals(12L * 1024, (result as FileOpResult.Ok).value)
    }

    @Test
    fun getSizeToleratesSpaceSeparatedDuOutput() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "  4 /tmp/d") }
        val result = subject.getSize(binder(runtime), "ws1", "/tmp/d")
        assertEquals(4L * 1024, (result as FileOpResult.Ok).value)
    }

    @Test
    fun getSizeFailsRatherThanReportingZeroBytes() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(1, "du: /x: Permission denied") }
        val result = subject.getSize(binder(runtime), "ws1", "/x")
        assertTrue(result is FileOpResult.Failure)
    }

    @Test
    fun getSizeFailsOnUnparseableOutputInsteadOfInventingANumber() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "not a number") }
        assertTrue(subject.getSize(binder(runtime), "ws1", "/x") is FileOpResult.Failure)
    }

    // ── cross-cutting ───────────────────────────────────────────────────────

    @Test
    fun everyPathBearingCommandTerminatesItsOptions() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        val b = binder(runtime)
        subject.listFiles(b, "ws1", "/p")
        subject.readFile(b, "ws1", "/p")
        subject.createDirectory(b, "ws1", "/p")
        subject.copy(b, "ws1", "/p", "/q")
        subject.rename(b, "ws1", "/p", "/q")
        val pathCommands = runtime.commands.filter { !it.startsWith("test ") }
        assertTrue("commands: $pathCommands", pathCommands.isNotEmpty())
        assertTrue(
            "every path-bearing command must pass -- : $pathCommands",
            pathCommands.all { it.contains(" -- ") }
        )
    }

    @Test
    fun noCommandInterpolatesAPathWithoutQuoting() = runBlocking {
        val runtime = ScriptedRuntime { CommandResult(0, "") }
        val b = binder(runtime)
        val nasty = "/tmp/a b;rm -rf /"
        subject.listFiles(b, "ws1", nasty)
        subject.readFile(b, "ws1", nasty)
        subject.copy(b, "ws1", nasty, nasty)
        assertTrue(
            "an unquoted path reached the shell: ${runtime.commands}",
            runtime.commands.none { it.contains("$nasty ") || it.endsWith(nasty) }
        )
        assertTrue(runtime.commands.all { it.contains("'$nasty'") })
    }

    /** [ContainerRuntime] that records commands and answers via [behavior]. */
    private class ScriptedRuntime(
        private val behavior: (command: String) -> CommandResult
    ) : ContainerRuntime {
        val commands = mutableListOf<String>()

        override suspend fun exec(workspaceId: String, rootfsPath: String, command: String): CommandResult {
            commands += command
            return behavior(command)
        }

        override suspend fun execWithInput(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            stdin: String
        ): CommandResult = exec(workspaceId, rootfsPath, command)

        override suspend fun execStreaming(
            workspaceId: String,
            rootfsPath: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = exec(workspaceId, rootfsPath, command)

        override suspend fun openTerminal(
        workspaceId: String,
        rootfsPath: String,
        terminalId: String,
        asRoot: Boolean
    ): PtySession = error("openTerminal not used in this test")

        override fun getTerminal(workspaceId: String, terminalId: String): PtySession? = null
        override fun isTerminalAlive(workspaceId: String, terminalId: String): Boolean = false
        override suspend fun closeTerminal(workspaceId: String, terminalId: String) = Unit
        override suspend fun closeWorkspaceSessions(workspaceId: String) = Unit
        override suspend fun startDaemon(workspaceId: String, rootfsPath: String, name: String, command: String) = false
        override suspend fun stopDaemon(workspaceId: String, name: String) = Unit
        override fun isDaemonAlive(workspaceId: String, name: String): Boolean = false
        override suspend fun stopAllDaemons(workspaceId: String) = Unit
        override suspend fun startupRecoverySweep(): RecoverySweepReport = RecoverySweepReport(0, 0, 0)
    }
}
