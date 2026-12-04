package dev.nooir.bridge

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Conservative, OCR-free panel geometry. Runs on a bounded grayscale thumbnail
 * produced by the Android adapter, NOT on full-resolution manga images.
 *
 * This first phase recognizes clear, full-span white gutters. Complex borderless
 * pages, touching panels, uncertain staggered grids and splash pages fall back
 * to the original intact page. Never crop speculative rectangles.
 *
 * Original algorithm; no source copied from Kumiko/Pannello or ML models.
 */
data class PanelPlan(
    val regions: List<PageRegion>,
    val usedFullPageFallback: Boolean,
    val reason: String,
    // One successfully absorbed terminal ruled strip yields a full source
    // rectangle. The renderer must not then run an independent corridor
    // slicer over it and recreate the same unwanted extra reading screen.
    val preserveSingleFrame: Boolean = false,
    // Only a FULL source page created by absorbing one near-empty edge
    // strip may try a fresh, bounded full-panel readability pass.
    // True single-panel/splash/text protections remain unchanged.
    val allowSingleEdgeZoom: Boolean = false,
)

/** Optional, bounded diagnostic event. No image data or titles are carried here. */
data class PanelDebugEvent(
    val stage: String,
    val region: PageRegion,
    val decision: String,
    val detail: String,
)

object PanelDetectionCore {
    private const val MAX_THUMB_PIXELS = 1_048_576
    private const val MAX_PANELS = 32
    private const val WHITE = 247
    private const val INK = 220

