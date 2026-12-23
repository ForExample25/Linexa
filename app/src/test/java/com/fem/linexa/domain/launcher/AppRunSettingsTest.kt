package com.fem.linexa.domain.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the run-settings rules, the editor's value-free snapshot and the
 * attribute write path.
 *
 * These tests are the security contract the form relies on: one argument per
 * line is data (never shell text), protected env names cannot be written, a
 * cwd cannot climb out of the guest, and a save never drops — or exposes — a
 * stored env value.
 */
class AppRunSettingsTest {

    private val app = LauncherApp(
        id = "builtin:python",
        name = "Python 3",
        description = null,
        iconKey = "terminal",
        category = null,
        launchCommand = "python3",
        installCommand = null,
        removeCommand = null,
        verificationPackages = emptyList(),
        verificationExecutables = emptyList(),
        launchAsRoot = false
    )

    private val envPrefix = "app.builtin:python.env."
    private val launchPrefix = "app.builtin:python.launch."

    // ── args ────────────────────────────────────────────────────────────────

    @Test
    fun `one line is one literal argument`() {
        assertEquals(
            listOf("--flag", "two words", "\"quoted\"", "'single'"),
            AppRunSettingsRules.parseArgs(
                "--flag\n\n  two words  \r\n\"quoted\"\n'single'\n"
            )
        )
    }

    @Test
    fun `an empty args field means no extra args`() {
        assertEquals(emptyList<String>(), AppRunSettingsRules.parseArgs(""))
        assertEquals(emptyList<String>(), AppRunSettingsRules.parseArgs("\n \n\t\n"))
    }

    @Test
    fun `args round-trip through the stored attribute`() {
        val attributes = AppLaunchProfile.applyEditorChanges(
            attributes = emptyMap(),
            appId = app.id,
            draft = AppRunSettingsDraft(argsText = "--port\n8080"),
            keepSessionAlive = false
        )
        assertEquals(
            listOf("--port", "8080"),
            AppLaunchProfile.fromAttributes(attributes, app.id).args
        )
        assertEquals(
            "--port\n8080",
            AppRunSettings.fromAttributes(attributes, app.id).argsText
        )
    }

    // ── cwd ─────────────────────────────────────────────────────────────────

    @Test
    fun `cwd accepts tilde and absolute guest paths`() {
        for (path in listOf("~", "~/", "~/projects/python", "/root", "/home/user/x")) {
            assertNull("expected '$path' to be accepted", AppRunSettingsRules.cwdProblem(path))
        }
    }

    @Test
    fun `cwd rejects relative paths and parent segments`() {
        assertEquals(
            CwdProblem.NOT_ABSOLUTE,
            AppRunSettingsRules.cwdProblem("projects/python")
        )
        assertEquals(
            CwdProblem.NOT_ABSOLUTE,
            AppRunSettingsRules.cwdProblem("./x")
        )
        assertEquals(
            CwdProblem.PARENT_SEGMENT,
            AppRunSettingsRules.cwdProblem("~/../etc")
        )
        assertEquals(
            CwdProblem.PARENT_SEGMENT,
            AppRunSettingsRules.cwdProblem("/a/../../b")
        )
    }

    @Test
    fun `cwd rejects control characters and overlong paths`() {
        assertEquals(
            CwdProblem.CONTROL_CHARACTER,
            AppRunSettingsRules.cwdProblem("~/a\nb")
        )
        assertEquals(
            CwdProblem.CONTROL_CHARACTER,
            AppRunSettingsRules.cwdProblem("/a\\b")
        )
        assertEquals(
            CwdProblem.TOO_LONG,
            AppRunSettingsRules.cwdProblem("/" + "a".repeat(AppRunSettingsRules.MAX_CWD_LENGTH))
        )
        // The legacy message form delegates to the same rules.
        assertEquals("Launch folder must not contain ..", AppLaunchProfile.validateCwd("~/../x"))
    }

    // ── env names and values ────────────────────────────────────────────────

    @Test
    fun `env names follow the POSIX assignment shape`() {
        assertNull(AppRunSettingsRules.envNameProblem("API_TOKEN", emptyList()))
        assertNull(AppRunSettingsRules.envNameProblem("_private", emptyList()))
        assertEquals(
            EnvNameProblem.INVALID,
            AppRunSettingsRules.envNameProblem("1BAD", emptyList())
        )
        assertEquals(
            EnvNameProblem.INVALID,
            AppRunSettingsRules.envNameProblem("BAD-NAME", emptyList())
        )
        assertEquals(
            EnvNameProblem.EMPTY,
            AppRunSettingsRules.envNameProblem("", emptyList())
        )
    }

