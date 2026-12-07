package eu.kanade.tachiyomi.ui.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.transfer.MangaTransferEdition
import eu.kanade.tachiyomi.data.transfer.TransferEdition
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class WifiTransferViewModel(context: Context) : ViewModel() {
    internal val controller = WifiTransferController(context.applicationContext, viewModelScope)

    override fun onCleared() = controller.close()
}

private enum class TransferMode { MENU, MANGA, FILES, RECEIVE }

internal class WifiTransferScreen(private val initialSelection: Set<Long> = emptySet()) : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val controller = metroViewModel<WifiTransferViewModel>().controller
        val state by controller.state.collectAsStateWithLifecycle()
        val preferences = remember { context.getSharedPreferences("wifi_transfer", Context.MODE_PRIVATE) }
        var mode by rememberSaveable {
            mutableStateOf(if (initialSelection.isEmpty()) TransferMode.MENU else TransferMode.MANGA)
        }
        var selected by rememberSaveable { mutableStateOf(initialSelection.toLongArray()) }
        var edition by rememberSaveable { mutableStateOf(MangaTransferEdition.BOTH) }
        var library by remember { mutableStateOf<List<Manga>?>(null) }
        var libraryFailed by remember { mutableStateOf(false) }
        var code by remember { mutableStateOf("") }
        var showMissing by rememberSaveable { mutableStateOf(false) }
        var address by rememberSaveable { mutableStateOf("") }
        var peerName by rememberSaveable { mutableStateOf<String?>(null) }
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
                folder = uri.takeIf { persisted }
                folderError = !persisted
                preferences.edit().putString("receive_folder", folder?.toString()).apply()
            }
        }
        val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
            if (files.isNotEmpty()) controller.prepareFiles(files)
        }
        LaunchedEffect(mode) {
            if (mode == TransferMode.MANGA && library == null) {
                libraryFailed = false
                try {
                    library =
                        withContext(Dispatchers.IO) {
                            context.appGraph.getFavorites.await().sortedBy { it.title.lowercase() }
                        }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    libraryFailed = true
                }
            }
        }
        LaunchedEffect(state.outgoing) {
            if (state.outgoing?.offer?.items?.isNotEmpty() == true) controller.discover()
        }

        fun back() {
            if (mode == TransferMode.MENU || initialSelection.isNotEmpty()) {
                controller.close()
                navigator.pop()
            } else {
                controller.clear()
                mode = TransferMode.MENU
            }
        }
        BackHandler { back() }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(MR.strings.wifi_transfer_title),
                    navigateUp = ::back,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.padding(horizontal = 16.dp),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (mode == TransferMode.MENU) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(stringResource(MR.strings.wifi_transfer_same_network))
                            TransferMenuButton(stringResource(MR.strings.wifi_transfer_manga)) {
                                mode =
                                    TransferMode.MANGA
                            }
                            TransferMenuButton(stringResource(MR.strings.wifi_transfer_files)) {
                                mode =
                                    TransferMode.FILES
                            }
                            TransferMenuButton(stringResource(MR.strings.wifi_transfer_receive)) {
                                mode = TransferMode.RECEIVE
                                controller.receive()
                            }
                        }
                    }
                    return@LazyColumn
                }

                if (mode == TransferMode.RECEIVE) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ReceiveStatus(
                                state = state,
                                folderLabel = folder?.let(::folderName),
                                folderError = folderError,
                                chooseFolder = { folderPicker.launch(folder) },
                                accept = { controller.decide(folder, true) },
                                decline = { controller.decide(null, false) },
                                retry = controller::receive,
                                close = ::back,
                            )
                        }
                    }
                    return@LazyColumn
                }

                val plan = state.outgoing
                val busy =
                    state.phase in setOf(TransferPhase.PREPARING, TransferPhase.CONNECTING, TransferPhase.TRANSFERRING)
                if (plan == null || plan.offer.items.isEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (mode == TransferMode.MANGA) {
                                Text(
                                    stringResource(MR.strings.wifi_transfer_manga),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MangaTransferEdition.entries.forEach { item ->
                                        val label = when (item) {
                                            MangaTransferEdition.ORIGINAL -> MR.strings.wifi_transfer_original
                                            MangaTransferEdition.ENHANCED -> MR.strings.wifi_transfer_enhanced
                                            MangaTransferEdition.BOTH -> MR.strings.wifi_transfer_both
                                        }
                                        FilterChip(
                                            selected = edition == item,
                                            enabled = !busy,
                                            onClick = { edition = item },
                                            label = { Text(stringResource(label)) },
                                        )
                                    }
                                }
                                Button(
                                    onClick = { controller.prepareManga(selected.toSet(), edition) },
                                    enabled = !busy && selected.isNotEmpty(),
                                ) { Text(stringResource(MR.strings.wifi_transfer_review)) }
                                if (libraryFailed) TransferError(TransferIssue.FAILED)
                                if (library?.isEmpty() ==
                                    true
                                ) {
                                    Text(stringResource(MR.strings.information_empty_library))
                                }
                                if (library == null && !libraryFailed) LinearProgressIndicator(Modifier.fillMaxWidth())
                            } else {
                                Button(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !busy) {
                                    Text(stringResource(MR.strings.wifi_transfer_choose_files))
                                }
                            }
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            state.issue?.let { TransferError(it) }
                            MissingChaptersButton(plan?.missing?.size ?: 0, showMissing) { showMissing = !showMissing }
                        }
                    }
                    if (mode == TransferMode.MANGA) {
                        items(library.orEmpty(), key = { it.id }) { manga ->
                            val checked = manga.id in selected
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                    value = checked,
                                    enabled = !busy,
                                    role = Role.Checkbox,
                                    onValueChange = { value ->
                                        selected =
                                            if (value) {
                                                selected + manga.id
                                            } else {
                                                selected.filter {
                                                    it != manga.id
                                                }.toLongArray()
                                            }
                                    },
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null, enabled = !busy)
                                Text(manga.title)
                            }
                        }
                    }
                } else {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            TransferSummary(plan.offer)
                            MissingChaptersButton(plan.missing.size, showMissing) { showMissing = !showMissing }
                            if (state.phase == TransferPhase.COMPLETE) {
                                Text(stringResource(MR.strings.wifi_transfer_sent))
                                TextButton(onClick = ::back) { Text(stringResource(MR.strings.action_close)) }
                            } else {
                                SelectPeer(
                                    peers = state.peers.map { it.serviceName },
                                    peerName = peerName,
                                    select = { peerName = it },
                                    address = address,
                                    changeAddress = { address = it },
                                    code = code,
                                    changeCode = { code = it },
                                    enabled = !busy,
                                )
                                TransferProgress(state, plan.offer)
                                state.issue?.let { TransferError(it) }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled =
                                        !busy && code.isNotBlank() &&
                                            (state.peers.any { it.serviceName == peerName } || address.isNotBlank()),
                                        onClick = {
                                            val peer = state.peers.firstOrNull { it.serviceName == peerName }
                                            controller.send(peer, address, code)
                                        },
                                    ) { Text(stringResource(MR.strings.wifi_transfer_send)) }
                                    if (busy) {
                                        TextButton(onClick = controller::stop) {
                                            Text(stringResource(MR.strings.action_cancel))
                                        }
                                    } else {
                                        TextButton(onClick = controller::clear) {
                                            Text(stringResource(MR.strings.wifi_transfer_edit))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (showMissing) {
                    items(plan?.missing.orEmpty()) { missing ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(missing.manga, style = MaterialTheme.typography.labelLarge)
                            val edition = if (missing.edition == TransferEdition.ENHANCED) {
                                MR.strings.wifi_transfer_enhanced
                            } else {
                                MR.strings.wifi_transfer_original
                            }
                            Text(
                                stringResource(
                                    MR.strings.wifi_transfer_missing_item,
                                    missing.chapter,
                                    stringResource(edition),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingChaptersButton(count: Int, expanded: Boolean, toggle: () -> Unit) {
    if (count == 0) return
    Text(stringResource(MR.strings.wifi_transfer_missing, count))
    TextButton(onClick = toggle) {
        Text(
            stringResource(
                if (expanded) MR.strings.wifi_transfer_hide_missing else MR.strings.wifi_transfer_show_missing,
            ),
        )
    }
}

@Composable
private fun TransferMenuButton(label: String, action: () -> Unit) {
    OutlinedButton(onClick = action, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
private fun TransferSummary(offer: TransferOffer) {
    val size = Formatter.formatFileSize(LocalContext.current, offer.knownBytes)
    Text(
        stringResource(MR.strings.wifi_transfer_summary, offer.items.size, size),
        style = MaterialTheme.typography.titleMedium,
    )
    if (offer.hasUnknownSize) Text(stringResource(MR.strings.wifi_transfer_unknown_size))
}

@Composable
private fun SelectPeer(
    peers: List<String>,
    peerName: String?,
    select: (String?) -> Unit,
    address: String,
    changeAddress: (String) -> Unit,
    code: String,
    changeCode: (String) -> Unit,
    enabled: Boolean,
) {
    Text(stringResource(MR.strings.wifi_transfer_peer), style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        peers.forEach { name ->
            FilterChip(
                enabled = enabled,
                selected = peerName == name,
                onClick = { select(if (peerName == name) null else name) },
                label = { Text(name) },
            )
        }
    }
    if (peerName == null || peerName !in peers) {
        OutlinedTextField(
            value = address,
            onValueChange = {
                select(null)
                changeAddress(it.take(32))
            },
            enabled = enabled,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(MR.strings.wifi_transfer_address)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        )
    }
    OutlinedTextField(
        value = code,
        onValueChange = { changeCode(it.take(28)) },
        enabled = enabled,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(MR.strings.wifi_transfer_code)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
    )
}

@Composable
private fun ReceiveStatus(
    state: WifiTransferState,
    folderLabel: String?,
    folderError: Boolean,
    chooseFolder: () -> Unit,
    accept: () -> Unit,
    decline: () -> Unit,
    retry: () -> Unit,
    close: () -> Unit,
) {
    if (state.phase == TransferPhase.CONNECTING) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (state.phase == TransferPhase.LISTENING) {
        Text(stringResource(MR.strings.wifi_transfer_waiting))
        state.code?.let { Text(it, style = MaterialTheme.typography.titleLarge, fontFamily = FontFamily.Monospace) }
        state.address?.let { Text(stringResource(MR.strings.wifi_transfer_manual_address, it)) }
    }
    state.incoming?.let { offer ->
        TransferSummary(offer)
        if (state.phase == TransferPhase.REVIEW) {
            val needsFolder = offer.items.any { it.edition == TransferEdition.FILE }
            val names =
                offer.works.map { it.title } +
                    offer.items.filter { it.edition == TransferEdition.FILE }.map { it.files.single().name }
            names.take(12).forEach { Text(it) }
            if (names.size > 12) Text(stringResource(MR.strings.wifi_transfer_more, names.size - 12))
            if (needsFolder) {
                folderLabel?.let { Text(stringResource(MR.strings.wifi_transfer_folder_name, it)) }
                TextButton(onClick = chooseFolder) { Text(stringResource(MR.strings.wifi_transfer_folder)) }
                if (folderError) {
                    Text(
                        stringResource(MR.strings.wifi_transfer_folder_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !needsFolder || folderLabel != null, onClick = accept) {
                    Text(stringResource(MR.strings.wifi_transfer_accept))
                }
                TextButton(onClick = decline) { Text(stringResource(MR.strings.wifi_transfer_decline)) }
            }
        }
        TransferProgress(state, offer)
        if (state.phase == TransferPhase.COMPLETE) {
            Text(stringResource(MR.strings.wifi_transfer_received))
            if (state.kept > 0) Text(stringResource(MR.strings.wifi_transfer_kept, state.kept))
        }
    }
    state.issue?.let { TransferError(it) }
    if (state.phase == TransferPhase.ERROR) {
        TextButton(onClick = retry) { Text(stringResource(MR.strings.action_retry)) }
    }
    TextButton(onClick = close) {
        Text(
            stringResource(
                if (state.phase ==
                    TransferPhase.COMPLETE
                ) {
                    MR.strings.action_close
                } else {
                    MR.strings.action_cancel
                },
            ),
        )
    }
}

@Composable
private fun TransferProgress(state: WifiTransferState, offer: TransferOffer) {
    if (state.phase == TransferPhase.CONNECTING) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else if (state.phase == TransferPhase.TRANSFERRING || state.completed > 0) {
        if (offer.knownBytes > 0 && !offer.hasUnknownSize) {
            LinearProgressIndicator(
                progress = { (state.bytes.toDouble() / offer.knownBytes).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (state.phase == TransferPhase.TRANSFERRING) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Text(stringResource(MR.strings.wifi_transfer_progress, state.completed, offer.items.size))
    }
}

@Composable
private fun TransferError(issue: TransferIssue) {
    val message = when (issue) {
        TransferIssue.NO_FILES -> MR.strings.wifi_transfer_no_files
        TransferIssue.WIFI -> MR.strings.wifi_transfer_wifi_required
        TransferIssue.ADDRESS -> MR.strings.wifi_transfer_address_failed
        TransferIssue.CODE -> MR.strings.wifi_transfer_code_failed
        TransferIssue.DECLINED -> MR.strings.wifi_transfer_declined
        TransferIssue.INTERRUPTED -> MR.strings.wifi_transfer_interrupted
        TransferIssue.FAILED -> MR.strings.wifi_transfer_failed
    }
    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
}

private fun folderName(uri: Uri): String =
    runCatching { DocumentsContract.getTreeDocumentId(uri).substringAfterLast('/').substringAfterLast(':') }
        .getOrNull()?.ifBlank { uri.toString() } ?: uri.toString()
