package com.fem.linexa.domain.workspace.grants

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The own-provider authority must come from the running package, never from a
 * compiled-in production id: the `.recoverytest` and `.lab` builds declare a
 * different provider authority and a hardcoded value would silently fail to
 * reject them.
 */
class OwnProviderAuthorityTest {

    @Test
    fun derivesTheAuthorityFromTheProductionPackage() {
        assertEquals(
            "com.fem.linexa.docs",
            OwnProviderAuthority.forPackage("com.fem.linexa")
        )
    }

    @Test
    fun derivesTheAuthorityForEveryBuildVariant() {
        assertEquals(
            "com.fem.linexa.recoverytest.docs",
            OwnProviderAuthority.forPackage("com.fem.linexa.recoverytest")
        )
        assertEquals(
            "com.fem.linexa.lab.docs",
            OwnProviderAuthority.forPackage("com.fem.linexa.lab")
        )
    }

    @Test
    fun theVariantsDoNotShareAnAuthority() {
        val production = OwnProviderAuthority.forPackage("com.fem.linexa")
        val recovery = OwnProviderAuthority.forPackage("com.fem.linexa.recoverytest")
        val lab = OwnProviderAuthority.forPackage("com.fem.linexa.lab")
        assertNotEquals(production, recovery)
        assertNotEquals(production, lab)
        assertNotEquals(recovery, lab)
    }

    @Test
    fun aBlankPackageThrowsInsteadOfGuessing() {
        assertThrows(IllegalArgumentException::class.java) {
            OwnProviderAuthority.forPackage("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            OwnProviderAuthority.forPackage("   ")
        }
    }

    @Test
    fun aPackageThatCannotFormAnAuthorityThrows() {
        for (packageName in listOf("com.fem linexa", "com/fem/linexa", "com\\fem\\linexa")) {
            assertThrows(
                "expected rejection for $packageName",
                IllegalArgumentException::class.java
            ) {
                OwnProviderAuthority.forPackage(packageName)
            }
        }
    }

    @Test
    fun theProductionConstantCannotBeRecoveredFromTheHelper() {
        // Guards against a future "default to the known production id" fallback.
        val resolved = OwnProviderAuthority.forPackage("com.fem.linexa.recoverytest")
        assertTrue(!resolved.endsWith("com.fem.linexa.docs"))
    }
}