    @Test
    fun `host owned names are never injectable`() {
        assertTrue("PATH" in AppLaunchProfile.PROTECTED_ENV_KEYS)
        assertEquals(
            EnvNameProblem.PROTECTED,
            AppRunSettingsRules.envNameProblem("PATH", emptyList())
        )
        assertEquals(
            EnvNameProblem.PROTECTED,
            AppRunSettingsRules.envNameProblem("LD_PRELOAD", emptyList())
        )
        assertEquals(
            EnvNameProblem.DUPLICATE,
            AppRunSettingsRules.envNameProblem("API_TOKEN", listOf("API_TOKEN"))
        )
    }

    @Test
    fun `an empty or NUL value is refused`() {
        assertEquals(EnvValueProblem.EMPTY, AppRunSettingsRules.envValueProblem(""))
        assertEquals(
            EnvValueProblem.CONTROL_CHARACTER,
            AppRunSettingsRules.envValueProblem("a\u0000b")
        )
        assertNull(AppRunSettingsRules.envValueProblem("a b"))
    }

    // ── attribute writes ────────────────────────────────────────────────────

    @Test
    fun `a save writes the non-secret fields and leaves other apps alone`() {
        val attributes = mapOf(
            "unrelated.key" to "keep",
            "app.other.launch.cwd" to "/elsewhere",
            "app.builtin:python.launch.cwd" to "/old"
        )
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = attributes,
            appId = app.id,
            draft = AppRunSettingsDraft(
                cwd = "~/projects/python",
                argsText = "--flag",
                asRoot = true,
                envWrites = mapOf("API_TOKEN" to "value")
            ),
            keepSessionAlive = true
        )
        assertEquals("keep", out["unrelated.key"])
        assertEquals("/elsewhere", out["app.other.launch.cwd"])
        assertEquals("~/projects/python", out[launchPrefix + "cwd"])
        assertEquals("true", out[launchPrefix + "asRoot"])
        assertEquals("true", out[launchPrefix + "keepSessionAlive"])
        assertEquals("terminal", out[launchPrefix + "mode"])
        assertEquals("value", out[envPrefix + "API_TOKEN"])
        assertTrue(out[launchPrefix + "args"]!!.contains("--flag"))
    }

    @Test
    fun `an empty save clears stale launch keys but keeps unrelated ones`() {
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = mapOf(
                launchPrefix + "cwd" to "~/old",
                launchPrefix + "asRoot" to "true",
                launchPrefix + "args" to "[\"old\"]"
            ),
            appId = app.id,
            draft = AppRunSettingsDraft(),
            keepSessionAlive = false
        )
        assertFalse(out.containsKey(launchPrefix + "cwd"))
        assertFalse(out.containsKey(launchPrefix + "asRoot"))
        assertFalse(out.containsKey(launchPrefix + "args"))
        assertFalse(out.containsKey(launchPrefix + "keepSessionAlive"))
        assertEquals("terminal", out[launchPrefix + "mode"])
    }

    @Test
    fun `a save preserves a stored value the editor never read`() {
        val attributes = mapOf(
            envPrefix + "API_TOKEN" to "stored-secret",
            envPrefix + "OLD" to "",
            envPrefix + "OLD.unreadable" to "true"
        )
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = attributes,
            appId = app.id,
            draft = AppRunSettingsDraft(cwd = "~/work"),
            keepSessionAlive = true
        )
        assertEquals("stored-secret", out[envPrefix + "API_TOKEN"])
        assertEquals("", out[envPrefix + "OLD"])
        assertEquals("true", out[envPrefix + "OLD.unreadable"])
    }

    @Test
    fun `removing a name removes its value and unreadable marker`() {
        val attributes = mapOf(
            envPrefix + "OLD" to "",
            envPrefix + "OLD.unreadable" to "true",
            envPrefix + "KEEP" to "v"
        )
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = attributes,
            appId = app.id,
            draft = AppRunSettingsDraft(envRemovals = setOf("OLD")),
            keepSessionAlive = false
        )
        assertFalse(out.containsKey(envPrefix + "OLD"))
        assertFalse(out.containsKey(envPrefix + "OLD.unreadable"))
        assertEquals("v", out[envPrefix + "KEEP"])
    }

    @Test
    fun `a write replaces an unreadable ciphertext and clears its marker`() {
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = mapOf(
                envPrefix + "API_TOKEN" to "",
                envPrefix + "API_TOKEN.unreadable" to "true"
            ),
            appId = app.id,
            draft = AppRunSettingsDraft(envWrites = mapOf("API_TOKEN" to "new")),
            keepSessionAlive = false
        )
        assertEquals("new", out[envPrefix + "API_TOKEN"])
        assertFalse(out.containsKey(envPrefix + "API_TOKEN.unreadable"))
    }

    @Test
    fun `invalid and protected env writes are dropped by the write path`() {
        val out = AppLaunchProfile.applyEditorChanges(
            attributes = emptyMap(),
            appId = app.id,
            draft = AppRunSettingsDraft(
                envWrites = mapOf(
                    "PATH" to "/evil",
                    "BAD-NAME" to "x",
                    "EMPTY" to "",
                    "OK" to "v"
                )
            ),
            keepSessionAlive = false
        )
        assertFalse(out.containsKey(envPrefix + "PATH"))
        assertFalse(out.containsKey(envPrefix + "BAD-NAME"))
        assertFalse(out.containsKey(envPrefix + "EMPTY"))
        assertEquals("v", out[envPrefix + "OK"])
    }

    @Test
    fun `reset clears the app profile and env but not another app`() {
        val out = AppLaunchProfile.clearProfile(
            mapOf(
                launchPrefix + "cwd" to "~/x",
                launchPrefix + "keepSessionAlive" to "true",
                envPrefix + "API_TOKEN" to "v",
                envPrefix + "OLD.unreadable" to "true",
                "app.other.launch.cwd" to "/kept"
            ),
            app.id
        )
        assertFalse(out.keys.any { it.startsWith(launchPrefix) })
        assertFalse(out.keys.any { it.startsWith(envPrefix) })
        assertEquals("/kept", out["app.other.launch.cwd"])
    }

    @Test
    fun `the tmux toggle writer preserves every env value`() {
        val attributes = mapOf(
            envPrefix + "API_TOKEN" to "stored-secret",
            envPrefix + "OLD" to "",
            envPrefix + "OLD.unreadable" to "true"
        )
        val on = AppLaunchProfile.withKeepSessionAlive(attributes, app.id, true)
        assertEquals("true", on[launchPrefix + "keepSessionAlive"])
        assertEquals("stored-secret", on[envPrefix + "API_TOKEN"])
        assertEquals("true", on[envPrefix + "OLD.unreadable"])
        val off = AppLaunchProfile.withKeepSessionAlive(on, app.id, false)
        assertFalse(off.containsKey(launchPrefix + "keepSessionAlive"))
        assertEquals("stored-secret", off[envPrefix + "API_TOKEN"])
    }

    // ── snapshot and launch resolution ──────────────────────────────────────

    @Test
    fun `the editor snapshot contains names but never values`() {
        val attributes = mapOf(
            launchPrefix + "cwd" to "~/work",
            launchPrefix + "args" to "[\"--flag\"]",
            launchPrefix + "asRoot" to "true",
            envPrefix + "API_TOKEN" to "s3cr3t",
            envPrefix + "OLD" to "",
            envPrefix + "OLD.unreadable" to "true",
            envPrefix + "KEEP" to "another-secret"
        )
        val snapshot = AppRunSettings.fromAttributes(attributes, app.id)
        assertEquals(listOf("API_TOKEN", "KEEP", "OLD"), snapshot.envNames)
        assertEquals(setOf("OLD"), snapshot.unreadableEnvNames)
        assertEquals("~/work", snapshot.cwd)
        assertEquals("--flag", snapshot.argsText)
        assertTrue(snapshot.asRoot)
        assertFalse(snapshot.toString().contains("s3cr3t"))
        assertFalse(snapshot.toString().contains("another-secret"))
    }

    @Test
    fun `a saved profile is applied as quoted data at resolution`() {
        val attributes = AppLaunchProfile.applyEditorChanges(
            attributes = emptyMap(),
            appId = app.id,
            draft = AppRunSettingsDraft(
                cwd = "~/work dir",
                argsText = "--msg\nhello world\n$(touch /tmp/pwned)",
                asRoot = true,
                envWrites = mapOf("API_TOKEN" to "a b")
            ),
            keepSessionAlive = false
        )
        val profile = AppLaunchProfile.fromAttributes(attributes, app.id)
        val resolved = AppLaunchProfile.resolve(app, profile)
        assertTrue("expected Ready, got $resolved", resolved is AppLaunchProfile.Resolution.Ready)
        val ready = resolved as AppLaunchProfile.Resolution.Ready
        assertEquals(
            "cd \"\$HOME\"/'work dir' && export API_TOKEN='a b' && " +
                "python3 '--msg' 'hello world' '$(touch /tmp/pwned)'",
            ready.command
        )
        assertTrue(ready.asRoot)
        assertEquals("~/work dir", ready.cwd)
        assertEquals(mapOf("API_TOKEN" to "a b"), ready.env)
    }
}
