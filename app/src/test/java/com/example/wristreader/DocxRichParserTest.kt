package com.example.wristreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.kxml2.io.KXmlParser
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxRichParserTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun parser() = KXmlParser()

    private fun writeZip(vararg entries: Pair<String, ByteArray>): File {
        val file = tempFolder.newFile("rich-${System.nanoTime()}.docx")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    @Test
    fun parsesStylesFontSize5PtColorsAndInlineImages() {
        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:styles xmlns:w="$NS_WORD">
              <w:docDefaults>
                <w:rPrDefault>
                  <w:rPr><w:sz w:val="10"/></w:rPr>
                </w:rPrDefault>
              </w:docDefaults>
              <w:style w:type="paragraph" w:styleId="TitleBlue">
                <w:pPr><w:jc w:val="center"/></w:pPr>
                <w:rPr><w:b/><w:color w:val="1F4E79"/><w:sz w:val="16"/></w:rPr>
              </w:style>
            </w:styles>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val relsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rImg1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/chart.png"/>
            </Relationships>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val docXml = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<w:document xmlns:w=\"$NS_WORD\" xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" " +
                "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
                "<w:body>" +
                "<w:p><w:pPr><w:pStyle w:val=\"TitleBlue\"/></w:pPr><w:r><w:t>Заголовок</w:t></w:r></w:p>" +
                "<w:p><w:r><w:t>Мелкий текст 5pt</w:t></w:r>" +
                "<w:r><w:drawing><wp:inline><wp:extent cx=\"1270000\" cy=\"635000\"/><a:graphic><a:graphicData><pic:pic xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">" +
                "<pic:blipFill><a:blip r:embed=\"rImg1\"/><a:srcRect l=\"10000\" r=\"10000\"/></pic:blipFill>" +
                "</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>" +
                "</w:body></w:document>"
            ).toByteArray(StandardCharsets.UTF_8)

        val file = writeZip(
            "word/styles.xml" to stylesXml,
            "word/_rels/document.xml.rels" to relsXml,
            "word/media/chart.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
            "word/document.xml" to docXml
        )

        val doc = DocxRichParser.parse(file, ::parser)
        assertEquals(1, doc.sections.size)
        val blocks = doc.sections[0].blocks
        assertEquals(2, blocks.size)

        val title = blocks[0] as DocxBlock.Paragraph
        assertEquals(TextAlignMode.CENTER, title.props.alignment)
        val titleRun = title.items[0] as ParagraphItem.Text
        assertEquals(8f, titleRun.style.fontSizePt, 0.01f)
        assertTrue(titleRun.style.bold)
        assertEquals(0xFF1F4E79.toInt(), titleRun.style.color)

        val body = blocks[1] as DocxBlock.Paragraph
        val bodyRun = body.items[0] as ParagraphItem.Text
        assertEquals(5f, bodyRun.style.fontSizePt, 0.01f)
        val image = body.items[1] as ParagraphItem.Image
        assertEquals("word/media/chart.png", image.entryPath)
        assertEquals(100f, image.widthPt, 0.1f)
        assertEquals(50f, image.heightPt, 0.1f)
        assertNotNull(image.crop)
        assertEquals(0.1f, image.crop!!.leftFrac, 0.001f)
        assertEquals(5f, DocxSession.computeBaseFontSizePt(doc), 0.01f)
    }

    @Test
    fun parsesOmmlFractionsRadicalsNarySystemsAccentsAndGroupChr() {
        val docXml = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<w:document xmlns:w=\"$NS_WORD\" xmlns:m=\"$NS_MATH\">" +
                "<w:body><w:p>" +
                "<m:oMathPara><m:oMath>" +
                "<m:f><m:num><m:acc><m:accPr><m:chr m:val=\"\u0307\"/></m:accPr><m:e><m:r><m:t>I</m:t></m:r></m:e></m:acc></m:num>" +
                "<m:den><m:rad><m:radPr><m:degHide m:val=\"1\"/></m:radPr><m:e><m:sSup><m:e><m:r><m:t>U</m:t></m:r></m:e><m:sup><m:r><m:t>2</m:t></m:r></m:sup></m:sSup></m:e></m:rad></m:den></m:f>" +
                "<m:nary><m:naryPr><m:limLoc m:val=\"subSup\"/></m:naryPr><m:sub><m:r><m:t>0</m:t></m:r></m:sub><m:sup><m:r><m:t>T</m:t></m:r></m:sup><m:e><m:r><m:t>dt</m:t></m:r></m:e></m:nary>" +
                "<m:d><m:dPr><m:begChr m:val=\"{\"/><m:endChr m:val=\"\"/></m:dPr><m:e><m:eqArr>" +
                "<m:e><m:r><m:t>a=1</m:t></m:r></m:e><m:e><m:r><m:t>b=2</m:t></m:r></m:e>" +
                "</m:eqArr></m:e></m:d>" +
                "<m:groupChr><m:groupChrPr><m:chr m:val=\"\u23DF\"/><m:pos m:val=\"bot\"/></m:groupChrPr><m:e><m:r><m:t>x</m:t></m:r></m:e></m:groupChr>" +
                "</m:oMath></m:oMathPara>" +
                "</w:p></w:body></w:document>"
            ).toByteArray(StandardCharsets.UTF_8)

        val file = writeZip("word/document.xml" to docXml)
        val doc = DocxRichParser.parse(file, ::parser)
        val para = doc.sections[0].blocks[0] as DocxBlock.Paragraph
        val mathItem = para.items[0] as ParagraphItem.Math
        assertTrue(mathItem.display)

        val row = mathItem.node as MathNode.Row
        assertEquals(4, row.children.size)

        val frac = row.children[0] as MathNode.Fraction
        assertEquals(FractionType.BAR, frac.type)
        assertTrue(frac.num is MathNode.Accent)
        assertEquals("\u0307", (frac.num as MathNode.Accent).chr)
        val rad = frac.den as MathNode.Radical
        assertTrue(rad.hideDegree)
        assertTrue(rad.base is MathNode.Script)

        val nary = row.children[1] as MathNode.Nary
        assertEquals("\u222B", nary.operator) // default ECMA-376 nary operator is integral
        assertEquals(LimLoc.SUB_SUP, nary.limLoc)

        val delim = row.children[2] as MathNode.Delimiter
        assertEquals("{", delim.begChr)
        assertEquals("", delim.endChr)
        val eqArr = delim.elements[0] as MathNode.EquationArray
        assertEquals(2, eqArr.rows.size)

        val group = row.children[3] as MathNode.GroupChr
        assertEquals("\u23DF", group.chr)
        assertEquals(BarPos.BOT, group.pos)
    }

    @Test
    fun parsesAlternateContentImageOnceAndTablesAndNumbering() {
        val relsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/diag.png"/>
            </Relationships>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val numberingXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:numbering xmlns:w="$NS_WORD">
              <w:abstractNum w:abstractNumId="1">
                <w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="10"><w:abstractNumId w:val="1"/></w:num>
            </w:numbering>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val docXml = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
                "<w:document xmlns:w=\"$NS_WORD\" xmlns:mc=\"http://schemas.openxmlformats.org/markup-compatibility/2006\" " +
                "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" " +
                "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" " +
                "xmlns:v=\"urn:schemas-microsoft-com:vml\" " +
                "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
                "<w:body>" +
                "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"10\"/></w:numPr></w:pPr><w:r><w:t>Пункт первый</w:t></w:r></w:p>" +
                "<w:p><mc:AlternateContent>" +
                "<mc:Choice Requires=\"wps\"><w:drawing><wp:inline><wp:extent cx=\"914400\" cy=\"914400\"/><a:blip r:embed=\"r1\"/></wp:inline></w:drawing></mc:Choice>" +
                "<mc:Fallback><w:pict><v:shape style=\"width:72pt;height:72pt\"><v:imagedata r:id=\"r1\"/></v:shape></w:pict></mc:Fallback>" +
                "</mc:AlternateContent></w:p>" +
                "<w:tbl><w:tblGrid><w:gridCol w:w=\"2000\"/><w:gridCol w:w=\"4000\"/></w:tblGrid>" +
                "<w:tr><w:tc><w:p><w:r><w:t>R0</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Ом/км</w:t></w:r></w:p></w:tc></w:tr>" +
                "</w:tbl>" +
                "</w:body></w:document>"
            ).toByteArray(StandardCharsets.UTF_8)

        val file = writeZip(
            "word/_rels/document.xml.rels" to relsXml,
            "word/numbering.xml" to numberingXml,
            "word/media/diag.png" to byteArrayOf(1, 2, 3, 4),
            "word/document.xml" to docXml
        )

        val doc = DocxRichParser.parse(file, ::parser)
        val blocks = doc.sections[0].blocks
        assertEquals(3, blocks.size)

        val listItem = blocks[0] as DocxBlock.Paragraph
        assertEquals("1. ", listItem.props.listPrefix)

        val imgPara = blocks[1] as DocxBlock.Paragraph
        assertEquals(1, imgPara.items.filterIsInstance<ParagraphItem.Image>().size)

        val tbl = blocks[2] as DocxBlock.Table
        assertEquals(listOf(100f, 200f), tbl.gridColWidthsPt)
        assertEquals(1, tbl.rows.size)
        assertEquals(2, tbl.rows[0].cells.size)
    }

    companion object {
        private const val NS_WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        private const val NS_MATH = "http://schemas.openxmlformats.org/officeDocument/2006/math"
    }
}