    /**
     * False-panel rescue for the actual One Piece source-72 failure.
     * The detector separated a 35px-tall top of a speech bubble from the
     * 258px-high remainder of the SAME 196px-wide column. Final AUTO_FIT
     * enlarged that isolated top into an apparently large landscape frame,
     * so a 5mm/10mm *displayed* size guard could never catch the bug.
     *
     * Coalesce only directly successive, EXACTLY aligned column pieces.
     * The smaller piece must be <=6% of source height, <=25% of column
     * width and <=25% of combined column height. A strong horizontal ink
     * rule at the shared edge vetoes merging a framed miniature panel.
     * Source coordinates are unioned, never cropped or discarded. This
     * runs on accepted Panel-by-Panel results, not Row-by-Row.
     */
    internal fun coalesceShallowSameColumnFragment(
        width: Int,
        height: Int,
        gray: ByteArray,
        panels: List<PageRegion>,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion> {
        if (width < 160 || height < 320 || gray.size != width * height ||
            panels.size < 2
        ) {
            return panels
        }
        val result = panels.toMutableList()

        fun strongHorizontalFrame(left: Int, right: Int, y: Int): Boolean {
            if (y <= 2 || y >= height - 2) return true
            val regionWidth = right - left
            val stepX = maxOf(1, regionWidth / 128)
            for (yy in y - 2..y + 2) {
                var dark = 0
                var total = 0
                for (x in left until right step stepX) {
                    total++
                    if ((gray[yy * width + x].toInt() and 255) < 130) {
                        dark++
                    }
                }
                // A genuinely separate framed miniature usually has a
                // continuous horizontal border at the split, not a few
                // interrupted edges of a shared dialogue balloon.
                if (total > 0 && dark * 100 >= total * 70) return true
            }
            return false
        }
        var i = 0
        while (i + 1 < result.size) {
            val a = result[i]
            val b = result[i + 1]
            if (a.left != b.left || a.right != b.right ||
                a.width <= 0 || b.height <= 0 || a.height <= 0 ||
                a.bottom != b.top || a.width.toLong() * 100 > width.toLong() * 60
            ) {
                i++
                continue
            }
            val small = minOf(a.height, b.height)
            val combined = a.height + b.height
            if (small.toLong() * 100 > height.toLong() * 6 ||
                small.toLong() * 100 > a.width.toLong() * 25 ||
                small.toLong() * 4 > combined ||
                strongHorizontalFrame(a.left, a.right, a.bottom)
            ) {
                i++
                continue
            }
            val whole = PageRegion(a.left, a.top, a.right, b.bottom)
            // Never reorder other panels: replace only the successive
            // mistaken fragments with one complete reading view.
            result[i] = whole
            result.removeAt(i + 1)
            trace?.invoke(
                PanelDebugEvent(
                    "bubble-fragment",
                    whole,
                    "absorb",
                    "shallow same-column speech/art fragment attached to its panel",
                ),
            )
            // A second shallow text strip in the same column may also need
            // absorbing, but do not scan or change unrelated panels.
            if (i > 0) i--
        }
        return result
    }

    /**
     * Restore a nearly-empty scan-header/scan-footer to the illustrated
     * tier touching it. A full-width 35-47px gray watermark/header is not
     * a readable manga panel; Auto Fit would magnify it into a whole page.
     *
     * Only the first or last <=8% of a page can qualify. Both very dark
     * (<180) and faint (<220) ink ratios must be low, so a genuine narrow
     * title, framed micro-panel or speaker strip remains independent.
     * A strong horizontal border at the dividing line also vetoes merging.
     *
     * Union with EVERY directly adjoining panel whose union spans the
     * complete source width, respecting their existing RTL/LTR positions.
     * This duplicates the pale strip inside adjacent panels but NEVER
     * discards artwork/text. No edit to Row By Row/WEBTOON/OFF detector.
     */
    internal fun coalesceSparsePageEdgeStrip(
        width: Int,
        height: Int,
        gray: ByteArray,
        panels: List<PageRegion>,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion> {
        if (width < 160 || height < 320 || gray.size != width * height ||
            panels.size < 2
        ) {
            return panels
        }
        val result = panels.toMutableList()
        fun qualifies(strip: PageRegion, top: Boolean): Boolean {
            if (strip.left != 0 || strip.right != width ||
                strip.height <= 0 || strip.height.toLong() * 100 > height.toLong() * 8
            ) {
                return false
            }
            if (top && strip.top != 0) return false
            if (!top && strip.bottom != height) return false
            var dark = 0
            var faint = 0
            val area = width.toLong() * strip.height
            for (y in strip.top until strip.bottom) {
                for (x in 0 until width) {
                    val v = gray[y * width + x].toInt() and 255
                    if (v < 180) dark++
                    if (v < 220) faint++
                    // Early rejection of substantial illustration/text. Both
                    // conditions are required; a faint page-frame watermark
                    // can qualify but illustrated title art cannot.
                    if (dark.toLong() * 100 >= area * 3 ||
                        faint.toLong() * 100 >= area * 55 / 10
                    ) {
                        return false
                    }
                }
            }
            val boundary = if (top) strip.bottom else strip.top
            val from = maxOf(0, boundary - 2)
            val to = minOf(height - 1, boundary + 2)
            for (y in from..to) {
                var ruleInk = 0
                for (x in 0 until width) {
                    if ((gray[y * width + x].toInt() and 255) < 130) ruleInk++
                }
                if (ruleInk * 100 >= width * 70) return false
            }
            return true
        }
        fun touchesAndCovers(neighbors: List<PageRegion>): Boolean {
            if (neighbors.isEmpty() ||
                neighbors.none { it.height.toLong() * 100 >= height.toLong() * 12 }
            ) {
                return false
            }
            val ordered = neighbors.sortedBy { it.left }
            var cursor = 0
            for (r in ordered) {
                if (r.left > cursor) return false
                cursor = maxOf(cursor, r.right)
                if (cursor >= width) break
            }
            return cursor >= width
        }
        // Header and footer are checked separately, but an already removed
        // strip cannot be merged twice. Order of surviving panels is stable.
        for (top in listOf(true, false)) {
            val idx = result.indexOfFirst { r ->
                r.left == 0 && r.right == width &&
                    (if (top) r.top == 0 else r.bottom == height) &&
                    r.height.toLong() * 100 <= height.toLong() * 8
            }
            if (idx < 0) continue
            val strip = result[idx]
            if (!qualifies(strip, top)) continue
            val boundary = if (top) strip.bottom else strip.top
            val neighbors = result.indices.filter { i ->
                i != idx &&
                    (
                        if (top) {
                            result[i].top == boundary
                        } else {
                            result[i].bottom == boundary
                        }
                        )
            }
            if (!touchesAndCovers(neighbors.map { result[it] })) continue
            for (i in neighbors) {
                val r = result[i]
                result[i] = if (top) {
                    r.copy(top = 0)
                } else {
                    r.copy(bottom = height)
                }
            }
            result.removeAt(idx)
            trace?.invoke(
                PanelDebugEvent(
                    "sparse-page-edge",
                    strip,
                    "absorb",
                    "low-ink scan edge joined into adjoining panel(s); all pixels retained",
                ),
            )
        }
        return result
    }

    /**
     * Conservative post-pass for a shallow strip accidentally separated from
     * the SAME two illustrated columns above and below it. In some comic pages,
     * the upper halves of two dialogue balloons look like four tiny panels.
     * Only consolidate when BOTH surrounding tiers already independently
     * validated exactly two columns with aligned boundaries, the central tier
     * was fragmented into >=3 vertical pieces, and one nearly empty vertical
     * seam survives the ENTIRE merged span.
     *
     * This does not generalize across unequal/staggered columns or across a
     * crossing balloon: if a safe full-height seam is absent, leave the
     * existing panels untouched. All coordinates remain fully covered.
     * Row-by-Row never calls this function.
     */
    internal fun consolidateShallowDialogueStrip(
        width: Int,
        height: Int,
        gray: ByteArray,
        rows: List<PageRegion>,
        panels: List<PageRegion>,
        rightToLeft: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion> {
        if (rows.size < 3 || panels.size < 8 || gray.size != width * height) return panels
        val result = panels.toMutableList()
        fun slices(row: PageRegion): List<PageRegion> =
            result.filter { it.top == row.top && it.bottom == row.bottom }
        fun coversWidth(parts: List<PageRegion>): Boolean {
            if (parts.isEmpty()) return false
            val ordered = parts.sortedBy { it.left }
            return ordered.first().left == 0 && ordered.last().right == width &&
                ordered.zipWithNext().all { (a, b) -> a.right == b.left }
        }
        for (i in 1 until rows.lastIndex) {
            val above = rows[i - 1]
            val strip = rows[i]
            val below = rows[i + 1]
            if (above.bottom != strip.top || strip.bottom != below.top ||
                strip.height > maxOf(48, height * 6 / 100) ||
                above.height > maxOf(80, height / 10) ||
                below.height < strip.height * 2
            ) {
                continue
            }

            val top = slices(above)
            val center = slices(strip)
            val bottom = slices(below)
            if (top.size != 2 || center.size !in 3..6 || bottom.size != 2 ||
                !coversWidth(top) || !coversWidth(center) || !coversWidth(bottom)
            ) {
                continue
            }

            val topSeam = top.minByOrNull { it.left }!!.right
            val bottomSeam = bottom.minByOrNull { it.left }!!.right
            if (kotlin.math.abs(topSeam - bottomSeam) > maxOf(8, width / 25)) continue

            // Search only within a few pixels of the TWO independently
            // verified column seams. Reject a dark/interrupted corridor,
            // including a real speech bubble drawn across the boundary.
            val radius = maxOf(2, width / 180)
            val firstX = (minOf(topSeam, bottomSeam) - radius).coerceAtLeast(1)
            val lastX = (maxOf(topSeam, bottomSeam) + radius).coerceAtMost(width - 2)
            val combinedTop = above.top
            val combinedBottom = below.bottom
            val span = combinedBottom - combinedTop
            var safestX = -1
            var lowestInk = Int.MAX_VALUE
            for (x in firstX..lastX) {
                var ink = 0
                var pale = 0
                var continuousDark = 0
                var longestDark = 0
                for (y in combinedTop until combinedBottom) {
                    val value = gray[y * width + x].toInt() and 255
                    if (value < INK) ink++
                    if (value >= 240) pale++
                    continuousDark = if (value < 180) continuousDark + 1 else 0
                    longestDark = maxOf(longestDark, continuousDark)
                }
                if (ink * 100 > span * 8 || pale * 100 < span * 80 ||
                    longestDark >= maxOf(4, span / 40)
                ) {
                    continue
                }
                if (ink < lowestInk ||
                    (
                        ink == lowestInk &&
                            kotlin.math.abs(x * 2 - topSeam - bottomSeam) <
                            kotlin.math.abs(safestX * 2 - topSeam - bottomSeam)
                        )
                ) {
                    lowestInk = ink
                    safestX = x
                }
            }
            if (safestX < 0) continue

            val start = result.indexOfFirst {
                it.top == above.top && it.bottom == above.bottom
            }
            val count = top.size + center.size + bottom.size
            if (start < 0 || start + count > result.size) continue
            val expected = listOf(above, strip, below)
            val actual = result.subList(start, start + count)
            if (actual.map { p ->
                    expected.indexOfFirst {
                        it.top == p.top && it.bottom == p.bottom
                    }
                }.let { positions ->
                    positions.any { it < 0 } ||
                        positions != positions.sorted()
                }
            ) {
                continue
            }

            val left = PageRegion(0, combinedTop, safestX, combinedBottom)
            val right = PageRegion(safestX, combinedTop, width, combinedBottom)
            result.subList(start, start + count).clear()
            result.addAll(
                start,
                if (rightToLeft) {
                    listOf(right, left)
                } else {
                    listOf(left, right)
                },
            )
            trace?.invoke(
                PanelDebugEvent(
                    "tier",
                    PageRegion(0, combinedTop, width, combinedBottom),
                    "coalesce",
                    "shallow dialogue strip joined into two aligned story columns",
                ),
            )
        }
        return result
    }

    /**
     * OCR-free fail-safe for a source image with repeated short text-like
     * horizontal bands. Clean paragraph spacing can otherwise look like
     * comic gutters and a row-first + column retry multiplies one prose
     * page into dozens of tiny zoomed fragments.
     *
     * This is intentionally VERY narrow: at least 18 separate narrow ink
     * bands in the central page and at most two tall illustrated bands.
     * Keeping the whole image cannot discard pixels, and the preserve flag
     * also disables the downstream legacy corridor slicer.
     *
     * Never apply this to Row by Row mode or to ordinary comics where large
     * illustrated blocks occupy several vertical rows.
     */
    private fun looksLikeTextDominantPage(width: Int, height: Int, gray: ByteArray): Boolean {
        if (height < 420 || width < 260) return false
        val left = width * 8 / 100
        val right = width * 92 / 100
        val top = height * 9 / 100
        val bottom = height * 94 / 100
        val span = right - left
        if (span < 40) return false
        val shortMin = maxOf(2, height * 3 / 900)
        val shortMax = maxOf(12, height * 22 / 900)
        var runStart = -1
        var narrowBands = 0
        var tallBands = 0
        for (y in top..bottom) {
            // A row with >3.5% black-ish ink in the central 84% width.
            // Integer threshold avoids floating-point work on the X4
            // conversion pipeline; no bitmap/array allocation per row.
            var ink = 0
            if (y < bottom) {
                val base = y * width
                for (x in left until right) {
                    if ((gray[base + x].toInt() and 255) < 160) ink++
                }
            }
            val occupied = y < bottom && ink * 1000 > span * 35
            if (occupied) {
                if (runStart < 0) runStart = y
            } else if (runStart >= 0) {
                val length = y - runStart
                if (length in shortMin..shortMax) {
                    narrowBands++
                } else if (length > shortMax) {
                    tallBands++
                }
                // No need to inspect the remaining pixels once it can no
                // longer be a text-dominant/low-illustration page.
                if (tallBands > 2) return false
                runStart = -1
            }
        }
        return narrowBands >= 18 && tallBands <= 2
    }

    /**
     * EXPERIMENTAL: only used after *all* conventional panel, gray/dark and
     * slanted-rail detection has failed for a wholly unsplit Panel-by-Panel
     * portrait page. We deliberately produce overlapping READING VIEWS, not
     * claimed source-panel boundaries. This prevents the X4 reader having to
     * shrink an otherwise unreadably dense manga page into a single screen.
     *
     * Three source-coordinate windows cover 0-40%, 30-70%, 60-100% of the
     * height. The 10% overlap is independent of the user's normal crop
     * padding. The complete source is preserved; duplicated areas are
     * intentional. A strict clean full-height column may split a WINDOW into
     * two RTL/LTR panels; otherwise the entire overlapping window is kept.
     *
     * A bounded (<=~100k sampled pixels) thumbnail gate protects plain
     * covers, text, uniformly dark splash pages and almost-empty pages.
     * This is an imperfect heuristic, not semantic panel recognition, so
     * this prototype must remain draft/QA-only until actual exports pass.
     */
    internal fun recoverOverlappingRowViews(
        width: Int,
        height: Int,
        gray: ByteArray,
        rightToLeft: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion>? {
        if (width !in 160..1024 || height !in 320..1024 ||
            width.toLong() * height > MAX_THUMB_PIXELS ||
            gray.size != width * height ||
            height.toLong() * 10 < width.toLong() * 11 ||
            height.toLong() * 10 > width.toLong() * 25
        ) {
            return null
        }

        val windows = listOf(
            PageRegion(0, 0, width, height * 40 / 100),
            PageRegion(0, height * 30 / 100, width, height * 70 / 100),
            PageRegion(0, height * 60 / 100, width, height),
        )
        if (windows.any { it.height < 90 }) return null

        // All three sections must look like illustrated comic material,
        // rather than an isolated cover title, one picture above blank
        // paper, or near-monochrome splash. Edge texture is OCR-free.
        for (row in windows) {
            var ink = 0
            var pale = 0
            var edge = 0
            var samples = 0
            for (y in row.top until row.bottom step 3) {
                val offset = y * width
                for (x in 0 until width - 3 step 3) {
                    val v = gray[offset + x].toInt() and 255
                    val next = gray[offset + x + 3].toInt() and 255
                    if (v < 180) ink++
                    if (v >= 220) pale++
                    if (kotlin.math.abs(v - next) >= 55) edge++
                    samples++
                }
            }
            if (samples == 0 ||
                ink.toLong() * 100 < samples.toLong() * 14 ||
                ink.toLong() * 100 > samples.toLong() * 72 ||
                pale.toLong() * 100 < samples.toLong() * 20 ||
                edge.toLong() * 100 < samples.toLong() * 8
            ) {
                trace?.invoke(
                    PanelDebugEvent(
                        "overlap-rescue",
                        row,
                        "reject",
                        "low contrast, low illustration or splash-like section",
                    ),
                )
                return null
            }
        }

        val detector = Detector(width, height, gray, trace)
        val views = mutableListOf<PageRegion>()
        for (row in windows) {
            // Use ONLY a strong clean full-height vertical gutter. Recursive
            // panel splitting in overlapping windows can multiply speech
            // fragments and is deliberately not attempted in v1.
            val column = detector.fallbackCleanColumn(row)
            if (column != null) {
                val left = row.copy(right = column)
                val right = row.copy(left = column)
                views.addAll(
                    if (rightToLeft) {
                        listOf(right, left)
                    } else {
                        listOf(left, right)
                    },
                )
                trace?.invoke(
                    PanelDebugEvent(
                        "overlap-rescue",
                        row,
                        "column",
                        "two validated columns inside protected overlapping row",
                    ),
                )
            } else {
                views.add(row)
                trace?.invoke(
                    PanelDebugEvent(
                        "overlap-rescue",
                        row,
                        "keep",
                        "overlapping row retained; no safe inner panel boundary",
                    ),
                )
            }
        }
        return views
    }

    /**
     * Independent, conservative frame-confidence recovery for a FULLY
     * unsplit illustrated page. Adapted as a Kotlin design experiment from
     * the general ideas in Panels+ (KristanLaimon, MIT): background-relative
     * binary ink, 8-neighbour connected components, approximately straight
     * box-edge support, page coverage and enclosed shared-balloon vetoes.
     * No third-party implementation was copied. All allocation is temporary,
     * at HALF thumbnail resolution, and runs on Android export, never X4.
     *
     * No speculative crop is accepted unless at least THREE substantial
     * components have sufficient evidence of panel framing and collectively
     * cover >=90% of the source's contrast ink. Dark/angled recovery and the
     * three-overlap-row rescue remain independent, ordered later/earlier.
     */
    internal fun recoverFrameEvidenceViews(
        width: Int,
        height: Int,
        gray: ByteArray,
        rightToLeft: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion>? {
        if (width !in 160..1024 || height !in 240..1024 ||
            height.toLong() > width.toLong() * 3L ||
            width.toLong() * height > MAX_THUMB_PIXELS ||
            gray.size != width * height
        ) {
            return null
        }

        val w = width / 2
        val h = height / 2
        val size = w * h
        if (w < 80 || h < 120) return null
        val thumbnail = IntArray(size)
        val histogram = IntArray(256)
        var ringSamples = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sourceX = x * 2
                val sourceY = y * 2
                val idx = sourceY * width + sourceX
                val value = (
                    (gray[idx].toInt() and 255) +
                        (gray[idx + 1].toInt() and 255) +
                        (gray[idx + width].toInt() and 255) +
                        (gray[idx + width + 1].toInt() and 255) + 2
                    ) / 4
                thumbnail[y * w + x] = value
                if (x < 8 || y < 8 || x >= w - 8 || y >= h - 8) {
                    histogram[value]++
                    ringSamples++
                }
            }
        }
        var cumulative = 0
        var background = 255
        for (value in 0..255) {
            cumulative += histogram[value]
            if (cumulative * 2 >= ringSamples) {
                background = value
                break
            }
        }

        val ink = ByteArray(size)
        var totalInk = 0
        for (pos in 0 until size) {
            if (kotlin.math.abs(thumbnail[pos] - background) > 40) {
                ink[pos] = 1
                totalInk++
            }
        }
        if (totalInk < size * 18 / 100 || totalInk > size * 82 / 100) {
            return null
        }

        data class FrameCandidate(val box: PageRegion, val sides: Int)
        val candidates = mutableListOf<FrameCandidate>()
        val seen = ByteArray(size)
        val queue = IntArray(size)

        // Best support of a straight, possibly slanted frame boundary
        // through measured row/column ink extrema. This is not a
        // line-pixel-intensity shortcut: it checks a complete component side.
        fun straightSupport(profile: IntArray, limit: Int): Int {
            val valid = IntArray(profile.size)
            var n = 0
            for (index in profile.indices) {
                if (profile[index] in 0 until limit) valid[n++] = index
            }
            if (n < 12) return 0
            val leftFractions = intArrayOf(0, 12, 25, 38, 50)
            val rightFractions = intArrayOf(50, 62, 75, 88, 100)
            var best = 0
            for (fractionA in leftFractions) {
                for (fractionB in rightFractions) {
                    val a = valid[(n - 1) * fractionA / 100]
                    val b = valid[(n - 1) * fractionB / 100]
                    if (b <= a) continue
                    val slope = (profile[b] - profile[a]).toDouble() / (b - a)
                    if (kotlin.math.abs(slope) > 0.35) continue
                    var matches = 0
                    for (i in 0 until n) {
                        val k = valid[i]
                        val projected = profile[a] + (k - a) * slope
                        if (kotlin.math.abs(profile[k] - projected) <= 2.5) matches++
                    }
                    best = maxOf(best, matches * 100 / n)
                    if (best >= 94) return best
                }
            }
            return best
        }

        for (seed in ink.indices) {
            if (ink[seed].toInt() == 0 || seen[seed].toInt() != 0) continue
            var head = 0
            var tail = 1
            queue[0] = seed
            seen[seed] = 1
            var minX = seed % w
            var maxX = minX
            var minY = seed / w
            var maxY = minY
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % w
                val y = pixel / w
                minX = minOf(minX, x)
                maxX = maxOf(maxX, x)
                minY = minOf(minY, y)
                maxY = maxOf(maxY, y)
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w || (dx == 0 && dy == 0)) continue
                        val neighbour = ny * w + nx
                        if (ink[neighbour].toInt() != 0 && seen[neighbour].toInt() == 0) {
                            seen[neighbour] = 1
                            queue[tail++] = neighbour
                        }
                    }
                }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val boxArea = bw * bh
            if (bw * 100 < w * 24 || bh * 100 < h * 16 ||
                boxArea * 1000 < size * 55 ||
                tail * 1000 < size * 12 ||
                tail * 100 < boxArea * 10 ||
                tail * 100 > boxArea * 92
            ) {
                continue
            }

            val rowLeft = IntArray(bh) { bw }
            val rowRight = IntArray(bh) { -1 }
            val colTop = IntArray(bw) { bh }
            val colBottom = IntArray(bw) { -1 }
            for (i in 0 until tail) {
                val pixel = queue[i]
                val rx = pixel % w - minX
                val ry = pixel / w - minY
                rowLeft[ry] = minOf(rowLeft[ry], rx)
                rowRight[ry] = maxOf(rowRight[ry], rx)
                colTop[rx] = minOf(colTop[rx], ry)
                colBottom[rx] = maxOf(colBottom[rx], ry)
            }
            val sides = listOf(
                straightSupport(rowLeft, bw),
                straightSupport(rowRight, bw),
                straightSupport(colTop, bh),
                straightSupport(colBottom, bh),
            ).count { it >= 74 }
            if (sides >= 2) {
                candidates.add(
                    FrameCandidate(
                        PageRegion(
                            (minX * 2 - 1).coerceAtLeast(0),
                            (minY * 2 - 1).coerceAtLeast(0),
                            ((maxX + 1) * 2 + 1).coerceAtMost(width),
                            ((maxY + 1) * 2 + 1).coerceAtMost(height),
                        ),
                        sides,
                    ),
                )
            }
            if (candidates.size > 9) return null
        }
        if (candidates.size < 3 ||
            candidates.count { it.sides >= 3 } * 100 < candidates.size * 60 ||
            candidates.sumOf { it.sides } * 2 < candidates.size * 5
        ) {
            return null
        }

        fun intersectArea(a: PageRegion, b: PageRegion): Long {
            val dx = maxOf(0, minOf(a.right, b.right) - maxOf(a.left, b.left))
            val dy = maxOf(0, minOf(a.bottom, b.bottom) - maxOf(a.top, b.top))
            return dx.toLong() * dy
        }
        for (i in candidates.indices) {
            for (j in i + 1 until candidates.size) {
                val a = candidates[i].box
                val b = candidates[j].box
                val aArea = a.width.toLong() * a.height
                val bArea = b.width.toLong() * b.height
                if (intersectArea(a, b) * 100 >
                    minOf(aArea, bArea) * 28
                ) {
                    return null
                }
            }
        }

        // Verify page-wide ink coverage, rather than accepting a collage of
        // only a few speech boxes or page-furniture decorations.
        val covered = ByteArray(size)
        for (candidate in candidates) {
            val box = candidate.box
            for (y in box.top / 2 until ((box.bottom + 1) / 2).coerceAtMost(h)) {
                for (x in box.left / 2 until ((box.right + 1) / 2).coerceAtMost(w)) {
                    covered[y * w + x] = 1
                }
            }
        }
        var coveredArea = 0
        var coveredInk = 0
        for (pos in 0 until size) {
            if (covered[pos].toInt() == 0) continue
            coveredArea++
            if (ink[pos].toInt() != 0) coveredInk++
        }
        if (coveredArea * 100 < size * 45 ||
            coveredInk * 100 < totalInk * 90
        ) {
            return null
        }

        // Shared-balloon veto: an enclosed background component that has
        // substantial exclusive pixels in two proposed panels is likely a
        // speech balloon or drawing crossing their boundary. If uncertain,
        // keep the conventional overlapping reading-row rescue instead.
        val paperSeen = ByteArray(size)
        for (seed in ink.indices) {
            if (ink[seed].toInt() != 0 || paperSeen[seed].toInt() != 0) continue
            var head = 0
            var tail = 1
            queue[0] = seed
            paperSeen[seed] = 1
            var borderTouch = false
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % w
                val y = pixel / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                    borderTouch = true
                }
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w || (dx == 0 && dy == 0)) continue
                        val neighbour = ny * w + nx
                        if (ink[neighbour].toInt() == 0 &&
                            paperSeen[neighbour].toInt() == 0
                        ) {
                            paperSeen[neighbour] = 1
                            queue[tail++] = neighbour
                        }
                    }
                }
            }
            if (borderTouch || tail * 1000 < size * 2 ||
                tail * 100 > size * 12
            ) {
                continue
            }
            val owners = IntArray(candidates.size)
            for (i in 0 until tail) {
                val pixel = queue[i]
                val x = pixel % w * 2
                val y = pixel / w * 2
                var owner = -1
                for (index in candidates.indices) {
                    val box = candidates[index].box
                    if (x in box.left until box.right &&
                        y in box.top until box.bottom
                    ) {
                        if (owner >= 0) {
                            owner = -2
                            break
                        }
                        owner = index
                    }
                }
                if (owner >= 0) owners[owner]++
            }
            if (owners.count { it * 100 >= tail * 8 } >= 2) {
                trace?.invoke(
                    PanelDebugEvent(
                        "frame-confidence",
                        PageRegion(0, 0, width, height),
                        "reject",
                        "enclosed speech/background region crosses candidate panel frames",
                    ),
                )
                return null
            }
        }

        // Every source region remains a complete bounding rectangle. Group
        // approximately co-top rows first, then preserve manga RTL or comic LTR
        // order within each row; never depend on BFS discovery order.
        val sorted = candidates.map { it.box }.sortedWith(compareBy<PageRegion> { it.top }.thenBy { it.left })
        val ordered = mutableListOf<PageRegion>()
        val remaining = sorted.toMutableList()
        while (remaining.isNotEmpty()) {
            val leader = remaining.first()
            val sameRow = remaining.filter {
                kotlin.math.abs(it.top - leader.top) <= maxOf(14, height / 12)
            }
            ordered.addAll(
                if (rightToLeft) {
                    sameRow.sortedByDescending { it.left }
                } else {
                    sameRow.sortedBy { it.left }
                },
            )
            remaining.removeAll(sameRow)
        }
        trace?.invoke(
            PanelDebugEvent(
                "frame-confidence",
                PageRegion(0, 0, width, height),
                "accept",
                "background-relative components with validated frame sides, coverage and balloon veto",
            ),
        )
        return ordered
    }

    /**
     * Preserve a carefully supported *illustrated promotional montage* rather
     * than exporting its bold headline as multiple giant-letter reading pages.
     *
     * This is deliberately OCR-free. It requires all of: a landscape image,
     * substantial ink in the upper illustrated montage, >=3 separated long
     * vertical panel rules, an unbroken pale separator in the lower quarter,
     * and a large high-contrast graphic footer. No single feature is enough.
     *
     * The safe failure mode is retaining the *entire original page*. This runs
     * only in Panel-by-Panel, leaving explicit Row-by-Row untouched.
     * Tuned against independently authored fixtures; proprietary scans are
     * intentionally absent from the repository.
     */
    internal fun isIllustratedPromotionalBanner(
        width: Int,
        height: Int,
        grayscale: ByteArray,
    ): Boolean {
        if (width < 320 || height < 250 ||
            width.toLong() * 100L < height.toLong() * 116L ||
            grayscale.size != width * height
        ) {
            return false
        }
        fun black(x: Int, y: Int) =
            (grayscale[y * width + x].toInt() and 255) < 140

        fun blackFraction(firstPercent: Int, lastPercent: Int): Double {
            var dark = 0
            var count = 0
            val y0 = height * firstPercent / 100
            val y1 = height * lastPercent / 100
            for (y in y0 until y1 step 2) {
                for (x in 0 until width step 2) {
                    count++
                    if (black(x, y)) dark++
                }
            }
            return if (count == 0) 0.0 else dark.toDouble() / count
        }
        // Guard against ordinary text pages, sparse covers and mostly empty art.
        if (blackFraction(12, 70) < 0.20 ||
            blackFraction(81, 94) < 0.29
        ) {
            return false
        }

        // Real promotional spreads keep the giant lower title physically
        // separate from the illustrated panels, not simply a speech bubble.
        var longestPaleRun = 0
        var paleRun = 0
        val stride = maxOf(1, width / 300)
        for (y in height * 69 / 100 until height * 84 / 100) {
            var dark = 0
            var samples = 0
            for (x in 0 until width step stride) {
                samples++
                if (black(x, y)) dark++
            }
            paleRun = if (samples > 0 && dark.toDouble() / samples < 0.018) {
                paleRun + 1
            } else {
                0
            }
            longestPaleRun = maxOf(longestPaleRun, paleRun)
        }
        if (longestPaleRun.toLong() * 100 < height.toLong() * 2) return false

        // Three separated, near-full-height ink rails distinguish a framed
        // character montage from a headline on a single ordinary illustration.
        val y0 = height * 12 / 100
        val y1 = height * 70 / 100
        var lastQualifiedX = -width
        var rails = 0
        for (x in width * 5 / 100 until width * 95 / 100) {
            var dark = 0
            var samples = 0
            for (y in y0 until y1 step 3) {
                samples++
                if (black(x, y)) dark++
            }
            if (samples > 0 && dark * 100 >= samples * 70) {
                if (x - lastQualifiedX > maxOf(3, width / 100)) rails++
                lastQualifiedX = x
                if (rails >= 3) return true
            }
        }
        return false
    }

    /** Testable geometry contract; production calls this only after the
     * constrained three-tier, final-row column-recovery admission above.
     * Public regressions use wholly original grayscale drawings.
     */
    internal fun recoverSingleStackedColumnForTest(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        tier: PageRegion,
        recovered: List<PageRegion>,
        maximum: Int = 3,
    ): List<PageRegion>? {
        require(
            width > 0 && height > 0 &&
                width.toLong() * height <= MAX_THUMB_PIXELS &&
                grayscale.size == width * height,
        )
        return Detector(width, height, grayscale)
            .recoverSingleStackedColumn(tier, recovered, maximum)
    }

    fun detect(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        rightToLeft: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): PanelPlan =
        detect(width, height, grayscale, rightToLeft, true, trace)

    fun detect(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        rightToLeft: Boolean,
        allowOverlapRescue: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): PanelPlan {
        require(width > 0 && height > 0 && width.toLong() * height <= MAX_THUMB_PIXELS) {
            "Panel detection needs a bounded, nonempty thumbnail"
        }
        require(grayscale.size == width * height) { "Grayscale thumbnail dimensions do not match" }
        val whole = PageRegion(0, 0, width, height)
        fun fallback(why: String): PanelPlan {
            trace?.invoke(PanelDebugEvent("page", whole, "fallback", why))
            return PanelPlan(listOf(whole), true, why)
        }
        // No OCR means we cannot prove that a low-ink region has no lettering.
        // Only trust clear rectangular gutters; uncertain pages stay intact.
        if (height.toLong() > width.toLong() * 3L) return fallback("long strip: preserve existing webtoon slicing")
        if (looksLikeTextDominantPage(width, height, grayscale)) {
            trace?.invoke(
                PanelDebugEvent(
                    "page",
                    whole,
                    "keep",
                    "repeated text-like horizontal bands; do not fragment prose into comic panels",
                ),
            )
            return PanelPlan(
                listOf(whole),
                false,
                "text-dominant source kept intact",
                preserveSingleFrame = true,
            )
        }
        if (isIllustratedPromotionalBanner(width, height, grayscale)) {
            trace?.invoke(
                PanelDebugEvent(
                    "page",
                    whole,
                    "keep",
                    "framed illustrated montage with an oversized lower title banner",
                ),
            )
            return PanelPlan(
                listOf(whole),
                false,
                "promotional montage and graphic headline kept together",
                preserveSingleFrame = true,
            )
        }
        // Wide strips can contain multiple framed panels; let the same guarded gutter detector decide.
        val detector = Detector(width, height, grayscale, trace)
        // Row detection is authoritative, including conservatively verified
        // pale-gray and dark HORIZONTAL separators. Try columns only INSIDE
        // each resulting row; if a row cannot be split safely, retain it.
        // The same recovery validators are already used by Row by Row.
        val rows = detector.partitionRows(
            whole,
            allowPaleGrayRecovery = true,
            allowDarkRecovery = true,
        )
        if (PairedStructure.artwork(width, height, grayscale, rows)) {
            val why = "single enclosed illustrated activity sheet; preserve composition"
            trace?.invoke(PanelDebugEvent("page", whole, "keep", why))
            return PanelPlan(listOf(whole), false, why, preserveSingleFrame = true)
        }
        PairedStructure.recover(width, height, grayscale, rows, rightToLeft, true)?.let {
            val why = "paired slanted tier borders and verified internal panel rails"
            trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
            return PanelPlan(it, false, why)
        }
        val output = mutableListOf<PageRegion>()
        var recoveredRows = 0
        // The existing short-footer path can also collapse two rows to one.
        // Remember that decision so the later page-count guard doesn't
        // accidentally return the legacy free-form slicer fallback.
        var absorbedShortFooter = false
        for ((index, row) in rows.withIndex()) {
            // Reserve one output slot for every remaining detected row.
            // Extra panel candidates must never force a page-wide fallback.
            val available = MAX_PANELS - output.size - (rows.size - index - 1)
            if (available < 2) {
                trace?.invoke(PanelDebugEvent("tier", row, "keep", "panel limit"))
                output.add(row)
                continue
            }
            val rowDetector = Detector(width, height, grayscale, trace)
            // Conan source 21: a shallow, almost uninked FINAL tier may be
            // merely the foot of the illustrated row above it. Do not promote
            // its vertical rule fragments into independent rotated pages.
            // When the previous tier is a full-width partition of stable
            // side-by-side columns, extend those columns through the footer.
            // This conserves EVERY source pixel; otherwise keep the tier whole.
            if (index == rows.lastIndex && index > 0 &&
                row.bottom == height && rowDetector.isShallowUnframedTier(row) &&
                rowDetector.isLowInkFooter(row)
            ) {
                val previousRow = rows[index - 1]
                val adjacent = output.indices.filter { ix ->
                    val r = output[ix]
                    r.top == previousRow.top && r.bottom == row.top
                }.sortedBy { output[it].left }
                val joinsSafely = adjacent.size in 1..3 &&
                    output[adjacent.first()].left == 0 &&
                    output[adjacent.last()].right == width &&
                    adjacent.zipWithNext().all { (a, b) ->
                        output[a].right == output[b].left
                    }
                if (joinsSafely) {
                    for (ix in adjacent) output[ix] = output[ix].copy(bottom = row.bottom)
                    absorbedShortFooter = true
                    trace?.invoke(
                        PanelDebugEvent(
                            "tier",
                            row,
                            "absorb",
                            "terminal ruled footer retained inside preceding illustrated tier",
                        ),
                    )
                } else {
                    output.add(row)
                    trace?.invoke(
                        PanelDebugEvent(
                            "tier",
                            row,
                            "keep",
                            "terminal ruled footer has no safe adjacent full-width partition",
                        ),
                    )
                }
                continue
            }
            // Sparse terminal footers should be considered for safe absorption
            // BEFORE this generic no-split rule. Otherwise a nearly blank
            // footer is preserved as its own unnecessary reading frame.
            // A whole detected horizontal tier can consist of just a page
            // frame, a few decorative rules, or sparse lettering. Recursively
            // splitting that tier turns thin strokes into standalone viewports
            // and can multiply a single border into several almost-white
            // screens. Preserve the entire tier, including all its pixels;
            // this guard belongs ONLY to Panel by Panel, not detectRows().
            if (rowDetector.isSparseRow(row)) {
                trace?.invoke(PanelDebugEvent("tier", row, "keep", "sparse thumbnail tier"))
                output.add(row)
                continue
            }
            val node = rowDetector.partition(row, 0)
            val candidates = node?.let { PanelReadingOrder.flatten(it, rightToLeft) }
            // Conan source 66: the multi-word title row generated five tiny
            // "panels". A shallow, UNFRAMED top-band with 3+ recursive pieces
            // has insufficient visual evidence to classify word groups as
            // illustrated panels. Keep the band intact; retain real art below.
            if (row.bottom.toLong() * 4 <= height.toLong() &&
                rowDetector.isShallowUnframedTier(row) &&
                candidates != null && candidates.size >= 3
            ) {
                output.add(row)
                trace?.invoke(
                    PanelDebugEvent(
                        "tier",
                        row,
                        "keep",
                        "shallow unframed headline candidate fragments",
                    ),
                )
                continue
            }
            val valid = candidates != null && candidates.size in 2..available &&
                candidates.all {
                    it.width > 0 && it.height > 0 &&
                        rowDetector.hasContent(it) && !rowDetector.isLikelyBorderFragment(it)
                } &&
                candidates.none {
                    it.width.toLong() * it.height * 100 <
                        row.width.toLong() * row.height * 2
                } &&
                // A hairline slice can pass the area threshold on a wide row.
                // Preserve that row instead of exporting isolated lettering or borders.
                candidates.none {
                    it.width.toLong() * 100 < row.width.toLong() * 8 ||
                        it.height.toLong() * 100 < row.height.toLong() * 8
                } &&
                !(
                    candidates.size > 12 && candidates.count {
                        it.width.toLong() * it.height * 100 <
                            row.width.toLong() * row.height * 5
                    } >= 4
                    ) &&
                coversRegion(candidates, row)
            if (valid) {
                trace?.invoke(
                    PanelDebugEvent(
                        "tier",
                        row,
                        "accept",
                        "validated ${candidates!!.size} panel candidates",
                    ),
                )
                output.addAll(candidates!!)
            } else {
                // Don't spend time inspecting rejected candidates when the
                // user has not explicitly enabled diagnostics.
                if (trace != null) {
                    val rejected = when {
                        candidates == null -> "recursive partition unavailable"
                        candidates.size !in 2..available -> "candidate count outside permitted range"
                        candidates.any { !rowDetector.hasContent(it) } -> "candidate has insufficient ink"
                        candidates.any {
                            rowDetector.isLikelyBorderFragment(it)
                        } -> "candidate resembles border or text stroke"
                        candidates.any {
                            it.width.toLong() * it.height * 100 <
                                row.width.toLong() * row.height * 2
                        } -> "candidate below minimum area"
                        candidates.any {
                            it.width.toLong() * 100 < row.width.toLong() * 8 ||
                                it.height.toLong() * 100 < row.height.toLong() * 8
                        } -> "candidate too narrow or short"
                        candidates.size > 12 -> "excessive small candidate fragments"
                        else -> "candidate coverage invalid"
                    }
                    trace.invoke(PanelDebugEvent("tier", row, "reject", rejected))
                }
                // The normal recursive candidate tree may over-split one small
                // region and be rejected as a whole. Only *after* that rejection,
                // retry independent vertical seams inside this exact row. A
                // failed retry leaves the existing grouped-row fallback intact.
                val recoveredColumns = rowDetector.retryRejectedRowColumns(
                    row,
                    available,
                    rightToLeft,
                )
                val recovered = recoveredColumns ?: rowDetector.recoverDarkGutter(
                    row,
                    horizontal = false,
                )?.let { axis ->
                    val left = row.copy(right = axis)
                    val right = row.copy(left = axis)
                    if (rightToLeft) listOf(right, left) else listOf(left, right)
                }
                if (recovered != null) {
                    // In a three-tier comic, the last tier may contain a
                    // tall right panel and TWO cleanly stacked left panels.
                    // If recursive segmentation was rejected, the validated
                    // column fallback normally preserves the whole left side.
                    // Retry ONLY one strict, full-column horizontal WHITE
                    // gutter; don't relax the general detector or Row by Row.
                    // No result is changed unless we can prove both children
                    // are substantial, illustrated and cover the old column.
                    val refined = if (recoveredColumns != null &&
                        rows.size == 3 && index == rows.lastIndex &&
                        recoveredRows == 0 && output.size >= 4
                    ) {
                        rowDetector.recoverSingleStackedColumn(row, recoveredColumns, available)
                    } else {
                        null
                    }
                    val accepted = refined ?: recovered
                    trace?.invoke(
                        PanelDebugEvent(
                            "tier",
                            row,
                            "recover",
                            "accepted ${accepted.size} substantial panels in reading order",
                        ),
                    )
                    if (refined != null) {
                        trace?.invoke(
                            PanelDebugEvent(
                                "nested-row",
                                row,
                                "accept",
                                "one independently validated horizontal seam in recovered column",
                            ),
                        )
                    }
                    output.addAll(accepted)
                    recoveredRows++
                } else {
                    trace?.invoke(
                        PanelDebugEvent(
                            "tier",
                            row,
                            "keep",
                            "no safe alternative column split",
                        ),
                    )
                    output.add(row)
                }
            }
        }
        // The usual shallow unframed footer absorption above is intentionally
        // strict. A somewhat TALLER terminal strip made of almost nothing but
        // a border may still escape it and become an entire near-white zoom
        // frame. Fold it back ONLY when its immediate predecessor is one
        // illustrated full-width row. Never cross a source-page boundary,
        // merge a title above the story, or duplicate the same footer across
        // independently ordered side-by-side panels.
        var absorbedRuledTail = false
        if (rows.size >= 2 && output.size >= 2) {
            val tail = output.last()
            val before = output[output.lastIndex - 1]
            val precedingRow = rows[rows.lastIndex - 1]
            if (tail == rows.last() &&
                tail.left == 0 && tail.right == width && tail.bottom == height &&
                before.left == 0 && before.right == width &&
                before.top == precedingRow.top && before.bottom == tail.top &&
                !detector.isSparseRow(before) &&
                detector.isVerySparseRuledTail(tail)
            ) {
                output[output.lastIndex - 1] = before.copy(bottom = tail.bottom)
                output.removeAt(output.lastIndex)
                absorbedRuledTail = true
                trace?.invoke(
                    PanelDebugEvent(
                        "tier",
                        tail,
                        "absorb",
                        "near-empty terminal border attached to full-width illustrated row",
                    ),
                )
            }
        }
        // Correct rare speech-bubble strips between otherwise aligned columns.
        // This is a geometrically validated Panel-by-Panel post-pass only.
        val consolidated = consolidateShallowDialogueStrip(width, height, grayscale, rows, output, rightToLeft, trace)
        if (consolidated.size != output.size) {
            output.clear()
            output.addAll(consolidated)
        }
        // Even a confidently accepted row can subdivide ONE narrow panel
        // into an isolated first speech-balloon line and the art below it.
        // Attach that unframed shallow strip before sizing or AUTO_FIT.
        val wholeBubblePanels = coalesceShallowSameColumnFragment(width, height, grayscale, output, trace)
        if (wholeBubblePanels.size != output.size) {
            output.clear()
            output.addAll(wholeBubblePanels)
        }
        // A near-white scan heading/footer must not become a giant
        // landscape view after Auto Fit. Reattach only at page edges and only
        // when its immediate illustrated neighbor(s) span the full width.
        val coalescedEdges = coalesceSparsePageEdgeStrip(width, height, grayscale, output, trace)
        val absorbedPageEdge = coalescedEdges.size != output.size
        if (absorbedPageEdge) {
            output.clear()
            output.addAll(coalescedEdges)
        }
        // The two-row case now legitimately produces ONE complete rectangle.
        // Returning a generic fallback would send it back through the legacy
        // free-form slicer and recreate the unwanted near-empty views.
        if ((absorbedRuledTail || absorbedShortFooter || absorbedPageEdge) && output.size == 1 &&
            coversEntirePage(output, width, height)
        ) {
            // QA9 regression: source 60's pale 40px header is correctly
            // absorbed, but this single-frame suppression also hid the two
            // useful *enlarged* story views. Preserve the no-extra-strip
            // decision, while authorizing ONLY edge-absorbed pages to try
            // one guarded readability pass in the final planner.
            val edgeZoom = absorbedPageEdge && !absorbedRuledTail && !absorbedShortFooter &&
                rows.size == 2 && !detector.isSparseRow(output.single())
            return PanelPlan(
                output,
                false,
                if (edgeZoom) {
                    "sparse page edge absorbed; guarded zoom allowed"
                } else {
                    "illustrated row with absorbed terminal border"
                },
                preserveSingleFrame = !edgeZoom,
                allowSingleEdgeZoom = edgeZoom,
            )
        }
        if (output.size !in 2..MAX_PANELS || !coversEntirePage(output, width, height)) {
            // Preserve all v1.0.16 row-first, subtitle, title and recovery
            // guards. Only a fully unsplit non-sparse page gets the new path.
            if (output.size == 1 && rows.size == 1 && !detector.isSparseRow(whole)) {
                val recovered = recoverSlantedPaleGutter(width, height, grayscale, rightToLeft)
                if (recovered != null) {
                    val why = "two safe overlapping rectangular views along a slanted pale gutter"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(recovered, false, why)
                }
            }
            // Dark *straight* horizontal gutters may separate independent rows.
            // Unlike black frame lines, these need strongly supported artwork
            // on both sides. Never treat a dark strip as proof by itself.
            if (output.size == 1 && rows.size == 1) {
                val axis = detector.recoverDarkGutter(whole, horizontal = true)
                if (axis != null) {
                    val why = "two illustrated rows divided by a validated dark gutter"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(
                        listOf(whole.copy(bottom = axis), whole.copy(top = axis)),
                        false,
                        why,
                    )
                }
            }
            // One Piece frame 884: rows can be bounded by two *slanted*
            // horizontal frame rails. The normal horizontal row search is
            // intentionally strict and must not invent a flat cut through
            // their artwork. Only recover if all previous detectors failed.
            if (output.size == 1 && rows.size == 1 && !detector.isSparseRow(whole)) {
                val angled = recoverSlantedHorizontalRails(width, height, grayscale)
                if (angled != null) {
                    val why = "strong slanted horizontal frame rails with overlapping protected rows"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(angled, false, why)
                }
            }
            // Dark full-width backgrounds between ink-rich comics rows
            // (e.g. One Piece source ordinals 18/123) are not necessarily
            // bordered by 22% immediate dark art on BOTH sides. Recover only
            // when a substantial, almost-solid divider with pale shoulders
            // separates two independently illustrated page regions.
            // Avoid applying these broader flank rules to Row-by-Row.
            if (output.size == 1 && rows.size == 1 && !detector.isSparseRow(whole)) {
                val framedAxis = detector.recoverDarkGutter(
                    whole,
                    horizontal = true,
                    allowStrongFramedFallback = true,
                )
                if (framedAxis != null) {
                    val why = "strong black framed horizontal divider with two illustrated regions"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(
                        listOf(whole.copy(bottom = framedAxis), whole.copy(top = framedAxis)),
                        false,
                        why,
                    )
                }
            }
            // Secondary, *paired* diagonal-rail recovery. On illustrated
            // comics a thick slanted border may have bright paper on one
            // side and artwork directly against the other. The earlier
            // symmetric white-shoulder test correctly fails those bars.
            // Require TWO similar parallel, long, near-black borders and
            // meaningful illustrations in all three story zones before
            // returning overlapping (never polygon-clipped) rectangles.
            if (output.size == 1 && rows.size == 1 && !detector.isSparseRow(whole)) {
                val paired = recoverPairedSlantedFramedRows(width, height, grayscale)
                if (paired != null) {
                    val why = "two strong parallel slanted frame rails with three illustrated story zones"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(paired, false, why)
                }
            }
            // Components can expose genuinely framed, irregularly arranged
            // panels even where a single clean straight or slanted GUTTER does
            // not exist (Panels+-inspired background-relative evidence).
            // This is strictly the *last* detector, before the deliberately
            // approximate overlapping reading-row rescue.
            if (output.size == 1 && rows.size == 1 &&
                !detector.isSparseRow(whole)
            ) {
                val frames = recoverFrameEvidenceViews(width, height, grayscale, rightToLeft, trace)
                if (frames != null) {
                    val why = "background-relative framed components with shared-balloon safety"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(frames, false, why)
                }
            }
            // All validated boundaries failed. Instead of silently
            // shrinking a dense illustrated portrait page to one X4 frame,
            // provide three protected, overlapping story views. This is a
            // reading fallback, NOT a claim that arbitrary cuts are panels.
            if (allowOverlapRescue && output.size == 1 && rows.size == 1 &&
                !detector.isSparseRow(whole)
            ) {
                val overlapViews = recoverOverlappingRowViews(width, height, grayscale, rightToLeft, trace)
                if (overlapViews != null) {
                    val why = "experimental last-resort overlapping reading rows"
                    trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
                    return PanelPlan(overlapViews, false, why)
                }
            }
            return fallback("no validated rows or panels")
        }
        // Recheck only exact, accepted source partitions. Earlier artwork and
        // diagonal-overlap returns bypass this pass; row mode is unchanged.
        val reviewed = PanelFragmentSecondLook.review(width, height, grayscale, output, rightToLeft, trace)
        val finalRegions = if (reviewed.size in 2..MAX_PANELS &&
            coversEntirePage(reviewed, width, height)
        ) {
            reviewed
        } else {
            output
        }
        val reason = (
            if (recoveredRows > 0) {
                "row-first partition with rejected-row column recovery"
            } else {
                "row-first partition with per-row panel fallback"
            }
            ) +
            if (finalRegions != output) "; conservative fragment/inner-gutter review" else ""
        trace?.invoke(PanelDebugEvent("page", whole, "accept", reason))
        return PanelPlan(finalRegions, false, reason)
    }

    /**
     * OCR-free final fallback for TWO near-parallel diagonal comic frame
     * rails. The legacy slanted-rail validator requires light paper on BOTH
     * sides; a genuine border beside artwork may have paper on only one
     * side. This deliberately DOES NOT loosen that established validator.
     *
     * A rail is only a candidate when:
     *  - >=90% of its long path has near-black ink within +/-3 pixels;
     *  - one 9-pixel shoulder is >=90% pale and the other >=30% pale;
     *  - there is a second substantial rail of the same direction/slope.
     * The paired rails must bound three independently illustrated story
     * zones, including the middle strip. An isolated action stroke or a
     * single black line therefore cannot trigger this fallback.
     *
     * The returned THREE full-width rectangles overlap enough to cover the
     * complete diagonal travel, preserving every original source pixel,
     * balloon and border. It is only called for a wholly unsplit Panel
     * source. Row-by-Row and all already-validated ordinary pages are
     * unaffected. Tested on independently authored synthetic fixtures.
     */
    internal fun recoverPairedSlantedFramedRows(
        width: Int,
        height: Int,
        gray: ByteArray,
    ): List<PageRegion>? {
        if (width !in 160..1024 || height !in 200..1024 ||
            width.toLong() * height > MAX_THUMB_PIXELS ||
            height.toLong() > width.toLong() * 3 || gray.size != width * height
        ) {
            return null
        }

        data class Rail(
            val center: Int,
            val tilt: Int,
            val halfTravel: Int,
            val score: Int,
        )
        val xStep = maxOf(3, width / 80)
        val proposals = mutableListOf<Rail>()
        for (tilt in -20..20 step 2) {
            if (kotlin.math.abs(tilt) < 6) continue
            val halfTravel = (width * kotlin.math.abs(tilt) + 199) / 200
            for (center in height * 18 / 100..height * 82 / 100 step 4) {
                if (center - halfTravel < height * 14 / 100 ||
                    center + halfTravel > height * 86 / 100
                ) {
                    continue
                }
                var dark = 0
                var paleBefore = 0
                var paleAfter = 0
                var count = 0
                for (x in 8 until width - 8 step xStep) {
                    val y = center + (x - width / 2) * tilt / 100
                    if (y - 10 <= 0 || y + 10 >= height) continue
                    var nearBlack = false
                    for (offset in -3..3) {
                        if ((gray[(y + offset) * width + x].toInt() and 255) < 115) {
                            nearBlack = true
                            break
                        }
                    }
                    if (nearBlack) dark++
                    if ((gray[(y - 9) * width + x].toInt() and 255) > 242) paleBefore++
                    if ((gray[(y + 9) * width + x].toInt() and 255) > 242) paleAfter++
                    count++
                }
                if (count < 25 || dark * 100 < count * 90 ||
                    maxOf(paleBefore, paleAfter) * 100 < count * 90 ||
                    minOf(paleBefore, paleAfter) * 100 < count * 30
                ) {
                    continue
                }
                val score = (dark * 100 / count) +
                    (maxOf(paleBefore, paleAfter) * 100 / count)
                proposals.add(Rail(center, tilt, halfTravel, score))
            }
        }
        if (proposals.size < 2) return null

        // Suppress near-identical scores from one physical drawn border:
        // they must never count as a matched *pair*. Limit combinatorial
        // work on busy manga thumbnails without allocating another bitmap.
        val rails = mutableListOf<Rail>()
        for (proposal in proposals.sortedWith(
            compareByDescending<Rail> { it.score }
                .thenByDescending { kotlin.math.abs(it.tilt) }
                .thenBy { it.center },
        )) {
            if (rails.none {
                    kotlin.math.abs(it.center - proposal.center) < maxOf(24, height / 24)
                }
            ) {
                rails.add(proposal)
            }
            if (rails.size >= 24) break
        }
        if (rails.size < 2) return null

        fun illustrated(top: Int, bottom: Int): Boolean {
            if (top < 0 || bottom > height || bottom - top < height * 8 / 100) {
                return false
            }
            val dy = maxOf(2, (bottom - top) / 80)
            val dx = maxOf(2, width / 100)
            val columnInk = BooleanArray((width + dx - 1) / dx)
            var rowsWithInk = 0
            var sampledRows = 0
            var darkInk = 0
            var lightPaper = 0
            var total = 0
            for (y in top until bottom step dy) {
                var rowInk = 0
                var col = 0
                for (x in 0 until width step dx) {
                    total++
                    val value = gray[y * width + x].toInt() and 255
                    if (value < 160) {
                        darkInk++
                        rowInk++
                        columnInk[col] = true
                    }
                    if (value >= 230) lightPaper++
                    col++
                }
                if (rowInk > 0) rowsWithInk++
                sampledRows++
            }
            // Distributed DARK linework and LIGHT paper, not simply gray
            // or black fill, are required in each actual story zone.
            return total > 0 && darkInk * 100 >= total * 10 &&
                lightPaper * 100 >= total * 15 &&
                rowsWithInk * 100 >= sampledRows * 45 &&
                columnInk.count { it } * 100 >= columnInk.size * 40
        }

        // Return the highest-scoring valid pair, not arbitrary first match.
        // Art within a thin diagonal middle strip is checked near its
        // CENTERLINES, not after discarding the complete diagonal travel:
        // an aggressive full-travel exclusion would erase a real 120px row.
        var best: List<PageRegion>? = null
        var bestScore = -1
        val middleMargin = maxOf(10, height / 40)
        val outerMargin = maxOf(25, height / 15)
        val overlapGuard = maxOf(8, height / 50)
        for (i in rails.indices) {
            for (j in i + 1 until rails.size) {
                val a = rails[i]
                val b = rails[j]
                if (a.tilt * b.tilt <= 0 ||
                    kotlin.math.abs(a.tilt - b.tilt) > 4
                ) {
                    continue
                }
                val upper = if (a.center <= b.center) a else b
                val lower = if (a.center <= b.center) b else a
                if (lower.center - upper.center < maxOf(60, height / 9)) continue
                if (!illustrated(0, upper.center - outerMargin) ||
                    !illustrated(
                        upper.center + middleMargin,
                        lower.center - middleMargin,
                    ) ||
                    !illustrated(lower.center + outerMargin, height)
                ) {
                    continue
                }

                val firstBottom = (
                    upper.center + upper.halfTravel +
                        overlapGuard
                    ).coerceAtMost(height)
                val middleTop = (
                    upper.center - upper.halfTravel -
                        overlapGuard
                    ).coerceAtLeast(0)
                val middleBottom = (
                    lower.center + lower.halfTravel +
                        overlapGuard
                    ).coerceAtMost(height)
                val lastTop = (
                    lower.center - lower.halfTravel -
                        overlapGuard
                    ).coerceAtLeast(0)
                if (firstBottom <= height / 10 ||
                    middleBottom - middleTop <= height / 10 ||
                    height - lastTop <= height / 10 ||
                    middleTop >= firstBottom || lastTop >= middleBottom
                ) {
                    continue
                }
                val score = upper.score + lower.score
                if (score > bestScore) {
                    bestScore = score
                    best = listOf(
                        PageRegion(0, 0, width, firstBottom),
                        PageRegion(0, middleTop, width, middleBottom),
                        PageRegion(0, lastTop, width, height),
                    )
                }
            }
        }
        return best
    }

    /**
     * Conservative recovery for sloped HORIZONTAL comics rows, not arbitrary
     * panel shapes. A rail must be almost continuous dark ink with bright
     * paper immediately above and below it. Multiple separated rails are
     * permitted, but every resulting interior row needs distributed art.
     *
     * A rectangular crop expands past the full diagonal travel on BOTH
     * sides of the boundary. Thus a character touching the angled frame may
     * be repeated but no original pixels disappear. Called only if the
     * regular row-first, column, pale diagonal and dark straight paths fail.
     * No OCR, image allocation, polygon masks or external library is needed.
     */
    private fun recoverSlantedHorizontalRails(
        width: Int,
        height: Int,
        gray: ByteArray,
    ): List<PageRegion>? {
        if (width !in 160..1024 || height !in 200..1024 ||
            height.toLong() > width.toLong() * 3
        ) {
            return null
        }
        data class Rail(val center: Int, val tiltPercent: Int, val score: Int) {
            val halfTravel: Int get() = (width * kotlin.math.abs(tiltPercent) + 199) / 200
        }
        val xStep = maxOf(3, width / 80)
        val candidates = mutableListOf<Rail>()
        // Bounded ~20*170*85 samples on typical X4 input thumbs.
        for (tilt in -20..20 step 2) {
            if (kotlin.math.abs(tilt) < 6) continue
            for (center in height * 18 / 100..height * 82 / 100 step 4) {
                val travel = (width * kotlin.math.abs(tilt) + 199) / 200
                if (center - travel < height * 14 / 100 ||
                    center + travel > height * 86 / 100
                ) {
                    continue
                }
                var dark = 0
                var paperBefore = 0
                var paperAfter = 0
                var samples = 0
                for (x in 8 until width - 8 step xStep) {
                    val y = center + (x - width / 2) * tilt / 100
                    if (y - 10 <= 0 || y + 10 >= height) continue
                    fun value(atY: Int): Int = gray[atY * width + x].toInt() and 255
                    if ((-3..3).any { value(y + it) < 115 }) dark++
                    if (value(y - 9) > 242) paperBefore++
                    if (value(y + 9) > 242) paperAfter++
                    samples++
                }
                if (samples < 25 ||
                    dark * 100 < samples * 90 ||
                    paperBefore * 100 < samples * 85 ||
                    paperAfter * 100 < samples * 85
                ) {
                    continue
                }
                candidates += Rail(
                    center,
                    tilt,
                    dark * 100 / samples +
                        minOf(paperBefore, paperAfter) * 100 / samples,
                )
            }
        }
        if (candidates.isEmpty()) return null
        val selected = mutableListOf<Rail>()
        val minSeparation = maxOf(35, height / 12)
        for (c in candidates.sortedWith(
            compareByDescending<Rail> { it.score }.thenBy { it.center },
        )) {
            if (selected.none { kotlin.math.abs(it.center - c.center) <= minSeparation }) {
                selected.add(c)
            }
            if (selected.size >= 5) break
        }
        selected.sortBy { it.center }
        if (selected.isEmpty()) return null

        val guard = maxOf(8, height / 50)

        // Check artwork well outside the rail/overlap envelope. Sparse
        // credits, titles with decorative rules and splash backgrounds must
        // not be promoted into independent reading panels.
        fun illustrated(innerTop: Int, innerBottom: Int): Boolean {
            if (innerBottom - innerTop < height * 10 / 100) return false
            val dy = maxOf(2, (innerBottom - innerTop) / 80)
            val dx = maxOf(2, width / 100)
            val xInk = BooleanArray((width + dx - 1) / dx)
            var rowsWithInk = 0
            var dark = 0
            var total = 0
            var rowIndex = 0
            for (y in innerTop until innerBottom step dy) {
                var rowDark = 0
                var colIndex = 0
                for (x in 0 until width step dx) {
                    total++
                    if ((gray[y * width + x].toInt() and 255) < 220) {
                        dark++
                        rowDark++
                        xInk[colIndex] = true
                    }
                    colIndex++
                }
                if (rowDark > 0) rowsWithInk++
                rowIndex++
            }
            return total > 0 && dark * 100 >= total * 10 &&
                rowsWithInk * 100 >= rowIndex * 45 &&
                xInk.count { it } * 100 >= xInk.size * 40
        }
        var innerTop = 0
        for (rail in selected) {
            val innerBottom = rail.center - rail.halfTravel - guard
            if (!illustrated(innerTop, innerBottom)) return null
            innerTop = rail.center + rail.halfTravel + guard
        }
        if (!illustrated(innerTop, height)) return null

        val result = mutableListOf<PageRegion>()
        var top = 0
        for (rail in selected) {
            val lower = (rail.center + rail.halfTravel + guard).coerceAtMost(height)
            result += PageRegion(0, top, width, lower)
            top = (rail.center - rail.halfTravel - guard).coerceAtLeast(0)
        }
        result += PageRegion(0, top, width, height)
        return if (result.size in 2..6 && result.all {
                it.width > 0 && it.height > height / 10
            } && result.zipWithNext().all { (a, b) ->
                b.top < a.bottom
            }
        ) {
            result
        } else {
            null
        }
    }

    /**
     * Limited recovery for TWO strong illustrated regions separated by a
     * *continuous and slanted* light corridor. This is deliberately NOT a
     * general polygon detector, and does not split black/gray/touching borders.
     *
     * The output rectangles overlap by the full horizontal travel of the
     * slanted gap, plus a safety margin. Their union covers the entire page;
     * no diagonal crop, alpha mask, balloon or original pixel is ever erased.
     *
     * Called ONLY after the strict row-first panel detector has returned one
     * undivided, non-sparse page. Work is bounded to a 1 MP grayscale thumb.
     */
    private fun recoverSlantedPaleGutter(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        rightToLeft: Boolean,
    ): List<PageRegion>? {
        if (width !in 160..1024 || height !in 120..1024 ||
            height.toLong() > width.toLong() * 3
        ) {
            return null
        }
        val minTravel = maxOf(14, width / 12)
        val maxTravel = width / 5
        if (minTravel > maxTravel) return null
        val margin = maxOf(6, width / 25)
        // Sample well OUTSIDE the pale corridor (not inside its white rim).
        // A 12–16 px illustrated gutter needs an adjacent edge probe that
        // reaches both actual panel borders before crediting the candidate.
        val edgeOffset = maxOf(10, width / 25)
        val centerStep = maxOf(2, width / 90)
        val travelStep = maxOf(2, width / 90)
        val yStep = maxOf(1, height / 260)
        fun brightness(x: Int, y: Int): Int = grayscale[y * width + x].toInt() and 255
        data class Candidate(val top: Int, val bottom: Int, val adjacentRows: Int)
        var best: Candidate? = null
        val requiredRows = (height + yStep - 1) / yStep
        // A scanline is eligible only if a *five-pixel-wide* band stays
        // consistently pale (even slightly off-white scan gutters), with
        // dark illustrated borders on BOTH sides.
        // Just a white line inside a dark splash page is insufficient without
        // sustained parallel edges, and a single dark speech-balloon crossing
        // vetoes the candidate completely.
        for (travel in -maxTravel..maxTravel step travelStep) {
            if (kotlin.math.abs(travel) < minTravel) continue
            for (center in width * 30 / 100..width * 70 / 100 step centerStep) {
                val top = center - travel / 2
                val bottom = top + travel
                if (minOf(top, bottom) < width / 5 ||
                    maxOf(top, bottom) > width * 4 / 5
                ) {
                    continue
                }
                var adjacent = 0
                var checked = 0
                var safe = true
                for (y in 0 until height step yStep) {
                    val x = top + (travel.toLong() * y / (height - 1)).toInt()
                    if (x - edgeOffset < margin || x + edgeOffset >= width - margin ||
                        (x - 2..x + 2).any { brightness(it, y) < 240 }
                    ) {
                        safe = false
                        break
                    }
                    val left = brightness(x - edgeOffset, y) < 215
                    val right = brightness(x + edgeOffset, y) < 215
                    if (left && right) adjacent++
                    checked++
                }
                if (!safe || checked != requiredRows ||
                    adjacent * 100 < checked * 80
                ) {
                    continue
                }
                // Distinguish a genuine pair of illustrated panels from
                // empty margins, isolated borders or sparse title lettering.
                // Test ink distribution through the middle of each side.
                var leftArtRows = 0
                var rightArtRows = 0
                for (y in 0 until height step yStep) {
                    val x = top + (travel.toLong() * y / (height - 1)).toInt()
                    var leftInk = 0
                    var rightInk = 0
                    for (col in margin until x - edgeOffset step maxOf(1, width / 90)) {
                        if (brightness(col, y) < 200) leftInk++
                    }
                    for (col in x + edgeOffset + 1 until width - margin step maxOf(1, width / 90)) {
                        if (brightness(col, y) < 200) rightInk++
                    }
                    if (leftInk >= 4) leftArtRows++
                    if (rightInk >= 4) rightArtRows++
                }
                if (leftArtRows * 100 < requiredRows * 65 ||
                    rightArtRows * 100 < requiredRows * 65
                ) {
                    continue
                }
                if (best == null || adjacent > best.adjacentRows) {
                    best = Candidate(top, bottom, adjacent)
                }
            }
        }
        val chosen = best ?: return null
        val padding = maxOf(4, width / 60)
        val leftEnd = (maxOf(chosen.top, chosen.bottom) + edgeOffset + padding)
            .coerceAtMost(width)
        val rightStart = (minOf(chosen.top, chosen.bottom) - edgeOffset - padding)
            .coerceAtLeast(0)
        // Require useful standalone views, but retain overlap to guarantee
        // every source coordinate survives the slanted boundary.
        if (leftEnd < width / 3 || rightStart > width * 2 / 3 ||
            rightStart >= leftEnd
        ) {
            return null
        }
        val left = PageRegion(0, 0, leftEnd, height)
        val right = PageRegion(rightStart, 0, width, height)
        return if (rightToLeft) listOf(right, left) else listOf(left, right)
    }

    /**
     * Independent row-by-row mode: only horizontal, full-width white gutters
     * separate rows. Vertical panel boundaries are intentionally ignored.
     * Uncertain pages remain whole rather than becoming arbitrary strips.
     */
    fun detectRows(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): PanelPlan {
        require(width > 0 && height > 0 && width.toLong() * height <= MAX_THUMB_PIXELS)
        require(grayscale.size == width * height)
        val whole = PageRegion(0, 0, width, height)
        fun fallback(reason: String): PanelPlan {
            trace?.invoke(PanelDebugEvent("page", whole, "fallback", reason))
            return PanelPlan(listOf(whole), true, reason)
        }
        val detector = Detector(width, height, grayscale, trace)
        // The row-only mode gets a *second chance* for nonwhite but very
        // pale, consistently empty horizontal bands. Panel-by-Panel keeps
        // its established row-first detector unchanged.
        val rows = detector.partitionRows(
            whole,
            allowPaleGrayRecovery = true,
            allowDarkRecovery = true,
        )
        if (PairedStructure.artwork(width, height, grayscale, rows)) {
            val why = "single enclosed illustrated activity sheet; preserve composition"
            trace?.invoke(PanelDebugEvent("page", whole, "keep", why))
            return PanelPlan(listOf(whole), false, why, preserveSingleFrame = true)
        }
        PairedStructure.recover(width, height, grayscale, rows, true, false)?.let {
            val why = "paired slanted tier borders; full-width overlapping row views"
            trace?.invoke(PanelDebugEvent("page", whole, "accept", why))
            return PanelPlan(it, false, why)
        }
        if (rows.size !in 2..MAX_PANELS) return fallback("no confident horizontal rows")
        if (rows.any { !detector.hasContent(it) }) return fallback("empty row")
        if (!coversEntirePage(rows, width, height)) return fallback("unsafe row coverage")
        trace?.invoke(
            PanelDebugEvent(
                "page",
                whole,
                "accept",
                "validated horizontal rows (including conservative pale-gray recovery)",
            ),
        )
        return PanelPlan(
            rows,
            false,
            "validated horizontal rows (including conservative pale-gray recovery)",
        )
    }

    /**
     * Convert the user's overlap setting to a bounded detector crop allowance.
     * Existing 1% minimum padding remains in place for zero overlap; an 8%
     * selected overlap gives 4% of the original source on EACH shared side.
     * Total duplicated coverage near a boundary is about 8% of page width
     * or height (subject to source limits), without altering split detection.
     */
    fun overlapPaddingPercent(overlapPercent: Int): Int =
        maxOf(1, (overlapPercent.coerceIn(0, 30) + 1) / 2).coerceAtMost(5)

    /**
     * Convert bounded-thumbnail rectangles back to source-image coordinates,
     * adding overlapping guard padding. The extra padding protects border art
     * and balloons near a gutter; it never changes the reading order.
     */
    fun sourceRegions(
        plan: PanelPlan,
        thumbWidth: Int,
        thumbHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        paddingPercent: Int = 1,
    ): List<PageRegion> {
        require(thumbWidth > 0 && thumbHeight > 0 && sourceWidth > 0 && sourceHeight > 0)
        require(paddingPercent in 0..5)
        if (plan.usedFullPageFallback) return listOf(PageRegion(0, 0, sourceWidth, sourceHeight))
        val padX = (sourceWidth.toLong() * paddingPercent / 100).toInt()
        val padY = (sourceHeight.toLong() * paddingPercent / 100).toInt()
        // Extend both sides of interior cuts to retain border-adjacent dialogue.
        val sharedX = maxOf(2, sourceWidth / 80)
        val sharedY = maxOf(2, sourceHeight / 80)
        return plan.regions.map { r ->
            require(
                r.left in 0 until r.right && r.right <= thumbWidth &&
                    r.top in 0 until r.bottom && r.bottom <= thumbHeight,
            )
            PageRegion(
                ((r.left.toLong() * sourceWidth) / thumbWidth).toInt().minus(
                    if (r.left >
                        0
                    ) {
                        maxOf(padX, sharedX)
                    } else {
                        0
                    },
                ).coerceAtLeast(0),
                ((r.top.toLong() * sourceHeight) / thumbHeight).toInt().minus(
                    if (r.top >
                        0
                    ) {
                        maxOf(padY, sharedY)
                    } else {
                        0
                    },
                ).coerceAtLeast(0),
                ((r.right.toLong() * sourceWidth + thumbWidth - 1) / thumbWidth).toInt().plus(
                    if (r.right <
                        thumbWidth
                    ) {
                        maxOf(padX, sharedX)
                    } else {
                        0
                    },
                ).coerceAtMost(sourceWidth),
                ((r.bottom.toLong() * sourceHeight + thumbHeight - 1) / thumbHeight).toInt().plus(
                    if (r.bottom <
                        thumbHeight
                    ) {
                        maxOf(padY, sharedY)
                    } else {
                        0
                    },
                ).coerceAtMost(sourceHeight),
            )
        }
    }

    private fun coversRegion(regions: List<PageRegion>, parent: PageRegion): Boolean {
        val area = regions.sumOf { it.width.toLong() * it.height }
        if (area != parent.width.toLong() * parent.height) return false
        return regions.all {
            it.left >= parent.left && it.top >= parent.top &&
                it.right <= parent.right && it.bottom <= parent.bottom
        } &&
            regions.indices.all { i ->
                (i + 1 until regions.size).all { j ->
                    val a = regions[i]
                    val b = regions[j]
                    minOf(a.right, b.right) <= maxOf(a.left, b.left) ||
                        minOf(a.bottom, b.bottom) <= maxOf(a.top, b.top)
                }
            }
    }

    private fun coversEntirePage(regions: List<PageRegion>, width: Int, height: Int): Boolean {
        // Geometry-only, no bitmap allocation; accepted regions must partition
        // the entire page without losing even white/low-contrast artwork.
        val area = regions.sumOf { it.width.toLong() * it.height }
        if (area != width.toLong() * height) return false
        return regions.all { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height } &&
            regions.indices.all { i ->
                (i + 1 until regions.size).all { j ->
                    val a = regions[i]
                    val b = regions[j]
                    minOf(a.right, b.right) <= maxOf(a.left, b.left) ||
                        minOf(a.bottom, b.bottom) <= maxOf(a.top, b.top)
                }
            }
    }

    private class Detector(
        private val width: Int,
        private val height: Int,
        private val gray: ByteArray,
        private val trace: ((PanelDebugEvent) -> Unit)? = null,
    ) {
        private var leaves = 0
        private var invalid = false

        /**
         * Row mode deliberately never divides columns. Reuse the same guarded
         * white-strip detector as panel mode, but scan each remaining row
         * independently so short/uneven horizontal gaps are not missed.
         */

        /**
         * A row with fewer than three percent dark thumbnail samples is not
         * sufficient evidence for subdividing its internal page rules.
         *
         * This NEVER removes the row: the caller preserves its complete
         * geometry as one screen (and the usual optional overview still works).
         * Content-rich rows, including genuinely narrow ink-filled panels,
         * continue through the existing detector completely unchanged.
         *
         * Uses a bounded, coarse measurement; in doubtful cases the safer
         * outcome is one intact row, not multiple invented panel frames.
         */
        fun isSparseRow(row: PageRegion): Boolean {
            val step = maxOf(1, minOf(row.width, row.height) / 160)
            var ink = 0
            var samples = 0
            for (y in row.top until row.bottom step step) {
                for (x in row.left until row.right step step) {
                    samples++
                    if ((gray[y * width + x].toInt() and 255) < INK) ink++
                }
            }
            return samples > 0 && ink.toLong() * 100 < samples.toLong() * 3
        }

        /** Only a short unframed tier can be treated as a suspect header/footer.
         * A genuine short comic strip with top/bottom frame rails remains
         * eligible for independent panel splitting. This does not delete ink.
         */
        fun isShallowUnframedTier(row: PageRegion): Boolean {
            if (row.height.toLong() * 100 > height.toLong() * 9 ||
                row.height.toLong() * 100 > row.width.toLong() * 14
            ) {
                return false
            }
            val edge = maxOf(2, minOf(8, row.height / 8))
            fun hasFrameRail(start: Int, end: Int): Boolean {
                for (y in start until end) {
                    var dark = 0
                    for (x in row.left until row.right) {
                        if ((gray[y * width + x].toInt() and 255) < INK) dark++
                    }
                    if (dark.toLong() * 100 >= row.width.toLong() * 65) return true
                }
                return false
            }
            val topRail = hasFrameRail(row.top, minOf(row.bottom, row.top + edge))
            val bottomRail = hasFrameRail(maxOf(row.top, row.bottom - edge), row.bottom)
            return !(topRail && bottomRail)
        }

        /** The footer merger requires little actual artwork as well as short
         * dimensions. An ink-heavy or framed short story panel stays separate.
         */
        fun isLowInkFooter(row: PageRegion): Boolean {
            var ink = 0
            for (y in row.top until row.bottom) {
                for (x in row.left until row.right) {
                    if ((gray[y * width + x].toInt() and 255) < INK) ink++
                }
            }
            return ink.toLong() * 100 < row.width.toLong() * row.height * 12
        }

        /**
         * Extremely faint terminal-border/tail classifier. Unlike the
         * 3%-sparse guard, it is allowed to MERGE, so fail closed:
         *  - the candidate must be short relative to both the page and width;
         *  - less than 3% of ALL thumbnail pixels may be ink;
         *  - remaining marks must include one unmistakably long straight
         *    framing stroke, or the strip must be completely blank.
         *
         * This deliberately rejects word-only title/credit strips, broad
         * speech balloons and real illustrated tiers. Every original source
         * coordinate is preserved by the caller's rectangle UNION.
         */
        fun isVerySparseRuledTail(row: PageRegion): Boolean {
            if (row.height < 8 ||
                row.height.toLong() * 100 > height.toLong() * 18 ||
                row.height.toLong() * 100 > row.width.toLong() * 32
            ) {
                return false
            }
            val columnRuns = IntArray(row.width)
            var longestHorizontal = 0
            var longestVertical = 0
            var ink = 0L
            val area = row.width.toLong() * row.height
            for (y in row.top until row.bottom) {
                var horizontalRun = 0
                for (x in row.left until row.right) {
                    if ((gray[y * width + x].toInt() and 255) < INK) {
                        ink++
                        if (ink * 100 >= area * 3) return false
                        horizontalRun++
                        longestHorizontal = maxOf(longestHorizontal, horizontalRun)
                        val column = x - row.left
                        columnRuns[column]++
                        longestVertical = maxOf(longestVertical, columnRuns[column])
                    } else {
                        horizontalRun = 0
                        columnRuns[x - row.left] = 0
                    }
                }
            }
            return ink == 0L ||
                longestHorizontal.toLong() * 100 >= row.width.toLong() * 55 ||
                longestVertical.toLong() * 100 >= row.height.toLong() * 65
        }

        /** Safe v1 inner split for experimental overlapping rows only.
         * The established clean-gutter finder already rejects strokes that
         * run across the candidate column, including speech-balloon tails.
         * Do not inherit recursive or dark/diagonal relaxations here.
         */
        fun fallbackCleanColumn(region: PageRegion): Int? {
            val axis = bestGutter(region, horizontal = false) ?: return null
            val left = region.copy(right = axis)
            val right = region.copy(left = axis)
            if (left.width.toLong() * 100 < region.width.toLong() * 25 ||
                right.width.toLong() * 100 < region.width.toLong() * 25 ||
                !hasContent(left) || !hasContent(right) ||
                isSparseRow(left) || isSparseRow(right) ||
                isLikelyBorderFragment(left) || isLikelyBorderFragment(right)
            ) {
                return null
            }
            return axis
        }

        fun hasCleanFullHeightColumn(region: PageRegion): Boolean {
            val axis = bestGutter(region, horizontal = false) ?: return false
            return hasContent(region.copy(right = axis)) &&
                hasContent(region.copy(left = axis))
        }

        /**
         * A *second chance* exclusively for rejected Panel by Panel results.
         *
         * The main recursive detector can reject an entire row if a single
         * proposed child is a tiny border/text fragment. Try vertical columns
         * without recursively splitting their interior artwork into more rows.
         * Only keep a cut when BOTH columns are substantial, contain art spread
         * through their height, and the proposed seam is near-white. Otherwise
         * return null and leave the row grouped, exactly as before.
         *
         * detectRows() never calls this function.
         */

        /**
         * Return a bounded shortlist of other nearly-white vertical gutters.
         *
         * The usual bestGutter() intentionally returns only the *widest* gap.
         * On manga with a large blank outer margin, that gap can be rejected
         * because its right-hand child has no artwork, while a shorter genuine
         * separator between two panels is never offered to the retry.
         *
         * Inspect each thumbnail column once, group adjoining pale columns,
         * and nominate the least-inked center of each group. The caller must
         * still pass every substantial-art / safe-seam check before splitting.
         * Used only by rejected Panel by Panel rows, never by detectRows().
         */
        private fun alternateCleanVerticalSeams(row: PageRegion): List<Int> {
            val margin = maxOf(8, row.width * 18 / 100)
            if (row.width <= 2 * margin + 3 || row.height < 40) return emptyList()
            data class Gap(val start: Int, val end: Int, val axis: Int)
            val gaps = mutableListOf<Gap>()
            var start = -1
            val paleAxes = mutableListOf<Pair<Int, Int>>()
            fun finish(end: Int) {
                if (start >= 0 && paleAxes.isNotEmpty()) {
                    val midpoint = (start + end - 1) / 2
                    val best = paleAxes.minWithOrNull(
                        compareBy<Pair<Int, Int>> { it.second }
                            .thenBy { kotlin.math.abs(it.first - midpoint) },
                    )!!
                    gaps += Gap(start, end, best.first)
                }
                start = -1
                paleAxes.clear()
            }
            val end = row.right - margin
            for (x in row.left + margin until end) {
                var white = 0
                var dark = 0
                for (y in row.top until row.bottom) {
                    val lightness = gray[y * width + x].toInt() and 255
                    if (lightness >= WHITE) white++
                    if (lightness < INK) dark++
                }
                // This is only a proposal: 97% white and <=2% ink
                // do not grant a split. The strict full-row guard below does.
                val plausible = white.toLong() * 100 >= row.height.toLong() * 97 &&
                    dark.toLong() * 100 <= row.height.toLong() * 2
                if (!plausible) {
                    finish(x)
                    continue
                }
                if (start < 0) start = x
                // Decide at the END of the run, once its true midpoint is
                // known. Ties should choose its center, never its first edge.
                paleAxes += x to dark
            }
            finish(end)
            // Keep the retry bounded, even on pathological checkerboards.
            // The widest proposals come first, but every one is independently
            // checked for artwork on BOTH sides and a truly safe seam.
            return gaps.sortedWith(
                compareByDescending<Gap> { it.end - it.start }
                    .thenBy { it.start },
            ).take(12).map { it.axis }
        }

        fun retryRejectedRowColumns(
            row: PageRegion,
            maximum: Int,
            rightToLeft: Boolean,
        ): List<PageRegion>? {
            if (maximum < 2 || row.width < 72 || row.height < 40) return null

            fun likelyIllustratedColumn(r: PageRegion): Boolean {
                // Keep conservative dimensions so individual letters, decorative
                // rules and narrow white edge fragments cannot become frames.
                if (r.width.toLong() * 100 < row.width.toLong() * 18 ||
                    r.width.toLong() * r.height * 100 <
                    row.width.toLong() * row.height * 8
                ) {
                    return false
                }
                if (!hasContent(r) || isLikelyBorderFragment(r)) return false

                // A one-line caption can have dark pixels on both sides of
                // several vertical word spaces; that does not make it a manga
                // panel. Require ink distributed vertically over the candidate.
                val dx = maxOf(1, r.width / 96)
                val dy = maxOf(1, r.height / 180)
                var first = r.bottom
                var last = r.top
                for (y in r.top until r.bottom step dy) {
                    var ink = 0
                    for (x in r.left until r.right step dx) {
                        if ((gray[y * width + x].toInt() and 255) < INK) ink++
                    }
                    if (ink >= 3) {
                        first = minOf(first, y)
                        last = maxOf(last, y)
                    }
                }
                return first < last && (last - first).toLong() * 100 >=
                    r.height.toLong() * 48
            }

            fun safeVerticalSeam(r: PageRegion, axis: Int): Boolean {
                if (axis <= r.left + 2 || axis >= r.right - 2) return false
                val edgeBand = maxOf(3, r.height / 16)
                // A horizontal border running across BOTH panels may cross an
                // otherwise completely white vertical gutter right at the top
                // or bottom of a tier. Those pixels are guarded by source-region
                // overlap. Do not mistake an interior balloon tail for a frame.
                val frameRuleCache = IntArray(r.height) { -1 }
                fun fullWidthFrameRule(y: Int): Boolean {
                    val relativeY = y - r.top
                    if (relativeY >= edgeBand && relativeY < r.height - edgeBand) return false
                    if (frameRuleCache[relativeY] >= 0) {
                        return frameRuleCache[relativeY] == 1
                    }
                    var dark = 0
                    for (x in r.left until r.right) {
                        if ((gray[y * width + x].toInt() and 255) < INK) dark++
                    }
                    val rule = dark.toLong() * 100 >= r.width.toLong() * 55
                    frameRuleCache[relativeY] = if (rule) 1 else 0
                    return rule
                }
                var inkOnAxis = 0
                for (y in r.top until r.bottom) {
                    fun value(x: Int) = gray[y * width + x].toInt() and 255
                    val center = value(axis)
                    if (center < 235) inkOnAxis++
                    // Shared panel frame lines have antialiased fringes:
                    // Conan source 26 had a fully framed horizontal border at
                    // y=452..454, followed by one dim line at y=455. Treat a
                    // 1-2px fringe next to a genuine near-edge, full-width
                    // frame as part of that frame, not a balloon crossing.
                    // All interior strokes still veto the cut. The separate
                    // 2%-of-height ink budget remains unchanged.
                    val nearEdge = y - r.top < edgeBand ||
                        r.bottom - 1 - y < edgeBand
                    val allowedFrame = center < 220 && nearEdge &&
                        (-2..2).any { delta ->
                            val neighbor = y + delta
                            neighbor in r.top until r.bottom && fullWidthFrameRule(neighbor)
                        }
                    if (center < 220 && !allowedFrame) return false
                    if (!allowedFrame && value(axis - 1) < 180 &&
                        center < 180 && value(axis + 1) < 180
                    ) {
                        return false
                    }
                }
                // Border exceptions are sparse; sustained artwork occupying
                // the divider is still unsafe even near the outer edges.
                return inkOnAxis.toLong() * 100 <= r.height.toLong() * 2
            }

            val columns = mutableListOf(row)
            while (columns.size < maximum) {
                var changed = false
                for (i in columns.indices) {
                    val current = columns[i]
                    if (current.width < 72 || current.height < 40) continue
                    // Expensive imperfect-gutter searches run only when
                    // the preceding, more reliable proposal is rejected.
                    val options = sequence {
                        val clean = bestGutter(current, horizontal = false)
                        if (clean != null) yield(clean)
                        // Consider alternative interior gutters only when
                        // the original best-gutter proposal fails validation.
                        for (alternate in alternateCleanVerticalSeams(current)) {
                            yield(alternate)
                        }
                        val thin = thinLineGutter(current, horizontal = false)
                        if (thin != null) yield(thin)
                        val partial = partialVerticalGutter(current)
                        if (partial != null) yield(partial)
                        val adaptive = adaptiveGutter(current, horizontal = false)
                        if (adaptive != null) yield(adaptive)
                    }.distinct()
                    // A gutter detector may pick the strongest axis inside
                    // a light strip even when that specific column contains
                    // one scanner speck. A safe neighbour 1–8 pixels away may
                    // keep the same genuine panel boundary. This bounded
                    // search runs ONLY after the normal panel plan was rejected.
                    val radius = minOf(8, maxOf(2, current.width / 75))
                    var axis: Int? = null
                    var attempted = 0
                    var unsafeSeam = 0
                    var leftNotIllustrated = 0
                    var rightNotIllustrated = 0
                    for (proposal in options) {
                        for (distance in 0..radius) {
                            val neighbours = if (distance == 0) {
                                listOf(proposal)
                            } else {
                                listOf(proposal - distance, proposal + distance)
                            }
                            for (cut in neighbours) {
                                if (cut <= current.left + 2 || cut >= current.right - 2) continue
                                attempted++
                                if (!safeVerticalSeam(current, cut)) {
                                    unsafeSeam++
                                    continue
                                }
                                if (!likelyIllustratedColumn(current.copy(right = cut))) {
                                    leftNotIllustrated++
                                    continue
                                }
                                if (!likelyIllustratedColumn(current.copy(left = cut))) {
                                    rightNotIllustrated++
                                    continue
                                }
                                axis = cut
                                break
                            }
                            if (axis != null) break
                        }
                        if (axis != null) break
                    }
                    if (axis == null) {
                        trace?.invoke(
                            PanelDebugEvent(
                                "column-retry",
                                current,
                                "reject",
                                "attempted=$attempted unsafeSeam=$unsafeSeam " +
                                    "leftNotIllustrated=$leftNotIllustrated " +
                                    "rightNotIllustrated=$rightNotIllustrated",
                            ),
                        )
                        continue
                    }
                    val cut = requireNotNull(axis)
                    trace?.invoke(
                        PanelDebugEvent(
                            "column-retry",
                            current,
                            "split",
                            "safe vertical seam x=$cut after $attempted attempts",
                        ),
                    )
                    columns.removeAt(i)
                    columns.add(i, current.copy(right = cut))
                    columns.add(i + 1, current.copy(left = cut))
                    changed = true
                    break
                }
                if (!changed) break
            }
            // The exact rectangles cover the rejected parent, without
            // cropping or dropping source pixels. Reading order is per-row.
            return columns.takeIf { it.size in 2..maximum }?.let {
                if (rightToLeft) it.reversed() else it
            }
        }

        /**
         * One additional STRICT split inside exactly one recovered column.
         * Constraining this to a two-column, full-coverage tier prevents a
         * vague headline, odd staggered page or uncertain multipanel result
         * from turning into extra zoom frames. Called only for the terminal
         * tier after the normal recursive tree has failed.
         *
         * The already-proven clean white-gutter detector vetoes any dark
         * speech balloon/art stroke crossing the proposed divider. This
         * never changes row order, discards pixels, or affects Row by Row.
         */
        fun recoverSingleStackedColumn(
            tier: PageRegion,
            recovered: List<PageRegion>,
            maximum: Int,
        ): List<PageRegion>? {
            if (maximum < 3 || recovered.size != 2 ||
                tier.width < 320 || tier.height < 200
            ) {
                return null
            }
            val leftToRight = recovered.sortedBy { it.left }
            if (leftToRight[0].left != tier.left ||
                leftToRight[1].right != tier.right ||
                leftToRight[0].right != leftToRight[1].left ||
                recovered.any {
                    it.top != tier.top || it.bottom != tier.bottom ||
                        it.width.toLong() * 100 < tier.width.toLong() * 28
                }
            ) {
                return null
            }

            val candidates = recovered.map { column ->
                val axis = bestGutter(column, horizontal = true)
                if (axis == null) {
                    null
                } else {
                    val upper = column.copy(bottom = axis)
                    val lower = column.copy(top = axis)
                    if (upper.height.toLong() * 100 < column.height.toLong() * 28 ||
                        lower.height.toLong() * 100 < column.height.toLong() * 28 ||
                        !hasContent(upper) || !hasContent(lower) ||
                        isSparseRow(upper) || isSparseRow(lower) ||
                        isLikelyBorderFragment(upper) ||
                        isLikelyBorderFragment(lower)
                    ) {
                        null
                    } else {
                        listOf(upper, lower)
                    }
                }
            }
            // Exactly ONE stacked illustrated column; if both appear
            // divisible, the geometry is not independently conclusive.
            if (candidates.count { it != null } != 1) return null
            return recovered.flatMapIndexed { i, column ->
                candidates[i] ?: listOf(column)
            }
        }

        /**
         * Guarded recovery of a genuinely DARK, straight gutter between
         * independent illustrated regions. A black line by itself is not a
         * divider. It must be a sustained thick dark strip, with short pale
         * margins immediately alongside it and real distributed ink just
         * beyond BOTH margins. Title rules, black splash art, isolated frame
         * strokes, faint captions and large blank paper margins fail closed.
         *
         * The result is an axis, not a crop: sourceRegions() subsequently
         * applies the user's selected overlap on BOTH sides, preserving
         * cross-boundary artwork. Independent Row by Row calls this only
         * horizontally. Panel mode may retry a dark vertical gutter after
         * the established cleaner split/recovery algorithms have failed.
         */
        fun recoverDarkGutter(
            r: PageRegion,
            horizontal: Boolean,
            allowStrongFramedFallback: Boolean = false,
        ): Int? {
            val length = if (horizontal) r.height else r.width
            val span = if (horizontal) r.width else r.height
            if (length < 120 || span < 110) return null
            val minChild = maxOf(28, length / 5)
            val minBand = maxOf(5, length / 100)
            val maxBand = maxOf(14, length / 14)
            val sampleStep = maxOf(1, span / 160)
            fun sample(axis: Int, across: Int): Int {
                val x = if (horizontal) across else axis
                val y = if (horizontal) axis else across
                return gray[y * width + x].toInt() and 255
            }
            val acrossStart = if (horizontal) r.left else r.top
            val acrossEnd = if (horizontal) r.right else r.bottom
            fun fraction(axis: Int, predicate: (Int) -> Boolean): Int {
                var matches = 0
                var samples = 0
                for (across in acrossStart until acrossEnd step sampleStep) {
                    samples++
                    if (predicate(sample(axis, across))) matches++
                }
                return if (samples == 0) 0 else matches * 100 / samples
            }
            fun hasIndependentIllustration(child: PageRegion): Boolean {
                if (!hasContent(child) || isSparseRow(child)) return false
                // Both ink and paper must be distributed throughout a
                // substantial region, not concentrated in a border or title.
                val dx = maxOf(1, child.width / 85)
                val dy = maxOf(1, child.height / 85)
                var bright = 0
                var dark = 0
                var total = 0
                var richStripes = 0
                var stripes = 0
                if (horizontal) {
                    for (x in child.left + child.width / 8 until
                        child.right - child.width / 8 step dx) {
                        var inkAlong = 0
                        for (y in child.top + child.height / 10 until
                            child.bottom - child.height / 10 step dy) {
                            val v = gray[y * width + x].toInt() and 255
                            if (v < 130) {
                                dark++
                                inkAlong++
                            }
                            if (v >= 190) bright++
                            total++
                        }
                        if (inkAlong >= 3) richStripes++
                        stripes++
                    }
                } else {
                    for (y in child.top + child.height / 8 until
                        child.bottom - child.height / 8 step dy) {
                        var inkAlong = 0
                        for (x in child.left + child.width / 10 until
                            child.right - child.width / 10 step dx) {
                            val v = gray[y * width + x].toInt() and 255
                            if (v < 130) {
                                dark++
                                inkAlong++
                            }
                            if (v >= 190) bright++
                            total++
                        }
                        if (inkAlong >= 3) richStripes++
                        stripes++
                    }
                }
                return total > 0 && dark * 100 >= total * 12 &&
                    bright * 100 >= total * 15 &&
                    stripes > 0 && richStripes * 100 >= stripes * 55
            }

            data class Band(val start: Int, val end: Int)
            val bands = mutableListOf<Band>()
            var runStart = -1
            val first = r.run { if (horizontal) top else left } + minChild
            val last = r.run { if (horizontal) bottom else right } - minChild
            if (first >= last) return null
            fun finish(end: Int) {
                if (runStart >= 0 && end - runStart in minBand..maxBand) {
                    bands += Band(runStart, end)
                }
                runStart = -1
            }
            // Complete cross-span dark strips only. Their *thickness* matters:
            // single black rules are not sufficient split evidence.
            for (axis in first until last) {
                val dark = fraction(axis) { it <= 70 } >= 97
                if (dark && runStart < 0) runStart = axis
                if (!dark && runStart >= 0) finish(axis)
            }
            finish(last)
            // Compare light margins on each side with artwork immediately
            // beyond them; a dark line floating in white paper is rejected.
            val gap = maxOf(3, length / 125)
            val artOffset = maxOf(9, length / 55)
            for (band in bands.sortedByDescending { it.end - it.start }.take(8)) {
                val before = band.start - gap
                val after = band.end + gap
                val artBefore = band.start - artOffset
                val artAfter = band.end + artOffset
                if (artBefore <= first - minChild || artAfter >= last + minChild) {
                    continue
                }
                val brightBefore = fraction(before) { it >= 185 }
                val brightAfter = fraction(after) { it >= 185 }
                val inkBefore = fraction(artBefore) { it < 135 }
                val inkAfter = fraction(artAfter) { it < 135 }
                val standardDarkSeam = brightBefore >= 70 && brightAfter >= 70 &&
                    inkBefore >= 22 && inkAfter >= 22
                // A heavily black-FRAMED manga row can have a broad,
                // nearly solid divider and immediate white dialogue/paper
                // under one flank. Require a THICK 97%-dark bar, >=60% bright
                // paper on BOTH sides, and independent illustrated children.
                // This never affects detectRows(), or ordinary dark-gutter
                // detection: only the final whole-page Panel-by-Panel
                // recovery explicitly opts in.
                val stronglyFramed = allowStrongFramedFallback && horizontal &&
                    band.end - band.start >= maxOf(14, length / 65) &&
                    brightBefore >= 60 && brightAfter >= 60
                if (!standardDarkSeam && !stronglyFramed) continue
                val axis = (band.start + band.end) / 2
                val firstPart = if (horizontal) {
                    r.copy(bottom = axis)
                } else {
                    r.copy(right = axis)
                }
                val secondPart = if (horizontal) {
                    r.copy(top = axis)
                } else {
                    r.copy(left = axis)
                }
                if (firstPart.width.toLong() * 100 < r.width.toLong() * 18 ||
                    secondPart.width.toLong() * 100 < r.width.toLong() * 18 ||
                    firstPart.height.toLong() * 100 < r.height.toLong() * 18 ||
                    secondPart.height.toLong() * 100 < r.height.toLong() * 18
                ) {
                    continue
                }
                if (hasIndependentIllustration(firstPart) &&
                    hasIndependentIllustration(secondPart)
                ) {
                    return axis
                }
            }
            return null
        }

        /**
         * Strict Row-by-Row recovery. Only after all existing straight white,
         * thin and adaptive seams fail, look for a broad continuous, very
         * pale-gray band (>=225) with substantial illustration on BOTH sides.
         *
         * No dark-border guessing, text/balloon cutting, vertical partition or
         * new source crop is allowed. A failed recovery returns null, so the
         * caller retains the entire unsplittable tier.
         */
        private fun paleGrayRowSeam(region: PageRegion): Int? {
            if (region.width < 80 || region.height < 84) return null
            val minChild = maxOf(20, region.height / 5)
            val first = region.top + minChild
            val last = region.bottom - minChild
            if (last - first < 8) return null
            val gaps = mutableListOf<Pair<Int, Int>>()
            var start = -1
            // Scan the bounded thumbnail once for continuous pale rows.
            // A dark stroke anywhere across the band vetoes the boundary.
            for (y in first until last) {
                var pale = true
                val base = y * width
                for (x in region.left until region.right) {
                    if ((gray[base + x].toInt() and 255) < 225) {
                        pale = false
                        break
                    }
                }
                if (pale && start < 0) start = y
                if ((!pale || y == last - 1) && start >= 0) {
                    val end = if (pale) y + 1 else y
                    if (end - start >= maxOf(6, region.height / 70)) {
                        gaps += start to end
                    }
                    start = -1
                }
            }
            fun illustratedAcross(r: PageRegion): Boolean {
                if (r.height < 24 || isSparseRow(r) || !hasContent(r)) return false
                val rows = listOf(
                    r.top + r.height / 3,
                    r.top + r.height / 2,
                    r.bottom - r.height / 3,
                )
                val step = maxOf(1, r.width / 200)
                var richRows = 0
                for (y in rows) {
                    var ink = 0
                    var samples = 0
                    for (x in r.left until r.right step step) {
                        samples++
                        if ((gray[y * width + x].toInt() and 255) < 205) ink++
                    }
                    if (ink.toLong() * 100 >= samples.toLong() * 30) richRows++
                }
                return richRows >= 2
            }
            // Prefer the longest trustworthy empty band over incidental white
            // spaces inside a single panel. Its midpoint is safe by construction.
            for ((begin, end) in gaps.sortedByDescending { it.second - it.first }.take(12)) {
                val mid = (begin + end) / 2
                // Require a generous uninterrupted gray corridor around the
                // chosen axis. A short balloon/stroke through the *middle*
                // of an otherwise pale gap can leave two thin pale strips;
                // neither strip alone proves the artwork is safely separated.
                val protect = maxOf(6, region.height / 25)
                if (mid - protect < begin || mid + protect >= end) continue
                val upper = region.copy(bottom = mid)
                val lower = region.copy(top = mid)
                if (illustratedAcross(upper) && illustratedAcross(lower)) return mid
            }
            return null
        }

        fun partitionRows(
            whole: PageRegion,
            allowPaleGrayRecovery: Boolean = false,
            allowDarkRecovery: Boolean = false,
        ): List<PageRegion> {
            val rows = mutableListOf<PageRegion>()
            fun visit(region: PageRegion, depth: Int) {
                if (depth >= 10 || rows.size >= MAX_PANELS) {
                    rows += region
                    return
                }
                // A tempting blank page margin can outrank the real row seam.
                // Validate each candidate before trying the next detector.
                fun valid(axis: Int?): Int? {
                    if (axis == null) return null
                    val upper = region.copy(bottom = axis)
                    val lower = region.copy(top = axis)
                    return axis.takeIf { hasContent(upper) && hasContent(lower) }
                }
                val regular = valid(bestGutter(region, horizontal = true))
                    ?: valid(thinLineGutter(region, horizontal = true))
                    ?: valid(adaptiveGutter(region, horizontal = true))
                val pale = if (regular == null && allowPaleGrayRecovery) {
                    valid(paleGrayRowSeam(region))
                } else {
                    null
                }
                val dark = if (regular == null && pale == null && allowDarkRecovery) {
                    valid(recoverDarkGutter(region, horizontal = true))
                } else {
                    null
                }
                val axis = regular ?: pale ?: dark
                if (axis == null) {
                    trace?.invoke(
                        PanelDebugEvent(
                            "row-search",
                            region,
                            "keep",
                            "no full-width horizontal gutter with content on both sides",
                        ),
                    )
                    rows += region
                    return
                }
                trace?.invoke(
                    PanelDebugEvent(
                        "row-search",
                        region,
                        "split",
                        when {
                            regular != null -> "validated horizontal seam at y=$axis"
                            pale != null -> "recovered pale-gray horizontal seam at y=$axis"
                            else -> "recovered dark horizontal gutter at y=$axis"
                        },
                    ),
                )
                val upper = region.copy(bottom = axis)
                val lower = region.copy(top = axis)
                visit(upper, depth + 1)
                visit(lower, depth + 1)
            }
            visit(whole, 0)
            return rows
        }

        fun partition(region: PageRegion, depth: Int): PanelReadingOrder.Node? {
            if (invalid || depth > 10) return null
            // Prefer a genuinely clear gutter in either direction before
            // considering imperfect corridors. Previously an approximate
            // horizontal split could outrank a clean vertical column boundary,
            // leaving multi-column manga grouped or in the wrong hierarchy.
            val cleanHorizontal = bestGutter(region, horizontal = true)
            val cleanVertical = bestGutter(region, horizontal = false)
            val thinHorizontal = if (cleanHorizontal == null) thinLineGutter(region, true) else null
            val thinVertical = if (cleanVertical == null) thinLineGutter(region, false) else null
            // A clear vertical separator is stronger evidence of distinct
            // columns than an imperfect horizontal band (often just whitespace
            // inside a panel). For imperfect gutters in both directions,
            // compare ink contrast instead of always choosing a row first.
            val adaptiveHorizontal = if (cleanHorizontal == null && cleanVertical == null) {
                adaptiveGutterCandidate(region, horizontal = true)
            } else {
                null
            }
            val adaptiveVertical = if (cleanHorizontal == null && cleanVertical == null) {
                adaptiveGutterCandidate(region, horizontal = false)
            } else {
                null
            }

            // A tempting seam at the outer artwork margin may leave a blank
            // child. Validate each candidate before it can hide a real gutter.
            fun viable(horizontal: Boolean, axis: Int): Boolean {
                val first = if (horizontal) region.copy(bottom = axis) else region.copy(right = axis)
                val second = if (horizontal) region.copy(top = axis) else region.copy(left = axis)
                return hasContent(first) && hasContent(second)
            }
            // Prefer rows when a horizontal seam is trustworthy. A full-height
            // clean column wins over a merely thin/approximate row seam so tall
            // panels spanning multiple tiers remain intact.
            val split = cleanHorizontal?.takeIf { viable(true, it) }?.let { true to it }
                ?: cleanVertical?.takeIf { viable(false, it) }?.let { false to it }
                ?: thinHorizontal?.takeIf { viable(true, it) }?.let { true to it }
                ?: thinVertical?.takeIf { viable(false, it) }?.let { false to it }
                ?: when {
                    // Try a validated thin vertical strip before an uncertain
                    // horizontal band; otherwise panel mode behaves like rows.
                    partialVerticalGutter(region) != null -> false to partialVerticalGutter(region)!!
                    adaptiveHorizontal == null && adaptiveVertical == null -> null
                    adaptiveHorizontal == null -> adaptiveVertical?.let { false to it.first }
                    adaptiveVertical == null -> adaptiveHorizontal.let { true to it.first }
                    adaptiveVertical.second > adaptiveHorizontal.second -> false to adaptiveVertical.first
                    else -> true to adaptiveHorizontal.first
                }
            if (split == null) {
                trace?.invoke(
                    PanelDebugEvent(
                        "recursive",
                        region,
                        "keep",
                        "no validated clean, thin or adaptive gutter",
                    ),
                )
                leaves++
                if (leaves > MAX_PANELS) {
                    invalid = true
                    return null
                }
                return PanelReadingOrder.Node.Leaf(region)
            }
            val (isHorizontal, mid) = split
            trace?.invoke(
                PanelDebugEvent(
                    "recursive",
                    region,
                    "split",
                    if (isHorizontal) "horizontal candidate y=$mid" else "vertical candidate x=$mid",
                ),
            )
            val first = if (isHorizontal) region.copy(bottom = mid) else region.copy(right = mid)
            val second = if (isHorizontal) region.copy(top = mid) else region.copy(left = mid)
            if (!hasContent(first) || !hasContent(second)) {
                trace?.invoke(
                    PanelDebugEvent(
                        "recursive",
                        region,
                        "reject",
                        "candidate would leave an ink-poor child",
                    ),
                )
                leaves++
                if (leaves > MAX_PANELS) {
                    invalid = true
                    return null
                }
                return PanelReadingOrder.Node.Leaf(region)
            }
            val a = partition(first, depth + 1) ?: return null
            val b = partition(second, depth + 1) ?: return null
            return PanelReadingOrder.Node.Split(isHorizontal, a, b)
        }

        /**
         * Detect narrow vertical panel gutters whose upper/lower ends are
         * interrupted by panel borders or page decoration. This is only used
         * after the full-span detectors fail, and never in row-only mode.
         * Requiring a bright central corridor plus dark content on both sides
         * avoids treating blank page margins as columns.
         */
        private fun partialVerticalGutter(r: PageRegion): Int? {
            if (r.width < 72 || r.height < 48) return null
            val margin = maxOf(8, r.width * 5 / 100)
            val top = r.top + r.height / 8
            val bottom = r.bottom - r.height / 8
            if (bottom <= top) return null
            val band = maxOf(0, r.width / 500)
            fun darkness(x: Int): Int {
                var dark = 0
                var count = 0
                for (y in top until bottom step 2) {
                    if ((gray[y * width + x].toInt() and 255) < 235) dark++
                    count++
                }
                return if (count == 0) 100 else dark * 100 / count
            }
            var best: Int? = null
            var scoreBest = 0
            for (x in r.left + margin until r.right - margin) {
                var corridor = 0
                for (dx in -band..band) corridor += darkness(x + dx)
                corridor /= (band * 2 + 1)
                if (corridor > 7) continue
                val reach = maxOf(5, r.width / 10)
                if (x - reach <= r.left || x + reach >= r.right) continue
                val leftInk = maxOf(darkness(x - reach), darkness(x - maxOf(4, reach / 2)))
                val rightInk = maxOf(darkness(x + reach), darkness(x + reach / 2))
                if (leftInk < 14 || rightInk < 14) continue
                // A real gutter should remain mostly empty over the entire
                // tier. Reject cuts crossing substantial artwork at its ends.
                var fullInk = 0
                for (y in r.top until r.bottom) {
                    if ((gray[y * width + x].toInt() and 255) < 220) fullInk++
                }
                if (fullInk * 100 > r.height * 10) continue
                // Reject a continuous balloon tail or drawn stroke crossing
                // the proposed separator, even when the rest is bright.
                val guard = maxOf(5, r.width / 35)
                var crossing = false
                for (y in r.top until r.bottom step 2) {
                    var run = 0
                    for (dx in -guard..guard) {
                        if ((gray[y * width + x + dx].toInt() and 255) < 180) {
                            run++
                            if (run >= guard + 2) {
                                crossing = true
                                break
                            }
                        } else {
                            run = 0
                        }
                    }
                    if (crossing) break
                }
                if (crossing) continue
                val score = minOf(leftInk, rightInk) - corridor
                if (score > scoreBest) {
                    best = x
                    scoreBest = score
                }
            }
            return best
        }

        /**
         * Detect a single long, narrow light seam even when it has no broad
         * white band. Both row and panel modes share this guarded detector.
         * A seam needs dark content on both sides, not just a white page margin.
         */
        private fun thinLineGutter(r: PageRegion, horizontal: Boolean): Int? {
            val length = if (horizontal) r.height else r.width
            val span = if (horizontal) r.width else r.height
            val origin = if (horizontal) r.top else r.left
            val minChild = maxOf(8, (if (horizontal) height else width) * 3 / 100)
            if (length < minChild * 2 + 6 || span < 28) return null
            val step = maxOf(1, span / 350)
            fun darkPercent(axis: Int, threshold: Int): Int {
                var dark = 0
                var total = 0
                var cross = if (horizontal) r.left else r.top
                val limit = if (horizontal) r.right else r.bottom
                while (cross < limit) {
                    val index = if (horizontal) axis * width + cross else cross * width + axis
                    if ((gray[index].toInt() and 255) < threshold) dark++
                    total++
                    cross += step
                }
                return dark * 100 / maxOf(1, total)
            }
            var best: Int? = null
            var bestScore = 0
            val reach = maxOf(4, length / 14)
            for (axis in origin + minChild until origin + length - minChild) {
                // Strong evidence of a long pale seam; tolerate minor ink noise.
                if (darkPercent(axis, 240) > 6 || darkPercent(axis, 180) > 2) continue
                if (axis - reach <= origin || axis + reach >= origin + length) continue
                val before = maxOf(
                    darkPercent(axis - reach, 220),
                    darkPercent(axis - maxOf(2, reach / 2), 220),
                )
                val after = maxOf(
                    darkPercent(axis + reach, 220),
                    darkPercent(axis + maxOf(2, reach / 2), 220),
                )
                if (before < 18 || after < 18) continue
                // A line crossing the seam is potentially a balloon or art.
                // Don't split where an extended ink stroke bridges both sides.
                var bridges = 0
                var longestBridge = 0
                var consecutiveBridges = 0
                var samples = 0
                val radius = maxOf(3, length / 55)
                var cross = if (horizontal) r.left else r.top
                val limit = if (horizontal) r.right else r.bottom
                while (cross < limit) {
                    var run = 0
                    var bridged = false
                    for (offset in -radius..radius) {
                        val pos = axis + offset
                        val index = if (horizontal) pos * width + cross else cross * width + pos
                        if ((gray[index].toInt() and 255) < 180) {
                            run++
                            if (run >= radius + 2) {
                                bridged = true
                                break
                            }
                        } else {
                            run = 0
                        }
                    }
                    samples++
                    if (bridged) {
                        bridges++
                        consecutiveBridges++
                        longestBridge = maxOf(longestBridge, consecutiveBridges)
                    } else {
                        consecutiveBridges = 0
                    }
                    cross += step
                }
                // Short border interruptions are common in scanned manga.
                // Reject broad or sustained bridges, which may be dialogue/art.
                if (bridges * 100 > samples * 3 ||
                    longestBridge * 100 > samples * 2
                ) {
                    continue
                }
                val score = minOf(before, after) - darkPercent(axis, 240)
                if (score > bestScore) {
                    bestScore = score
                    best = axis
                }
            }
            return best
        }

        private fun bestGutter(r: PageRegion, horizontal: Boolean): Int? {
            val length = if (horizontal) r.height else r.width
            val span = if (horizontal) r.width else r.height
            // Keep a minimum of 15% of the *whole page* on either side.
            val minChild = maxOf(8, (if (horizontal) height else width) * 3 / 100)
            val margin = maxOf(minChild, length * 3 / 100)
            if (length <= margin * 2 + 3 || span < 12) return null
            val minGap = 1 // one-pixel separators are valid at thumbnail resolution
            var bestStart = -1
            var bestEnd = -1
            var runStart = -1
            val origin = if (horizontal) r.top else r.left
            for (axis in (origin + margin) until (origin + length - margin)) {
                var bright = 0
                if (horizontal) {
                    val offset = axis * width
                    for (x in r.left until r.right) {
                        if ((gray[offset + x].toInt() and 255) >= WHITE) bright++
                    }
                } else {
                    for (y in r.top until r.bottom) {
                        if ((gray[y * width + axis].toInt() and 255) >= WHITE) bright++
                    }
                }
                // Permit a few non-white pixels in real manga gutters without guessing cuts.
                val clear = bright.toLong() * 100 >= span.toLong() * 97
                if (clear && runStart < 0) runStart = axis
                if ((!clear || axis == origin + length - margin - 1) && runStart >= 0) {
                    val end = if (clear) axis + 1 else axis
                    if (end - runStart >= minGap && end - runStart > bestEnd - bestStart) {
                        bestStart = runStart
                        bestEnd = end
                    }
                    runStart = -1
                }
            }
            if (bestStart < 0) return null
            // Find the safest axis *within* the gutter rather than requiring
            // three perfectly white lines at its midpoint. Real scanned manga
            // has compression speckles and antialiasing in otherwise clear gaps.
            // Refuse to cut across a sustained ink stroke, but tolerate isolated
            // near-white pixels instead of collapsing an entire page to fallback.
            fun darkCount(axis: Int): Int {
                var dark = 0
                if (horizontal) {
                    for (x in r.left until r.right) {
                        if ((gray[axis * width + x].toInt() and 255) < INK) dark++
                    }
                } else {
                    for (y in r.top until r.bottom) {
                        if ((gray[y * width + axis].toInt() and 255) < INK) dark++
                    }
                }
                return dark
            }
            val midpoint = (bestStart + bestEnd) / 2

            // A continuous dark stroke across neighbouring candidate axes is
            // likely a balloon tail, not compression noise. Isolated dark
            // speckles are acceptable, but never cut through a sustained line.
            fun crossesStroke(axis: Int): Boolean {
                if (axis <= origin || axis + 1 >= origin + length) return true
                for (cross in 0 until span) {
                    val position = if (horizontal) r.left + cross else r.top + cross
                    fun ink(at: Int): Boolean = if (horizontal) {
                        (gray[at * width + position].toInt() and 255) < INK
                    } else {
                        (gray[position * width + at].toInt() and 255) < INK
                    }
                    if (ink(axis - 1) && ink(axis) && ink(axis + 1)) return true
                }
                return false
            }
            val safe = (bestStart until bestEnd)
                .filter { it - origin >= minChild && origin + length - it >= minChild }
                .filter { darkCount(it).toLong() * 200 <= span.toLong() && !crossesStroke(it) }
            return safe.minWithOrNull(
                compareBy<Int> { darkCount(it) }
                    .thenBy { kotlin.math.abs(it - midpoint) },
            )
        }

        /**
         * Secondary detector for imperfect/broken gutters. A narrow light corridor
         * can be interrupted by borders or balloon tails. Require the candidate
         * corridor to be substantially lighter than the artwork on BOTH sides;
         * otherwise do not speculate. Recursive partitioning examines children.
         */
        private fun adaptiveGutter(r: PageRegion, horizontal: Boolean): Int? =
            adaptiveGutterCandidate(r, horizontal)?.first

        private fun adaptiveGutterCandidate(r: PageRegion, horizontal: Boolean): Pair<Int, Int>? {
            val length = if (horizontal) r.height else r.width
            val span = if (horizontal) r.width else r.height
            val minChild = maxOf(8, (if (horizontal) height else width) * 3 / 100)
            if (length < minChild * 2 + 8 || span < 24) return null
            val origin = if (horizontal) r.top else r.left
            val step = maxOf(1, span / 300)
            fun inkRatio(axis: Int): Int {
                var dark = 0
                var total = 0
                var cross = if (horizontal) r.left else r.top
                val limit = if (horizontal) r.right else r.bottom
                while (cross < limit) {
                    val index = if (horizontal) axis * width + cross else cross * width + axis
                    if ((gray[index].toInt() and 255) < 235) dark++
                    total++
                    cross += step
                }
                return if (total == 0) 100 else dark * 100 / total
            }
            val window = maxOf(1, length / 320)
            val flank = maxOf(window * 3, length / 18)
            var bestAxis: Int? = null
            var bestScore = 0
            for (axis in origin + minChild + flank until origin + length - minChild - flank) {
                var corridor = 0
                for (offset in -window..window) corridor += inkRatio(axis + offset)
                corridor /= (window * 2 + 1)
                if (corridor > 12) continue
                // Reject continuous dark strokes crossing the proposed cut.
                // A speech-balloon tail can be only one pixel thick along the
                // gutter but dozens of pixels long ACROSS it. Density-based
                // checks miss it, whereas isolated scanner speckles remain safe.
                val bridgeRadius = maxOf(5, length / 35)
                val crossStart = if (horizontal) r.left else r.top
                val crossEnd = if (horizontal) r.right else r.bottom
                var blocked = false
                for (cross in crossStart until crossEnd step step) {
                    var longestRun = 0
                    var run = 0
                    for (position in axis - bridgeRadius..axis + bridgeRadius) {
                        val index = if (horizontal) position * width + cross else cross * width + position
                        if ((gray[index].toInt() and 255) < 180) {
                            run++
                            longestRun = maxOf(longestRun, run)
                        } else {
                            run = 0
                        }
                    }
                    if (longestRun >= bridgeRadius + 2) {
                        blocked = true
                        break
                    }
                }
                if (blocked) continue
                // Search multiple distances: nested panels often have broad
                // white margins around their frames, hiding ink at one flank.
                val maxReach = minOf(length / 3, minOf(axis - origin - 1, origin + length - axis - 1))
                if (maxReach < flank) continue
                val distances = listOf(
                    flank,
                    maxOf(flank, length / 9),
                    maxOf(flank, length / 6),
                ).filter { it <= maxReach }
                val before = distances.maxOf { distance ->
                    (inkRatio(axis - distance) + inkRatio(axis - distance / 2)) / 2
                }
                val after = distances.maxOf { distance ->
                    (inkRatio(axis + distance) + inkRatio(axis + distance / 2)) / 2
                }
                if (before < 14 || after < 14) continue
                val score = minOf(before, after) - corridor
                if (score > bestScore && score >= 12) {
                    bestScore = score
                    bestAxis = axis
                }
            }
            return bestAxis?.let { it to bestScore }
        }

        /**
         * Reject an isolated thin rule masquerading as a panel. A sparse title
         * or logo can still have meaningful shapes, so only reject regions
         * where nearly all dark pixels occupy a very thin horizontal/vertical
         * band. This applies to Panel by Panel only, after partitioning.
         */
        fun isLikelyBorderFragment(r: PageRegion): Boolean {
            if (r.width < 12 || r.height < 12) return false
            val step = maxOf(1, minOf(r.width, r.height) / 180)
            val cols = IntArray((r.width + step - 1) / step)
            val rows = IntArray((r.height + step - 1) / step)
            var ink = 0
            for (iy in rows.indices) {
                for (ix in cols.indices) {
                    val pixel = gray[(r.top + iy * step) * width + r.left + ix * step].toInt() and 255
                    if (pixel < INK) {
                        ink++
                        cols[ix]++
                        rows[iy]++
                    }
                }
            }
            val total = cols.size * rows.size
            if (ink == 0 || ink * 100 >= total * 7) return false
            // Concentrated single straight stroke, not a sparse illustration.
            val vertical = cols.maxOrNull() ?: 0
            val horizontal = rows.maxOrNull() ?: 0
            return vertical * 100 >= ink * 85 || horizontal * 100 >= ink * 85
        }

        fun hasContent(r: PageRegion): Boolean {
            // Sample every ~2 px at normal thumbnail size. Avoid treating
            // blank/near-white blocks as independent panels.
            val step = maxOf(1, minOf(r.width, r.height) / 100)
            var ink = 0
            var samples = 0
            for (y in r.top until r.bottom step step) {
                for (x in r.left until r.right step step) {
                    samples++
                    if ((gray[y * width + x].toInt() and 255) < INK) ink++
                }
            }
            return samples > 0 && ink * 100 >= samples * 2
        }
    }
}

