package com.example.wristreader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Holds an open DOCX archive on disk so embedded images can be decoded lazily
 * without keeping all uncompressed bitmaps in watch RAM at once.
 */
internal class DocxSession(
    private val tempFile: File,
    val document: DocxDocument,
    val baseFontSizePt: Float,
    val fallbackParagraphs: List<String>
) : Closeable {
    private val zipLock = Any()
    private var zipFile: ZipFile? = try {
        ZipFile(tempFile)
    } catch (_: Exception) {
        null
    }

    private val imageCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val missingEntries = mutableSetOf<String>()

    private fun makeCacheKey(entryPath: String, maxDimPx: Int, crop: CropRect?): String {
        val targetDim = maxDimPx.coerceIn(128, 1280)
        return buildString {
            append(entryPath)
            append('@')
            append(targetDim)
            if (crop != null) {
                append('#')
                append((crop.leftFrac * 1000).roundToInt()).append(',')
                append((crop.topFrac * 1000).roundToInt()).append(',')
                append((crop.rightFrac * 1000).roundToInt()).append(',')
                append((crop.bottomFrac * 1000).roundToInt())
            }
        }
    }

    /** Memory-only lookup safe to call inside Canvas.onDraw (never performs disk/ZIP I/O). */
    fun getCachedBitmap(entryPath: String, maxDimPx: Int, crop: CropRect?): Bitmap? {
        return imageCache.get(makeCacheKey(entryPath, maxDimPx, crop))
    }

    fun isMissing(entryPath: String, maxDimPx: Int, crop: CropRect?): Boolean {
        val key = makeCacheKey(entryPath, maxDimPx, crop)
        return synchronized(zipLock) { key in missingEntries }
    }

    /** Decodes image off the UI thread and caches it in memory. */
    fun loadBitmap(entryPath: String, maxDimPx: Int, crop: CropRect?): Bitmap? {
        val targetDim = maxDimPx.coerceIn(128, 1280)
        val cacheKey = makeCacheKey(entryPath, targetDim, crop)
        imageCache.get(cacheKey)?.let { return it }

        synchronized(zipLock) {
            imageCache.get(cacheKey)?.let { return it }
            if (cacheKey in missingEntries) return null
            val zip = zipFile ?: return null
            val entry = findZipEntry(zip, entryPath) ?: run {
                missingEntries += cacheKey
                return null
            }

            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                zip.getInputStream(entry).use { input ->
                    BitmapFactory.decodeStream(input, null, bounds)
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    missingEntries += cacheKey
                    return null
                }

                var sampleSize = 1
                while (
                    bounds.outWidth / sampleSize > targetDim * 2 ||
                    bounds.outHeight / sampleSize > targetDim * 2
                ) {
                    sampleSize *= 2
                }

                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val decoded = zip.getInputStream(entry).use { input ->
                    BitmapFactory.decodeStream(input, null, opts)
                } ?: run {
                    missingEntries += cacheKey
                    return null
                }

                val finalBitmap = if (crop != null) {
                    cropBitmap(decoded, crop)
                } else {
                    decoded
                }
                imageCache.put(cacheKey, finalBitmap)
                finalBitmap
            } catch (_: OutOfMemoryError) {
                imageCache.evictAll()
                null
            } catch (_: Exception) {
                missingEntries += cacheKey
                null
            }
        }
    }

    private fun findZipEntry(zip: ZipFile, normalizedLowerPath: String): java.util.zip.ZipEntry? {
        zip.getEntry(normalizedLowerPath)?.let { return it }
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            val norm = DocxParser.normalizeEntryName(e.name)?.lowercase(Locale.ROOT)
            if (norm == normalizedLowerPath) return e
        }
        return null
    }

    private fun cropBitmap(source: Bitmap, crop: CropRect): Bitmap {
        val x = (source.width * crop.leftFrac.coerceIn(0f, 0.9f)).roundToInt()
        val y = (source.height * crop.topFrac.coerceIn(0f, 0.9f)).roundToInt()
        val right = (source.width * (1f - crop.rightFrac.coerceIn(0f, 0.9f))).roundToInt()
        val bottom = (source.height * (1f - crop.bottomFrac.coerceIn(0f, 0.9f))).roundToInt()
        val w = (right - x).coerceAtLeast(1)
        val h = (bottom - y).coerceAtLeast(1)
        if (x == 0 && y == 0 && w == source.width && h == source.height) return source
        return try {
            val cropped = Bitmap.createBitmap(source, x, y, w, h)
            if (cropped !== source) source.recycle()
            cropped
        } catch (_: Throwable) {
            source
        }
    }

    override fun close() {
        synchronized(zipLock) {
            try {
                zipFile?.close()
            } catch (_: Exception) {
            }
            zipFile = null
            imageCache.evictAll()
        }
        tempFile.delete()
    }

    companion object {
        fun computeBaseFontSizePt(document: DocxDocument): Float {
            val histogram = mutableMapOf<Int, Int>()
            fun visitBlocks(blocks: List<DocxBlock>) {
                for (block in blocks) {
                    when (block) {
                        is DocxBlock.Paragraph -> {
                            for (item in block.items) {
                                if (item is ParagraphItem.Text && item.value.isNotBlank()) {
                                    val key = (item.style.fontSizePt * 2f).roundToInt()
                                    val count = item.value.count { !it.isWhitespace() }
                                    histogram[key] = (histogram[key] ?: 0) + count
                                }
                            }
                        }
                        is DocxBlock.Table -> {
                            for (row in block.rows) {
                                for (cell in row.cells) visitBlocks(cell.blocks)
                            }
                        }
                        DocxBlock.PageBreak -> Unit
                    }
                }
            }
            for (section in document.sections) visitBlocks(section.blocks)
            val dominantHalfPt = histogram.maxByOrNull { it.value }?.key
            return if (dominantHalfPt != null && dominantHalfPt >= 4) {
                dominantHalfPt / 2f
            } else {
                11f
            }
        }
    }
}

/**
 * A measured 2D math box modeled after OpenType MATH table constants.
 * All coordinates are relative to the left edge (x) and mathematical baseline (baselineY).
 */
internal class MathBox(
    val width: Float,
    val ascent: Float,
    val descent: Float,
    val drawFn: (canvas: Canvas, x: Float, baselineY: Float) -> Unit
) {
    val height: Float get() = ascent + descent

    fun draw(canvas: Canvas, x: Float, baselineY: Float) {
        drawFn(canvas, x, baselineY)
    }

    companion object {
        val EMPTY = MathBox(0f, 0f, 0f) { _, _, _ -> }
    }
}

/**
 * Recursive 2D layout engine for Office Math Markup Language (OMML, ECMA-376 Part 1 §22),
 * matching Microsoft Word 2021 visual proportions without external font tables.
 */
internal object OmMathLayout {
    private const val SCRIPT_SCALE = 0.70f
    private const val MIN_FONT_PX = 4f
    private const val AXIS_RATIO = 0.27f
    private const val RULE_RATIO = 0.058f

    private val UPRIGHT_FUNCTIONS = setOf(
        "sin", "cos", "tan", "tg", "cot", "ctg", "sec", "csc",
        "arcsin", "arccos", "arctan", "arctg", "arcctg",
        "sinh", "sh", "cosh", "ch", "tanh", "th", "coth", "cth",
        "ln", "lg", "log", "exp", "lim", "max", "min", "sup", "inf",
        "det", "dim", "mod", "Re", "Im", "arg", "const", "sgn", "grad", "div", "rot"
    )

    private val BINARY_OR_REL_OPS = setOf(
        '=', '+', '\u2212', '-', '\u00B1', '\u2213', '\u00D7', '\u00F7',
        '\u2248', '\u2260', '\u2264', '\u2265', '<', '>', '\u2261', '\u221D',
        '\u21D2', '\u21D4', '\u2192', '\u2190', '\u2194', '\u2208', '\u2209',
        '\u2282', '\u2283', '\u222A', '\u2229', '\u2228', '\u2227', '\u223C'
    )

    private val BREAK_CHARS = setOf('=', '+', '\u2212', '-', '\u21D2', '\u2192', '\u2248', ',')

