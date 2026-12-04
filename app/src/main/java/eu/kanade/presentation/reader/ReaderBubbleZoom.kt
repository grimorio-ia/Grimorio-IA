package eu.kanade.presentation.reader

import android.graphics.Bitmap
import android.graphics.PointF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBackend
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBox
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleCutout
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleLayout
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleZoomAnalyzer
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleZoomState
import eu.kanade.tachiyomi.ui.reader.bubble.makeBubbleCutout
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.BufferedSource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

private data class BubbleZoomPage(val bitmap: Bitmap, val bubbles: List<BubbleBox>)

@Composable
internal fun ReaderBubbleZoom(
    state: BubbleZoomState,
    analyzer: BubbleZoomAnalyzer,
    rightToLeft: Boolean,
    moving: Boolean,
    zoomLevel: ReaderPreferences.BubbleZoomLevel,
    transform: (ReaderPage) -> ((BufferedSource) -> BufferedSource)?,
    anchor: (ReaderPage, BubbleBox) -> PointF?,
) {
    val page = state.page ?: return
    val backend = state.backend ?: return
    val pageStatus by page.statusFlow.collectAsState()
    var analysis by remember(page, backend, rightToLeft) { mutableStateOf<BubbleZoomPage?>(null) }
    var error by remember(page, backend) { mutableStateOf(false) }
    LaunchedEffect(page, backend, rightToLeft, pageStatus, moving) {
        if (pageStatus is Page.State.Error) {
            error = true
            state.setResult(page, backend, 0)
        }
        if (pageStatus != Page.State.Ready || moving || analysis != null) return@LaunchedEffect
        error = false
        try {
            val pageTransform = transform(page)
            val bitmap = analyzer.loadPage(page, pageTransform)
            val regions = analyzer.analyze(page, bitmap, backend, cacheResult = pageTransform == null)
            val ordered = BubbleLayout.readingOrder(regions, rightToLeft)
            analysis = BubbleZoomPage(bitmap, ordered)
            state.setResult(page, backend, ordered.size)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            logcat(LogPriority.WARN, exception) { "Bubble Zoom analysis failed" }
            error = true
            state.setResult(page, backend, 0)
        } catch (exception: LinkageError) {
            logcat(LogPriority.WARN, exception) { "Bubble Zoom GPU runtime could not load" }
            error = true
            state.setResult(page, backend, 0)
        }
    }

    val current = analysis
    val region = current?.bubbles?.getOrNull(state.index)
    var cutout by remember(current, region) { mutableStateOf<BubbleCutout?>(null) }
    LaunchedEffect(current, region) {
        if (current != null && region != null) {
            cutout = withContext(Dispatchers.Default) { makeBubbleCutout(current.bitmap, region) }
        }
    }

    if (moving) return
    val frame = cutout
    if (frame != null) {
        val image = remember(frame) { frame.bitmap.asImageBitmap() }
        Canvas(Modifier.fillMaxSize()) {
            val inset = 16.dp.toPx()
            if (size.width <= inset * 2 || size.height <= inset * 2) return@Canvas
            val preferredWidth = (frame.bounds.width * size.width * zoomLevel.magnification)
                .coerceIn(size.width * zoomLevel.minWidthFraction, size.width * zoomLevel.maxWidthFraction)
            val scale = minOf(
                preferredWidth / image.width,
                size.height * zoomLevel.maxHeightFraction / image.height,
                (size.width - inset * 2) / image.width,
                (size.height - inset * 2) / image.height,
            )
            val width = (image.width * scale).roundToInt().coerceAtLeast(1)
            val height = (image.height * scale).roundToInt().coerceAtLeast(1)
            val preferred = anchor(page, frame.bounds)
            val x = ((preferred?.x ?: frame.bounds.centerX * size.width) - width / 2f)
                .coerceIn(inset, (size.width - inset - width).coerceAtLeast(inset))
            val y = ((preferred?.y ?: frame.bounds.centerY * size.height) - height / 2f)
                .coerceIn(inset, (size.height - inset - height).coerceAtLeast(inset))
            drawImage(image, dstOffset = IntOffset(x.roundToInt(), y.roundToInt()), dstSize = IntSize(width, height))
        }
    } else {
        val status = when {
            pageStatus is Page.State.Error -> MR.strings.reader_bubble_page_error
            error && backend == BubbleBackend.LOCAL_GPU -> MR.strings.reader_bubble_gpu_error
            error -> MR.strings.reader_bubble_companion_error
            pageStatus != Page.State.Ready -> MR.strings.reader_bubble_loading_page
            current == null -> MR.strings.reader_bubble_analyzing
            else -> null
        }
        if (status != null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Surface(
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 36.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        stringResource(status),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