/** Explicit split tree: top-to-bottom tiers, RTL or LTR within each tier. */
object PanelReadingOrder {
    sealed class Node {
        data class Leaf(val region: PageRegion) : Node()
        data class Split(val horizontal: Boolean, val first: Node, val second: Node) : Node()
    }

    fun flatten(node: Node, rightToLeft: Boolean): List<PageRegion>? {
        // Vertical-first partitions are legitimate manga layouts (e.g. two
        // columns with different internal rows). Keep their panels rather than
        // discarding the entire detection as ambiguous. Traverse each column
        // in reading direction, top-to-bottom within that column.
        fun visit(n: Node): List<PageRegion> = when (n) {
            is Node.Leaf -> listOf(n.region)
            is Node.Split -> if (n.horizontal) {
                visit(n.first) + visit(n.second)
            } else if (rightToLeft) {
                visit(n.second) + visit(n.first)
            } else {
                visit(n.first) + visit(n.second)
            }
        }
        return visit(node)
    }
}

/** Conservative second look for a failed mixed-tier partition and for an
 * enclosed activity illustration fragmented by false text/shape gutters.
 * Thumbnail-only; no text recognition, no page-specific coordinates,
 * no changes to the ordinary detector or oversized overlap fallback.
 */
internal object PairedStructure {
    private data class Seam(val middle: Int, val slope: Int, val score: Double) {
        fun low(span: Int) = middle - (abs(slope) * span / 200.0).roundToInt() - 1
        fun high(span: Int) = middle + (abs(slope) * span / 200.0).roundToInt() + 1
    }
    private fun seams(
        w: Int,
        h: Int,
        gray: ByteArray,
        horizontal: Boolean,
        start: Int,
        end: Int,
        maxSlope: Int,
    ): List<Seam> {
        val axis = if (horizontal) h else w
        val span = end - start
        if (span < 100 || axis < 120) return emptyList()
        val a = start + span * 8 / 100
        val b = end - span * 8 / 100
        val center = (start + end) / 2.0
        val first = axis * 14 / 100
        val last = axis * 86 / 100
        val gapMin = maxOf(5, axis * 8 / 1000)
        val gapMax = maxOf(10, axis * 5 / 100)
        val possible = mutableListOf<Seam>()
        for (s in -maxSlope..maxSlope) {
            val dark = DoubleArray(axis)
            val pale = DoubleArray(axis)
            val offsets = IntArray((b - a + 1) / 2) { i -> ((a + i * 2 - center) * s / 100.0).roundToInt() }
            for (m in first until last) {
                var d = 0
                var p = 0
                var n = 0
                for (i in offsets.indices) {
                    val v = m + offsets[i]
                    if (v !in 0 until axis) continue
                    val q = a + i * 2
                    val value = gray[if (horizontal) v * w + q else q * w + v].toInt() and 255
                    if (value < 140) d++
                    if (value >= 235) p++
                    n++
                }
                if (n == offsets.size && n > 0) {
                    dark[m] = d.toDouble() / n
                    pale[m] = p.toDouble() / n
                }
            }
            for (i in first until last) {
                if (dark[i] >= 0.68) {
                    for (j in i + gapMin..minOf(last - 1, i + gapMax)) {
                        if (dark[j] >= 0.68) {
                            val m = (i + j) / 2
                            if ((m - 2..m + 2).all { pale[it] >= 0.80 }) {
                                possible.add(Seam(m, s, minOf(dark[i], dark[j]) + pale[m] * 0.2))
                            }
                        }
                    }
                }
            }
        }
        val chosen = mutableListOf<Seam>()
        for (s in possible.sortedByDescending { it.score }) {
            if (chosen.none { abs(it.middle - s.middle) < axis * 8 / 100 }) chosen.add(s)
            if (chosen.size > 3) break
        }
        return chosen.sortedBy { it.middle }
    }
    fun recover(
        w: Int,
        h: Int,
        gray: ByteArray,
        rows: List<PageRegion>,
        rtl: Boolean,
        panels: Boolean,
    ): List<PageRegion>? {
        if (w < 300 || h < 420 || h.toLong() * 10 < w.toLong() * 12 || rows.size !in 2..4 ||
            rows.none { it.height.toLong() * 2 > h } || rows.last().height * 100 > h * 9
        ) {
            return null
        }
        val hs = seams(w, h, gray, true, 0, w, 15)
        if (hs.size != 2 || hs.none { abs(it.slope) >= 5 } || hs[0].slope * hs[1].slope >= 0) return null
        val bands = listOf(
            PageRegion(0, 0, w, hs[0].high(w)),
            PageRegion(0, hs[0].low(w), w, hs[1].high(w)),
            PageRegion(0, hs[1].low(w), w, h),
        )
        if (bands.any { it.height < h / 6 }) return null
        val cores = listOf(0 to hs[0].low(w), hs[0].high(w) to hs[1].low(w), hs[1].high(w) to rows.last().top)
        if (cores.any { it.second - it.first < 100 }) return null
        val groups = cores.map { (t, b) -> seams(w, h, gray, false, t, b, 20) }
        // Require independent lower-tier frame evidence; counts follow the rails.
        if (groups.drop(1).any { it.isEmpty() } || groups.any { it.size > 3 }) return null
        if (!panels) return bands
        val result = mutableListOf<PageRegion>()
        for (i in bands.indices) {
            val row = bands[i]
            val splits = groups[i]
            val core = cores[i]
            val center = (core.first + core.second) / 2.0
            fun ends(s: Seam): Pair<Int, Int> {
                val a = s.middle + ((row.top - center) * s.slope / 100).roundToInt()
                val b = s.middle + ((row.bottom - center) * s.slope / 100).roundToInt()
                return (minOf(a, b) - 1).coerceIn(1, w - 1) to (maxOf(a, b) + 1).coerceIn(1, w - 1)
            }
            val limits = splits.map { ends(it) }
            val pieces = (0..limits.size).map { j ->
                row.copy(
                    left = if (j ==
                        0
                    ) {
                        0
                    } else {
                        limits[j - 1].first
                    },
                    right = if (j == limits.size) w else limits[j].second,
                )
            }
            if (pieces.any { it.width < w / 8 } || pieces.zipWithNext().any { (a, b) -> a.right < b.left }) return null
            result.addAll(if (rtl) pieces.reversed() else pieces)
        }
        return result
    }
    fun artwork(w: Int, h: Int, gray: ByteArray, rows: List<PageRegion>): Boolean {
        if (w < 300 || h < 420 || h.toLong() * 10 < w.toLong() * 12 || rows.size < 5 || rows.count {
                it.height * 100 < h * 12
            } < 4
        ) {
            return false
        }
        fun dark(x: Int, y: Int) = (gray[y * w + x].toInt() and 255) < 140
        fun fraction(t: Int, b: Int): Double {
            var n = 0
            var d = 0
            for (y in t until b step 2) {
                for (x in w * 8 / 100 until w * 92 / 100 step
                    2) {
                    n++
                    if (dark(x, y)) d++
                }
            }
            return d.toDouble() / n
        }
        if (fraction(h / 10, h * 3 / 10) < 0.20 || fraction(h * 3 / 10, h * 9 / 10) > 0.12) return false
        fun rail(
            horizontal: Boolean,
            at: Int,
        ): Double {
            val span = if (horizontal) w else h
            var n = 0
            var hits = 0
            for (q in span / 10 until
                span * 9 / 10 step
                2) {
                n++
                if ((-1..1).any { d -> if (horizontal) dark(q, at + d) else dark(at + d, q) }) hits++
            }
            return hits.toDouble() / n
        }
        fun maxRail(
            horizontal: Boolean,
            from: Int,
            to: Int,
        ): Double {
            val n = if (horizontal) h else w
            return (
                n * from / 100 until
                    n * to / 100
                ).maxOf { rail(horizontal, it) }
        }
        return maxRail(true, 3, 15) >= 0.82 && maxRail(true, 85, 97) >= 0.82 &&
            maxRail(false, 2, 15) >= 0.82 && maxRail(false, 85, 98) >= 0.82 &&
            maxRail(true, 35, 85) < 0.55 && maxRail(false, 16, 84) < 0.55 &&
            seams(w, h, gray, true, 0, w, 15).isEmpty()
    }
}

