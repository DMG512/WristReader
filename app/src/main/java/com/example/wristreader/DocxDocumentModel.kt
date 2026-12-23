package com.example.wristreader

internal enum class SectionBreakType {
    NEXT_PAGE,
    CONTINUOUS,
    EVEN_PAGE,
    ODD_PAGE
}

internal enum class TextAlignMode {
    LEFT,
    CENTER,
    RIGHT,
    JUSTIFY
}

internal enum class VertAlign {
    BASELINE,
    SUBSCRIPT,
    SUPERSCRIPT
}

internal data class ColumnSpec(
    val widthPt: Float,
    val spaceAfterPt: Float
)

internal data class SectionProps(
    val pageWidthPt: Float = 595.28f,
    val pageHeightPt: Float = 841.89f,
    val marginTopPt: Float = 56.7f,
    val marginBottomPt: Float = 56.7f,
    val marginLeftPt: Float = 56.7f,
    val marginRightPt: Float = 56.7f,
    val sectionType: SectionBreakType = SectionBreakType.NEXT_PAGE,
    val columnCount: Int = 1,
    val columnSpacePt: Float = 36f,
    val equalWidth: Boolean = true,
    val columns: List<ColumnSpec> = emptyList(),
    val columnSeparator: Boolean = false
)

internal data class BorderSpec(
    val color: Int,
    val widthPt: Float
)

internal data class ParagraphProps(
    val alignment: TextAlignMode = TextAlignMode.LEFT,
    val spaceBeforePt: Float = 0f,
    val spaceAfterPt: Float = 0f,
    val lineSpacingFactor: Float = 1.08f,
    val lineSpacingExactPt: Float? = null,
    val lineSpacingAtLeastPt: Float? = null,
    val indentLeftPt: Float = 0f,
    val indentRightPt: Float = 0f,
    val firstLineIndentPt: Float = 0f,
    val shadingColor: Int? = null,
    val borderTop: BorderSpec? = null,
    val borderBottom: BorderSpec? = null,
    val borderLeft: BorderSpec? = null,
    val borderRight: BorderSpec? = null,
    val keepNext: Boolean = false,
    val listPrefix: String? = null
)

internal data class RunStyle(
    val fontSizePt: Float = 11f,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strikethrough: Boolean = false,
    val color: Int = 0xFF000000.toInt(),
    val highlightColor: Int? = null,
    val vertAlign: VertAlign = VertAlign.BASELINE,
    val monospace: Boolean = false
)

internal data class CropRect(
    val leftFrac: Float = 0f,
    val topFrac: Float = 0f,
    val rightFrac: Float = 0f,
    val bottomFrac: Float = 0f
)

internal sealed class ParagraphItem {
    data class Text(val value: String, val style: RunStyle) : ParagraphItem()
    data class Tab(val style: RunStyle) : ParagraphItem()
    data class LineBreak(val style: RunStyle) : ParagraphItem()
    data class Image(
        val entryPath: String,
        val widthPt: Float,
        val heightPt: Float,
        val crop: CropRect? = null,
        val isBlock: Boolean = false
    ) : ParagraphItem()
    data class Math(
        val node: MathNode,
        val display: Boolean,
        val style: RunStyle
    ) : ParagraphItem()
    data object PageBreak : ParagraphItem()
    data object ColumnBreak : ParagraphItem()
}

internal data class TableCell(
    val blocks: List<DocxBlock>,
    val gridSpan: Int = 1,
    val shadingColor: Int? = null,
    val borderTop: BorderSpec? = null,
    val borderBottom: BorderSpec? = null,
    val borderLeft: BorderSpec? = null,
    val borderRight: BorderSpec? = null,
    val paddingTopPt: Float = 2f,
    val paddingBottomPt: Float = 2f,
    val paddingLeftPt: Float = 3f,
    val paddingRightPt: Float = 3f
)

internal data class TableRow(
    val cells: List<TableCell>
)

internal sealed class DocxBlock {
    data class Paragraph(
        val props: ParagraphProps,
        val items: List<ParagraphItem>,
        val pageBreakBefore: Boolean = false
    ) : DocxBlock()

    data class Table(
        val rows: List<TableRow>,
        val gridColWidthsPt: List<Float>,
        val borderTop: BorderSpec? = null,
        val borderBottom: BorderSpec? = null,
        val borderLeft: BorderSpec? = null,
        val borderRight: BorderSpec? = null,
        val borderInsideH: BorderSpec? = null,
        val borderInsideV: BorderSpec? = null,
        val indentLeftPt: Float = 0f
    ) : DocxBlock()

    data object PageBreak : DocxBlock()
}

internal data class DocxSection(
    val props: SectionProps,
    val blocks: List<DocxBlock>
)

internal data class DocxDocument(
    val sections: List<DocxSection>,
    val mediaEntries: Set<String>
)

// OMML (ECMA-376 Part 1, Section 22) AST
internal enum class FractionType {
    BAR,
    NO_BAR,
    LIN,
    SKW
}

internal enum class LimLoc {
    SUB_SUP,
    UND_OVR
}

internal enum class BarPos {
    TOP,
    BOT
}

internal sealed class MathNode {
    data object Empty : MathNode()
    data class Row(val children: List<MathNode>) : MathNode()
    data class Run(
        val text: String,
        val normal: Boolean = false,
        val bold: Boolean = false,
        val italic: Boolean? = null,
        val color: Int? = null
    ) : MathNode()
    data class Fraction(
        val num: MathNode,
        val den: MathNode,
        val type: FractionType = FractionType.BAR
    ) : MathNode()
    data class Radical(
        val base: MathNode,
        val degree: MathNode? = null,
        val hideDegree: Boolean = false
    ) : MathNode()
    data class Script(
        val base: MathNode,
        val sub: MathNode? = null,
        val sup: MathNode? = null
    ) : MathNode()
    data class PreScript(
        val base: MathNode,
        val sub: MathNode? = null,
        val sup: MathNode? = null
    ) : MathNode()
    data class Nary(
        val operator: String,
        val sub: MathNode? = null,
        val sup: MathNode? = null,
        val body: MathNode,
        val subHide: Boolean = false,
        val supHide: Boolean = false,
        val limLoc: LimLoc = LimLoc.SUB_SUP
    ) : MathNode()
    data class Delimiter(
        val begChr: String = "(",
        val endChr: String = ")",
        val sepChr: String = "|",
        val elements: List<MathNode>,
        val grow: Boolean = true
    ) : MathNode()
    data class EquationArray(val rows: List<MathNode>) : MathNode()
    data class Matrix(val rows: List<List<MathNode>>) : MathNode()
    data class Accent(val base: MathNode, val chr: String = "\u0302") : MathNode()
    data class Bar(val base: MathNode, val pos: BarPos = BarPos.BOT) : MathNode()
    data class GroupChr(
        val base: MathNode,
        val chr: String = "\u23DF",
        val pos: BarPos = BarPos.BOT,
        val vertJc: BarPos = BarPos.TOP
    ) : MathNode()
    data class LimitLower(val base: MathNode, val limit: MathNode) : MathNode()
    data class LimitUpper(val base: MathNode, val limit: MathNode) : MathNode()
    data class Function(val name: MathNode, val arg: MathNode) : MathNode()
}
