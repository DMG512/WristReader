package com.example.wristreader

import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

internal enum class DocumentKind {
    PDF,
    ZIP_ARCHIVE,
    LEGACY_DOC_OR_ENCRYPTED,
    RTF,
    EMPTY,
    UNKNOWN
}

internal class DocxFormatException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

internal object DocumentFormatDetector {
    const val MIME_PDF = "application/pdf"
    const val MIME_DOCX =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MIME_DOCM = "application/vnd.ms-word.document.macroenabled.12"
    const val MIME_DOTX =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template"
    const val MIME_DOTM = "application/vnd.ms-word.template.macroenabled.12"

    private val DOCX_EXTENSIONS = listOf(".docx", ".docm", ".dotx", ".dotm")
    private val DOCX_MIMES = setOf(MIME_DOCX, MIME_DOCM, MIME_DOTX, MIME_DOTM)

    private val PDF_MAGIC = "%PDF-".toByteArray(StandardCharsets.US_ASCII)
    private val RTF_MAGIC = "{\\rtf".toByteArray(StandardCharsets.US_ASCII)
    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(),
        0xCF.toByte(),
        0x11.toByte(),
        0xE0.toByte(),
        0xA1.toByte(),
        0xB1.toByte(),
        0x1A.toByte(),
        0xE1.toByte()
    )

    fun normalizeMimeType(rawMime: String?): String =
        rawMime.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

    fun isPdfHint(rawMime: String?, displayName: String?, uriPath: String?): Boolean {
        if (normalizeMimeType(rawMime) == MIME_PDF) return true
        return hasExtension(displayName, listOf(".pdf")) || hasExtension(uriPath, listOf(".pdf"))
    }

    fun isDocxHint(rawMime: String?, displayName: String?, uriPath: String?): Boolean {
        if (normalizeMimeType(rawMime) in DOCX_MIMES) return true
        return hasExtension(displayName, DOCX_EXTENSIONS) || hasExtension(uriPath, DOCX_EXTENSIONS)
    }

    fun detectByMagicBytes(header: ByteArray): DocumentKind {
        if (header.isEmpty()) return DocumentKind.EMPTY

        if (isZipMagic(header)) return DocumentKind.ZIP_ARCHIVE
        if (startsWith(header, OLE2_MAGIC)) return DocumentKind.LEGACY_DOC_OR_ENCRYPTED
        if (startsWithAfterBomAndWhitespace(header, RTF_MAGIC)) return DocumentKind.RTF
        if (containsAtOffset(header, PDF_MAGIC, maxOffset = 1024 - PDF_MAGIC.size)) {
            return DocumentKind.PDF
        }
        return DocumentKind.UNKNOWN
    }

    private fun hasExtension(value: String?, extensions: List<String>): Boolean {
        if (value.isNullOrBlank()) return false
        val cleaned = value.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return extensions.any { cleaned.endsWith(it) }
    }

    private fun isZipMagic(header: ByteArray): Boolean {
        if (header.size < 4) return false
        return header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (
                (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                    (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                    (header[2] == 0x07.toByte() && header[3] == 0x08.toByte())
                )
    }

    private fun startsWith(header: ByteArray, prefix: ByteArray, offset: Int = 0): Boolean {
        if (offset < 0 || header.size - offset < prefix.size) return false
        for (i in prefix.indices) {
            if (header[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun startsWithAfterBomAndWhitespace(header: ByteArray, prefix: ByteArray): Boolean {
        var offset = 0
        if (
            header.size >= 3 &&
            header[0] == 0xEF.toByte() &&
            header[1] == 0xBB.toByte() &&
            header[2] == 0xBF.toByte()
        ) {
            offset = 3
        }
        while (offset < header.size) {
            val b = header[offset].toInt() and 0xFF
            if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
                offset++
            } else {
                break
            }
        }
        return startsWith(header, prefix, offset)
    }

    private fun containsAtOffset(header: ByteArray, needle: ByteArray, maxOffset: Int): Boolean {
        if (header.size < needle.size) return false
        val lastStart = minOf(header.size - needle.size, maxOffset)
        for (offset in 0..lastStart) {
            if (startsWith(header, needle, offset)) return true
        }
        return false
    }
}

internal object DocxParser {
    const val MAX_ARCHIVE_BYTES = 100L * 1024 * 1024
    const val MAX_XML_BYTES = 30 * 1024 * 1024
    const val MAX_PARAGRAPH_CHARS = 4_000
    const val MAX_EXTRACTED_CHARS = 5_000_000

    private const val MAX_RELS_BYTES = 2 * 1024 * 1024
    private const val MAX_FALLBACK_STREAM_TOTAL_BYTES = 24 * 1024 * 1024
    private const val TRUNCATION_NOTICE = "[Документ слишком большой — показана первая часть]"

    private const val NS_WORD_TRANSITIONAL =
        "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val NS_WORD_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main"
    private const val NS_MATH_TRANSITIONAL =
        "http://schemas.openxmlformats.org/officeDocument/2006/math"
    private const val NS_MATH_STRICT = "http://purl.oclc.org/ooxml/officeDocument/math"
    private const val NS_DRAWING_TRANSITIONAL =
        "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val NS_DRAWING_STRICT = "http://purl.oclc.org/ooxml/drawingml/main"
    private const val NS_MARKUP_COMPAT =
        "http://schemas.openxmlformats.org/markup-compatibility/2006"

    private val WORD_DOCUMENT_REGEX = Regex("^word/document\\d*\\.xml$")
    private val HEADER_REGEX = Regex("^word/header\\d*\\.xml$")
    private val FOOTER_REGEX = Regex("^word/footer\\d*\\.xml$")
    private val FOOTNOTES_REGEX = Regex("^word/footnotes?\\d*\\.xml$")
    private val ENDNOTES_REGEX = Regex("^word/endnotes?\\d*\\.xml$")
    private val COMMENTS_REGEX = Regex("^word/comments?\\d*\\.xml$")
    private val NUMBER_REGEX = Regex("\\d+")

    private data class AltFrame(
        var inChoice: Boolean = false,
        var choiceHasText: Boolean = false
    )

    private data class ParagraphBuffer(
        val builder: StringBuilder = StringBuilder(),
        val ignored: Boolean = false
    )

    private data class IndexedEntry(
        val normalizedName: String,
        val lowerName: String,
        val zipEntry: ZipEntry
    )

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

    fun readFromFile(
        file: File,
        looksLikeDocx: Boolean,
        parserFactory: () -> XmlPullParser
    ): List<String> {
        return try {
            ZipFile(file).use { zip ->
                readFromZipFile(zip, looksLikeDocx, parserFactory)
            }
        } catch (zipError: ZipException) {
            // Fall back to sequential stream parsing if central directory is damaged.
            file.inputStream().use { stream ->
                readFromZipInputStream(stream, looksLikeDocx, parserFactory, zipError)
            }
        }
    }

    internal fun readFromZipInputStream(
        input: InputStream,
        looksLikeDocx: Boolean,
        parserFactory: () -> XmlPullParser,
        primaryZipError: Throwable? = null
    ): List<String> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBuffered = 0

        try {
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val normalized = normalizeEntryName(entry.name)
                    if (!entry.isDirectory && normalized != null) {
                        val lower = normalized.lowercase(Locale.ROOT)
                        if (isRelevantArchiveEntry(lower)) {
                            val remaining = MAX_FALLBACK_STREAM_TOTAL_BYTES - totalBuffered
                            if (remaining <= 0) {
                                throw DocxFormatException("DOCX слишком большой для часов")
                            }
                            val entryLimit = when (lower) {
                                "mimetype" -> minOf(512, remaining)
                                "_rels/.rels" -> minOf(MAX_RELS_BYTES, remaining)
                                else -> minOf(MAX_XML_BYTES, remaining)
                            }
                            val bytes = readBytesWithLimit(zip, entryLimit)
                            totalBuffered += bytes.size
                            entries[lower] = bytes
                        } else if (
                            lower == "xl/workbook.xml" ||
                            lower == "ppt/presentation.xml" ||
                            lower == "encryptioninfo" ||
                            lower == "encryptedpackage"
                        ) {
                            entries[lower] = ByteArray(0)
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (error: DocxFormatException) {
            throw error
        } catch (error: ZipException) {
            if (entries.isEmpty()) {
                val message = if (looksLikeDocx) {
                    "Файл DOCX повреждён или не до конца скачан"
                } else {
                    "Не удалось открыть архив документа"
                }
                throw DocxFormatException(message, primaryZipError ?: error)
            }
        } catch (error: IOException) {
            if (entries.isEmpty()) {
                val message = if (looksLikeDocx) {
                    "Файл DOCX повреждён или не до конца скачан"
                } else {
                    "Не удалось прочитать документ"
                }
                throw DocxFormatException(message, primaryZipError ?: error)
            }
        }

        return extractParagraphs(
            entryNames = entries.keys.toList(),
            looksLikeDocx = looksLikeDocx,
            openEntry = { lower -> entries[lower]?.let { ByteArrayInputStream(it) } },
            parserFactory = parserFactory
        )
    }

    private fun readFromZipFile(
        zip: ZipFile,
        looksLikeDocx: Boolean,
        parserFactory: () -> XmlPullParser
    ): List<String> {
        val byLower = linkedMapOf<String, IndexedEntry>()
        val enumeration = zip.entries()
        while (enumeration.hasMoreElements()) {
            val entry = enumeration.nextElement()
            if (entry.isDirectory) continue
            val normalized = normalizeEntryName(entry.name) ?: continue
            val lower = normalized.lowercase(Locale.ROOT)
            byLower.putIfAbsent(lower, IndexedEntry(normalized, lower, entry))
        }

        return extractParagraphs(
            entryNames = byLower.keys.toList(),
            looksLikeDocx = looksLikeDocx,
            openEntry = { lower -> byLower[lower]?.let { zip.getInputStream(it.zipEntry) } },
            parserFactory = parserFactory
        )
    }

    private fun extractParagraphs(
        entryNames: List<String>,
        looksLikeDocx: Boolean,
        openEntry: (String) -> InputStream?,
        parserFactory: () -> XmlPullParser
    ): List<String> {
        val lowerSet = entryNames.toSet()

        if ("mimetype" in lowerSet) {
            val mimeText = openEntry("mimetype")?.use { stream ->
                readBytesWithLimit(stream, 512).toString(StandardCharsets.UTF_8).trim()
                    .lowercase(Locale.ROOT)
            }.orEmpty()
            if (mimeText.contains("opendocument")) {
                throw DocxFormatException(
                    "Формат ODT не поддерживается. Сохраните файл как PDF или DOCX."
                )
            }
        }

        if ("encryptioninfo" in lowerSet || "encryptedpackage" in lowerSet) {
            throw DocxFormatException("Защищённый паролем DOCX не поддерживается")
        }

        val relsTarget = if ("_rels/.rels" in lowerSet) {
            openEntry("_rels/.rels")?.use { stream ->
                findMainDocumentTarget(stream, parserFactory)
            }
        } else {
            null
        }

        val mainEntry = resolveMainDocumentEntry(relsTarget, lowerSet)
        val supplementaryEntries = findSupplementaryEntries(entryNames)

        if (mainEntry == null && supplementaryEntries.isEmpty()) {
            when {
                relsTarget?.startsWith("xl/") == true || "xl/workbook.xml" in lowerSet ->
                    throw DocxFormatException(
                        "Это таблица Excel (XLSX), а не DOCX. Выберите PDF или DOCX."
                    )
                relsTarget?.startsWith("ppt/") == true || "ppt/presentation.xml" in lowerSet ->
                    throw DocxFormatException(
                        "Это презентация PowerPoint (PPTX), а не DOCX. Выберите PDF или DOCX."
                    )
                looksLikeDocx ->
                    throw DocxFormatException("В DOCX не найден основной текст")
                else ->
                    throw DocxFormatException("Формат не поддерживается. Выберите PDF или DOCX.")
            }
        }

        val paragraphs = mutableListOf<String>()
        var extractedChars = 0
        var truncated = false

        if (mainEntry != null) {
            val stream = openEntry(mainEntry)
                ?: throw DocxFormatException("В DOCX не найден основной текст")
            val result = stream.use { raw ->
                parseWordXml(
                    input = raw,
                    parserFactory = parserFactory,
                    remainingChars = MAX_EXTRACTED_CHARS - extractedChars
                )
            }
            paragraphs += result.paragraphs
            extractedChars += result.charsUsed
            truncated = result.truncated
        }

        if (paragraphs.isEmpty() && !truncated) {
            for (part in supplementaryEntries) {
                val remaining = MAX_EXTRACTED_CHARS - extractedChars
                if (remaining <= 0) {
                    truncated = true
                    break
                }
                val partStream = openEntry(part) ?: continue
                val result = partStream.use { raw ->
                    parseWordXml(
                        input = raw,
                        parserFactory = parserFactory,
                        remainingChars = remaining
                    )
                }
                paragraphs += result.paragraphs
                extractedChars += result.charsUsed
                if (result.truncated) {
                    truncated = true
                    break
                }
            }
        }

        if (truncated) {
            paragraphs += TRUNCATION_NOTICE
        }

        if (paragraphs.isEmpty()) {
            throw DocxFormatException(
                "В DOCX не найден текст (возможно, документ содержит только изображения)"
            )
        }
        return paragraphs
    }

    private fun resolveMainDocumentEntry(relsTarget: String?, lowerSet: Set<String>): String? {
        if (relsTarget != null) {
            val lowerTarget = relsTarget.lowercase(Locale.ROOT)
            if (lowerTarget in lowerSet && !lowerTarget.startsWith("xl/") && !lowerTarget.startsWith("ppt/")) {
                return lowerTarget
            }
        }
        if ("word/document.xml" in lowerSet) return "word/document.xml"
        return lowerSet
            .filter { WORD_DOCUMENT_REGEX.matches(it) }
            .sortedWith(naturalOrderComparator)
            .firstOrNull()
    }

    private fun findSupplementaryEntries(entryNames: List<String>): List<String> {
        val headers = entryNames.filter { HEADER_REGEX.matches(it) }.sortedWith(naturalOrderComparator)
        val footnotes = entryNames.filter { FOOTNOTES_REGEX.matches(it) }.sortedWith(naturalOrderComparator)
        val endnotes = entryNames.filter { ENDNOTES_REGEX.matches(it) }.sortedWith(naturalOrderComparator)
        val footers = entryNames.filter { FOOTER_REGEX.matches(it) }.sortedWith(naturalOrderComparator)
        val comments = entryNames.filter { COMMENTS_REGEX.matches(it) }.sortedWith(naturalOrderComparator)
        return headers + footnotes + endnotes + footers + comments
    }

    private fun isRelevantArchiveEntry(lowerName: String): Boolean {
        return lowerName == "mimetype" ||
            lowerName == "_rels/.rels" ||
            WORD_DOCUMENT_REGEX.matches(lowerName) ||
            HEADER_REGEX.matches(lowerName) ||
            FOOTER_REGEX.matches(lowerName) ||
            FOOTNOTES_REGEX.matches(lowerName) ||
            ENDNOTES_REGEX.matches(lowerName) ||
            COMMENTS_REGEX.matches(lowerName)
    }

    internal fun normalizeEntryName(rawName: String): String? {
        val unified = rawName.replace('\\', '/').trim()
        if (unified.isEmpty() || unified.endsWith('/')) return null
        val segments = ArrayDeque<String>()
        for (part in unified.split('/')) {
            when (part) {
                "", "." -> continue
                ".." -> {
                    if (segments.isEmpty()) return null
                    segments.removeLast()
                }
                else -> segments.addLast(part)
            }
        }
        if (segments.isEmpty()) return null
        return segments.joinToString("/")
    }

    private fun decodeRelationshipTarget(rawTarget: String): String {
        val plusSafe = rawTarget.replace("+", "%2B")
        return try {
            URLDecoder.decode(plusSafe, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            rawTarget
        }
    }

    internal fun findMainDocumentTarget(
        relsInput: InputStream,
        parserFactory: () -> XmlPullParser
    ): String? {
        return try {
            val bounded = BoundedInputStream(relsInput, MAX_RELS_BYTES)
            val parser = parserFactory()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(stripUtf8Bom(bounded), null)

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localName(parser) == "relationship") {
                    val targetMode = parser.getAttributeValue(null, "TargetMode").orEmpty()
                    val type = parser.getAttributeValue(null, "Type").orEmpty()
                    val target = parser.getAttributeValue(null, "Target").orEmpty()
                    if (
                        !targetMode.equals("External", ignoreCase = true) &&
                        type.endsWith("/officeDocument", ignoreCase = true) &&
                        target.isNotBlank()
                    ) {
                        val decoded = decodeRelationshipTarget(target)
                        val normalized = normalizeEntryName(decoded)
                        if (normalized != null) return normalized
                    }
                }
                event = parser.next()
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private data class ParseResult(
        val paragraphs: List<String>,
        val charsUsed: Int,
        val truncated: Boolean
    )

    private fun parseWordXml(
        input: InputStream,
        parserFactory: () -> XmlPullParser,
        remainingChars: Int = MAX_EXTRACTED_CHARS
    ): ParseResult {
        val bounded = BoundedInputStream(input, MAX_XML_BYTES)
        val parser = parserFactory()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(stripUtf8Bom(bounded), null)

        val paragraphs = mutableListOf<String>()
        val paragraphStack = ArrayDeque<ParagraphBuffer>()
        val orphanBuffer = StringBuilder()
        val altStack = ArrayDeque<AltFrame>()
        val fallbackStack = ArrayDeque<Boolean>()

        var textDepth = 0
        var deletedDepth = 0
        var skipDepth = 0
        var charsUsed = 0
        var truncated = false

        fun flushBuffer(builder: StringBuilder) {
            if (builder.isEmpty() || truncated) return
            val trimmed = builder.toString().trim()
            builder.setLength(0)
            if (trimmed.isEmpty()) return

            var start = 0
            while (start < trimmed.length) {
                val allowed = remainingChars - charsUsed
                if (allowed <= 0) {
                    truncated = true
                    return
                }
                val end = nextChunkEnd(trimmed, start, minOf(MAX_PARAGRAPH_CHARS, allowed))
                val chunk = trimmed.substring(start, end).trim()
                if (chunk.isNotEmpty()) {
                    paragraphs += chunk
                    charsUsed += chunk.length
                }
                start = end
                while (start < trimmed.length && trimmed[start].isWhitespace()) {
                    start++
                }
                if (start < trimmed.length && charsUsed >= remainingChars) {
                    truncated = true
                    return
                }
            }
        }

        fun currentTargetBuilder(): StringBuilder? {
            if (skipDepth > 0 || deletedDepth > 0) return null
            val top = paragraphStack.lastOrNull()
            return when {
                top == null -> orphanBuffer
                top.ignored -> null
                else -> top.builder
            }
        }

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && !truncated) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isMarkupCompatNs(ns) && name == "alternatecontent" -> {
                            altStack.addLast(AltFrame())
                        }
                        isMarkupCompatNs(ns) && name == "choice" -> {
                            altStack.lastOrNull()?.inChoice = true
                        }
                        isMarkupCompatNs(ns) && name == "fallback" -> {
                            val shouldSkip = altStack.lastOrNull()?.choiceHasText == true
                            fallbackStack.addLast(shouldSkip)
                            if (shouldSkip) skipDepth++
                        }
                        isWordNs(ns) && name == "del" -> {
                            deletedDepth++
                        }
                        isParagraphNs(ns) && name == "p" -> {
                            if (paragraphStack.isEmpty() && skipDepth == 0 && deletedDepth == 0) {
                                flushBuffer(orphanBuffer)
                            }
                            paragraphStack.addLast(
                                ParagraphBuffer(ignored = skipDepth > 0 || deletedDepth > 0)
                            )
                        }
                        isTextNs(ns) && name == "t" -> {
                            textDepth++
                        }
                        isWordNs(ns) && name == "tab" -> {
                            val target = currentTargetBuilder()
                            if (target != null) target.append(' ')
                        }
                        isWordNs(ns) && (name == "br" || name == "cr") -> {
                            val target = currentTargetBuilder()
                            if (target != null) target.append('\n')
                        }
                        isWordNs(ns) && name == "nobreakhyphen" -> {
                            val target = currentTargetBuilder()
                            if (target != null) target.append('-')
                        }
                    }
                }

                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    if (textDepth > 0 && skipDepth == 0 && deletedDepth == 0) {
                        val text = parser.text.orEmpty()
                        if (text.isNotEmpty()) {
                            currentTargetBuilder()?.append(text)
                            if (text.any { !it.isWhitespace() }) {
                                for (frame in altStack) {
                                    if (frame.inChoice) frame.choiceHasText = true
                                }
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val ns = parser.namespace.orEmpty()
                    val name = localName(parser)
                    when {
                        isTextNs(ns) && name == "t" -> {
                            if (textDepth > 0) textDepth--
                        }
                        isParagraphNs(ns) && name == "p" -> {
                            val buffer = paragraphStack.removeLastOrNull()
                            if (buffer != null && !buffer.ignored) {
                                flushBuffer(buffer.builder)
                            }
                        }
                        isWordNs(ns) && name == "del" -> {
                            if (deletedDepth > 0) deletedDepth--
                        }
                        isMarkupCompatNs(ns) && name == "fallback" -> {
                            val wasSkipped = fallbackStack.removeLastOrNull() ?: false
                            if (wasSkipped && skipDepth > 0) skipDepth--
                        }
                        isMarkupCompatNs(ns) && name == "choice" -> {
                            altStack.lastOrNull()?.inChoice = false
                        }
                        isMarkupCompatNs(ns) && name == "alternatecontent" -> {
                            altStack.removeLastOrNull()
                        }
                    }
                }
            }
            event = parser.next()
        }

        if (!truncated) {
            while (paragraphStack.isNotEmpty() && !truncated) {
                val buffer = paragraphStack.removeLast()
                if (!buffer.ignored) flushBuffer(buffer.builder)
            }
            flushBuffer(orphanBuffer)
        }

        return ParseResult(paragraphs, charsUsed, truncated)
    }

    private fun nextChunkEnd(text: String, start: Int, maxLen: Int): Int {
        val tentativeEnd = start + maxLen
        if (tentativeEnd >= text.length) return text.length
        val searchFloor = start + maxLen / 2
        val newlineIndex = text.lastIndexOf('\n', tentativeEnd)
        if (newlineIndex >= searchFloor) return newlineIndex
        val spaceIndex = text.lastIndexOf(' ', tentativeEnd)
        if (spaceIndex >= searchFloor) return spaceIndex
        return tentativeEnd
    }

    private fun localName(parser: XmlPullParser): String {
        val raw = parser.name.orEmpty()
        return raw.substringAfter(':').lowercase(Locale.ROOT)
    }

    private fun isWordNs(ns: String): Boolean =
        ns.isEmpty() || ns == NS_WORD_TRANSITIONAL || ns == NS_WORD_STRICT

    private fun isParagraphNs(ns: String): Boolean =
        isWordNs(ns) || ns == NS_DRAWING_TRANSITIONAL || ns == NS_DRAWING_STRICT

    private fun isTextNs(ns: String): Boolean =
        isParagraphNs(ns) || ns == NS_MATH_TRANSITIONAL || ns == NS_MATH_STRICT

    private fun isMarkupCompatNs(ns: String): Boolean =
        ns.isEmpty() || ns == NS_MARKUP_COMPAT

    private fun stripUtf8Bom(raw: InputStream): InputStream {
        val buffered = if (raw is BufferedInputStream) raw else BufferedInputStream(raw, 8 * 1024)
        buffered.mark(4)
        val b0 = buffered.read()
        val b1 = buffered.read()
        val b2 = buffered.read()
        if (!(b0 == 0xEF && b1 == 0xBB && b2 == 0xBF)) {
            buffered.reset()
        }
        // Tolerate leading ASCII whitespace before <?xml in non-compliant DOCX generators.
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

    private fun readBytesWithLimit(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw DocxFormatException("DOCX слишком большой для часов")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private val naturalOrderComparator = Comparator<String> { a, b ->
        val numA = NUMBER_REGEX.find(a)?.value?.toIntOrNull()
        val numB = NUMBER_REGEX.find(b)?.value?.toIntOrNull()
        when {
            numA != null && numB != null && numA != numB -> numA.compareTo(numB)
            else -> a.compareTo(b)
        }
    }
}
