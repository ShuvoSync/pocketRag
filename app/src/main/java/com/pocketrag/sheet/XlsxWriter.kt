package com.pocketrag.sheet

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Minimal, dependency-free XLSX writer: values (numbers / inline strings) and
 * formulas, multiple sheets. No styling is preserved; the goal is a clean new
 * file generated from the edited snapshot.
 */
object XlsxWriter {
    private const val XML_HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
    private const val NS_MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val NS_REL_DOC = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val NS_PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val NS_CONTENT_TYPES = "http://schemas.openxmlformats.org/package/2006/content-types"

    private val NUMBER_REGEX = Regex("^-?(0|[1-9]\\d*)(\\.\\d+)?$")

    fun write(model: WorkbookModel, out: OutputStream) {
        val sheets = model.sheets.ifEmpty { listOf(SheetModel("Sheet1", emptyList())) }
        val sheetNames = uniqueSheetNames(sheets)

        ZipOutputStream(out).use { zip ->
            zip.entry("[Content_Types].xml", contentTypes(sheets.size))
            zip.entry("_rels/.rels", rootRels())
            zip.entry("xl/workbook.xml", workbookXml(sheetNames))
            zip.entry("xl/_rels/workbook.xml.rels", workbookRels(sheets.size))
            zip.entry("xl/styles.xml", stylesXml())
            sheets.forEachIndexed { index, sheet ->
                zip.entry("xl/worksheets/sheet${index + 1}.xml", sheetXml(sheet))
            }
        }
    }

    private fun ZipOutputStream.entry(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun uniqueSheetNames(sheets: List<SheetModel>): List<String> {
        val used = mutableSetOf<String>()
        return sheets.mapIndexed { index, sheet ->
            var base = sheet.name.replace(Regex("[\\[\\]:*?/\\\\]"), " ").trim().ifEmpty { "Sheet${index + 1}" }
            base = base.take(31)
            var candidate = base
            var n = 2
            while (!used.add(candidate.lowercase())) {
                val suffix = " ($n)"
                candidate = base.take((31 - suffix.length).coerceAtLeast(1)) + suffix
                n++
            }
            candidate
        }
    }

    private fun contentTypes(sheetCount: Int): String = buildString {
        append(XML_HEADER)
        append("<Types xmlns=\"$NS_CONTENT_TYPES\">")
        append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
        append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
        append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>")
        append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>")
        for (i in 1..sheetCount) {
            append("<Override PartName=\"/xl/worksheets/sheet$i.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
        }
        append("</Types>")
    }

    private fun rootRels(): String = buildString {
        append(XML_HEADER)
        append("<Relationships xmlns=\"$NS_PKG_REL\">")
        append("<Relationship Id=\"rId1\" Type=\"$NS_REL_DOC/officeDocument\" Target=\"xl/workbook.xml\"/>")
        append("</Relationships>")
    }

    private fun workbookXml(sheetNames: List<String>): String = buildString {
        append(XML_HEADER)
        append("<workbook xmlns=\"$NS_MAIN\" xmlns:r=\"$NS_REL_DOC\"><sheets>")
        sheetNames.forEachIndexed { index, name ->
            append("<sheet name=\"${escapeXml(name)}\" sheetId=\"${index + 1}\" r:id=\"rId${index + 1}\"/>")
        }
        append("</sheets>")
        // Ask spreadsheet apps to recalculate formula cells (we do not store cached values).
        append("<calcPr calcId=\"0\" fullCalcOnLoad=\"1\"/>")
        append("</workbook>")
    }

    private fun workbookRels(sheetCount: Int): String = buildString {
        append(XML_HEADER)
        append("<Relationships xmlns=\"$NS_PKG_REL\">")
        for (i in 1..sheetCount) {
            append("<Relationship Id=\"rId$i\" Type=\"$NS_REL_DOC/worksheet\" Target=\"worksheets/sheet$i.xml\"/>")
        }
        append("<Relationship Id=\"rId${sheetCount + 1}\" Type=\"$NS_REL_DOC/styles\" Target=\"styles.xml\"/>")
        append("</Relationships>")
    }

    private fun stylesXml(): String = buildString {
        append(XML_HEADER)
        append("<styleSheet xmlns=\"$NS_MAIN\">")
        append("<fonts count=\"1\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>")
        append("<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>")
        append("<borders count=\"1\"><border/></borders>")
        append("<cellStyleXfs count=\"1\"><xf/></cellStyleXfs>")
        append("<cellXfs count=\"1\"><xf xfId=\"0\"/></cellXfs>")
        append("<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>")
        append("</styleSheet>")
    }

    private fun sheetXml(sheet: SheetModel): String = buildString {
        append(XML_HEADER)
        append("<worksheet xmlns=\"$NS_MAIN\"><sheetData>")
        sheet.rows.forEachIndexed { rowIndex, row ->
            if (row.any { it.isNotEmpty() }) {
                val rowNum = rowIndex + 1
                append("<row r=\"$rowNum\">")
                row.forEachIndexed { colIndex, raw ->
                    if (raw.isNotEmpty()) {
                        val ref = "${columnName(colIndex)}$rowNum"
                        when {
                            raw.startsWith("=") ->
                                append("<c r=\"$ref\"><f>${escapeXml(raw.substring(1))}</f></c>")
                            isNumeric(raw) ->
                                append("<c r=\"$ref\"><v>$raw</v></c>")
                            else ->
                                append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${escapeXml(raw)}</t></is></c>")
                        }
                    }
                }
                append("</row>")
            }
        }
        append("</sheetData></worksheet>")
    }

    private fun isNumeric(value: String): Boolean =
        value.length <= 15 && NUMBER_REGEX.matches(value)

    private fun escapeXml(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    if (ch == '\u0000' || (ch.code in 0x01..0x08) || ch.code == 0x0B || ch.code == 0x0C || (ch.code in 0x0E..0x1F)) {
                        // Characters that are illegal in XML 1.0 are dropped.
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }
}
