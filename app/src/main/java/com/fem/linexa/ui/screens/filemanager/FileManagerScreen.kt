package com.fem.linexa.ui.screens.filemanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fem.linexa.R
import com.fem.linexa.core.format.FileSizeFormatter
import com.fem.linexa.domain.filemanager.FileInfo
import com.fem.linexa.domain.filemanager.transfer.CollisionPolicy
import com.fem.linexa.domain.resource.WorkspaceStorage
import com.fem.linexa.service.runtime.container.WorkspaceHomeLayout
import com.fem.linexa.service.transfer.FileTransferEngine
import com.fem.linexa.ui.components.haven.HButton
import com.fem.linexa.ui.components.haven.HCard
import com.fem.linexa.ui.components.haven.HChevron
import com.fem.linexa.ui.components.haven.HChip
import com.fem.linexa.ui.components.haven.HDialog
import com.fem.linexa.ui.components.haven.HEmpty
import com.fem.linexa.ui.components.haven.HError
import com.fem.linexa.ui.components.haven.HField
import com.fem.linexa.ui.components.haven.HHairline
import com.fem.linexa.ui.components.haven.HIconCircle
import com.fem.linexa.ui.components.haven.havenShape
import com.fem.linexa.ui.components.haven.HIconGhost
import com.fem.linexa.ui.components.haven.HLoading
import com.fem.linexa.ui.components.haven.HMenu
import com.fem.linexa.ui.components.haven.HMenuItem
import com.fem.linexa.ui.components.haven.HRic
import com.fem.linexa.ui.components.haven.HRow
import com.fem.linexa.ui.components.haven.HSearchMorphBar
import com.fem.linexa.ui.components.haven.HSectionHeader
import com.fem.linexa.ui.components.haven.HSheet
import com.fem.linexa.ui.components.haven.HSpinner
import com.fem.linexa.ui.components.haven.HStorageBar
import com.fem.linexa.ui.components.haven.HSubHeader
import com.fem.linexa.ui.components.haven.HavenButtonSize
import com.fem.linexa.ui.components.haven.HavenButtonVariant
import com.fem.linexa.ui.components.haven.HavenScreen
import com.fem.linexa.ui.components.haven.ItemPhase
import com.fem.linexa.ui.components.haven.LocalHavenMotions
import com.fem.linexa.ui.components.haven.havenChipShape
import com.fem.linexa.ui.components.haven.motionItem
import com.fem.linexa.ui.components.haven.rememberEnteringKeys
import com.fem.linexa.ui.i18n.EmbeddedLinuxSurface
import com.fem.linexa.ui.theme.haven.HavenDim
import com.fem.linexa.ui.theme.haven.HavenScript
import com.fem.linexa.ui.theme.haven.HavenStyle
import com.fem.linexa.ui.theme.haven.HavenTheme
import com.fem.linexa.ui.theme.haven.HavenType
import com.fem.linexa.ui.theme.haven.ShapeRole
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * File Manager — concept A shell (2026-12 visual pass).
 *
 * Two surfaces inside one screen:
 *
 *  - Screen A, the OVERVIEW ([showOverview]): a "Files" page header, the two
 *    storage cards, a two-column shortcut grid (Linux places + Android phone
 *    folders) and one compact import card.
 *  - Screen B, a DIRECTORY: a search-morphing header, optional search filter
 *    chips, the detail/compact/grid list, a floating view & sort panel, a
 *    selection or clipboard dock, and a plus button with a horizontal speed
 *    dial for creation + import.
 *
 * The overview is gated by explicit [FileManagerScreenState.showOverview]
 * state, never by `currentPath == "/"` — "/" is a real navigable listing.
 *
 * Logic is untouched: same [FileManagerViewModel] wiring, same SAF launchers,
 * same BackHandler contract (back closes the in-place file viewer first, then
 * search, then a floating panel, then selection, then goes up a directory).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileManagerScreen(
    viewModel: FileManagerViewModel,
    workspaceName: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    // ONE consolidated state collected once,
    // replacing 17 root-level `collectAsState()` subscriptions (one of them,
    // `mode`, was collected but never read anywhere in this file — the
    // browser mode drives ViewModel behavior, not this screen) plus 2 more
    // inside the overview branch. The locals below keep the body unchanged:
    // every read that used to be its own subscription is now a field of
    // [state]. Children still receive individual fields, so an unchanged
    // child skips instead of recomposing because some other flow moved.
    val state by viewModel.screenState.collectAsState()
    // 2026-11-13 unified home architecture: Home and Root Home are resolved
    // from the workspace's passwd identity, not from "/root" and not from the
    // Android process environment. This separate one-time subscription cannot
    // paint a wrong path: the flow starts at the normal-user default and only
    // changes once the resolved account arrives.
    val homes by viewModel.homes.collectAsState()
    // Binary-transfer state and preview payloads are collected separately on
    // purpose: they keep updating while this screen is not composed (a
    // transfer outlives navigation), and folding them into the 19-flow
    // snapshot would make every 100 ms progress tick recompose the list.
    val transferState by viewModel.transferState.collectAsState()
    val previewImage by viewModel.previewImage.collectAsState()
    val previewNotice by viewModel.previewNotice.collectAsState()
    val uiState = state.uiState
    val currentPath = state.currentPath
    val androidStorage = state.androidStorage
    var androidPlaces by remember { mutableStateOf<List<FileManagerViewModel.AndroidPlace>>(emptyList()) }
    val showOverview = state.showOverview
    // Bumped by the overview refresh action so the Android folder list (which
    // only changes on a real permission/volume change) is re-read on demand.
    var overviewRefresh by remember { mutableStateOf(0) }
    // The overview owns the Android folder list and the StatFs reading: load
    // both whenever it is shown (they were previously only loaded after the
    // user had already switched to Android mode — i.e. never visible here).
    LaunchedEffect(showOverview, overviewRefresh) {
        if (showOverview) {
            androidPlaces = viewModel.androidPlaces()
            viewModel.refreshAndroidStorage()
        }
    }
    val files = state.files
    val visibleFiles = state.visibleFiles
    // Entrance motion for rows that appear within one directory. The scope is
    // the current path: navigating folders swaps the whole list with no
    // enter/leave (that is navigation, not an edit of the collection).
    val fileMotions = LocalHavenMotions.current
    val searchQuery = state.searchQuery
    val sort = state.sort
    val operationMessage = state.operationMessage
    val viewingFile = state.viewingFile
    val fileContent = state.fileContent
    val pendingTransfer = state.pendingTransfer
    // Issue #9 (2026-09-03): selection mode, editor and inspection state.
    val selectedPaths = state.selectedPaths
    val editorState = state.editorState
    val inspectedFile = state.inspectedFile

    // ── Concept A locals (UI shell only; no ViewModel behavior) ──────────
    // View mode, hidden-file visibility, the active search quick-filter, the
    // view & sort panel and the plus speed dial are presentation state. They
    // intentionally do not survive leaving the screen, but the search field's
    // open state does survive rotation (it is a rememberSaveable primitive).
    var viewMode by remember { mutableStateOf(FileViewMode.DETAILED) }
    var showHidden by remember { mutableStateOf(false) }
    var quickFilter by remember { mutableStateOf(FileQuickFilter.ALL) }
    var viewPanelOpen by remember { mutableStateOf(false) }
    var createDialOpen by remember { mutableStateOf(false) }
    // Two-step delete in the selection dock: the first tap arms, the second
    // performs. Any selection change disarms it (see the effect below).
    var deleteArmed by remember { mutableStateOf(false) }
    var searchActive by rememberSaveable { mutableStateOf(searchQuery.isNotBlank()) }
    val selectionMode = selectedPaths.isNotEmpty()
    // Selection and the search field are mutually exclusive chrome: while
    // something is selected the header belongs to the selection, so search is
    // forced closed (its query is kept until the user clears it).
    val searchOpen = searchActive && !selectionMode

    // A different directory is a new browsing context: close the transient
    // chrome the previous folder owned. The comparison against the remembered
    // path keeps a rotation-restored search field open when the path did not
    // actually change.
    var lastVisitedPath by rememberSaveable { mutableStateOf(currentPath) }
    LaunchedEffect(currentPath) {
        if (lastVisitedPath != currentPath) {
            lastVisitedPath = currentPath
            searchActive = false
            quickFilter = FileQuickFilter.ALL
            deleteArmed = false
            createDialOpen = false
            viewPanelOpen = false
        }
    }
    LaunchedEffect(showOverview) {
        createDialOpen = false
        viewPanelOpen = false
    }
    LaunchedEffect(selectedPaths.size) { deleteArmed = false }
    LaunchedEffect(selectionMode) { if (selectionMode) searchActive = false }
    // The displayed projection: hidden-file and quick-filter rules apply only
    // to the rendered list, never to the ViewModel's visibleFiles source.
    val displayFiles = remember(visibleFiles, quickFilter, showHidden) {
        visibleFiles.filter { fileInfo ->
            (showHidden || !fileInfo.name.startsWith('.')) &&
                quickFilter.matches(fileInfo)
        }
    }
    // The quick filters are part of the search chrome: when the field closes,
    // the next search starts from All instead of inheriting the last chip.
    LaunchedEffect(searchOpen) {
        if (!searchOpen) quickFilter = FileQuickFilter.ALL
    }
    val fileEntering = rememberEnteringKeys(displayFiles, scope = currentPath) { it.path }
    // One resolver for tap semantics shared by the detail, compact and grid
    // layouts: selecting toggles, folders navigate, editable files edit, the
    // rest open the viewer.
    val openEntry: (FileInfo) -> Unit = { fileInfo ->
        if (selectionMode) {
            viewModel.toggleSelection(fileInfo)
        } else if (fileInfo.isDirectory) {
            viewModel.navigateTo(fileInfo.path)
        } else if (FileTypes.isEditable(fileInfo.name)) {
            viewModel.editFile(fileInfo)
        } else {
            viewModel.viewFile(fileInfo)
        }
    }
    // One refresh action for both surfaces: the listing (directory), the two
    // storage readings and the Android folder list.
    val refreshEverything: () -> Unit = {
        if (!showOverview) viewModel.navigateTo(currentPath, force = true)
        viewModel.refreshStorage()
        viewModel.refreshAndroidStorage()
        overviewRefresh++
    }

    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var showCreateFileDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf<FileInfo?>(null) }
    var showRenameDialog by remember { mutableStateOf<FileInfo?>(null) }
    // Issue #10 (2026-09-04): ZArchiver-style interaction — long-pressing an
    // entry opens THIS bottom action sheet instead of per-row action buttons.
    var actionSheetFile by remember { mutableStateOf<FileInfo?>(null) }
    // the entry whose export destination is being picked. SAF returns
    // only a Uri, so the target has to be remembered across the launcher.
    var exportTarget by remember { mutableStateOf<FileInfo?>(null) }
    // HAVEN: the kit has no snackbar host, so the operation message renders as
    // an animated toast pill; [toastLine] keeps the text visible during the
    // exit animation after the ViewModel clears the message.
    var toastLine by remember { mutableStateOf<String?>(null) }

    // 2026-12 overhaul: ONE picker for any number of files, plus a tree picker
    // for whole folders. File names/sizes come from the providers themselves;
    // nothing is inferred from the URI or the extension.
    var pendingImportUris by remember { mutableStateOf<List<Uri>?>(null) }
    var pendingImportTree by remember { mutableStateOf<Uri?>(null) }
    // The policy dialog is only for real collisions. Until the destination
    // check proves one exists, the picker result stays pending without
    // showing the dialog; a clean import starts straight away.
    var pendingImportNeedsPolicy by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        if (viewModel.importDestination() == null) {
            Toast.makeText(context, R.string.file_manager_import_android_disabled, Toast.LENGTH_LONG)
                .show()
            return@rememberLauncherForActivityResult
        }
        pendingImportNeedsPolicy = false
        pendingImportTree = null
        pendingImportUris = uris
    }

    val folderImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (viewModel.importDestination() == null) {
            Toast.makeText(context, R.string.file_manager_import_android_disabled, Toast.LENGTH_LONG)
                .show()
            return@rememberLauncherForActivityResult
        }
        pendingImportNeedsPolicy = false
        pendingImportUris = null
        pendingImportTree = uri
    }

    // Decide whether the picked import actually conflicts with the
    // destination before asking for a collision policy. Most imports have no
    // collision and must start immediately instead of showing a misleading
    // "File already exists" dialog.
    LaunchedEffect(pendingImportUris, pendingImportTree) {
        val files = pendingImportUris
        val tree = pendingImportTree
        if (files == null && tree == null) return@LaunchedEffect
        val collides = runCatching {
            viewModel.hasImportCollision(files.orEmpty(), tree)
        }.getOrDefault(false)
        if (collides) {
            pendingImportNeedsPolicy = true
        } else {
            val started = if (tree != null) {
                viewModel.startFolderImport(tree, CollisionPolicy.KEEP_BOTH)
            } else {
                viewModel.startImport(files.orEmpty(), CollisionPolicy.KEEP_BOTH)
            }
            pendingImportUris = null
            pendingImportTree = null
            if (!started) {
                Toast.makeText(
                    context,
                    R.string.file_manager_transfer_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    LaunchedEffect(workspaceName) { viewModel.setWorkspaceLabel(workspaceName) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null && target != null) {
            viewModel.exportFileTo(target, uri)
        }
    }

    LaunchedEffect(operationMessage) {
        val message = operationMessage
        if (message != null) {
            toastLine = message
            delay(2600)
            viewModel.clearMessage()
        }
    }

    //  + consistency pass: system back must agree with the header
    // back circle. Before this BackHandler, system back bypassed closeFileViewer,
    // popped the FILE_MANAGER entry, and the next re-entry landed back inside the
    // file viewer because viewingFile was still set (the ViewModel is scoped to the
    // back-stack entry). Now: back closes the viewer if open, else falls through to
    // the NavController pop (which is what onBack does for this screen).
    // Issue #9: back unwinds editor first, then the viewer, then selection.
    var showEditorDiscardDialog by remember { mutableStateOf(false) }
    BackHandler(enabled = editorState != null) {
        if (editorState?.isDirty == true) {
            // Discarding unsaved edits silently would be data loss; confirm.
            showEditorDiscardDialog = true
        } else {
            viewModel.closeEditor()
        }
    }
    BackHandler(enabled = editorState == null && viewingFile != null) {
        viewModel.closeFileViewer()
    }
    BackHandler(enabled = editorState == null && viewingFile == null && viewModel.selectionActive) {
        viewModel.clearSelection()
    }

    // Hierarchical back: inside a listing, back goes UP a directory and, from
    // a storage root, returns to the overview — only the overview leaves the screen.
    BackHandler(
        enabled = editorState == null && viewingFile == null &&
            !viewModel.selectionActive && !showOverview
    ) {
        viewModel.navigateUp()
    }

    HavenScreen {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
            ) {
                if (editorState != null) {
                    // Issue #9: the text editor is a full-screen layer with
                    // its own header (dirty indicator + save), rendered ahead
                    // of both the viewer and the browser.
                    FileEditor(
                        state = editorState!!,
                        onTextChange = { viewModel.updateEditorText(it) },
                        onSave = { viewModel.saveEditor() },
                        onRequestClose = {
                            if (editorState?.isDirty == true) showEditorDiscardDialog = true
                            else viewModel.closeEditor()
                        }
                    )
                } else if (viewingFile != null) {
                    val viewerPath = viewingFile!!
                    // The subtitle is the mono `path · size` line: the size is
                    // derived from the loaded content, so it appears only once
                    // the text is actually in memory.
                    val viewerSubtitle = remember(viewerPath, fileContent, previewImage) {
                        buildString {
                            append(viewerPath)
                            when {
                                previewImage != null -> {
                                    append(" · ")
                                    append(previewImage!!.width)
                                    append("×")
                                    append(previewImage!!.height)
                                }
                                fileContent != null -> {
                                    append(" · ")
                                    append(FileSizeFormatter.format(fileContent!!.toByteArray().size.toLong()))
                                }
                            }
                        }
                    }
                    val clipLabel = stringResource(R.string.file_manager_clip_label)
                    HSubHeader(
                        title = viewerPath.substringAfterLast('/'),
                        subtitle = viewerSubtitle,
                        subtitleMono = true,
                        onBack = { viewModel.closeFileViewer() },
                        backContentDescription = stringResource(R.string.common_back),
                        trailing = {
                            HIconCircle(
                                iconRes = R.drawable.ic_haven_copy,
                                contentDescription = stringResource(R.string.file_manager_copy),
                                enabled = fileContent != null,
                                onClick = {
                                    fileContent?.let { content ->
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newPlainText(clipLabel, content))
                                        Toast.makeText(context, R.string.common_copied, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                        }
                    )
                    FileViewer(
                        path = viewerPath,
                        content = fileContent,
                        image = previewImage,
                        notice = previewNotice,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 20.dp, end = 20.dp, bottom = 20.dp)
                    )
                } else {
                    if (showOverview) {
                        // Concept A overview: "Files" title, the workspace name
                        // as a mono subtitle, and one refresh action.
                        HSubHeader(
                            title = stringResource(R.string.fm_files_title),
                            subtitle = workspaceName,
                            subtitleMono = true,
                            onBack = onBack,
                            backContentDescription = stringResource(R.string.common_back),
                            trailing = {
                                HIconCircle(
                                    iconRes = R.drawable.ic_haven_refresh,
                                    contentDescription = stringResource(R.string.common_refresh),
                                    onClick = refreshEverything
                                )
                            }
                        )
                        FileManagerOverview(
                            androidStorage = androidStorage,
                            androidPlaces = androidPlaces,
                            homes = homes,
                            workspaceStorage = state.storage,
                            workspaceStorageLoading = state.storageLoading,
                            onOpenAndroid = { viewModel.openAndroidStorage(it) },
                            onOpenLinux = { viewModel.openLinuxPlace(it) },
                            onGrantAccess = {
                                val pkg = Uri.parse("package:${context.packageName}")
                                try {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            pkg
                                        )
                                    )
                                } catch (e: Exception) {
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                                            )
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        // Concept A directory header: up, name + mono path, a
                        // view/sort action, and the search affordance. The
                        // search bar morphs over the whole header when active;
                        // while selecting, the header belongs to the selection.
                        DirectoryHeader(
                            title = when {
                                currentPath == "/" -> stringResource(R.string.fm_place_root)
                                currentPath == "/sdcard" -> stringResource(R.string.fm_android_title)
                                else -> currentPath.substringAfterLast('/').ifEmpty {
                                    stringResource(R.string.fm_files_title)
                                }
                            },
                            path = currentPath,
                            selectionMode = selectionMode,
                            selectedCount = selectedPaths.size,
                            searchOpen = searchOpen,
                            query = searchQuery,
                            onBack = { viewModel.navigateUp() },
                            onSearchActiveChange = { searchActive = it },
                            onQueryChange = viewModel::onSearchQueryChange,
                            onClearSelection = { viewModel.clearSelection() },
                            onSelectAll = {
                                displayFiles.forEach { target ->
                                    if (target.path !in selectedPaths) {
                                        viewModel.toggleSelection(target)
                                    }
                                }
                            },
                            onOpenViewPanel = { viewPanelOpen = true },
                            backContentDescription = stringResource(R.string.common_back)
                        )

                        // A transfer is a first-class operation, not a toast:
                        // the banner names the file in flight, its byte
                        // progress, the file count and a cancel action, and it
                        // stays visible across navigation because the engine
                        // owns the state.
                        transferState?.let { transfer ->
                            TransferBanner(
                                state = transfer,
                                onCancel = viewModel::cancelTransfer,
                                onDismiss = viewModel::dismissTransfer,
                                modifier = Modifier.padding(
                                    start = 20.dp,
                                    end = 20.dp,
                                    top = 4.dp,
                                    bottom = 6.dp
                                )
                            )
                        }

                        // Concept `.chips`: the quick filters only exist while
                        // the search field is open, and they narrow that search
                        // by entry kind.
                        if (searchOpen) {
                            SearchFilterChips(
                                active = quickFilter,
                                onSelect = { quickFilter = it }
                            )
                        }

                        // `ui` (not `state`): the screen-level `state` is the
                        //  consolidated snapshot; this subject narrows
                        // it to the browser's own sealed uiState.
                        when (val ui = uiState) {
                            is FileManagerUiState.Unbound -> HLoading(
                                fill = true,
                                label = stringResource(R.string.file_manager_unbound)
                            )

                            is FileManagerUiState.Loading -> HLoading(fill = true)

                            // a failed listing is no longer
                            // indistinguishable from an empty directory — the
                            // guest's reason is shown.
                            is FileManagerUiState.Error -> HError(title = ui.message, fill = true)

                            is FileManagerUiState.Ready -> when {
                                files.isEmpty() -> HEmpty(
                                    title = stringResource(R.string.file_manager_empty),
                                    iconRes = R.drawable.ic_haven_folder,
                                    fill = true
                                )

                                // The listing changed and the off-thread pass
                                // has not published yet; never flash "no
                                // results" for an empty query.
                                visibleFiles.isEmpty() && searchQuery.isBlank() -> HLoading(fill = true)

                                // A search that matches nothing is a different
                                // dead end from an empty folder: name the search
                                // and offer the one action that resolves it.
                                displayFiles.isEmpty() && searchQuery.isNotBlank() -> HEmpty(
                                    title = stringResource(R.string.fm_no_results_title),
                                    description = stringResource(R.string.fm_no_results_description),
                                    iconRes = R.drawable.ic_haven_folder,
                                    actionLabel = stringResource(R.string.fm_no_results_clear),
                                    onAction = viewModel::clearSearch,
                                    fill = true
                                )

                                // The quick filter can exclude every entry of a
                                // non-empty listing; the chips above stay
                                // visible, so this is not a dead end.
                                displayFiles.isEmpty() -> HEmpty(
                                    title = stringResource(R.string.file_manager_empty),
                                    iconRes = R.drawable.ic_haven_folder,
                                    fill = true
                                )

                                else -> FileRows(
                                    visibleFiles = displayFiles,
                                    selectedPaths = selectedPaths,
                                    selectionMode = selectionMode,
                                    viewMode = viewMode,
                                    entering = fileEntering,
                                    onOpen = openEntry,
                                    onLongPress = { actionSheetFile = it },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            if (editorState == null && viewingFile == null) {
                if (viewPanelOpen && !showOverview) {
                    ViewSortOverlay(
                        sort = sort,
                        viewMode = viewMode,
                        showHidden = showHidden,
                        onViewModeChange = { viewMode = it },
                        onToggleHidden = { showHidden = !showHidden },
                        onSortChange = { viewModel.onSortChange(it) },
                        onToggleDirection = { viewModel.toggleSortDirection() },
                        onDismiss = { viewPanelOpen = false }
                    )
                }

                if (showOverview) {
                    if (pendingTransfer != null) {
                        ClipboardDock(
                            onPaste = { viewModel.pasteInto(currentPath) },
                            onCancel = { viewModel.clearPendingTransfer() }
                        )
                    }
                } else if (selectionMode) {
                    SelectionDock(
                        canRename = selectedPaths.size == 1,
                        deleteArmed = deleteArmed,
                        onCopy = { viewModel.copySelectedToClipboard() },
                        onCut = { viewModel.cutSelectedToClipboard() },
                        onRename = {
                            files.firstOrNull { it.path == selectedPaths.first() }?.let {
                                showRenameDialog = it
                            }
                        },
                        onDelete = {
                            if (deleteArmed) {
                                viewModel.deleteSelected()
                                deleteArmed = false
                            } else {
                                deleteArmed = true
                            }
                        }
                    )
                } else if (pendingTransfer != null) {
                    ClipboardDock(
                        onPaste = { viewModel.pasteInto(currentPath) },
                        onCancel = { viewModel.clearPendingTransfer() }
                    )
                } else {
                    // Concept `.fab` + `.speed`: one add button that opens a
                    // horizontal dial of creation and import actions. The
                    // view/sort panel owns the bottom layer while it is open.
                    if (!viewPanelOpen) {
                        CreateDial(
                            open = createDialOpen,
                            importEnabled = viewModel.importDestination() != null,
                            onToggle = { createDialOpen = !createDialOpen },
                            onDismiss = { createDialOpen = false },
                            onImportFiles = { importLauncher.launch(arrayOf("*/*")) },
                            onImportFolder = { folderImportLauncher.launch(null) },
                            onNewFolder = { showCreateFolderDialog = true },
                            onNewFile = { showCreateFileDialog = true }
                        )
                    }
                }
            }

            HavenToastPill(
                line = toastLine,
                visible = operationMessage != null,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 100.dp)
            )
        }
    }

    // ── Import: destination + collision policy, stated before any bytes move ──
    val pendingFiles = pendingImportUris
    val pendingTree = pendingImportTree
    if ((pendingFiles != null || pendingTree != null) && pendingImportNeedsPolicy) {
        var policy by remember(pendingFiles, pendingTree) {
            mutableStateOf(CollisionPolicy.KEEP_BOTH)
        }
        val isTree = pendingTree != null
        val title = if (isTree) {
            stringResource(R.string.file_manager_import_folder)
        } else {
            stringResource(R.string.file_manager_import_files)
        }
        val destination = viewModel.importDestinationLabel().orEmpty()
        ImportCollisionDialog(
            title = title,
            count = pendingFiles?.size,
            destination = destination,
            policy = policy,
            onPolicyChange = { policy = it },
            onDismiss = {
                pendingImportUris = null
                pendingImportTree = null
                pendingImportNeedsPolicy = false
            },
            onConfirm = {
                val started = if (isTree && pendingTree != null) {
                    viewModel.startFolderImport(pendingTree, policy)
                } else {
                    viewModel.startImport(pendingFiles.orEmpty(), policy)
                }
                pendingImportUris = null
                pendingImportTree = null
                pendingImportNeedsPolicy = false
                if (!started) {
                    Toast.makeText(
                        context,
                        R.string.file_manager_transfer_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    if (showCreateFolderDialog) {
        // HAVEN: the LinexaInputDialog is replaced by the design-system dialog +
        // field pair; the confirm button stays enabled iff the text is non-blank.
        var folderName by remember { mutableStateOf("") }
        HDialog(
            title = stringResource(R.string.file_manager_new_folder),
            onDismiss = { showCreateFolderDialog = false },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { showCreateFolderDialog = false },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_create),
                    onClick = {
                        viewModel.createFolder(folderName)
                        showCreateFolderDialog = false
                    },
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL,
                    enabled = folderName.isNotBlank()
                )
            },
            content = {
                HField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    placeholder = stringResource(R.string.file_manager_folder_name_hint)
                )
            }
        )
    }

    showDeleteDialog?.let { fileInfo ->
        HDialog(
            title = stringResource(R.string.file_manager_delete_title),
            body = stringResource(R.string.file_manager_delete_message, fileInfo.name),
            onDismiss = { showDeleteDialog = null },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { showDeleteDialog = null },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_delete),
                    onClick = {
                        viewModel.deleteItem(fileInfo)
                        showDeleteDialog = null
                    },
                    variant = HavenButtonVariant.DANGER,
                    size = HavenButtonSize.SMALL
                )
            }
        )
    }

    showRenameDialog?.let { fileInfo ->
        // Renaming a file to itself is a no-op the user already sees — the
        // confirm button is visibly disabled (same predicate as the old input
        // dialog's isValid).
        var newName by remember(fileInfo.path) { mutableStateOf(fileInfo.name) }
        HDialog(
            title = stringResource(R.string.file_manager_rename),
            onDismiss = { showRenameDialog = null },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { showRenameDialog = null },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_rename),
                    onClick = {
                        viewModel.renameItem(fileInfo.name, newName)
                        showRenameDialog = null
                    },
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL,
                    enabled = newName.isNotBlank() && newName != fileInfo.name
                )
            },
            content = {
                HField(
                    value = newName,
                    onValueChange = { newName = it }
                )
            }
        )
    }

    if (showCreateFileDialog) {
        // Issue #9: name + template preset. The template only seeds content;
        // the user keeps full control of the name (they may type their own
        // extension, in which case the template's extension is not appended).
        var fileName by remember { mutableStateOf("") }
        var template by remember { mutableStateOf<FileTypes.FileTemplate?>(null) }
        var templateMenu by remember { mutableStateOf(false) }
        HDialog(
            title = stringResource(R.string.file_manager_new_file),
            onDismiss = { showCreateFileDialog = false },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { showCreateFileDialog = false },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_create),
                    onClick = {
                        val name = fileName.trim()
                        val chosen = template
                        // Append the template's extension when the user typed
                        // a bare name — `script` + Shell script → script.sh.
                        val finalName = if (chosen != null && name.isNotEmpty() &&
                            !name.contains('.') && chosen.extension.isNotEmpty()
                        ) {
                            "$name.${chosen.extension}"
                        } else name
                        viewModel.createFile(finalName, template)
                        showCreateFileDialog = false
                    },
                    variant = HavenButtonVariant.PRIMARY,
                    size = HavenButtonSize.SMALL,
                    enabled = fileName.isNotBlank() && !fileName.contains('/')
                )
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    HField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        placeholder = stringResource(R.string.file_manager_file_name_hint)
                    )
                    Box {
                        HRow(
                            title = template?.let { stringResource(it.labelRes) }
                                ?: stringResource(R.string.file_manager_template_none),
                            description = stringResource(R.string.file_manager_template),
                            onClick = { templateMenu = true },
                            trailing = { HChevron() }
                        )
                        HMenu(
                            expanded = templateMenu,
                            onDismiss = { templateMenu = false },
                            items = buildList {
                                add(
                                    HMenuItem(
                                        label = stringResource(R.string.file_manager_template_none),
                                        iconRes = R.drawable.ic_haven_file,
                                        onClick = {
                                            template = null
                                            templateMenu = false
                                        }
                                    )
                                )
                                FileTypes.templates.forEach { preset ->
                                    add(
                                        HMenuItem(
                                            label = "${stringResource(preset.labelRes)} (.${preset.extension})",
                                            iconRes = R.drawable.ic_haven_file,
                                            onClick = {
                                                template = preset
                                                templateMenu = false
                                            }
                                        )
                                    )
                                }
                            }
                        )
                    }
                }
            }
        )
    }

    // Issue #10 (2026-09-04) BUGFIX: this was `showEditorDiscardDialog?.let { … }`
    // against a NON-nullable Boolean — the safe call never short-circuits on a
    // non-null receiver, so the dialog block ran on EVERY composition: the
    // "Modified / Discard unsaved changes?" dialog appeared the moment the
    // Files screen opened, and neither button could dismiss it (both only
    // flipped the flag). Plain `if` restores the intended conditional.
    if (showEditorDiscardDialog) {
        HDialog(
            title = stringResource(R.string.file_manager_editor_modified),
            body = stringResource(R.string.file_manager_editor_discard_body),
            onDismiss = { showEditorDiscardDialog = false },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { showEditorDiscardDialog = false },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
                HButton(
                    label = stringResource(R.string.common_delete),
                    onClick = {
                        showEditorDiscardDialog = false
                        viewModel.closeEditor()
                    },
                    variant = HavenButtonVariant.DANGER,
                    size = HavenButtonSize.SMALL
                )
            }
        )
    }

    // Issue #10 (2026-09-04): the ZArchiver-style bottom action sheet. Every
    // per-entry operation lives here (open/edit/copy/move/rename/properties/
    // export/select/delete) instead of as crowded buttons on each row; the
    // sheet titles itself with the entry's name so the target is unambiguous.
    actionSheetFile?.let { target ->
        HSheet(
            title = target.name,
            subtitle = target.path,
            onDismiss = { actionSheetFile = null },
            // The per-entry action list can exceed the screen at a large font
            // scale with wrapped Persian labels; a partially-expanded sheet
            // makes its body scroll so every action stays reachable.
            skipPartiallyExpanded = false
        ) {
            Column(
                modifier = Modifier.padding(top = 4.dp, start = 12.dp, end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                SheetAction(
                    label = stringResource(R.string.common_open),
                    iconRes = R.drawable.ic_haven_ext,
                    onClick = {
                        actionSheetFile = null
                        if (target.isDirectory) {
                            viewModel.navigateTo(target.path)
                        } else if (FileTypes.isEditable(target.name)) {
                            viewModel.editFile(target)
                        } else {
                            viewModel.viewFile(target)
                        }
                    }
                )
                if (!target.isDirectory) {
                    SheetAction(
                        label = stringResource(R.string.file_manager_edit),
                        iconRes = R.drawable.ic_haven_edit,
                        onClick = {
                            actionSheetFile = null
                            viewModel.editFile(target)
                        }
                    )
                }
                SheetAction(
                    label = stringResource(R.string.file_manager_copy),
                    iconRes = R.drawable.ic_haven_copy,
                    onClick = {
                        actionSheetFile = null
                        viewModel.copyToClipboard(target)
                    }
                )
                SheetAction(
                    label = stringResource(R.string.file_manager_cut),
                    iconRes = R.drawable.ic_haven_clipboard,
                    onClick = {
                        actionSheetFile = null
                        viewModel.cutToClipboard(target)
                    }
                )
                SheetAction(
                    label = stringResource(R.string.file_manager_rename),
                    iconRes = R.drawable.ic_haven_edit,
                    onClick = {
                        actionSheetFile = null
                        showRenameDialog = target
                    }
                )
                SheetAction(
                    label = stringResource(R.string.file_manager_info),
                    iconRes = R.drawable.ic_haven_info,
                    onClick = {
                        actionSheetFile = null
                        viewModel.inspectFile(target)
                    }
                )
                if (!target.isDirectory) {
                    SheetAction(
                        label = stringResource(R.string.file_manager_export),
                        iconRes = R.drawable.ic_haven_download,
                        onClick = {
                            actionSheetFile = null
                            exportTarget = target
                            exportLauncher.launch(target.name)
                        }
                    )
                }
                SheetAction(
                    label = stringResource(R.string.file_manager_select),
                    iconRes = R.drawable.ic_haven_check,
                    onClick = {
                        actionSheetFile = null
                        viewModel.toggleSelection(target)
                    }
                )
                SheetAction(
                    label = stringResource(R.string.common_delete),
                    iconRes = R.drawable.ic_haven_trash,
                    danger = true,
                    onClick = {
                        actionSheetFile = null
                        showDeleteDialog = target
                    }
                )
            }
        }
    }

    inspectedFile?.let { info ->
        // Issue #9: the file-properties dialog — the metadata a file manager
        // owes the user (type/size/permissions/mtime/symlink target).
        val displayLocale = LocalConfiguration.current.locales[0]
        HDialog(
            title = info.name,
            onDismiss = { viewModel.closeInspector() },
            actions = {
                HButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = { viewModel.closeInspector() },
                    variant = HavenButtonVariant.SECONDARY,
                    size = HavenButtonSize.SMALL
                )
            },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FileInfoLine(stringResource(R.string.file_manager_info_path), info.path)
                    FileInfoLine(
                        stringResource(R.string.file_manager_info_type),
                        when {
                            info.isDirectory -> stringResource(R.string.file_manager_type_directory)
                            info.isSymlink -> stringResource(R.string.file_manager_type_symlink)
                            else -> info.name.substringAfterLast('.', missingDelimiterValue = "")
                                .ifEmpty { stringResource(R.string.file_manager_type_file) }
                        }
                    )
                    if (!info.isDirectory && info.hasByteSize) {
                        FileInfoLine(stringResource(R.string.file_manager_info_size), formatFileSize(info.size))
                    }
                    FileInfoLine(stringResource(R.string.file_manager_info_permissions), info.permissions)
                    FileInfoLine(
                        stringResource(R.string.file_manager_info_modified),
                        formatModifiedForDisplay(info.lastModified, displayLocale)
                    )
                    if (info.isSymlink && info.linkTarget != null) {
                        FileInfoLine(stringResource(R.string.file_manager_info_target), info.linkTarget)
                    }
                }
            }
        )
    }
}

