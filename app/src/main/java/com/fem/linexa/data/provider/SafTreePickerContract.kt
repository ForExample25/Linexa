package com.fem.linexa.data.provider

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/** The three outcomes of the system tree picker. */
sealed interface SafTreePickerResult {
    data class Picked(val treeUri: String) : SafTreePickerResult
    data object Cancelled : SafTreePickerResult
    data object Failed : SafTreePickerResult
}

/**
 * `ACTION_OPEN_DOCUMENT_TREE` integration.
 *
 * The requested flags include read, write, persistable and prefix access so
 * the returned grant can be taken persistably. Cancellation is distinct from a
 * malformed result; neither is ever turned into an empty URI.
 */
object SafTreePickerContract {

    const val ACTION: String = Intent.ACTION_OPEN_DOCUMENT_TREE

    const val REQUIRED_FLAGS: Int =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    fun createIntent(initialUri: Uri? = null): Intent =
        Intent(ACTION).apply {
            addFlags(REQUIRED_FLAGS)
            if (initialUri != null) {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            }
        }

    fun fromActivityResult(resultCode: Int, data: Intent?): SafTreePickerResult {
        if (resultCode != Activity.RESULT_OK) return SafTreePickerResult.Cancelled
        val uri = data?.data ?: return SafTreePickerResult.Failed
        if (uri.scheme != "content") return SafTreePickerResult.Failed
        return SafTreePickerResult.Picked(uri.toString())
    }
}
