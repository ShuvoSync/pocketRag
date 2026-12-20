package com.pocketrag.sheet

import com.pocketrag.parser.ParsedChunk
import java.io.OutputStream

/**
 * Minimal CSV reader / writer used for editable CSV working copies.
 * Understands quoted fields, doubled quotes and newlines inside quotes.
 */
object CsvCodec {
    fun parse(text: String): List<List<String>> {
        val input = text.removePrefix("\uFEFF")
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0

        fun endField() {
            row.add(field.toString())
            field.setLength(0)
        }

        fun endRow() {
            endField()
            if (row.any { it.isNotBlank() }) rows.add(row.toList())
            row.clear()
        }

        while (i < input.length) {
            val c = input[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < input.length && input[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else if (c == '\r' && i + 1 < input.length && input[i + 1] == '\n') {
                    field.append('\n')
                    i++
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> endField()
                    '\r', '\n' -> {
                        endRow()
                        if (c == '\r' && i + 1 < input.length && input[i + 1] == '\n') i++
                    }
                    else -> field.append(c)
                }
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()

        return rows.map { values ->
            val copy = values.toMutableList()
            while (copy.isNotEmpty() && copy.last().isEmpty()) copy.removeAt(copy.size - 1)
            copy.toList()
        }
    }

    fun write(model: WorkbookModel, out: OutputStream) {
        val sheet = model.sheets.firstOrNull() ?: return
        val sb = StringBuilder()
        for (row in sheet.rows) {
            val last = row.indexOfLast { it.isNotEmpty() }
            if (last >= 0) {
                sb.append((0..last).joinToString(",") { escape(row[it]) })
            }
            sb.append('\n')
        }
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
    }

    private fun escape(value: String): String {
        val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
            value.startsWith(" ") || value.endsWith(" ")
        return if (needsQuotes) "\"" + value.replace("\"", "\"\"") + "\"" else value
    }
}

/**
 * CSV chunks keep the original shape: every batch repeats the header row as
 * "Columns: ..." so keyword search still matches column names in later rows.
 */
fun WorkbookModel.toCsvChunks(docName: String): List<ParsedChunk> {
    val sheet = sheets.firstOrNull() ?: return emptyList()
    val lines = sheet.rows
        .map { row -> row.joinToString(" | ") { it.replace('\n', ' ').trim() } }
        .filter { it.isNotBlank() }
    if (lines.isEmpty()) return emptyList()
    val header = lines.first()
    val data = lines.drop(1)
    if (data.isEmpty()) {
        return listOf(ParsedChunk(docName, "CSV Rows 1-1", "Columns: $header"))
    }
    return data.chunked(15).mapIndexed { index, batch ->
        val startRow = index * 15 + 2
        ParsedChunk(
            docName = docName,
            source = "CSV Rows $startRow-${startRow + batch.size - 1}",
            text = (listOf("Columns: $header") + batch).joinToString("\n")
        )
    }
}
