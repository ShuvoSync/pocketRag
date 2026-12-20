package com.pocketrag.sheet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

data class RevisionInfo(
    val rev: Int,
    val label: String,
    val summary: String,
    val createdAt: Long
)

data class WorkbookInfo(
    val docName: String,
    val currentRev: Int,
    val revisions: List<RevisionInfo>
) {
    val current: RevisionInfo? get() = revisions.firstOrNull { it.rev == currentRev }

    /** The revision saved just before the current one (used by one-tap Undo), or null. */
    fun previousRevision(): RevisionInfo? {
        val ordered = revisions.sortedBy { it.rev }
        val index = ordered.indexOfFirst { it.rev == currentRev }
        return when {
            index > 0 -> ordered[index - 1]
            index == 0 -> null
            else -> ordered.lastOrNull { it.rev < currentRev }
        }
    }
}

data class SnapshotResult(
    val info: WorkbookInfo,
    val newRevision: RevisionInfo,
    val summaries: List<String>
)

/**
 * Stores editable working copies of imported XLSX documents as numbered
 * snapshots under files/workbooks/<folder>/rev_<n>.json. The original file
 * chosen by the user is only ever read, never written.
 */
class WorkbookStore(context: Context) {
    private val root = File(context.applicationContext.filesDir, "workbooks").apply { mkdirs() }

    @Synchronized
    fun hasWorkbook(docName: String): Boolean = metaFile(docName).exists()

    @Synchronized
    fun info(docName: String): WorkbookInfo? = readMeta(docName)

    @Synchronized
    fun importWorkbook(docName: String, model: WorkbookModel): WorkbookInfo {
        val dir = dirFor(docName)
        dir.deleteRecursively()
        dir.mkdirs()
        writeRev(dir, 1, model)
        val now = System.currentTimeMillis()
        val info = WorkbookInfo(
            docName = docName,
            currentRev = 1,
            revisions = listOf(RevisionInfo(1, "Imported", "Imported from $docName", now))
        )
        writeMeta(docName, info)
        return info
    }

    @Synchronized
    fun currentModel(docName: String): WorkbookModel? {
        val info = info(docName) ?: return null
        return modelAt(docName, info.currentRev)
    }

    @Synchronized
    fun modelAt(docName: String, rev: Int): WorkbookModel? {
        val file = revFile(docName, rev)
        if (!file.exists()) return null
        return runCatching { WorkbookModel.fromJson(JSONObject(file.readText())) }.getOrNull()
    }

    @Synchronized
    fun applyActions(docName: String, actions: List<EditAction>): SnapshotResult {
        val info = info(docName)
            ?: throw EditException("\"$docName\" has no editable workbook (only imported .xlsx or .csv files can be edited)")
        validateCsvActions(docName, actions)
        val model = modelAt(docName, info.currentRev)
            ?: throw EditException("Snapshot data for \"$docName\" is missing")
        val applied = WorkbookEditor.apply(model, actions)
        val newRev = nextRev(info)
        writeRev(dirFor(docName), newRev, applied.model)
        val summary = applied.summaries.joinToString("; ").take(500)
        val revision = RevisionInfo(newRev, "Edit", summary, System.currentTimeMillis())
        val updated = info.copy(
            currentRev = newRev,
            revisions = info.revisions + revision
        )
        writeMeta(docName, updated)
        return SnapshotResult(updated, revision, applied.summaries)
    }

    /**
     * Validates [actions] against the current snapshot and returns the human
     * summaries they would produce, without saving anything. Used for the
     * confirm-before-apply preview in chat.
     */
    @Synchronized
    fun previewActions(docName: String, actions: List<EditAction>): List<String> {
        val info = info(docName)
            ?: throw EditException("\"$docName\" has no editable workbook (only imported .xlsx or .csv files can be edited)")
        validateCsvActions(docName, actions)
        val model = modelAt(docName, info.currentRev)
            ?: throw EditException("Snapshot data for \"$docName\" is missing")
        return WorkbookEditor.apply(model, actions).summaries
    }

