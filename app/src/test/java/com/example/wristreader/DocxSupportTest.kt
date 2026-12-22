package com.example.wristreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kxml2.io.KXmlParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxSupportTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun parser() = KXmlParser()

    private fun writeZip(vararg entries: Pair<String, ByteArray>): File {
        val file = tempFolder.newFile("test-${System.nanoTime()}.docx")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun wordDoc(body: String, ns: String = NS_WORD): ByteArray {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<w:document xmlns:w=\"$ns\" " +
            "xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\" " +
            "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" " +
            "xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\">" +
            "<w:body>$body</w:body></w:document>"
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    @Test
    fun parsesCyrillicRunsTabsBreaksAndHyphens() {
        val file = writeZip(
            "word/document.xml" to wordDoc(
                """
                <w:p>
                  <w:r><w:t>Привет,</w:t></w:r>
                  <w:r><w:t xml:space="preserve"> мир</w:t></w:r>
                  <w:r><w:tab/><w:t>2026</w:t></w:r>
                  <w:r><w:br/><w:t>Вторая</w:t><w:noBreakHyphen/><w:t>строка</w:t></w:r>
                </w:p>
                <w:p><w:r><w:t>Абзац &amp; &lt;второй&gt;</w:t></w:r></w:p>
                """.trimIndent()
            )
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(
            listOf("Привет, мир 2026\nВторая-строка", "Абзац & <второй>"),
            paragraphs
        )
    }

    @Test
    fun parsesStrictOoxmlDocument() {
        val strictRels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1"
                Type="http://purl.oclc.org/ooxml/officeDocument/relationships/officeDocument"
                Target="word/document2.xml"/>
            </Relationships>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val file = writeZip(
            "_rels/.rels" to strictRels,
            "word/document2.xml" to wordDoc(
                "<w:p><w:r><w:t>Strict OOXML текст</w:t></w:r></w:p>",
                ns = "http://purl.oclc.org/ooxml/wordprocessingml/main"
            )
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Strict OOXML текст"), paragraphs)
    }

    @Test
    fun resolvesCaseInsensitiveAndBackslashPathsAndLeadingSlashRels() {
        val rels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1"
                Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"
                Target="/word/my%20doc.xml"/>
            </Relationships>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val file = writeZip(
            "_RELS\\.RELS" to rels,
            "Word\\My Doc.xml" to wordDoc("<w:p><w:r><w:t>Нестандартный путь</w:t></w:r></w:p>")
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Нестандартный путь"), paragraphs)
    }

    @Test
    fun handlesNestedParagraphsAndTextboxesWithoutLosingOuterText() {
        val file = writeZip(
            "word/document.xml" to wordDoc(
                """
                <w:p>
                  <w:r><w:t>До </w:t></w:r>
                  <w:r>
                    <w:drawing>
                      <w:txbxContent>
                        <w:p><w:r><w:t>Врезка</w:t></w:r></w:p>
                      </w:txbxContent>
                    </w:drawing>
                  </w:r>
                  <w:r><w:t>после</w:t></w:r>
                </w:p>
                """.trimIndent()
            )
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Врезка", "До после"), paragraphs)
    }

    @Test
    fun deduplicatesAlternateContentFallbackWhenChoiceHasText() {
        val file = writeZip(
            "word/document.xml" to wordDoc(
                """
                <mc:AlternateContent>
                  <mc:Choice Requires="wps">
                    <w:p><w:r><w:t>Из Choice</w:t></w:r></w:p>
                  </mc:Choice>
                  <mc:Fallback>
                    <w:p><w:r><w:t>Из Fallback дубль</w:t></w:r></w:p>
                  </mc:Fallback>
                </mc:AlternateContent>
                <mc:AlternateContent>
                  <mc:Choice Requires="wps">
                    <w:p/>
                  </mc:Choice>
                  <mc:Fallback>
                    <w:p><w:r><w:t>Только в Fallback</w:t></w:r></w:p>
                  </mc:Fallback>
                </mc:AlternateContent>
                """.trimIndent()
            )
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Из Choice", "Только в Fallback"), paragraphs)
    }

    @Test
    fun skipsDeletedTrackChangesAndHandlesNestedTagInsideTextElement() {
        val file = writeZip(
            "word/document.xml" to wordDoc(
                """
                <w:p>
                  <w:r><w:t>Оставить</w:t></w:r>
                  <w:del><w:r><w:delText>Удалено</w:delText></w:r><w:r><w:t>Тоже удалено</w:t></w:r></w:del>
                  <w:ins><w:r><w:t> Добавлено</w:t></w:r></w:ins>
                </w:p>
                <w:p>
                  <w:r><w:t>Часть <w:bookmarkStart/>1</w:t></w:r>
                  <m:oMath><m:r><m:t> x=2</m:t></m:r></m:oMath>
                </w:p>
                """.trimIndent()
            )
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Оставить Добавлено", "Часть 1 x=2"), paragraphs)
    }

    @Test
    fun parsesUtf8BomAndUtf16LeDocumentXml() {
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            wordDoc("<w:p><w:r><w:t>С BOM</w:t></w:r></w:p>")
        val fileBom = writeZip("word/document.xml" to utf8Bom)
        assertEquals(
            listOf("С BOM"),
            DocxParser.readFromFile(fileBom, looksLikeDocx = true, ::parser)
        )

        val utf16Xml = """
            <?xml version="1.0" encoding="UTF-16"?>
            <w:document xmlns:w="$NS_WORD">
              <w:body><w:p><w:r><w:t>Текст UTF-16</w:t></w:r></w:p></w:body>
            </w:document>
        """.trimIndent()
        val utf16Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            utf16Xml.toByteArray(StandardCharsets.UTF_16LE)
        val fileUtf16 = writeZip("word/document.xml" to utf16Bytes)
        assertEquals(
            listOf("Текст UTF-16"),
            DocxParser.readFromFile(fileUtf16, looksLikeDocx = true, ::parser)
        )

        val leadingSpaces = ("\n  " + String(wordDoc("<w:p><w:r><w:t>С пробелами</w:t></w:r></w:p>"), StandardCharsets.UTF_8))
            .toByteArray(StandardCharsets.UTF_8)
        val fileSpaces = writeZip("word/document.xml" to leadingSpaces)
        assertEquals(
            listOf("С пробелами"),
            DocxParser.readFromFile(fileSpaces, looksLikeDocx = true, ::parser)
        )
    }

    @Test
    fun skipsLargeStoredEntryBeforeDocumentXml() {
        val largeImage = ByteArray(2 * 1024 * 1024) { 42 }
        val file = tempFolder.newFile("with-media.docx")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            val mediaEntry = ZipEntry("word/media/image1.bin").apply {
                method = ZipEntry.STORED
                size = largeImage.size.toLong()
                compressedSize = largeImage.size.toLong()
                crc = CRC32().apply { update(largeImage) }.value
            }
            zip.putNextEntry(mediaEntry)
            zip.write(largeImage)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write(wordDoc("<w:p><w:r><w:t>После картинки</w:t></w:r></w:p>"))
            zip.closeEntry()
        }

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("После картинки"), paragraphs)
    }

    @Test
    fun fallsBackToHeadersAndFootnotesWhenDocumentBodyIsEmpty() {
        val file = writeZip(
            "word/document.xml" to wordDoc("<w:p/>"),
            "word/header1.xml" to wordDoc("<w:p><w:r><w:t>Заголовок колонтитула</w:t></w:r></w:p>"),
            "word/footnotes.xml" to wordDoc("<w:p><w:r><w:t>Сноска 1</w:t></w:r></w:p>")
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertEquals(listOf("Заголовок колонтитула", "Сноска 1"), paragraphs)
    }

    @Test
    fun splitsVeryLongParagraphsIntoChunks() {
        val longText = buildString {
            repeat(600) {
                append("слово12345 ")
            }
        }.trim()
        val file = writeZip(
            "word/document.xml" to wordDoc("<w:p><w:r><w:t>$longText</w:t></w:r></w:p>")
        )

        val paragraphs = DocxParser.readFromFile(file, looksLikeDocx = true, ::parser)
        assertTrue(paragraphs.size > 1)
        assertTrue(paragraphs.all { it.length <= DocxParser.MAX_PARAGRAPH_CHARS })
        assertEquals(longText, paragraphs.joinToString(" "))
    }

    @Test
    fun rejectsOdtXlsxPptxAndEncryptedContainersWithClearMessages() {
        val odt = writeZip(
            "mimetype" to "application/vnd.oasis.opendocument.text".toByteArray(StandardCharsets.UTF_8),
            "content.xml" to "<office:document-content/>".toByteArray(StandardCharsets.UTF_8)
        )
        assertThrowsMessage("ODT") {
            DocxParser.readFromFile(odt, looksLikeDocx = false, ::parser)
        }

        val xlsx = writeZip("xl/workbook.xml" to "<workbook/>".toByteArray(StandardCharsets.UTF_8))
        assertThrowsMessage("XLSX") {
            DocxParser.readFromFile(xlsx, looksLikeDocx = false, ::parser)
        }

        val pptx = writeZip("ppt/presentation.xml" to "<presentation/>".toByteArray(StandardCharsets.UTF_8))
        assertThrowsMessage("PPTX") {
            DocxParser.readFromFile(pptx, looksLikeDocx = false, ::parser)
        }

        val encrypted = writeZip("EncryptedPackage" to byteArrayOf(1, 2, 3))
        assertThrowsMessage("паролем") {
            DocxParser.readFromFile(encrypted, looksLikeDocx = true, ::parser)
        }
    }

    @Test
    fun readsViaZipInputStreamFallback() {
        val file = writeZip(
            "word/document.xml" to wordDoc("<w:p><w:r><w:t>Fallback ZIP</w:t></w:r></w:p>")
        )
        val paragraphs = DocxParser.readFromZipInputStream(
            input = ByteArrayInputStream(file.readBytes()),
            looksLikeDocx = true,
            parserFactory = ::parser
        )
        assertEquals(listOf("Fallback ZIP"), paragraphs)
    }

    @Test
    fun detectsFormatsFromMagicBytesAndHints() {
        assertEquals(
            DocumentKind.ZIP_ARCHIVE,
            DocumentFormatDetector.detectByMagicBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        )
        assertEquals(
            DocumentKind.PDF,
            DocumentFormatDetector.detectByMagicBytes("  %PDF-1.7".toByteArray(StandardCharsets.US_ASCII))
        )
        assertEquals(
            DocumentKind.LEGACY_DOC_OR_ENCRYPTED,
            DocumentFormatDetector.detectByMagicBytes(
                byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte())
            )
        )
        assertEquals(
            DocumentKind.RTF,
            DocumentFormatDetector.detectByMagicBytes("{\\rtf1\\ansi".toByteArray(StandardCharsets.US_ASCII))
        )
        assertEquals(DocumentKind.EMPTY, DocumentFormatDetector.detectByMagicBytes(ByteArray(0)))

        assertTrue(
            DocumentFormatDetector.isDocxHint(
                rawMime = "${DocumentFormatDetector.MIME_DOCX}; charset=binary",
                displayName = "file",
                uriPath = null
            )
        )
        assertTrue(
            DocumentFormatDetector.isDocxHint(
                rawMime = "application/octet-stream",
                displayName = "document",
                uriPath = "/Download/notes.DOCX"
            )
        )
        assertEquals(
            "word/document.xml",
            DocxParser.normalizeEntryName("./Word\\../word/document.xml")
        )
        assertEquals(null, DocxParser.normalizeEntryName("../../etc/passwd"))
    }

    private fun assertThrowsMessage(expectedSubstring: String, block: () -> Unit) {
        try {
            block()
            fail("Expected DocxFormatException containing '$expectedSubstring'")
        } catch (error: DocxFormatException) {
            assertTrue(
                "Expected '$expectedSubstring' in '${error.message}'",
                error.message.orEmpty().contains(expectedSubstring, ignoreCase = true)
            )
        }
    }

    companion object {
        private const val NS_WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    }
}
