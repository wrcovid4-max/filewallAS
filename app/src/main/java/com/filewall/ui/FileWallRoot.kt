package com.filewall.ui

import androidx.compose.foundation.layout.statusBarsPadding
import com.filewall.ui.convert.ConvertScreen
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.unit.dp
import com.filewall.ui.ai.AskAiFab
import com.filewall.ui.ai.AiChatSheet
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.filewall.R
import com.filewall.ui.storage.StorageSheet
import com.filewall.di.AppContainer
import com.filewall.model.VaultFilter
import com.filewall.model.VaultItem
import com.filewall.model.VaultComment
import com.filewall.ui.common.VaultHeader
import com.filewall.ui.hidden.HiddenGate
import com.filewall.ui.security.SecurityScreen
import com.filewall.ui.security.SecurityViewModel
import com.filewall.ui.vault.ConfirmDialog
import com.filewall.ui.vault.MoveToFolderDialog
import com.filewall.ui.vault.TextInputDialog
import com.filewall.ui.vault.VaultScreen
import com.filewall.ui.vault.VaultViewModel
import com.filewall.ui.viewer.ViewerScreen
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private enum class Tab { VAULT, HIDDEN, CONVERT, SECURITY }

/** Dialogs raised from the viewer, which lives above the tab content. */
private sealed interface ViewerDialog {
    data object Rename : ViewerDialog
    data object Move : ViewerDialog
    data object Delete : ViewerDialog
}

@Composable
fun FileWallRoot(container: AppContainer, modifier: Modifier = Modifier) {
    val switcherScope = androidx.compose.runtime.rememberCoroutineScope()
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    // The language switcher belongs to the main tabs only; it stays out of the way of open files.
    var fileOpen by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box(modifier.fillMaxSize()) {
        FileWallScreens(container, Modifier.fillMaxSize(), onFileOpenChange = { fileOpen = it })
        if (!fileOpen) com.wrcovid.kit.language.LanguageSwitcher(
            restartBody = androidx.compose.ui.res.stringResource(com.filewall.R.string.language_restart_body),
            onLanguageSaved = { tag ->
                // Committed immediately, then mirrored to the settings store. The screen restarts as
                // soon as the language changes, so the background write alone could be cut short.
                com.filewall.util.LanguagePrefs.save(appContext, tag)
                switcherScope.launch(kotlinx.coroutines.NonCancellable) { container.settings.setLanguage(tag) }
            },
            modifier = Modifier
                .align(androidx.compose.ui.Alignment.TopEnd)
                .statusBarsPadding()
                .padding(end = 8.dp, top = 4.dp),
        )
    }
}

