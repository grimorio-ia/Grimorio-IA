package eu.kanade.tachiyomi.ui.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.nsd.NsdServiceInfo
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.download.CancelQueuedWorkDialog
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.transfer.MangaTransferEdition
import eu.kanade.tachiyomi.data.transfer.TransferEdition
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import eu.kanade.tachiyomi.data.transfer.wifiTransferDeviceName
import eu.kanade.tachiyomi.ui.download.rememberDownloadNotificationPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.automirroredrounded.ArrowForward
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Download
import mihon.icons.materialsymbols.rounded.Folder
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Search
import mihon.icons.materialsymbols.rounded.Sync
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

private enum class TransferMode { HOME, LIBRARY, FILES, RECEIVE }

internal class WifiTransferScreen(
    private val initialSelection: Set<Long> = emptySet(),
    private val startInFiles: Boolean = false,
) : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val controller = remember { context.appGraph.wifiTransferController }
        val state by controller.state.collectAsStateWithLifecycle()
        val requestNotifications = rememberDownloadNotificationPermission()
        val preferences = remember { context.getSharedPreferences("wifi_transfer", Context.MODE_PRIVATE) }
        var mode by rememberSaveable {
            mutableStateOf(
                when {
                    startInFiles -> TransferMode.FILES
                    initialSelection.isNotEmpty() -> TransferMode.LIBRARY
                    else -> TransferMode.HOME
                },
            )
        }
        var selected by rememberSaveable { mutableStateOf(initialSelection.toLongArray()) }
        var edition by rememberSaveable { mutableStateOf(MangaTransferEdition.BOTH) }
        var search by rememberSaveable { mutableStateOf("") }
        var library by remember { mutableStateOf<List<Manga>?>(null) }
        var libraryFailed by remember { mutableStateOf(false) }
        var showMissing by rememberSaveable { mutableStateOf(false) }
        var expandedWork by rememberSaveable { mutableStateOf<String?>(null) }
        var showCancel by rememberSaveable { mutableStateOf(false) }
        var folder by remember {
            val saved = preferences.getString("receive_folder", null)?.let(Uri::parse)
            mutableStateOf(
                saved?.takeIf { uri ->
                    context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
                },
            )
        }
        var folderError by remember { mutableStateOf(false) }
        val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val persisted = runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }.isSuccess
                if (persisted) {
                    folder = uri
                    preferences.edit().putString("receive_folder", uri.toString()).apply()
                }
                folderError = !persisted
            }
        }
        val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
            if (files.isNotEmpty()) controller.prepareFiles(files)
        }
        val sendFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                mode = TransferMode.FILES
                controller.prepareFolder(uri)
            }
        }
        LaunchedEffect(mode) {
            if (mode != TransferMode.LIBRARY || library != null) return@LaunchedEffect
            try {
                library = withContext(Dispatchers.IO) {
                    context.appGraph.getFavorites.await().sortedBy { it.title.lowercase() }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                libraryFailed = true
            }
        }
        val receiving = state.direction == TransferDirection.RECEIVE || mode == TransferMode.RECEIVE
        val offer = state.outgoing?.offer?.takeIf { it.items.isNotEmpty() }
        val pickingLibrary = mode == TransferMode.LIBRARY && !receiving && offer == null
        val browse = !receiving && offer != null && when (state.phase) {
            TransferPhase.IDLE, TransferPhase.ERROR, TransferPhase.CONNECTING -> true
            else -> false
        }
        val folderLabel = folder?.let(::folderName)
        val needsFolder = state.incoming?.items?.any { it.edition == TransferEdition.FILE } == true
        val queueOffer = if (receiving) state.incoming else offer
        val requestStop = {
            if (queueOffer != null) showCancel = true else controller.cancelTransfer(delete = false)
        }
        if (showCancel) {
            CancelQueuedWorkDialog(
                title = stringResource(MR.strings.wifi_transfer_title),
                canDelete = receiving && state.saved > 0,
                onCancel = { delete ->
                    showCancel = false
                    controller.cancelTransfer(delete)
                },
                onDismiss = { showCancel = false },
            )
        }
        DisposableEffect(browse) {
            if (browse) controller.discover()
            onDispose { if (browse) controller.stopDiscovery() }
        }

        fun receive() {
            mode = TransferMode.RECEIVE
            controller.receive()
            requestNotifications()
        }

        fun back() {
            if (state.direction != null && state.phase.active) {
                navigator.pop()
            } else {
                controller.clear()
                if (mode == TransferMode.HOME || initialSelection.isNotEmpty()) {
                    navigator.pop()
                } else {
                    mode = TransferMode.HOME
                }
            }
        }

        BackHandler { back() }
        val title = when {
            receiving -> MR.strings.wifi_transfer_receive
            offer != null -> MR.strings.wifi_transfer_send
            mode == TransferMode.LIBRARY -> MR.strings.wifi_transfer_manga
            mode == TransferMode.FILES -> MR.strings.wifi_transfer_files
            else -> MR.strings.wifi_transfer_title
        }
        val results = remember(library, search) {
            library.orEmpty().filter { it.title.contains(search.trim(), ignoreCase = true) }
        }
        Scaffold(
            topBar = { scroll -> AppBar(title = stringResource(title), navigateUp = ::back, scrollBehavior = scroll) },
            bottomBar = {
                if (receiving && state.phase.active) {
                    ReceiveActions(
                        phase = state.phase,
                        canAccept = !needsFolder || folderLabel != null,
                        accept = { controller.decide(folder, true) },
                        decline = { controller.decide(null, false) },
                        stop = requestStop,
                        pause = controller::pauseTransfer,
                        resume = controller::resumeTransfer,
                    )
                } else if (pickingLibrary) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Box(
                            Modifier.fillMaxWidth().navigationBarsPadding().padding(
                                horizontal = 20.dp,
                                vertical = 10.dp,
                            ),
                        ) {
                            Button(
                                onClick = { controller.prepareManga(selected.toSet(), edition) },
                                enabled = !state.phase.active && selected.isNotEmpty(),
                                modifier = Modifier.align(Alignment.Center).widthIn(max = 600.dp).fillMaxWidth(),
                            ) { Text(stringResource(MR.strings.wifi_transfer_review_selection, selected.size)) }
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxWidth().padding(padding), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when {
                        receiving -> item {
                            ReceivePane(
                                state = state,
                                folderLabel = folderLabel,
                                folderError = folderError,
                                chooseFolder = { folderPicker.launch(folder) },
                                retry = ::receive,
                                close = ::back,
                                cancel = requestStop,
                            )
                        }

                        offer != null -> item {
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                TransferSummary(offer)
                                when {
                                    state.phase == TransferPhase.COMPLETE -> {
                                        Heading(stringResource(MR.strings.wifi_transfer_sent))
                                        state.averageSpeed(LocalContext.current)?.let { Supporting(it) }
                                        Button(onClick = ::back) { Text(stringResource(MR.strings.action_close)) }
                                    }

                                    state.phase.active -> OutgoingStatus(
                                        state,
                                        offer,
                                        remainConfirmed = controller::confirmPeer,
                                        pause = controller::pauseTransfer,
                                        resume = controller::resumeTransfer,
                                        cancel = requestStop,
                                    )

                                    else -> {
                                        DevicePicker(
                                            state,
                                            refresh = {
                                                controller.stopDiscovery()
                                                controller.discover()
                                            },
                                            send = { peer, address, code ->
                                                controller.send(peer, address, code)
                                                requestNotifications()
                                            },
                                        )
                                        if (state.canRetry && state.issue != null) {
                                            OutlinedButton(onClick = controller::resumeTransfer) {
                                                Text(stringResource(MR.strings.action_retry))
                                            }
                                            TextButton(onClick = requestStop) {
                                                Text(stringResource(MR.strings.action_cancel))
                                            }
                                        }
                                        TextButton(onClick = {
                                            controller.clear()
                                            showMissing = false
                                            if (mode == TransferMode.HOME) mode = TransferMode.FILES
                                        }) { Text(stringResource(MR.strings.wifi_transfer_edit)) }
                                    }
                                }
                                MissingChapters(state.outgoing?.missing?.size ?: 0, showMissing) {
                                    showMissing = !showMissing
                                }
                            }
                        }

                        mode == TransferMode.HOME -> item {
                            TransferHub(
                                openLibrary = { mode = TransferMode.LIBRARY },
                                openFiles = {
                                    mode = TransferMode.FILES
                                    filePicker.launch(arrayOf("*/*"))
                                },
                                openFolder = { sendFolderPicker.launch(null) },
                                receive = ::receive,
                            )
                        }

                        pickingLibrary -> {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Heading(stringResource(MR.strings.wifi_transfer_choose_chapters))
                                        Supporting(stringResource(MR.strings.wifi_transfer_manga_hint))
                                    }
                                    OutlinedTextField(
                                        value = search,
                                        onValueChange = { search = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        label = { Text(stringResource(MR.strings.wifi_transfer_search_library)) },
                                        leadingIcon = {
                                            Icon(MaterialSymbols.Rounded.Search, contentDescription = null)
                                        },
                                        trailingIcon = {
                                            if (search.isNotEmpty()) {
                                                IconButton(onClick = { search = "" }) {
                                                    Icon(
                                                        MaterialSymbols.Rounded.Close,
                                                        stringResource(MR.strings.wifi_transfer_clear_search),
                                                    )
                                                }
                                            }
                                        },
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        MangaTransferEdition.entries.forEach { option ->
                                            val label = when (option) {
                                                MangaTransferEdition.ORIGINAL -> MR.strings.wifi_transfer_original
                                                MangaTransferEdition.ENHANCED -> MR.strings.wifi_transfer_enhanced
                                                MangaTransferEdition.BOTH -> MR.strings.wifi_transfer_both
                                            }
                                            FilterChip(
                                                selected = edition == option,
                                                onClick = { edition = option },
                                                enabled = !state.phase.active,
                                                label = { Text(stringResource(label)) },
                                            )
                                        }
                                    }
                                    when {
                                        libraryFailed -> TransferError(TransferIssue.FAILED)
                                        library == null || state.phase.active -> LinearProgressIndicator(
                                            Modifier.fillMaxWidth(),
                                        )
                                        library?.isEmpty() == true -> Supporting(
                                            stringResource(MR.strings.information_empty_library),
                                        )
                                        results.isEmpty() -> Supporting(
                                            stringResource(MR.strings.wifi_transfer_no_results),
                                        )
                                    }
                                    state.issue?.let { TransferError(it) }
                                    MissingChapters(state.outgoing?.missing?.size ?: 0, showMissing) {
                                        showMissing = !showMissing
                                    }
                                }
                            }
                            items(results, key = { it.id }, contentType = { "manga" }) { manga ->
                                TransferLibraryItem(
                                    manga = manga,
                                    checked = manga.id in selected,
                                    enabled = !state.phase.active,
                                    onCheckedChange = { value ->
                                        selected = if (value) {
                                            selected + manga.id
                                        } else {
                                            selected.filter { it != manga.id }.toLongArray()
                                        }
                                    },
                                )
                            }
                        }

                        else -> item {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Supporting(stringResource(MR.strings.wifi_transfer_files_hint))
                                if (state.phase.active) LinearProgressIndicator(Modifier.fillMaxWidth())
                                state.issue?.let { TransferError(it) }
                                Button(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !state.phase.active) {
                                    Text(stringResource(MR.strings.wifi_transfer_choose_files))
                                }
                                TextButton(
                                    onClick = { sendFolderPicker.launch(null) },
                                    enabled = !state.phase.active,
                                ) { Text(stringResource(MR.strings.wifi_transfer_choose_folder)) }
                            }
                        }
                    }
                    if (queueOffer != null) wifiTransferQueue(queueOffer, state, expandedWork) { expandedWork = it }
                    if (showMissing && !receiving) {
                        items(state.outgoing?.missing.orEmpty()) { missing ->
                            val label = if (missing.edition == TransferEdition.ENHANCED) {
                                MR.strings.wifi_transfer_enhanced
                            } else {
                                MR.strings.wifi_transfer_original
                            }
                            ListItem(
                                headlineContent = { Text(missing.manga) },
                                supportingContent = {
                                    Text(
                                        stringResource(
                                            MR.strings.wifi_transfer_missing_item,
                                            missing.chapter,
                                            stringResource(label),
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferHub(
    openLibrary: () -> Unit,
    openFiles: () -> Unit,
    openFolder: () -> Unit,
    receive: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Heading(stringResource(MR.strings.wifi_transfer_nearby))
                Supporting(stringResource(MR.strings.wifi_transfer_same_network))
                Button(onClick = receive) { Text(stringResource(MR.strings.wifi_transfer_make_visible)) }
            }
        }
        Column {
            Text(
                stringResource(MR.strings.wifi_transfer_send),
                modifier = Modifier.padding(bottom = 6.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            ActionRow(
                title = stringResource(MR.strings.wifi_transfer_manga),
                subtitle = stringResource(MR.strings.wifi_transfer_manga_hint),
                icon = MaterialSymbols.Rounded.Download,
                onClick = openLibrary,
            )
            HorizontalDivider()
            ActionRow(
                title = stringResource(MR.strings.wifi_transfer_files),
                subtitle = stringResource(MR.strings.wifi_transfer_files_hint),
                icon = MaterialSymbols.Rounded.Folder,
                onClick = openFiles,
            )
            HorizontalDivider()
            ActionRow(
                title = stringResource(MR.strings.wifi_transfer_send_folder),
                subtitle = stringResource(MR.strings.wifi_transfer_send_folder_hint),
                icon = MaterialSymbols.Rounded.Folder,
                onClick = openFolder,
            )
        }
    }
}

@Composable
private fun TransferLibraryItem(
    manga: Manga,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val author = manga.author?.takeUnless { it.isBlank() }
    ListItem(
        headlineContent = {
            Text(
                text = manga.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = author?.let {
            { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = {
            MangaCover.Book(
                data = manga.asMangaCover(),
                modifier = Modifier.width(52.dp),
            )
        },
        trailingContent = {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        },
        colors = ListItemDefaults.colors(
            containerColor = if (checked) colors.secondaryContainer else colors.surfaceContainerLow,
            headlineColor = if (checked) colors.onSecondaryContainer else colors.onSurface,
            supportingColor = if (checked) colors.onSecondaryContainer else colors.onSurfaceVariant,
        ),
        modifier = Modifier
            .clip(MaterialTheme.shapes.medium)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            ),
    )
}

@Composable
private fun ActionRow(title: String, subtitle: String?, icon: ImageVector, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = subtitle?.let { { Text(it) } },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Icon(MaterialSymbols.AutoMirroredRounded.ArrowForward, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
    )
}

@Composable
private fun DevicePicker(
    state: WifiTransferState,
    refresh: () -> Unit,
    send: (NsdServiceInfo?, String, String) -> Unit,
) {
    var manual by rememberSaveable(state.issue == TransferIssue.MANUAL_REQUIRED) {
        mutableStateOf(state.issue == TransferIssue.MANUAL_REQUIRED)
    }
    var address by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(MR.strings.wifi_transfer_peer),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = refresh) {
                Icon(MaterialSymbols.Rounded.Refresh, stringResource(MR.strings.wifi_transfer_refresh))
            }
        }
        state.issue?.let { TransferError(it) }
        if (state.peers.isEmpty()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(
                            if (state.discoveryFailed) {
                                MR.strings.wifi_transfer_discovery_stopped
                            } else {
                                MR.strings.wifi_transfer_looking
                            },
                        ),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Supporting(
                        stringResource(
                            if (state.discoveryFailed) {
                                MR.strings.wifi_transfer_discovery_failed
                            } else {
                                MR.strings.wifi_transfer_discover_hint
                            },
                        ),
                    )
                }
            }
        } else {
            Supporting(stringResource(MR.strings.wifi_transfer_select_ready))
            Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
                Column {
                    state.peers.sortedBy { it.serviceName.lowercase() }.forEachIndexed { index, peer ->
                        if (index > 0) HorizontalDivider()
                        ListItem(
                            headlineContent = { Text(peer.serviceName) },
                            trailingContent = {
                                Icon(MaterialSymbols.AutoMirroredRounded.ArrowForward, contentDescription = null)
                            },
                            colors = ListItemDefaults.colors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                            modifier = Modifier.clickable(role = Role.Button) { send(peer, "", "") },
                        )
                    }
                }
            }
        }
        TextButton(onClick = { manual = !manual }) {
            Text(
                stringResource(
                    if (manual) MR.strings.wifi_transfer_hide_manual else MR.strings.wifi_transfer_connect_manual,
                ),
            )
        }
        if (manual) {
            Supporting(stringResource(MR.strings.wifi_transfer_manual_details))
            OutlinedTextField(
                value = address,
                onValueChange = { address = it.take(32) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(MR.strings.wifi_transfer_address)) },
            )
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.take(28) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(MR.strings.wifi_transfer_code)) },
            )
            Button(
                enabled = address.isNotBlank() && code.isNotBlank(),
                onClick = { send(null, address, code) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(MR.strings.wifi_transfer_connect)) }
        }
    }
}