    private fun makePaint(
        sizePx: Float,
        color: Int,
        serif: Boolean,
        bold: Boolean,
        italic: Boolean
    ): Paint {
        val base = if (serif) Typeface.SERIF else Typeface.SANS_SERIF
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        return Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx.coerceAtLeast(MIN_FONT_PX)
            this.color = color
            isSubpixelText = true
            isLinearText = true
            typeface = Typeface.create(base, style)
        }
    }

    private fun strokePaint(color: Int, strokeWidth: Float): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth.coerceAtLeast(0.8f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private fun fillPaint(color: Int): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }

    /**
     * Lays out a formula into one or more wrapped lines that fit inside [maxWidthPx].
     * Long top-level rows wrap cleanly at `=`, `+`, `−`, `⇒`, `→`, `≈`; any single chunk
     * still wider than [maxWidthPx] scales down proportionally so nothing gets clipped.
     */
    fun layoutLines(
        node: MathNode,
        fontSizePx: Float,
        color: Int,
        maxWidthPx: Float,
        display: Boolean
    ): List<MathBox> {
        val full = layoutNode(node, fontSizePx, color, display)
        if (maxWidthPx <= 0f || full.width <= maxWidthPx + 0.5f) {
            return listOf(full)
        }

        if (node is MathNode.Row && node.children.size > 1) {
            val segments = splitRowForWrapping(node.children)
            if (segments.size > 1) {
                val lines = mutableListOf<MathBox>()
                val current = mutableListOf<MathNode>()
                var currentWidth = 0f

                fun flushCurrent() {
                    if (current.isEmpty()) return
                    val lineBox = layoutNode(MathNode.Row(current.toList()), fontSizePx, color, display)
                    lines += fitToWidth(lineBox, maxWidthPx)
                    current.clear()
                    currentWidth = 0f
                }

                for (seg in segments) {
                    val segBox = layoutNode(MathNode.Row(seg), fontSizePx, color, display)
                    if (current.isNotEmpty() && currentWidth + segBox.width > maxWidthPx) {
                        flushCurrent()
                    }
                    current += seg
                    currentWidth += segBox.width
                }
                flushCurrent()
                if (lines.isNotEmpty()) return lines
            }
        }

        return listOf(fitToWidth(full, maxWidthPx))
    }

    private fun fitToWidth(box: MathBox, maxWidthPx: Float): MathBox {
        if (maxWidthPx <= 0f || box.width <= maxWidthPx + 0.5f) return box
        val scale = (maxWidthPx / box.width).coerceIn(0.32f, 1f)
        return MathBox(
            width = box.width * scale,
            ascent = box.ascent * scale,
            descent = box.descent * scale
        ) { canvas, x, baselineY ->
            canvas.save()
            canvas.translate(x, baselineY)
            canvas.scale(scale, scale)
            box.draw(canvas, 0f, 0f)
            canvas.restore()
        }
    }

    private fun splitRowForWrapping(children: List<MathNode>): List<List<MathNode>> {
        val result = mutableListOf<List<MathNode>>()
        var current = mutableListOf<MathNode>()
        for (idx in children.indices) {
            val child = children[idx]
            val startsBreak = idx > 0 && isBreakNode(child)
            if (startsBreak && current.isNotEmpty()) {
                result += current
                current = mutableListOf()
            }
            current += child
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private fun isBreakNode(node: MathNode): Boolean {
        if (node !is MathNode.Run) return false
        val trimmed = node.text.trim()
        return trimmed.isNotEmpty() && trimmed[0] in BREAK_CHARS
    }

    fun layoutNode(
        node: MathNode,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val safeEm = em.coerceAtLeast(MIN_FONT_PX)
        return when (node) {
            MathNode.Empty -> MathBox.EMPTY
            is MathNode.Row -> layoutRow(node.children, safeEm, color, display)
            is MathNode.Run -> layoutRun(node, safeEm, color)
            is MathNode.Fraction -> layoutFraction(node, safeEm, color, display)
            is MathNode.Radical -> layoutRadical(node, safeEm, color, display)
            is MathNode.Script -> layoutScript(node, safeEm, color, display)
            is MathNode.PreScript -> layoutPreScript(node, safeEm, color, display)
            is MathNode.Nary -> layoutNary(node, safeEm, color, display)
            is MathNode.Delimiter -> layoutDelimiter(node, safeEm, color, display)
            is MathNode.EquationArray -> layoutEquationArray(node, safeEm, color, display)
            is MathNode.Matrix -> layoutMatrix(node, safeEm, color, display)
            is MathNode.Accent -> layoutAccent(node, safeEm, color, display)
            is MathNode.Bar -> layoutBar(node, safeEm, color, display)
            is MathNode.GroupChr -> layoutGroupChr(node, safeEm, color, display)
            is MathNode.LimitLower -> layoutLimit(node.base, node.limit, lower = true, safeEm, color, display)
            is MathNode.LimitUpper -> layoutLimit(node.base, node.limit, lower = false, safeEm, color, display)
            is MathNode.Function -> layoutFunction(node, safeEm, color, display)
        }
    }

    private fun layoutRow(children: List<MathNode>, em: Float, color: Int, display: Boolean): MathBox {
        if (children.isEmpty()) return MathBox.EMPTY
        val boxes = children.map { layoutNode(it, em, color, display) }.filter { it.width > 0f || it.height > 0f }
        if (boxes.isEmpty()) return MathBox.EMPTY
        if (boxes.size == 1) return boxes[0]

        var totalW = 0f
        var maxAscent = 0f
        var maxDescent = 0f
        val xs = FloatArray(boxes.size)
        for (i in boxes.indices) {
            xs[i] = totalW
            totalW += boxes[i].width
            maxAscent = max(maxAscent, boxes[i].ascent)
            maxDescent = max(maxDescent, boxes[i].descent)
        }
        return MathBox(totalW, maxAscent, maxDescent) { canvas, x, baselineY ->
            for (i in boxes.indices) {
                boxes[i].draw(canvas, x + xs[i], baselineY)
            }
        }
    }

    private data class StyledPiece(
        val text: String,
        val paint: Paint,
        val width: Float,
        val padLeft: Float,
        val padRight: Float
    )

    private fun layoutRun(node: MathNode.Run, em: Float, defaultColor: Int): MathBox {
        val text = normalizeMathGlyphs(node.text)
        if (text.isEmpty()) return MathBox.EMPTY

        val color = node.color ?: defaultColor
        val uprightPaint = makePaint(em, color, serif = true, bold = node.bold, italic = false)
        val italicPaint = makePaint(em, color, serif = true, bold = node.bold, italic = true)
        val sansPaint = makePaint(em, color, serif = false, bold = node.bold, italic = node.italic ?: false)

        val pieces = mutableListOf<StyledPiece>()
        if (node.normal) {
            val w = sansPaint.measureText(text)
            pieces += StyledPiece(text, sansPaint, w, 0f, 0f)
        } else {
            // Split into contiguous upright / math-italic runs for authentic Word 2021 look.
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch in BINARY_OR_REL_OPS) {
                    val opStr = if (ch == '-') "\u2212" else ch.toString()
                    val opW = uprightPaint.measureText(opStr)
                    val pad = if (ch == '\u00B7') em * 0.08f else em * 0.16f
                    pieces += StyledPiece(opStr, uprightPaint, opW, pad, pad)
                    i++
                    continue
                }

                // Check upright math function names like sin, cos, tg, ln
                if (ch.isLetter() && isLatinAscii(ch)) {
                    var j = i
                    while (j < text.length && isLatinAscii(text[j])) j++
                    val word = text.substring(i, j)
                    val useItalic = when {
                        node.italic != null -> node.italic
                        word in UPRIGHT_FUNCTIONS -> false
                        else -> true
                    }
                    val p = if (useItalic) italicPaint else uprightPaint
                    val w = p.measureText(word)
                    val rightCorr = if (useItalic) em * 0.05f else 0f
                    pieces += StyledPiece(word, p, w, 0f, rightCorr)
                    i = j
                    continue
                }

                if (isItalicGreek(ch) && node.italic != false) {
                    val s = ch.toString()
                    val w = italicPaint.measureText(s)
                    pieces += StyledPiece(s, italicPaint, w, 0f, em * 0.03f)
                    i++
                    continue
                }

                var j = i + 1
                while (
                    j < text.length &&
                    text[j] !in BINARY_OR_REL_OPS &&
                    !isLatinAscii(text[j]) &&
                    !isItalicGreek(text[j])
                ) {
                    j++
                }
                val chunk = text.substring(i, j)
                val p = if (node.italic == true) italicPaint else if (isCyrillic(chunk)) sansPaint else uprightPaint
                val w = p.measureText(chunk)
                pieces += StyledPiece(chunk, p, w, 0f, 0f)
                i = j
            }
        }

        val fm = uprightPaint.fontMetrics
        val ascent = max(-fm.ascent, em * 0.78f)
        val descent = max(fm.descent, em * 0.22f)
        val totalW = pieces.sumOf { (it.padLeft + it.width + it.padRight).toDouble() }.toFloat()

        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            var cursor = x
            for (piece in pieces) {
                cursor += piece.padLeft
                canvas.drawText(piece.text, cursor, baselineY, piece.paint)
                cursor += piece.width + piece.padRight
            }
        }
    }

    private fun layoutFraction(
        node: MathNode.Fraction,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        if (node.type == FractionType.LIN || node.type == FractionType.SKW) {
            return layoutRow(
                listOf(node.num, MathNode.Run(" / ", normal = true), node.den),
                em,
                color,
                display = false
            )
        }

        val childScale = if (display) 0.92f else 0.80f
        val childEm = max(em * childScale, MIN_FONT_PX)
        val numBox = layoutNode(node.num, childEm, color, display = false)
        val denBox = layoutNode(node.den, childEm, color, display = false)

        val axis = em * AXIS_RATIO
        val ruleT = max(em * RULE_RATIO, 0.9f)
        val numGap = em * if (display) 0.16f else 0.11f
        val denGap = em * if (display) 0.16f else 0.11f
        val padX = em * 0.12f

        val contentW = max(numBox.width, denBox.width)
        val totalW = contentW + padX * 2f

        val numBaselineFromAxis = ruleT / 2f + numGap + numBox.descent
        val denBaselineFromAxis = ruleT / 2f + denGap + denBox.ascent

        val ascent = axis + numBaselineFromAxis + numBox.ascent
        val descent = max(0f, denBaselineFromAxis + denBox.descent - axis)

        val barPaint = strokePaint(color, ruleT)
        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            val axisY = baselineY - axis
            val numX = x + (totalW - numBox.width) / 2f
            val denX = x + (totalW - denBox.width) / 2f
            numBox.draw(canvas, numX, axisY - numBaselineFromAxis)
            if (node.type == FractionType.BAR) {
                canvas.drawLine(x + padX * 0.35f, axisY, x + totalW - padX * 0.35f, axisY, barPaint)
            }
            denBox.draw(canvas, denX, axisY + denBaselineFromAxis)
        }
    }

    private fun layoutRadical(
        node: MathNode.Radical,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val baseBox = layoutNode(node.base, em, color, display)
        val degBox = if (!node.hideDegree && node.degree != null) {
            layoutNode(node.degree, max(em * 0.56f, MIN_FONT_PX), color, display = false)
        } else {
            null
        }

        val ruleT = max(em * RULE_RATIO, 0.9f)
        val gap = em * if (display) 0.16f else 0.12f
        val extraTop = ruleT * 0.6f
        val hookW = max(em * 0.48f, min(baseBox.height * 0.34f, em * 0.85f))
        val degOverlap = if (degBox != null) max(0f, degBox.width - hookW * 0.35f) else 0f
        val rightPad = em * 0.08f

        val topAboveBaseline = baseBox.ascent + gap + ruleT + extraTop
        val bottomBelowBaseline = max(baseBox.descent, em * 0.18f)
        val totalW = degOverlap + hookW + baseBox.width + rightPad

        val stroke = strokePaint(color, ruleT)
        return MathBox(totalW, topAboveBaseline, bottomBelowBaseline) { canvas, x, baselineY ->
            val topY = baselineY - topAboveBaseline + ruleT * 0.8f
            val bottomY = baselineY + bottomBelowBaseline
            val radStartX = x + degOverlap
            val baseX = radStartX + hookW

            val path = Path().apply {
                moveTo(radStartX + hookW * 0.05f, baselineY - em * 0.18f)
                lineTo(radStartX + hookW * 0.25f, baselineY - em * 0.28f)
                lineTo(radStartX + hookW * 0.52f, bottomY)
                lineTo(baseX - hookW * 0.08f, topY)
                lineTo(baseX + baseBox.width + rightPad * 0.5f, topY)
            }
            canvas.drawPath(path, stroke)

            if (degBox != null) {
                val degX = radStartX + hookW * 0.40f - degBox.width
                val degBaseY = baselineY - max(em * 0.38f, (topAboveBaseline - bottomBelowBaseline) * 0.28f)
                degBox.draw(canvas, max(x, degX), degBaseY)
            }

            baseBox.draw(canvas, baseX, baselineY)
        }
    }

    private fun layoutScript(
        node: MathNode.Script,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val baseBox = layoutNode(node.base, em, color, display)
        val scriptEm = max(em * SCRIPT_SCALE, MIN_FONT_PX)
        val subBox = node.sub?.takeIf { it != MathNode.Empty }?.let { layoutNode(it, scriptEm, color, false) }
        val supBox = node.sup?.takeIf { it != MathNode.Empty }?.let { layoutNode(it, scriptEm, color, false) }

        val gapX = em * 0.04f
        var supShift = if (supBox != null) {
            max(em * 0.40f, baseBox.ascent - supBox.ascent * 0.45f)
        } else {
            0f
        }
        var subShift = if (subBox != null) {
            max(em * 0.22f, baseBox.descent - subBox.descent * 0.35f + em * 0.08f)
        } else {
            0f
        }

        // Prevent vertical collision between subscript and superscript.
        if (supBox != null && subBox != null) {
            val supBottom = -supShift + supBox.descent
            val subTop = subShift - subBox.ascent
            val minGap = em * 0.09f
            if (subTop - supBottom < minGap) {
                val adjust = (minGap - (subTop - supBottom)) / 2f
                supShift += adjust
                subShift += adjust
            }
        }

        val scriptW = max(subBox?.width ?: 0f, supBox?.width ?: 0f)
        val totalW = baseBox.width + (if (scriptW > 0f) gapX + scriptW else 0f)
        val ascent = max(baseBox.ascent, if (supBox != null) supShift + supBox.ascent else 0f)
        val descent = max(baseBox.descent, if (subBox != null) subShift + subBox.descent else 0f)

        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            baseBox.draw(canvas, x, baselineY)
            val sx = x + baseBox.width + gapX
            supBox?.draw(canvas, sx, baselineY - supShift)
            subBox?.draw(canvas, sx, baselineY + subShift)
        }
    }

    private fun layoutPreScript(
        node: MathNode.PreScript,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val baseBox = layoutNode(node.base, em, color, display)
        val scriptEm = max(em * SCRIPT_SCALE, MIN_FONT_PX)
        val subBox = node.sub?.takeIf { it != MathNode.Empty }?.let { layoutNode(it, scriptEm, color, false) }
        val supBox = node.sup?.takeIf { it != MathNode.Empty }?.let { layoutNode(it, scriptEm, color, false) }
        val gapX = em * 0.04f
        val scriptW = max(subBox?.width ?: 0f, supBox?.width ?: 0f)
        val supShift = max(em * 0.40f, baseBox.ascent * 0.65f)
        val subShift = max(em * 0.22f, baseBox.descent * 0.7f + em * 0.08f)

        val totalW = (if (scriptW > 0f) scriptW + gapX else 0f) + baseBox.width
        val ascent = max(baseBox.ascent, if (supBox != null) supShift + supBox.ascent else 0f)
        val descent = max(baseBox.descent, if (subBox != null) subShift + subBox.descent else 0f)

        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            supBox?.draw(canvas, x + scriptW - supBox.width, baselineY - supShift)
            subBox?.draw(canvas, x + scriptW - subBox.width, baselineY + subShift)
            baseBox.draw(canvas, x + (if (scriptW > 0f) scriptW + gapX else 0f), baselineY)
        }
    }

    private fun layoutNary(
        node: MathNode.Nary,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val limEm = max(em * 0.64f, MIN_FONT_PX)
        val subBox = node.sub?.let { layoutNode(it, limEm, color, false) }
        val supBox = node.sup?.let { layoutNode(it, limEm, color, false) }
        val bodyBox = layoutNode(node.body, em, color, display)

        val opScale = if (display) 1.55f else 1.25f
        val opBox = buildNaryOperatorBox(node.operator, em * opScale, em * AXIS_RATIO, color)
        val bodyGap = em * 0.14f

        return if (node.limLoc == LimLoc.UND_OVR) {
            val limGap = em * 0.09f
            val coreW = maxOf(opBox.width, subBox?.width ?: 0f, supBox?.width ?: 0f)
            val totalW = coreW + bodyGap + bodyBox.width

            val supTotal = if (supBox != null) limGap + supBox.height else 0f
            val subTotal = if (subBox != null) limGap + subBox.height else 0f
            val ascent = max(opBox.ascent + supTotal, bodyBox.ascent)
            val descent = max(opBox.descent + subTotal, bodyBox.descent)

            MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
                val centerX = x + coreW / 2f
                opBox.draw(canvas, centerX - opBox.width / 2f, baselineY)
                if (supBox != null) {
                    val supBaseY = baselineY - opBox.ascent - limGap - supBox.descent
                    supBox.draw(canvas, centerX - supBox.width / 2f, supBaseY)
                }
                if (subBox != null) {
                    val subBaseY = baselineY + opBox.descent + limGap + subBox.ascent
                    subBox.draw(canvas, centerX - subBox.width / 2f, subBaseY)
                }
                bodyBox.draw(canvas, x + coreW + bodyGap, baselineY)
            }
        } else {
            val limGapX = em * 0.04f
            val limW = max(subBox?.width ?: 0f, supBox?.width ?: 0f)
            val opBlockW = opBox.width + (if (limW > 0f) limGapX + limW else 0f)
            val totalW = opBlockW + bodyGap + bodyBox.width

            val supBaseYOffset = opBox.ascent - (supBox?.descent ?: 0f) * 0.2f + em * 0.06f
            val subBaseYOffset = opBox.descent - (subBox?.ascent ?: 0f) * 0.2f + em * 0.08f
            val ascent = maxOf(
                opBox.ascent,
                if (supBox != null) supBaseYOffset + supBox.ascent else 0f,
                bodyBox.ascent
            )
            val descent = maxOf(
                opBox.descent,
                if (subBox != null) subBaseYOffset + subBox.descent else 0f,
                bodyBox.descent
            )

            MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
                opBox.draw(canvas, x, baselineY)
                val lx = x + opBox.width + limGapX
                supBox?.draw(canvas, lx, baselineY - supBaseYOffset)
                subBox?.draw(canvas, lx, baselineY + subBaseYOffset)
                bodyBox.draw(canvas, x + opBlockW + bodyGap, baselineY)
            }
        }
    }

    private fun buildNaryOperatorBox(op: String, opEm: Float, axis: Float, color: Int): MathBox {
        val strokeT = max(opEm * 0.068f, 1.1f)
        val stroke = strokePaint(color, strokeT)

        return when (op) {
            "\u222B", "\u222E" -> {
                // Vector integral sign (∫ / ∮) so it never clips or misses glyphs on Wear OS.
                val w = opEm * 0.44f
                val h = opEm * 1.18f
                val ascent = axis + h / 2f
                val descent = max(0f, h / 2f - axis)
                MathBox(w, ascent, descent) { canvas, x, baselineY ->
                    val topY = baselineY - ascent + strokeT
                    val botY = baselineY + descent - strokeT
                    val midY = (topY + botY) / 2f
                    val path = Path().apply {
                        moveTo(x + w * 0.90f, topY + h * 0.05f)
                        cubicTo(
                            x + w * 0.62f, topY - h * 0.04f,
                            x + w * 0.56f, topY + h * 0.25f,
                            x + w * 0.50f, midY
                        )
                        cubicTo(
                            x + w * 0.44f, botY - h * 0.25f,
                            x + w * 0.38f, botY + h * 0.04f,
                            x + w * 0.10f, botY - h * 0.05f
                        )
                    }
                    canvas.drawPath(path, stroke)
                    val dotR = strokeT * 0.9f
                    canvas.drawCircle(x + w * 0.88f, topY + h * 0.06f, dotR, fillPaint(color))
                    canvas.drawCircle(x + w * 0.12f, botY - h * 0.06f, dotR, fillPaint(color))
                    if (op == "\u222E") {
                        canvas.drawCircle(x + w * 0.50f, midY, w * 0.28f, strokePaint(color, strokeT * 0.85f))
                    }
                }
            }
            "\u2211" -> {
                // Vector Sigma (∑)
                val w = opEm * 0.68f
                val h = opEm * 0.98f
                val ascent = axis + h / 2f
                val descent = max(0f, h / 2f - axis)
                MathBox(w, ascent, descent) { canvas, x, baselineY ->
                    val topY = baselineY - ascent + strokeT
                    val botY = baselineY + descent - strokeT
                    val midY = (topY + botY) / 2f
                    val path = Path().apply {
                        moveTo(x + w * 0.92f, topY + h * 0.14f)
                        lineTo(x + w * 0.92f, topY)
                        lineTo(x + w * 0.08f, topY)
                        lineTo(x + w * 0.58f, midY)
                        lineTo(x + w * 0.08f, botY)
                        lineTo(x + w * 0.92f, botY)
                        lineTo(x + w * 0.92f, botY - h * 0.14f)
                    }
                    canvas.drawPath(path, stroke)
                }
            }
            "\u220F" -> {
                // Vector Pi (∏)
                val w = opEm * 0.72f
                val h = opEm * 0.94f
                val ascent = axis + h / 2f
                val descent = max(0f, h / 2f - axis)
                MathBox(w, ascent, descent) { canvas, x, baselineY ->
                    val topY = baselineY - ascent + strokeT
                    val botY = baselineY + descent - strokeT
                    canvas.drawLine(x + w * 0.06f, topY, x + w * 0.94f, topY, stroke)
                    canvas.drawLine(x + w * 0.24f, topY, x + w * 0.24f, botY, stroke)
                    canvas.drawLine(x + w * 0.76f, topY, x + w * 0.76f, botY, stroke)
                    canvas.drawLine(x + w * 0.10f, botY, x + w * 0.38f, botY, stroke)
                    canvas.drawLine(x + w * 0.62f, botY, x + w * 0.90f, botY, stroke)
                }
            }
            else -> {
                val p = makePaint(opEm, color, serif = true, bold = false, italic = false)
                val w = p.measureText(op)
                val fm = p.fontMetrics
                MathBox(w, -fm.ascent, fm.descent) { canvas, x, baselineY ->
                    canvas.drawText(op, x, baselineY, p)
                }
            }
        }
    }

    private fun layoutDelimiter(
        node: MathNode.Delimiter,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val innerBoxes = node.elements.map { layoutNode(it, em, color, display) }
        val sepBox = if (node.elements.size > 1 && node.sepChr.isNotEmpty()) {
            layoutRun(MathNode.Run(node.sepChr, normal = true), em, color)
        } else {
            null
        }

        val gapX = em * 0.06f
        val contentBoxes = mutableListOf<MathBox>()
        for (i in innerBoxes.indices) {
            if (i > 0 && sepBox != null) contentBoxes += sepBox
            contentBoxes += innerBoxes[i]
        }

        val innerW = contentBoxes.sumOf { it.width.toDouble() }.toFloat() +
            max(0, contentBoxes.size - 1) * gapX
        val innerAscent = contentBoxes.maxOfOrNull { it.ascent } ?: (em * 0.75f)
        val innerDescent = contentBoxes.maxOfOrNull { it.descent } ?: (em * 0.25f)
        val targetH = if (node.grow) innerAscent + innerDescent + em * 0.12f else em * 1.15f

        val begBox = if (node.begChr.isNotEmpty()) {
            buildStretchDelimiter(node.begChr, targetH, innerAscent, innerDescent, em, color)
        } else {
            MathBox.EMPTY
        }
        val endBox = if (node.endChr.isNotEmpty()) {
            buildStretchDelimiter(node.endChr, targetH, innerAscent, innerDescent, em, color)
        } else {
            MathBox.EMPTY
        }

        val pad = em * 0.05f
        val totalW = begBox.width + (if (begBox.width > 0f) pad else 0f) + innerW +
            (if (endBox.width > 0f) pad else 0f) + endBox.width
        val ascent = maxOf(innerAscent, begBox.ascent, endBox.ascent)
        val descent = maxOf(innerDescent, begBox.descent, endBox.descent)

        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            var cursor = x
            if (begBox.width > 0f) {
                begBox.draw(canvas, cursor, baselineY)
                cursor += begBox.width + pad
            }
            for (i in contentBoxes.indices) {
                if (i > 0) cursor += gapX
                contentBoxes[i].draw(canvas, cursor, baselineY)
                cursor += contentBoxes[i].width
            }
            if (endBox.width > 0f) {
                cursor += pad
                endBox.draw(canvas, cursor, baselineY)
            }
        }
    }

    private fun buildStretchDelimiter(
        chr: String,
        targetHeight: Float,
        innerAscent: Float,
        innerDescent: Float,
        em: Float,
        color: Int
    ): MathBox {
        val h = max(targetHeight, em * 1.05f)
        val strokeT = max(em * RULE_RATIO, 0.9f)
        val stroke = strokePaint(color, strokeT)
        val axis = em * AXIS_RATIO
        val centerAboveBaseline = (innerAscent - innerDescent) / 2f
        val useCenter = if (h > em * 1.4f) centerAboveBaseline else axis
        val ascent = useCenter + h / 2f
        val descent = max(0f, h / 2f - useCenter)

        val w = when (chr) {
            "{", "}" -> min(max(em * 0.36f, h * 0.14f), em * 0.65f)
            "(", ")" -> min(max(em * 0.28f, h * 0.11f), em * 0.52f)
            "[", "]", "\u2308", "\u2309", "\u230A", "\u230B" -> min(max(em * 0.28f, h * 0.09f), em * 0.44f)
            "|", "\u2016" -> em * (if (chr == "|") 0.18f else 0.30f)
            "\u27E8", "\u27E9", "<", ">" -> min(max(em * 0.30f, h * 0.12f), em * 0.55f)
            else -> {
                val p = makePaint(em, color, serif = true, bold = false, italic = false)
                return MathBox(p.measureText(chr), innerAscent, innerDescent) { canvas, x, baselineY ->
                    canvas.drawText(chr, x, baselineY, p)
                }
            }
        }

        return MathBox(w, ascent, descent) { canvas, x, baselineY ->
            val topY = baselineY - ascent + strokeT * 0.6f
            val botY = baselineY + descent - strokeT * 0.6f
            val midY = (topY + botY) / 2f
            val path = Path()
            when (chr) {
                "(" -> {
                    path.moveTo(x + w * 0.85f, topY)
                    path.quadTo(x + w * 0.10f, midY, x + w * 0.85f, botY)
                    canvas.drawPath(path, stroke)
                }
                ")" -> {
                    path.moveTo(x + w * 0.15f, topY)
                    path.quadTo(x + w * 0.90f, midY, x + w * 0.15f, botY)
                    canvas.drawPath(path, stroke)
                }
                "[" -> {
                    path.moveTo(x + w * 0.85f, topY)
                    path.lineTo(x + w * 0.22f, topY)
                    path.lineTo(x + w * 0.22f, botY)
                    path.lineTo(x + w * 0.85f, botY)
                    canvas.drawPath(path, stroke)
                }
                "]" -> {
                    path.moveTo(x + w * 0.15f, topY)
                    path.lineTo(x + w * 0.78f, topY)
                    path.lineTo(x + w * 0.78f, botY)
                    path.lineTo(x + w * 0.15f, botY)
                    canvas.drawPath(path, stroke)
                }
                "{" -> {
                    val curl = min(w * 0.45f, h * 0.18f)
                    val spineX = x + w * 0.50f
                    path.moveTo(x + w * 0.90f, topY)
                    path.cubicTo(spineX, topY, spineX, topY + curl * 0.3f, spineX, topY + curl)
                    path.lineTo(spineX, midY - curl * 0.6f)
                    path.quadTo(spineX, midY, x + w * 0.10f, midY)
                    path.quadTo(spineX, midY, spineX, midY + curl * 0.6f)
                    path.lineTo(spineX, botY - curl)
                    path.cubicTo(spineX, botY - curl * 0.3f, spineX, botY, x + w * 0.90f, botY)
                    canvas.drawPath(path, stroke)
                }
                "}" -> {
                    val curl = min(w * 0.45f, h * 0.18f)
                    val spineX = x + w * 0.50f
                    path.moveTo(x + w * 0.10f, topY)
                    path.cubicTo(spineX, topY, spineX, topY + curl * 0.3f, spineX, topY + curl)
                    path.lineTo(spineX, midY - curl * 0.6f)
                    path.quadTo(spineX, midY, x + w * 0.90f, midY)
                    path.quadTo(spineX, midY, spineX, midY + curl * 0.6f)
                    path.lineTo(spineX, botY - curl)
                    path.cubicTo(spineX, botY - curl * 0.3f, spineX, botY, x + w * 0.10f, botY)
                    canvas.drawPath(path, stroke)
                }
                "|" -> canvas.drawLine(x + w / 2f, topY, x + w / 2f, botY, stroke)
                "\u2016" -> {
                    canvas.drawLine(x + w * 0.32f, topY, x + w * 0.32f, botY, stroke)
                    canvas.drawLine(x + w * 0.68f, topY, x + w * 0.68f, botY, stroke)
                }
                "\u27E8", "<" -> {
                    path.moveTo(x + w * 0.85f, topY)
                    path.lineTo(x + w * 0.15f, midY)
                    path.lineTo(x + w * 0.85f, botY)
                    canvas.drawPath(path, stroke)
                }
                "\u27E9", ">" -> {
                    path.moveTo(x + w * 0.15f, topY)
                    path.lineTo(x + w * 0.85f, midY)
                    path.lineTo(x + w * 0.15f, botY)
                    canvas.drawPath(path, stroke)
                }
            }
        }
    }

    private fun layoutEquationArray(
        node: MathNode.EquationArray,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        if (node.rows.isEmpty()) return MathBox.EMPTY
        val rowBoxes = node.rows.map { layoutNode(it, em, color, display) }
        val rowGap = em * 0.22f
        val maxW = rowBoxes.maxOf { it.width }
        val totalH = rowBoxes.sumOf { it.height.toDouble() }.toFloat() + rowGap * (rowBoxes.size - 1)
        val axis = em * AXIS_RATIO
        val ascent = axis + totalH / 2f
        val descent = max(0f, totalH / 2f - axis)

        return MathBox(maxW, ascent, descent) { canvas, x, baselineY ->
            var topY = baselineY - ascent
            for (row in rowBoxes) {
                row.draw(canvas, x, topY + row.ascent)
                topY += row.height + rowGap
            }
        }
    }

    private fun layoutMatrix(
        node: MathNode.Matrix,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        if (node.rows.isEmpty()) return MathBox.EMPTY
        val colCount = node.rows.maxOf { it.size }
        if (colCount == 0) return MathBox.EMPTY
        val grid = node.rows.map { row ->
            List(colCount) { c ->
                if (c < row.size) layoutNode(row[c], em * 0.9f, color, false) else MathBox.EMPTY
            }
        }
        val colGap = em * 0.55f
        val rowGap = em * 0.24f
        val colWidths = FloatArray(colCount) { c -> grid.maxOf { it[c].width } }
        val rowHeights = FloatArray(grid.size) { r -> grid[r].maxOf { it.height } }
        val rowAscents = FloatArray(grid.size) { r -> grid[r].maxOf { it.ascent } }

        val totalW = colWidths.sum() + colGap * (colCount - 1)
        val totalH = rowHeights.sum() + rowGap * (grid.size - 1)
        val axis = em * AXIS_RATIO
        val ascent = axis + totalH / 2f
        val descent = max(0f, totalH / 2f - axis)

        return MathBox(totalW, ascent, descent) { canvas, x, baselineY ->
            var topY = baselineY - ascent
            for (r in grid.indices) {
                var cx = x
                val rowBaseY = topY + rowAscents[r]
                for (c in 0 until colCount) {
                    val cell = grid[r][c]
                    cell.draw(canvas, cx + (colWidths[c] - cell.width) / 2f, rowBaseY)
                    cx += colWidths[c] + colGap
                }
                topY += rowHeights[r] + rowGap
            }
        }
    }

    private fun layoutAccent(
        node: MathNode.Accent,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val base = layoutNode(node.base, em, color, display)
        val accH = em * 0.26f
        val ruleT = max(em * RULE_RATIO, 0.9f)
        val stroke = strokePaint(color, ruleT)
        val ascent = base.ascent + accH

        return MathBox(base.width, ascent, base.descent) { canvas, x, baselineY ->
            base.draw(canvas, x, baselineY)
            val topY = baselineY - base.ascent - em * 0.10f
            val cx = x + base.width * 0.56f
            val span = max(base.width * 0.72f, em * 0.34f)
            when (node.chr) {
                "\u0307", "\u02D9", ".", "\u2022", "\u00B7" -> {
                    canvas.drawCircle(cx, topY, ruleT * 1.15f, fillPaint(color))
                }
                "\u0308", "\u00A8" -> {
                    canvas.drawCircle(cx - em * 0.11f, topY, ruleT * 1.0f, fillPaint(color))
                    canvas.drawCircle(cx + em * 0.11f, topY, ruleT * 1.0f, fillPaint(color))
                }
                "\u0304", "\u00AF", "\u203E", "_" -> {
                    canvas.drawLine(cx - span / 2f, topY, cx + span / 2f, topY, stroke)
                }
                "\u20D7", "\u2192", "\u20D1", "\u21C0" -> {
                    val x0 = cx - span / 2f
                    val x1 = cx + span / 2f
                    canvas.drawLine(x0, topY, x1, topY, stroke)
                    canvas.drawLine(x1 - em * 0.10f, topY - em * 0.08f, x1, topY, stroke)
                    canvas.drawLine(x1 - em * 0.10f, topY + em * 0.08f, x1, topY, stroke)
                }
                "\u0303", "~", "\u02DC" -> {
                    val path = Path().apply {
                        moveTo(cx - span / 2f, topY + em * 0.03f)
                        cubicTo(
                            cx - span * 0.18f, topY - em * 0.10f,
                            cx + span * 0.18f, topY + em * 0.10f,
                            cx + span / 2f, topY - em * 0.03f
                        )
                    }
                    canvas.drawPath(path, stroke)
                }
                "\u0306", "\u02D8" -> {
                    val path = Path().apply {
                        moveTo(cx - span / 2f, topY - em * 0.05f)
                        quadTo(cx, topY + em * 0.12f, cx + span / 2f, topY - em * 0.05f)
                    }
                    canvas.drawPath(path, stroke)
                }
                "\u0302", "^", "\u02C6" -> {
                    val path = Path().apply {
                        moveTo(cx - span / 2f, topY + em * 0.05f)
                        lineTo(cx, topY - em * 0.10f)
                        lineTo(cx + span / 2f, topY + em * 0.05f)
                    }
                    canvas.drawPath(path, stroke)
                }
                else -> {
                    val p = makePaint(em * 0.7f, color, serif = true, bold = false, italic = false)
                    val cw = p.measureText(node.chr)
                    canvas.drawText(node.chr, cx - cw / 2f, topY + em * 0.10f, p)
                }
            }
        }
    }

    private fun layoutBar(
        node: MathNode.Bar,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val base = layoutNode(node.base, em, color, display)
        val ruleT = max(em * RULE_RATIO, 0.9f)
        val gap = em * 0.10f
        val stroke = strokePaint(color, ruleT)

        return if (node.pos == BarPos.TOP) {
            val ascent = base.ascent + gap + ruleT
            MathBox(base.width, ascent, base.descent) { canvas, x, baselineY ->
                base.draw(canvas, x, baselineY)
                val barY = baselineY - base.ascent - gap
                canvas.drawLine(x, barY, x + base.width, barY, stroke)
            }
        } else {
            val descent = base.descent + gap + ruleT
            MathBox(base.width, base.ascent, descent) { canvas, x, baselineY ->
                base.draw(canvas, x, baselineY)
                val barY = baselineY + base.descent + gap
                canvas.drawLine(x, barY, x + base.width, barY, stroke)
            }
        }
    }

    private fun layoutGroupChr(
        node: MathNode.GroupChr,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val base = layoutNode(node.base, em, color, display)
        val ruleT = max(em * RULE_RATIO, 0.9f)
        val stroke = strokePaint(color, ruleT)
        val braceH = em * 0.24f
        val gap = em * 0.06f

        fun drawHorizBrace(canvas: Canvas, x: Float, w: Float, yTop: Float, pointDown: Boolean) {
            val midX = x + w / 2f
            val yEdge = if (pointDown) yTop else yTop + braceH
            val yTip = if (pointDown) yTop + braceH else yTop
            val yMid = (yTop + yTop + braceH) / 2f
            val curl = min(w * 0.18f, braceH * 0.9f)
            val path = Path().apply {
                moveTo(x, yEdge)
                quadTo(x, yMid, x + curl, yMid)
                lineTo(midX - curl, yMid)
                quadTo(midX, yMid, midX, yTip)
                quadTo(midX, yMid, midX + curl, yMid)
                lineTo(x + w - curl, yMid)
                quadTo(x + w, yMid, x + w, yEdge)
            }
            canvas.drawPath(path, stroke)
        }

        return if (node.pos == BarPos.TOP) {
            val ascent = base.ascent + gap + braceH
            MathBox(base.width, ascent, base.descent) { canvas, x, baselineY ->
                base.draw(canvas, x, baselineY)
                drawHorizBrace(canvas, x, base.width, baselineY - base.ascent - gap - braceH, pointDown = false)
            }
        } else {
            val descent = base.descent + gap + braceH
            MathBox(base.width, base.ascent, descent) { canvas, x, baselineY ->
                base.draw(canvas, x, baselineY)
                drawHorizBrace(canvas, x, base.width, baselineY + base.descent + gap, pointDown = true)
            }
        }
    }

    private fun layoutLimit(
        baseNode: MathNode,
        limNode: MathNode,
        lower: Boolean,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val base = layoutNode(baseNode, em, color, display)
        val lim = layoutNode(limNode, max(em * 0.64f, MIN_FONT_PX), color, false)
        val gap = em * 0.08f
        val totalW = max(base.width, lim.width)
        return if (lower) {
            val descent = base.descent + gap + lim.height
            MathBox(totalW, base.ascent, descent) { canvas, x, baselineY ->
                base.draw(canvas, x + (totalW - base.width) / 2f, baselineY)
                lim.draw(canvas, x + (totalW - lim.width) / 2f, baselineY + base.descent + gap + lim.ascent)
            }
        } else {
            val ascent = base.ascent + gap + lim.height
            MathBox(totalW, ascent, base.descent) { canvas, x, baselineY ->
                base.draw(canvas, x + (totalW - base.width) / 2f, baselineY)
                lim.draw(canvas, x + (totalW - lim.width) / 2f, baselineY - base.ascent - gap - lim.descent)
            }
        }
    }

    private fun layoutFunction(
        node: MathNode.Function,
        em: Float,
        color: Int,
        display: Boolean
    ): MathBox {
        val normalizedName = when (node.name) {
            is MathNode.Run -> node.name.copy(normal = false, italic = false)
            else -> node.name
        }
        val nameBox = layoutNode(normalizedName, em, color, false)
        val argBox = layoutNode(node.arg, em, color, display)
        val gap = em * 0.12f
        val totalW = nameBox.width + gap + argBox.width
        return MathBox(totalW, max(nameBox.ascent, argBox.ascent), max(nameBox.descent, argBox.descent)) { canvas, x, baselineY ->
            nameBox.draw(canvas, x, baselineY)
            argBox.draw(canvas, x + nameBox.width + gap, baselineY)
        }
    }

    private fun normalizeMathGlyphs(raw: String): String =
        raw.replace('\u00A0', ' ')

    private fun isLatinAscii(ch: Char): Boolean = (ch in 'a'..'z') || (ch in 'A'..'Z')

    private fun isItalicGreek(ch: Char): Boolean = ch in '\u03B1'..'\u03C9' || ch in '\u03D1'..'\u03F5'

    private fun isCyrillic(s: String): Boolean = s.any { it in '\u0400'..'\u04FF' }
}

