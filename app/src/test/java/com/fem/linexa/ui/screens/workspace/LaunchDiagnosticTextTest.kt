package com.fem.linexa.ui.screens.workspace

import com.fem.linexa.domain.workspace.access.AccessDiagnosticCode
import com.fem.linexa.service.runtime.policy.LaunchDiagnosticCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  diagnostics reach the UI as stable code names. The parser is total
 * and drops anything it does not recognise, so a raw detail can never be
 * rendered as prose or leak a path.
 */
class LaunchDiagnosticTextTest {

    @Test
    fun blankDetailParsesToNothing() {
        assertTrue(parseLaunchPolicyDetail(null).isEmpty())
        assertTrue(parseLaunchPolicyDetail("").isEmpty())
        assertTrue(parseLaunchPolicyDetail("   ").isEmpty())
    }

    @Test
    fun codesAndBindIndexesAreParsed() {
        val parsed = parseLaunchPolicyDetail("BIND_DENIED_BY_PROFILE#2,BIND_SOURCE_MISSING")
        assertEquals(
            listOf(
                LaunchDiagnosticRef(LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE, 2),
                LaunchDiagnosticRef(LaunchDiagnosticCode.BIND_SOURCE_MISSING, null)
            ),
            parsed
        )
    }

    @Test
    fun whitespaceIsTolerated() {
        val parsed = parseLaunchPolicyDetail("  GPU_DISABLED , BIND_GUEST_RESERVED#0 ")
        assertEquals(2, parsed.size)
        assertEquals(LaunchDiagnosticCode.GPU_DISABLED, parsed[0].code)
        assertEquals(0, parsed[1].bindIndex)
    }

    @Test
    fun unknownCodesAreDroppedRatherThanShownRaw() {
        val parsed = parseLaunchPolicyDetail(
            "NOT_A_REAL_CODE#1,/data/data/com.fem.linexa/private,BIND_GUEST_INVALID"
        )
        assertEquals(
            listOf(LaunchDiagnosticRef(LaunchDiagnosticCode.BIND_GUEST_INVALID)),
            parsed
        )
    }

    @Test
    fun malformedIndexBecomesNoIndexInsteadOfFailing() {
        val parsed = parseLaunchPolicyDetail("BIND_SOURCE_MISSING#abc")
        assertEquals(
            listOf(LaunchDiagnosticRef(LaunchDiagnosticCode.BIND_SOURCE_MISSING, null)),
            parsed
        )
    }

    @Test
    fun duplicatesCollapse() {
        val parsed = parseLaunchPolicyDetail(
            "GPU_DISABLED,GPU_DISABLED#0,GPU_DISABLED"
        )
        assertEquals(
            listOf(
                LaunchDiagnosticRef(LaunchDiagnosticCode.GPU_DISABLED, null),
                LaunchDiagnosticRef(LaunchDiagnosticCode.GPU_DISABLED, 0)
            ),
            parsed
        )
    }

    @Test
    fun everyLaunchCodeHasALocalizedMessage() {
        LaunchDiagnosticCode.entries.forEach { code ->
            assertNotEquals(
                "no string for $code",
                0,
                launchDiagnosticMessageRes(code)
            )
        }
    }

    @Test
    fun everyAccessCodeHasALocalizedMessage() {
        AccessDiagnosticCode.entries.forEach { code ->
            assertNotEquals(
                "no string for $code",
                0,
                accessDiagnosticMessageRes(code)
            )
        }
    }

    @Test
    fun distinctCausesMapToDistinctStrings() {
        assertNotEquals(
            launchDiagnosticMessageRes(LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE),
            launchDiagnosticMessageRes(LaunchDiagnosticCode.BIND_DENIED_UNSUPPORTED)
        )
        assertNotEquals(
            launchDiagnosticMessageRes(LaunchDiagnosticCode.SHARED_STORAGE_DISABLED),
            launchDiagnosticMessageRes(LaunchDiagnosticCode.SHARED_STORAGE_UNSUPPORTED)
        )
        assertNotEquals(
            accessDiagnosticMessageRes(AccessDiagnosticCode.UNKNOWN_PROFILE),
            accessDiagnosticMessageRes(AccessDiagnosticCode.LEGACY_OVERRIDES_INFERRED)
        )
    }
}