@Composable
private fun OutgoingStatus(
    state: WifiTransferState,
    offer: TransferOffer,
    remainConfirmed: () -> Unit,
    pause: () -> Unit,
    resume: () -> Unit,
    cancel: () -> Unit,
) {
    val title = when (state.phase) {
        TransferPhase.PAIRING -> MR.strings.wifi_transfer_check_devices
        TransferPhase.PAUSED -> MR.strings.queued_work_paused
        TransferPhase.CONNECTING -> MR.strings.wifi_transfer_connecting
        TransferPhase.WAITING_APPROVAL -> MR.strings.wifi_transfer_wait_approval
        else -> MR.strings.wifi_transfer_sending
    }
    Heading(stringResource(title))
    state.peerName?.let { Supporting(it) }
    if (state.phase == TransferPhase.PAIRING) {
        state.comparison?.let { Comparison(it, sending = true) }
    } else {
        TransferProgress(state, offer)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.phase == TransferPhase.PAIRING) {
            Button(onClick = remainConfirmed) { Text(stringResource(MR.strings.wifi_transfer_confirm_peer)) }
        }
        if (state.phase == TransferPhase.TRANSFERRING) {
            OutlinedButton(onClick = pause) { Text(stringResource(MR.strings.action_pause)) }
        }
        if (state.phase == TransferPhase.PAUSED) {
            Button(onClick = resume) { Text(stringResource(MR.strings.action_resume)) }
        }
        TextButton(onClick = cancel) { Text(stringResource(MR.strings.action_cancel)) }
    }
}

