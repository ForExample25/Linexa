package com.fem.linexa.data.provider

import android.content.Context
import android.provider.DocumentsContract
import com.fem.linexa.domain.workspace.grants.AncestryFailureCode
import com.fem.linexa.domain.workspace.grants.AncestryQueryResult
import com.fem.linexa.domain.workspace.grants.AncestryTreeQuery
import com.fem.linexa.domain.workspace.grants.BoundedAncestrySearch
import com.fem.linexa.domain.workspace.grants.ProviderAncestry
import com.fem.linexa.domain.workspace.grants.ProviderAncestrySource
import com.fem.linexa.domain.workspace.grants.ProviderAvailability
import com.fem.linexa.domain.workspace.grants.TreeIdentity
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * SAF ancestry adapter.
 *
 * `DocumentsContract.findDocumentPath` is the primary source: it is the
 * provider's own root-to-document chain and needs no traversal. The bounded
 * roots+children walk is only a fallback for providers that report
 * `UNSUPPORTED`; it compares document ids, never `content://` string prefixes.
 */
@Singleton
class AndroidProviderAncestrySource @Inject constructor(
    @ApplicationContext context: Context,
    private val availability: ProviderAvailability
) : ProviderAncestrySource {

    private val resolver = context.contentResolver
    private val search = BoundedAncestrySearch()
    private val query = SafAncestryQuery()

    override suspend fun read(identity: TreeIdentity): ProviderAncestry =
        withContext(Dispatchers.IO) {
            search.find(identity, query)
        }

    private inner class SafAncestryQuery : AncestryTreeQuery {

        override suspend fun path(
            authority: String,
            documentId: String
        ): AncestryQueryResult {
            if (!availability.isAvailable(authority)) {
                return AncestryQueryResult.Failed(AncestryFailureCode.PROVIDER_UNAVAILABLE)
            }
            return try {
                val treeUri = DocumentsContract.buildTreeDocumentUri(authority, documentId)
                val path = DocumentsContract.findDocumentPath(resolver, treeUri)
                    ?: return AncestryQueryResult.Failed(AncestryFailureCode.INCOMPLETE)
                AncestryQueryResult.Found(path.path.orEmpty())
            } catch (_: UnsupportedOperationException) {
                AncestryQueryResult.Failed(AncestryFailureCode.UNSUPPORTED)
            } catch (_: FileNotFoundException) {
                AncestryQueryResult.Failed(AncestryFailureCode.INCOMPLETE)
            } catch (_: SecurityException) {
                AncestryQueryResult.Failed(AncestryFailureCode.PERMISSION_DENIED)
            } catch (_: Exception) {
                AncestryQueryResult.Failed(AncestryFailureCode.QUERY_FAILED)
            }
        }

        override suspend fun roots(authority: String): AncestryQueryResult {
            if (!availability.isAvailable(authority)) {
                return AncestryQueryResult.Failed(AncestryFailureCode.PROVIDER_UNAVAILABLE)
            }
            return query(
                uri = DocumentsContract.buildRootsUri(authority),
                column = DocumentsContract.Root.COLUMN_DOCUMENT_ID
            )
        }

        override suspend fun children(
            authority: String,
            parentDocumentId: String
        ): AncestryQueryResult {
            if (!availability.isAvailable(authority)) {
                return AncestryQueryResult.Failed(AncestryFailureCode.PROVIDER_UNAVAILABLE)
            }
            return try {
                val treeUri = DocumentsContract.buildTreeDocumentUri(authority, parentDocumentId)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri,
                    parentDocumentId
                )
                query(childrenUri, DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            } catch (_: SecurityException) {
                AncestryQueryResult.Failed(AncestryFailureCode.PERMISSION_DENIED)
            } catch (_: Exception) {
                AncestryQueryResult.Failed(AncestryFailureCode.QUERY_FAILED)
            }
        }

        private fun query(uri: android.net.Uri, column: String): AncestryQueryResult =
            try {
                val cursor = resolver.query(uri, arrayOf(column), null, null, null)
                    ?: return AncestryQueryResult.Failed(AncestryFailureCode.QUERY_FAILED)
                cursor.use {
                    val index = it.getColumnIndexOrThrow(column)
                    val ids = ArrayList<String>(it.count)
                    while (it.moveToNext()) {
                        it.getString(index)?.let(ids::add)
                    }
                    AncestryQueryResult.Found(ids)
                }
            } catch (_: SecurityException) {
                AncestryQueryResult.Failed(AncestryFailureCode.PERMISSION_DENIED)
            } catch (_: Exception) {
                AncestryQueryResult.Failed(AncestryFailureCode.QUERY_FAILED)
            }
    }
}
