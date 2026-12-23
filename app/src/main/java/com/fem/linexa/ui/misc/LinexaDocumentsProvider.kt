package com.fem.linexa.ui.misc

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import androidx.annotation.StringRes
import com.fem.linexa.R
import com.fem.linexa.core.filesystem.AtomicTreeWriter
import com.fem.linexa.core.filesystem.deleteRecursivelyAllowingReadOnly
import com.fem.linexa.core.i18n.linexaString
import com.fem.linexa.core.logging.Logger
import com.fem.linexa.domain.runtime.RuntimeState
import com.fem.linexa.domain.filemanager.WorkspaceRootfsLocator
import com.fem.linexa.domain.filemanager.followLinks
import com.fem.linexa.domain.workspace.WorkspaceLaunchValidator
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.service.runtime.SessionManager
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.ui.misc.LinexaDocumentsMapping.Decoded
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** openDocument read mode — SDK 34 exposes no public constant for it. */
private const val MODE_READ_ONLY = "r"
/** Write modes SAF clients actually pass (issue #8 copy/move-into support). */
private val MODES_WRITE = setOf("w", "wt", "wa", "rw", "rwt")

/**
 *  (2026-11-23): one child's sort inputs, captured **once**.
 *
 * The old comparator called `File.isDirectory` for every sort comparison —
 * O(n log n) `stat`s for a listing that needs n. This holder is filled by
 * [orderChildRows] before sorting, so each child is statted exactly once and
 * the ordering rule (directories first, then name) is unchanged. Sorting is
 * stable (`sortedWith`), so equal keys keep `listFiles()` order.
 */
internal data class ChildRow(
    val file: File,
    val isDirectory: Boolean,
    val name: String
)

/**
 * precompute each child's `(isDirectory, name)` then sort directories
 * first, by name — the same order the provider always produced, without
 * statting inside the comparator.
 */
internal fun orderChildRows(children: Array<File>): List<ChildRow> =
    children
        .map { child -> ChildRow(file = child, isDirectory = child.isDirectory, name = child.name) }
        .sortedWith(compareBy({ !it.isDirectory }, { it.name }))

/**
 * The children a SAF client is allowed to see.
 *
 * In-flight and abandoned `AtomicTreeWriter` staging files are implementation
 * detail, not documents: hiding them keeps a Files-app copy from advertising
 * a half-written `.linexa-import-<uuid>.tmp` beside its destination. The
 * sweep reclaims debris left by a provider or app process that died before
 * `onRelease`; it runs here because this is the one place that already pays
 * for a directory listing, and it only touches exact staging names older than
 * the writer's safety window.
 */
internal fun providerVisibleChildren(directory: File): List<File> {
    val children = directory.listFiles().orEmpty()
    AtomicTreeWriter.sweepStaleTemps(directory, children)
    return children.filterNot { AtomicTreeWriter.isStagingName(it.name) }
}

/**
 * SAF [DocumentsProvider] exposing Linexa's on-disk state to the system
 * file manager (reworked for issue #8, 2026-09-03).
 *
 * ## What changed for issue #8, and why
 *
 * The provider used to be strictly read-only, which is exactly why the
 * Android Files experience broke around it:
 *
 *  - **The app entry had no icon and an unclear name.** The root was titled
 *    "Containers" (indistinguishable from TinyContainer's own entry in the
 *    Files app — the reported side-by-side screenshot) and advertised no
 *    `Root.COLUMN_ICON`, so file managers that resolve the icon from the
 *    roots cursor drew nothing. The root is now titled **"Linexa"** and
 *    carries [Root.COLUMN_ICON] = the app's launcher icon — the standard
 *    mechanism; managers that instead use the package icon resolve the same
 *    graphic either way.
 *  - **The entry "disappeared" in destination-picking mode.** Clients that
 *    move/copy files re-query roots and documents and then offer a
 *    destination only when the target advertises create support — a
 *    provider whose rows all carried FLAGS = 0 and implemented no
 *    createDocument cannot be chosen, and some managers drop such roots
 *    from the move/copy flow entirely. Directories now advertise
 *    [Document.FLAG_DIR_SUPPORTS_CREATE], files advertise
 *    write/delete/rename, roots advertise [Root.FLAG_LOCAL] +
 *    [Root.FLAG_SUPPORTS_IS_CHILD] (isChildDocument has always been
 *    implemented), and the mutations are implemented for real:
 *    [createDocument], [deleteDocument], [renameDocument] and writable
 *    [openDocument] modes. Copying/moving a file INTO the Linexa project
 *    location now works through the standard SAF path — and the entry
 *    stays visible while doing it, because the provider is no longer
 *    filtered out as non-writable.
 *  - **Resilience:** a workspace listing hiccup (DB cold read on a binder
 *    thread) used to be able to fail a whole query; every DB read is now
 *    fail-open so the roots never blink out of the UI over a transient.
 *
 * ## Security posture (unchanged where it matters)
 *
 * Document IDs are validated by [LinexaDocumentsMapping] (no "..", no
 * absolute, no empty segments) and every resolved [File] is re-checked
 * canonically against its root — the same containment rule the read-only
 * provider enforced, now applied to writes too. create/rename validate the
 * client-supplied display names against the same segment rules BEFORE any
 * filesystem call, so a SAF client cannot escape a root with a crafted
 * name, and a create can never follow a symlink out of the workspace.
 *
 * **Live-workspace rule (2026-12 rework):** every mutation goes through
 * [requireMutable]/[WorkspaceMutationPolicy]. While a workspace is
 * `Starting`, `Running` or `Stopping`, user data (`/home`, `/root`, `/tmp`,
 * `/var/tmp`, `/mnt/shared`) stays writable; `SYSTEM` paths and every PRoot
 * bind mount are refused because the integrity classifier does not verify
 * them live. The rootfs root itself is never deletable or renameable through
 * SAF, active or not — doing so would orphan the database row and turn a
 * healthy workspace into `Broken`; the app's Delete action is the coordinated
 * path. Creates directly in the rootfs root are allowed only while stopped.
 * The `Public` root remains fully writable because it is the shared mount,
 * not the rootfs. Liveness and bind-mount failures fail closed.
 *
 * Writable documents are served through
 * [AtomicDocumentWriteSession]/[AtomicTreeWriter] staging files. Those
 * `.linexa-import-<uuid>.tmp` names are hidden from every listing, refused
 * as create/rename names, and stale ones are swept opportunistically while
 * their directory is listed.
 *
 * Two roots:
 *  - "Linexa": one entry per installed workspace whose DB status is Ready
 *    AND whose rootfs passes [WorkspaceLaunchValidator]'s disk check —
 *    exactly the workspaces RuntimeService would launch. Each workspace
 *    maps to {app-files}/workspaces/{id}/rootfs and nothing else: the
 *    parent directory also holds `.staging-rootfs`, `.import-cache` and
 *    `config.yaml`, which are installer-internal and never exposed.
 *  - "Public": {externalFilesDir}/shared — the exact directory PRoot binds
 *    into every guest at /mnt/shared ([WorkspaceFileManager] layout), so
 *    what you see here is byte-for-byte what the guest's /mnt/shared
 *    contains.
 */
