package com.fem.linexa.smoke

import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 10B smoke row 4: the SAF DocumentsProvider answers a
 * roots query for its manifest authority (`${applicationId}.docs` →
 * `${applicationId}.docs`). Read-only by contract: the query only READS the
 * roots cursor; nothing is created, modified, or deleted. The authority is
 * derived from the target package so the side-by-side Lab variant
 * (`com.fem.linexa.lab.docs`) is testable too.
 */
@RunWith(AndroidJUnit4::class)
class SafRootsSmokeTest {

    @Test
    fun theDocumentsProviderExposesAtLeastOneRoot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootsUri = DocumentsContract.buildRootsUri("${context.packageName}.docs")
        val cursor = context.contentResolver.query(rootsUri, null, null, null, null)
        assertNotNull("the SAF roots query must not return null for $rootsUri", cursor)
        cursor!!.use {
            assertTrue(
                "the SAF DocumentsProvider must expose at least one root, got ${it.count}",
                it.count >= 1
            )
        }
    }
}
