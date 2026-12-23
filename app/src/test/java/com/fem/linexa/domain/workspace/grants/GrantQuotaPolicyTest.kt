package com.fem.linexa.domain.workspace.grants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantQuotaPolicyTest {

    private val mib = 1024L * 1024L
    private val gib = 1024L * mib

    @Test
    fun allowsWhenEveryBucketFits() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(
                activeMirrorBytes = 1 * gib,
                controlBytes = 10 * mib,
                localTempBytes = 5 * mib
            ),
            grant = GrantLedger(activeMirrorBytes = 500 * mib),
            incomingBytes = 100 * mib,
            largestFileBytes = 50 * mib,
            volumeAvailableBytes = 10 * gib,
            volumeTotalBytes = 100 * gib
        )

        assertTrue(decision is QuotaDecision.Allowed)
        val allowed = decision as QuotaDecision.Allowed
        assertEquals(1 * gib + 15 * mib + 100 * mib, allowed.workspaceBytes)
        assertEquals(600 * mib, allowed.grantBytes)
        assertEquals(GrantLimits.FREE_SPACE_HEADROOM_BYTES, allowed.headroomBytes)
        assertEquals(100 * mib + GrantLimits.FREE_SPACE_HEADROOM_BYTES, allowed.requiredFreeBytes)
    }

    @Test
    fun rejectsOneFileOverTheFileLimit() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(),
            grant = GrantLedger(),
            incomingBytes = 1 * mib,
            largestFileBytes = GrantLimits.MAX_FILE_BYTES + 1,
            volumeAvailableBytes = 100 * gib
        )

        assertEquals(QuotaCode.FILE_TOO_LARGE, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun rejectsThePerGrantCeiling() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(),
            grant = GrantLedger(activeMirrorBytes = GrantLimits.MAX_GRANT_BYTES - 1),
            incomingBytes = 2,
            volumeAvailableBytes = 100 * gib
        )

        assertEquals(QuotaCode.GRANT_QUOTA_EXCEEDED, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun rejectsTheWorkspaceCeilingWhenTheGrantStillFits() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(activeMirrorBytes = GrantLimits.MAX_WORKSPACE_LEDGER_BYTES - 1),
            grant = GrantLedger(),
            incomingBytes = 2,
            volumeAvailableBytes = 100 * gib
        )

        assertEquals(QuotaCode.WORKSPACE_QUOTA_EXCEEDED, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun quarantineSharesTheSameWorkspaceLedger() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(
                activeMirrorBytes = 3 * gib,
                quarantineBytes = 1 * gib
            ),
            grant = GrantLedger(),
            incomingBytes = 1,
            volumeAvailableBytes = 100 * gib
        )

        assertEquals(QuotaCode.WORKSPACE_QUOTA_EXCEEDED, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun allowsExactlyAtTheWorkspaceCeiling() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(activeMirrorBytes = GrantLimits.MAX_WORKSPACE_LEDGER_BYTES - 10),
            grant = GrantLedger(),
            incomingBytes = 10,
            volumeAvailableBytes = 100 * gib
        )

        assertTrue(decision is QuotaDecision.Allowed)
    }

    @Test
    fun rejectsWhenFreeSpacePlusHeadroomIsUnavailable() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(),
            grant = GrantLedger(),
            incomingBytes = 100 * mib,
            volumeAvailableBytes = 200 * mib,
            volumeTotalBytes = 100 * gib
        )

        assertEquals(QuotaCode.INSUFFICIENT_STORAGE, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun headroomIsTheSmallerOfTheCapAndFivePercent() {
        assertEquals(GrantLimits.FREE_SPACE_HEADROOM_BYTES, GrantQuotaPolicy.headroomBytes(null))
        assertEquals(GrantLimits.FREE_SPACE_HEADROOM_BYTES, GrantQuotaPolicy.headroomBytes(0))
        assertEquals(gib / 20, GrantQuotaPolicy.headroomBytes(gib))
        assertEquals(GrantLimits.FREE_SPACE_HEADROOM_BYTES, GrantQuotaPolicy.headroomBytes(100 * gib))
    }

    @Test
    fun rejectsNegativeMeasurements() {
        val decision = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(activeMirrorBytes = -1),
            grant = GrantLedger(),
            incomingBytes = 1,
            volumeAvailableBytes = 100 * gib
        )

        assertEquals(QuotaCode.INVALID_USAGE, (decision as QuotaDecision.Rejected).code)
    }

    @Test
    fun saturatingTotalsCannotWrapIntoAPassingValue() {
        val grantOverflow = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(),
            grant = GrantLedger(activeMirrorBytes = Long.MAX_VALUE),
            incomingBytes = 0,
            volumeAvailableBytes = 100 * gib
        )
        assertEquals(QuotaCode.GRANT_QUOTA_EXCEEDED, (grantOverflow as QuotaDecision.Rejected).code)

        val workspaceOverflow = GrantQuotaPolicy.preflight(
            workspace = GrantLedger(activeMirrorBytes = Long.MAX_VALUE),
            grant = GrantLedger(),
            incomingBytes = 0,
            volumeAvailableBytes = 100 * gib
        )
        assertEquals(
            QuotaCode.WORKSPACE_QUOTA_EXCEEDED,
            (workspaceOverflow as QuotaDecision.Rejected).code
        )
    }

    @Test
    fun persistedUsageSplitsQuarantineFromActiveMirrors() {
        val grants = listOf(
            GrantFixtures.grant(documentId = "primary:A", state = GrantState.ACTIVE, mirrorBytes = 100),
            GrantFixtures.grant(documentId = "primary:B", state = GrantState.PENDING, mirrorBytes = 50),
            GrantFixtures.grant(documentId = "primary:C", state = GrantState.REVOKED, mirrorBytes = 25),
            GrantFixtures.grant(documentId = "primary:D", state = GrantState.QUARANTINED, mirrorBytes = 200)
        )

        val ledger = FolderGrantLedger.from(grants)

        assertEquals(175, ledger.activeMirrorBytes)
        assertEquals(200, ledger.quarantineBytes)
        assertEquals(0, ledger.controlBytes)
        assertEquals(0, ledger.localTempBytes)
        assertEquals(375, ledger.totalBytes)
    }
}