@Composable
private fun FileWallScreens(
    container: AppContainer,
    modifier: Modifier = Modifier,
    onFileOpenChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    val vaultViewModel: VaultViewModel = viewModel(factory = VaultViewModel.Factory(container))
    val securityViewModel: SecurityViewModel =
        viewModel(factory = SecurityViewModel.Factory(context, container))

    val settings by container.settings.settings
        .collectAsStateWithLifecycle(initialValue = com.filewall.data.settings.VaultSettings())
    val storage by container.repository.storage
        .collectAsStateWithLifecycle(initialValue = com.filewall.model.StorageBreakdown())
    val vaultState by vaultViewModel.state.collectAsStateWithLifecycle()

    var tab by remember { mutableStateOf(Tab.VAULT) }
    var searchRequest by remember { mutableIntStateOf(0) }
    var viewerItem by remember { mutableStateOf<VaultItem?>(null) }
    val viewerCommentsFlow = remember(viewerItem?.id) {
        viewerItem?.let { container.repository.observeComments(it.id) }
            ?: kotlinx.coroutines.flow.flowOf(emptyList<VaultComment>())
    }
    val viewerComments by viewerCommentsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    var viewerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(viewerOpen) { onFileOpenChange(viewerOpen) }
    var showStorage by remember { mutableStateOf(false) }
    var showAi by remember { mutableStateOf(false) }
    val viewerProgress by animateFloatAsState(
        targetValue = if (viewerOpen) 1f else 0f,
        animationSpec = tween(durationMillis = 280),
        label = "viewerProgress",
    )
    var viewerDialog by remember { mutableStateOf<ViewerDialog?>(null) }
    var changingPasscode by remember { mutableStateOf(false) }

    val snackbarHost = remember { SnackbarHostState() }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val item = viewerItem
        if (uri != null && item != null) vaultViewModel.export(item, uri)
    }

    val commentsExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"),
    ) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                val csv = container.repository.commentsCsv()
                context.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                    ?: error("Could not open the selected destination")
            }.onSuccess {
                snackbarHost.showSnackbar("Comments CSV exported")
            }.onFailure {
                snackbarHost.showSnackbar("Could not export comments: " + (it.message ?: "unknown error"))
            }
        }
    }

    // Drive occasionally needs an Activity to collect scope consent. The result carries no
    // account payload — the user simply retries the action once permission is granted.
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { }

    LaunchedEffect(Unit) {
        launch { vaultViewModel.messages.collect { snackbarHost.showSnackbar(it) } }
        launch { securityViewModel.messages.collect { snackbarHost.showSnackbar(it) } }
        launch { securityViewModel.consentRequests.collect { consentLauncher.launch(it) } }

        // Firebase Auth restores its persisted session automatically. Reconcile
        // once on launch so returning signed-in users receive remote changes
        // even before making a local edit.
        securityViewModel.syncNow(announce = false)

        // Push-on-mutation without a hook on every VaultRepository call site: any local edit —
        // unlocked or hidden side, files or folders — ticks this combined flow, and a change is
        // followed by a debounced sync a few seconds later once things settle. Silent
        // (announce = false): a manual "Sync now" still pops the Snackbar, this one doesn't
        // spam it on every keystroke-level edit.
        launch {
            kotlinx.coroutines.flow.combine(
                container.repository.observeItems(hidden = false),
                container.repository.observeItems(hidden = true),
                container.repository.observeFolders(hidden = false),
                container.repository.observeFolders(hidden = true),
            ) { a, b, c, d -> a.size + b.size + c.size + d.size }
                .debounce(3_000)
                .collect { securityViewModel.syncNow(announce = false) }
        }

        // Launcher shortcuts (long-press the app icon): jump straight to a destination.
        launch {
            container.pendingShortcut.collect { action ->
                if (action == null) return@collect
                container.pendingShortcut.value = null
                when (action) {
                    com.filewall.ShortcutActions.SEARCH -> { tab = Tab.VAULT; searchRequest++ }
                    com.filewall.ShortcutActions.CONVERT -> tab = Tab.CONVERT
                    com.filewall.ShortcutActions.SETTINGS -> tab = Tab.SECURITY
                    else -> Unit
                }
            }
        }

        // A watch handoff notification names an item; open it, then clear the request so a
        // configuration change does not re-open it behind the user's back.
        launch {
            container.pendingOpen.collect { itemId ->
                if (itemId == null) return@collect
                val item = container.repository.observeItem(itemId).first()
                container.pendingOpen.value = null
                if (item != null && !item.hidden) {
                    tab = Tab.VAULT
                    if (item.extension.equals("zip", ignoreCase = true)) {
                        com.filewall.data.zip.VaultUnzipper.launch(context, container.repository, item)
                    } else {
                        viewerItem = item
                        viewerOpen = true
                    }
                }
            }
        }
    }

    // Selecting the Hidden tab and the Hidden pill are the same act; keep them in step.
    LaunchedEffect(tab) {
        when (tab) {
            Tab.HIDDEN -> vaultViewModel.setFilter(VaultFilter.HIDDEN)
            Tab.VAULT -> vaultViewModel.setFilter(VaultFilter.UNLOCKED)
            Tab.SECURITY -> Unit
            Tab.CONVERT -> Unit
        }
    }
    LaunchedEffect(vaultState.filter) {
        if (tab != Tab.SECURITY) {
            tab = if (vaultState.filter == VaultFilter.HIDDEN) Tab.HIDDEN else Tab.VAULT
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            // Any touch anywhere restarts the inactivity countdown.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent()
                        container.lock.touch()
                    }
                }
            },
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            if (tab != Tab.SECURITY) {
                AskAiFab(
                    onClick = { showAi = true },
                    modifier = Modifier.padding(bottom = 92.dp),
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHost) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                TabItem(Tab.VAULT, tab, Icons.Filled.PhotoLibrary, R.string.tab_open_vault) { tab = it }
                TabItem(Tab.HIDDEN, tab, Icons.Filled.Lock, R.string.tab_hidden) { tab = it }
                TabItem(Tab.CONVERT, tab, Icons.Filled.SwapHoriz, R.string.convert_tab) { tab = it }
                TabItem(Tab.SECURITY, tab, Icons.Filled.Settings, R.string.tab_security) { tab = it }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            VaultHeader(
                totalBytes = storage.totalBytes,
                onStorageClick = { showStorage = true },
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val current = when (tab) { Tab.SECURITY -> Tab.SECURITY; Tab.CONVERT -> Tab.CONVERT; else -> Tab.VAULT }
            when (current) {
                Tab.VAULT, Tab.HIDDEN -> VaultScreen(
                    viewModel = vaultViewModel,
                    searchRequest = searchRequest,
                    pinManager = container.pinManager,
                    settings = settings,
                    onUnlockHidden = { container.lock.unlock() },
                    onOpenItem = { item ->
                        if (item.extension.equals("zip", ignoreCase = true)) {
                            com.filewall.data.zip.VaultUnzipper.launch(context, container.repository, item)
                        } else {
                            viewerItem = item
                            viewerOpen = true
                        }
                        // Photos, video and PDFs render in-app. Anything else needs a viewer
                        // we do not ship, so hand it over immediately rather than showing an
                        // empty stage first.
                        val opensExternally = item.category == com.filewall.model.FileCategory.OTHER ||
                            (item.category == com.filewall.model.FileCategory.DOC && !item.isPdf)
                        if (opensExternally) {
                            scope.launch { openExternally(context, container, item) }
                        }
                    },
                )

                Tab.CONVERT -> ConvertScreen(repository = container.repository, modifier = Modifier.fillMaxSize())
                Tab.SECURITY -> SecurityScreen(
                    viewModel = securityViewModel,
                    onChangePasscode = {
                        // Dropping the old hash first is what puts HiddenGate into its
                        // set-then-confirm flow instead of asking for the code being replaced.
                        container.pinManager.clearPin()
                        changingPasscode = true
                    },
                )
            }
            }
        }
    }

    val unzipMessage by com.filewall.data.zip.UnzipMessages.message.collectAsState()
    unzipMessage?.let { text ->
        AlertDialog(
            onDismissRequest = { com.filewall.data.zip.UnzipMessages.clear() },
            title = { Text("Zip not unzipped") },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { com.filewall.data.zip.UnzipMessages.clear() }) { Text("OK") }
            },
        )
    }
    if (showStorage) {
        StorageSheet(breakdown = storage, onDismiss = { showStorage = false })
    }
    if (showAi) {
        AiChatSheet(
            title = "Ask AI",
            subtitle = "Your vault",
            consentKey = "vault-summary",
            suggestions = listOf(
                "How many files do I have?",
                "Which files are the largest?",
                "What did I save most recently?",
            ),
            loadContext = { summarizeVault(container) },
            onDismiss = { showAi = false },
        )
    }

    // ------------------------------------------------------------------ viewer

    viewerItem?.takeIf { viewerOpen || viewerProgress > 0f }?.let { item ->
        BackHandler { viewerOpen = false }

        ViewerScreen(
            item = item,
            modifier = Modifier.graphicsLayer {
                alpha = viewerProgress
                scaleX = 0.94f + 0.06f * viewerProgress
                scaleY = 0.94f + 0.06f * viewerProgress
            },
            loadImage = { target ->
                runCatching {
                    val bytes = container.repository.fullBytes(target)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }
                }.getOrNull()
            },
            videoPlayer = { playerModifier ->
                com.filewall.ui.viewer.VaultMediaPlayer(
                    item = item,
                    repository = container.repository,
                    modifier = playerModifier,
                )
            },
            documentViewer = { docModifier ->
                com.filewall.ui.viewer.DocumentViewer(
                    item = item,
                    decryptToCache = { container.repository.materialisePreview(it) },
                    modifier = docModifier,
                )
            },
            pdfViewer = { pdfModifier, fullScreen, onToolsVisibleChange ->
                // PDFs open in the native reader, with Draw, Add text, Sign, Undo and Save as new file.
                com.filewall.ui.viewer.NativePdfReader(
                    item = item,
                    decryptToCache = { container.repository.materialisePreview(it) },
                    saveCopy = { bytes, name -> saveMarkedCopy(context, container, item, bytes, name) },
                    fullScreen = fullScreen,
                    onToolsVisibleChange = onToolsVisibleChange,
                    modifier = pdfModifier,
                )
            },
            onClose = { viewerOpen = false },
            onExport = { exportWithDefault(context, item, { uri -> vaultViewModel.export(item, uri) }, { exportLauncher.launch(item.name) }) },
            onMove = { viewerDialog = ViewerDialog.Move },
            onRename = { viewerDialog = ViewerDialog.Rename },
            onDelete = { viewerDialog = ViewerDialog.Delete },
            onOpenExternally = { scope.launch { openExternally(context, container, item) } },
            comments = viewerComments,
            locationOnDevice = container.repository.locationOnDevice(item),
            onAddComment = { body -> scope.launch { container.repository.addComment(item.id, body) } },
            onExportComments = { commentsExportLauncher.launch("FileWall-comments.csv") },
        )

        when (viewerDialog) {
            null -> Unit

            ViewerDialog.Rename -> TextInputDialog(
                title = stringResource(R.string.dialog_rename_file),
                initialValue = item.name,
                onDismiss = { viewerDialog = null },
                onConfirm = { name ->
                    vaultViewModel.rename(item, name)
                    viewerItem = item.copy(name = name)
                    viewerDialog = null
                },
            )

            ViewerDialog.Move -> MoveToFolderDialog(
                folders = vaultState.folders,
                currentFolderId = item.folderId,
                onDismiss = { viewerDialog = null },
                onPick = { folderId ->
                    vaultViewModel.move(item, folderId)
                    viewerItem = item.copy(folderId = folderId)
                    viewerDialog = null
                },
            )

            ViewerDialog.Delete -> ConfirmDialog(
                title = stringResource(R.string.dialog_delete_item_title, item.name),
                body = stringResource(R.string.dialog_delete_item_body),
                confirmLabel = stringResource(R.string.action_delete),
                onDismiss = { viewerDialog = null },
                onConfirm = {
                    vaultViewModel.delete(listOf(item))
                    viewerDialog = null
                    viewerOpen = false
                },
            )
        }
    }

    // -------------------------------------------------------- passcode change

    if (changingPasscode) {
        BackHandler { changingPasscode = false }

        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
        ) {
            HiddenGate(
                pinManager = container.pinManager,
                biometricEnabled = false,
                disablePasscodeFallback = false,
                onUnlocked = {
                    changingPasscode = false
                    securityViewModel.onPasscodeChanged()
                },
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TabItem(
    target: Tab,
    current: Tab,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    labelRes: Int,
    onSelect: (Tab) -> Unit,
) {
    NavigationBarItem(
        selected = current == target,
        onClick = { onSelect(target) },
        icon = { Icon(icon, contentDescription = null) },
        label = { Text(stringResource(labelRes)) },
        colors = NavigationBarItemDefaults.colors(
            selectedIconColor = MaterialTheme.colorScheme.onPrimary,
            selectedTextColor = MaterialTheme.colorScheme.primary,
            indicatorColor = MaterialTheme.colorScheme.primary,
            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    )
}

/**
 * Decrypts an item into the preview cache and hands it to another app read-only.
 *
 * The copy is short-lived: [com.filewall.ui.lock.LockController] wipes the directory on
 * every lock, and the app clears it again on next launch.
 */
private suspend fun openExternally(
    context: android.content.Context,
    container: AppContainer,
    item: VaultItem,
) {
    runCatching {
        val file = container.repository.materialisePreview(item)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}

/**
 * Saves the marked-up PDF beside the original. Saving again replaces the same
 * "(marked)" copy instead of adding another file. Returns false if the save fails.
 */
private suspend fun saveMarkedCopy(
    context: android.content.Context,
    container: AppContainer,
    item: VaultItem,
    bytes: ByteArray,
    name: String,
): Boolean {
    val dir = java.io.File(context.cacheDir, "preview").apply { mkdirs() }
    val tmp = java.io.File(dir, "save-${System.currentTimeMillis()}.pdf")
    return try {
        tmp.writeBytes(bytes)
        val existing = container.repository.allItems().firstOrNull {
            it.name == name && it.folderId == item.folderId && it.hidden == item.hidden && it.deletedAt == 0L
        }
        if (existing != null) {
            android.util.Log.i("FileWallDoc", "save: replacing ${existing.id} with ${bytes.size} bytes")
            container.repository.replacePlaintext(existing, tmp)
        } else {
            android.util.Log.i("FileWallDoc", "save: first save of $name (${bytes.size} bytes)")
            container.repository.importPlaintext(
                name = name,
                mimeType = "application/pdf",
                hidden = item.hidden,
                folderId = item.folderId,
                addedAt = System.currentTimeMillis(),
                source = tmp,
            )
        }
        android.util.Log.i("FileWallDoc", "save: done $name")
        true
    } catch (e: Exception) {
        android.util.Log.e("FileWallDoc", "save failed: $name", e)
        false
    } finally {
        tmp.delete()
    }
}

/** Names, categories and sizes of visible files only. Hidden files are never sent. */
private suspend fun summarizeVault(container: AppContainer): String =
    container.repository.allItems()
        .filter { it.deletedAt == 0L && !it.hidden }
        .take(300)
        .joinToString("\n") { "${it.name} | ${it.category.name} | ${it.sizeBytes} bytes" }

/**
 * Export goes straight to the chosen Drive folder when one is set. Hidden files always ask
 * where to save, so they never reach Drive without the user choosing it. If the Drive folder
 * refuses the file, the user is told and asked where to save instead.
 */
private fun exportWithDefault(
    context: android.content.Context,
    item: VaultItem,
    toUri: (android.net.Uri) -> Unit,
    askWhere: () -> Unit,
) {
    val folderChosen = !item.hidden && com.filewall.data.drive.DriveFolder.get(context) != null
    val target = if (folderChosen) {
        runCatching { com.filewall.data.drive.DriveFolder.createTarget(context, item.name) }
            .onFailure { android.util.Log.e("FileWallDoc", "drive: export failed for ${item.name}", it) }
            .getOrNull()
    } else {
        null
    }
    if (target != null) {
        com.filewall.data.drive.DriveMarks.add(context, item.id)
        toUri(target)
    } else {
        if (folderChosen) {
            android.widget.Toast.makeText(
                context,
                "The Drive folder did not accept this file. Choose where to save it.",
                android.widget.Toast.LENGTH_LONG,
            ).show()
        }
        askWhere()
    }
}