/** One mono label/value line of the properties dialog. */
@Composable
private fun FileInfoLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = HavenType.small,
            color = HavenTheme.colors.muted,
            modifier = Modifier.padding(end = 12.dp)
        )
        Text(
            text = value,
            style = HavenType.descMono,
            color = HavenTheme.colors.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** How the directory listing is drawn (concept `.row` / `.compact` / `.grid`). */
private enum class FileViewMode { DETAILED, COMPACT, GRID }

/**
 * The search quick filters (concept `.chips`). They narrow an OPEN search by
 * entry kind only; they never filter the normal listing, and they reset when
 * the search field closes.
 */
private enum class FileQuickFilter {
    ALL, FOLDERS, CODE, MEDIA, ARCHIVES;

    fun matches(fileInfo: FileInfo): Boolean = when (this) {
        ALL -> true
        FOLDERS -> fileInfo.isDirectory
        CODE -> !fileInfo.isDirectory && FileTypes.isEditable(fileInfo.name)
        MEDIA -> !fileInfo.isDirectory && when (FileTypes.previewKind(fileInfo.name)) {
            FileTypes.PreviewKind.IMAGE,
            FileTypes.PreviewKind.VIDEO,
            FileTypes.PreviewKind.AUDIO -> true
            else -> false
        }
        ARCHIVES -> !fileInfo.isDirectory &&
            FileTypes.previewKind(fileInfo.name) == FileTypes.PreviewKind.ARCHIVE
    }
}

/**
 * The directory header (concept `.hd`). Idle it is one morphing toolbar:
 * up + folder name + mono path + view/sort, with the search magnifier at the
 * trailing edge; tapping it expands the same bar into the search field, so
 * the header itself becomes the search chrome. Selection mode replaces the
 * whole header with close + count + select-all.
 */
@Composable
private fun DirectoryHeader(
    title: String,
    path: String,
    selectionMode: Boolean,
    selectedCount: Int,
    searchOpen: Boolean,
    query: String,
    onBack: () -> Unit,
    onSearchActiveChange: (Boolean) -> Unit,
    onQueryChange: (String) -> Unit,
    onClearSelection: () -> Unit,
    onSelectAll: () -> Unit,
    onOpenViewPanel: () -> Unit,
    backContentDescription: String?
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = HavenDim.screenH,
                end = HavenDim.screenH,
                top = 8.dp,
                bottom = 2.dp
            )
    ) {
        if (selectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HIconCircle(
                    iconRes = R.drawable.ic_haven_close,
                    contentDescription = stringResource(R.string.common_cancel),
                    onClick = onClearSelection
                )
                Text(
                    text = stringResource(R.string.fm_selected_count, selectedCount),
                    style = HavenType.h3,
                    color = h.text,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                HIconCircle(
                    iconRes = R.drawable.ic_haven_check,
                    contentDescription = stringResource(R.string.fm_select_all),
                    onClick = onSelectAll
                )
            }
        } else {
            // The concept header: up + folder name + mono path, then the two
            // trailing controls (search, view & sort). Activating search swaps
            // the whole header for the same bar in its field state, so the
            // title row never sits inside a permanent outlined pill.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp)
            ) {
                if (searchOpen) {
                    HSearchMorphBar(
                        active = true,
                        onActiveChange = onSearchActiveChange,
                        query = query,
                        onQueryChange = onQueryChange,
                        placeholder = stringResource(R.string.fm_search_hint),
                        barHeight = 60.dp,
                        idleContent = {}
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HIconCircle(
                            iconRes = R.drawable.ic_haven_arrow_back,
                            contentDescription = backContentDescription,
                            onClick = onBack
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 4.dp)
                        ) {
                            Text(
                                text = title,
                                style = HavenType.h3,
                                color = h.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = path,
                                style = HavenType.descMono,
                                color = h.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        HIconGhost(
                            iconRes = R.drawable.ic_haven_search,
                            contentDescription = stringResource(R.string.haven_search_open),
                            onClick = { onSearchActiveChange(true) }
                        )
                        HIconGhost(
                            iconRes = R.drawable.ic_haven_sliders,
                            contentDescription = stringResource(R.string.fm_view_sort),
                            onClick = onOpenViewPanel
                        )
                    }
                }
            }
        }
    }
}

