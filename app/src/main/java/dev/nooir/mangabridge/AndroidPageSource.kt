package dev.nooir.mangabridge

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.provider.OpenableColumns
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.EncodedArchiveImage
import dev.nooir.bridge.GrayscaleConverter
import dev.nooir.bridge.GrayscalePng
import dev.nooir.bridge.ImageSharpen
import dev.nooir.bridge.NaturalPageOrder
import dev.nooir.bridge.PageRegion
import dev.nooir.bridge.PageSlicePlanner
import dev.nooir.bridge.PanelAutoFit
import dev.nooir.bridge.PanelContextPeek
import dev.nooir.bridge.PanelDetectionCore
import dev.nooir.bridge.PanelFitSlice
import dev.nooir.bridge.PanelReadableSliceRefiner
import dev.nooir.bridge.PanelSafeSlicePlanner
import dev.nooir.bridge.PanelViewportPlanner
import dev.nooir.bridge.QuantizedPage
import dev.nooir.bridge.SharpeningLevel
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import kotlin.sequences.SequenceScope

/** Android SAF image/CBZ import adapter. For direct Mihon integration, replace [inputUris]
 * with Mihon's downloaded chapter page streams; no change to the XTC writer is needed.
 */
class AndroidPageSource(
    context: Context,
    private val workspace: File,
    private val checkActive: () -> Unit,
) {
    private val resolver: ContentResolver = context.contentResolver
    private fun name(uri: Uri): String {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.lastPathSegment ?: "manga"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0) ?: "manga"
        }
        return uri.lastPathSegment ?: "manga"
    }

    fun pages(
        inputUris: List<Uri>,
        width: Int,
        height: Int,
        depth: Int,
        options: MangaConversionOptions = MangaConversionOptions(),
        fixedFramebuffer: Boolean = true,
        diagnostics: PanelDiagnosticArchive? = null,
        chapterOrdinal: Int = 1,
        qualityDownscale: Boolean = false,
        archiveImageType: ArchiveImageType = ArchiveImageType.PNG,
    ): Sequence<QuantizedPage> = renderedPages(
        inputUris,
        width,
        height,
        depth,
        options,
        fixedFramebuffer,
        diagnostics,
        chapterOrdinal,
        qualityDownscale,
        archiveImageType = archiveImageType,
    )

    private fun renderedPages(
        inputUris: List<Uri>,
        width: Int,
        height: Int,
        depth: Int,
        options: MangaConversionOptions,
        fixedFramebuffer: Boolean,
        diagnostics: PanelDiagnosticArchive? = null,
        chapterOrdinal: Int = 1,
        qualityDownscale: Boolean = false,
        previewFrames: Int? = null,
        archiveImageType: ArchiveImageType = ArchiveImageType.PNG,
    ): Sequence<QuantizedPage> = sourcePages(inputUris, previewFrames != null) { filename, index, open ->
        val pageOptions = optionsForFile(filename, options).let {
            if (index == 0 && options.keepChapterFirstPageWhole) {
                it.copy(panelMode = "OFF", splitSpreads = false, cropWhiteMargins = false, layout = "PAGED")
            } else {
                it
            }
        }
        val image = decode(open)
        try {
            for (page in render(
                image, width, height, depth, pageOptions, fixedFramebuffer, diagnostics, chapterOrdinal, index, open,
                qualityDownscale, previewFrames, archiveImageType,
            )) {
                yield(page)
            }
        } finally {
            image.recycle()
        }
    }

    internal fun preservedPages(
        inputUris: List<Uri>,
        chapter: String,
        cropWhiteMargins: Boolean,
        imageFormat: ArchiveImageType?,
        onMarginCropSkipped: () -> Unit,
    ): Sequence<ArchivePage> = sourcePages(inputUris) { _, _, open ->
        yield(
            preservedEpubPage(
                chapter,
                open,
                cropWhiteMargins,
                workspace,
                checkActive,
                imageFormat,
                onMarginCropSkipped,
            ),
        )
    }

    internal fun previewPreservedPage(
        sourceUri: Uri,
        cropWhiteMargins: Boolean,
        imageFormat: ArchiveImageType?,
        onMarginCropSkipped: () -> Unit,
    ): Bitmap = sourcePages<Bitmap>(listOf(sourceUri), firstOnly = true) { _, _, open ->
        if (cropWhiteMargins || imageFormat != null) {
            val page = preservedEpubPage(
                "",
                open,
                cropWhiteMargins,
                workspace,
                checkActive,
                imageFormat,
                onMarginCropSkipped,
            )
            yield(decode { page.imagePng.inputStream() })
        } else {
            yield(decode(open))
        }
    }.toList().single()

    private fun <T> sourcePages(
        inputUris: List<Uri>,
        firstOnly: Boolean = false,
        readPage: suspend SequenceScope<T>.(String, Int, () -> InputStream) -> Unit,
    ): Sequence<T> = sequence {
        var sourceIndex = 0
        for (uri in inputUris.sortedWith { a, b -> NaturalPageOrder.compare(name(a), name(b)) }) {
            checkActive()
            val filename = name(uri)
            val open = { resolver.openInputStream(uri) ?: error("Cannot open $uri") }
            if (!filename.endsWith(".cbz", true) && !filename.endsWith(".zip", true)) {
                readPage(filename, sourceIndex++, open)
                if (firstOnly) return@sequence
                continue
            }

            val temp = File.createTempFile("nooir-cbz-", ".zip", workspace)
            try {
                open().use { input ->
                    temp.outputStream().use { output ->
                        input.copyToChecked(output, checkActive, 2L * 1024 * 1024 * 1024)
                    }
                }
                ZipFile(temp).use { zip ->
                    val entries = zip.entries().asSequence()
                        .filter { !it.isDirectory && isEreaderPageImage(it.name) }
                        .sortedWith { a, b -> NaturalPageOrder.compare(a.name, b.name) }
                        .toList()
                    require(entries.size <= 10_000) { "Too many pages in the archive" }
                    for (entry in entries) {
                        checkActive()
                        require(entry.size in 1L..(128L * 1024 * 1024)) { "Archive image exceeds the size limit" }
                        readPage(entry.name, sourceIndex++) { zip.getInputStream(entry) }
                        if (firstOnly) return@sequence
                    }
                }
            } finally {
                temp.delete()
            }
        }
    }

    /** Preview a limited number of output frames from the first source page. */
    fun previewFirstPage(
        sourceUri: Uri,
        width: Int,
        height: Int,
        depth: Int,
        options: MangaConversionOptions = MangaConversionOptions(),
        fixedFramebuffer: Boolean = true,
        maxFrames: Int = 24,
        qualityDownscale: Boolean = false,
        archiveImageType: ArchiveImageType = ArchiveImageType.PNG,
    ): List<QuantizedPage> {
        require(maxFrames in 1..64) { "Preview frame limit must be 1..64" }
        return renderedPages(
            listOf(sourceUri),
            width,
            height,
            depth,
            options,
            fixedFramebuffer,
            qualityDownscale = qualityDownscale,
            previewFrames = maxFrames,
            archiveImageType = archiveImageType,
        ).toList()
    }

    private fun optionsForFile(filename: String, options: MangaConversionOptions): MangaConversionOptions {
        // A separate named series cover must never be mistaken for a panel grid.
        val basename = filename.substringAfterLast('/').substringBeforeLast('.').lowercase()
        return if (basename in setOf("cover", "frontcover", "folder")) {
            options.copy(
                panelMode = "OFF",
                layout = "PAGED",
                splitSpreads = false,
                cropWhiteMargins = false,
                orientation = "PORTRAIT",
                overlapPercent = 0,
            )
        } else {
            options
        }
    }

    /**
     * OCR-free and phone-only: analyze at most 600x900 pixels per page. The
     * original decoded Bitmap is retained for rendering, never sent anywhere.
     * An uncertain page uses exactly the previous page slicing behavior.
     */
    // A detected row can be sparse BEFORE sourceRegions adds overlap padding.
    // Carry this decision to rendering; retesting the padded crop may include
    // dark pixels from its illustrated neighbour and wrongly re-enable cuts.
    private data class DetectedPanel(
        val region: PageRegion,
        val preserveWhole: Boolean,
        val allowSingleEdgeZoom: Boolean = false,
    )

    private fun detectPanels(
        src: Bitmap,
        options: MangaConversionOptions,
        debug: PanelDiagnosticArchive.Page? = null,
    ): List<DetectedPanel>? {
        if (options.panelMode != "PANEL_BY_PANEL" && options.panelMode != "ROW_BY_ROW") return null
        if (src.height.toLong() > src.width.toLong() * 3L) return null
        val scale = minOf(1.0, 600.0 / src.width, 900.0 / src.height)
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val thumb = if (w == src.width && h == src.height) {
            src
        } else {
            Bitmap.createScaledBitmap(src, w, h, true)
        }
        try {
            val argb = IntArray(w * h)
            thumb.getPixels(argb, 0, w, 0, 0, w, h)
            val gray = ByteArray(argb.size) { i ->
                val color = argb[i]
                val alpha = Color.alpha(color)
                val lum = (
                    Color.red(color) * 299 + Color.green(color) * 587 +
                        Color.blue(color) * 114
                    ) / 1000
                // Transparent gutters on PNGs are white, not black.
                ((lum * alpha + 255 * (255 - alpha)) / 255).toByte()
            }
            val plan = if (options.panelMode == "ROW_BY_ROW") {
                PanelDetectionCore.detectRows(w, h, gray, debug?.trace)
            } else {
                PanelDetectionCore.detect(w, h, gray, options.rightToLeft, options.enlargeOversizedSplits, debug?.trace)
            }
            if (plan.usedFullPageFallback) {
                debug?.noteAnalysis(w, h, gray, plan, emptyList())
                return null
            }
            // Apply user-selected overlap to *detected* rows/panels too,
            // not only to later slices inside exceptionally long panels.
            // Pad after detection; the detector still sees original pixels.
            val regions = PanelDetectionCore.sourceRegions(
                plan,
                w,
                h,
                src.width,
                src.height,
                PanelDetectionCore.overlapPaddingPercent(options.overlapPercent),
            )
            // Decide on the UNPADDED thumbnail region. Source overlap
            // padding is essential for artwork safety but can pull dark
            // strokes from a neighbouring illustrated tier into a nearly
            // empty row. Measuring the padded output later defeats the
            // sparse-row guard and creates border-only zoom frames.
            //
            // Every region remains present, with its original source pixels.
            // This only controls whether an otherwise-valid elongated region
            // is further divided by the viewport slicer.
            debug?.noteAnalysis(w, h, gray, plan, regions)
            return regions.mapIndexed { index, region ->
                val sparse = options.panelMode != "OFF" &&
                    options.layout != "WEBTOON" &&
                    PanelSafeSlicePlanner.isSparse(plan.regions[index]) { x, y ->
                        (gray[y * w + x].toInt() and 255) < 220
                    }
                // A merged terminal border must stay attached all the way
                // through margin trim, Auto Fit and safe corridor slicing.
                // Otherwise a later planner could recreate a near-white page.
                // Only Panel by Panel emits this explicit one-frame decision.
                DetectedPanel(
                    region,
                    sparse ||
                        (
                            options.panelMode == "PANEL_BY_PANEL" &&
                                plan.preserveSingleFrame && plan.regions.size == 1
                            ),
                    allowSingleEdgeZoom = options.panelMode == "PANEL_BY_PANEL" &&
                        plan.allowSingleEdgeZoom && plan.regions.size == 1,
                )
            }
        } finally {
            if (thumb !== src) thumb.recycle()
        }
    }

    /**
     * Pixel scanning is bounded to one row buffer rather than decoding or
     * retaining another full bitmap. The crop is opt-in and is applied only
     * after the full-coverage panel detector has accepted a split.
     */
    private fun trimDetectedPanel(src: Bitmap, region: PageRegion): PageRegion =
        trimVerifiedWhitespace(src, region, checkActive)

    private fun decode(stream: () -> InputStream): Bitmap {
        val image = checkNotNull(MangaImageDecoding.readInfo(stream)) { "Unsupported manga image" }
        var sample = 1
        while (maxOf(image.width / sample, image.height / sample) > 8192 ||
            (image.width / sample).toLong() * (image.height / sample) > 6_000_000L
        ) {
            sample *= 2
        }
        return checkNotNull(MangaImageDecoding.decode(stream, sample)) { "Image decoding failed" }
    }

    private fun trimWhite(src: Bitmap, region: Rect): Rect {
        // Conservative trim, never removing more than 30% from a side.
        val step = maxOf(2, minOf(region.width(), region.height()) / 300)
        var l = region.right
        var t = region.bottom
        var r = region.left
        var b = region.top
        var samples = 0
        for (y in region.top until region.bottom step step) {
            for (x in region.left until region.right step step) {
                val c = src.getPixel(x, y)
                val brightness = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                if (brightness < 240) {
                    l = minOf(l, x)
                    t = minOf(t, y)
                    r = maxOf(r, x)
                    b = maxOf(b, y)
                    samples++
                }
            }
        }
        if (samples < 12) return region
        val maxX = region.width() * 30 / 100
        val maxY = region.height() * 30 / 100
        return Rect(
            maxOf(region.left, minOf(l, region.left + maxX)),
            maxOf(region.top, minOf(t, region.top + maxY)),
            minOf(region.right, maxOf(r + step, region.right - maxX)),
            minOf(region.bottom, maxOf(b + step, region.bottom - maxY)),
        ).takeIf { it.width() > 0 && it.height() > 0 } ?: region
    }

    /**
     * Make elongated panels readable only where a full-width/height, clean
     * white corridor is visible. Never cut at an arbitrary screen boundary.
     * If no corridor exists, retain the complete panel rather than clip text.
     */
    private fun inkAt(src: Bitmap, x: Int, y: Int): Boolean {
        val color = src.getPixel(x, y)
        val alpha = Color.alpha(color)
        val lum = (
            Color.red(color) * 299 + Color.green(color) * 587 +
                Color.blue(color) * 114
            ) / 1000
        // Transparent pixels are paper, but faint solid balloon strokes are ink.
        return (lum * alpha + 255 * (255 - alpha)) / 255 < 247
    }

    private fun safePanelSlices(
        src: Bitmap,
        panel: PageRegion,
        viewWidth: Int,
        viewHeight: Int,
        rightToLeft: Boolean,
        overlapPercent: Int,
    ): List<PageRegion> = PanelSafeSlicePlanner.plan(
        panel,
        viewWidth,
        viewHeight,
        rightToLeft,
        overlapPercent,
    ) { x, y -> inkAt(src, x, y) }

    /**
     * Android-only bounded second look at ONE confirmed large row. The
     * original full-resolution source stays available for rendering, and
     * the 600x900 gray ROI is released immediately after planning. This
     * is intentionally not a second call to the fallback row splitter:
     * it accepts only a new, confidently validated structural result.
     *
     * Final geometry gets an additional exact-source-coverage veto in the
     * platform-neutral refiner before any exported view is changed.
     */
    private fun recoverInnerPanelsWithinRow(
        src: Bitmap,
        region: PageRegion,
        rightToLeft: Boolean,
    ): List<PageRegion>? {
        if (region.width < 160 || region.height < 240 ||
            region.right > src.width || region.bottom > src.height
        ) {
            return null
        }
        val scale = minOf(1.0, 600.0 / region.width, 900.0 / region.height)
        val w = (region.width * scale).toInt().coerceAtLeast(1)
        val h = (region.height * scale).toInt().coerceAtLeast(1)
        if (w < 160 || h < 240) return null
        val thumb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            Canvas(thumb).drawBitmap(
                src,
                Rect(region.left, region.top, region.right, region.bottom),
                Rect(0, 0, w, h),
                Paint(Paint.FILTER_BITMAP_FLAG),
            )
            val argb = IntArray(w * h)
            thumb.getPixels(argb, 0, w, 0, 0, w, h)
            val gray = ByteArray(argb.size) { i ->
                val c = argb[i]
                val alpha = Color.alpha(c)
                val lum = (
                    Color.red(c) * 299 + Color.green(c) * 587 +
                        Color.blue(c) * 114
                    ) / 1000
                ((lum * alpha + 255 * (255 - alpha)) / 255).toByte()
            }
            val plan = PanelDetectionCore.detect(w, h, gray, rightToLeft, false)
            // Avoid recursive application of the experimental overlapping
            // thirds. Such regions are reading views, not confident panels.
            if (plan.usedFullPageFallback || plan.preserveSingleFrame ||
                plan.regions.size !in 2..6 ||
                !(
                    plan.reason.startsWith("row-first partition") ||
                        plan.reason.contains("slanted") ||
                        plan.reason.contains("framed components")
                    )
            ) {
                return null
            }
            return PanelDetectionCore.sourceRegions(
                plan,
                w,
                h,
                region.width,
                region.height,
                paddingPercent = 1,
            ).map { crop ->
                PageRegion(
                    crop.left + region.left,
                    crop.top + region.top,
                    crop.right + region.left,
                    crop.bottom + region.top,
                )
            }
        } finally {
            thumb.recycle()
        }
    }

    private fun render(
        src: Bitmap,
        width: Int,
        height: Int,
        depth: Int,
        options: MangaConversionOptions,
        fixedFramebuffer: Boolean,
        diagnostics: PanelDiagnosticArchive? = null,
        chapterOrdinal: Int = 1,
        sourceIndex: Int = 0,
        rawInput: (() -> InputStream)? = null,
        qualityDownscale: Boolean = false,
        maxFrames: Int? = null,
        archiveImageType: ArchiveImageType = ArchiveImageType.PNG,
    ): Sequence<QuantizedPage> = sequence {
        val debug = diagnostics?.beginPage(chapterOrdinal, sourceIndex, src)
        val auto = options.panelMode != "OFF" && options.orientation == "AUTO_FIT"
        val manualRotate = options.orientation == "LANDSCAPE" && width < height
        val manualViewWidth = if (manualRotate) height else width
        val manualViewHeight = if (manualRotate) width else height
        // The previous pipeline disabled margin trimming for detected panels,
        // leaving large bright borders around otherwise valid individual crops.
        // Trim only when requested, before Auto Fit chooses orientation.
        // Critical fallback guard: rejected panel detection returns null and
        // normally enters the legacy PageSlicePlanner, which can create several
        // enlarged border-only viewports. Check the *original page* before
        // either detector or legacy slicer. Only Panel by Panel uses this path:
        // OFF, Row by Row and explicit legacy WEBTOON remain untouched.
        val sourceWhole = PageRegion(0, 0, src.width, src.height)
        val sparseWhole = if (options.panelMode == "PANEL_BY_PANEL" &&
            options.layout != "WEBTOON" &&
            // Auto-detected long webtoons still need their existing scrolling
            // slices, even when a particular strip has little artwork.
            src.height.toLong() <= src.width.toLong() * 3L &&
            PanelSafeSlicePlanner.isSparse(sourceWhole) { x, y -> inkAt(src, x, y) }
        ) {
            sourceWhole
        } else {
            null
        }
        if (sparseWhole != null) debug?.noteSkipped("sparse entire original source")
        val detectedPanels = if (sparseWhole != null) {
            listOf(DetectedPanel(sparseWhole, true))
        } else {
            detectPanels(src, options, debug)
        }
        if (options.panelMode == "OFF") debug?.noteSkipped("panel detection disabled for this page")
        // A sparse source or tier must never be trimmed/re-sliced; preserving
        // the full, padded region also retains border-adjacent speech balloons.
        val panels = if (detectedPanels != null && options.cropWhiteMargins) {
            detectedPanels.map { panel ->
                if (panel.preserveWhole) {
                    panel
                } else {
                    panel.copy(region = trimDetectedPanel(src, panel.region))
                }
            }
        } else {
            detectedPanels
        }
        val plannedSlices: List<PanelFitSlice> = when {
            sparseWhole != null -> listOf(
                PanelFitSlice(
                    sparseWhole,
                    if (auto) {
                        PanelAutoFit.landscapeForMaximumFill(
                            sparseWhole,
                            minOf(width, height),
                            maxOf(width, height),
                        )
                    } else {
                        manualRotate
                    },
                ),
            )
            // Row by Row means exactly one screen per detected horizontal tier.
            // Never split a row again on its internal vertical panel gutters.
            panels != null && options.panelMode == "ROW_BY_ROW" && auto ->
                PanelAutoFit.plan(
                    panels.map { it.region },
                    minOf(width, height),
                    maxOf(width, height),
                    options.rightToLeft,
                    options.overlapPercent,
                    preserveWholePanels = true,
                )
            panels != null && options.panelMode == "ROW_BY_ROW" ->
                panels.map { PanelFitSlice(it.region, manualRotate) }
            // Strict row-only mode: if no horizontal tier can be verified,
            // do NOT pass the page to the general spread/webtoon slicer, which
            // can introduce unintended non-row cuts. Keep the original artwork.
            options.panelMode == "ROW_BY_ROW" && panels == null ->
                listOf(
                    PanelFitSlice(
                        sourceWhole,
                        if (auto) {
                            PanelAutoFit.landscapeFor(
                                sourceWhole,
                                minOf(width, height),
                                maxOf(width, height),
                            )
                        } else {
                            manualRotate
                        },
                    ),
                )
            panels != null && options.panelMode == "PANEL_BY_PANEL" && auto ->
                PanelAutoFit.plan(
                    panels.map { it.region },
                    minOf(width, height),
                    maxOf(width, height),
                    options.rightToLeft,
                    options.overlapPercent,
                    preserveWholePanels = true,
                ).flatMapIndexed { index, fit ->
                    // Keep v1.0.16's sparse-tier guard and safe corridor splits.
                    // After splitting, independently enlarge each resulting view.
                    val vw = if (fit.landscape) maxOf(width, height) else minOf(width, height)
                    val vh = if (fit.landscape) minOf(width, height) else maxOf(width, height)
                    val parts = if (panels[index].preserveWhole) {
                        listOf(fit.region)
                    } else {
                        safePanelSlices(
                            src,
                            fit.region,
                            vw,
                            vh,
                            options.rightToLeft,
                            options.overlapPercent,
                        )
                    }
                    PanelAutoFit.refitFinalSlices(parts, minOf(width, height), maxOf(width, height))
                }
            panels != null -> panels.flatMap { panel ->
                val parts = if (panel.preserveWhole) {
                    listOf(panel.region)
                } else {
                    safePanelSlices(
                        src,
                        panel.region,
                        manualViewWidth,
                        manualViewHeight,
                        options.rightToLeft,
                        options.overlapPercent,
                    )
                }
                parts.map { PanelFitSlice(it, manualRotate) }
            }
            else -> PageSlicePlanner.plan(
                src.width, src.height, manualViewWidth, manualViewHeight,
                options.layout, options.splitSpreads, options.rightToLeft,
                options.overlapPercent, if (auto) "PORTRAIT" else options.orientation,
            ).map { PanelFitSlice(it, manualRotate) }
        }
        // Experimental post-detection readability guard: combine short
        // standalone border/speech fragments instead of deleting their art,
        // then split genuinely huge *full-width* rows into two overlapping
        // source views. Never touch OFF, strict Row by Row, webtoons, covers,
        // protected sparse regions or intentionally preserved single pages.
        val slices = if (options.panelMode == "PANEL_BY_PANEL" &&
            panels != null && sparseWhole == null && options.layout != "WEBTOON" && plannedSlices.size <= 32
        ) {
            PanelReadableSliceRefiner.refine(
                plannedSlices, src.width, src.height, minOf(width, height),
                maxOf(width, height),
                inkAt = { x, y -> inkAt(src, x, y) },
                protectedRegions = panels.filter { it.preserveWhole }.map { it.region },
                autoFit = auto,
                enlargeOversizedSplits = options.enlargeOversizedSplits,
                minimumScreenFillPercent = options.minimumScreenFillPercent,
                requireZoomGain = true,
                allowSingleEdgeZoom = panels.size == 1 &&
                    panels[0].allowSingleEdgeZoom,
                recoverInnerPanels = { row ->
                    recoverInnerPanelsWithinRow(src, row, options.rightToLeft)
                },
            )
        } else if (options.panelMode == "ROW_BY_ROW" && panels != null &&
            options.enlargeOversizedSplits && options.layout != "WEBTOON"
        ) {
            PanelReadableSliceRefiner.refineRows(
                plannedSlices, src.width, src.height,
                minOf(width, height), maxOf(width, height), { x, y -> inkAt(src, x, y) }, auto,
                options.minimumScreenFillPercent, panels.filter { it.preserveWhole }.map { it.region },
            )
        } else {
            plannedSlices
        }
        // Context peek is a post-detector framing option, NOT another cutter.
        // It can duplicate a small neighboring edge only when all output slices
        // still correspond one-to-one to verified, non-sparse source panels.
        // Never apply to rows, protected fragments, covers or uncertain fallbacks.
        val framedSlices = if (options.contextPeekPercent > 0 &&
            options.panelMode == "PANEL_BY_PANEL" && panels != null &&
            panels.size >= 2 && slices.size == panels.size &&
            panels.none { it.preserveWhole } && options.layout != "WEBTOON"
        ) {
            val expanded = PanelContextPeek.expand(
                slices.map {
                    it.region
                },
                src.width,
                src.height,
                options.contextPeekPercent,
            )
            slices.mapIndexed { index, view -> view.copy(region = expanded[index]) }
        } else {
            slices
        }
        // A source-page overview precedes any multi-frame result, including panels,
        // landscape overlap, spreads and webtoon slices. Never duplicate single frames.
        // Render the overview in portrait to preserve the full composition.
        val outputSlices = if (options.showFullPageBeforeSplits && framedSlices.size > 1) {
            listOf(PanelFitSlice(PageRegion(0, 0, src.width, src.height), false)) + framedSlices
        } else {
            framedSlices
        }
        // Capture the exact source-to-output mapping *before* yielding frames.
        // ZIP failures never change the actual e-reader conversion.
        debug?.finish(src, options, framedSlices, outputSlices, rawInput)
        // Render one frame at a time, with per-panel orientation only in Auto Fit.
        for ((sliceIndex, slice) in outputSlices.take(maxFrames ?: outputSlices.size).withIndex()) {
            val isOverview = options.showFullPageBeforeSplits && framedSlices.size > 1 && sliceIndex == 0
            val initial = slice.region
            val landscape = if (isOverview) {
                false
            } else if (auto) {
                slice.landscape
            } else {
                manualRotate
            }
            val frameWidth = if (auto && !fixedFramebuffer && landscape) maxOf(width, height) else width
            val frameHeight = if (auto && !fixedFramebuffer && landscape) minOf(width, height) else height
            val needsRotation = fixedFramebuffer && landscape && frameWidth < frameHeight
            val viewWidth = if (needsRotation) frameHeight else frameWidth
            val viewHeight = if (needsRotation) frameWidth else frameHeight
            val sourceRegion = Rect(initial.left, initial.top, initial.right, initial.bottom)
            // A rejected Panel-by-Panel detection may still take the legacy
            // full-page/spread renderer. Its fast sampled trimWhite() can miss
            // a one-pixel balloon stroke or faint credit between sample lines
            // and then crop it away. Use the same fully verified, pixel-veto
            // margin trim as accepted panel regions for this opt-in mode only.
            // Preserve OFF, Row by Row and WEBTOON fast/legacy behavior.
            val r = when {
                isOverview || !options.cropWhiteMargins || panels != null -> sourceRegion
                options.panelMode == "PANEL_BY_PANEL" && options.layout != "WEBTOON" ->
                    trimDetectedPanel(src, initial).let {
                        Rect(it.left, it.top, it.right, it.bottom)
                    }
                else -> trimWhite(src, sourceRegion)
            }
            val scale = minOf(viewWidth.toFloat() / r.width(), viewHeight.toFloat() / r.height())
            val dw = (r.width() * scale).toInt().coerceIn(1, viewWidth)
            val dh = (r.height() * scale).toInt().coerceIn(1, viewHeight)
            val rendered = Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(rendered)
                canvas.drawColor(Color.WHITE)
                if (needsRotation) {
                    // Both rotations map the virtual WxH landscape page exactly
                    // into the native HxW portrait XTC/XTCH framebuffer.
                    canvas.save()
                    if (options.landscapeClockwise) {
                        canvas.translate(frameWidth.toFloat(), 0f)
                        canvas.rotate(90f)
                    } else {
                        canvas.translate(0f, frameHeight.toFloat())
                        canvas.rotate(-90f)
                    }
                }
                val l = (viewWidth - dw) / 2
                val t = (viewHeight - dh) / 2
                val resized = if (qualityDownscale && rawInput != null) {
                    resizeEpubRegion(rawInput, src, r, dw, dh, checkActive)
                } else {
                    null
                }
                try {
                    val target = Rect(l, t, l + dw, t + dh)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    if (resized == null) {
                        canvas.drawBitmap(src, r, target, paint)
                    } else {
                        canvas.drawBitmap(resized, null, target, paint)
                    }
                } finally {
                    resized?.recycle()
                }
                if (needsRotation) canvas.restore()
                val rgb = IntArray(frameWidth * frameHeight)
                rendered.getPixels(rgb, 0, frameWidth, 0, 0, frameWidth, frameHeight)
                if (options.sharpeningLevel != SharpeningLevel.OFF) {
                    ImageSharpen.apply(rgb, frameWidth, frameHeight, options.sharpeningLevel, checkActive)
                    if (options.epubColor) rendered.setPixels(rgb, 0, frameWidth, 0, 0, frameWidth, frameHeight)
                }
                val gray = ByteArray(rgb.size)
                val boost = (options.contrast.coerceIn(0, 100) / 50f).coerceIn(0.15f, 2f)
                for (i in rgb.indices) {
                    val c = rgb[i]
                    val luminance = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                    gray[i] = ((128f + (luminance - 128f) * boost).toInt().coerceIn(0, 255)).toByte()
                }
                val archiveImage = when {
                    options.archiveGrayscale && !options.epubColor && archiveImageType == ArchiveImageType.PNG ->
                        GrayscalePng.encodeGray(frameWidth, frameHeight, gray)
                    options.epubColor || options.archiveGrayscale -> {
                        if (!options.epubColor) {
                            for (i in rgb.indices) {
                                val value = gray[i].toInt() and 255
                                rgb[i] = Color.rgb(value, value, value)
                            }
                            rendered.setPixels(rgb, 0, frameWidth, 0, 0, frameWidth, frameHeight)
                        }
                        if (archiveImageType == ArchiveImageType.JPEG) rendered.setHasAlpha(false)
                        ByteArrayOutputStream().use { buffer ->
                            rendered.writeArchiveImage(archiveImageType, buffer)
                            buffer.toByteArray()
                        }
                    }
                    else -> null
                }?.let { EncodedArchiveImage(it, archiveImageType) }
                val quantized = GrayscaleConverter.quantize(
                    frameWidth,
                    frameHeight,
                    gray,
                    depth,
                    options.renderAlgorithm,
                    options.dither,
                )
                yield(if (archiveImage == null) quantized else quantized.copy(archiveImage = archiveImage))
            } finally {
                rendered.recycle()
            }
        }
    }
}
