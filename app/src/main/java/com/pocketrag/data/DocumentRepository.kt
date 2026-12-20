package com.pocketrag.data

import android.content.Context
import android.net.Uri
import com.pocketrag.parser.ExcelParser
import com.pocketrag.parser.ParsedChunk
import com.pocketrag.parser.PdfParser
import com.pocketrag.retrieval.FtsIndex
import com.pocketrag.sheet.EditAction
import com.pocketrag.sheet.SnapshotResult
import com.pocketrag.sheet.WorkbookInfo
import com.pocketrag.sheet.WorkbookModel
import com.pocketrag.sheet.WorkbookStore
import com.pocketrag.sheet.toChunks
import com.pocketrag.sheet.toCsvChunks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Single entry point for parsing documents, caching them in the local index,
 * editing them into new documents, and searching them. Documents survive app
 * restarts; if the index was lost but the persisted URI permission is still
 * valid they are re-indexed lazily.
 */
class DocumentRepository(context: Context) {
    private val appContext = context.applicationContext
    private val pdfParser = PdfParser(appContext)
    private val excelParser = ExcelParser(appContext)
    private val index = FtsIndex(appContext)
    private val workbookStore = WorkbookStore(appContext)
    private val chatStore = ChatStore(appContext)

    fun documents(): List<DocRef> = index.documents()

    fun search(query: String, limit: Int = 4, docNames: List<String>? = null): List<ParsedChunk> =
        index.search(query, limit, docNames)

    fun isXlsx(name: String): Boolean = name.endsWith(".xlsx", ignoreCase = true)

    fun isCsv(name: String): Boolean = name.endsWith(".csv", ignoreCase = true)

    fun isEditableSheet(name: String): Boolean = isXlsx(name) || isCsv(name)

    suspend fun ingest(uri: Uri, name: String): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            if (isEditableSheet(name)) {
                // XLSX and CSV files get an editable working copy (snapshot v1)
                // stored on this device. The picked file is only read, never written.
                val model = if (isCsv(name)) {
                    excelParser.parseCsvWorkbook(uri)
                } else {
                    excelParser.parseWorkbook(uri)
                }
                require(model.sheets.isNotEmpty()) { "No readable sheets found" }
                val chunks = chunksForWorkbook(name, model)
                require(chunks.isNotEmpty()) { "No readable text found" }
                workbookStore.importWorkbook(name, model)
                index.replaceChunks(name, chunks)
                index.registerDocument(name, uri.toString(), chunks.size)
                chunks.size
            } else {
                val chunks = parse(uri, name)
                require(chunks.isNotEmpty()) { "No readable text found" }
                index.replaceChunks(name, chunks)
                index.registerDocument(name, uri.toString(), chunks.size)
                chunks.size
            }
        }
    }

    /** Makes sure a cached document still has chunks; returns false if it cannot be restored. */
    suspend fun ensureIndexed(doc: DocRef): Boolean = withContext(Dispatchers.IO) {
        if (index.hasDocument(doc.name)) return@withContext true
        // If an editable workbook exists, rebuild its chunks from the latest snapshot
        // rather than re-reading (and resetting) the original file.
        val model = workbookStore.currentModel(doc.name)
        if (model != null) {
            val chunks = chunksForWorkbook(doc.name, model)
            index.replaceChunks(doc.name, chunks)
            index.registerDocument(doc.name, doc.uri, chunks.size)
            return@withContext true
        }
        val uri = doc.uri?.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: return@withContext false
        runCatching { ingest(uri, doc.name).getOrThrow() }.isSuccess
    }

    fun remove(name: String) {
        index.deleteDocument(name)
        workbookStore.deleteWorkbook(name)
        // Drop the removed document from every chat's document scope so no
        // chat keeps pointing at a deleted cached document or its snapshots.
        chatStore.removeDocumentFromAllChats(name)
    }

    // ---- Excel working copies and snapshots ----

    fun hasWorkbook(docName: String): Boolean = workbookStore.hasWorkbook(docName)

    fun workbookInfo(docName: String): WorkbookInfo? = workbookStore.info(docName)

    fun workbookModel(docName: String): WorkbookModel? = workbookStore.currentModel(docName)

    /** Applies edit actions to the current snapshot and stores the result as a new snapshot. */
    fun applyWorkbookActions(docName: String, actions: List<EditAction>): SnapshotResult =
        workbookStore.applyActions(docName, actions)

    /** Validates actions and returns their change summaries without saving a snapshot. */
    fun previewWorkbookActions(docName: String, actions: List<EditAction>): List<String> =
        workbookStore.previewActions(docName, actions)

    /** Restores an older snapshot's content as a brand-new snapshot. */
    fun restoreWorkbook(docName: String, rev: Int): SnapshotResult =
        workbookStore.restoreRevision(docName, rev)

    fun exportWorkbook(docName: String, rev: Int? = null): ByteArray =
        workbookStore.exportToBytes(docName, rev)

    /** Rebuilds the searchable chunks of a document from its current workbook snapshot. */
    fun refreshChunksFromWorkbook(docName: String) {
        val model = workbookStore.currentModel(docName) ?: return
        val chunks = chunksForWorkbook(docName, model)
        index.replaceChunks(docName, chunks)
        index.updateChunkCount(docName, chunks.size)
    }

    private fun chunksForWorkbook(docName: String, model: WorkbookModel): List<ParsedChunk> =
        if (isCsv(docName)) model.toCsvChunks(docName) else model.toChunks(docName)

    // ---- Editing: always produces a brand-new cached document ----

    fun chunksForDocument(name: String): List<ParsedChunk> = index.chunksForDocument(name)

    /** A unique default name like "report (edited).pdf" that won't clash with existing docs. */
    fun suggestedEditedName(originalName: String): String =
        uniqueName(addSuffix(originalName, "edited"))

    /**
     * Saves edited chunks as a new document. The original document is never
     * modified. Returns the final (possibly de-duplicated) new document name.
     */
    suspend fun saveEditedDocument(
        requestedName: String,
        chunks: List<ParsedChunk>
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleaned = chunks.mapNotNull { chunk ->
                val text = chunk.text.trim()
                if (text.isEmpty()) {
                    null
                } else {
                    ParsedChunk(chunk.docName, chunk.source.trim().ifEmpty { "Section" }, text)
                }
            }
            require(cleaned.isNotEmpty()) { "Add some text before saving" }
            val base = requestedName.trim().ifEmpty { "Untitled (edited)" }
            val newName = uniqueName(base)
            index.replaceChunks(newName, cleaned.map { it.copy(docName = newName) })
            index.registerDocument(newName, null, cleaned.size)
            newName
        }
    }

    private fun uniqueName(base: String): String {
        if (!index.hasDocument(base)) return base
        var counter = 2
        while (true) {
            val candidate = numbered(base, counter)
            if (!index.hasDocument(candidate)) return candidate
            counter++
        }
    }

    private fun addSuffix(name: String, suffix: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($suffix)${name.substring(dot)}"
        } else {
            "$name ($suffix)"
        }
    }

    private fun numbered(name: String, n: Int): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) {
            "${name.substring(0, dot)} ($n)${name.substring(dot)}"
        } else {
            "$name ($n)"
        }
    }

    private fun parse(uri: Uri, name: String): List<ParsedChunk> = when {
        name.endsWith(".pdf", ignoreCase = true) -> pdfParser.parse(uri, name)
        // Fallback for a non-sheet extension: use the same workbook model/chunking
        // as editable sheets so formulas and row positions stay consistent.
        else -> excelParser.parseWorkbook(uri).toChunks(name)
    }
}