/**
 * The concept `.chips`: horizontal, kind-coloured filters that only exist
 * while the search field is open. Colours stay on the existing Haven tokens
 * (primary/red/blue/amber; Archives is neutral because the palette has no
 * fifth accent) — no new theme tokens are introduced.
 */
@Composable
private fun SearchFilterChips(
    active: FileQuickFilter,
    onSelect: (FileQuickFilter) -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = HavenDim.screenH, end = HavenDim.screenH, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FileQuickFilter.values().forEach { filter ->
            val accent = when (filter) {
                FileQuickFilter.ALL -> h.primary
                FileQuickFilter.FOLDERS -> h.red
                FileQuickFilter.CODE -> h.blue
                FileQuickFilter.MEDIA -> h.amber
                FileQuickFilter.ARCHIVES -> h.text2
            }
            val iconRes = when (filter) {
                FileQuickFilter.ALL -> R.drawable.ic_haven_layout_rows
                FileQuickFilter.FOLDERS -> R.drawable.ic_haven_folder
                FileQuickFilter.CODE -> R.drawable.ic_haven_ext
                FileQuickFilter.MEDIA -> R.drawable.ic_haven_play
                FileQuickFilter.ARCHIVES -> R.drawable.ic_haven_box
            }
            val label = stringResource(
                when (filter) {
                    FileQuickFilter.ALL -> R.string.fm_filter_all
                    FileQuickFilter.FOLDERS -> R.string.fm_filter_folders
                    FileQuickFilter.CODE -> R.string.fm_filter_code
                    FileQuickFilter.MEDIA -> R.string.fm_filter_media
                    FileQuickFilter.ARCHIVES -> R.string.fm_filter_archives
                }
            )
            val selected = filter == active
            val shape = havenShape(HavenStyle.tokens.shapes.chip)
            Row(
                modifier = Modifier
                    .heightIn(min = HavenDim.chipH)
                    .clip(shape)
                    .background(if (selected) accent.copy(alpha = 0.18f) else Color.Transparent)
                    .border(1.dp, accent.copy(alpha = if (selected) 1f else 0.45f), shape)
                    .clickable { onSelect(filter) }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = label,
                    style = HavenType.small,
                    color = if (selected) h.text else h.text2,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * The listing in its three concept layouts. The source is always the screen's
 * filtered projection ([visibleFiles]); selection, paste and delete still read
 * the ViewModel's raw listing. Entrance motion comes from
 * [rememberEnteringKeys] so navigating folders swaps the list without
 * replaying entrances.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRows(
    visibleFiles: List<FileInfo>,
    selectedPaths: Set<String>,
    selectionMode: Boolean,
    viewMode: FileViewMode,
    entering: Map<Any, Int>,
    onOpen: (FileInfo) -> Unit,
    onLongPress: (FileInfo) -> Unit,
    modifier: Modifier = Modifier
) {
    if (viewMode == FileViewMode.GRID) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = 4.dp,
                bottom = 120.dp
            ),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(count = visibleFiles.size, key = { visibleFiles[it].path }) { index ->
                val fileInfo = visibleFiles[index]
                val ordinal = entering[fileInfo.path]
                FileGridCell(
                    fileInfo = fileInfo,
                    selected = fileInfo.path in selectedPaths,
                    selectionMode = selectionMode,
                    onOpen = { onOpen(fileInfo) },
                    onLongPress = { onLongPress(fileInfo) },
                    modifier = Modifier.motionItem(
                        phase = if (ordinal != null) ItemPhase.ENTERING else ItemPhase.PRESENT,
                        enterOrdinal = ordinal ?: 0
                    )
                )
            }
        }
    } else {
        LazyColumn(
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 120.dp)
        ) {
            itemsIndexed(visibleFiles, key = { _, fileInfo -> fileInfo.path }) { _, fileInfo ->
                val ordinal = entering[fileInfo.path]
                val phase = if (ordinal != null) ItemPhase.ENTERING else ItemPhase.PRESENT
                if (viewMode == FileViewMode.COMPACT) {
                    FileCompactRow(
                        fileInfo = fileInfo,
                        selected = fileInfo.path in selectedPaths,
                        selectionMode = selectionMode,
                        onOpen = { onOpen(fileInfo) },
                        onLongPress = { onLongPress(fileInfo) },
                        modifier = Modifier.motionItem(phase, ordinal ?: 0, liftFrom = 0.dp)
                    )
                } else {
                    FileRow(
                        fileInfo = fileInfo,
                        selected = fileInfo.path in selectedPaths,
                        selectionMode = selectionMode,
                        onOpen = { onOpen(fileInfo) },
                        onLongPress = { onLongPress(fileInfo) },
                        modifier = Modifier.motionItem(phase, ordinal ?: 0, liftFrom = 0.dp)
                    )
                }
            }
        }
    }
}

