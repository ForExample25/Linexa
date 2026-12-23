package com.fem.linexa.service.transfer

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.fem.linexa.core.logging.Logger
import java.io.FileNotFoundException

/**
 * Thin, dependency-free SAF reader.
 *
 * The app has no `androidx.documentfile` dependency, and a folder import only
 * needs three things from the framework: a document's metadata, its children,
 * and a per-document content URI. Implementing them on `DocumentsContract`
 * directly avoids adding a library for ~60 lines of cursor work and keeps the
 * traversal identical to what the Android Files app itself does.
 */
internal object SafDocuments {

    private const val TAG = "SafDocuments"

    /** Metadata for one SAF document. */
    data class Meta(
        val uri: Uri,
        val documentId: String?,
        val displayName: String?,
        val mimeType: String?,
        val sizeBytes: Long?
    ) {
        val isDirectory: Boolean
            get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
    }

    /** One child discovered during a tree walk. */
    data class Child(
        val entry: Meta,
        /** Path segments below the tree root, e.g. ["photos", "a.jpg"]. */
        val relativeSegments: List<String>
    )

    /** Reads the `DISPLAY_NAME`/`SIZE`/MIME columns for a single document URI. */
    fun meta(resolver: ContentResolver, uri: Uri): Meta? {
        val projection = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return try {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                Meta(
                    uri = uri,
                    documentId = null,
                    displayName = cursor.stringOrNull(OpenableColumns.DISPLAY_NAME),
                    mimeType = cursor.stringOrNull(DocumentsContract.Document.COLUMN_MIME_TYPE),
                    sizeBytes = cursor.longOrNull(OpenableColumns.SIZE)
                )
            }
        } catch (e: Exception) {
            Logger.w(TAG, "metadata query failed for $uri: ${e.message}")
            null
        }
    }

    fun metaOf(resolver: ContentResolver, entry: Child): Meta = entry.entry

    /** The document id of a tree URI's root, or null when it is not a tree. */
    fun treeRootId(treeUri: Uri): String? = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (e: Exception) {
        Logger.w(TAG, "not a tree URI: $treeUri (${e.message})")
        null
    }

    fun documentUri(treeUri: Uri, documentId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)

    private fun childrenUri(treeUri: Uri, parentDocumentId: String): Uri =
        DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)

    /**
     * Lists one directory of a tree. An unreadable directory returns an empty
     * list; the caller records it as an inaccessible node instead of aborting
     * the whole import.
     */
    fun children(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocumentId: String
    ): List<Meta> {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val out = ArrayList<Meta>()
        try {
            resolver.query(childrenUri(treeUri, parentDocumentId), projection, null, null, null)
                ?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.stringOrNull(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            ?: continue
                        out += Meta(
                            uri = documentUri(treeUri, id),
                            documentId = id,
                            displayName = cursor.stringOrNull(
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME
                            ),
                            mimeType = cursor.stringOrNull(
                                DocumentsContract.Document.COLUMN_MIME_TYPE
                            ),
                            sizeBytes = cursor.longOrNull(DocumentsContract.Document.COLUMN_SIZE)
                        )
                    }
                }
        } catch (e: FileNotFoundException) {
            Logger.w(TAG, "child query failed for $parentDocumentId: ${e.message}")
        } catch (e: SecurityException) {
            Logger.w(TAG, "child query refused for $parentDocumentId: ${e.message}")
        } catch (e: Exception) {
            Logger.w(TAG, "child query failed for $parentDocumentId: ${e.message}")
        }
        return out
    }

    /**
     * Breadth-first walk of a picked tree, with hard bounds so a pathological
     * provider cannot stall the app:
     *
     *  - [maxDepth] bounds nesting;
     *  - [maxEntries] bounds the metadata list held in memory.
     *
     * Directories are emitted before their children (a stable order the UI
     * can rely on), and empty directories are emitted too, so an empty tree
     * branch still becomes a real directory at the destination.
     */
    fun walk(
        resolver: ContentResolver,
        treeUri: Uri,
        maxDepth: Int = MAX_WALK_DEPTH,
        maxEntries: Int = MAX_WALK_ENTRIES
    ): List<Child> {
        val rootId = treeRootId(treeUri) ?: return emptyList()
        val out = ArrayList<Child>()
        val queue = ArrayDeque<Pair<String, List<String>>>()
        queue.add(rootId to emptyList())
        var depth = 0
        walk@ while (queue.isNotEmpty() && depth <= maxDepth) {
            val levelSize = queue.size
            var visited = 0
            while (visited < levelSize) {
                visited++
                val (parentId, parentSegments) = queue.removeFirst()
                val level = children(resolver, treeUri, parentId)
                var index = 0
                while (index < level.size) {
                    if (out.size >= maxEntries) break@walk
                    val child = level[index]
                    index++
                    val name = child.displayName ?: continue
                    val segments = parentSegments + name
                    out += Child(child, segments)
                    val id = child.documentId
                    if (child.isDirectory && id != null) {
                        queue.add(id to segments)
                    }
                }
            }
            depth++
        }
        return out
    }

    private fun Cursor.stringOrNull(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)
    }

    private fun Cursor.longOrNull(column: String): Long? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        val value = getLong(index)
        return if (value < 0L) null else value
    }

    const val MAX_WALK_DEPTH = 64
    const val MAX_WALK_ENTRIES = 20_000
}
