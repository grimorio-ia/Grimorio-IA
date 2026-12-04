package eu.kanade.presentation.reader

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBackend
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBox
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleLayout
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleZoomAnalyzer
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private val wholePage = BubbleBox(0f, 0f, 1f, 1f)

@Composable
internal fun BubbleZoomDialog(
    page: ReaderPage,
    analyzer: BubbleZoomAnalyzer,
    rightToLeft: Boolean,
    onDismiss: () -> Unit,
    onPreviousPage: (() -> Unit)?,
    onNextPage: (() -> Unit)?,
) {
    var backend by remember { mutableStateOf<BubbleBackend?>(null) }
    val localAvailable = remember(analyzer) { analyzer.hasLocalModel() }
    var bitmap by remember(page) { mutableStateOf<Bitmap?>(null) }
    var pageError by remember(page) { mutableStateOf(false) }
    var boxes by remember(page, backend) { mutableStateOf<List<BubbleBox>?>(null) }
    var selected by remember(page, backend) { mutableStateOf<Int?>(null) }
    var manualFrame by remember(page) { mutableStateOf<BubbleBox?>(null) }
    var analysisError by remember(page, backend) { mutableStateOf(false) }
    var attempt by remember(page, backend) { mutableIntStateOf(0) }

    DisposableEffect(analyzer) {
        onDispose(analyzer::releaseLocalModel)
    }

    LaunchedEffect(page, analyzer) {
        try {
            bitmap = analyzer.loadPage(page)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Unable to load page for Bubble Zoom" }
            pageError = true
        }
    }

    LaunchedEffect(page, bitmap, backend, rightToLeft, attempt) {
        val image = bitmap ?: return@LaunchedEffect
        val engine = backend ?: return@LaunchedEffect
        boxes = null
        analysisError = false
        selected = null
        manualFrame = null
        try {
            val detections = analyzer.analyze(page, image, engine)
            val ordered = BubbleLayout.readingOrder(detections, rightToLeft)
            boxes = ordered
            selected = 0.takeIf { ordered.isNotEmpty() }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Bubble Zoom analysis failed" }
            analysisError = true
        } catch (error: LinkageError) {
            logcat(LogPriority.WARN, error) { "Bubble Zoom GPU runtime could not load" }
            analysisError = true
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(MR.strings.reader_bubble_zoom),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                )
                TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.reader_bubble_close)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = backend == BubbleBackend.LOCAL_GPU,
                    onClick = { backend = BubbleBackend.LOCAL_GPU },
                    label = { Text(stringResource(MR.strings.reader_bubble_local_gpu)) },
                    enabled = localAvailable,
                )
                FilterChip(
                    selected = backend == BubbleBackend.COMPANION,
                    onClick = { backend = BubbleBackend.COMPANION },
                    label = { Text(stringResource(MR.strings.reader_bubble_companion)) },
                )
            }
            val image = bitmap
            val regions = boxes.orEmpty()
            val frame = manualFrame ?: selected?.let(regions::getOrNull)?.padded()
            val isAnalyzing = image != null && backend != null && boxes == null && !analysisError
            val status = when {
                pageError -> MR.strings.reader_bubble_page_error
                image == null -> MR.strings.reader_bubble_loading_page
                analysisError && backend == BubbleBackend.LOCAL_GPU -> MR.strings.reader_bubble_gpu_error
                analysisError -> MR.strings.reader_bubble_companion_error
                isAnalyzing -> MR.strings.reader_bubble_analyzing
                backend == null -> MR.strings.reader_bubble_choose
                boxes?.isEmpty() == true -> MR.strings.reader_bubble_empty
                else -> null
            }
            status?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
            if (!localAvailable && backend == null) {
                Text(
                    stringResource(MR.strings.reader_bubble_model_unavailable),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                if (image != null) {
                    BubblePage(
                        image = image,
                        frame = frame,
                        regions = regions,
                        enabled = !isAnalyzing,
                        onTap = { x, y ->
                            if (frame != null) {
                                selected = null
                                manualFrame = null
                            } else {
                                val hit = BubbleLayout.hit(regions, x, y)
                                selected = hit
                                manualFrame = if (hit == null) {
                                    BubbleBox.read(x - .25f, y - .12f, x + .25f, y + .12f)
                                } else {
                                    null
                                }
                            }
                        },
                    )
                }
                if ((image == null && !pageError) || isAnalyzing) CircularProgressIndicator()
            }
            if (analysisError) {
                TextButton(onClick = { attempt++ }) { Text(stringResource(MR.strings.reader_bubble_retry)) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val index = selected
                TextButton(
                    enabled = index != null && index > 0,
                    onClick = { selected = index?.minus(1) },
                ) { Text(stringResource(MR.strings.reader_bubble_previous)) }
                TextButton(
                    enabled = frame != null,
                    onClick = {
                        selected = null
                        manualFrame = null
                    },
                ) { Text(stringResource(MR.strings.reader_bubble_show_page)) }
                TextButton(
                    enabled = regions.isNotEmpty() && (index == null || index < regions.lastIndex),
                    onClick = {
                        selected = (index ?: -1) + 1
                        manualFrame = null
                    },
                ) { Text(stringResource(MR.strings.reader_bubble_next)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(
                    enabled = onPreviousPage != null,
                    onClick = { onPreviousPage?.invoke() },
                ) { Text(stringResource(MR.strings.reader_bubble_previous_page)) }
                TextButton(
                    enabled = onNextPage != null,
                    onClick = { onNextPage?.invoke() },
                ) { Text(stringResource(MR.strings.reader_bubble_next_page)) }
            }
        }
    }
}

@Composable
private fun BubblePage(
    image: Bitmap,
    frame: BubbleBox?,
    regions: List<BubbleBox>,
    enabled: Boolean,
    onTap: (Float, Float) -> Unit,
) {
    val bitmap = remember(image) { image.asImageBitmap() }
    val description = stringResource(MR.strings.reader_bubble_page_image)
    val marker = MaterialTheme.colorScheme.primary
    val crop = frame ?: wholePage
    Canvas(
        Modifier.fillMaxSize()
            .semantics { contentDescription = description }
            .pointerInput(image, crop, enabled, onTap) {
                if (!enabled) return@pointerInput
                detectTapGestures { point ->
                    val area = fittedArea(size.width.toFloat(), size.height.toFloat(), image, crop)
                    if (area.contains(point)) {
                        val x = crop.left + (point.x - area.left) / area.width * crop.width
                        val y = crop.top + (point.y - area.top) / area.height * crop.height
                        onTap(x, y)
                    }
                }
            },
    ) {
        val destination = fittedArea(size.width, size.height, image, crop)
        val x = floor(crop.left * image.width).toInt().coerceIn(0, image.width - 1)
        val y = floor(crop.top * image.height).toInt().coerceIn(0, image.height - 1)
        val right = ceil(crop.right * image.width).toInt().coerceIn(x + 1, image.width)
        val bottom = ceil(crop.bottom * image.height).toInt().coerceIn(y + 1, image.height)
        drawImage(
            image = bitmap,
            srcOffset = IntOffset(x, y),
            srcSize = IntSize(right - x, bottom - y),
            dstOffset = IntOffset(destination.left.roundToInt(), destination.top.roundToInt()),
            dstSize = IntSize(destination.width.roundToInt(), destination.height.roundToInt()),
        )
        if (frame == null) {
            for (region in regions) {
                drawRect(
                    color = marker,
                    topLeft = Offset(
                        destination.left + region.left * destination.width,
                        destination.top + region.top * destination.height,
                    ),
                    size = Size(region.width * destination.width, region.height * destination.height),
                    style = Stroke(1.dp.toPx()),
                )
            }
        }
    }
}

private fun fittedArea(width: Float, height: Float, image: Bitmap, crop: BubbleBox): Rect {
    val sourceWidth = image.width * crop.width
    val sourceHeight = image.height * crop.height
    val scale = minOf(width / sourceWidth, height / sourceHeight)
    val fitWidth = sourceWidth * scale
    val fitHeight = sourceHeight * scale
    return Rect(
        (width - fitWidth) / 2,
        (height - fitHeight) / 2,
        (width + fitWidth) / 2,
        (height + fitHeight) / 2,
    )
}