/** Concept `.compact .row`: 30dp glyph and one line of name, nothing else. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileCompactRow(
    fileInfo: FileInfo,
    selected: Boolean,
    selectionMode: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
            .background(if (selected) h.tint else Color.Transparent)
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (selectionMode) {
            SelectionTick(selected = selected, size = 30.dp)
        } else {
            FileGlyph(fileInfo = fileInfo, badgeSize = 30, iconSize = 17)
        }
        Text(
            text = fileInfo.name,
            style = HavenType.body,
            color = h.text,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Concept `.grid .row`: centred 42dp glyph, two name lines, size below. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileGridCell(
    fileInfo: FileInfo,
    selected: Boolean,
    selectionMode: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val sizeLabel = if (!fileInfo.isDirectory && fileInfo.hasByteSize) {
        formatFileSize(fileInfo.size)
    } else {
        null
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
            .background(if (selected) h.tint else Color.Transparent)
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (selectionMode) {
            SelectionTick(selected = selected, size = 42.dp)
        } else {
            FileGlyph(fileInfo = fileInfo, badgeSize = 42, iconSize = 22)
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = fileInfo.name,
            style = HavenType.small,
            color = h.text,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (sizeLabel != null) {
            Text(
                text = sizeLabel,
                style = HavenType.small,
                color = h.muted,
                maxLines = 1
            )
        }
    }
}

/** The tinted rounded tile every layout uses behind a file-type icon. */
@Composable
private fun FileGlyph(fileInfo: FileInfo, badgeSize: Int, iconSize: Int) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .size(badgeSize.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.GLYPH, 10.dp)))
            .background(h.tint),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(FileTypes.iconFor(fileInfo.name, fileInfo.isDirectory)),
            contentDescription = null,
            tint = h.primary,
            modifier = Modifier.size(iconSize.dp)
        )
    }
}

