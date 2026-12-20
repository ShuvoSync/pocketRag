package com.pocketrag.sheet

import com.pocketrag.parser.ParsedChunk
import org.json.JSONArray
import org.json.JSONObject

/** A workbook snapshot: sheets of rows of raw cell text ("=..." means formula). */
data class WorkbookModel(val sheets: List<SheetModel>) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sheets", JSONArray().apply {
            sheets.forEach { sheet ->
                put(JSONObject().apply {
                    put("name", sheet.name)
                    put("rows", JSONArray().apply {
                        sheet.rows.forEach { row -> put(JSONArray(row)) }
                    })
                })
            }
        })
    }

    companion object {
        fun fromJson(obj: JSONObject): WorkbookModel {
            val sheets = mutableListOf<SheetModel>()
            val arr = obj.optJSONArray("sheets") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val rows = mutableListOf<List<String>>()
                val rowsArr = s.optJSONArray("rows") ?: JSONArray()
                for (r in 0 until rowsArr.length()) {
                    val rowArr = rowsArr.optJSONArray(r) ?: continue
                    rows += (0 until rowArr.length()).map { rowArr.optString(it, "") }
                }
                sheets += SheetModel(s.optString("name", "Sheet${i + 1}"), rows)
            }
            return WorkbookModel(sheets)
        }
    }
}

data class SheetModel(val name: String, val rows: List<List<String>>)

class EditException(message: String) : Exception(message)

data class AppliedEdit(val model: WorkbookModel, val summaries: List<String>)

data class EditAction(
    val op: String,
    val doc: String? = null,
    val sheet: String? = null,
    val cell: String? = null,
    val row: Int? = null,
    val header: String? = null,
    val formula: String? = null,
    val values: List<String>? = null,
    val name: String? = null,
    val value: String? = null
)

// --------------------------------------------------------------------- column / cell helpers

fun columnName(index: Int): String {
    var n = index
    val sb = StringBuilder()
    while (n >= 0) {
        sb.insert(0, ('A' + (n % 26)))
        n = n / 26 - 1
    }
    return sb.toString()
}

fun columnIndex(letters: String): Int? {
    val s = letters.trim().uppercase()
    if (s.isEmpty() || s.any { it !in 'A'..'Z' }) return null
    var n = 0
    for (ch in s) n = n * 26 + (ch - 'A' + 1)
    return n - 1
}

fun parseCellRef(ref: String): Pair<Int, Int>? {
    val match = Regex("^\\$?([A-Za-z]{1,3})\\$?([0-9]{1,7})$").find(ref.trim()) ?: return null
    val col = columnIndex(match.groupValues[1]) ?: return null
    val row = match.groupValues[2].toIntOrNull() ?: return null
    if (row < 1) return null
    return row to col
}

// --------------------------------------------------------------------- RAG chunks / outline

/** Converts the workbook into the same chunk shapes the FTS index used before. */
fun WorkbookModel.toChunks(docName: String): List<ParsedChunk> {
    val out = mutableListOf<ParsedChunk>()
    for (sheet in sheets) {
        val lines = sheet.rows
            .map { row -> row.joinToString(" | ") { it.replace('\n', ' ').trim() } }
            .filter { it.isNotBlank() }
        if (lines.isEmpty()) continue
        lines.chunked(15).forEachIndexed { index, batch ->
            val startRow = index * 15 + 1
            out += ParsedChunk(
                docName = docName,
                source = "Sheet '${sheet.name}' Rows $startRow-${startRow + batch.size - 1}",
                text = batch.joinToString("\n")
            )
        }
    }
    return out
}

