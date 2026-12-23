package com.example.wristreader

import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal object DocxRichParser {
    private const val MAX_XML_BYTES = DocxParser.MAX_XML_BYTES
    private const val MAX_AUX_XML_BYTES = 4 * 1024 * 1024
    private const val EMU_PER_PT = 12_700f
    private const val TWIPS_PER_PT = 20f

    private const val NS_WORD_TRANSITIONAL =
        "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val NS_WORD_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main"
    private const val NS_MATH_TRANSITIONAL =
        "http://schemas.openxmlformats.org/officeDocument/2006/math"
    private const val NS_MATH_STRICT = "http://purl.oclc.org/ooxml/officeDocument/math"
    private const val NS_MARKUP_COMPAT =
        "http://schemas.openxmlformats.org/markup-compatibility/2006"

    private val WORD_DOCUMENT_REGEX = Regex("^word/document\\d*\\.xml$")
    private val NUMBER_REGEX = Regex("\\d+")
    private val CSS_DIM_REGEX = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(pt|px|in|cm|mm)?", RegexOption.IGNORE_CASE)

    private class BoundedInputStream(
        input: InputStream,
        private val limitBytes: Int
    ) : FilterInputStream(input) {
        private var readTotal = 0

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) {
                readTotal++
                if (readTotal > limitBytes) {
                    throw DocxFormatException("DOCX слишком большой для часов")
                }
            }
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) {
                readTotal += count
                if (readTotal > limitBytes) {
                    throw DocxFormatException("DOCX слишком большой для часов")
                }
            }
            return count
        }
    }

    private data class PartialRunStyle(
        var fontSizePt: Float? = null,
        var bold: Boolean? = null,
        var italic: Boolean? = null,
        var underline: Boolean? = null,
        var strikethrough: Boolean? = null,
        var color: Int? = null,
        var highlightColor: Int? = null,
        var vertAlign: VertAlign? = null,
        var monospace: Boolean? = null,
        var runStyleId: String? = null
    ) {
        fun mergeOnto(base: PartialRunStyle): PartialRunStyle = PartialRunStyle(
            fontSizePt = fontSizePt ?: base.fontSizePt,
            bold = bold ?: base.bold,
            italic = italic ?: base.italic,
            underline = underline ?: base.underline,
            strikethrough = strikethrough ?: base.strikethrough,
            color = color ?: base.color,
            highlightColor = highlightColor ?: base.highlightColor,
            vertAlign = vertAlign ?: base.vertAlign,
            monospace = monospace ?: base.monospace
        )

        fun toRunStyle(): RunStyle = RunStyle(
            fontSizePt = (fontSizePt ?: 11f).coerceIn(1f, 200f),
            bold = bold ?: false,
            italic = italic ?: false,
            underline = underline ?: false,
            strikethrough = strikethrough ?: false,
            color = color ?: 0xFF000000.toInt(),
            highlightColor = highlightColor,
            vertAlign = vertAlign ?: VertAlign.BASELINE,
            monospace = monospace ?: false
        )
    }

    private data class PartialParagraphProps(
        var alignment: TextAlignMode? = null,
        var spaceBeforePt: Float? = null,
        var spaceAfterPt: Float? = null,
        var lineSpacingFactor: Float? = null,
        var lineSpacingExactPt: Float? = null,
        var lineSpacingAtLeastPt: Float? = null,
        var indentLeftPt: Float? = null,
        var indentRightPt: Float? = null,
        var firstLineIndentPt: Float? = null,
        var shadingColor: Int? = null,
        var borderTop: BorderSpec? = null,
        var borderBottom: BorderSpec? = null,
        var borderLeft: BorderSpec? = null,
        var borderRight: BorderSpec? = null,
        var keepNext: Boolean? = null,
        var pageBreakBefore: Boolean? = null,
        var paragraphStyleId: String? = null,
        var numId: Int? = null,
        var ilvl: Int? = null
    ) {
        fun mergeOnto(base: PartialParagraphProps): PartialParagraphProps = PartialParagraphProps(
            alignment = alignment ?: base.alignment,
            spaceBeforePt = spaceBeforePt ?: base.spaceBeforePt,
            spaceAfterPt = spaceAfterPt ?: base.spaceAfterPt,
            lineSpacingFactor = lineSpacingFactor ?: base.lineSpacingFactor,
            lineSpacingExactPt = if (lineSpacingFactor != null || lineSpacingExactPt != null || lineSpacingAtLeastPt != null) {
                lineSpacingExactPt
            } else {
                base.lineSpacingExactPt
            },
            lineSpacingAtLeastPt = if (lineSpacingFactor != null || lineSpacingExactPt != null || lineSpacingAtLeastPt != null) {
                lineSpacingAtLeastPt
            } else {
                base.lineSpacingAtLeastPt
            },
            indentLeftPt = indentLeftPt ?: base.indentLeftPt,
            indentRightPt = indentRightPt ?: base.indentRightPt,
            firstLineIndentPt = firstLineIndentPt ?: base.firstLineIndentPt,
            shadingColor = shadingColor ?: base.shadingColor,
            borderTop = borderTop ?: base.borderTop,
            borderBottom = borderBottom ?: base.borderBottom,
            borderLeft = borderLeft ?: base.borderLeft,
            borderRight = borderRight ?: base.borderRight,
            keepNext = keepNext ?: base.keepNext,
            pageBreakBefore = pageBreakBefore ?: base.pageBreakBefore,
            paragraphStyleId = paragraphStyleId ?: base.paragraphStyleId,
            numId = numId ?: base.numId,
            ilvl = ilvl ?: base.ilvl
        )

        fun toParagraphProps(listPrefix: String?): ParagraphProps = ParagraphProps(
            alignment = alignment ?: TextAlignMode.LEFT,
            spaceBeforePt = (spaceBeforePt ?: 0f).coerceAtLeast(0f),
            spaceAfterPt = (spaceAfterPt ?: 0f).coerceAtLeast(0f),
            lineSpacingFactor = (lineSpacingFactor ?: 1.08f).coerceIn(0.6f, 4f),
            lineSpacingExactPt = lineSpacingExactPt,
            lineSpacingAtLeastPt = lineSpacingAtLeastPt,
            indentLeftPt = (indentLeftPt ?: 0f).coerceAtLeast(0f),
            indentRightPt = (indentRightPt ?: 0f).coerceAtLeast(0f),
            firstLineIndentPt = firstLineIndentPt ?: 0f,
            shadingColor = shadingColor,
            borderTop = borderTop,
            borderBottom = borderBottom,
            borderLeft = borderLeft,
            borderRight = borderRight,
            keepNext = keepNext ?: false,
            listPrefix = listPrefix
        )
    }

    private data class StyleDef(
        val id: String,
        val type: String,
        val isDefault: Boolean,
        val basedOn: String?,
        val pPr: PartialParagraphProps = PartialParagraphProps(),
        val rPr: PartialRunStyle = PartialRunStyle()
    )

    private class StylesCatalog(
        val docDefaultPPr: PartialParagraphProps,
        val docDefaultRPr: PartialRunStyle,
        val stylesById: Map<String, StyleDef>
    ) {
        private val defaultParagraphStyleId =
            stylesById.values.firstOrNull { it.type == "paragraph" && it.isDefault }?.id

        fun resolveParagraphStyle(styleId: String?): PartialParagraphProps {
            var acc = docDefaultPPr
            val targetId = styleId ?: defaultParagraphStyleId ?: return acc
            for (style in chain(targetId)) {
                acc = style.pPr.mergeOnto(acc)
            }
            return acc
        }

        fun resolveParagraphRunStyle(styleId: String?): PartialRunStyle {
            var acc = docDefaultRPr
            val targetId = styleId ?: defaultParagraphStyleId ?: return acc
            for (style in chain(targetId)) {
                acc = style.rPr.mergeOnto(acc)
            }
            return acc
        }

        fun resolveRunStyle(styleId: String?, base: PartialRunStyle): PartialRunStyle {
            if (styleId == null) return base
            var acc = base
            for (style in chain(styleId)) {
                acc = style.rPr.mergeOnto(acc)
            }
            return acc
        }

        private fun chain(startId: String): List<StyleDef> {
            val result = mutableListOf<StyleDef>()
            val seen = mutableSetOf<String>()
            var current: String? = startId
            while (current != null && seen.add(current)) {
                val def = stylesById[current] ?: break
                result.add(def)
                current = def.basedOn
            }
            result.reverse()
            return result
        }
    }

    private data class NumberLevel(
        val numFmt: String,
        val lvlText: String,
        val start: Int
    )

    private class NumberingCatalog(
        private val numToAbstract: Map<Int, Int>,
        private val abstractLevels: Map<Int, Map<Int, NumberLevel>>
    ) {
        private val counters = mutableMapOf<Pair<Int, Int>, Int>()

        fun nextPrefix(numId: Int?, ilvl: Int?): String? {
            if (numId == null || numId <= 0) return null
            val levelIdx = (ilvl ?: 0).coerceAtLeast(0)
            val absId = numToAbstract[numId] ?: return "• "
            val lvl = abstractLevels[absId]?.get(levelIdx) ?: return "• "

            if (lvl.numFmt.equals("bullet", ignoreCase = true)) {
                val ch = when {
                    lvl.lvlText.isBlank() -> "•"
                    lvl.lvlText == "\uF0B7" || lvl.lvlText == "\u2022" -> "•"
                    lvl.lvlText == "\uF0A7" -> "▪"
                    lvl.lvlText == "o" || lvl.lvlText == "\uF06F" -> "◦"
                    lvl.lvlText == "\uF0D8" -> "▸"
                    lvl.lvlText == "-" || lvl.lvlText == "–" -> "–"
                    lvl.lvlText.any { it.code in 0xE000..0xF8FF } -> "•"
                    else -> lvl.lvlText.trim()
                }
                return "$ch "
            }

            if (lvl.numFmt.equals("none", ignoreCase = true)) return null

            val key = numId to levelIdx
            val next = (counters[key]?.plus(1)) ?: lvl.start
            counters[key] = next
            // Reset deeper levels when a higher level increments.
            val deeperKeys = counters.keys.filter { it.first == numId && it.second > levelIdx }
            for (k in deeperKeys) counters.remove(k)

            val formatted = formatCounter(next, lvl.numFmt)
            val pattern = if (lvl.lvlText.isBlank()) "%1." else lvl.lvlText
            return pattern.replace("%${levelIdx + 1}", formatted)
                .replace(Regex("%\\d+"), "")
                .trimEnd() + " "
        }

        private fun formatCounter(n: Int, fmt: String): String = when (fmt.lowercase(Locale.ROOT)) {
            "lowerletter" -> ('a' + ((n - 1).coerceAtLeast(0) % 26)).toString()
            "upperletter" -> ('A' + ((n - 1).coerceAtLeast(0) % 26)).toString()
            "lowerroman" -> toRoman(n).lowercase(Locale.ROOT)
            "upperroman" -> toRoman(n)
            "russianlower" -> "абвгдежзиклмнопрстуфхцчшщэюя".let { alpha ->
                alpha[(n - 1).coerceAtLeast(0) % alpha.length].toString()
            }
            "russianupper" -> "АБВГДЕЖЗИКЛМНОПРСТУФХЦЧШЩЭЮЯ".let { alpha ->
                alpha[(n - 1).coerceAtLeast(0) % alpha.length].toString()
            }
            else -> n.toString()
        }

        private fun toRoman(value: Int): String {
            if (value <= 0) return value.toString()
            val pairs = listOf(
                1000 to "M", 900 to "CM", 500 to "D", 400 to "CD",
                100 to "C", 90 to "XC", 50 to "L", 40 to "XL",
                10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"
            )
            var rem = value
            val sb = StringBuilder()
            for ((num, sym) in pairs) {
                while (rem >= num) {
                    sb.append(sym)
                    rem -= num
                }
            }
            return sb.toString()
        }
    }

    fun parse(file: File, parserFactory: () -> XmlPullParser): DocxDocument {
        ZipFile(file).use { zip ->
            return parse(zip, parserFactory)
        }
    }

    fun parse(zip: ZipFile, parserFactory: () -> XmlPullParser): DocxDocument {
        val entries = linkedMapOf<String, ZipEntry>()
        val enumeration = zip.entries()
        while (enumeration.hasMoreElements()) {
            val entry = enumeration.nextElement()
            if (entry.isDirectory) continue
            val normalized = DocxParser.normalizeEntryName(entry.name) ?: continue
            entries.putIfAbsent(normalized.lowercase(Locale.ROOT), entry)
        }

        val mainEntry = resolveMainEntry(zip, entries, parserFactory)
            ?: throw DocxFormatException("В DOCX не найден основной текст")

        val mainDir = mainEntry.substringBeforeLast('/', "")
        val mainFile = mainEntry.substringAfterLast('/')
        val mainRelsPath = if (mainDir.isEmpty()) {
            "_rels/$mainFile.rels"
        } else {
            "$mainDir/_rels/$mainFile.rels"
        }.lowercase(Locale.ROOT)

        val relsMap = entries[mainRelsPath]?.let { relsEntry ->
            zip.getInputStream(relsEntry).use { stream ->
                parseRelationships(stream, mainDir, parserFactory)
            }
        } ?: emptyMap()

        val themeColors = entries["word/theme/theme1.xml"]?.let { themeEntry ->
            zip.getInputStream(themeEntry).use { stream ->
                parseThemeColors(stream, parserFactory)
            }
        } ?: emptyMap()

        val styles = entries["word/styles.xml"]?.let { stylesEntry ->
            zip.getInputStream(stylesEntry).use { stream ->
                parseStyles(stream, themeColors, parserFactory)
            }
        } ?: StylesCatalog(PartialParagraphProps(), PartialRunStyle(), emptyMap())

        val numbering = entries["word/numbering.xml"]?.let { numEntry ->
            zip.getInputStream(numEntry).use { stream ->
                parseNumbering(stream, parserFactory)
            }
        } ?: NumberingCatalog(emptyMap(), emptyMap())

        val mediaEntries = entries.keys.filter { it.startsWith("word/media/") }.toSet()

        val docEntry = entries[mainEntry]
            ?: throw DocxFormatException("В DOCX не найден основной текст")

        val sections = zip.getInputStream(docEntry).use { stream ->
            parseDocument(
                input = stream,
                relsMap = relsMap,
                existingEntries = entries.keys,
                styles = styles,
                numbering = numbering,
                themeColors = themeColors,
                parserFactory = parserFactory
            )
        }

        return DocxDocument(sections = sections, mediaEntries = mediaEntries)
    }

    private fun resolveMainEntry(
        zip: ZipFile,
        entries: Map<String, ZipEntry>,
        parserFactory: () -> XmlPullParser
    ): String? {
        val relsTarget = entries["_rels/.rels"]?.let { entry ->
            zip.getInputStream(entry).use { stream ->
                DocxParser.findMainDocumentTarget(stream, parserFactory)
            }
        }
        if (relsTarget != null) {
            val lower = relsTarget.lowercase(Locale.ROOT)
            if (lower in entries && !lower.startsWith("xl/") && !lower.startsWith("ppt/")) {
                return lower
            }
        }
        if ("word/document.xml" in entries) return "word/document.xml"
        return entries.keys
            .filter { WORD_DOCUMENT_REGEX.matches(it) }
            .sortedBy { NUMBER_REGEX.find(it)?.value?.toIntOrNull() ?: 0 }
            .firstOrNull()
    }

    private fun openXmlParser(
        input: InputStream,
        limitBytes: Int,
        parserFactory: () -> XmlPullParser
    ): XmlPullParser {
        val bounded = BoundedInputStream(input, limitBytes)
        val parser = parserFactory()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(stripBomAndLeadingWs(bounded), null)
        return parser
    }

    private fun stripBomAndLeadingWs(raw: InputStream): InputStream {
        val buffered = if (raw is BufferedInputStream) raw else BufferedInputStream(raw, 8192)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        val b2 = buffered.read()
        if (!(b0 == 0xEF && b1 == 0xBB && b2 == 0xBF)) {
            buffered.reset()
        }
        while (true) {
            buffered.mark(1)
            val next = buffered.read()
            if (next == ' '.code || next == '\t'.code || next == '\r'.code || next == '\n'.code) {
                continue
            }
            if (next >= 0) buffered.reset()
            break
        }
        return buffered
    }

    private fun parseRelationships(
        input: InputStream,
        baseDir: String,
        parserFactory: () -> XmlPullParser
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        try {
            val parser = openXmlParser(input, MAX_AUX_XML_BYTES, parserFactory)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localName(parser) == "relationship") {
                    val mode = attr(parser, "TargetMode")
                    val id = attr(parser, "Id")
                    val target = attr(parser, "Target")
                    if (!mode.equals("External", ignoreCase = true) && !id.isNullOrBlank() && !target.isNullOrBlank()) {
                        val decoded = decodeTarget(target)
                        val combined = if (decoded.startsWith('/') || decoded.startsWith('\\') || baseDir.isEmpty()) {
                            decoded
                        } else {
                            "$baseDir/$decoded"
                        }
                        val normalized = DocxParser.normalizeEntryName(combined)
                        if (normalized != null) {
                            result[id] = normalized.lowercase(Locale.ROOT)
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
            // Keep whatever relationships were successfully parsed.
        }
        return result
    }

    private fun decodeTarget(raw: String): String {
        val plusSafe = raw.replace("+", "%2B")
        return try {
            URLDecoder.decode(plusSafe, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            raw
        }
    }

    private fun parseThemeColors(
        input: InputStream,
        parserFactory: () -> XmlPullParser
    ): Map<String, Int> {
        val colors = mutableMapOf<String, Int>()
        try {
            val parser = openXmlParser(input, MAX_AUX_XML_BYTES, parserFactory)
            var inClrScheme = false
            var currentKey: String? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val name = localName(parser)
                        when {
                            name == "clrscheme" -> inClrScheme = true
                            inClrScheme && currentKey == null -> currentKey = name
                            inClrScheme && currentKey != null && (name == "srgbclr" || name == "sysclr") -> {
                                val hex = attr(parser, "lastClr") ?: attr(parser, "val")
                                val color = parseHexColor(hex)
                                if (color != null) {
                                    colors[currentKey] = color
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = localName(parser)
                        when {
                            name == "clrscheme" -> {
                                inClrScheme = false
                                currentKey = null
                            }
                            inClrScheme && name == currentKey -> currentKey = null
                        }
                    }
                }
                event = parser.next()
            }
            // Add OOXML theme aliases.
            colors["dk1"]?.let { colors.putIfAbsent("text1", it) }
            colors["lt1"]?.let { colors.putIfAbsent("background1", it) }
            colors["dk2"]?.let { colors.putIfAbsent("text2", it) }
            colors["lt2"]?.let { colors.putIfAbsent("background2", it) }
        } catch (_: Exception) {
            // Fall back to explicit RGB colors.
        }
        return colors
    }

    private fun parseStyles(
        input: InputStream,
        themeColors: Map<String, Int>,
        parserFactory: () -> XmlPullParser
    ): StylesCatalog {
        var docDefaultPPr = PartialParagraphProps()
        var docDefaultRPr = PartialRunStyle()
        val styles = mutableMapOf<String, StyleDef>()

        try {
            val parser = openXmlParser(input, MAX_AUX_XML_BYTES, parserFactory)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && isWordNs(parser.namespace.orEmpty())) {
                    when (localName(parser)) {
                        "docdefaults" -> {
                            val defaults = parseDocDefaults(parser, themeColors)
                            docDefaultPPr = defaults.first
                            docDefaultRPr = defaults.second
                        }
                        "style" -> {
                            val def = parseStyleDef(parser, themeColors)
                            if (def != null) styles[def.id] = def
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
            // Proceed with defaults if styles.xml is damaged.
        }

        return StylesCatalog(docDefaultPPr, docDefaultRPr, styles)
    }

    private fun parseDocDefaults(
        parser: XmlPullParser,
        themeColors: Map<String, Int>
    ): Pair<PartialParagraphProps, PartialRunStyle> {
        var pPr = PartialParagraphProps()
        var rPr = PartialRunStyle()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "ppr" -> pPr = parseParagraphProperties(parser, themeColors)
                        "rpr" -> rPr = parseRunProperties(parser, themeColors)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return pPr to rPr
    }

    private fun parseStyleDef(
        parser: XmlPullParser,
        themeColors: Map<String, Int>
    ): StyleDef? {
        val styleId = attr(parser, "styleId") ?: run {
            skipSubtree(parser)
            return null
        }
        val type = attr(parser, "type").orEmpty().lowercase(Locale.ROOT)
        val isDefault = attr(parser, "default")?.let { isTrueAttr(it) } ?: false
        var basedOn: String? = null
        var pPr = PartialParagraphProps()
        var rPr = PartialRunStyle()

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "basedon" -> {
                            basedOn = attr(parser, "val")
                            skipSubtree(parser)
                        }
                        "ppr" -> pPr = parseParagraphProperties(parser, themeColors)
                        "rpr" -> rPr = parseRunProperties(parser, themeColors)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return StyleDef(styleId, type, isDefault, basedOn, pPr, rPr)
    }

    private fun parseNumbering(
        input: InputStream,
        parserFactory: () -> XmlPullParser
    ): NumberingCatalog {
        val numToAbstract = mutableMapOf<Int, Int>()
        val abstractLevels = mutableMapOf<Int, MutableMap<Int, NumberLevel>>()
        try {
            val parser = openXmlParser(input, MAX_AUX_XML_BYTES, parserFactory)
            var currentAbstractId: Int? = null
            var currentNumId: Int? = null
            var currentIlvl: Int? = null
            var currentFmt = "decimal"
            var currentText = "%1."
            var currentStart = 1

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (localName(parser)) {
                            "abstractnum" -> {
                                currentAbstractId = attr(parser, "abstractNumId")?.toIntOrNull()
                                if (currentAbstractId != null) {
                                    abstractLevels.putIfAbsent(currentAbstractId, mutableMapOf())
                                }
                            }
                            "lvl" -> if (currentAbstractId != null) {
                                currentIlvl = attr(parser, "ilvl")?.toIntOrNull() ?: 0
                                currentFmt = "decimal"
                                currentText = "%1."
                                currentStart = 1
                            }
                            "numfmt" -> attr(parser, "val")?.let { currentFmt = it }
                            "lvltext" -> attr(parser, "val")?.let { currentText = it }
                            "start" -> attr(parser, "val")?.toIntOrNull()?.let { currentStart = it }
                            "num" -> currentNumId = attr(parser, "numId")?.toIntOrNull()
                            "abstractnumid" -> if (currentNumId != null) {
                                attr(parser, "val")?.toIntOrNull()?.let { absId ->
                                    numToAbstract[currentNumId] = absId
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (localName(parser)) {
                            "lvl" -> {
                                val absId = currentAbstractId
                                val lvl = currentIlvl
                                if (absId != null && lvl != null) {
                                    abstractLevels[absId]?.put(
                                        lvl,
                                        NumberLevel(currentFmt, currentText, currentStart)
                                    )
                                }
                                currentIlvl = null
                            }
                            "abstractnum" -> currentAbstractId = null
                            "num" -> currentNumId = null
                        }
                    }
                }
                event = parser.next()
            }
        } catch (_: Exception) {
            // Skip numbering if malformed.
        }
        return NumberingCatalog(numToAbstract, abstractLevels)
    }

    private fun parseDocument(
        input: InputStream,
        relsMap: Map<String, String>,
        existingEntries: Set<String>,
        styles: StylesCatalog,
        numbering: NumberingCatalog,
        themeColors: Map<String, Int>,
        parserFactory: () -> XmlPullParser
    ): List<DocxSection> {
        val parser = openXmlParser(input, MAX_XML_BYTES, parserFactory)
        val sections = mutableListOf<DocxSection>()
        val pendingBlocks = mutableListOf<DocxBlock>()
        var trailingSectionProps: SectionProps? = null

        val ctx = ParseContext(
            relsMap = relsMap,
            existingEntries = existingEntries,
            styles = styles,
            numbering = numbering,
            themeColors = themeColors
        )

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && isWordNs(parser.namespace.orEmpty()) && localName(parser) == "body") {
                var depth = 1
                while (depth > 0) {
                    val bodyEvent = parser.next()
                    when (bodyEvent) {
                        XmlPullParser.START_TAG -> {
                            val name = localName(parser)
                            val ns = parser.namespace.orEmpty()
                            when {
                                isWordNs(ns) && name == "p" -> {
                                    val result = parseParagraph(parser, ctx)
                                    pendingBlocks += result.blocks
                                    if (result.sectionProps != null) {
                                        sections += DocxSection(
                                            props = result.sectionProps,
                                            blocks = pendingBlocks.toList()
                                        )
                                        pendingBlocks.clear()
                                    }
                                }
                                isWordNs(ns) && name == "tbl" -> {
                                    pendingBlocks += parseTable(parser, ctx)
                                }
                                isWordNs(ns) && name == "sectpr" -> {
                                    trailingSectionProps = parseSectionProps(parser)
                                }
                                isWordNs(ns) && name == "sdt" -> {
                                    // Descend transparently into sdtContent.
                                    depth++
                                }
                                isWordNs(ns) && name == "sdtcontent" -> {
                                    depth++
                                }
                                isWordNs(ns) && name == "sdtpr" -> {
                                    skipSubtree(parser)
                                }
                                isMarkupCompatNs(ns) && name == "alternatecontent" -> {
                                    pendingBlocks += parseAlternateContentBlocks(parser, ctx)
                                }
                                else -> depth++
                            }
                        }
                        XmlPullParser.END_TAG -> depth--
                        XmlPullParser.END_DOCUMENT -> break
                    }
                }
            }
            event = parser.next()
        }

        if (pendingBlocks.isNotEmpty() || sections.isEmpty()) {
            sections += DocxSection(
                props = trailingSectionProps ?: SectionProps(),
                blocks = pendingBlocks
            )
        }

        return sections
    }

    private class ParseContext(
        val relsMap: Map<String, String>,
        val existingEntries: Set<String>,
        val styles: StylesCatalog,
        val numbering: NumberingCatalog,
        val themeColors: Map<String, Int>
    )

    private data class ParagraphParseResult(
        val blocks: List<DocxBlock>,
        val sectionProps: SectionProps?
    )

    private fun parseParagraph(parser: XmlPullParser, ctx: ParseContext): ParagraphParseResult {
        var directPPr = PartialParagraphProps()
        var markRPr = PartialRunStyle()
        var sectionProps: SectionProps? = null
        val items = mutableListOf<ParagraphItem>()
        val extraBlocks = mutableListOf<DocxBlock>()

        fun resolvedBaseRunStyle(): PartialRunStyle {
            val fromParaStyle = ctx.styles.resolveParagraphRunStyle(directPPr.paragraphStyleId)
            return markRPr.mergeOnto(fromParaStyle)
        }

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "ppr" -> {
                            val pPrRes = parseParagraphPropertiesWithSect(parser, ctx.themeColors)
                            directPPr = pPrRes.pPr
                            if (pPrRes.sectPr != null) sectionProps = pPrRes.sectPr
                            if (pPrRes.markRPr != null) markRPr = pPrRes.markRPr
                        }
                        isWordNs(ns) && name == "r" -> {
                            val runRes = parseRun(parser, ctx, resolvedBaseRunStyle())
                            items += runRes.items
                            extraBlocks += runRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "hyperlink" -> {
                            val linkBase = PartialRunStyle(
                                color = 0xFF0563C1.toInt(),
                                underline = true
                            ).mergeOnto(resolvedBaseRunStyle())
                            val linkRes = parseHyperlink(parser, ctx, linkBase)
                            items += linkRes.items
                            extraBlocks += linkRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "ins" || isWordNs(ns) && name == "sdt" || isWordNs(ns) && name == "sdtcontent" || isWordNs(ns) && name == "smarttag" || isWordNs(ns) && name == "fldsimple" -> {
                            depth++
                        }
                        isWordNs(ns) && name == "del" || isWordNs(ns) && name == "sdtpr" -> {
                            skipSubtree(parser)
                        }
                        isMathNs(ns) && name == "omathpara" -> {
                            val baseStyle = resolvedBaseRunStyle().toRunStyle()
                            items += parseMathPara(parser, ctx, baseStyle)
                        }
                        isMathNs(ns) && name == "omath" -> {
                            val baseStyle = resolvedBaseRunStyle().toRunStyle()
                            val node = parseMathContainer(parser, ctx)
                            items += ParagraphItem.Math(node = node, display = false, style = baseStyle)
                        }
                        isMarkupCompatNs(ns) && name == "alternatecontent" -> {
                            val altRes = parseAlternateContentInline(parser, ctx, resolvedBaseRunStyle())
                            items += altRes.items
                            extraBlocks += altRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "drawing" -> {
                            val drawRes = parseDrawing(parser, ctx)
                            items += drawRes.items
                            extraBlocks += drawRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "pict" -> {
                            val pictRes = parsePict(parser, ctx)
                            items += pictRes.items
                            extraBlocks += pictRes.textboxBlocks
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        val inheritedPPr = ctx.styles.resolveParagraphStyle(directPPr.paragraphStyleId)
        val mergedPPr = directPPr.mergeOnto(inheritedPPr)
        val listPrefix = ctx.numbering.nextPrefix(mergedPPr.numId, mergedPPr.ilvl)
        val paraProps = mergedPPr.toParagraphProps(listPrefix)

        val blocks = mutableListOf<DocxBlock>()
        blocks += DocxBlock.Paragraph(
            props = paraProps,
            items = items,
            pageBreakBefore = mergedPPr.pageBreakBefore ?: false
        )
        blocks += extraBlocks
        return ParagraphParseResult(blocks = blocks, sectionProps = sectionProps)
    }

    private data class InlineParseResult(
        val items: MutableList<ParagraphItem> = mutableListOf(),
        val textboxBlocks: MutableList<DocxBlock> = mutableListOf()
    )

    private fun parseHyperlink(
        parser: XmlPullParser,
        ctx: ParseContext,
        baseRunStyle: PartialRunStyle
    ): InlineParseResult {
        val result = InlineParseResult()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "r" -> {
                            val runRes = parseRun(parser, ctx, baseRunStyle)
                            result.items += runRes.items
                            result.textboxBlocks += runRes.textboxBlocks
                        }
                        isMathNs(ns) && name == "omath" -> {
                            result.items += ParagraphItem.Math(
                                node = parseMathContainer(parser, ctx),
                                display = false,
                                style = baseRunStyle.toRunStyle()
                            )
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return result
    }

    private fun parseRun(
        parser: XmlPullParser,
        ctx: ParseContext,
        baseRunStyle: PartialRunStyle
    ): InlineParseResult {
        val result = InlineParseResult()
        var directRPr = PartialRunStyle()

        fun effectiveStyle(): RunStyle {
            val inherited = ctx.styles.resolveRunStyle(directRPr.runStyleId, baseRunStyle)
            return directRPr.mergeOnto(inherited).toRunStyle()
        }

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "rpr" -> {
                            directRPr = parseRunProperties(parser, ctx.themeColors)
                        }
                        isWordNs(ns) && name == "t" -> {
                            val text = readElementText(parser)
                            if (text.isNotEmpty()) {
                                result.items += ParagraphItem.Text(text, effectiveStyle())
                            }
                        }
                        isWordNs(ns) && name == "tab" -> {
                            result.items += ParagraphItem.Tab(effectiveStyle())
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "br" -> {
                            val type = attr(parser, "type").orEmpty().lowercase(Locale.ROOT)
                            when (type) {
                                "page" -> result.items += ParagraphItem.PageBreak
                                "column" -> result.items += ParagraphItem.ColumnBreak
                                else -> result.items += ParagraphItem.LineBreak(effectiveStyle())
                            }
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "cr" -> {
                            result.items += ParagraphItem.LineBreak(effectiveStyle())
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "nobreakhyphen" -> {
                            result.items += ParagraphItem.Text("-", effectiveStyle())
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "drawing" -> {
                            val drawRes = parseDrawing(parser, ctx)
                            result.items += drawRes.items
                            result.textboxBlocks += drawRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "pict" -> {
                            val pictRes = parsePict(parser, ctx)
                            result.items += pictRes.items
                            result.textboxBlocks += pictRes.textboxBlocks
                        }
                        isMarkupCompatNs(ns) && name == "alternatecontent" -> {
                            val altRes = parseAlternateContentInline(parser, ctx, directRPr.mergeOnto(baseRunStyle))
                            result.items += altRes.items
                            result.textboxBlocks += altRes.textboxBlocks
                        }
                        isWordNs(ns) && (name == "instrtext" || name == "deltext" || name == "delinstrtext") -> {
                            skipSubtree(parser)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return result
    }

    private fun parseAlternateContentInline(
        parser: XmlPullParser,
        ctx: ParseContext,
        baseRunStyle: PartialRunStyle
    ): InlineParseResult {
        var choiceResult: InlineParseResult? = null
        var fallbackResult: InlineParseResult? = null
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = localName(parser)
                    val ns = parser.namespace.orEmpty()
                    when {
                        isMarkupCompatNs(ns) && name == "choice" -> {
                            if (choiceResult == null) {
                                choiceResult = parseInlineContainer(parser, ctx, baseRunStyle)
                            } else {
                                skipSubtree(parser)
                            }
                        }
                        isMarkupCompatNs(ns) && name == "fallback" -> {
                            if (choiceResult == null || (choiceResult.items.isEmpty() && choiceResult.textboxBlocks.isEmpty())) {
                                fallbackResult = parseInlineContainer(parser, ctx, baseRunStyle)
                            } else {
                                skipSubtree(parser)
                            }
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return if (choiceResult != null && (choiceResult.items.isNotEmpty() || choiceResult.textboxBlocks.isNotEmpty())) {
            choiceResult
        } else {
            fallbackResult ?: InlineParseResult()
        }
    }

    private fun parseInlineContainer(
        parser: XmlPullParser,
        ctx: ParseContext,
        baseRunStyle: PartialRunStyle
    ): InlineParseResult {
        val result = InlineParseResult()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "drawing" -> {
                            val drawRes = parseDrawing(parser, ctx)
                            result.items += drawRes.items
                            result.textboxBlocks += drawRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "pict" -> {
                            val pictRes = parsePict(parser, ctx)
                            result.items += pictRes.items
                            result.textboxBlocks += pictRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "r" -> {
                            val runRes = parseRun(parser, ctx, baseRunStyle)
                            result.items += runRes.items
                            result.textboxBlocks += runRes.textboxBlocks
                        }
                        isWordNs(ns) && name == "txbxcontent" -> {
                            result.textboxBlocks += parseBlockContainer(parser, ctx)
                        }
                        isMathNs(ns) && name == "omath" -> {
                            result.items += ParagraphItem.Math(
                                node = parseMathContainer(parser, ctx),
                                display = false,
                                style = baseRunStyle.toRunStyle()
                            )
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return result
    }

    private fun parseAlternateContentBlocks(parser: XmlPullParser, ctx: ParseContext): List<DocxBlock> {
        var choiceBlocks: List<DocxBlock> = emptyList()
        var fallbackBlocks: List<DocxBlock> = emptyList()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isMarkupCompatNs(ns) && name == "choice" -> {
                            choiceBlocks = parseBlockContainer(parser, ctx)
                        }
                        isMarkupCompatNs(ns) && name == "fallback" -> {
                            if (choiceBlocks.isEmpty()) {
                                fallbackBlocks = parseBlockContainer(parser, ctx)
                            } else {
                                skipSubtree(parser)
                            }
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return choiceBlocks.ifEmpty { fallbackBlocks }
    }

    private fun parseBlockContainer(parser: XmlPullParser, ctx: ParseContext): List<DocxBlock> {
        val blocks = mutableListOf<DocxBlock>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "p" -> blocks += parseParagraph(parser, ctx).blocks
                        isWordNs(ns) && name == "tbl" -> blocks += parseTable(parser, ctx)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return blocks
    }

    private fun parseDrawing(parser: XmlPullParser, ctx: ParseContext): InlineParseResult {
        val result = InlineParseResult()
        var extentWidthPt = 0f
        var extentHeightPt = 0f
        var xfrmWidthPt = 0f
        var xfrmHeightPt = 0f
        var embedId: String? = null
        var crop: CropRect? = null
        var isAnchor = false

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        name == "anchor" -> {
                            isAnchor = true
                            depth++
                        }
                        name == "extent" -> {
                            val cx = attr(parser, "cx")?.toFloatOrNull() ?: 0f
                            val cy = attr(parser, "cy")?.toFloatOrNull() ?: 0f
                            if (cx > 0f && extentWidthPt <= 0f) extentWidthPt = cx / EMU_PER_PT
                            if (cy > 0f && extentHeightPt <= 0f) extentHeightPt = cy / EMU_PER_PT
                            skipSubtree(parser)
                        }
                        name == "ext" && xfrmWidthPt <= 0f -> {
                            val cx = attr(parser, "cx")?.toFloatOrNull() ?: 0f
                            val cy = attr(parser, "cy")?.toFloatOrNull() ?: 0f
                            if (cx > 0f && cy > 0f) {
                                xfrmWidthPt = cx / EMU_PER_PT
                                xfrmHeightPt = cy / EMU_PER_PT
                            }
                            skipSubtree(parser)
                        }
                        name == "blip" -> {
                            embedId = attrAnyNs(parser, "embed") ?: attrAnyNs(parser, "link")
                            skipSubtree(parser)
                        }
                        name == "srcrect" -> {
                            val l = (attr(parser, "l")?.toFloatOrNull() ?: 0f) / 100_000f
                            val t = (attr(parser, "t")?.toFloatOrNull() ?: 0f) / 100_000f
                            val r = (attr(parser, "r")?.toFloatOrNull() ?: 0f) / 100_000f
                            val b = (attr(parser, "b")?.toFloatOrNull() ?: 0f) / 100_000f
                            if (l > 0f || t > 0f || r > 0f || b > 0f) {
                                crop = CropRect(l, t, r, b)
                            }
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "txbxcontent" -> {
                            result.textboxBlocks += parseBlockContainer(parser, ctx)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        val entryPath = embedId?.let { ctx.relsMap[it] }
        if (entryPath != null && entryPath in ctx.existingEntries) {
            val wPt = if (extentWidthPt > 0f) extentWidthPt else xfrmWidthPt
            val hPt = if (extentHeightPt > 0f) extentHeightPt else xfrmHeightPt
            result.items += ParagraphItem.Image(
                entryPath = entryPath,
                widthPt = if (wPt > 0f) wPt else 120f,
                heightPt = if (hPt > 0f) hPt else 90f,
                crop = crop,
                isBlock = isAnchor
            )
        }
        return result
    }

    private fun parsePict(parser: XmlPullParser, ctx: ParseContext): InlineParseResult {
        val result = InlineParseResult()
        var widthPt = 0f
        var heightPt = 0f
        var relId: String? = null
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        name == "shape" -> {
                            val styleCss = attr(parser, "style").orEmpty()
                            val dims = parseCssDimensionsPt(styleCss)
                            if (dims.first > 0f) widthPt = dims.first
                            if (dims.second > 0f) heightPt = dims.second
                            depth++
                        }
                        name == "imagedata" -> {
                            relId = attrAnyNs(parser, "id") ?: attrAnyNs(parser, "href")
                            skipSubtree(parser)
                        }
                        isWordNs(ns) && name == "txbxcontent" -> {
                            result.textboxBlocks += parseBlockContainer(parser, ctx)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        val entryPath = relId?.let { ctx.relsMap[it] }
        if (entryPath != null && entryPath in ctx.existingEntries) {
            result.items += ParagraphItem.Image(
                entryPath = entryPath,
                widthPt = if (widthPt > 0f) widthPt else 120f,
                heightPt = if (heightPt > 0f) heightPt else 90f,
                isBlock = false
            )
        }
        return result
    }

    private fun parseCssDimensionsPt(style: String): Pair<Float, Float> {
        var width = 0f
        var height = 0f
        for (decl in style.split(';')) {
            val parts = decl.split(':', limit = 2)
            if (parts.size != 2) continue
            val key = parts[0].trim().lowercase(Locale.ROOT)
            val value = parts[1].trim()
            val match = CSS_DIM_REGEX.find(value) ?: continue
            val number = match.groupValues[1].toFloatOrNull() ?: continue
            val unit = match.groupValues[2].lowercase(Locale.ROOT)
            val pt = when (unit) {
                "in" -> number * 72f
                "cm" -> number * 28.3465f
                "mm" -> number * 2.83465f
                "px" -> number * 0.75f
                else -> number
            }
            if (key == "width") width = pt
            if (key == "height") height = pt
        }
        return width to height
    }

    private data class PPrResult(
        val pPr: PartialParagraphProps,
        val sectPr: SectionProps?,
        val markRPr: PartialRunStyle?
    )

    private fun parseParagraphProperties(
        parser: XmlPullParser,
        themeColors: Map<String, Int>
    ): PartialParagraphProps = parseParagraphPropertiesWithSect(parser, themeColors).pPr

    private fun parseParagraphPropertiesWithSect(
        parser: XmlPullParser,
        themeColors: Map<String, Int>
    ): PPrResult {
        val pPr = PartialParagraphProps()
        var sectPr: SectionProps? = null
        var markRPr: PartialRunStyle? = null

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "pstyle" -> {
                            pPr.paragraphStyleId = attr(parser, "val")
                            skipSubtree(parser)
                        }
                        "jc" -> {
                            pPr.alignment = when (attr(parser, "val").orEmpty().lowercase(Locale.ROOT)) {
                                "center" -> TextAlignMode.CENTER
                                "right", "end" -> TextAlignMode.RIGHT
                                "both", "distribute" -> TextAlignMode.JUSTIFY
                                else -> TextAlignMode.LEFT
                            }
                            skipSubtree(parser)
                        }
                        "spacing" -> {
                            attr(parser, "before")?.toFloatOrNull()?.let { pPr.spaceBeforePt = it / TWIPS_PER_PT }
                            attr(parser, "after")?.toFloatOrNull()?.let { pPr.spaceAfterPt = it / TWIPS_PER_PT }
                            val line = attr(parser, "line")?.toFloatOrNull()
                            val lineRule = attr(parser, "lineRule").orEmpty().lowercase(Locale.ROOT)
                            if (line != null && line > 0f) {
                                when (lineRule) {
                                    "exact" -> {
                                        pPr.lineSpacingExactPt = line / TWIPS_PER_PT
                                        pPr.lineSpacingAtLeastPt = null
                                        pPr.lineSpacingFactor = null
                                    }
                                    "atleast" -> {
                                        pPr.lineSpacingAtLeastPt = line / TWIPS_PER_PT
                                        pPr.lineSpacingExactPt = null
                                        pPr.lineSpacingFactor = null
                                    }
                                    else -> {
                                        pPr.lineSpacingFactor = line / 240f
                                        pPr.lineSpacingExactPt = null
                                        pPr.lineSpacingAtLeastPt = null
                                    }
                                }
                            }
                            skipSubtree(parser)
                        }
                        "ind" -> {
                            (attr(parser, "left") ?: attr(parser, "start"))?.toFloatOrNull()?.let {
                                pPr.indentLeftPt = it / TWIPS_PER_PT
                            }
                            (attr(parser, "right") ?: attr(parser, "end"))?.toFloatOrNull()?.let {
                                pPr.indentRightPt = it / TWIPS_PER_PT
                            }
                            attr(parser, "firstLine")?.toFloatOrNull()?.let {
                                pPr.firstLineIndentPt = it / TWIPS_PER_PT
                            }
                            attr(parser, "hanging")?.toFloatOrNull()?.let {
                                pPr.firstLineIndentPt = -(it / TWIPS_PER_PT)
                            }
                            skipSubtree(parser)
                        }
                        "shd" -> {
                            pPr.shadingColor = parseShadingColor(parser, themeColors)
                            skipSubtree(parser)
                        }
                        "pbdr" -> {
                            val borders = parseBorders(parser, themeColors)
                            pPr.borderTop = borders.top
                            pPr.borderBottom = borders.bottom
                            pPr.borderLeft = borders.left
                            pPr.borderRight = borders.right
                        }
                        "keepnext" -> {
                            pPr.keepNext = !isFalseAttr(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "pagebreakbefore" -> {
                            pPr.pageBreakBefore = !isFalseAttr(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "numpr" -> {
                            parseNumPr(parser, pPr)
                        }
                        "rpr" -> {
                            markRPr = parseRunProperties(parser, themeColors)
                        }
                        "sectpr" -> {
                            sectPr = parseSectionProps(parser)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return PPrResult(pPr, sectPr, markRPr)
    }

    private fun parseNumPr(parser: XmlPullParser, pPr: PartialParagraphProps) {
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "ilvl" -> pPr.ilvl = attr(parser, "val")?.toIntOrNull()
                        "numid" -> pPr.numId = attr(parser, "val")?.toIntOrNull()
                    }
                    depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
    }

    private fun parseRunProperties(
        parser: XmlPullParser,
        themeColors: Map<String, Int>
    ): PartialRunStyle {
        val rPr = PartialRunStyle()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "rstyle" -> {
                            rPr.runStyleId = attr(parser, "val")
                            skipSubtree(parser)
                        }
                        "sz" -> {
                            attr(parser, "val")?.toFloatOrNull()?.let { rPr.fontSizePt = it / 2f }
                            skipSubtree(parser)
                        }
                        "szcs" -> {
                            if (rPr.fontSizePt == null) {
                                attr(parser, "val")?.toFloatOrNull()?.let { rPr.fontSizePt = it / 2f }
                            }
                            skipSubtree(parser)
                        }
                        "b" -> {
                            rPr.bold = !isFalseAttr(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "i" -> {
                            rPr.italic = !isFalseAttr(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "u" -> {
                            val valAttr = attr(parser, "val").orEmpty().lowercase(Locale.ROOT)
                            rPr.underline = valAttr != "none" && valAttr != "false" && valAttr != "0"
                            skipSubtree(parser)
                        }
                        "strike", "dstrike" -> {
                            rPr.strikethrough = !isFalseAttr(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "color" -> {
                            val valAttr = attr(parser, "val")
                            val themeAttr = attr(parser, "themeColor")?.lowercase(Locale.ROOT)
                            rPr.color = when {
                                valAttr != null && !valAttr.equals("auto", ignoreCase = true) ->
                                    parseHexColor(valAttr)
                                themeAttr != null -> themeColors[themeAttr]
                                else -> null
                            } ?: rPr.color
                            skipSubtree(parser)
                        }
                        "highlight" -> {
                            rPr.highlightColor = parseHighlightColor(attr(parser, "val"))
                            skipSubtree(parser)
                        }
                        "shd" -> {
                            parseShadingColor(parser, themeColors)?.let { rPr.highlightColor = it }
                            skipSubtree(parser)
                        }
                        "vertalign" -> {
                            rPr.vertAlign = when (attr(parser, "val").orEmpty().lowercase(Locale.ROOT)) {
                                "subscript" -> VertAlign.SUBSCRIPT
                                "superscript" -> VertAlign.SUPERSCRIPT
                                else -> VertAlign.BASELINE
                            }
                            skipSubtree(parser)
                        }
                        "rfonts" -> {
                            val font = (attr(parser, "ascii") ?: attr(parser, "hAnsi")).orEmpty().lowercase(Locale.ROOT)
                            if (font.contains("courier") || font.contains("consolas") || font.contains("mono")) {
                                rPr.monospace = true
                            }
                            skipSubtree(parser)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return rPr
    }

    private fun parseSectionProps(parser: XmlPullParser): SectionProps {
        var pageWidthPt = 595.28f
        var pageHeightPt = 841.89f
        var marginTopPt = 56.7f
        var marginBottomPt = 56.7f
        var marginLeftPt = 56.7f
        var marginRightPt = 56.7f
        var sectionType = SectionBreakType.NEXT_PAGE
        var columnCount = 1
        var columnSpacePt = 36f
        var equalWidth = true
        var columnSeparator = false
        val columns = mutableListOf<ColumnSpec>()

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "pgsz" -> {
                            attr(parser, "w")?.toFloatOrNull()?.let { pageWidthPt = it / TWIPS_PER_PT }
                            attr(parser, "h")?.toFloatOrNull()?.let { pageHeightPt = it / TWIPS_PER_PT }
                            val orient = attr(parser, "orient").orEmpty().lowercase(Locale.ROOT)
                            if (orient == "landscape" && pageWidthPt < pageHeightPt) {
                                val tmp = pageWidthPt
                                pageWidthPt = pageHeightPt
                                pageHeightPt = tmp
                            }
                            skipSubtree(parser)
                        }
                        "pgmar" -> {
                            attr(parser, "top")?.toFloatOrNull()?.let { marginTopPt = (it / TWIPS_PER_PT).coerceAtLeast(0f) }
                            attr(parser, "bottom")?.toFloatOrNull()?.let { marginBottomPt = (it / TWIPS_PER_PT).coerceAtLeast(0f) }
                            attr(parser, "left")?.toFloatOrNull()?.let { marginLeftPt = (it / TWIPS_PER_PT).coerceAtLeast(0f) }
                            attr(parser, "right")?.toFloatOrNull()?.let { marginRightPt = (it / TWIPS_PER_PT).coerceAtLeast(0f) }
                            skipSubtree(parser)
                        }
                        "type" -> {
                            sectionType = when (attr(parser, "val").orEmpty().lowercase(Locale.ROOT)) {
                                "continuous" -> SectionBreakType.CONTINUOUS
                                "evenpage" -> SectionBreakType.EVEN_PAGE
                                "oddpage" -> SectionBreakType.ODD_PAGE
                                else -> SectionBreakType.NEXT_PAGE
                            }
                            skipSubtree(parser)
                        }
                        "cols" -> {
                            attr(parser, "num")?.toIntOrNull()?.let { columnCount = it.coerceIn(1, 12) }
                            attr(parser, "space")?.toFloatOrNull()?.let { columnSpacePt = (it / TWIPS_PER_PT).coerceAtLeast(0f) }
                            attr(parser, "equalWidth")?.let { equalWidth = !isFalseAttr(it) }
                            attr(parser, "sep")?.let { columnSeparator = isTrueAttr(it) }
                            depth++
                        }
                        "col" -> {
                            val w = (attr(parser, "w")?.toFloatOrNull() ?: 0f) / TWIPS_PER_PT
                            val s = (attr(parser, "space")?.toFloatOrNull() ?: 0f) / TWIPS_PER_PT
                            if (w > 0f) columns += ColumnSpec(w, s)
                            skipSubtree(parser)
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        if (columns.isNotEmpty() && columns.size > columnCount) {
            columnCount = columns.size.coerceIn(1, 12)
        }
        return SectionProps(
            pageWidthPt = pageWidthPt.coerceAtLeast(100f),
            pageHeightPt = pageHeightPt.coerceAtLeast(100f),
            marginTopPt = marginTopPt,
            marginBottomPt = marginBottomPt,
            marginLeftPt = marginLeftPt,
            marginRightPt = marginRightPt,
            sectionType = sectionType,
            columnCount = columnCount,
            columnSpacePt = columnSpacePt,
            equalWidth = equalWidth,
            columns = columns,
            columnSeparator = columnSeparator
        )
    }

    private data class BordersSet(
        var top: BorderSpec? = null,
        var bottom: BorderSpec? = null,
        var left: BorderSpec? = null,
        var right: BorderSpec? = null,
        var insideH: BorderSpec? = null,
        var insideV: BorderSpec? = null
    )

    private fun parseBorders(parser: XmlPullParser, themeColors: Map<String, Int>): BordersSet {
        val set = BordersSet()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = localName(parser)
                    val spec = parseBorderSpec(parser, themeColors)
                    when (name) {
                        "top" -> set.top = spec
                        "bottom" -> set.bottom = spec
                        "left", "start" -> set.left = spec
                        "right", "end" -> set.right = spec
                        "insideh" -> set.insideH = spec
                        "insidev" -> set.insideV = spec
                    }
                    skipSubtree(parser)
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return set
    }

    private fun parseBorderSpec(parser: XmlPullParser, themeColors: Map<String, Int>): BorderSpec? {
        val style = attr(parser, "val").orEmpty().lowercase(Locale.ROOT)
        if (style.isEmpty() || style == "none" || style == "nil") return null
        val colorHex = attr(parser, "color")
        val themeColor = attr(parser, "themeColor")?.lowercase(Locale.ROOT)
        val color = when {
            colorHex != null && !colorHex.equals("auto", ignoreCase = true) -> parseHexColor(colorHex)
            themeColor != null -> themeColors[themeColor]
            else -> null
        } ?: 0xFF000000.toInt()
        val widthPt = ((attr(parser, "sz")?.toFloatOrNull() ?: 4f) / 8f).coerceIn(0.25f, 8f)
        return BorderSpec(color = color, widthPt = widthPt)
    }

    private fun parseTable(parser: XmlPullParser, ctx: ParseContext): DocxBlock.Table {
        val gridCols = mutableListOf<Float>()
        val rows = mutableListOf<TableRow>()
        var borders = BordersSet()
        var indentLeftPt = 0f

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "tblpr" -> {
                            var prDepth = 1
                            while (prDepth > 0) {
                                when (parser.next()) {
                                    XmlPullParser.START_TAG -> when (localName(parser)) {
                                        "tblborders" -> borders = parseBorders(parser, ctx.themeColors)
                                        "tblind" -> {
                                            attr(parser, "w")?.toFloatOrNull()?.let { indentLeftPt = it / TWIPS_PER_PT }
                                            skipSubtree(parser)
                                        }
                                        else -> prDepth++
                                    }
                                    XmlPullParser.END_TAG -> prDepth--
                                    XmlPullParser.END_DOCUMENT -> break
                                }
                            }
                        }
                        "tblgrid" -> {
                            var gDepth = 1
                            while (gDepth > 0) {
                                when (parser.next()) {
                                    XmlPullParser.START_TAG -> {
                                        if (localName(parser) == "gridcol") {
                                            val w = (attr(parser, "w")?.toFloatOrNull() ?: 0f) / TWIPS_PER_PT
                                            if (w > 0f) gridCols += w
                                            skipSubtree(parser)
                                        } else {
                                            gDepth++
                                        }
                                    }
                                    XmlPullParser.END_TAG -> gDepth--
                                    XmlPullParser.END_DOCUMENT -> break
                                }
                            }
                        }
                        "tr" -> rows += parseTableRow(parser, ctx)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        return DocxBlock.Table(
            rows = rows,
            gridColWidthsPt = gridCols,
            borderTop = borders.top,
            borderBottom = borders.bottom,
            borderLeft = borders.left,
            borderRight = borders.right,
            borderInsideH = borders.insideH,
            borderInsideV = borders.insideV,
            indentLeftPt = indentLeftPt
        )
    }

    private fun parseTableRow(parser: XmlPullParser, ctx: ParseContext): TableRow {
        val cells = mutableListOf<TableCell>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "tc" -> cells += parseTableCell(parser, ctx)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return TableRow(cells)
    }

    private fun parseTableCell(parser: XmlPullParser, ctx: ParseContext): TableCell {
        val blocks = mutableListOf<DocxBlock>()
        var gridSpan = 1
        var shadingColor: Int? = null
        var borders = BordersSet()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isWordNs(ns) && name == "tcpr" -> {
                            var prDepth = 1
                            while (prDepth > 0) {
                                when (parser.next()) {
                                    XmlPullParser.START_TAG -> when (localName(parser)) {
                                        "gridspan" -> {
                                            gridSpan = (attr(parser, "val")?.toIntOrNull() ?: 1).coerceAtLeast(1)
                                            skipSubtree(parser)
                                        }
                                        "shd" -> {
                                            shadingColor = parseShadingColor(parser, ctx.themeColors)
                                            skipSubtree(parser)
                                        }
                                        "tcborders" -> borders = parseBorders(parser, ctx.themeColors)
                                        else -> prDepth++
                                    }
                                    XmlPullParser.END_TAG -> prDepth--
                                    XmlPullParser.END_DOCUMENT -> break
                                }
                            }
                        }
                        isWordNs(ns) && name == "p" -> blocks += parseParagraph(parser, ctx).blocks
                        isWordNs(ns) && name == "tbl" -> blocks += parseTable(parser, ctx)
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return TableCell(
            blocks = blocks,
            gridSpan = gridSpan,
            shadingColor = shadingColor,
            borderTop = borders.top,
            borderBottom = borders.bottom,
            borderLeft = borders.left,
            borderRight = borders.right
        )
    }

    // ==================== OMML (ECMA-376 Part 1, Section 22) ====================

    private fun parseMathPara(
        parser: XmlPullParser,
        ctx: ParseContext,
        baseStyle: RunStyle
    ): List<ParagraphItem> {
        val result = mutableListOf<ParagraphItem>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isMathNs(ns) && name == "omath" -> {
                            result += ParagraphItem.Math(
                                node = parseMathContainer(parser, ctx),
                                display = true,
                                style = baseStyle
                            )
                        }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return result
    }

    private fun parseMathContainer(parser: XmlPullParser, ctx: ParseContext): MathNode {
        val children = mutableListOf<MathNode>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    val node = parseMathElement(parser, ctx)
                    if (node != null) {
                        if (node != MathNode.Empty) children += node
                    } else {
                        depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return when (children.size) {
            0 -> MathNode.Empty
            1 -> children[0]
            else -> MathNode.Row(children)
        }
    }

    private fun parseMathElement(parser: XmlPullParser, ctx: ParseContext): MathNode? {
        val name = localName(parser)
        return when (name) {
            "r" -> parseMathRun(parser, ctx)
            "f" -> parseMathFraction(parser, ctx)
            "rad" -> parseMathRadical(parser, ctx)
            "ssub" -> parseMathScript(parser, ctx, expectSub = true, expectSup = false)
            "ssup" -> parseMathScript(parser, ctx, expectSub = false, expectSup = true)
            "ssubsup" -> parseMathScript(parser, ctx, expectSub = true, expectSup = true)
            "spre" -> parseMathPreScript(parser, ctx)
            "nary" -> parseMathNary(parser, ctx)
            "d" -> parseMathDelimiter(parser, ctx)
            "eqarr" -> parseMathEqArray(parser, ctx)
            "m" -> parseMathMatrix(parser, ctx)
            "acc" -> parseMathAccent(parser, ctx)
            "bar" -> parseMathBar(parser, ctx)
            "groupchr" -> parseMathGroupChr(parser, ctx)
            "limlow" -> parseMathLimit(parser, ctx, lower = true)
            "limupp" -> parseMathLimit(parser, ctx, lower = false)
            "func" -> parseMathFunc(parser, ctx)
            "box", "borderbox", "phant", "e" -> parseMathContainer(parser, ctx)
            "rpr", "argpr", "ctrlpr" -> {
                skipSubtree(parser)
                MathNode.Empty
            }
            else -> null
        }
    }

    private fun parseMathRun(parser: XmlPullParser, ctx: ParseContext): MathNode {
        val sb = StringBuilder()
        var normal = false
        var bold = false
        var italic: Boolean? = null
        var color: Int? = null

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localName(parser)) {
                        "rpr" -> {
                            val ns = parser.namespace.orEmpty()
                            if (isMathNs(ns)) {
                                var prDepth = 1
                                while (prDepth > 0) {
                                    when (parser.next()) {
                                        XmlPullParser.START_TAG -> when (localName(parser)) {
                                            "nor" -> {
                                                normal = !isFalseAttr(attrAnyNs(parser, "val"))
                                                skipSubtree(parser)
                                            }
                                            "sty" -> {
                                                when (attrAnyNs(parser, "val").orEmpty().lowercase(Locale.ROOT)) {
                                                    "p" -> {
                                                        italic = false
                                                        bold = false
                                                    }
                                                    "b" -> {
                                                        italic = false
                                                        bold = true
                                                    }
                                                    "i" -> {
                                                        italic = true
                                                        bold = false
                                                    }
                                                    "bi" -> {
                                                        italic = true
                                                        bold = true
                                                    }
                                                }
                                                skipSubtree(parser)
                                            }
                                            else -> prDepth++
                                        }
                                        XmlPullParser.END_TAG -> prDepth--
                                        XmlPullParser.END_DOCUMENT -> break
                                    }
                                }
                            } else {
                                val rPr = parseRunProperties(parser, ctx.themeColors)
                                rPr.bold?.let { bold = it }
                                rPr.italic?.let { italic = it }
                                rPr.color?.let { color = it }
                            }
                        }
                        "t" -> sb.append(readElementText(parser))
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return if (sb.isEmpty()) {
            MathNode.Empty
        } else {
            MathNode.Run(
                text = sb.toString(),
                normal = normal,
                bold = bold,
                italic = italic,
                color = color
            )
        }
    }

    private fun parseMathFraction(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var type = FractionType.BAR
        var num: MathNode = MathNode.Empty
        var den: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "fpr" -> {
                        val v = readPropertyVal(parser, "type").orEmpty().lowercase(Locale.ROOT)
                        type = when (v) {
                            "nobar" -> FractionType.NO_BAR
                            "lin" -> FractionType.LIN
                            "skw" -> FractionType.SKW
                            else -> FractionType.BAR
                        }
                    }
                    "num" -> num = parseMathContainer(parser, ctx)
                    "den" -> den = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Fraction(num = num, den = den, type = type)
    }

    private fun parseMathRadical(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var hideDegree = false
        var degree: MathNode? = null
        var base: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "radpr" -> {
                        val v = readPropertyVal(parser, "degHide")
                        hideDegree = v != null && isTrueAttr(v)
                    }
                    "deg" -> degree = parseMathContainer(parser, ctx)
                    "e" -> base = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Radical(
            base = base,
            degree = if (hideDegree || degree == MathNode.Empty) null else degree,
            hideDegree = hideDegree
        )
    }

    private fun parseMathScript(
        parser: XmlPullParser,
        ctx: ParseContext,
        expectSub: Boolean,
        expectSup: Boolean
    ): MathNode {
        var base: MathNode = MathNode.Empty
        var sub: MathNode? = null
        var sup: MathNode? = null
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "e" -> base = parseMathContainer(parser, ctx)
                    "sub" -> if (expectSub) sub = parseMathContainer(parser, ctx) else skipSubtree(parser)
                    "sup" -> if (expectSup) sup = parseMathContainer(parser, ctx) else skipSubtree(parser)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Script(base = base, sub = sub, sup = sup)
    }

    private fun parseMathPreScript(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var base: MathNode = MathNode.Empty
        var sub: MathNode? = null
        var sup: MathNode? = null
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "e" -> base = parseMathContainer(parser, ctx)
                    "sub" -> sub = parseMathContainer(parser, ctx)
                    "sup" -> sup = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.PreScript(base = base, sub = sub, sup = sup)
    }

    private fun parseMathNary(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var operator = "\u222B" // ECMA-376 default for m:nary is integral
        var subHide = false
        var supHide = false
        var limLoc: LimLoc? = null
        var sub: MathNode? = null
        var sup: MathNode? = null
        var body: MathNode = MathNode.Empty

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "narypr" -> {
                        var prDepth = 1
                        while (prDepth > 0) {
                            when (parser.next()) {
                                XmlPullParser.START_TAG -> when (localName(parser)) {
                                    "chr" -> {
                                        attrAnyNs(parser, "val")?.takeIf { it.isNotEmpty() }?.let { operator = it }
                                        skipSubtree(parser)
                                    }
                                    "limloc" -> {
                                        val v = attrAnyNs(parser, "val").orEmpty().lowercase(Locale.ROOT)
                                        limLoc = if (v == "undovr") LimLoc.UND_OVR else LimLoc.SUB_SUP
                                        skipSubtree(parser)
                                    }
                                    "subhide" -> {
                                        subHide = isTrueAttr(attrAnyNs(parser, "val"))
                                        skipSubtree(parser)
                                    }
                                    "suphide" -> {
                                        supHide = isTrueAttr(attrAnyNs(parser, "val"))
                                        skipSubtree(parser)
                                    }
                                    else -> prDepth++
                                }
                                XmlPullParser.END_TAG -> prDepth--
                                XmlPullParser.END_DOCUMENT -> break
                            }
                        }
                    }
                    "sub" -> sub = parseMathContainer(parser, ctx)
                    "sup" -> sup = parseMathContainer(parser, ctx)
                    "e" -> body = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }

        val resolvedLimLoc = limLoc ?: when (operator) {
            "\u2211", "\u220F", "\u22C2", "\u22C3" -> LimLoc.UND_OVR
            else -> LimLoc.SUB_SUP
        }
        return MathNode.Nary(
            operator = operator,
            sub = if (subHide || sub == MathNode.Empty) null else sub,
            sup = if (supHide || sup == MathNode.Empty) null else sup,
            body = body,
            subHide = subHide,
            supHide = supHide,
            limLoc = resolvedLimLoc
        )
    }

    private fun parseMathDelimiter(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var begChr = "("
        var endChr = ")"
        var sepChr = "|"
        var grow = true
        val elements = mutableListOf<MathNode>()

        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "dpr" -> {
                        var prDepth = 1
                        while (prDepth > 0) {
                            when (parser.next()) {
                                XmlPullParser.START_TAG -> when (localName(parser)) {
                                    "begchr" -> {
                                        begChr = attrAnyNs(parser, "val") ?: ""
                                        skipSubtree(parser)
                                    }
                                    "endchr" -> {
                                        endChr = attrAnyNs(parser, "val") ?: ""
                                        skipSubtree(parser)
                                    }
                                    "sepchr" -> {
                                        sepChr = attrAnyNs(parser, "val") ?: "|"
                                        skipSubtree(parser)
                                    }
                                    "grow" -> {
                                        grow = !isFalseAttr(attrAnyNs(parser, "val"))
                                        skipSubtree(parser)
                                    }
                                    else -> prDepth++
                                }
                                XmlPullParser.END_TAG -> prDepth--
                                XmlPullParser.END_DOCUMENT -> break
                            }
                        }
                    }
                    "e" -> elements += parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Delimiter(begChr, endChr, sepChr, elements, grow)
    }

    private fun parseMathEqArray(parser: XmlPullParser, ctx: ParseContext): MathNode {
        val rows = mutableListOf<MathNode>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "e" -> rows += parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.EquationArray(rows)
    }

    private fun parseMathMatrix(parser: XmlPullParser, ctx: ParseContext): MathNode {
        val rows = mutableListOf<List<MathNode>>()
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "mr" -> {
                        val row = mutableListOf<MathNode>()
                        var rDepth = 1
                        while (rDepth > 0) {
                            when (parser.next()) {
                                XmlPullParser.START_TAG -> {
                                    if (localName(parser) == "e") {
                                        row += parseMathContainer(parser, ctx)
                                    } else {
                                        rDepth++
                                    }
                                }
                                XmlPullParser.END_TAG -> rDepth--
                                XmlPullParser.END_DOCUMENT -> break
                            }
                        }
                        rows += row
                    }
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Matrix(rows)
    }

    private fun parseMathAccent(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var chr = "\u0302"
        var base: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "accpr" -> {
                        readPropertyVal(parser, "chr")?.takeIf { it.isNotEmpty() }?.let { chr = it }
                    }
                    "e" -> base = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Accent(base, chr)
    }

    private fun parseMathBar(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var pos = BarPos.BOT
        var base: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "barpr" -> {
                        val v = readPropertyVal(parser, "pos").orEmpty().lowercase(Locale.ROOT)
                        pos = if (v == "top") BarPos.TOP else BarPos.BOT
                    }
                    "e" -> base = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Bar(base, pos)
    }

    private fun parseMathGroupChr(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var chr = "\u23DF"
        var pos = BarPos.BOT
        var vertJc = BarPos.TOP
        var base: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "groupchrpr" -> {
                        var prDepth = 1
                        while (prDepth > 0) {
                            when (parser.next()) {
                                XmlPullParser.START_TAG -> when (localName(parser)) {
                                    "chr" -> {
                                        attrAnyNs(parser, "val")?.takeIf { it.isNotEmpty() }?.let { chr = it }
                                        skipSubtree(parser)
                                    }
                                    "pos" -> {
                                        val v = attrAnyNs(parser, "val").orEmpty().lowercase(Locale.ROOT)
                                        pos = if (v == "top") BarPos.TOP else BarPos.BOT
                                        skipSubtree(parser)
                                    }
                                    "vertjc" -> {
                                        val v = attrAnyNs(parser, "val").orEmpty().lowercase(Locale.ROOT)
                                        vertJc = if (v == "bot") BarPos.BOT else BarPos.TOP
                                        skipSubtree(parser)
                                    }
                                    else -> prDepth++
                                }
                                XmlPullParser.END_TAG -> prDepth--
                                XmlPullParser.END_DOCUMENT -> break
                            }
                        }
                    }
                    "e" -> base = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.GroupChr(base, chr, pos, vertJc)
    }

    private fun parseMathLimit(parser: XmlPullParser, ctx: ParseContext, lower: Boolean): MathNode {
        var base: MathNode = MathNode.Empty
        var limit: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "e" -> base = parseMathContainer(parser, ctx)
                    "lim" -> limit = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return if (lower) MathNode.LimitLower(base, limit) else MathNode.LimitUpper(base, limit)
    }

    private fun parseMathFunc(parser: XmlPullParser, ctx: ParseContext): MathNode {
        var name: MathNode = MathNode.Empty
        var arg: MathNode = MathNode.Empty
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> when (localName(parser)) {
                    "fname" -> name = parseMathContainer(parser, ctx)
                    "e" -> arg = parseMathContainer(parser, ctx)
                    else -> depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return MathNode.Function(name, arg)
    }

    private fun readPropertyVal(parser: XmlPullParser, childName: String): String? {
        var result: String? = null
        var depth = 1
        while (depth > 0) {
            val event = parser.next()
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (localName(parser).equals(childName, ignoreCase = true)) {
                        result = attrAnyNs(parser, "val")
                    }
                    depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return result
    }

    // ==================== Helpers ====================

    private fun readElementText(parser: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(parser.text.orEmpty())
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
        return sb.toString()
    }

    private fun skipSubtree(parser: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> break
            }
        }
    }

    private fun localName(parser: XmlPullParser): String =
        parser.name.orEmpty().substringAfter(':').lowercase(Locale.ROOT)

    private fun attr(parser: XmlPullParser, name: String): String? =
        attrAnyNs(parser, name)

    private fun attrAnyNs(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).equals(name, ignoreCase = true)) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun isWordNs(ns: String): Boolean =
        ns.isEmpty() || ns == NS_WORD_TRANSITIONAL || ns == NS_WORD_STRICT

    private fun isMathNs(ns: String): Boolean =
        ns.isEmpty() || ns == NS_MATH_TRANSITIONAL || ns == NS_MATH_STRICT

    private fun isMarkupCompatNs(ns: String): Boolean =
        ns.isEmpty() || ns == NS_MARKUP_COMPAT

    private fun isTrueAttr(value: String?): Boolean {
        if (value == null) return true
        val v = value.lowercase(Locale.ROOT)
        return v == "1" || v == "true" || v == "on"
    }

    private fun isFalseAttr(value: String?): Boolean {
        if (value == null) return false
        val v = value.lowercase(Locale.ROOT)
        return v == "0" || v == "false" || v == "off"
    }

    private fun parseHexColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removePrefix("#")
        if (cleaned.length != 6) return null
        val rgb = cleaned.toIntOrNull(16) ?: return null
        return (0xFF shl 24) or rgb
    }

    private fun parseShadingColor(parser: XmlPullParser, themeColors: Map<String, Int>): Int? {
        val fill = attr(parser, "fill")
        if (fill != null && !fill.equals("auto", ignoreCase = true) && !fill.equals("clear", ignoreCase = true)) {
            parseHexColor(fill)?.let { return it }
        }
        val themeFill = attr(parser, "themeFill")?.lowercase(Locale.ROOT)
        if (themeFill != null) {
            themeColors[themeFill]?.let { return it }
        }
        return null
    }

    private fun parseHighlightColor(name: String?): Int? = when (name?.lowercase(Locale.ROOT)) {
        "yellow" -> 0xFFFFFF00.toInt()
        "green" -> 0xFF00FF00.toInt()
        "cyan" -> 0xFF00FFFF.toInt()
        "magenta" -> 0xFFFF00FF.toInt()
        "blue" -> 0xFF0000FF.toInt()
        "red" -> 0xFFFF0000.toInt()
        "darkblue" -> 0xFF00008B.toInt()
        "darkcyan" -> 0xFF008B8B.toInt()
        "darkgreen" -> 0xFF006400.toInt()
        "darkmagenta" -> 0xFF8B008B.toInt()
        "darkred" -> 0xFF8B0000.toInt()
        "darkyellow" -> 0xFF808000.toInt()
        "darkgray" -> 0xFFA9A9A9.toInt()
        "lightgray" -> 0xFFD3D3D3.toInt()
        "black" -> 0xFF000000.toInt()
        "white" -> 0xFFFFFFFF.toInt()
        else -> null
    }
}