/** The selection tick that replaces the type glyph while selecting. */
@Composable
private fun SelectionTick(selected: Boolean, size: androidx.compose.ui.unit.Dp) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .size(size)
            .clip(havenChipShape())
            .background(if (selected) h.primary else h.surface2),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(
                painter = painterResource(R.drawable.ic_haven_check),
                contentDescription = stringResource(R.string.file_manager_select),
                tint = h.onPrimary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * The floating view & sort panel (concept `.menu`): layout, hidden files,
 * sort criterion and direction, dimming the listing behind it. Dismissing is
 * explicit back/scrim; the chips above the list stay independent.
 */
@Composable
private fun ViewSortOverlay(
    sort: FileListSort,
    viewMode: FileViewMode,
    showHidden: Boolean,
    onViewModeChange: (FileViewMode) -> Unit,
    onToggleHidden: () -> Unit,
    onSortChange: (FileListSort) -> Unit,
    onToggleDirection: () -> Unit,
    onDismiss: () -> Unit
) {
    val h = HavenTheme.colors
    BackHandler { onDismiss() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onDismiss() }
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 4.dp, end = HavenDim.screenH)
                .fillMaxWidth(0.9f)
                .widthIn(max = 340.dp)
                .shadow(14.dp, RoundedCornerShape(HavenDim.rMenu))
                .clip(RoundedCornerShape(HavenDim.rMenu))
                .background(h.surface)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { }
                .padding(14.dp)
        ) {
            Text(
                text = stringResource(R.string.fm_view_title),
                style = HavenType.section,
                color = h.muted
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FileViewMode.values().forEach { mode ->
                    OverlayOption(
                        iconRes = when (mode) {
                            FileViewMode.DETAILED -> R.drawable.ic_haven_layout_rows
                            FileViewMode.COMPACT -> R.drawable.ic_haven_sliders
                            FileViewMode.GRID -> R.drawable.ic_haven_grid
                        },
                        label = stringResource(
                            when (mode) {
                                FileViewMode.DETAILED -> R.string.fm_view_detailed
                                FileViewMode.COMPACT -> R.string.fm_view_compact
                                FileViewMode.GRID -> R.string.fm_view_grid
                            }
                        ),
                        selected = mode == viewMode,
                        onClick = { onViewModeChange(mode) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
                    .clickable { onToggleHidden() }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_eye),
                    contentDescription = null,
                    tint = if (showHidden) h.primary else h.text2,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.fm_show_hidden),
                    style = HavenType.body,
                    color = h.text,
                    modifier = Modifier.weight(1f)
                )
                if (showHidden) {
                    Icon(
                        painter = painterResource(R.drawable.ic_haven_check),
                        contentDescription = null,
                        tint = h.primary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            HHairline()
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.fm_sort_title),
                style = HavenType.section,
                color = h.muted
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    FileSortCriterion.NAME,
                    FileSortCriterion.SIZE,
                    FileSortCriterion.MODIFIED
                ).forEach { criterion ->
                    OverlayOption(
                        iconRes = when (criterion) {
                            FileSortCriterion.NAME -> R.drawable.ic_haven_edit
                            FileSortCriterion.SIZE -> R.drawable.ic_haven_sliders
                            else -> R.drawable.ic_haven_clock
                        },
                        label = stringResource(criterion.labelRes()),
                        selected = criterion == sort.criterion,
                        onClick = { onSortChange(sort.copy(criterion = criterion)) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(FileSortCriterion.TYPE, FileSortCriterion.NATIVE).forEach { criterion ->
                    OverlayOption(
                        iconRes = when (criterion) {
                            FileSortCriterion.TYPE -> R.drawable.ic_haven_file
                            else -> R.drawable.ic_haven_layout_rows
                        },
                        label = stringResource(criterion.labelRes()),
                        selected = criterion == sort.criterion,
                        onClick = { onSortChange(sort.copy(criterion = criterion)) }
                    )
                }
            }
            if (sort.criterion != FileSortCriterion.NATIVE) {
                Spacer(modifier = Modifier.height(8.dp))
                HChip(
                    label = stringResource(
                        if (sort.direction == FileSortDirection.ASCENDING) {
                            R.string.fm_sort_ascending
                        } else {
                            R.string.fm_sort_descending
                        }
                    ),
                    selected = sort.direction == FileSortDirection.DESCENDING,
                    onClick = onToggleDirection
                )
            }
        }
    }
}

/** One equal-width option cell of the view & sort panel. */
@Composable
private fun RowScope.OverlayOption(
    iconRes: Int,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
            .background(if (selected) h.tint else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (selected) h.primary else h.text2,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = HavenType.small,
            color = if (selected) h.primary else h.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * The clipboard dock (concept `.dock`): paste owns the primary tint and
 * cancel dismisses the pending transfer. A full-size transparent layer keeps
 * the dock at the bottom without the caller owning a BoxScope modifier.
 */
@Composable
private fun ClipboardDock(
    onPaste: () -> Unit,
    onCancel: () -> Unit
) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp)
                .shadow(14.dp, RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                .background(h.surface2)
                .padding(6.dp)
        ) {
            DockAction(
                iconRes = R.drawable.ic_haven_check,
                label = stringResource(R.string.file_manager_paste),
                tint = h.primary,
                onClick = onPaste
            )
            DockAction(
                iconRes = R.drawable.ic_haven_close,
                label = stringResource(R.string.common_cancel),
                onClick = onCancel
            )
        }
    }
}