/** Compact text description of a workbook so the LLM knows sheets, columns and sample rows. */
fun WorkbookModel.outline(docName: String, maxRowsPerSheet: Int = 6, maxChars: Int = 1100): String {
    val sb = StringBuilder("Workbook \"$docName\": ")
    val summaries = sheets.map { sheet ->
        val nonEmpty = sheet.rows.count { row -> row.any { it.isNotBlank() } }
        val usedCols = sheet.rows.maxOfOrNull { row -> row.indexOfLast { it.isNotBlank() } + 1 } ?: 0
        "\"${sheet.name}\" (${nonEmpty} rows x $usedCols cols)"
    }
    sb.append(summaries.joinToString("; "))
    for (sheet in sheets) {
        val nonEmptyRows = sheet.rows.mapIndexedNotNull { index, row ->
            if (row.any { it.isNotBlank() }) (index + 1) to row else null
        }
        if (nonEmptyRows.isEmpty()) {
            sb.append("\n  Sheet \"${sheet.name}\" is empty.")
            continue
        }
        sb.append("\n  Sheet \"${sheet.name}\":")
        var shown = 0
        for ((rowNum, row) in nonEmptyRows) {
            if (shown >= maxRowsPerSheet) break
            val cells = row.mapIndexedNotNull { ci, v ->
                if (v.isNotBlank()) "${columnName(ci)}=${v.replace('\n', ' ').take(28)}" else null
            }
            if (cells.isEmpty()) continue
            val line = " row $rowNum: " + cells.joinToString(", ")
            if (sb.length + line.length > maxChars) break
            sb.append(line)
            shown++
        }
        if (nonEmptyRows.size > shown) sb.append(" … (${nonEmptyRows.size - shown} more row(s))")
        if (sb.length > maxChars) break
    }
    return sb.toString()
}

// --------------------------------------------------------------------- parsing LLM actions

object ActionParser {
    /** Returns the action list if [text] contains a JSON actions block, otherwise null. */
    fun extractActions(text: String): List<EditAction>? {
        val cleaned = text.trim()
        val candidates = mutableListOf<String>()
        candidates += cleaned
        val fenceStart = cleaned.indexOf("```")
        if (fenceStart >= 0) {
            val after = cleaned.substring(fenceStart + 3)
            val newline = after.indexOf('\n')
            if (newline >= 0) {
                val rest = after.substring(newline + 1)
                val end = rest.indexOf("```")
                if (end >= 0) candidates += rest.substring(0, end).trim()
            }
        }
        val firstBrace = cleaned.indexOf('{')
        val lastBrace = cleaned.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            candidates += cleaned.substring(firstBrace, lastBrace + 1)
        }
        val firstBracket = cleaned.indexOf('[')
        val lastBracket = cleaned.lastIndexOf(']')
        if (firstBracket >= 0 && lastBracket > firstBracket) {
            candidates += cleaned.substring(firstBracket, lastBracket + 1)
        }

        for (candidate in candidates) {
            val array: JSONArray? = try {
                val trimmed = candidate.trim()
                when {
                    trimmed.startsWith("{") -> {
                        val obj = JSONObject(trimmed)
                        obj.optJSONArray("actions")
                            ?: obj.optJSONArray("ops")
                            ?: obj.optJSONArray("edits")
                            ?: if (obj.has("op") || obj.has("action")) JSONArray().put(obj) else null
                    }
                    trimmed.startsWith("[") -> JSONArray(trimmed)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
            if (array != null) {
                val actions = parseArray(array)
                if (actions.isNotEmpty()) return actions
            }
        }
        return null
    }

    /** Reads a non-blank string field, treating missing and JSON null as absent. */
    private fun JSONObject.text(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    private fun parseArray(array: JSONArray): List<EditAction> {
        val out = mutableListOf<EditAction>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val op = (o.text("op") ?: o.text("action"))?.trim()?.lowercase()
            if (op.isNullOrEmpty()) continue
            val values = o.optJSONArray("values")?.let { arr ->
                (0 until arr.length()).map { idx ->
                    val v = arr.opt(idx)
                    if (v == null || v == JSONObject.NULL) "" else v.toString()
                }
            }
            out += EditAction(
                op = op,
                doc = o.text("doc"),
                sheet = o.text("sheet"),
                cell = o.text("cell"),
                row = o.optInt("row", 0).takeIf { it > 0 },
                header = o.text("header") ?: o.text("column"),
                formula = o.text("formula"),
                values = values,
                name = o.text("name"),
                value = if (o.has("value") && !o.isNull("value")) o.opt("value").toString() else null
            )
        }
        return out
    }
}

// --------------------------------------------------------------------- applying actions

object WorkbookEditor {
    // Guard against malformed LLM actions like "A99999999" allocating huge
    // row lists on a phone. Real Excel sheets are capped far above this.
    private const val MAX_EDIT_ROWS = 100_000
    private const val MAX_EDIT_COLS = 16_384