@Composable
private fun ReceivePane(
    state: WifiTransferState,
    folderLabel: String?,
    folderError: Boolean,
    chooseFolder: () -> Unit,
    retry: () -> Unit,
    close: () -> Unit,
    cancel: () -> Unit,
) {
    var manual by rememberSaveable(state.session) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (state.phase) {
            TransferPhase.IDLE, TransferPhase.ERROR -> {
                Heading(stringResource(MR.strings.wifi_transfer_receive))
                state.issue?.let { TransferError(it) }
                if (state.saved > 0) {
                    TextButton(onClick = cancel) { Text(stringResource(MR.strings.action_cancel)) }
                }
                Button(onClick = retry, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(MR.strings.wifi_transfer_make_visible))
                }
                TextButton(onClick = close) { Text(stringResource(MR.strings.action_close)) }
            }

            TransferPhase.LISTENING -> {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(MaterialSymbols.Rounded.Download, contentDescription = null)
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                stringResource(
                                    if (state.discoveryFailed) {
                                        MR.strings.wifi_transfer_manual_receive
                                    } else {
                                        MR.strings.wifi_transfer_ready
                                    },
                                ),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                state.localName ?: wifiTransferDeviceName,
                                style = MaterialTheme.typography.headlineSmall,
                            )
                        }
                    }
                }
                Supporting(
                    stringResource(
                        if (state.discoveryFailed) {
                            MR.strings.wifi_transfer_discovery_failed
                        } else {
                            MR.strings.wifi_transfer_receive_hint
                        },
                    ),
                )
                if (state.incoming != null) Supporting(stringResource(MR.strings.wifi_transfer_wait_resume))
                ReceiveFolder(folderLabel, folderError, chooseFolder)
                TextButton(onClick = { manual = !manual }) {
                    Text(
                        stringResource(
                            if (manual) MR.strings.wifi_transfer_hide_manual else MR.strings.wifi_transfer_manual,
                        ),
                    )
                }
                if (manual) {
                    state.address?.let {
                        Text(
                            stringResource(MR.strings.wifi_transfer_manual_address, it),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    state.code?.let {
                        Text(it, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                    }
                }
                state.issue?.let { TransferError(it) }
            }

            TransferPhase.PAIRING -> {
                Heading(stringResource(MR.strings.wifi_transfer_check_devices))
                state.comparison?.let { Comparison(it, sending = false) }
            }

            TransferPhase.PAUSED -> {
                Heading(stringResource(MR.strings.queued_work_paused))
                state.incoming?.let { TransferProgress(state, it) }
            }

            TransferPhase.REVIEW -> {
                Heading(stringResource(MR.strings.wifi_transfer_review_incoming))
                state.incoming?.let { offer ->
                    TransferSummary(offer)
                    val names = offer.items.filter { it.edition == TransferEdition.FILE }.map { it.displayName }
                    if (names.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                names.take(5).forEach { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                if (names.size >
                                    5
                                ) {
                                    Supporting(stringResource(MR.strings.wifi_transfer_more, names.size - 5))
                                }
                            }
                        }
                    }
                    state.comparison?.let {
                        Supporting(
                            stringResource(MR.strings.wifi_transfer_match_number, it.chunked(3).joinToString(" ")),
                        )
                    }
                    if (offer.items.any { it.edition == TransferEdition.FILE }) {
                        ReceiveFolder(folderLabel, folderError, chooseFolder)
                    }
                }
            }

            TransferPhase.COMPLETE -> {
                Heading(stringResource(MR.strings.wifi_transfer_received))
                state.incoming?.let { TransferSummary(it) }
                if (state.kept > 0) Supporting(stringResource(MR.strings.wifi_transfer_kept, state.kept))
                Button(onClick = close) { Text(stringResource(MR.strings.action_close)) }
            }

            else -> {
                Heading(stringResource(MR.strings.wifi_transfer_receiving))
                val offer = state.incoming
                if (offer == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else TransferProgress(state, offer)
            }
        }
    }
}