/**
 * The selection dock (concept `.dock`): copy, move, rename (single entry) and
 * a two-step delete. Compression is intentionally absent — the app has no
 * archive backend, so the concept's Compress action is not rendered as a dead
 * control.
 */
@Composable
private fun SelectionDock(
    canRename: Boolean,
    deleteArmed: Boolean,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val h = HavenTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding(),
        contentAlignment = Alignment.BottomCenter
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 12.dp)
                .shadow(14.dp, RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                .background(h.surface2)
                .padding(6.dp)
        ) {
            DockAction(
                iconRes = R.drawable.ic_haven_copy,
                label = stringResource(R.string.file_manager_copy),
                onClick = onCopy
            )
            DockAction(
                iconRes = R.drawable.ic_haven_clipboard,
                label = stringResource(R.string.file_manager_cut),
                onClick = onCut
            )
            if (canRename) {
                DockAction(
                    iconRes = R.drawable.ic_haven_edit,
                    label = stringResource(R.string.common_rename),
                    onClick = onRename
                )
            }
            DockAction(
                iconRes = R.drawable.ic_haven_trash,
                label = if (deleteArmed) {
                    stringResource(R.string.fm_confirm_delete)
                } else {
                    stringResource(R.string.common_delete)
                },
                tint = h.red,
                highlighted = deleteArmed,
                onClick = onDelete
            )
        }
    }
}

/** One icon-over-label action inside a bottom dock. */
@Composable
private fun RowScope.DockAction(
    iconRes: Int,
    label: String,
    onClick: () -> Unit,
    tint: Color? = null,
    highlighted: Boolean = false
) {
    val h = HavenTheme.colors
    val fg = tint ?: h.text2
    Column(
        modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
            .background(if (highlighted) h.redTint else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = HavenType.small,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * The concept `.fab` + `.speed`: one primary add button that opens a
 * horizontal speed dial behind a dimming scrim. Import is disabled (not
 * hidden) when no destination resolves; the dial keeps the concept's order
 * Import / Folder / File, with folder import as a distinct fourth action.
 */
@Composable
private fun CreateDial(
    open: Boolean,
    importEnabled: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
    onImportFiles: () -> Unit,
    onImportFolder: () -> Unit,
    onNewFolder: () -> Unit,
    onNewFile: () -> Unit
) {
    val h = HavenTheme.colors
    // Rotation and the dial's reveal share the File Manager's motion tokens;
    // the spin binds the selection spec (pinned by MotionSystemSourceTest).
    val fileMotions = LocalHavenMotions.current
    val spin by animateFloatAsState(
        targetValue = if (open) 45f else 0f,
        animationSpec = fileMotions.selectionSpec(),
        label = "create-dial-spin"
    )
    BackHandler(enabled = open) { onDismiss() }
    Box(modifier = Modifier.fillMaxSize()) {
        if (open) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onDismiss() }
            )
        }
        Row(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 18.dp, bottom = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AnimatedVisibility(
                visible = open,
                enter = expandHorizontally(
                    animationSpec = fileMotions.segmentSpec(),
                    expandFrom = Alignment.End
                ) + fadeIn(fileMotions.fade),
                exit = shrinkHorizontally(
                    animationSpec = fileMotions.segmentSpec(),
                    shrinkTowards = Alignment.End
                ) + fadeOut(fileMotions.fade)
            ) {
                Row(
                    modifier = Modifier
                        .shadow(14.dp, RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                        .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 22.dp)))
                        .background(h.surface2)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DialAction(
                        iconRes = R.drawable.ic_haven_download,
                        label = stringResource(R.string.fm_dial_import),
                        enabled = importEnabled,
                        onClick = {
                            onDismiss()
                            onImportFiles()
                        }
                    )
                    DialAction(
                        iconRes = R.drawable.ic_haven_folder,
                        label = stringResource(R.string.fm_dial_import_folder),
                        enabled = importEnabled,
                        onClick = {
                            onDismiss()
                            onImportFolder()
                        }
                    )
                    DialAction(
                        iconRes = R.drawable.ic_haven_add,
                        label = stringResource(R.string.file_manager_new_folder),
                        onClick = {
                            onDismiss()
                            onNewFolder()
                        }
                    )
                    DialAction(
                        iconRes = R.drawable.ic_haven_file,
                        label = stringResource(R.string.file_manager_new_file),
                        onClick = {
                            onDismiss()
                            onNewFile()
                        }
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(58.dp)
                    .shadow(14.dp, RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 20.dp)))
                    .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 20.dp)))
                    .background(h.primary)
                    .clickable(onClick = onToggle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_haven_add),
                    contentDescription = stringResource(R.string.common_create),
                    tint = h.onPrimary,
                    modifier = Modifier
                        .size(26.dp)
                        .rotate(spin)
                )
            }
        }
    }
}

/** One icon-over-label action of the create speed dial. */
@Composable
private fun DialAction(
    iconRes: Int,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .widthIn(min = 56.dp, max = 68.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (enabled) h.primary else h.muted,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            style = HavenType.small.copy(fontSize = 10.sp),
            color = if (enabled) h.text2 else h.muted,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** One compact destination tile (icon, title, optional mono path). */
private data class OverviewTile(
    val title: String,
    val subtitle: String?,
    val iconRes: Int,
    val path: String
)

/** The sort criterion's localized label (used by the view & sort panel). */
private fun FileSortCriterion.labelRes(): Int = when (this) {
    FileSortCriterion.NATIVE -> R.string.fm_sort_native
    FileSortCriterion.NAME -> R.string.fm_sort_name
    FileSortCriterion.SIZE -> R.string.fm_sort_size
    FileSortCriterion.MODIFIED -> R.string.fm_sort_modified
    FileSortCriterion.TYPE -> R.string.fm_sort_type
}

/**
 * The File Manager overview (home) — the concept's page in one scroll:
 *
 *  1. two storage cards (workspace rootfs, then phone storage),
 *  2. the Shortcuts grid of guaranteed workspace places,
 *  3. Phone folders (the standard shared-storage folders, or the grant card),
 *  4. one import card that names its destination explicitly.
 *
 * Every tap leaves the overview and opens a real listing. Android folders are
 * listed host-side; Linux locations go through the runtime binder (PRoot's
 * view), so the two filesystems are never conflated.
 */
@Composable
private fun FileManagerOverview(
    androidStorage: FileManagerViewModel.AndroidStorage?,
    androidPlaces: List<FileManagerViewModel.AndroidPlace>,
    homes: WorkspaceHomeLayout.WorkspaceHomes,
    workspaceStorage: WorkspaceStorage?,
    workspaceStorageLoading: Boolean,
    onOpenAndroid: (String?) -> Unit,
    onOpenLinux: (String) -> Unit,
    onGrantAccess: () -> Unit,
    modifier: Modifier = Modifier
) {
    val granted = androidStorage?.accessGranted == true
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = HavenDim.screenH, end = HavenDim.screenH, bottom = 28.dp)
    ) {
        // ── 1. Storage cards ──
        StorageSummaryCard(
            title = stringResource(R.string.fm_storage_title),
            caption = workspaceStorage?.let { reading ->
                reading.totalLabel?.let { total ->
                    stringResource(R.string.fm_storage_used_of_total, reading.usedLabel, total)
                } ?: stringResource(R.string.fm_storage_used_only, reading.usedLabel)
            } ?: stringResource(R.string.fm_storage_caption),
            fraction = workspaceStorage?.fraction,
            loading = workspaceStorageLoading && workspaceStorage == null,
            onClick = { onOpenLinux("/") }
        )
        Spacer(modifier = Modifier.height(10.dp))
        StorageSummaryCard(
            title = stringResource(R.string.fm_android_title),
            caption = if (granted && androidStorage?.totalBytes != null) {
                stringResource(
                    R.string.fm_storage_used_of_total,
                    FileSizeFormatter.format(androidStorage?.usedBytes ?: 0L),
                    FileSizeFormatter.format(androidStorage?.totalBytes ?: 0L)
                )
            } else {
                stringResource(R.string.fm_android_access_hint)
            },
            fraction = if (granted) androidStorage?.fraction else null,
            loading = false,
            onClick = if (granted) ({ onOpenAndroid(null) }) else null
        )
        if (!granted) {
            Spacer(modifier = Modifier.height(8.dp))
            HButton(
                label = stringResource(R.string.fm_android_grant),
                onClick = onGrantAccess,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
        }

        // ── 2. Shortcuts ──
        HSectionHeader(stringResource(R.string.fm_shortcuts_title))
        // Home follows the SELECTED Workspace identity's passwd record. A
        // normal-user workspace also gets a separate Root Home place, so
        // "/root" stays reachable without being called "Home".
        val linuxTiles = buildList {
            add(OverviewTile(stringResource(R.string.fm_place_root), "/", R.drawable.ic_haven_db, "/"))
            add(
                OverviewTile(
                    stringResource(R.string.fm_place_home),
                    homes.userHome,
                    R.drawable.ic_haven_home,
                    homes.userHome
                )
            )
            if (homes.showRootHomeShortcut) {
                add(
                    OverviewTile(
                        stringResource(R.string.fm_place_root_home),
                        homes.rootHome,
                        R.drawable.ic_haven_lock,
                        homes.rootHome
                    )
                )
            }
            add(OverviewTile(stringResource(R.string.fm_place_tmp), "/tmp", R.drawable.ic_haven_clock, "/tmp"))
            add(OverviewTile(stringResource(R.string.fm_place_etc), "/etc", R.drawable.ic_haven_sliders, "/etc"))
            add(OverviewTile(stringResource(R.string.fm_place_opt), "/opt", R.drawable.ic_haven_box, "/opt"))
            add(OverviewTile(stringResource(R.string.fm_place_usr), "/usr", R.drawable.ic_haven_folder, "/usr"))
        }
        TileGrid(tiles = linuxTiles, onClick = { onOpenLinux(it.path) })

        // ── 3. Phone folders ──
        if (granted) {
            HSectionHeader(stringResource(R.string.fm_phone_folders_title))
            val standard = listOf("Download", "Movies", "Music", "Pictures", "Documents", "DCIM")
            val phoneTiles = standard.mapNotNull { label ->
                androidPlaces.firstOrNull { it.label == label }?.let { place ->
                    OverviewTile(
                        title = when (label) {
                            "Download" -> stringResource(R.string.fm_dir_downloads)
                            "Movies" -> stringResource(R.string.fm_dir_movies)
                            "Music" -> stringResource(R.string.fm_dir_music)
                            "Pictures" -> stringResource(R.string.fm_dir_pictures)
                            "Documents" -> stringResource(R.string.fm_dir_documents)
                            else -> stringResource(R.string.fm_dir_dcim)
                        },
                        subtitle = null,
                        iconRes = when (label) {
                            "Download" -> R.drawable.ic_haven_download
                            "Movies" -> R.drawable.ic_haven_play
                            "Music" -> R.drawable.ic_haven_audio
                            "Pictures" -> R.drawable.ic_haven_grid
                            "Documents" -> R.drawable.ic_haven_file
                            else -> R.drawable.ic_haven_monitor
                        },
                        path = place.path
                    )
                }
            }
            if (phoneTiles.isEmpty()) {
                Text(
                    text = stringResource(R.string.fm_phone_folders_empty),
                    style = HavenType.small,
                    color = HavenTheme.colors.muted
                )
            } else {
                TileGrid(tiles = phoneTiles, onClick = { onOpenAndroid(it.path) })
            }
        }
    }
}

/**
 * A concept `.st` storage card: title, one-line usage caption and the shared
 * storage rail. The whole card is the target when a listing can be opened.
 */
@Composable
private fun StorageSummaryCard(
    title: String,
    caption: String,
    fraction: Float?,
    loading: Boolean,
    onClick: (() -> Unit)?
) {
    val h = HavenTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(HavenDim.rCard))
            .background(h.surface)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = HavenDim.cardPad, vertical = 16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = HavenType.rowTitle,
                    color = h.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = caption,
                    style = if (HavenScript.isArabicScript) HavenType.small else HavenType.descMono,
                    color = h.text2,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            if (loading) {
                HSpinner(small = true)
            }
        }
        if (fraction != null) {
            Spacer(modifier = Modifier.height(10.dp))
            HStorageBar(fraction = fraction, color = h.primary)
        }
    }
}

