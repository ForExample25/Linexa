package com.fem.linexa.data.provider

import android.content.Context
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.fem.linexa.domain.workspace.grants.GrantDisplayNameSource
import com.fem.linexa.domain.workspace.grants.TreeIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads the provider's display name for a tree. The value is advisory and is
 * sanitized by the domain before it reaches a grant; failure simply falls back
 * to the document-id suffix.
 */
@Singleton
class AndroidGrantDisplayNameSource @Inject constructor(
    @ApplicationContext context: Context
) : GrantDisplayNameSource {

    private val resolver = context.contentResolver

    override suspend fun displayName(identity: TreeIdentity): String? =
        withContext(Dispatchers.IO) {
            try {
                val treeUri = DocumentsContract.buildTreeDocumentUri(
                    identity.authority,
                    identity.documentId
                )
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    identity.documentId
                )
                resolver.query(
                    documentUri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index < 0) null else cursor.getString(index)
                }
            } catch (_: Exception) {
                null
            }
        }
}