    private fun validateCsvActions(docName: String, actions: List<EditAction>) {
        if (!isCsv(docName)) return
        val sheetOp = actions.firstOrNull { it.op in CSV_UNSUPPORTED_OPS } ?: return
        throw EditException(
            "CSV files have a single sheet, so \"${sheetOp.op}\" is not supported (use set_cell, add_column, add_row, update_row or delete_row)"
        )
    }

    @Synchronized
    fun restoreRevision(docName: String, targetRev: Int): SnapshotResult {
        val info = info(docName)
            ?: throw EditException("\"$docName\" has no editable workbook")
        val model = modelAt(docName, targetRev)
            ?: throw EditException("Snapshot v$targetRev was not found for \"$docName\"")
        val newRev = nextRev(info)
        writeRev(dirFor(docName), newRev, model)
        val revision = RevisionInfo(
            newRev,
            "Restored v$targetRev",
            "Restored the content of snapshot v$targetRev",
            System.currentTimeMillis()
        )
        val updated = info.copy(
            currentRev = newRev,
            revisions = info.revisions + revision
        )
        writeMeta(docName, updated)
        return SnapshotResult(updated, revision, listOf("Restored snapshot v$targetRev"))
    }

    @Synchronized
    fun deleteWorkbook(docName: String) {
        dirFor(docName).deleteRecursively()
    }

    @Synchronized
    fun exportToBytes(docName: String, rev: Int? = null): ByteArray {
        val info = info(docName) ?: throw EditException("No workbook to export for \"$docName\"")
        val model = modelAt(docName, rev ?: info.currentRev)
            ?: throw EditException("Snapshot not found for \"$docName\"")
        val out = ByteArrayOutputStream()
        if (isCsv(docName)) CsvCodec.write(model, out) else XlsxWriter.write(model, out)
        return out.toByteArray()
    }

    fun isCsv(docName: String): Boolean = docName.endsWith(".csv", ignoreCase = true)

    private fun nextRev(info: WorkbookInfo): Int =
        (info.revisions.maxOfOrNull { it.rev } ?: 0) + 1

    // ---- file helpers ----

    private fun dirFor(docName: String): File {
        val safe = docName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40).ifBlank { "workbook" }
        val hash = Integer.toHexString(docName.hashCode())
        return File(root, "${safe}_$hash")
    }

    private fun metaFile(docName: String): File = File(dirFor(docName), "meta.json")

    private fun revFile(docName: String, rev: Int): File = File(dirFor(docName), "rev_$rev.json")

    private fun writeAtomically(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }

    private fun writeRev(dir: File, rev: Int, model: WorkbookModel) {
        dir.mkdirs()
        writeAtomically(File(dir, "rev_$rev.json"), model.toJson().toString())
    }

    private fun writeMeta(docName: String, info: WorkbookInfo) {
        val obj = JSONObject().apply {
            put("docName", info.docName)
            put("currentRev", info.currentRev)
            put("revisions", JSONArray().apply {
                info.revisions.forEach { revision ->
                    put(JSONObject().apply {
                        put("rev", revision.rev)
                        put("label", revision.label)
                        put("summary", revision.summary)
                        put("createdAt", revision.createdAt)
                    })
                }
            })
        }
        writeAtomically(metaFile(docName), obj.toString())
    }

    private fun readMeta(docName: String): WorkbookInfo? {
        val file = metaFile(docName)
        if (!file.exists()) return null
        return runCatching {
            val obj = JSONObject(file.readText())
            val revisions = mutableListOf<RevisionInfo>()
            val array = obj.optJSONArray("revisions") ?: JSONArray()
            for (i in 0 until array.length()) {
                val r = array.optJSONObject(i) ?: continue
                revisions += RevisionInfo(
                    rev = r.optInt("rev"),
                    label = r.optString("label"),
                    summary = r.optString("summary"),
                    createdAt = r.optLong("createdAt")
                )
            }
            WorkbookInfo(
                docName = obj.optString("docName", docName),
                currentRev = obj.optInt("currentRev", 1),
                revisions = revisions.sortedBy { it.rev }
            )
        }.getOrNull()
    }

    private companion object {
        val CSV_UNSUPPORTED_OPS = setOf("add_sheet", "rename_sheet", "delete_sheet")
    }
}
