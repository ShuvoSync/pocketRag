package com.pocketrag.parser

import android.content.Context
import android.net.Uri
import com.pocketrag.sheet.CsvCodec
import com.pocketrag.sheet.SheetModel
import com.pocketrag.sheet.WorkbookModel
import org.dhatim.fastexcel.reader.ReadableWorkbook

class ExcelParser(private val context: Context) {
    /**
     * Reads a workbook into an editable snapshot model. Formulas are kept as
     * "=..." text and rows keep their real row positions so cell references
     * stay valid.
     */
    fun parseWorkbook(uri: Uri): WorkbookModel {
        val sheets = mutableListOf<SheetModel>()
        context.contentResolver.openInputStream(uri)?.use { input ->
            ReadableWorkbook(input).use { wb ->
                wb.sheets.forEach { sheet ->
                    val rows = mutableListOf<MutableList<String>>()
                    sheet.openStream().use { stream ->
                        stream.forEach { row ->
                            val rowIndex = row.rowNum - 1
                            if (rowIndex < 0) return@forEach
                            while (rows.size <= rowIndex) rows.add(mutableListOf())
                            val cells = (0 until row.cellCount).map { c ->
                                val cell = row.getOptionalCell(c).orElse(null)
                                val formula = cell?.formula?.trim()
                                if (!formula.isNullOrEmpty()) {
                                    "=" + formula.removePrefix("=")
                                } else {
                                    row.getCellText(c) ?: ""
                                }
                            }
                            if (cells.any { it.isNotBlank() }) {
                                rows[rowIndex] = cells.toMutableList()
                            }
                        }
                    }
                    while (rows.isNotEmpty() && rows.last().all { it.isBlank() }) {
                        rows.removeAt(rows.size - 1)
                    }
                    sheets += SheetModel(sheet.name, rows.map { it.toList() })
                }
            }
        }
        return WorkbookModel(sheets)
    }

    /** Reads a CSV file as a single-sheet workbook (sheet "CSV") that can be edited and exported. */
    fun parseCsvWorkbook(uri: Uri): WorkbookModel {
        val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        return WorkbookModel(listOf(SheetModel("CSV", CsvCodec.parse(text))))
    }
}