@Composable
private fun ReceiveFolder(label: String?, error: Boolean, choose: () -> Unit) {
    Column {
        HorizontalDivider()
        ListItem(
            headlineContent = { Text(stringResource(MR.strings.wifi_transfer_destination)) },
            supportingContent = { Text(label ?: stringResource(MR.strings.wifi_transfer_destination_missing)) },
            leadingContent = { Icon(MaterialSymbols.Rounded.Folder, contentDescription = null) },
            trailingContent = { Icon(MaterialSymbols.AutoMirroredRounded.ArrowForward, contentDescription = null) },
            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
            modifier = Modifier.clickable(role = Role.Button, onClick = choose),
        )
        if (error) {
            Text(
                stringResource(MR.strings.wifi_transfer_folder_failed),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun ReceiveActions(
    phase: TransferPhase,
    canAccept: Boolean,
    accept: () -> Unit,
    decline: () -> Unit,
    stop: () -> Unit,
    pause: () -> Unit,
    resume: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Box(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(Modifier.widthIn(max = 600.dp).fillMaxWidth()) {
                if (phase == TransferPhase.REVIEW) {
                    Button(onClick = accept, enabled = canAccept, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(MR.strings.wifi_transfer_accept))
                    }
                    TextButton(onClick = decline, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(MR.strings.wifi_transfer_decline))
                    }
                } else {
                    if (phase == TransferPhase.TRANSFERRING) {
                        OutlinedButton(onClick = pause, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(MR.strings.action_pause))
                        }
                    }
                    if (phase == TransferPhase.PAUSED) {
                        Button(onClick = resume, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(MR.strings.action_resume))
                        }
                    }
                    OutlinedButton(onClick = stop, modifier = Modifier.fillMaxWidth()) {
                        val label = if (phase == TransferPhase.LISTENING) {
                            MR.strings.wifi_transfer_stop_receiving
                        } else {
                            MR.strings.action_cancel
                        }
                        Text(stringResource(label))
                    }
                }
            }
        }
    }
}

