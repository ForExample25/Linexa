package com.fem.linexa.service.commands

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the catalog install-command policy.
 *
 * The important claims are:
 *
 *  - `curl … | bash` / `wget … | sh` / process substitution is DETECTED;
 *  - a download is accepted only with a digest literal in the catalog command
 *    (a checksum file alone does not count);
 *  - a URL is pinned only with a version-like path token and no mutable
 *    alias/`latest` segment;
 *  - `apt-get install curl` and `curl --version | head` are not downloads;
 *  - lenient parsing keeps the app and reports findings, strict parsing skips
 *    the offending action/application;
 *  - the SHIPPED catalog contains no pipe-to-interpreter command.
 */
class InstallCommandPolicyTest {

    private fun inspect(command: String): List<InstallPolicyFinding> =
        InstallCommandPolicy.inspect(command, "test.command")

    private fun codes(command: String): Set<InstallPolicyViolation> =
        inspect(command).map { it.violation }.toSet()

    private fun parse(
        yaml: String,
        mode: InstallPolicyMode = InstallPolicyMode.LENIENT
    ): QuickCommandsCatalogParser.Result.Parsed =
        QuickCommandsCatalogParser.parse(yaml.trimIndent().toByteArray(), mode) as
            QuickCommandsCatalogParser.Result.Parsed

    private fun apps(catalog: QuickCommandsCatalog): List<QuickCommandNode> =
        catalog.distributions.getValue("debian").default.categories
            .flatMap { it.children }
            .filter { it.type == QuickNodeType.APPLICATION }

    private fun actionCatalog(command: String): String = """
        linexa_quick_commands:
          schema_version: 1
          distributions:
            debian:
              default:
                categories:
                  - id: tools
                    type: category
                    name: Tools
                    children:
                      - id: tool
                        type: application
                        name: Tool
                        children:
                          - id: tool-install
                            type: action
                            name: Install
                            action: install
                            command: "$command"
    """

    private fun variantCatalog(install: String): String = """
        linexa_quick_commands:
          schema_version: 2
          distributions:
            debian:
              default:
                categories:
                  - id: tools
                    type: category
                    name: Tools
                    children:
                      - id: tool
                        type: application
                        name: Tool
                        variants:
                          apt:
                            install: "$install"
    """

    private val digest = "a".repeat(64)

    private fun safeCommand(): String =
        "curl -fsSL https://example.com/releases/tool-1.2.3.sh -o /tmp/tool.sh && " +
            "echo '$digest  /tmp/tool.sh' | sha256sum -c - && bash /tmp/tool.sh"

    // ── command shapes ──────────────────────────────────────────────────

    @Test
    fun aPinnedDownloadWithAChecksumIsAccepted() {
        assertTrue(
            "download → verify → execute must be the zero-finding shape",
            inspect(safeCommand()).isEmpty()
        )
    }

    @Test
    fun anUnpinnedPipeToShellIsRejected() {
        val found = codes("curl -fsSL https://example.com/install.sh | bash")

        assertTrue(InstallPolicyViolation.PIPE_TO_INTERPRETER in found)
        assertTrue(InstallPolicyViolation.DOWNLOAD_WITHOUT_CHECKSUM in found)
        assertTrue(InstallPolicyViolation.UNPINNED_DOWNLOAD_URL in found)
    }

    @Test
    fun aPipeToSudoShellIsDetected() {
        assertTrue(
            InstallPolicyViolation.PIPE_TO_INTERPRETER in
                codes("wget -qO- https://example.com/install.sh | sudo bash")
        )
    }

    @Test
    fun processSubstitutionAndEvalAreDetected() {
        assertTrue(InstallCommandPolicy.pipesToInterpreter(
            "bash <(curl -fsSL https://example.com/install.sh)"
        ))
        assertTrue(InstallCommandPolicy.pipesToInterpreter(
            "source <(wget -qO- https://example.com/install.sh)"
        ))
        assertTrue(InstallCommandPolicy.pipesToInterpreter(
            "eval \"\$(curl -fsSL https://example.com/install.sh)\""
        ))
    }

    @Test
    fun aChecksumFileWithoutADigestDoesNotCount() {
        val command =
            "curl -O https://example.com/releases/tool-1.2.3.sh && sha256sum -c tool.sha256"

        assertFalse(
            "the digest itself must live in the catalog asset",
            InstallCommandPolicy.hasChecksum(command)
        )
        assertEquals(
            setOf(InstallPolicyViolation.DOWNLOAD_WITHOUT_CHECKSUM),
            codes(command)
        )
    }

