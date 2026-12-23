package com.fem.linexa.domain.launcher

import com.fem.linexa.service.runtime.bootstrap.BootstrapManager
import com.fem.linexa.service.runtime.container.root.RootExecProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the launch profile is the boundary between trusted catalog text and
 * user-supplied cwd/env/args. These tests pin the three properties the
 * security review cares about:
 *
 *  - a profile round-trips through workspace attributes without losing a
 *    field (including empty env values and empty args);
 *  - every user value is shell-quoted, host-owned env names are dropped, and
 *    a `..` cwd is refused before any terminal opens;
 *  - an app env key is the exact key shape the repository seals at rest.
 */
class AppLaunchProfileTest {

    private val appId = "builtin:claude-code"

    private fun app(
        id: String = appId,
        launchCommand: String? = "claude",
        launchAsRoot: Boolean = false
    ) = LauncherApp(
        id = id,
        name = "Claude Code",
        description = null,
        iconKey = null,
        category = null,
        launchCommand = launchCommand,
        installCommand = "npm install -g @anthropic-ai/claude-code",
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = listOf("claude"),
        launchAsRoot = launchAsRoot
    )

    @Test
    fun anAttributeRoundTripPreservesEveryField() {
        val profile = AppLaunchProfile(
            cwd = "~/work",
            env = mapOf("ANTHROPIC_API_KEY" to "sk-test", "EMPTY" to ""),
            args = listOf("--model", "a b", "'", ""),
            asRoot = true
        )

        val attributes = AppLaunchProfile.applyTo(emptyMap(), appId, profile)

        assertEquals(profile, AppLaunchProfile.fromAttributes(attributes, appId))
        assertEquals("terminal", attributes[AppLaunchProfile.launchAttributeKey(appId, "mode")])
        assertEquals("sk-test", attributes[AppLaunchProfile.envAttributeKey(appId, "ANTHROPIC_API_KEY")])
    }

    @Test
    fun keepSessionAliveIsStoredAndCarriedIntoTheResolution() {
        val profile = AppLaunchProfile(keepSessionAlive = true)
        val attributes = AppLaunchProfile.applyTo(emptyMap(), appId, profile)

        assertEquals(
            "true",
            attributes[AppLaunchProfile.launchAttributeKey(appId, "keepSessionAlive")]
        )
        assertEquals(true, AppLaunchProfile.fromAttributes(attributes, appId).keepSessionAlive)
        assertEquals(
            true,
            (AppLaunchProfile.resolve(app(), profile) as AppLaunchProfile.Resolution.Ready)
                .keepSessionAlive
        )
    }

    @Test
    fun keepSessionAliveIsOffByDefaultAndRemovedWhenTurnedOff() {
        assertEquals(false, AppLaunchProfile.fromAttributes(emptyMap(), appId).keepSessionAlive)

        val on = AppLaunchProfile.applyTo(
            emptyMap(),
            appId,
            AppLaunchProfile(keepSessionAlive = true)
        )
        val off = AppLaunchProfile.applyTo(on, appId, AppLaunchProfile(keepSessionAlive = false))

        assertFalse(off.containsKey(AppLaunchProfile.launchAttributeKey(appId, "keepSessionAlive")))
        assertEquals(false, AppLaunchProfile.fromAttributes(off, appId).keepSessionAlive)
    }

    @Test
    fun applyToReplacesOnlyThisAppsProfileAndKeepsUnrelatedAttributes() {
        val base = mapOf(
            "feature.storage" to "true",
            "app.other.env.TOKEN" to "keep-me",
            AppLaunchProfile.launchAttributeKey(appId, "cwd") to "~/old",
            AppLaunchProfile.launchAttributeKey(appId, "args") to "[\"old\"]",
            AppLaunchProfile.envAttributeKey(appId, "OLD") to "old-secret"
        )

        val updated = AppLaunchProfile.applyTo(
            base,
            appId,
            AppLaunchProfile(cwd = "~/new", env = mapOf("NEW" to "new-secret"))
        )

        assertEquals("true", updated["feature.storage"])
        assertEquals("keep-me", updated["app.other.env.TOKEN"])
        assertEquals("~/new", updated[AppLaunchProfile.launchAttributeKey(appId, "cwd")])
        assertFalse(updated.containsKey(AppLaunchProfile.launchAttributeKey(appId, "args")))
        assertFalse(updated.containsKey(AppLaunchProfile.envAttributeKey(appId, "OLD")))
        assertEquals("new-secret", updated[AppLaunchProfile.envAttributeKey(appId, "NEW")])
    }