/** Source-coordinate second look. Never operates on padded render crops,
 * uncertain whole-page art, or already overlapping reading views.
 * First consolidate weak, implausibly thin fragments. On other pages only,
 * attempt strongly paired independent inner borders. No OCR or semantics.
 */
internal object PanelFragmentSecondLook {
    private data class Evidence(
        val paired: Boolean,
        val pale: Double,
        val before: Double,
        val after: Double,
    )
    private data class Join(val i: Int, val j: Int, val weakness: Double, val pale: Double)
    private data class Cut(val vertical: Boolean, val at: Int, val score: Double, val gap: Int)

    private fun ink(gray: ByteArray, w: Int, x: Int, y: Int) = gray[y * w + x].toInt() and 255
    private fun fraction(w: Int, gray: ByteArray, p: PageRegion): Double {
        var dark = 0L
        for (y in p.top until p.bottom) {
            for (x in p.left until p.right) {
                if (ink(gray, w, x, y) < 140) dark++
            }
        }
        return dark.toDouble() / (p.width.toLong() * p.height)
    }
    private fun evidence(
        w: Int,
        h: Int,
        gray: ByteArray,
        vertical: Boolean,
        at: Int,
        lo: Int,
        hi: Int,
    ): Evidence {
        val axis = if (vertical) w else h
        val radius = (axis * 4 / 100).coerceIn(8, 24)
        val l = maxOf(0, at - radius)
        val r = minOf(axis, at + radius + 1)
        val t = lo + (hi - lo) * 8 / 100
        val b = hi - (hi - lo) * 8 / 100
        if (b <= t || at !in l until r) return Evidence(true, 0.0, 1.0, 1.0)
        val dark = DoubleArray(r - l)
        val pale = DoubleArray(r - l)
        for (c in l until r) {
            var d = 0
            var p = 0
            for (q in t until b) {
                val v = if (vertical) ink(gray, w, c, q) else ink(gray, w, q, c)
                if (v < 140) d++
                if (v >= 235) p++
            }
            dark[c - l] = d.toDouble() / (b - t)
            pale[c - l] = p.toDouble() / (b - t)
        }
        val k = at - l
        val maxGap = maxOf(8, axis * 4 / 100)
        var paired = false
        for (i in 0 until k) {
            if (dark[i] >= 0.50) {
                for (j in k + 1 until dark.size)if (dark[j] >= 0.50 && j - i <= maxGap) paired = true
            }
        }
        return Evidence(
            paired,
            (maxOf(0, k - 2)..minOf(dark.lastIndex, k + 2)).maxOf { pale[it] },
            (0 until k).maxOfOrNull { dark[it] } ?: 0.0,
            (k + 1 until dark.size).maxOfOrNull { dark[it] } ?: 0.0,
        )
    }