    private class MutableSheet(var name: String, val rows: MutableList<MutableList<String>>)

    fun apply(model: WorkbookModel, actions: List<EditAction>): AppliedEdit {
        if (actions.isEmpty()) throw EditException("No spreadsheet actions to apply")
        val sheets = model.sheets
            .map { sheet -> MutableSheet(sheet.name, sheet.rows.map { it.toMutableList() }.toMutableList()) }
            .toMutableList()
        if (sheets.isEmpty()) sheets += MutableSheet("Sheet1", mutableListOf())

        val summaries = mutableListOf<String>()
        for (action in actions) {
            summaries += applyOne(sheets, action)
        }
        return AppliedEdit(
            model = WorkbookModel(sheets.map { SheetModel(it.name, trimRows(it.rows)) }),
            summaries = summaries
        )
    }

    private fun trimRows(rows: MutableList<MutableList<String>>): List<List<String>> {
        val cleaned = rows.map { row ->
            val copy = row.toMutableList()
            while (copy.isNotEmpty() && copy.last().isEmpty()) copy.removeAt(copy.size - 1)
            copy.toList()
        }.toMutableList()
        while (cleaned.isNotEmpty() && cleaned.last().all { it.isEmpty() }) {
            cleaned.removeAt(cleaned.size - 1)
        }
        return cleaned
    }

    private fun sheetFor(sheets: MutableList<MutableSheet>, name: String?): MutableSheet {
        if (name.isNullOrBlank()) return sheets.first()
        return sheets.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw EditException(
                "Sheet \"$name\" not found (available: ${sheets.joinToString(", ") { it.name }})"
            )
    }