    @Test
    fun onlyEnvAttributesMatchTheSecretKeyPattern() {
        assertTrue(AppLaunchProfile.isEnvAttributeKey("app.builtin:claude-code.env.ANTHROPIC_API_KEY"))
        assertTrue(AppLaunchProfile.isEnvAttributeKey("app.builtin:claude-code.env._PRIVATE"))

        assertFalse(AppLaunchProfile.isEnvAttributeKey(AppLaunchProfile.launchAttributeKey(appId, "cwd")))
        assertFalse(AppLaunchProfile.isEnvAttributeKey("app.builtin:claude-code.env.BAD-NAME"))
        assertFalse(AppLaunchProfile.isEnvAttributeKey("app.builtin:claude-code.env.KEY.unreadable"))
        assertFalse(AppLaunchProfile.isEnvAttributeKey("app.pending"))
    }

    @Test
    fun aPlainProfileLeavesTheCatalogCommandUntouched() {
        val resolved = AppLaunchProfile.resolve(app(), AppLaunchProfile())

        assertEquals(
            AppLaunchProfile.Resolution.Ready(
                command = "claude",
                asRoot = false,
                cwd = null,
                env = emptyMap(),
                args = emptyList(),
                keepSessionAlive = false
            ),
            resolved
        )
    }

    @Test
    fun cwdEnvAndArgsAreComposedAndQuoted() {
        val profile = AppLaunchProfile(
            cwd = "~/work dir",
            env = mapOf("TOKEN" to "a b", "EMPTY" to ""),
            args = listOf("--flag", "x'y")
        )

        val resolved = AppLaunchProfile.resolve(app(), profile) as AppLaunchProfile.Resolution.Ready

        assertEquals(
            "cd \"\$HOME\"/'work dir' && " +
                "export EMPTY='' TOKEN='a b' && " +
                "claude '--flag' 'x'\\''y'",
            resolved.command
        )
    }

    @Test
    fun tildeExpandsOnlyForTheHomePrefixAndOtherPathsStayLiteral() {
        fun command(cwd: String): String =
            (AppLaunchProfile.resolve(app(), AppLaunchProfile(cwd = cwd)) as
                AppLaunchProfile.Resolution.Ready).command

        assertEquals("cd \"\$HOME\" && claude", command("~"))
        assertEquals("cd \"\$HOME\" && claude", command("~/"))
        assertEquals("cd \"\$HOME/projects/claude-code\" && claude", command("~/projects/claude-code"))
        assertEquals("cd \"\$HOME\"/'a\$b' && claude", command("~/a\$b"))
        assertEquals("cd '/opt/tools' && claude", command("/opt/tools"))
    }

    @Test
    fun escapeAndMalformedCwdAreRefused() {
        for (cwd in listOf(
            "../../etc",
            "/tmp/../etc",
            "relative/path",
            "~other/x",
            "/tmp/\n",
            "/tmp/\\escape"
        )) {
            val resolved = AppLaunchProfile.resolve(app(), AppLaunchProfile(cwd = cwd))
            assertTrue("cwd must be refused: $cwd", resolved is AppLaunchProfile.Resolution.Invalid)
        }
    }

    @Test
    fun hostOwnedEnvironmentNamesAreDropped() {
        val resolved = AppLaunchProfile.resolve(
            app(),
            AppLaunchProfile(
                env = mapOf(
                    "PATH" to "/evil",
                    "HOME" to "/evil",
                    "LD_PRELOAD" to "/evil.so",
                    "PROOT_LOADER" to "/evil",
                    "SAFE_VALUE" to "ok"
                )
            )
        ) as AppLaunchProfile.Resolution.Ready

        assertEquals(mapOf("SAFE_VALUE" to "ok"), resolved.env)
        assertEquals("export SAFE_VALUE='ok' && claude", resolved.command)
    }

    @Test
    fun invalidEnvironmentNamesAndNulValuesAreDropped() {
        val resolved = AppLaunchProfile.resolve(
            app(),
            AppLaunchProfile(
                env = mapOf(
                    "BAD-NAME" to "x",
                    "_OK1" to "ok",
                    "NUL_VALUE" to "a\u0000b"
                )
            )
        ) as AppLaunchProfile.Resolution.Ready

        assertEquals(mapOf("_OK1" to "ok"), resolved.env)
        assertEquals("export _OK1='ok' && claude", resolved.command)
    }

