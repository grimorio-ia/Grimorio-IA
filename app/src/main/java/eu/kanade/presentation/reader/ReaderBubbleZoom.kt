package eu.kanade.presentation.reader

import android.graphics.Bitmap
import android.graphics.RectF
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBackend
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBox
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleContourStatus
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleCutout
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleLayout
import eu.kanade.tachiyomi.ui.reader.bubble.BubblePreparationWindow
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleZoomAnalyzer
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleZoomState
import eu.kanade.tachiyomi.ui.reader.bubble.PreparedBubbleChapter
import eu.kanade.tachiyomi.ui.reader.bubble.PreparedBubbleContour
import eu.kanade.tachiyomi.ui.reader.bubble.makeBubbleCutout
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.KeyboardArrowLeft
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import okio.BufferedSource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.math.roundToInt

private data class BubbleZoomPage(val bitmap: Bitmap, val fingerprint: String, val bubbles: List<BubbleBox>)

@Composable
internal fun ReaderBubbleZoom(
    state: BubbleZoomState,
    analyzer: BubbleZoomAnalyzer,
    rightToLeft: Boolean,
    moving: Boolean,
    zoomLevel: ReaderPreferences.BubbleZoomLevel,
    contourAi: Boolean,
    preparation: ReaderPreferences.BubblePreparation,
    prepared: PreparedBubbleChapter?,
    observationView: View,
    transform: (ReaderPage) -> ((BufferedSource) -> BufferedSource)?,
    bounds: (ReaderPage, BubbleBox) -> RectF?,
) {
    val page = state.page ?: return
    val backend = state.backend ?: return
    val pageStatus by page.statusFlow.collectAsState()
    val chapter = page.chapter
    val planner = remember(chapter, backend, preparation) { BubblePreparationWindow() }
    var queue by remember(planner) { mutableStateOf<List<Int>>(emptyList()) }
    val currentTransform by rememberUpdatedState(transform)
    var analysis by remember(page, backend, rightToLeft, prepared) { mutableStateOf<BubbleZoomPage?>(null) }
    var error by remember(page, backend) { mutableStateOf(false) }
    LaunchedEffect(page, backend, rightToLeft, pageStatus, moving, prepared) {
        if (pageStatus is Page.State.Error) {
            error = true
            state.setResult(page, backend, 0)
        }
        if (pageStatus != Page.State.Ready || moving || analysis != null) return@LaunchedEffect
        error = false
        try {
            val loaded = analyzer.loadPage(page, transform(page))
            var published = false
            try {
                val regions =
                    prepared?.regions(page.index, loaded.fingerprint) ?: analyzer.analyze(page, loaded, backend)
                val ordered = BubbleLayout.readingOrder(regions, rightToLeft)
                analysis = BubbleZoomPage(loaded.bitmap, loaded.fingerprint, ordered)
                published = true
                state.setResult(page, backend, ordered.size)
            } finally {
                if (!published) loaded.bitmap.recycle()
            }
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

    LaunchedEffect(analysis, prepared, planner) {
        if (analysis != null && prepared == null && preparation != ReaderPreferences.BubblePreparation.ON_DEMAND) {
            val total = chapter.pages?.size ?: 0
            planner.next(page.index, total, preparation.pages)?.let { queue = it }
        }
    }
    LaunchedEffect(queue, prepared, backend, planner) {
        if (prepared != null) return@LaunchedEffect
        for (index in queue) {
            val next = chapter.pages?.getOrNull(index) ?: continue
            try {
                val loaded = analyzer.loadPage(next, currentTransform(next))
                try {
                    analyzer.analyze(next, loaded, backend)
                } finally {
                    loaded.bitmap.recycle()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Could not prepare a following Bubble Zoom page" }
                if (backend == BubbleBackend.COMPANION) break
            } catch (error: LinkageError) {
                logcat(LogPriority.WARN, error) { "Unable to initialize Bubble Zoom runtime" }
                break
            }
        }
    }

    val current = analysis
    val index = state.index
    val region = current?.bubbles?.getOrNull(index)
    val savedContours = current?.let { prepared?.contours(page.index, it.fingerprint) }
    var generated by remember(current, backend) {
        mutableStateOf<Map<BubbleBox, PreparedBubbleContour?>>(emptyMap())
    }
    var contourUnavailable by remember(current, backend, contourAi) { mutableStateOf(false) }
    LaunchedEffect(current, backend, contourAi, savedContours, moving) {
        if (current == null || !contourAi || savedContours != null || moving) return@LaunchedEffect
        suspend fun prepare(index: Int) {
            val box = current.bubbles.getOrNull(index) ?: return
            if (box !in generated) {
                generated = generated + (box to analyzer.prepareContour(current.bitmap, box, backend))
            }
        }
        try {
            contourUnavailable = false
            snapshotFlow { state.index }.collect { active ->
                prepare(active)
                if (active == state.index) prepare(active + 1)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            contourUnavailable = true
            logcat(LogPriority.WARN, error) { "Could not refine a Bubble Zoom contour" }
        } catch (error: LinkageError) {
            contourUnavailable = true
            logcat(LogPriority.WARN, error) { "Unable to initialize the contour model" }
        }
    }
    val contour = if (contourAi && region != null) {
        if (savedContours != null) savedContours.firstOrNull { it.text == region } else generated[region]
    } else {
        null
    }
    var cutout by remember(current, region, contourAi) { mutableStateOf<BubbleCutout?>(null) }
    LaunchedEffect(current, region, contour, contourAi) {
        if (current != null && region != null) {
            cutout = withContext(Dispatchers.Default) { makeBubbleCutout(current.bitmap, region, contour) }
        }
    }
    val contourStatus = when {
        !contourAi || region == null -> null
        cutout?.refinedByAi == true -> BubbleContourStatus.APPLIED
        savedContours != null || region in generated -> {
            if (contour != null && cutout == null) BubbleContourStatus.PREPARING else BubbleContourStatus.STANDARD
        }
        contourUnavailable -> BubbleContourStatus.UNAVAILABLE
        else -> BubbleContourStatus.PREPARING
    }
    LaunchedEffect(page, backend, index, contourStatus) {
        state.reportContour(page, backend, index, contourStatus)
    }

    if (moving) return
    val frame = cutout
    if (frame != null) {
        val image = remember(frame) { frame.bitmap.asImageBitmap() }
        val currentBounds by rememberUpdatedState(bounds)
        var projected by remember(page, frame) { mutableStateOf(bounds(page, frame.bounds)) }
        DisposableEffect(observationView, page, frame) {
            val observer = observationView.viewTreeObserver
            val listener = ViewTreeObserver.OnPreDrawListener {
                projected = currentBounds(page, frame.bounds)
                true
            }
            observer.addOnPreDrawListener(listener)
            onDispose {
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            val pageBounds = projected ?: return@Canvas
            val inset = 16.dp.toPx()
            if (size.width <= inset * 2 || size.height <= inset * 2) return@Canvas
            val preferredWidth = (pageBounds.width() * zoomLevel.magnification)
                .coerceIn(size.width * zoomLevel.minWidthFraction, size.width * zoomLevel.maxWidthFraction)
            val scale = minOf(
                preferredWidth / image.width,
                size.height * zoomLevel.maxHeightFraction / image.height,
                (size.width - inset * 2) / image.width,
                (size.height - inset * 2) / image.height,
            )
            val width = (image.width * scale).roundToInt().coerceAtLeast(1)
            val height = (image.height * scale).roundToInt().coerceAtLeast(1)
            val x = pageBounds.centerX() - width / 2f
            val y = pageBounds.centerY() - height / 2f
            if (x + width > 0 && y + height > 0 && x < size.width && y < size.height) {
                drawImage(
                    image,
                    dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
                    dstSize = IntSize(width, height),
                )
            }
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

@Composable
internal fun BubbleZoomTutorial(onDismiss: () -> Unit) {
    Box(Modifier.fillMaxSize().navigationBarsPadding().padding(12.dp)) {
        Row(
            Modifier.align(Alignment.Center).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            listOf(
                MaterialSymbols.Rounded.KeyboardArrowLeft to MR.strings.reader_bubble_hint_prev,
                MaterialSymbols.Rounded.KeyboardArrowRight to MR.strings.reader_bubble_hint_next,
            ).forEach { (arrow, label) ->
                Surface(
                    modifier = Modifier.weight(1f, fill = false),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                ) {
                    Column(Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(arrow, contentDescription = null)
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
        Surface(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 34.dp),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(stringResource(MR.strings.reader_bubble_hint_menu), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_ok)) }
            }
        }
    }
}