/** Concept `.short`: two-across tiles, 42dp badge, 72dp minimum height. */
@Composable
private fun TileGrid(tiles: List<OverviewTile>, onClick: (OverviewTile) -> Unit) {
    val h = HavenTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tiles.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { tile ->
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 72.dp)
                            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
                            .background(h.surface)
                            .clickable { onClick(tile) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
                                .background(h.tint),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = painterResource(tile.iconRes),
                                contentDescription = null,
                                tint = h.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = tile.title,
                                style = HavenType.rowTitle,
                                color = h.text,
                                maxLines = 2
                            )
                            if (tile.subtitle != null) {
                                Text(
                                    text = tile.subtitle,
                                    style = HavenType.descMono,
                                    color = h.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

/** HAVEN toast — an animated pill at the bottom of the screen. */
@Composable
private fun HavenToastPill(
    line: String?,
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    val motions = com.fem.linexa.ui.components.haven.LocalHavenMotions.current
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(motions.fade) + slideInVertically(motions.segment) { it / 2 },
        exit = fadeOut(motions.fade) + slideOutVertically(motions.segment) { it / 2 },
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .clip(havenChipShape())
                .background(HavenTheme.colors.toast)
                .padding(horizontal = 18.dp, vertical = 11.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = line.orEmpty(),
                style = HavenType.small,
                color = HavenTheme.colors.onToast,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Render a file's modification time in the app language.
 *
 * [FileInfo.lastModified] is *stored* in a machine format: ISO
 * `yyyy-MM-dd HH:mm` from Android browsing, or the guest's `LC_ALL=C ls -lA`
 * `MMM d HH:mm` / `MMM d yyyy`. Those machine formats must stay stable for
 * parsing and sorting, but showing English "Dec" to a Persian reader is not
 * localization. Parse with the existing C-locale parser, then format with the
 * resolved app locale and the locale's own field order (via
 * `getBestDateTimePattern`). Unparseable values fall back to the raw string —
 * never hide a fact the source did provide.
 */
private fun formatModifiedForDisplay(raw: String, locale: Locale): String {
    if (raw.isBlank()) return raw
    val parsed = FileListPresentation.parseModified(raw) ?: return raw
    val hasTime = raw.contains(':')
    val skeleton = when {
        !hasTime -> "yMMMd"
        parsed.year == java.time.LocalDate.now().year -> "MMMdHm"
        else -> "yMMMdHm"
    }
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, skeleton)
    val millis = parsed.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    return java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(millis))
}

/**
 * One entry of the file list (concept `.row`). Folders navigate on tap with a
 * chevron affordance; files open in the editor (editable types, issue #9) or
 * the viewer. Issue #10 (2026-09-04): the row carries NO action buttons —
 * long-pressing the entry opens the screen-level bottom action sheet
 * ([FileManagerScreen]'s `actionSheetFile`), ZArchiver-style, where every
 * operation (open/edit/copy/move/rename/properties/export/select/delete)
 * lives. In selection mode tap toggles the tick instead of opening.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    fileInfo: FileInfo,
    selected: Boolean,
    selectionMode: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    // a symlink used to render as a regular file whose
    // name contained "-> /target"; the target is now its own line.
    // Type + size + modification time in one line: the three facts a file
    // manager's rows are expected to carry. A directory has no own size.
    val displayLocale = LocalConfiguration.current.locales[0]
    val modified = formatModifiedForDisplay(fileInfo.lastModified, displayLocale)
    val subtitle = when {
        fileInfo.isSymlink -> "→ ${fileInfo.linkTarget ?: "?"}"
        fileInfo.isDirectory -> modified.ifBlank { null }
        !fileInfo.hasByteSize -> stringResource(R.string.file_manager_device_node)
        else -> "${formatFileSize(fileInfo.size)} · $modified".trim(' ', '·')
    }
    // Issue #9: the combinedClickable lives on the row modifier and HRow's own
    // onClick stays null, so long-press (action sheet) and tap (open/toggle)
    // are owned by ONE gesture handler instead of fighting the kit's internal
    // one. Concept `.on`: a selected row is painted with the tint token.
    HRow(
        title = fileInfo.name,
        onClick = null,
        description = subtitle,
        descriptionMono = true,
        modifier = modifier
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CARD, 14.dp)))
            .background(if (selected) h.tint else Color.Transparent)
            .combinedClickable(
                onClick = onOpen,
                onLongClick = onLongPress
            ),
        leading = {
            if (selectionMode) {
                // Selection affordance: a tick circle in place of the icon.
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(havenChipShape())
                        .background(if (selected) HavenTheme.colors.primary else HavenTheme.colors.surface2),
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Icon(
                            painterResource(R.drawable.ic_haven_check),
                            contentDescription = stringResource(R.string.file_manager_select),
                            tint = HavenTheme.colors.onPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            } else {
                HRic(
                    iconRes = FileTypes.iconFor(fileInfo.name, fileInfo.isDirectory),
                    tinted = fileInfo.isDirectory
                )
            }
        },
        trailing = {
            // Issue #10: no per-row buttons — a directory keeps only the
            // navigation chevron; everything else moved to the long-press
            // action sheet.
            if (fileInfo.isDirectory) {
                HChevron()
            }
        }
    )
}

/**
 * One full-width row of the bottom action sheet — the same visual language as
 * [HMenu] items, but stretched across the sheet so the operations read as a
 * menu "opened from the bottom" (the ZArchiver reference in issue #10).
 */
@Composable
private fun SheetAction(
    label: String,
    iconRes: Int,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = if (danger) h.red else h.text2,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            style = HavenType.body.copy(fontWeight = FontWeight.Medium),
            color = if (danger) h.red else h.text,
            maxLines = 2
        )
    }
}

@Composable
private fun FileViewer(
    path: String,
    content: String?,
    image: android.graphics.Bitmap?,
    notice: String?,
    modifier: Modifier = Modifier
) {
    // Concept viewer body: one tight card holding the mono, pre-wrapped text.
    // A file's content is arbitrary length; without a scroll container
    // everything past one screen was unreachable. Monospace because
    // this views config/source files, where alignment carries meaning.
    HCard(tight = true, modifier = modifier.fillMaxWidth()) {
        if (image != null) {
            // Bounded preview: the bitmap was downsampled while decoding, so
            // this never holds more than roughly MAX_PREVIEW_IMAGE_PX² pixels.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = stringResource(R.string.file_manager_preview_image),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f)
                )
            }
        } else if (notice != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = notice,
                    style = HavenType.body,
                    color = HavenTheme.colors.text2,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else if (content != null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Text(
                    text = content,
                    style = HavenType.monoBlock,
                    color = HavenTheme.colors.text2
                )
                Spacer(modifier = Modifier.height(40.dp))
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                HSpinner()
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String = FileSizeFormatter.format(bytes)

/**
 * The import confirmation: destination first, then the collision policy.
 *
 * The policy is explicit because the previous behavior (silent overwrite /
 * silent skip depending on the code path) is exactly the data-loss class the
 * overhaul removes. KEEP_BOTH is preselected: it can never destroy a file.
 */
@Composable
private fun ImportCollisionDialog(
    title: String,
    count: Int?,
    destination: String,
    policy: CollisionPolicy,
    onPolicyChange: (CollisionPolicy) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    HDialog(
        title = title,
        body = buildString {
            append(stringResource(R.string.file_manager_import_into, destination))
            if (count != null) {
                append(" · ")
                append(
                    pluralStringResource(
                        R.plurals.file_manager_item_count,
                        count,
                        count
                    )
                )
            }
        },
        onDismiss = onDismiss,
        actions = {
            HButton(
                label = stringResource(R.string.common_cancel),
                onClick = onDismiss,
                variant = HavenButtonVariant.SECONDARY,
                size = HavenButtonSize.SMALL
            )
            HButton(
                label = stringResource(R.string.file_manager_import_start),
                onClick = onConfirm,
                variant = HavenButtonVariant.PRIMARY,
                size = HavenButtonSize.SMALL
            )
        },
        content = {
            Text(
                text = stringResource(R.string.file_manager_import_collision_body),
                style = HavenType.small,
                color = HavenTheme.colors.muted,
                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
            )
            CollisionOption(
                label = stringResource(R.string.file_manager_import_collision_keep),
                selected = policy == CollisionPolicy.KEEP_BOTH,
                onClick = { onPolicyChange(CollisionPolicy.KEEP_BOTH) }
            )
            CollisionOption(
                label = stringResource(R.string.file_manager_import_collision_replace),
                selected = policy == CollisionPolicy.REPLACE,
                onClick = { onPolicyChange(CollisionPolicy.REPLACE) }
            )
            CollisionOption(
                label = stringResource(R.string.file_manager_import_collision_skip),
                selected = policy == CollisionPolicy.SKIP,
                onClick = { onPolicyChange(CollisionPolicy.SKIP) }
            )
        }
    )
}

/** One radio-style collision-policy row. */
@Composable
private fun CollisionOption(label: String, selected: Boolean, onClick: () -> Unit) {
    val h = HavenTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(HavenDim.radius(ShapeRole.CONTROL, 12.dp)))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(havenChipShape())
                .background(if (selected) h.primary else h.surface2),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    painterResource(R.drawable.ic_haven_check),
                    contentDescription = null,
                    tint = h.onPrimary,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
        Text(
            text = label,
            style = HavenType.body,
            color = h.text,
            maxLines = 2
        )
    }
}