internal data class ImageRequestSpec(
    val entryPath: String,
    val maxDimPx: Int,
    val crop: CropRect?
)

/**
 * Single-column flowing layout for one DOCX paragraph (text runs, inline/display OMML formulas,
 * and embedded images) rendered directly on an Android Canvas with zero disk I/O and minimal
 * allocations during draw to prevent watch flickering.
 */
internal class ParagraphFlowLayout(
    val heightPx: Float,
    val shadingColor: Int?,
    val borderTop: BorderSpec?,
    val borderBottom: BorderSpec?,
    val borderLeft: BorderSpec?,
    val borderRight: BorderSpec?,
    val borderScalePxPerPt: Float,
    private val elements: List<PlacedElement>,
    private val drawDecorations: (Canvas, Float) -> Unit
) {
    sealed class PlacedElement(val x: Float, val baselineY: Float) {
        class TextRun(
            x: Float,
            baselineY: Float,
            val text: String,
            val paint: Paint,
            val width: Float,
            val underline: Boolean,
            val strikethrough: Boolean,
            val highlightColor: Int?,
            val ascent: Float,
            val descent: Float
        ) : PlacedElement(x, baselineY)

        class MathItem(
            x: Float,
            baselineY: Float,
            val box: MathBox
        ) : PlacedElement(x, baselineY)

        class ImageItem(
            x: Float,
            val topY: Float,
            val width: Float,
            val height: Float,
            val entryPath: String,
            val crop: CropRect?
        ) : PlacedElement(x, topY + height) {
            val maxDimPx: Int = max(width, height).roundToInt().coerceIn(128, 768)
            val dst = RectF(x, topY, x + width, topY + height)
        }
    }

    val imageRequests: List<ImageRequestSpec> = elements
        .filterIsInstance<PlacedElement.ImageItem>()
        .map { ImageRequestSpec(it.entryPath, it.maxDimPx, it.crop) }

    val hasImages: Boolean get() = imageRequests.isNotEmpty()

    fun findImageAt(xPx: Float, yPx: Float): PlacedElement.ImageItem? {
        for (i in elements.lastIndex downTo 0) {
            val el = elements[i]
            if (el is PlacedElement.ImageItem && el.dst.contains(xPx, yPx)) {
                return el
            }
        }
        return null
    }

    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val hlPaint = Paint().apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val srcRect = Rect()
    private val placeholderFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(240, 242, 246)
        style = Paint.Style.FILL
    }
    private val placeholderBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(180, 188, 198)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val placeholderText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(100, 110, 120)
        textSize = 16f
        textAlign = Paint.Align.CENTER
    }

    fun draw(canvas: Canvas, widthPx: Float, session: DocxSession) {
        if (shadingColor != null) {
            bgPaint.color = shadingColor
            canvas.drawRect(0f, 0f, widthPx, heightPx, bgPaint)
        }
        drawDecorations(canvas, widthPx)

        for (el in elements) {
            when (el) {
                is PlacedElement.TextRun -> {
                    if (el.highlightColor != null) {
                        hlPaint.color = el.highlightColor
                        canvas.drawRect(el.x, el.baselineY - el.ascent, el.x + el.width, el.baselineY + el.descent, hlPaint)
                    }
                    canvas.drawText(el.text, el.x, el.baselineY, el.paint)
                    if (el.underline) {
                        linePaint.color = el.paint.color
                        linePaint.strokeWidth = max(el.paint.textSize * 0.06f, 1f)
                        val uy = el.baselineY + el.descent * 0.35f
                        canvas.drawLine(el.x, uy, el.x + el.width, uy, linePaint)
                    }
                    if (el.strikethrough) {
                        linePaint.color = el.paint.color
                        linePaint.strokeWidth = max(el.paint.textSize * 0.06f, 1f)
                        val sy = el.baselineY - el.ascent * 0.35f
                        canvas.drawLine(el.x, sy, el.x + el.width, sy, linePaint)
                    }
                }
                is PlacedElement.MathItem -> el.box.draw(canvas, el.x, el.baselineY)
                is PlacedElement.ImageItem -> {
                    val bitmap = session.getCachedBitmap(el.entryPath, el.maxDimPx, el.crop)
                    if (bitmap != null && !bitmap.isRecycled) {
                        srcRect.set(0, 0, bitmap.width, bitmap.height)
                        canvas.drawBitmap(bitmap, srcRect, el.dst, bitmapPaint)
                    } else {
                        canvas.drawRect(el.dst, placeholderFill)
                        canvas.drawRect(el.dst, placeholderBorder)
                        val label = if (session.isMissing(el.entryPath, el.maxDimPx, el.crop)) {
                            "Изображение"
                        } else {
                            "…"
                        }
                        canvas.drawText(label, el.dst.centerX(), el.dst.centerY() + 5f, placeholderText)
                    }
                }
            }
        }
    }

    companion object {
        private sealed class FlowToken(val width: Float, val ascent: Float, val descent: Float) {
            class Text(
                val text: String,
                val paint: Paint,
                width: Float,
                ascent: Float,
                descent: Float,
                val style: RunStyle,
                val isWhitespace: Boolean
            ) : FlowToken(width, ascent, descent)

            class Math(
                val box: MathBox,
                val display: Boolean
            ) : FlowToken(box.width, box.ascent, box.descent)

            class Img(
                val item: ParagraphItem.Image,
                width: Float,
                val height: Float,
                val centeredBlock: Boolean
            ) : FlowToken(width, height, 0f)

            data object LineBreak : FlowToken(0f, 0f, 0f)
        }

        fun layout(
            paragraph: DocxBlock.Paragraph,
            maxWidthPx: Float,
            userFontSizePx: Float,
            baseFontSizePt: Float,
            density: Float
        ): ParagraphFlowLayout {
            val safeWidth = maxWidthPx.coerceAtLeast(60f)
            val fontScale = (userFontSizePx / baseFontSizePt.coerceAtLeast(4f)).coerceIn(0.6f, 6f)
            val padY = if (paragraph.props.shadingColor != null) 4f * density else 1f * density
            val padX = if (paragraph.props.shadingColor != null) 5f * density else 0f
            val innerWidth = (safeWidth - padX * 2f).coerceAtLeast(40f)

            val tokens = mutableListOf<FlowToken>()
            if (!paragraph.props.listPrefix.isNullOrEmpty()) {
                val firstStyle = paragraph.items.firstOrNull()?.let {
                    when (it) {
                        is ParagraphItem.Text -> it.style
                        is ParagraphItem.Math -> it.style
                        is ParagraphItem.Tab -> it.style
                        is ParagraphItem.LineBreak -> it.style
                        else -> RunStyle(fontSizePt = baseFontSizePt)
                    }
                } ?: RunStyle(fontSizePt = baseFontSizePt)
                val p = makeRunPaint(firstStyle, fontScale, userFontSizePx)
                val fm = p.fontMetrics
                val pref = paragraph.props.listPrefix
                tokens += FlowToken.Text(pref, p, p.measureText(pref), -fm.ascent, fm.descent, firstStyle, false)
            }

            for (item in paragraph.items) {
                when (item) {
                    is ParagraphItem.Text -> {
                        val p = makeRunPaint(item.style, fontScale, userFontSizePx)
                        val fm = p.fontMetrics
                        val asc = -fm.ascent
                        val desc = fm.descent
                        // Tokenize by words and whitespace so long paragraphs wrap smoothly on watches.
                        var idx = 0
                        val s = item.value.replace('\u00A0', ' ')
                        while (idx < s.length) {
                            val ws = s[idx].isWhitespace()
                            var end = idx + 1
                            while (end < s.length && s[end].isWhitespace() == ws) end++
                            val piece = s.substring(idx, end)
                            val w = p.measureText(piece)
                            if (!ws && w > innerWidth) {
                                // Break very long single word into chunks that fit.
                                var startC = 0
                                while (startC < piece.length) {
                                    val count = p.breakText(piece, startC, piece.length, true, innerWidth, null)
                                        .coerceAtLeast(1)
                                    val sub = piece.substring(startC, startC + count)
                                    tokens += FlowToken.Text(sub, p, p.measureText(sub), asc, desc, item.style, false)
                                    startC += count
                                }
                            } else {
                                tokens += FlowToken.Text(piece, p, w, asc, desc, item.style, ws)
                            }
                            idx = end
                        }
                    }
                    is ParagraphItem.Tab -> {
                        val p = makeRunPaint(item.style, fontScale, userFontSizePx)
                        val fm = p.fontMetrics
                        val space = "  "
                        tokens += FlowToken.Text(space, p, p.measureText(space), -fm.ascent, fm.descent, item.style, true)
                    }
                    is ParagraphItem.LineBreak -> tokens += FlowToken.LineBreak
                    is ParagraphItem.Math -> {
                        val mathEm = scaledRunSizePx(item.style.fontSizePt, fontScale, userFontSizePx)
                        val color = item.style.color
                        val lines = OmMathLayout.layoutLines(
                            node = item.node,
                            fontSizePx = mathEm,
                            color = color,
                            maxWidthPx = innerWidth,
                            display = item.display
                        )
                        if (item.display) {
                            for (lineBox in lines) {
                                tokens += FlowToken.Math(lineBox, display = true)
                            }
                        } else {
                            for (i in lines.indices) {
                                if (i > 0) tokens += FlowToken.LineBreak
                                tokens += FlowToken.Math(lines[i], display = false)
                            }
                        }
                    }
                    is ParagraphItem.Image -> {
                        val aspect = if (item.widthPt > 0f && item.heightPt > 0f) {
                            item.heightPt / item.widthPt
                        } else {
                            0.75f
                        }
                        val rawW = item.widthPt * density * 1.15f
                        val isSmallInline = rawW < innerWidth * 0.35f && item.heightPt < 28f && !item.isBlock
                        val drawW = if (isSmallInline) rawW.coerceAtLeast(14f * density) else min(max(rawW, innerWidth * 0.85f), innerWidth)
                        val drawH = (drawW * aspect).coerceIn(12f * density, 520f * density)
                        tokens += FlowToken.Img(
                            item = item,
                            width = drawW,
                            height = drawH,
                            centeredBlock = !isSmallInline
                        )
                    }
                    ParagraphItem.PageBreak, ParagraphItem.ColumnBreak -> Unit
                }
            }

            // Pack tokens into lines.
            data class Line(
                val tokens: MutableList<FlowToken> = mutableListOf(),
                var width: Float = 0f,
                var ascent: Float = 0f,
                var descent: Float = 0f,
                var isDisplayOrCentered: Boolean = false
            )

            val lines = mutableListOf<Line>()
            var current = Line()

            fun trimTrailingWhitespace(line: Line) {
                while (line.tokens.isNotEmpty()) {
                    val last = line.tokens.last()
                    if (last is FlowToken.Text && last.isWhitespace) {
                        line.width -= last.width
                        line.tokens.removeAt(line.tokens.lastIndex)
                    } else {
                        break
                    }
                }
            }

            fun commitLine() {
                trimTrailingWhitespace(current)
                if (current.tokens.isNotEmpty()) {
                    lines += current
                }
                current = Line()
            }

            for (tok in tokens) {
                when (tok) {
                    FlowToken.LineBreak -> commitLine()
                    is FlowToken.Math -> {
                        if (tok.display) {
                            commitLine()
                            lines += Line(
                                tokens = mutableListOf(tok),
                                width = tok.width,
                                ascent = tok.ascent + 3f * density,
                                descent = tok.descent + 3f * density,
                                isDisplayOrCentered = true
                            )
                        } else {
                            if (current.tokens.isNotEmpty() && current.width + tok.width > innerWidth) {
                                commitLine()
                            }
                            current.tokens += tok
                            current.width += tok.width
                            current.ascent = max(current.ascent, tok.ascent)
                            current.descent = max(current.descent, tok.descent)
                        }
                    }
                    is FlowToken.Img -> {
                        if (tok.centeredBlock) {
                            commitLine()
                            lines += Line(
                                tokens = mutableListOf(tok),
                                width = tok.width,
                                ascent = tok.ascent + 2f * density,
                                descent = 2f * density,
                                isDisplayOrCentered = true
                            )
                        } else {
                            if (current.tokens.isNotEmpty() && current.width + tok.width > innerWidth) {
                                commitLine()
                            }
                            current.tokens += tok
                            current.width += tok.width
                            current.ascent = max(current.ascent, tok.ascent)
                            current.descent = max(current.descent, tok.descent)
                        }
                    }
                    is FlowToken.Text -> {
                        if (tok.isWhitespace && current.tokens.isEmpty()) continue
                        if (!tok.isWhitespace && current.tokens.isNotEmpty() && current.width + tok.width > innerWidth) {
                            commitLine()
                        }
                        if (tok.isWhitespace && current.tokens.isEmpty()) continue
                        current.tokens += tok
                        current.width += tok.width
                        current.ascent = max(current.ascent, tok.ascent)
                        current.descent = max(current.descent, tok.descent)
                    }
                }
            }
            commitLine()

            val lineGapFactor = (paragraph.props.lineSpacingFactor - 1f).coerceIn(0.08f, 0.55f)
            val placed = mutableListOf<PlacedElement>()
            var y = padY

            for (i in lines.indices) {
                val line = lines[i]
                val lineStartX = padX + when {
                    line.isDisplayOrCentered || paragraph.props.alignment == TextAlignMode.CENTER ->
                        ((innerWidth - line.width) / 2f).coerceAtLeast(0f)
                    paragraph.props.alignment == TextAlignMode.RIGHT ->
                        (innerWidth - line.width).coerceAtLeast(0f)
                    else -> 0f
                }

                val baselineY = y + line.ascent
                var cursorX = lineStartX
                for (tok in line.tokens) {
                    when (tok) {
                        is FlowToken.Text -> {
                            placed += PlacedElement.TextRun(
                                x = cursorX,
                                baselineY = baselineY,
                                text = tok.text,
                                paint = tok.paint,
                                width = tok.width,
                                underline = tok.style.underline,
                                strikethrough = tok.style.strikethrough,
                                highlightColor = tok.style.highlightColor,
                                ascent = tok.ascent,
                                descent = tok.descent
                            )
                            cursorX += tok.width
                        }
                        is FlowToken.Math -> {
                            placed += PlacedElement.MathItem(cursorX, baselineY, tok.box)
                            cursorX += tok.width
                        }
                        is FlowToken.Img -> {
                            val topY = baselineY - tok.height
                            placed += PlacedElement.ImageItem(
                                x = cursorX,
                                topY = topY,
                                width = tok.width,
                                height = tok.height,
                                entryPath = tok.item.entryPath,
                                crop = tok.item.crop
                            )
                            cursorX += tok.width
                        }
                        FlowToken.LineBreak -> Unit
                    }
                }

                val lineHeight = line.ascent + line.descent
                val extraGap = if (i < lines.lastIndex) lineHeight * lineGapFactor else 0f
                y += lineHeight + extraGap
            }

            val totalHeight = (y + padY).coerceAtLeast(if (lines.isEmpty()) 0f else userFontSizePx * 0.6f)
            val bScale = density * 0.85f
            val pProps = paragraph.props
            val topBorderPaint = pProps.borderTop?.let { b ->
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = b.color
                    strokeWidth = max(b.widthPt * bScale, 1f)
                }
            }
            val bottomBorderPaint = pProps.borderBottom?.let { b ->
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = b.color
                    strokeWidth = max(b.widthPt * bScale, 1f)
                }
            }
            val leftBorderPaint = pProps.borderLeft?.let { b ->
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = b.color
                    strokeWidth = max(b.widthPt * bScale, 1f)
                }
            }
            val rightBorderPaint = pProps.borderRight?.let { b ->
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = b.color
                    strokeWidth = max(b.widthPt * bScale, 1f)
                }
            }
            val drawDecorations: (Canvas, Float) -> Unit = { canvas, widthPx ->
                topBorderPaint?.let { bp ->
                    canvas.drawLine(0f, bp.strokeWidth / 2f, widthPx, bp.strokeWidth / 2f, bp)
                }
                bottomBorderPaint?.let { bp ->
                    val by = totalHeight - bp.strokeWidth / 2f
                    canvas.drawLine(0f, by, widthPx, by, bp)
                }
                leftBorderPaint?.let { bp ->
                    canvas.drawLine(bp.strokeWidth / 2f, 0f, bp.strokeWidth / 2f, totalHeight, bp)
                }
                rightBorderPaint?.let { bp ->
                    val rx = widthPx - bp.strokeWidth / 2f
                    canvas.drawLine(rx, 0f, rx, totalHeight, bp)
                }
            }

            return ParagraphFlowLayout(
                heightPx = totalHeight,
                shadingColor = pProps.shadingColor,
                borderTop = pProps.borderTop,
                borderBottom = pProps.borderBottom,
                borderLeft = pProps.borderLeft,
                borderRight = pProps.borderRight,
                borderScalePxPerPt = bScale,
                elements = placed,
                drawDecorations = drawDecorations
            )
        }

        private fun scaledRunSizePx(fontSizePt: Float, fontScale: Float, userFontSizePx: Float): Float {
            val minSize = min(userFontSizePx * 0.72f, userFontSizePx)
            val maxSize = userFontSizePx * 1.65f
            return (fontSizePt * fontScale).coerceIn(minSize, maxSize)
        }

        private fun makeRunPaint(style: RunStyle, fontScale: Float, userFontSizePx: Float): Paint {
            val basePx = scaledRunSizePx(style.fontSizePt, fontScale, userFontSizePx)
            val sizePx = if (style.vertAlign != VertAlign.BASELINE) basePx * 0.72f else basePx
            val family = if (style.monospace) Typeface.MONOSPACE else Typeface.SANS_SERIF
            val tfStyle = when {
                style.bold && style.italic -> Typeface.BOLD_ITALIC
                style.bold -> Typeface.BOLD
                style.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            return Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = sizePx.coerceAtLeast(4f)
                color = style.color
                isSubpixelText = true
                isLinearText = true
                typeface = Typeface.create(family, tfStyle)
            }
        }
    }
}
