package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * the one host-side, read-only inspector of a dpkg database.
 *
 * It was extracted verbatim from [DpkgRecoveryCoordinator] so the lifecycle
 * adapter ([DpkgRecoveryService]) can report the package database's condition
 * **without running a guest command**. It only reads files under the rootfs
 * through [RootfsFileObserver.resolveHostPath], which refuses symlinks and
 * paths that escape the tree; a missing or unreadable file is a finding, not
 * an exception.
 *
 * It never decides to repair. [proposedCommands] and [repairPrecondition] are
 * the same conservative policy the coordinator already used:
 *
 *  - a half-installed package needs reinstall, never `dpkg --configure -a`;
 *  - an unreadable status database is never repaired automatically;
 *  - the only automatic repair under consideration is
 *    `dpkg --configure -a`.
 */
object DpkgDatabaseInspector {

    data class Inspection(
        val healthy: Boolean,
        val findings: List<String>,
        val halfInstalled: Boolean,
        val pendingTriggers: Boolean,
        val statusUnreadable: Boolean,
        val updatesPending: Boolean
    )

    /**
     * True when the rootfs has a dpkg state directory. This is the
     * host-side backend signal: Alpine/APK rootfs trees have no
     * `var/lib/dpkg`, so the DPKG coordinator must not be invoked there.
     */
    fun hasDpkgDatabase(rootfs: File): Boolean {
        val path = RootfsFileObserver.resolveHostPath(rootfs, "var/lib/dpkg")
            ?: return false
        return !Files.isSymbolicLink(path) &&
            Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    }

    fun inspect(rootfs: File): Inspection {
        val findings = mutableListOf<String>()
        val status = RootfsFileObserver.resolveHostPath(rootfs, DpkgOwnershipIndex.STATUS_PATH)
        if (status == null ||
            !Files.isRegularFile(status, LinkOption.NOFOLLOW_LINKS)
        ) {
            return Inspection(
                healthy = false,
                findings = listOf("dpkg status database is missing or not a regular file"),
                halfInstalled = true,
                pendingTriggers = false,
                statusUnreadable = true,
                updatesPending = false
            )
        }
        val text = try {
            String(Files.readAllBytes(status), Charsets.UTF_8)
        } catch (e: Exception) {
            return Inspection(
                healthy = false,
                findings = listOf("dpkg status database cannot be read: ${e.message}"),
                halfInstalled = true,
                pendingTriggers = false,
                statusUnreadable = true,
                updatesPending = false
            )
        }
        var halfInstalled = false
        var pendingTriggers = false
        text.lineSequence().forEach { line ->
            when {
                line.startsWith("Status:") -> {
                    val value = line.substringAfter(':').trim()
                    if (value.contains("half-installed")) {
                        halfInstalled = true
                        findings += "package in half-installed state: $value"
                    }
                    if (value.contains("half-configured") || value.contains("unpacked")) {
                        findings += "package is not fully configured: $value"
                    }
                }
                line.startsWith("Triggers-Pending:") ||
                    line.startsWith("Triggers-Awaited:") -> {
                    val value = line.substringAfter(':').trim()
                    if (value.isNotEmpty()) {
                        pendingTriggers = true
                        findings += "package has pending triggers: ${line.substringBefore(':')}"
                    }
                }
            }
        }
        val updates = RootfsFileObserver.resolveHostPath(rootfs, "var/lib/dpkg/updates")
        val updatesPending = updates != null &&
            !Files.isSymbolicLink(updates) &&
            Files.isDirectory(updates, LinkOption.NOFOLLOW_LINKS) &&
            updates.toFile().listFiles().orEmpty().any { it.isFile }
        if (updatesPending) findings += "var/lib/dpkg/updates contains pending journal files"
        return Inspection(
            healthy = findings.isEmpty(),
            findings = findings.distinct().sorted(),
            halfInstalled = halfInstalled,
            pendingTriggers = pendingTriggers,
            statusUnreadable = false,
            updatesPending = updatesPending
        )
    }

    fun proposedCommands(inspection: Inspection): List<String> = buildList {
        if (inspection.halfInstalled) {
            add("Reinstall the affected package with apt (manual review required)")
        }
        if (inspection.pendingTriggers) {
            add("dpkg --configure -a")
        } else if (inspection.findings.isNotEmpty()) {
            add("dpkg --configure -a")
        }
        add("Review /var/lib/dpkg/status and /var/lib/dpkg/updates before changing anything")
    }.distinct()

    /**
     * The same precondition the coordinator enforces before its single
     * permitted repair. [configurePending] is passed explicitly so this
     * object does not depend on the coordinator's constants.
     */
    fun repairPrecondition(
        inspection: Inspection,
        command: List<String>,
        configurePending: List<String>
    ): String? {
        if (command != configurePending) {
            return "only 'dpkg --configure -a' is allowed; '${command.joinToString(" ")}' requires manual intervention"
        }
        if (inspection.statusUnreadable) return "dpkg status database is unreadable"
        if (inspection.halfInstalled) {
            return "a half-installed package requires reinstall, not configure"
        }
        return null
    }
}