@Composable
private fun Comparison(code: String, sending: Boolean) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(code.chunked(3).joinToString(" "), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(
                    if (sending) MR.strings.wifi_transfer_compare_sender else MR.strings.wifi_transfer_compare_receiver,
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = MaterialTheme.typography.headlineSmall)
}

@Composable
private fun Supporting(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun MissingChapters(count: Int, expanded: Boolean, toggle: () -> Unit) {
    if (count == 0) return
    Supporting(stringResource(MR.strings.wifi_transfer_missing, count))
    TextButton(onClick = toggle) {
        Text(
            stringResource(
                if (expanded) MR.strings.wifi_transfer_hide_missing else MR.strings.wifi_transfer_show_missing,
            ),
        )
    }
}

@Composable
private fun TransferSummary(offer: TransferOffer) {
    val size = Formatter.formatFileSize(LocalContext.current, offer.knownBytes)
    Text(
        offer.items.singleOrNull()?.takeIf { it.folder != null }?.let { item ->
            stringResource(MR.strings.wifi_transfer_folder_summary, item.displayName, item.files.size, size)
        } ?: stringResource(MR.strings.wifi_transfer_summary, offer.items.size, size),
        style = MaterialTheme.typography.titleMedium,
    )
    if (offer.hasUnknownSize) Supporting(stringResource(MR.strings.wifi_transfer_unknown_size))
}

@Composable
private fun TransferProgress(state: WifiTransferState, offer: TransferOffer) {
    if (state.phase == TransferPhase.TRANSFERRING && offer.knownBytes > 0 && !offer.hasUnknownSize) {
        LinearProgressIndicator(
            progress = { (state.bytes.toDouble() / offer.knownBytes).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (state.phase == TransferPhase.TRANSFERRING) {
        if (state.direction == TransferDirection.SEND) {
            Supporting(state.sendingMetrics(LocalContext.current, offer))
        }
        Supporting(stringResource(MR.strings.wifi_transfer_progress, state.completed, offer.items.size))
    }
}

@Composable
private fun TransferError(issue: TransferIssue) {
    val message = when (issue) {
        TransferIssue.NO_FILES -> MR.strings.wifi_transfer_no_files
        TransferIssue.WIFI -> MR.strings.wifi_transfer_wifi_required
        TransferIssue.ADDRESS -> MR.strings.wifi_transfer_address_failed
        TransferIssue.PEER_RESOLUTION -> MR.strings.wifi_transfer_peer_resolution_failed
        TransferIssue.PEER_UNREACHABLE -> MR.strings.wifi_transfer_peer_unreachable
        TransferIssue.SOURCE_UNAVAILABLE -> MR.strings.wifi_transfer_source_unavailable
        TransferIssue.SOURCE_FOLDER_UNAVAILABLE -> MR.strings.wifi_transfer_source_folder_unavailable
        TransferIssue.FOLDER_UNSUPPORTED -> MR.strings.wifi_transfer_folder_unsupported
        TransferIssue.SERVICE_BLOCKED -> MR.strings.wifi_transfer_service_blocked
        TransferIssue.AUTHENTICATION -> MR.strings.wifi_transfer_authentication_failed
        TransferIssue.PEER_PAUSED -> MR.strings.wifi_transfer_receiver_paused
        TransferIssue.DELETE_FAILED -> MR.strings.queued_work_delete_failed
        TransferIssue.CODE -> MR.strings.wifi_transfer_code_failed
        TransferIssue.MANUAL_REQUIRED -> MR.strings.wifi_transfer_manual_required
        TransferIssue.DECLINED -> MR.strings.wifi_transfer_declined
        TransferIssue.TIMED_OUT -> MR.strings.wifi_transfer_timed_out
        TransferIssue.INTERRUPTED -> MR.strings.wifi_transfer_interrupted
        TransferIssue.FAILED -> MR.strings.wifi_transfer_failed
    }
    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
}

private fun folderName(uri: Uri): String =
    runCatching { DocumentsContract.getTreeDocumentId(uri).substringAfterLast('/').substringAfterLast(':') }
        .getOrNull()?.ifBlank { uri.toString() } ?: uri.toString()
