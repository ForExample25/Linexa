package com.fem.linexa.domain.packagemanager

import com.fem.linexa.domain.runtime.CommandExecutor
import com.fem.linexa.domain.runtime.CommandResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for the Alpine SSH-client install verification failure:
 * `apk add openssh-client` installs `openssh-client-default`, whose installed
 * database entry provides the virtual name `openssh-client`. The complete
 * installed-name set used for verification must therefore include virtual
 * provides, without weakening the "every declared package present" rule.
 */
class ApkProviderInstalledNamesTest {

    @Test
    fun `apk-tools 3 installedNames includes virtual provides`() = runBlocking {
        val executor = FakeExecutor { command ->
            assertEquals(
                "apk query --installed --format yaml --fields name,provides '*'",
                command
            )
            CommandResult(
                exitCode = 0,
                output = """
                    # 2 items
                    - name: openssh-client-default
                      provides: # 2 items
                        - openssh-client=10.3_p1-r2
                        - cmd:ssh=10.3_p1-r2
                    - name: alpine-base
                """.trimIndent()
            )
        }

        val names = ApkProvider().installedNames(executor, "ws")

        assertEquals(
            setOf("openssh-client-default", "openssh-client", "cmd:ssh", "alpine-base"),
            names
        )
    }

    @Test
    fun `apk-tools 2 falls back to info and still returns provides`() = runBlocking {
        val executor = FakeExecutor { command ->
            when {
                command.startsWith("apk query ") -> CommandResult(
                    exitCode = 1,
                    output = "apk: unrecognized option: fields\nUsage: apk [<OPTIONS>...] COMMAND"
                )
                command == "apk info -v" -> CommandResult(
                    exitCode = 0,
                    output = "openssh-client-default-10.3_p1-r2\nalpine-base-3.7.2-r1\n"
                )
                command.startsWith("apk info -v -P ") -> CommandResult(
                    exitCode = 0,
                    output = "openssh-client-default: openssh-client=10.3_p1-r2 cmd:ssh=10.3_p1-r2 \nalpine-base: \n"
                )
                else -> error("unexpected command: $command")
            }
        }

        val names = ApkProvider().installedNames(executor, "ws")

        assertEquals(
            setOf("openssh-client-default", "alpine-base", "openssh-client", "cmd:ssh"),
            names
        )
        assertTrue(
            "provides query must receive the installed real package names",
            executor.commands.contains("apk info -v -P openssh-client-default alpine-base")
        )
    }

    @Test
    fun `a failed provides query keeps the real names so missing packages stay absent`() = runBlocking {
        val executor = FakeExecutor { command ->
            when {
                command.startsWith("apk query ") -> CommandResult(
                    exitCode = 1,
                    output = "apk: unrecognized option: fields"
                )
                command == "apk info -v" -> CommandResult(
                    exitCode = 0,
                    output = "alpine-base-3.7.2-r1\n"
                )
                command.startsWith("apk info -v -P ") -> CommandResult(
                    exitCode = 1,
                    output = "ERROR: unable to read provides"
                )
                else -> error("unexpected command: $command")
            }
        }

        val names = ApkProvider().installedNames(executor, "ws")

        assertEquals(setOf("alpine-base"), names)
    }

    private class FakeExecutor(
        private val response: (String) -> CommandResult
    ) : CommandExecutor {
        val commands = mutableListOf<String>()

        override suspend fun execCommand(workspaceId: String, command: String): CommandResult {
            commands += command
            return response(command)
        }

        override suspend fun execCommandStreaming(
            workspaceId: String,
            command: String,
            timeoutSeconds: Long,
            onLine: (String) -> Unit
        ): CommandResult = error("streaming is not used by installedNames")
    }
}