    fun review(
        w: Int,
        h: Int,
        gray: ByteArray,
        source: List<PageRegion>,
        rtl: Boolean,
        trace: ((PanelDebugEvent) -> Unit)? = null,
    ): List<PageRegion> {
        if (w < 160 || h < 200 || w.toLong() * h > 1_048_576 || gray.size != w * h ||
            source.size !in 2..32 || source.any {
                it.left < 0 || it.top < 0 || it.right > w || it.bottom > h || it.width <= 0 || it.height <= 0
            } ||
            source.sumOf { it.width.toLong() * it.height } != w.toLong() * h ||
            source.indices.any { i ->
                (i + 1 until source.size).any { j ->
                    val a = source[i]
                    val b = source[j]
                    minOf(a.right, b.right) > maxOf(a.left, b.left) && minOf(a.bottom, b.bottom) > maxOf(a.top, b.top)
                }
            }
        ) {
            return source
        }

        val out = source.toMutableList()
        val chained = mutableSetOf<PageRegion>()
        var changed = false
        repeat(12) {
            val joins = mutableListOf<Join>()
            for ((i, p)in out.withIndex()) {
                val chain = p in chained
                if (p.width * 100 > w * (if (chain) 30 else 20) ||
                    p.width * 100 > p.height * (if (chain) 70 else 45)
                ) {
                    continue
                }
                for (j in maxOf(0, i - 1)..minOf(out.lastIndex, i + 1)) {
                    if (j == i) continue
                    val q = out[j]
                    if (q.top != p.top || q.bottom != p.bottom) continue
                    val at = if (q.right == p.left) {
                        p.left
                    } else if (q.left == p.right) {
                        p.right
                    } else {
                        continue
                    }
                    val e = evidence(w, h, gray, true, at, p.top, p.bottom)
                    if (!e.paired && e.pale >= 0.80) joins.add(Join(i, j, minOf(e.before, e.after), e.pale))
                }
            }
            val join = joins.minWithOrNull(
                compareBy<Join> {
                    it.weakness
                }.thenByDescending { it.pale }.thenBy { it.i }.thenBy { it.j },
            )
            if (join != null) {
                val p = out[join.i]
                val q = out[join.j]
                val merged = PageRegion(minOf(p.left, q.left), p.top, maxOf(p.right, q.right), p.bottom)
                out[minOf(join.i, join.j)] = merged
                out.removeAt(maxOf(join.i, join.j))
                chained.add(merged)
                changed = true
                trace?.invoke(
                    PanelDebugEvent(
                        "fragment-review",
                        merged,
                        "merge",
                        "weak seam beside an implausibly narrow aligned fragment",
                    ),
                )
                return@repeat
            }
            var absorbed = false
            for ((i, p)in out.withIndex()) {
                if (p.height * 100 > h * 5 || p.height * 100 > p.width * 22) continue
                val ids = out.indices.filter { j ->
                    val q = out[j]
                    q.top == p.bottom && q.left >= p.left && q.right <= p.right
                }
                if (ids.size !in 1..3 || ids != (i + 1..i + ids.size).toList()) continue
                val qs = ids.map { out[it] }.sortedBy { it.left }
                if (qs.first().left != p.left || qs.last().right != p.right ||
                    qs.zipWithNext().any { (a, b) -> a.right != b.left } || qs.any { it.height < p.height * 3 }
                ) {
                    continue
                }
                val sparseTop = p.top == 0 && qs.size > 1 && fraction(w, gray, p) < 0.04
                val es = qs.map { evidence(w, h, gray, false, p.bottom, it.left, it.right) }
                if (es.any { it.pale < 0.80 } || (es.any { it.paired } && !sparseTop)) continue
                for (j in ids)out[j] = out[j].copy(top = p.top)
                out.removeAt(i)
                changed = true
                absorbed = true
                trace?.invoke(
                    PanelDebugEvent(
                        "fragment-review",
                        p,
                        "absorb",
                        "shallow strip attached to exactly tiled illustrated neighbors",
                    ),
                )
                break
            }
            if (!absorbed) return if (changed) out else recoverInner(w, h, gray, out, rtl, trace)
        }
        return out
    }