    @Test
    fun anArgumentWithNulIsRefused() {
        val resolved = AppLaunchProfile.resolve(
            app(),
            AppLaunchProfile(args = listOf("a\u0000b"))
        )

        assertTrue(resolved is AppLaunchProfile.Resolution.Invalid)
    }

    @Test
    fun asRootIsAdditiveOnly() {
        assertTrue(
            (AppLaunchProfile.resolve(app(launchAsRoot = true), AppLaunchProfile(asRoot = false)) as
                AppLaunchProfile.Resolution.Ready).asRoot
        )
        assertTrue(
            (AppLaunchProfile.resolve(app(launchAsRoot = false), AppLaunchProfile(asRoot = true)) as
                AppLaunchProfile.Resolution.Ready).asRoot
        )
        assertFalse(
            (AppLaunchProfile.resolve(app(launchAsRoot = false), AppLaunchProfile()) as
                AppLaunchProfile.Resolution.Ready).asRoot
        )
    }

    @Test
    fun theIsolatedChoiceCreatesTheFolderAndOverridesTheStoredCwd() {
        val resolved = AppLaunchProfile.resolve(
            app(),
            AppLaunchProfile(cwd = "~/somewhere-else"),
            isolatedWorkingDirectory = true
        ) as AppLaunchProfile.Resolution.Ready

        assertEquals(
            "mkdir -p \"\$HOME/projects/claude-code\" && " +
                "cd \"\$HOME/projects/claude-code\" && claude",
            resolved.command
        )
        assertEquals("~/projects/claude-code", resolved.cwd)
    }

    @Test
    fun noCatalogCommandMeansNoCommandEvenWithArgs() {
        val resolved = AppLaunchProfile.resolve(
            app(launchCommand = null),
            AppLaunchProfile(args = listOf("--help"))
        )

        assertEquals(AppLaunchProfile.Resolution.NoCommand, resolved)
    }

    @Test
    fun anUnreadableEnvSecretIsOmittedInsteadOfExportedEmpty() {
        val attributes = mapOf(
            AppLaunchProfile.envAttributeKey(appId, "TOKEN") to "",
            AppLaunchProfile.envAttributeKey(appId, "TOKEN") + ".unreadable" to "true",
            AppLaunchProfile.envAttributeKey(appId, "PLAIN") to "ok"
        )

        val profile = AppLaunchProfile.fromAttributes(attributes, appId)
        val resolved = AppLaunchProfile.resolve(app(), profile) as AppLaunchProfile.Resolution.Ready

        assertEquals(mapOf("PLAIN" to "ok"), profile.env)
        assertEquals("export PLAIN='ok' && claude", resolved.command)
    }

    @Test
    fun corruptArgsJsonNeverBecomesShellText() {
        val attributes = mapOf(
            AppLaunchProfile.launchAttributeKey(appId, "args") to "not-json; rm -rf /"
        )

        val profile = AppLaunchProfile.fromAttributes(attributes, appId)
        val resolved = AppLaunchProfile.resolve(app(), profile) as AppLaunchProfile.Resolution.Ready

        assertEquals(emptyList<String>(), profile.args)
        assertEquals("claude", resolved.command)
    }

    @Test
    fun anUnknownStoredModeFallsBackToTerminal() {
        val attributes = mapOf(
            AppLaunchProfile.launchAttributeKey(appId, "mode") to "desktop"
        )

        assertEquals(LaunchMode.TERMINAL, AppLaunchProfile.fromAttributes(attributes, appId).mode)
    }

    @Test
    fun applyToDoesNotWriteInvalidEnvNames() {
        val attributes = AppLaunchProfile.applyTo(
            emptyMap(),
            appId,
            AppLaunchProfile(env = mapOf("BAD-NAME" to "x", "_OK" to "y"))
        )

        assertFalse(attributes.containsKey(AppLaunchProfile.envAttributeKey(appId, "BAD-NAME")))
        assertEquals("y", attributes[AppLaunchProfile.envAttributeKey(appId, "_OK")])
    }

    @Test
    fun shellQuoteMatchesTheRootBridgeAlgorithm() {
        val values = listOf("", "abc", "a b", "a'b", "a\nb", "\$HOME", ";rm -rf /", "--flag")
        for (value in values) {
            assertEquals(
                "quote mismatch for <$value>",
                RootExecProtocol.shellQuoteAlways(value),
                AppLaunchProfile.shellQuote(value)
            )
        }
    }

    @Test
    fun protectedEnvKeysStayInLockstepWithTheBootstrapFilter() {
        assertEquals(BootstrapManager.HOST_ENV_KEYS, AppLaunchProfile.PROTECTED_ENV_KEYS)
    }
}
