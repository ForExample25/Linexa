package com.fem.linexa.domain.workspace

import com.fem.linexa.domain.workspace.grants.FolderGrantCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The write-path guard is runtime enforcement, not documentation: every generic
 * attribute write must reject the reserved grant key before it can reach a
 * persistence layer.
 */
class WorkspaceAttributeOwnershipTest {

    private val key = FolderGrantCodec.KEY_GRANTS

    @Test
    fun insertingARowWithTheReservedKeyIsRejected() {
        val error = assertThrows(WorkspaceAttributeWriteDenied::class.java) {
            WorkspaceAttributeOwnership.requireInsertAllowed(
                mapOf("install.source" to "catalog", key to "{}")
            )
        }
        assertTrue(error.message!!.contains(key))
    }

    @Test
    fun mergingTheReservedKeyIsRejected() {
        assertThrows(WorkspaceAttributeWriteDenied::class.java) {
            WorkspaceAttributeOwnership.requireMergeAllowed(mapOf(key to "{}"))
        }
    }

    @Test
    fun unrelatedKeysAreAlwaysAllowed() {
        WorkspaceAttributeOwnership.requireInsertAllowed(mapOf("install.source" to "catalog"))
        WorkspaceAttributeOwnership.requireMergeAllowed(mapOf("install.source" to "catalog"))
        WorkspaceAttributeOwnership.requireGenericMutationAllowed(
            current = mapOf("install.source" to "catalog"),
            next = mapOf("install.source" to "import")
        )
    }

    @Test
    fun aGenericMutationMayCarryTheReservedValueThroughUnchanged() {
        WorkspaceAttributeOwnership.requireGenericMutationAllowed(
            current = mapOf("install.source" to "catalog", key to "{\"v\":1}"),
            next = mapOf("install.source" to "import", key to "{\"v\":1}")
        )
    }

    @Test
    fun aGenericMutationMayNotAddChangeOrRemoveTheReservedKey() {
        val current = mapOf(key to "{\"v\":1}")

        for (next in listOf(
            emptyMap(),
            mapOf(key to "{\"v\":2}"),
            mapOf(key to "{\"v\":1}", "other" to "x")
        )) {
            if (next[key] == current[key]) continue
            assertThrows(
                "expected rejection for $next",
                WorkspaceAttributeWriteDenied::class.java
            ) {
                WorkspaceAttributeOwnership.requireGenericMutationAllowed(current, next)
            }
        }

        assertThrows(WorkspaceAttributeWriteDenied::class.java) {
            WorkspaceAttributeOwnership.requireGenericMutationAllowed(
                current = emptyMap(),
                next = mapOf(key to "{}")
            )
        }
    }

    @Test
    fun anUnrelatedChangeBesideAnUnchangedReservedValueIsAllowed() {
        WorkspaceAttributeOwnership.requireGenericMutationAllowed(
            current = mapOf(key to "{\"v\":1}", "install.source" to "catalog"),
            next = mapOf(key to "{\"v\":1}", "install.source" to "import", "other" to "x")
        )
    }

    @Test
    fun theRejectionMessageNamesTheKeyButNeverTheValue() {
        val secretPayload = "{\"secret\":\"do-not-log\"}"
        val error = assertThrows(WorkspaceAttributeWriteDenied::class.java) {
            WorkspaceAttributeOwnership.requireMergeAllowed(mapOf(key to secretPayload))
        }
        assertTrue(error.message!!.contains(key))
        assertTrue(!error.message!!.contains("do-not-log"))
    }

    @Test
    fun theGrantKeyIsTheOnlyReservedKeyToday() {
        assertEquals(setOf(key), WorkspaceAttributeOwnership.RESERVED_KEYS)
    }
}