/**
 * Live transfer card. While running it shows the file in flight, byte
 * progress, the completed/total file count and throughput; once finished it
 * shows the verdict (complete / partial / cancelled / failed) and a dismiss
 * action. Cancelling is always available while bytes are moving.
 */
@Composable
private fun TransferBanner(
    state: FileTransferEngine.State,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val h = HavenTheme.colors
    val progress = state.progress
    val heading = when {
        state.running && state.kind == FileTransferEngine.Kind.IMPORT ->
            stringResource(R.string.file_manager_transfer_importing)
        state.running -> stringResource(R.string.file_manager_transfer_exporting)
        state.error != null -> stringResource(R.string.file_manager_operation_failed, "")
        else -> when {
            state.summary?.cancelled == true ->
                stringResource(R.string.file_manager_transfer_cancelled)
            state.summary?.isComplete == true && state.summary?.hasSkips == true ->
                stringResource(
                    R.string.file_manager_transfer_imported_skipped,
                    state.summary?.completedFiles ?: 0,
                    state.summary?.skippedFiles ?: 0
                )
            state.summary?.isComplete == true -> pluralStringResource(
                R.plurals.file_manager_transfer_imported_count,
                state.summary?.completedFiles ?: 0,
                state.summary?.completedFiles ?: 0
            )
            state.summary?.isPartial == true && state.summary?.hasSkips == true ->
                stringResource(
                    R.string.file_manager_transfer_partial_files_skipped,
                    state.summary?.completedFiles ?: 0,
                    state.summary?.failures?.size ?: 0,
                    state.summary?.skippedFiles ?: 0,
                    state.summary?.firstFailure?.reason.orEmpty()
                )
            state.summary?.isPartial == true -> stringResource(
                R.string.file_manager_transfer_partial_files,
                state.summary?.completedFiles ?: 0,
                state.summary?.failures?.size ?: 0,
                state.summary?.firstFailure?.reason.orEmpty()
            )
            else -> stringResource(
                R.string.file_manager_transfer_failed,
                state.summary?.firstFailure?.reason.orEmpty()
            )
        }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(HavenDim.rCard))
            .background(h.surface2)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.running) {
                HSpinner(small = true)
                Spacer(modifier = Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = heading,
                    style = HavenType.rowTitle,
                    color = h.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        state.running && progress.currentName.isNotBlank() -> progress.currentName
                        else -> state.destinationLabel
                    },
                    style = HavenType.descMono,
                    color = h.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            HIconGhost(
                iconRes = if (state.running) R.drawable.ic_haven_close else R.drawable.ic_haven_check,
                contentDescription = stringResource(
                    if (state.running) {
                        R.string.file_manager_transfer_cancel
                    } else {
                        R.string.file_manager_import_start
                    }
                ),
                onClick = if (state.running) onCancel else onDismiss,
                tint = if (state.running) h.red else h.primary,
                small = true
            )
        }
        if (state.running) {
            Spacer(modifier = Modifier.height(8.dp))
            val percent = progress.percent
            if (percent != null) {
                HStorageBar(fraction = percent / 100f, color = h.primary)
            }
            Spacer(modifier = Modifier.height(6.dp))
            val total = progress.totalBytes
            val bytesLabel = buildString {
                append(FileSizeFormatter.format(progress.bytesTransferred))
                if (total != null) {
                    append(" / ")
                    append(FileSizeFormatter.format(total))
                } else if (progress.currentFileSize != null) {
                    append(" / ")
                    append(FileSizeFormatter.format(progress.currentFileSize))
                }
            }
            val countLabel = progress.totalFiles?.let { totalFiles ->
                "${progress.filesCompleted}/$totalFiles"
            }
            val speed = progress.bytesPerSecond
            Text(
                text = listOfNotNull(
                    countLabel,
                    bytesLabel,
                    speed?.let {
                        stringResource(
                            R.string.file_manager_transfer_speed,
                            FileSizeFormatter.format(it)
                        )
                    }
                ).joinToString(" · "),
                style = HavenType.small,
                color = h.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Issue #9 (2026-09-03): the text editor — a monospace [BasicTextField] with
 * syntax-aware coloring, a dirty indicator and an explicit save. Header:
 * filename + Modified/Saved chip + save button. The buffer cap is enforced
 * by the ViewModel ([FileManagerViewModel.MAX_EDITOR_CHARS]); large or
 * binary files never reach this composable.
 *
 * The syntax highlighting recomputes on a debounced text change — an
 * immediate rehighlight on every keystroke re-annotates the whole buffer,
 * which is wasteful on long files; 250 ms after the last keystroke is
 * indistinguishable from instant for a human reader.
 */
@Composable
private fun FileEditor(
    state: FileEditorState,
    onTextChange: (String) -> Unit,
    onSave: () -> Unit,
    onRequestClose: () -> Unit
) {
    val h = HavenTheme.colors
    // The field MUST initialize from the state that carries the loaded
    // content, not from the loading placeholder: [FileManagerViewModel.editFile]
    // emits a loading state (text empty) first and the file's content arrives
    // in a later state. Keying the remember on (path, loading) re-initializes
    // the field exactly once — the moment the content lands — so the editor
    // always shows what was read from disk. Afterwards the field is the
    // composition-local owner of selection/IME state and is never reset by
    // recomposition, by saving, or by the debounced highlighter (the
    // LaunchedEffect below only touches the rendered [highlighted] layer).
    // Keying on `path` alone left the field stuck on the empty placeholder
    // forever: the loaded content never reached the field, reopening a file
    // rendered blank, and a save then overwrote the file with just the typed
    // characters.
    var field by remember(state.path, state.loading) {
        mutableStateOf(TextFieldValue(state.text, TextRange(state.text.length)))
    }
    var highlighted by remember(state.path) { mutableStateOf(buildAnnotatedString { append(state.text) }) }
    var pending by remember(state.path, state.loading) { mutableStateOf(state.text) }

    // Debounced rehighlight: pending holds the latest text, a ticker flushes
    // it into the annotated string when the user pauses.
    LaunchedEffect(state.text) {
        pending = state.text
        delay(EDITOR_REHIGHLIGHT_MS)
        val language = FileTypes.languageOf(state.name)
        highlighted = if (language == FileTypes.Language.PLAIN) {
            buildAnnotatedString { append(state.text) }
        } else {
            buildAnnotatedString {
                append(state.text)
                SyntaxHighlighter.highlight(state.text, language).forEach { span ->
                    addStyle(
                        SpanStyle(color = spanColor(span.kind, h)),
                        span.start,
                        span.end
                    )
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        HSubHeader(
            title = state.name,
            subtitle = when {
                state.loading -> null
                state.isDirty -> stringResource(R.string.file_manager_editor_modified)
                else -> stringResource(R.string.file_manager_editor_saved)
            },
            subtitleMono = false,
            // Header back mirrors the system back: the screen layer decides
            // between instant close and the discard confirmation.
            onBack = onRequestClose,
            backContentDescription = stringResource(R.string.common_back),
            trailing = {
                HIconCircle(
                    iconRes = R.drawable.ic_haven_save,
                    contentDescription = stringResource(R.string.file_manager_editor_save),
                    accent = state.isDirty,
                    enabled = state.isDirty && !state.saving && !state.loading,
                    onClick = onSave
                )
            }
        )
        if (state.loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                HSpinner()
            }
        } else {
            HCard(
                tight = true,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 20.dp, end = 20.dp, bottom = 20.dp)
                    .fillMaxWidth()
            ) {
                // LTR island: source code is a column-addressed technical
                // artifact. Arabic/Persian text inside a source file still gets
                // its normal bidi run, but the editor's base direction, caret
                // movement and indentation stay left-to-right. The file header
                // above is application chrome and mirrors normally.
                EmbeddedLinuxSurface(modifier = Modifier.fillMaxSize()) {
                    BasicTextField(
                        value = field,
                        onValueChange = {
                            field = it
                            onTextChange(it.text)
                        },
                        readOnly = state.saving,
                        textStyle = HavenType.monoBlock.copy(color = h.text),
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        decorationBox = { inner ->
                            // The colored string paints the syntax layer; the raw
                            // field keeps editing semantics. When the buffer was
                            // just changed (before the debounce flush) the plain
                            // text renders — colors catch up within 250 ms.
                            if (highlighted.text == field.text) {
                                Text(text = highlighted, style = HavenType.monoBlock.copy(color = h.text))
                            } else {
                                Text(text = field.text, style = HavenType.monoBlock.copy(color = h.text))
                            }
                            inner()
                        }
                    )
                }
            }
        }
    }
}

private const val EDITOR_REHIGHLIGHT_MS = 250L

/** Span kind → theme color (theme-supplied base + two fixed token hues). */
private fun spanColor(
    kind: SyntaxHighlighter.TokenKind,
    h: com.fem.linexa.ui.theme.haven.HavenColors
): androidx.compose.ui.graphics.Color = when (kind) {
    SyntaxHighlighter.TokenKind.COMMENT -> h.muted
    SyntaxHighlighter.TokenKind.STRING -> androidx.compose.ui.graphics.Color(0xFF9CCC9C)
    SyntaxHighlighter.TokenKind.NUMBER -> androidx.compose.ui.graphics.Color(0xFFB3A3E6)
    SyntaxHighlighter.TokenKind.KEYWORD -> h.primary
    SyntaxHighlighter.TokenKind.KEY -> androidx.compose.ui.graphics.Color(0xFF86B7D6)
    SyntaxHighlighter.TokenKind.TAG -> h.primary
}
