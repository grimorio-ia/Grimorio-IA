package eu.kanade.tachiyomi.ui.transfer

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.download.QueuedWorkHeader
import eu.kanade.tachiyomi.data.transfer.TransferEdition
import eu.kanade.tachiyomi.data.transfer.TransferOffer
import eu.kanade.tachiyomi.data.transfer.decodeTransferThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

internal fun LazyListScope.wifiTransferQueue(
    offer: TransferOffer,
    state: WifiTransferState,
    expandedKey: String?,
    onToggle: (String?) -> Unit,
) {
    val groups = offer.items.withIndex()
        .filter { state.phase != TransferPhase.REVIEW || it.value.edition != TransferEdition.FILE }
        .groupBy { it.value.manga }
    val current = state.completed.takeIf { state.phase == TransferPhase.TRANSFERRING }
        ?.let(offer.items::getOrNull)
    val pendingSize = current?.files?.takeIf { it.all { file -> file.bytes != null } }
        ?.sumOf { it.bytes ?: 0L }
    val activeChapter = if (pendingSize != null && pendingSize > 0) {
        val preceding = offer.items.take(state.completed).sumOf { item -> item.files.sumOf { it.bytes ?: 0L } }
        ((state.bytes - preceding).toDouble() / pendingSize).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }
    groups.forEach { (mangaIndex, transfers) ->
        val work = mangaIndex?.let(offer.works::get)
        val key = "${offer.id}:${mangaIndex ?: "files"}"
        val expanded = expandedKey == key
        item(key = key) {
            val graph = LocalContext.current.appGraph
            val outgoingCover = if (state.direction == TransferDirection.RECEIVE) {
                null
            } else {
                mangaIndex?.let { state.outgoing?.covers?.getOrNull(it) }
            }
            val localCover by produceState<Manga?>(null, work, state.phase == TransferPhase.COMPLETE) {
                if (work != null && outgoingCover == null) {
                    value = withContext(Dispatchers.IO) {
                        graph.mangaRepository.getMangaByUrlAndSourceId(work.url, work.source)
                    }
                }
            }
            val receivedCover by produceState<Bitmap?>(null, work?.coverThumbnail, outgoingCover) {
                if (outgoingCover == null) {
                    value = withContext(Dispatchers.IO) { work?.coverThumbnail?.let(::decodeTransferThumbnail) }
                } else {
                    value = null
                }
            }
            QueuedWorkHeader(
                title = work?.title ?: stringResource(MR.strings.wifi_transfer_files),
                cover = outgoingCover ?: receivedCover ?: localCover,
                completed = transfers.count { it.index < state.completed },
                total = transfers.size,
                expanded = expanded,
                onClick = { onToggle(if (expanded) null else key) },
                activeChapter = activeChapter.takeIf { current?.manga == mangaIndex } ?: 0f,
            )
        }
        if (expanded) {
            items(transfers, key = { "$key-${it.index}" }) { (index, transfer) ->
                val status = when {
                    index < state.completed -> MR.strings.queued_work_completed
                    index == state.completed && state.phase == TransferPhase.TRANSFERRING -> {
                        MR.strings.queued_work_active
                    }
                    state.phase == TransferPhase.PAUSED -> MR.strings.queued_work_paused
                    index == state.completed && state.issue != null -> MR.strings.queued_work_interrupted
                    else -> MR.strings.queued_work_waiting
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            transfer.chapter?.title ?: transfer.files.first().name,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (transfer.edition != TransferEdition.FILE) {
                            val label = if (transfer.edition == TransferEdition.ENHANCED) {
                                MR.strings.wifi_transfer_enhanced
                            } else {
                                MR.strings.wifi_transfer_original
                            }
                            Text(stringResource(label), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Text(stringResource(status), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
