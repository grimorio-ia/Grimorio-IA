package eu.kanade.tachiyomi.ui.converter

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.nooir.bridge.ExportFormat
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.download.ai.LocalAiScale
import eu.kanade.tachiyomi.ui.download.rememberDownloadNotificationPermission
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Folder
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class FileConverterScreen : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val converter = remember { context.appGraph.fileConverter }
        val state by converter.state.collectAsStateWithLifecycle()
        val progress = state.progress
        val editing = progress == null && !state.loading
        var backend by rememberSaveable {
            mutableStateOf(if (converter.supportsLocal) ConverterBackend.LOCAL else ConverterBackend.COMPANION)
        }
        var scale by rememberSaveable { mutableStateOf(LocalAiScale.X2) }
        var format by rememberSaveable { mutableStateOf(ExportFormat.EPUB) }
        var showAll by rememberSaveable { mutableStateOf(false) }
        var background by rememberSaveable { mutableStateOf(false) }
        val requestNotifications = rememberDownloadNotificationPermission()
        val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), converter::add)
        val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            uri?.let(converter::useFolder)
        }

        val validCount = state.inputs.count { it.type != null }
        val hasEpub = state.inputs.any { it.type == ConverterInputType.EPUB }
        val canChooseOutputFormat =
            validCount == 0 || state.inputs.any { it.type != null && it.type != ConverterInputType.EPUB }
        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(MR.strings.file_converter_title),
                    navigateUp = { navigator.pop() },
                )
            },
            bottomBar = {
                Surface(tonalElevation = 2.dp) {
                    Box(
                        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(
                            horizontal = 20.dp,
                            vertical = 10.dp,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        val modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                        if (progress != null) {
                            OutlinedButton(
                                onClick = { converter.cancel() },
                                enabled = !state.cancelling,
                                modifier = modifier,
                            ) {
                                val label = if (state.cancelling) {
                                    MR.strings.file_converter_cancelling
                                } else {
                                    MR.strings.action_cancel
                                }
                                Text(stringResource(label))
                            }
                        } else {
                            Button(
                                onClick = {
                                    converter.start(ConverterOptions(backend, scale, format), background)
                                    if (background) requestNotifications()
                                },
                                enabled = editing && validCount > 0 && state.folder != null &&
                                    (backend != ConverterBackend.LOCAL || converter.supportsLocal),
                                modifier = modifier,
                            ) {
                                Text(
                                    if (validCount >
                                        1
                                    ) {
                                        stringResource(MR.strings.file_converter_start_batch, validCount)
                                    } else {
                                        stringResource(MR.strings.file_converter_start)
                                    },
                                )
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Box(modifier = Modifier.fillMaxWidth().padding(padding), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 620.dp).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (progress != null) {
                        item {
                            ConversionProgressPanel(progress)
                            if (state.background) {
                                ConverterHint(stringResource(MR.strings.file_converter_background_active))
                            } else if (!state.cancelling) {
                                TextButton(
                                    onClick = {
                                        converter.startBackground()
                                        requestNotifications()
                                    },
                                ) {
                                    Text(stringResource(MR.strings.file_converter_continue_background))
                                }
                            }
                        }
                    }
                    if (state.backgroundError) {
                        item { ConverterHint(stringResource(MR.strings.file_converter_background_failed)) }
                    }
                    if (state.results.isNotEmpty() || state.cancelled) {
                        item {
                            ConverterHeading(
                                stringResource(
                                    when {
                                        state.cancelled -> MR.strings.file_converter_cancelled
                                        progress != null -> MR.strings.file_converter_processed
                                        else -> MR.strings.file_converter_complete
                                    },
                                ),
                            )
                        }
                        items(state.results) { result ->
                            ListItem(
                                headlineContent = { Text(result.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = {
                                    if (result.output != null) {
                                        Text(stringResource(MR.strings.file_converter_saved_as, result.output))
                                    } else {
                                        ConverterIssue(result.issue ?: ConversionIssue.FAILED)
                                    }
                                },
                            )
                        }
                    }
                    if (progress == null) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                ConverterHeading(stringResource(MR.strings.file_converter_files))
                                if (state.inputs.isEmpty()) {
                                    Text(
                                        stringResource(MR.strings.file_converter_file_types),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                OutlinedButton(enabled = editing, onClick = { files.launch(arrayOf("*/*")) }) {
                                    Text(
                                        stringResource(
                                            if (state.inputs.isEmpty()) {
                                                MR.strings.file_converter_choose_files
                                            } else {
                                                MR.strings.file_converter_add_files
                                            },
                                        ),
                                    )
                                }
                                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                        }
                        items(
                            if (showAll) state.inputs else state.inputs.take(4),
                            key = { it.uri.toString() },
                        ) { file ->
                            ListItem(
                                headlineContent = { Text(file.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = {
                                    when (file.type) {
                                        ConverterInputType.EPUB -> Text(
                                            stringResource(MR.strings.file_converter_keep_epub),
                                        )
                                        null -> ConverterIssue(ConversionIssue.UNSUPPORTED)
                                        else -> Unit
                                    }
                                },
                                trailingContent = {
                                    IconButton(enabled = editing, onClick = { converter.remove(file.uri) }) {
                                        Icon(
                                            MaterialSymbols.Rounded.Close,
                                            stringResource(MR.strings.file_converter_remove, file.name),
                                        )
                                    }
                                },
                            )
                        }
                        if (state.inputs.size > 4) {
                            item {
                                TextButton(onClick = { showAll = !showAll }) {
                                    Text(
                                        if (showAll) {
                                            stringResource(MR.strings.file_converter_show_less)
                                        } else {
                                            stringResource(MR.strings.file_converter_show_all, state.inputs.size)
                                        },
                                    )
                                }
                            }
                        }
                        item {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            ConverterOptionsPanel(
                                backend = backend,
                                onBackendChange = { backend = it },
                                scale = scale,
                                onScaleChange = { scale = it },
                                format = format,
                                onFormatChange = { format = it },
                                canChooseOutputFormat = canChooseOutputFormat,
                                hasEpub = hasEpub,
                                localAvailable = converter.supportsLocal,
                                editable = editing,
                            )
                        }
                        item {
                            HorizontalDivider(Modifier.padding(vertical = 6.dp))
                            ConverterHeading(stringResource(MR.strings.file_converter_folder))
                            ListItem(
                                headlineContent = {
                                    Text(
                                        state.folder?.name ?: stringResource(MR.strings.file_converter_folder_required),
                                    )
                                },
                                leadingContent = { Icon(MaterialSymbols.Rounded.Folder, contentDescription = null) },
                                trailingContent = {
                                    TextButton(enabled = editing, onClick = { folder.launch(state.folder?.uri) }) {
                                        Text(stringResource(MR.strings.file_converter_folder_pick))
                                    }
                                },
                            )
                            state.folderIssue?.let { ConverterIssue(it) }
                        }
                        item {
                            ListItem(
                                headlineContent = { Text(stringResource(MR.strings.file_converter_background)) },
                                supportingContent = {
                                    Text(stringResource(MR.strings.file_converter_background_hint))
                                },
                                trailingContent = { Switch(checked = background, onCheckedChange = null) },
                                modifier = Modifier.toggleable(
                                    value = background,
                                    enabled = editing,
                                    role = Role.Switch,
                                    onValueChange = { background = it },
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
private fun ConverterOptionsPanel(
    backend: ConverterBackend,
    onBackendChange: (ConverterBackend) -> Unit,
    scale: LocalAiScale,
    onScaleChange: (LocalAiScale) -> Unit,
    format: ExportFormat,
    onFormatChange: (ExportFormat) -> Unit,
    canChooseOutputFormat: Boolean,
    hasEpub: Boolean,
    localAvailable: Boolean,
    editable: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ConverterHeading(stringResource(MR.strings.file_converter_processing))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = backend == ConverterBackend.LOCAL,
                onClick = { onBackendChange(ConverterBackend.LOCAL) },
                enabled = editable && localAvailable,
                label = { Text(stringResource(MR.strings.file_converter_local)) },
            )
            FilterChip(
                selected = backend == ConverterBackend.COMPANION,
                onClick = { onBackendChange(ConverterBackend.COMPANION) },
                enabled = editable,
                label = { Text(stringResource(MR.strings.file_converter_companion)) },
            )
        }
        if (backend == ConverterBackend.LOCAL) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = scale == LocalAiScale.X2,
                    onClick = { onScaleChange(LocalAiScale.X2) },
                    enabled = editable,
                    label = { Text(stringResource(MR.strings.file_converter_local_2x)) },
                )
                FilterChip(
                    selected = scale == LocalAiScale.X4,
                    onClick = { onScaleChange(LocalAiScale.X4) },
                    enabled = editable,
                    label = { Text("4×") },
                )
            }
            if (scale == LocalAiScale.X4) ConverterHint(stringResource(MR.strings.file_converter_4x_hint))
        } else {
            val hint = if (localAvailable) {
                MR.strings.file_converter_companion_hint
            } else {
                MR.strings.file_converter_local_unavailable
            }
            ConverterHint(stringResource(hint))
        }
        if (canChooseOutputFormat) {
            ConverterHeading(stringResource(MR.strings.file_converter_new_epub))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = format == ExportFormat.EPUB,
                    onClick = { onFormatChange(ExportFormat.EPUB) },
                    enabled = editable,
                    label = { Text(stringResource(MR.strings.reader_export_format_epub3)) },
                )
                FilterChip(
                    selected = format == ExportFormat.EPUB2,
                    onClick = { onFormatChange(ExportFormat.EPUB2) },
                    enabled = editable,
                    label = { Text(stringResource(MR.strings.reader_export_format_epub2)) },
                )
            }
        }
        if (hasEpub) ConverterHint(stringResource(MR.strings.file_converter_epub_hint))
    }
}

@Composable
private fun ConversionProgressPanel(progress: ConverterProgress) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ConverterHeading(stringResource(MR.strings.file_converter_file_progress, progress.index, progress.files))
        Text(progress.file, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (progress.saving) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            ConverterHint(stringResource(MR.strings.file_converter_saving))
        } else if (progress.pages > 0) {
            LinearProgressIndicator(
                progress = { (progress.page - 1).toFloat() / progress.pages },
                modifier = Modifier.fillMaxWidth(),
            )
            ConverterHint(stringResource(MR.strings.file_converter_page_progress, progress.page, progress.pages))
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            ConverterHint(stringResource(MR.strings.file_converter_opening))
        }
    }
}

@Composable
private fun ConverterHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun ConverterHint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun ConverterIssue(issue: ConversionIssue) {
    val label = when (issue) {
        ConversionIssue.UNSUPPORTED -> MR.strings.file_converter_unsupported
        ConversionIssue.NO_IMAGES -> MR.strings.file_converter_no_images
        ConversionIssue.PROTECTED -> MR.strings.file_converter_protected
        ConversionIssue.FAILED -> MR.strings.file_converter_failed
        ConversionIssue.COMPANION -> MR.strings.reader_export_companion_unavailable
        ConversionIssue.PC_SAVE -> MR.strings.file_converter_pc_save_retry
        ConversionIssue.PC_STORAGE_FULL -> MR.strings.reader_export_companion_storage_full
        ConversionIssue.PC_CONNECTION_LOST -> MR.strings.reader_export_companion_connection_lost
        ConversionIssue.ANDROID_STORAGE_FULL -> MR.strings.reader_export_android_storage_full
        ConversionIssue.FOLDER -> MR.strings.file_converter_folder_failed
    }
    Text(stringResource(label), color = MaterialTheme.colorScheme.error)
}