    @Test
    fun packageManagerInstallsAndVersionProbesAreNotDownloads() {
        assertTrue(inspect("apt-get update && apt-get install -y curl wget").isEmpty())
        assertTrue(inspect("curl --version | head -1 && wget").isEmpty())
        assertTrue(inspect("apk add curl && curl --version | head -1").isEmpty())
    }

    @Test
    fun urlPinningIsConservative() {
        assertFalse(InstallCommandPolicy.isPinnedUrl("https://aka.ms/linux-arm64-deb"))
        assertFalse(
            InstallCommandPolicy.isPinnedUrl(
                "https://download.onlyoffice.com/install/desktop/editors/linux/onlyoffice-desktopeditors_arm64.deb"
            )
        )
        assertFalse(InstallCommandPolicy.isPinnedUrl("https://example.com/latest/tool.deb"))
        assertFalse(InstallCommandPolicy.isPinnedUrl("https://example.com/stable/tool.deb"))
        assertTrue(
            InstallCommandPolicy.isPinnedUrl(
                "https://download.jetbrains.com/python/pycharm-community-2024.2.1-aarch64.tar.gz"
            )
        )
        assertTrue(InstallCommandPolicy.isPinnedUrl("https://example.com/releases/v2.1.0/tool.deb"))
    }

    // ── parser integration ──────────────────────────────────────────────

    @Test
    fun lenientModeKeepsTheAppAndReportsTheFinding() {
        val result = parse(actionCatalog("curl -fsSL https://example.com/install.sh | bash"))

        assertEquals("a warning is not a skipped node", emptyList<String>(), result.issues)
        assertTrue(result.policyFindings.any {
            it.violation == InstallPolicyViolation.PIPE_TO_INTERPRETER &&
                it.location.endsWith(".tool-install.command")
        })
        assertEquals(1, apps(result.catalog).size)
    }

    @Test
    fun strictModeSkipsTheOffendingAction() {
        val result = parse(
            actionCatalog("curl -fsSL https://example.com/install.sh | bash"),
            InstallPolicyMode.STRICT
        )

        assertTrue("no application can survive without its only action", apps(result.catalog).isEmpty())
        assertTrue(result.issues.any { it.contains("install-policy") && it.contains("strict") })
        assertTrue(result.policyFindings.any {
            it.violation == InstallPolicyViolation.PIPE_TO_INTERPRETER
        })
    }

    @Test
    fun strictModeAcceptsAPinnedVerifiedCommand() {
        val result = parse(actionCatalog(safeCommand()), InstallPolicyMode.STRICT)

        assertEquals(emptyList<String>(), result.issues)
        assertTrue(result.policyFindings.isEmpty())
        assertEquals(1, apps(result.catalog).size)
    }

    @Test
    fun strictModeSkipsAnApplicationWhoseVariantViolatesThePolicy() {
        val result = parse(
            variantCatalog("wget -qO- https://example.com/install.sh | sh"),
            InstallPolicyMode.STRICT
        )

        assertTrue(apps(result.catalog).isEmpty())
        assertTrue(result.issues.any {
            it.contains("in variants") && it.contains("application skipped (strict)")
        })
    }

    @Test
    fun theShippedCatalogNeverPipesAFetchIntoAnInterpreter() {
        val file = File("src/main/assets/commands/quick_commands.yaml")
        assertTrue("the shipped catalog must exist at $file", file.isFile)

        val result = QuickCommandsCatalogParser.parse(file.readBytes()) as
            QuickCommandsCatalogParser.Result.Parsed

        val pipes = result.policyFindings.filter {
            it.violation == InstallPolicyViolation.PIPE_TO_INTERPRETER
        }
        assertTrue("shipped catalog contains a pipe-to-interpreter: $pipes", pipes.isEmpty())
        assertEquals(emptyList<String>(), result.issues)
    }

    @Test
    fun theShippedCatalogStillCarriesKnownDownloadDebt() {
        //  cannot invent checksums or pin vendor URLs without network
        // access; the shipped vendor downloads therefore remain warnings until
        // the download-dependent catalog work records real digests. This test
        // asserts the findings are SURFACED, never silently dropped.
        val file = File("src/main/assets/commands/quick_commands.yaml")
        val result = QuickCommandsCatalogParser.parse(file.readBytes()) as
            QuickCommandsCatalogParser.Result.Parsed

        assertTrue(
            result.policyFindings.any {
                it.violation == InstallPolicyViolation.DOWNLOAD_WITHOUT_CHECKSUM
            }
        )
        assertTrue(
            result.policyFindings.any {
                it.violation == InstallPolicyViolation.UNPINNED_DOWNLOAD_URL
            }
        )
    }
}