    private fun applyOne(sheets: MutableList<MutableSheet>, action: EditAction): String {
        return when (action.op) {
            "set_cell" -> {
                val ref = action.cell ?: throw EditException("set_cell needs a \"cell\" like B2")
                val parsed = parseCellRef(ref) ?: throw EditException("Invalid cell reference \"$ref\" (use A1 style)")
                if (parsed.first > MAX_EDIT_ROWS) {
                    throw EditException("Row ${parsed.first} is beyond the supported edit limit ($MAX_EDIT_ROWS rows)")
                }
                if (parsed.second >= MAX_EDIT_COLS) {
                    throw EditException("Column ${columnName(parsed.second)} is outside Excel's limit (${columnName(MAX_EDIT_COLS - 1)})")
                }
                val value = action.value ?: ""
                val sheet = sheetFor(sheets, action.sheet)
                while (sheet.rows.size < parsed.first) sheet.rows.add(mutableListOf())
                val row = sheet.rows[parsed.first - 1]
                while (row.size <= parsed.second) row.add("")
                row[parsed.second] = value
                if (value.isEmpty()) {
                    "Cleared ${ref.uppercase()} in \"${sheet.name}\""
                } else {
                    "Set ${ref.uppercase()} = \"$value\" in \"${sheet.name}\""
                }
            }

            "add_column" -> {
                val sheet = sheetFor(sheets, action.sheet)
                val header = action.header ?: action.name
                    ?: throw EditException("add_column needs a \"header\" name")
                if (sheet.rows.isEmpty()) sheet.rows.add(mutableListOf())
                var lastCol = -1
                sheet.rows.forEach { row ->
                    row.forEachIndexed { index, value -> if (value.isNotEmpty() && index > lastCol) lastCol = index }
                }
                val col = lastCol + 1
                if (col >= MAX_EDIT_COLS) {
                    throw EditException("Column ${columnName(col)} is outside Excel's limit (${columnName(MAX_EDIT_COLS - 1)})")
                }
                val headerRow = sheet.rows[0]
                while (headerRow.size <= col) headerRow.add("")
                headerRow[col] = header

                var filled = 0
                if (action.formula != null) {
                    for (rowIndex in 1 until sheet.rows.size) {
                        if (sheet.rows[rowIndex].all { it.isEmpty() }) continue
                        val row = sheet.rows[rowIndex]
                        while (row.size <= col) row.add("")
                        row[col] = action.formula.replace("{r}", (rowIndex + 1).toString())
                        filled++
                    }
                } else if (action.values != null) {
                    for ((i, value) in action.values.withIndex()) {
                        val rowIndex = i + 1
                        if (rowIndex >= sheet.rows.size) break
                        val row = sheet.rows[rowIndex]
                        while (row.size <= col) row.add("")
                        row[col] = value
                        filled++
                    }
                }
                val extra = when {
                    action.formula != null -> " using formula ${action.formula} ($filled row(s))"
                    action.values != null -> " with ${action.values.size} value(s)"
                    else -> ""
                }
                "Added column \"$header\" (${columnName(col)}) to \"${sheet.name}\"$extra"
            }

            "add_row" -> {
                val sheet = sheetFor(sheets, action.sheet)
                val values = action.values ?: throw EditException("add_row needs \"values\" (an array)")
                if (sheet.rows.size >= MAX_EDIT_ROWS) {
                    throw EditException("This sheet is at the supported edit limit ($MAX_EDIT_ROWS rows)")
                }
                sheet.rows.add(values.map { it }.toMutableList())
                "Added row ${sheet.rows.size} to \"${sheet.name}\" (${values.size} value(s))"
            }

            "update_row" -> {
                val sheet = sheetFor(sheets, action.sheet)
                val rowNum = action.row ?: throw EditException("update_row needs a 1-based \"row\" number")
                val values = action.values ?: throw EditException("update_row needs \"values\" (an array)")
                if (rowNum < 1) throw EditException("Row numbers start at 1")
                if (rowNum > MAX_EDIT_ROWS) {
                    throw EditException("Row $rowNum is beyond the supported edit limit ($MAX_EDIT_ROWS rows)")
                }
                while (sheet.rows.size < rowNum) sheet.rows.add(mutableListOf())
                sheet.rows[rowNum - 1] = values.map { it }.toMutableList()
                "Updated row $rowNum in \"${sheet.name}\" (${values.size} value(s))"
            }

            "delete_row" -> {
                val sheet = sheetFor(sheets, action.sheet)
                val rowNum = action.row ?: throw EditException("delete_row needs a 1-based \"row\" number")
                if (rowNum !in 1..sheet.rows.size) {
                    throw EditException("Row $rowNum is outside \"${sheet.name}\" (1..${sheet.rows.size})")
                }
                sheet.rows.removeAt(rowNum - 1)
                "Deleted row $rowNum from \"${sheet.name}\""
            }

            "add_sheet" -> {
                val name = action.name ?: action.header
                    ?: throw EditException("add_sheet needs a \"name\"")
                if (sheets.any { it.name.equals(name, ignoreCase = true) }) {
                    throw EditException("A sheet named \"$name\" already exists")
                }
                sheets += MutableSheet(name, mutableListOf())
                "Added sheet \"$name\""
            }

            "rename_sheet" -> {
                val current = action.sheet ?: throw EditException("rename_sheet needs the current \"sheet\" name")
                val sheet = sheetFor(sheets, current)
                val newName = action.name ?: throw EditException("rename_sheet needs a new \"name\"")
                if (sheets.any { it !== sheet && it.name.equals(newName, ignoreCase = true) }) {
                    throw EditException("A sheet named \"$newName\" already exists")
                }
                val oldName = sheet.name
                sheet.name = newName
                "Renamed sheet \"$oldName\" to \"$newName\""
            }

            "delete_sheet" -> {
                val name = action.sheet ?: throw EditException("delete_sheet needs a \"sheet\" name")
                val sheet = sheetFor(sheets, name)
                if (sheets.size <= 1) throw EditException("A workbook needs at least one sheet")
                sheets.remove(sheet)
                "Deleted sheet \"${sheet.name}\""
            }

            else -> throw EditException(
                "Unknown operation \"${action.op}\" (allowed: set_cell, add_column, add_row, update_row, delete_row, add_sheet, rename_sheet, delete_sheet)"
            )
        }
    }
}
