package com.fem.linexa.domain.workspace.grants

/**
 * The four buckets of one workspace's local 4 GiB ledger.
 *
 *  - [activeMirrorBytes] — mirrors currently exposed or awaiting exposure;
 *  - [quarantineBytes] — retained copies after revocation/removal of access;
 *  - [controlBytes] — manifests and journals, outside the bound `data/`;
 *  - [localTempBytes] — local staging/temporary copies.
 *
 * Provider-side `.linexa-tmp-*` staged documents are deliberately **not**
 * here: they are journaled separately and are not app-private storage.
 */
data class GrantLedger(
    val activeMirrorBytes: Long = 0L,
    val quarantineBytes: Long = 0L,
    val controlBytes: Long = 0L,
    val localTempBytes: Long = 0L
) {
    val totalBytes: Long
        get() = saturatingAdd(
            saturatingAdd(activeMirrorBytes, quarantineBytes),
            saturatingAdd(controlBytes, localTempBytes)
        )

    fun plus(incomingBytes: Long): GrantLedger = copy(
        localTempBytes = saturatingAdd(localTempBytes, incomingBytes)
    )

    companion object {
        val ZERO = GrantLedger()
    }
}

enum class QuotaCode {
    INVALID_USAGE,
    FILE_TOO_LARGE,
    GRANT_QUOTA_EXCEEDED,
    WORKSPACE_QUOTA_EXCEEDED,
    INSUFFICIENT_STORAGE
}

sealed interface QuotaDecision {
    data class Allowed(
        val workspaceBytes: Long,
        val grantBytes: Long,
        val headroomBytes: Long,
        val requiredFreeBytes: Long
    ) : QuotaDecision

    data class Rejected(
        val code: QuotaCode,
        val workspaceBytes: Long,
        val grantBytes: Long,
        val incomingBytes: Long
    ) : QuotaDecision
}

/**
 * Pure preflight for a pull, add or staged upload.
 *
 * The caller supplies measured buckets. The policy checks, in order:
 * the single-file cap, the per-grant cap, the workspace ledger, and actual
 * free space plus headroom. It never evicts or deletes anything; a rejection
 * simply leaves the last good mirror in place.
 */
object GrantQuotaPolicy {

    fun preflight(
        workspace: GrantLedger,
        grant: GrantLedger,
        incomingBytes: Long,
        largestFileBytes: Long = incomingBytes,
        volumeAvailableBytes: Long,
        volumeTotalBytes: Long? = null
    ): QuotaDecision {
        if (incomingBytes < 0 || largestFileBytes < 0 || volumeAvailableBytes < 0 ||
            workspace.activeMirrorBytes < 0 || workspace.quarantineBytes < 0 ||
            workspace.controlBytes < 0 || workspace.localTempBytes < 0 ||
            grant.activeMirrorBytes < 0 || grant.quarantineBytes < 0 ||
            grant.controlBytes < 0 || grant.localTempBytes < 0
        ) {
            return QuotaDecision.Rejected(
                code = QuotaCode.INVALID_USAGE,
                workspaceBytes = workspace.totalBytes,
                grantBytes = grant.totalBytes,
                incomingBytes = incomingBytes
            )
        }

        val workspaceBytes = workspace.totalBytes
        val grantBytes = grant.totalBytes
        val projectedGrant = saturatingAdd(grantBytes, incomingBytes)
        val projectedWorkspace = saturatingAdd(workspaceBytes, incomingBytes)

        if (largestFileBytes > GrantLimits.MAX_FILE_BYTES) {
            return QuotaDecision.Rejected(
                code = QuotaCode.FILE_TOO_LARGE,
                workspaceBytes = workspaceBytes,
                grantBytes = grantBytes,
                incomingBytes = incomingBytes
            )
        }
        if (projectedGrant > GrantLimits.MAX_GRANT_BYTES) {
            return QuotaDecision.Rejected(
                code = QuotaCode.GRANT_QUOTA_EXCEEDED,
                workspaceBytes = workspaceBytes,
                grantBytes = grantBytes,
                incomingBytes = incomingBytes
            )
        }
        if (projectedWorkspace > GrantLimits.MAX_WORKSPACE_LEDGER_BYTES) {
            return QuotaDecision.Rejected(
                code = QuotaCode.WORKSPACE_QUOTA_EXCEEDED,
                workspaceBytes = workspaceBytes,
                grantBytes = grantBytes,
                incomingBytes = incomingBytes
            )
        }

        val headroom = headroomBytes(volumeTotalBytes)
        val requiredFree = saturatingAdd(incomingBytes, headroom)
        if (volumeAvailableBytes < requiredFree) {
            return QuotaDecision.Rejected(
                code = QuotaCode.INSUFFICIENT_STORAGE,
                workspaceBytes = workspaceBytes,
                grantBytes = grantBytes,
                incomingBytes = incomingBytes
            )
        }

        return QuotaDecision.Allowed(
            workspaceBytes = projectedWorkspace,
            grantBytes = projectedGrant,
            headroomBytes = headroom,
            requiredFreeBytes = requiredFree
        )
    }

    /** `min(256 MiB, 5% of the volume)`; unknown volume uses the full cap. */
    fun headroomBytes(volumeTotalBytes: Long?): Long {
        if (volumeTotalBytes == null || volumeTotalBytes <= 0L) {
            return GrantLimits.FREE_SPACE_HEADROOM_BYTES
        }
        val fivePercent = volumeTotalBytes / 20L
        return minOf(GrantLimits.FREE_SPACE_HEADROOM_BYTES, fivePercent)
    }
}

/**
 * Persistence-side accounting derived from the advisory `mirrorBytes` values.
 *
 * The sync engine will replace these sums with measured directory sizes; until
 * then the split is still useful to the UI and preserves the rule that a
 * quarantined record counts toward the same 4 GiB budget. Control and temp
 * buckets are zero because Stage 1 creates no such files.
 */
object FolderGrantLedger {

    fun from(grants: List<FolderGrant>): GrantLedger {
        var active = 0L
        var quarantine = 0L
        for (grant in grants) {
            if (grant.mirrorBytes <= 0L) continue
            if (grant.state == GrantState.QUARANTINED) {
                quarantine = saturatingAdd(quarantine, grant.mirrorBytes)
            } else {
                active = saturatingAdd(active, grant.mirrorBytes)
            }
        }
        return GrantLedger(activeMirrorBytes = active, quarantineBytes = quarantine)
    }
}

/** Saturating addition; a corrupted huge value must not wrap into a pass. */
internal fun saturatingAdd(left: Long, right: Long): Long {
    if (right > 0L && left > Long.MAX_VALUE - right) return Long.MAX_VALUE
    if (right < 0L && left < Long.MIN_VALUE - right) return Long.MIN_VALUE
    return left + right
}