    private fun recoverInner(
        w: Int,
        h: Int,
        gray: ByteArray,
        source: List<PageRegion>,
        rtl: Boolean,
        trace: ((PanelDebugEvent) -> Unit)?,
    ): List<PageRegion> {
        val out = mutableListOf<PageRegion>()
        for ((index, p)in source.withIndex()) {
            if (p.width * 100 < w * 32 || p.height * 100 < h * 25 || out.size + source.size - index >= 32) {
                out.add(p)
                continue
            }
            var best: Cut? = null
            for (vertical in listOf(false, true)) {
                val extent = if (vertical) p.width else p.height
                val span = if (vertical) p.height else p.width
                val t = span * 6 / 100
                val b = span - t
                val dark = DoubleArray(extent)
                val pale = DoubleArray(extent)
                val total = LongArray(extent + 1)
                for (c in 0 until extent) {
                    var d = 0
                    var light = 0
                    var all = 0
                    for (q in 0 until span) {
                        val v = if (vertical) {
                            ink(
                                gray,
                                w,
                                p.left + c,
                                p.top + q,
                            )
                        } else {
                            ink(gray, w, p.left + q, p.top + c)
                        }
                        if (v < 140) {
                            all++
                            if (q in t until b) d++
                        }
                        if (q in t until b && v >= 235) light++
                    }
                    dark[c] = d.toDouble() / (b - t)
                    pale[c] = light.toDouble() / (b - t)
                    total[c + 1] = total[c] + all
                }
                val minimum = maxOf(extent / 4, (if (vertical) w else h) * 15 / 100)
                for (i in minimum until extent - minimum) {
                    if (dark[i] < 0.83) continue
                    for (j in i + 5 until minOf(extent - minimum, i + maxOf(9, extent * 4 / 100))) {
                        if (j >= extent || dark[j] < 0.83) continue
                        val middle = (i + j) / 2
                        if ((middle - 1..middle + 1).any { pale[it] < 0.96 }) continue
                        val score = minOf(dark[i], dark[j])
                        if (score < 0.90 && j - i < 8) continue
                        if (total[i].toDouble() / (i.toLong() * span) < 0.08 ||
                            (total[extent] - total[j + 1]).toDouble() / ((extent - j - 1).toLong() * span) < 0.08
                        ) {
                            continue
                        }
                        val old = best
                        if (old == null || score > old.score || score == old.score && (
                                j - i > old.gap ||
                                    j - i == old.gap &&
                                    (vertical && !old.vertical || vertical == old.vertical && middle > old.at)
                                )
                        ) {
                            best = Cut(vertical, middle, score, j - i)
                        }
                    }
                }
            }
            val cut = best
            if (cut == null) {
                out.add(p)
                continue
            }
            if (cut.vertical) {
                val x = p.left + cut.at
                val a = p.copy(right = x)
                val b = p.copy(left = x)
                out.addAll(if (rtl) listOf(b, a) else listOf(a, b))
            } else {
                val y = p.top + cut.at
                out.add(p.copy(bottom = y))
                out.add(p.copy(top = y))
            }
            trace?.invoke(
                PanelDebugEvent(
                    "inner-gutter-review",
                    p,
                    "split",
                    "paired dark rails around a pale corridor; substantial artwork on both sides",
                ),
            )
        }
        return out
    }
}