class LinexaDocumentsProvider : DocumentsProvider() {

    private val tag = "LinexaDocumentsProvider"

    private val rootColumns = arrayOf(
        Root.COLUMN_ROOT_ID,
        Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_TITLE,
        Root.COLUMN_SUMMARY,
        Root.COLUMN_ICON,
        Root.COLUMN_FLAGS,
        Root.COLUMN_AVAILABLE_BYTES
    )

    private val documentColumns = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_FLAGS,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED
    )

    private var appContext: Context? = null

    @Volatile
    private var entryPoint: LinexaDocsEntryPoint? = null

    /**
     * Per-query memo for the two policy callbacks that otherwise hit the same
     * workspace once per mutation flag per child row (a listing used to stat
     * the rootfs and read SessionManager 3–4× per document). Binder calls are
     * synchronous on one thread; a ThreadLocal keeps concurrent queries
     * isolated and the scope dies with the query.
     */
    private class QueryContext {
        val activeByWorkspace = HashMap<String, Boolean>()
        val bindPrefixesByWorkspace = HashMap<String, List<String>>()
    }

    private val queryContext = ThreadLocal<QueryContext?>()

    private fun <T> withQueryContext(block: () -> T): T {
        val previous = queryContext.get()
        queryContext.set(QueryContext())
        try {
            return block()
        } finally {
            queryContext.set(previous)
        }
    }

    override fun onCreate(): Boolean {
        appContext = context?.applicationContext
        // warm the SAF workspace index before the first Binder
        // query so `queryChildDocuments` never has to wait on Room. `warm()` is
        // non-blocking by contract — it starts the cache's own IO collector —
        // and stays fail-open: Hilt may not be ready here, and the first query
        // retries the same (cheap) construction.
        runCatching { browsableCache().warm() }
            .onFailure { e -> Logger.w(tag, "SAF index warm-up skipped: ${e.message}") }
        return true
    }

    // ── Roots ──────────────────────────────────────────────────────────

    override fun queryRoots(projection: Array<out String>?): Cursor = withQueryContext {
        cursor(projection, rootColumns) { c ->
            addRootRow(
                c,
                LinexaDocumentsMapping.ROOT_CONTAINERS,
                ROOT_TITLE_LINEXA,
                localized(R.string.documents_provider_workspaces_summary, "Workspace root filesystems"),
                bytesAvailable(workspacesBaseDir())
            )
            addRootRow(
                c,
                LinexaDocumentsMapping.ROOT_PUBLIC,
                localized(R.string.documents_provider_public_title, "Public"),
                localized(
                    R.string.documents_provider_public_summary,
                    "Host folder bound to /mnt/shared inside every workspace"
                ),
                bytesAvailable(publicSharedDir())
            )
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor = withQueryContext {
        val decoded = decodeOrThrow(parentDocumentId)
        cursor(projection, documentColumns) { c ->
            when (decoded) {
                is Decoded.ContainersRoot -> {
                    browsableWorkspacesOrEmpty().forEach { row ->
                        val rootfs = resolveRootfs(row.id)
                        addDirRow(c, LinexaDocumentsMapping.workspaceDocumentId(row.id), row.displayName, rootfs)
                    }
                }
                is Decoded.Workspace -> addChildRows(c, resolveRootfs(decoded.workspaceId), parentDocumentId)
                is Decoded.ContainersFile -> addChildRows(
                    c,
                    resolveFile(parentDocumentId).also { checkIsDirectory(it, parentDocumentId) },
                    parentDocumentId
                )
                is Decoded.PublicRoot -> addChildRows(c, publicSharedDir(), parentDocumentId)
                is Decoded.PublicFile -> addChildRows(
                    c,
                    resolveFile(parentDocumentId).also { checkIsDirectory(it, parentDocumentId) },
                    parentDocumentId
                )
            }
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        withQueryContext {
            val decoded = decodeOrThrow(documentId)
            cursor(projection, documentColumns) { c ->
                when (decoded) {
                    is Decoded.ContainersRoot -> addDirRow(c, documentId, ROOT_TITLE_LINEXA, workspacesBaseDir())
                    is Decoded.PublicRoot -> addDirRow(
                        c,
                        documentId,
                        localized(R.string.documents_provider_public_title, "Public"),
                        publicSharedDir()
                    )
                    is Decoded.Workspace -> {
                        val displayName = findBrowsableOrNull(decoded.workspaceId)?.displayName
                            ?: decoded.workspaceId
                        addDirRow(c, documentId, displayName, resolveRootfs(decoded.workspaceId))
                    }
                    is Decoded.ContainersFile -> addFileRow(c, documentId, resolveFile(documentId))
                    is Decoded.PublicFile -> addFileRow(c, documentId, resolveFile(documentId))
                }
            }
        }

    override fun getDocumentType(documentId: String): String {
        val decoded = decodeOrThrow(documentId)
        return when (decoded) {
            is Decoded.ContainersRoot, is Decoded.PublicRoot, is Decoded.Workspace -> Document.MIME_TYPE_DIR
            is Decoded.ContainersFile -> {
                val file = resolveFile(documentId)
                if (file.isDirectory) Document.MIME_TYPE_DIR else mimeTypeOf(file)
            }
            is Decoded.PublicFile -> {
                val file = resolveFile(documentId)
                if (file.isDirectory) Document.MIME_TYPE_DIR else mimeTypeOf(file)
            }
        }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val isWrite = mode in MODES_WRITE
        if (mode != MODE_READ_ONLY && !isWrite) {
            throw notFound(R.string.saf_error_unsupported_open_mode, mode, documentId)
        }
        if (isWrite) requireMutable(documentId, WorkspaceMutationPolicy.Mutation.WRITE)
        val file = resolveFile(documentId)
        if (file.isDirectory) throw notFound(R.string.saf_error_is_directory, documentId)
        // Pre-release audit fix (2026-09-02, security S9): [resolveFile]
        // validates containment on the CANONICAL path; opening the canonical
        // file keeps that TOCTOU window closed for reads and writes alike.
        if (!isWrite) {
            return try {
                ParcelFileDescriptor.open(file.canonicalFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: IOException) {
                throw notFound(R.string.saf_error_cannot_open, documentId, e.detail())
            }
        }
        // Append is additive by definition and a proxy descriptor cannot
        // reproduce MODE_APPEND's "write lands at EOF" semantics; keep it a
        // direct descriptor (the only mode where a partial write is not a
        // truncated document).
        if (mode == "wa") {
            return try {
                ParcelFileDescriptor.open(
                    file.canonicalFile,
                    ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_APPEND
                )
            } catch (e: IOException) {
                throw notFound(R.string.saf_error_cannot_open, documentId, e.detail())
            }
        }
        // Every truncating/partial write goes through staging: the destination
        // name never exposes a half-copied file (see AtomicDocumentWriteSession).
        return try {
            val root = rootOf(documentId)
            val guestPath = guestPathOf(documentId)
            AtomicDocumentWriteSession.newDescriptor(
                storageManager = requireAppContext()
                    .getSystemService(StorageManager::class.java),
                root = root,
                guestPath = guestPath,
                copyExisting = mode == "rw",
                onReleased = { notifyChanged(documentId) }
            )
        } catch (e: IOException) {
            throw notFound(R.string.saf_error_cannot_open, documentId, e.detail())
        } catch (e: SecurityException) {
            throw notFound(
                R.string.saf_error_cannot_open,
                documentId,
                e.message ?: e.javaClass.simpleName
            )
        }
    }

    // ── Issue #8: the write surface (create / delete / rename) ─────────

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String
    ): String {
        requireMutable(parentDocumentId, WorkspaceMutationPolicy.Mutation.CREATE)
        val parent = resolveFile(parentDocumentId).also { checkIsDirectory(it, parentDocumentId) }
        val name = validateDisplayName(displayName)
        val target = File(parent, name)
        // Canonical containment BEFORE creating: a crafted name could not
        // escape (no separators survive validateDisplayName), but the check
        // also refuses to create through a symlinked parent's escape.
        checkContained(target, rootOf(parentDocumentId), parentDocumentId)
        if (target.exists()) {
            throw notFound(R.string.saf_error_already_exists_in, name, parentDocumentId)
        }
        val created = if (mimeType == Document.MIME_TYPE_DIR) {
            target.mkdir()
        } else {
            try {
                target.createNewFile()
            } catch (e: IOException) {
                throw notFound(R.string.saf_error_cannot_create, name, e.detail())
            }
        }
        if (!created) throw notFound(R.string.saf_error_cannot_create_in, name, parentDocumentId)
        val documentId = LinexaDocumentsMapping.childDocumentId(parentDocumentId, name)
        notifyChanged(documentId)
        notifyChanged(parentDocumentId)
        return documentId
    }

    override fun deleteDocument(documentId: String) {
        requireMutable(documentId, WorkspaceMutationPolicy.Mutation.DELETE)
        val file = resolveFile(documentId)
        val parentId = parentDocumentIdOf(documentId)
        val deleted = if (file.isDirectory) {
            file.deleteRecursivelyAllowingReadOnly()
        } else {
            file.delete()
        }
        if (!deleted) {
            // FilesContract: clients handle a delete failure via the thrown
            // exception; a partial recursive delete surfaces honestly.
            throw notFound(R.string.saf_error_cannot_delete, documentId)
        }
        notifyChanged(documentId)
        parentId?.let { notifyChanged(it) }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        requireMutable(documentId, WorkspaceMutationPolicy.Mutation.RENAME)
        val file = resolveFile(documentId)
        val name = validateDisplayName(displayName)
        val parent = file.parentFile
            ?: throw notFound(R.string.saf_error_no_parent, documentId)
        val target = File(parent, name)
        checkContained(target, rootOf(documentId), documentId)
        if (target.exists()) {
            throw notFound(R.string.saf_error_already_exists, name)
        }
        if (!file.renameTo(target)) {
            throw notFound(R.string.saf_error_cannot_rename, documentId, name)
        }
        val renamedId = rebaseDocumentId(documentId, file.name, name)
        notifyChanged(documentId)
        notifyChanged(renamedId)
        parentDocumentIdOf(renamedId)?.let { notifyChanged(it) }
        return renamedId
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = LinexaDocumentsMapping.decode(parentDocumentId) ?: return false
        val child = LinexaDocumentsMapping.decode(documentId) ?: return false
        return when (parent) {
            is Decoded.ContainersRoot ->
                child is Decoded.Workspace || child is Decoded.ContainersFile
            is Decoded.Workspace ->
                child is Decoded.ContainersFile && child.workspaceId == parent.workspaceId
            is Decoded.ContainersFile ->
                child is Decoded.ContainersFile && child.workspaceId == parent.workspaceId &&
                    child.relativeSegments.size > parent.relativeSegments.size &&
                    child.relativeSegments.take(parent.relativeSegments.size) == parent.relativeSegments
            is Decoded.PublicRoot ->
                child is Decoded.PublicFile
            is Decoded.PublicFile ->
                child is Decoded.PublicFile &&
                    child.relativeSegments.size > parent.relativeSegments.size &&
                    child.relativeSegments.take(parent.relativeSegments.size) == parent.relativeSegments
        }
    }

    // ── Resolution ─────────────────────────────────────────────────────

    private fun decodeOrThrow(documentId: String): Decoded =
        LinexaDocumentsMapping.decode(documentId)
            ?: throw notFound(R.string.saf_refused_unknown_document, documentId)

    /**
     * Resolves a file (or directory) document ID to a [File], enforcing
     * containment: the decoded segments are validated by the mapping layer
     * and the result is re-checked canonically so a symlink inside the
     * rootfs can never carry access outside its root.
     */
    private fun resolveFile(documentId: String): File {
        val decoded = decodeOrThrow(documentId)
        val (root, segments) = when (decoded) {
            is Decoded.ContainersFile -> resolveRootfs(decoded.workspaceId) to decoded.relativeSegments
            is Decoded.PublicFile -> publicSharedDir() to decoded.relativeSegments
            else -> throw notFound(R.string.saf_error_not_under_root, documentId)
        }
        val candidate = segments.fold(root) { acc, segment -> File(acc, segment) }
        // Staging files are the provider's private write buffers. Even a
        // client that guessed the UUID-shaped id gets "not found" instead of
        // a handle it could read or truncate mid-install.
        if (AtomicTreeWriter.isStagingName(candidate.name)) {
            throw notFound(R.string.saf_error_does_not_exist, documentId)
        }
        checkContained(candidate, root, documentId)
        if (!candidate.exists()) {
            throw notFound(R.string.saf_error_does_not_exist, documentId)
        }
        return candidate
    }

    /** Canonical containment check — the one rule every access goes through. */
    private fun checkContained(candidate: File, root: File, documentId: String) {
        val rootCanonical = canonicalOrThrow(root)
        val candidateCanonical = try {
            candidate.canonicalFile
        } catch (e: IOException) {
            throw notFound(R.string.saf_error_cannot_resolve, documentId, e.detail())
        }
        if (!candidateCanonical.path.startsWith(rootCanonical.path + File.separator) &&
            candidateCanonical.path != rootCanonical.path
        ) {
            throw notFound(R.string.saf_error_escapes_root, documentId)
        }
    }

    /** The containment root for a document id (its workspace rootfs or the shared dir). */
    private fun rootOf(documentId: String): File = when (val decoded = decodeOrThrow(documentId)) {
        is Decoded.ContainersFile -> resolveRootfs(decoded.workspaceId)
        is Decoded.Workspace -> resolveRootfs(decoded.workspaceId)
        is Decoded.PublicFile, is Decoded.PublicRoot -> publicSharedDir()
        is Decoded.ContainersRoot -> workspacesBaseDir()
    }

    /**
     * Rewrites the LAST segment of [documentId] after a successful rename —
     * the id shape stays "{parent}/{newName}" with the mapping's structural
     * colon rules for direct root children.
     */
    private fun rebaseDocumentId(documentId: String, oldName: String, newName: String): String {
        val parentId = documentId.removeSuffix(oldName).trimEnd('/')
        return LinexaDocumentsMapping.childDocumentId(parentId, newName)
    }

    /**
     * Enforces [WorkspaceMutationPolicy] before any destructive or writable
     * filesystem call. One helper so the policy cannot drift between methods.
     */
    private fun requireMutable(documentId: String, mutation: WorkspaceMutationPolicy.Mutation) {
        val decision = WorkspaceMutationPolicy.check(
            documentId = documentId,
            mutation = mutation,
            liveness = ::isWorkspaceActive,
            // Enforcement also follows symlinks; the listing flags below stay
            // lexical so that browsing a folder does not stat every child.
            bindMounts = { workspaceId, segments ->
                isBindMounted(workspaceId, segments) || linksIntoBindMount(workspaceId, segments)
            }
        )
        if (decision is WorkspaceMutationPolicy.Decision.Refused) {
            throw FileNotFoundException(
                appContext?.let(decision::localizedReason) ?: decision.reason
            )
        }
    }

    /** Whether [mutation] is currently permitted (used to advertise flags). */
    private fun mutationAllowed(
        documentId: String,
        mutation: WorkspaceMutationPolicy.Mutation
    ): Boolean = WorkspaceMutationPolicy.check(
        documentId = documentId,
        mutation = mutation,
        liveness = ::isWorkspaceActive,
        bindMounts = ::isBindMounted
    ) is WorkspaceMutationPolicy.Decision.Allowed

    /**
     * True when the path is served by a PRoot bind mount this layer cannot
     * write (`/proc`, `/sys`, `/dev`, `/run`, or a `launch.bindMounts`
     * destination). `/mnt/shared` is excluded because the provider maps it to
     * the real external folder. Fails closed: an unresolvable workspace is
     * treated as bind-mounted so a race cannot open a host-side shadow write.
     */
    private fun isBindMounted(workspaceId: String, relativeSegments: List<String>): Boolean {
        if (relativeSegments.isEmpty()) return false
        val guest = "/" + relativeSegments.joinToString("/")
        return try {
            val ctx = queryContext.get()
            val cached = ctx?.bindPrefixesByWorkspace?.get(workspaceId)
            val prefixes = if (cached != null) {
                cached
            } else {
                dependencies().workspaceRootfsLocator()
                    .viewFor(workspaceId)
                    ?.excludedGuestPrefixes
                    .orEmpty()
                    .also { ctx?.bindPrefixesByWorkspace?.put(workspaceId, it) }
            }
            prefixes.any { prefix ->
                val normalized = prefix.trimEnd('/')
                normalized.isNotEmpty() &&
                    normalized != LinexaDocumentsMapping.SHARED_GUEST_PATH &&
                    (guest == normalized || guest.startsWith("$normalized/"))
            }
        } catch (e: Exception) {
            Logger.w(tag, "bind-mount check failed for $guest — refusing mutation: ${e.message}")
            true
        }
    }

    /**
     * True when a symlink inside the rootfs leads this path into a bind mount.
     * The provider works on canonical files, so the write would land in the
     * hidden rootfs directory under the mount (`/mnt/shared` included: only a
     * path that *names* it is mapped to the real folder). Fails closed.
     */
    private fun linksIntoBindMount(workspaceId: String, relativeSegments: List<String>): Boolean {
        if (relativeSegments.isEmpty()) return false
        val guest = "/" + relativeSegments.joinToString("/")
        val shared = LinexaDocumentsMapping.SHARED_GUEST_PATH
        if (guest == shared || guest.startsWith("$shared/")) return false
        return try {
            val view = dependencies().workspaceRootfsLocator().viewFor(workspaceId) ?: return false
            val resolved = view.followLinks(guest, followFinal = true)
            resolved != guest && view.excludedGuestPrefixes.any { prefix ->
                val normalized = prefix.trimEnd('/')
                normalized.isNotEmpty() &&
                    (resolved == normalized || resolved.startsWith("$normalized/"))
            }
        } catch (e: Exception) {
            Logger.w(tag, "link check failed for $guest — refusing mutation: ${e.message}")
            true
        }
    }

    /**
     * The guest path of a document id, expressed the way
     * [com.fem.linexa.core.filesystem.AtomicTreeWriter] expects (absolute
     * inside the document's own containment root).
     */
    private fun guestPathOf(documentId: String): String =
        when (val decoded = decodeOrThrow(documentId)) {
            is Decoded.ContainersFile -> "/" + decoded.relativeSegments.joinToString("/")
            is Decoded.PublicFile -> "/" + decoded.relativeSegments.joinToString("/")
            else -> throw notFound(R.string.saf_error_not_under_root, documentId)
        }

    /**
     * The authoritative liveness query. [SessionManager] is a singleton and
     * `getState` is a map read, so this is safe on a binder thread.
     *
     * Fail-closed: if the dependency graph or the state read throws, a
     * mutation is refused. A stale `Running` merely makes the user stop the
     * workspace; a stale `Stopped` would delete a live rootfs.
     */
    private fun isWorkspaceActive(workspaceId: String): Boolean {
        val ctx = queryContext.get()
        ctx?.activeByWorkspace?.get(workspaceId)?.let { return it }
        val active = try {
            when (dependencies().sessionManager().getState(workspaceId)) {
                is RuntimeState.Running, is RuntimeState.Starting, is RuntimeState.Stopping -> true
                else -> false
            }
        } catch (e: Exception) {
            Logger.w(tag, "liveness check failed for $workspaceId — refusing mutation: ${e.message}")
            true
        }
        ctx?.activeByWorkspace?.put(workspaceId, active)
        return active
    }

    /** Parent document id for observer notification; null for a virtual root. */
    private fun parentDocumentIdOf(documentId: String): String? {
        val slash = documentId.lastIndexOf('/')
        if (slash > 0) return documentId.substring(0, slash)
        return when {
            documentId.startsWith("${LinexaDocumentsMapping.ROOT_CONTAINERS}:") ->
                LinexaDocumentsMapping.ROOT_CONTAINERS
            documentId.startsWith("${LinexaDocumentsMapping.ROOT_PUBLIC}:") ->
                LinexaDocumentsMapping.ROOT_PUBLIC
            else -> null
        }
    }

    /**
     * Best-effort `ContentResolver` notification. A failure here must never
     * fail the filesystem operation that already succeeded.
     */
    private fun notifyChanged(documentId: String) {
        val context = appContext ?: return
        try {
            context.contentResolver.notifyChange(
                DocumentsContract.buildDocumentUri(
                    "${context.packageName}.docs",
                    documentId
                ),
                null
            )
        } catch (e: Exception) {
            Logger.w(tag, "notifyChange($documentId) failed: ${e.message}")
        }
    }

    /**
     * Client-supplied display names must be single, safe path segments —
     * no separators, no dot segments, no control characters. This is the
     * create/rename half of [LinexaDocumentsMapping]'s decode rules.
     */
    private fun validateDisplayName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.any { it.isISOControl() } ||
            AtomicTreeWriter.isStagingName(name)
        ) {
            throw notFound(R.string.saf_error_invalid_name, raw)
        }
        return name
    }

    private fun resolveRootfs(workspaceId: String): File {
        if (workspaceId.isBlank()) throw notFound(R.string.saf_error_empty_workspace_id)
        val fileManager = dependencies().workspaceFileManager()
        val rootfs = fileManager.getRootfsPath(workspaceId)
        val baseCanonical = canonicalOrThrow(fileManager.getWorkspaceBasePath(workspaceId))
        val rootfsCanonical = canonicalOrThrow(rootfs)
        if (!rootfsCanonical.path.startsWith(baseCanonical.path + File.separator)) {
            throw notFound(R.string.saf_error_workspace_escapes, workspaceId)
        }
        if (!rootfs.isDirectory) {
            throw notFound(R.string.saf_error_workspace_missing, workspaceId)
        }
        return rootfs
    }

    private fun canonicalOrThrow(file: File): File = try {
        file.canonicalFile
    } catch (e: IOException) {
        throw notFound(R.string.saf_error_cannot_resolve_path, file.path, e.detail())
    }

    private fun checkIsDirectory(file: File, documentId: String) {
        if (!file.isDirectory) throw notFound(R.string.saf_error_not_directory, documentId)
    }

    /** Localized [FileNotFoundException] for SAF clients; [args] fill the resource. */
    private fun notFound(@StringRes messageRes: Int, vararg args: Any): FileNotFoundException =
        FileNotFoundException(requireAppContext().linexaString(messageRes, *args))

    /** IOException detail without smuggling a literal "null" into a UI message. */
    private fun Throwable.detail(): String = message ?: javaClass.simpleName

    /** {externalFilesDir}/shared — same location PRootLauncher binds as /mnt/shared. */
    private fun publicSharedDir(): File =
        File(requireAppContext().getExternalFilesDir(null), "shared")

    /** {filesDir}/workspaces — the parent of every workspace's directory. */
    private fun workspacesBaseDir(): File =
        dependencies().workspaceFileManager().getWorkspaceBasePath("")

    private fun requireAppContext(): Context =
        appContext ?: throw IllegalStateException("LinexaDocumentsProvider.onCreate never ran")

    // ── Workspace listing (DB + disk truth, like RuntimeService) ────────

    /**
     * the provider-owned workspace index. Constructed lazily because
     * ContentProvider queries may precede Hilt readiness; every failure
     * inside the cache stays fail-open (empty-but-valid listing, issue #8).
     */
    @Volatile
    private var browsableWorkspaceCache: BrowsableWorkspaceCache? = null

    private fun browsableCache(): BrowsableWorkspaceCache {
        browsableWorkspaceCache?.let { return it }
        synchronized(this) {
            browsableWorkspaceCache?.let { return it }
            val deps = dependencies()
            return BrowsableWorkspaceCache(
                repository = deps.workspaceRepository(),
                validator = deps.workspaceLaunchValidator(),
                // a client that queried before the collector's
                // first emission gets an empty listing for that one call; this
                // tells the resolver to re-query the Containers directory
                // instead of leaving the view empty until the user navigates.
                onFirstRowsPublished = { notifyChanged(LinexaDocumentsMapping.ROOT_CONTAINERS) }
            ).also { browsableWorkspaceCache = it }
        }
    }

    /**
     * the cache itself is fail-open for repository/disk failures, but
     * resolving the Hilt entry point can still throw (a query before Hilt is
     * ready, or a construction failure). The pre-cache listing helper caught
     * every such failure and returned an empty-but-valid listing (issue #8);
     * these two wrappers keep exactly that contract at the query boundary.
     */
    private fun browsableWorkspacesOrEmpty(): List<BrowsableWorkspaceCache.BrowsableWorkspace> =
        try {
            browsableCache().browsableWorkspaces()
        } catch (e: Exception) {
            Logger.w(tag, "workspace listing failed — returning empty: ${e.message}")
            emptyList()
        }

    private fun findBrowsableOrNull(workspaceId: String): BrowsableWorkspaceCache.BrowsableWorkspace? =
        try {
            browsableCache().find(workspaceId)
        } catch (e: Exception) {
            Logger.w(tag, "workspace lookup failed — using the id fallback: ${e.message}")
            null
        }

    // ── Cursor helpers ─────────────────────────────────────────────────

    private fun cursor(
        projection: Array<out String>?,
        columns: Array<String>,
        fill: (MatrixCursor) -> Unit
    ): Cursor {
        val filtered = projection?.filter { it in columns }?.toTypedArray() ?: columns
        return MatrixCursor(filtered).also(fill)
    }

    /**
     * Resolve provider-visible text in the app-selected language. The English
     * fallback keeps the provider usable in framework harnesses where
     * [onCreate] has not run (appContext is null).
     */
    private fun localized(@StringRes resId: Int, fallback: String, vararg args: Any): String =
        appContext?.linexaString(resId, *args) ?: fallback

    private fun addRootRow(c: MatrixCursor, rootId: String, title: String, summary: String, availableBytes: Long) {
        c.newRow()
            .add(Root.COLUMN_ROOT_ID, rootId)
            .add(Root.COLUMN_DOCUMENT_ID, LinexaDocumentsMapping.rootDocumentId(rootId))
            .add(Root.COLUMN_TITLE, title)
            .add(Root.COLUMN_SUMMARY, summary)
            // Issue #8: the app's own launcher icon — the standard root-icon
            // channel (managers load it from the provider's package
            // resources). Managers that instead fall back to the package
            // icon resolve the same graphic.
            // Issue #3 (2026-09-04) BUGFIX: the roots used to advertise ONLY
            // FLAG_SUPPORTS_IS_CHILD, and that is exactly why the "Linexa"
            // root vanished from file-transfer pickers while it browsed fine
            // in the Files app: DocumentsUI filters destination lists for
            // create/move/copy/save actions on Root.FLAG_SUPPORTS_CREATE.
            // (FLAG_LOCAL would also help, but it is an @hide constant — the
            // platform stubs expose no such field, which the compiler just
            // proved — so CREATE is the advertised capability here.)
            .add(Root.COLUMN_ICON, requireAppContext().applicationInfo.icon)
            .add(
                Root.COLUMN_FLAGS,
                Root.FLAG_SUPPORTS_IS_CHILD or
                    Root.FLAG_SUPPORTS_CREATE
            )
            .add(Root.COLUMN_AVAILABLE_BYTES, availableBytes)
    }

    /**
     * Capability flags are computed from the SAME policy the mutations
     * enforce. Before this, every directory advertised create/write even when
     * `createDocument` would refuse it, so DocumentsUI offered destinations
     * that failed at the last step. A running workspace's system folders now
     * advertise no write capability at all, while `/home` and `/tmp` still do.
     */
    private fun dirFlags(documentId: String): Int {
        var flags = 0
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.CREATE)) {
            flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        }
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.DELETE)) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE
        }
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.RENAME)) {
            flags = flags or Document.FLAG_SUPPORTS_RENAME
        }
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.WRITE)) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        return flags
    }

    private fun fileFlags(documentId: String): Int {
        var flags = 0
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.WRITE)) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.DELETE)) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE
        }
        if (mutationAllowed(documentId, WorkspaceMutationPolicy.Mutation.RENAME)) {
            flags = flags or Document.FLAG_SUPPORTS_RENAME
        }
        return flags
    }

    private fun addDirRow(c: MatrixCursor, documentId: String, displayName: String, dir: File) {
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, documentId)
            .add(Document.COLUMN_DISPLAY_NAME, displayName)
            .add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
            .add(Document.COLUMN_FLAGS, dirFlags(documentId))
            .add(Document.COLUMN_SIZE, 0L)
            .add(Document.COLUMN_LAST_MODIFIED, dir.lastModified())
    }

    private fun addFileRow(c: MatrixCursor, documentId: String, file: File) {
        c.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, documentId)
            .add(Document.COLUMN_DISPLAY_NAME, file.name)
            .add(Document.COLUMN_MIME_TYPE, mimeTypeOf(file))
            .add(Document.COLUMN_FLAGS, fileFlags(documentId))
            .add(Document.COLUMN_SIZE, if (file.isDirectory) 0L else file.length())
            .add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
    }

    private fun addChildRows(c: MatrixCursor, dir: File, parentDocumentId: String) {
        val children = providerVisibleChildren(dir).toTypedArray()
        orderChildRows(children).forEach { row ->
            val childId = LinexaDocumentsMapping.childDocumentId(parentDocumentId, row.name)
            if (row.isDirectory) {
                addDirRow(c, childId, row.name, row.file)
            } else {
                addFileRow(c, childId, row.file)
            }
        }
    }

    /**
     * MIME type for a file. `MimeTypeMap` is the platform's own extension map
     * (it covers images, audio, video, archives and documents), but it misses
     * a number of formats common in a Linux workspace. Those get an explicit
     * entry so the Files app and document pickers do not treat a `.mkv`, `.7z`
     * or `.apk` as an opaque `application/octet-stream` — a wrong MIME makes
     * Android refuse to hand the file to the right app.
     */
    private fun mimeTypeOf(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val lower = file.name.lowercase()
        FALLBACK_MIME[lower]?.let { return it }
        val extension = file.extension.lowercase()
        if (extension.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: FALLBACK_MIME[extension]
            ?: "application/octet-stream"
    }

    private fun bytesAvailable(dir: File): Long = try {
        StatFs(dir.parentFile?.path ?: dir.path).availableBytes
    } catch (e: Exception) {
        Logger.w(tag, "availableBytes: ${e.message}")
        0L
    }

    companion object {
        /**
         * Types `MimeTypeMap` does not know but a Linux workspace frequently
         * contains. Keys are either full lower-cased names (for multi-dot
         * names such as `archive.tar.gz`) or bare extensions.
         */
        private val FALLBACK_MIME: Map<String, String> = mapOf(
            "tar.gz" to "application/gzip",
            "tgz" to "application/gzip",
            "xz" to "application/x-xz",
            "zst" to "application/zstd",
            "7z" to "application/x-7z-compressed",
            "rar" to "application/vnd.rar",
            "deb" to "application/vnd.debian.binary-package",
            "rpm" to "application/x-rpm",
            "apk" to "application/vnd.android.package-archive",
            "iso" to "application/x-iso9660-image",
            "img" to "application/octet-stream",
            "mkv" to "video/x-matroska",
            "flac" to "audio/flac",
            "opus" to "audio/opus",
            "m4a" to "audio/mp4",
            "webm" to "video/webm",
            "toml" to "application/toml",
            "yaml" to "application/yaml",
            "yml" to "application/yaml",
            "service" to "text/plain",
            "conf" to "text/plain",
            "log" to "text/plain",
            "sh" to "application/x-sh",
            "py" to "text/x-python",
            "kt" to "text/x-kotlin",
            "rs" to "text/x-rust",
            "sqlite" to "application/vnd.sqlite3",
            "db" to "application/vnd.sqlite3"
        )

        /**
         * Issue #8: the project entry's name in the Android Files app — the
         * app's own name, per the requirement ("Linexa or Linexa Project —
         * choose the name that best matches the rest of the application's
         * UI"). Also disambiguates from any other provider's "Containers".
         */
        const val ROOT_TITLE_LINEXA = "Linexa"
    }

    // ── Hilt ───────────────────────────────────────────────────────────

    private fun dependencies(): LinexaDocsEntryPoint {
        entryPoint?.let { return it }
        val context = appContext ?: throw IllegalStateException("LinexaDocumentsProvider.onCreate never ran")
        val resolved = EntryPointAccessors.fromApplication(context, LinexaDocsEntryPoint::class.java)
        entryPoint = resolved
        return resolved
    }
}

/**
 * Lazy Hilt access: ContentProvider.onCreate runs BEFORE Application.onCreate,
 * so the Hilt component does not exist yet when the provider starts. The
 * entry point is therefore resolved on first query (binder thread, always
 * well after startup) rather than in onCreate.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface LinexaDocsEntryPoint {
    fun workspaceRepository(): WorkspaceRepository
    fun workspaceLaunchValidator(): WorkspaceLaunchValidator
    fun workspaceFileManager(): WorkspaceFileManager
    fun workspaceRootfsLocator(): WorkspaceRootfsLocator
    fun sessionManager(): SessionManager
}
