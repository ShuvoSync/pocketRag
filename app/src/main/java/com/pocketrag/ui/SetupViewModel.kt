package com.pocketrag.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pocketrag.data.DocRef
import com.pocketrag.data.DocumentRepository
import com.pocketrag.llm.DownloadState
import com.pocketrag.llm.ModelManager
import com.pocketrag.llm.ModelSpec
import com.pocketrag.parser.ParsedChunk
import com.pocketrag.sheet.WorkbookInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ModelUi(
    val spec: ModelSpec,
    val downloaded: Boolean,
    val fitsRam: Boolean,
    val fitsStorage: Boolean,
    val recommended: Boolean
)

/** One editable section (chunk) of a cached document. */
data class EditableChunk(
    val source: String,
    val text: String
)

class SetupViewModel(app: Application) : AndroidViewModel(app) {
    private val modelManager = ModelManager(app)
    private val repository = DocumentRepository(app)

    var stats by mutableStateOf(modelManager.deviceStats())
        private set
    var modelList by mutableStateOf<List<ModelUi>>(emptyList())
        private set
    var documents by mutableStateOf<List<DocRef>>(emptyList())
        private set

    /** Editable spreadsheet snapshots for cached .xlsx / .csv documents, keyed by doc name. */
    var workbooks by mutableStateOf<Map<String, WorkbookInfo>>(emptyMap())
        private set
    var selectedModelId by mutableStateOf<String?>(null)
        private set
    var downloadingId by mutableStateOf<String?>(null)
        private set
    var downloadFraction by mutableStateOf(0f)
        private set
    var downloadText by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var status by mutableStateOf("")
        private set

    // ---- Document editor (saves as a new document, never overwrites the original) ----
    var editorOpen by mutableStateOf(false)
        private set
    var editorOriginalName by mutableStateOf("")
        private set
    var editorName by mutableStateOf("")
        private set
    var editorChunks by mutableStateOf<List<EditableChunk>>(emptyList())
        private set

    val selectedModel: ModelUi? get() = modelList.firstOrNull { it.spec.id == selectedModelId }

    private var downloadJob: Job? = null

    init {
        refresh()
    }

    /**
     * Refreshes device stats, model list and cached documents. Model selection
     * is strictly manual: nothing is auto-selected on launch or after download.
     */
    fun refresh() {
        stats = modelManager.deviceStats()
        val recommended = modelManager.recommend(stats)
        val downloadedSpecs = modelManager.models.filter { modelManager.isDownloaded(it) }

        modelList = modelManager.models.map { spec ->
            ModelUi(
                spec = spec,
                downloaded = spec in downloadedSpecs,
                fitsRam = spec.minRamGb <= stats.totalRamGb,
                fitsStorage = spec.sizeBytes + 100L * 1024 * 1024 <= stats.freeStorageBytes,
                recommended = spec.id == recommended.id
            )
        }
        // Keep the user's choice only while it is still downloaded and usable.
        if (selectedModelId != null && modelList.none { it.spec.id == selectedModelId && it.downloaded && it.fitsRam }) {
            selectedModelId = null
        }
        refreshDocuments()
    }

    private fun refreshDocuments() {
        val docs = repository.documents()
        documents = docs
        workbooks = docs.mapNotNull { doc ->
            repository.workbookInfo(doc.name)?.let { doc.name to it }
        }.toMap()
    }

    fun selectModel(spec: ModelSpec) {
        if (spec.minRamGb > stats.totalRamGb) {
            status = "${spec.displayName} needs more RAM than this device has"
            return
        }
        if (!modelManager.isDownloaded(spec)) {
            status = "Download ${spec.displayName} first"
            return
        }
        selectedModelId = spec.id
        status = "Selected ${spec.displayName} — tap Continue to start chatting"
    }

    fun download(spec: ModelSpec) {
        if (downloadingId != null) return
        if (spec.sizeBytes + 100L * 1024 * 1024 > stats.freeStorageBytes) {
            status = "Not enough free storage for ${spec.displayName}"
            return
        }
        downloadJob = viewModelScope.launch {
            downloadingId = spec.id
            downloadFraction = 0f
            downloadText = "Connecting..."
            modelManager.download(spec).collect { state ->
                when (state) {
                    is DownloadState.Progress -> {
                        downloadFraction = state.fraction
                        downloadText = "${formatBytes(state.downloaded)} / ${formatBytes(state.total)}"
                    }

                    is DownloadState.Done -> {
                        downloadingId = null
                        downloadText = ""
                        refresh()
                        status = "Downloaded ${spec.displayName} — tap \"Use this model\" to select it"
                    }

                    is DownloadState.Failed -> {
                        downloadingId = null
                        downloadText = ""
                        status = state.message
                    }
                }
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        downloadingId = null
        downloadFraction = 0f
        downloadText = ""
        status = "Download cancelled"
    }

    fun deleteModel(spec: ModelSpec) {
        if (downloadingId == spec.id) cancelDownload()
        modelManager.delete(spec)
        refresh()
        status = "Deleted ${spec.displayName}"
    }

    fun addDocument(uri: Uri, name: String) {
        if (busy) {
            status = "Wait for the current operation to finish"
            return
        }
        viewModelScope.launch {
            busy = true
            status = "Indexing $name..."
            try {
                val result = repository.ingest(uri, name)
                refreshDocuments()
                status = result.fold(
                    onSuccess = { "Cached $name ($it chunks)" },
                    onFailure = { "Could not read $name: ${it.message}" }
                )
            } finally {
                busy = false
            }
        }
    }

    fun removeDocument(name: String) {
        if (busy) {
            status = "Wait for the current operation to finish"
            return
        }
        repository.remove(name)
        refreshDocuments()
        status = "Removed $name"
    }

    // ------------------------------------------------------------------ spreadsheet snapshots

    /** Restores an older snapshot of an xlsx/csv document as a new snapshot. */
    fun restoreSnapshot(docName: String, rev: Int) {
        if (busy) return
        viewModelScope.launch {
            busy = true
            status = "Restoring snapshot v$rev..."
            try {
                val result = withContext(Dispatchers.IO) {
                    val res = repository.restoreWorkbook(docName, rev)
                    repository.refreshChunksFromWorkbook(docName)
                    res
                }
                refreshDocuments()
                status = "Restored v$rev of \"$docName\" as new snapshot v${result.newRevision.rev}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Could not restore the snapshot: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    /**
     * One-tap undo: restores the snapshot from before the current one as a new
     * snapshot (so nothing is lost; History still shows every revision).
     */
    fun undoLastEdit(docName: String) {
        if (busy) return
        val info = workbooks[docName] ?: repository.workbookInfo(docName)
        val previous = info?.previousRevision()
        if (previous == null) {
            status = "Nothing to undo for \"$docName\""
            return
        }
        viewModelScope.launch {
            busy = true
            status = "Undoing last change..."
            try {
                val result = withContext(Dispatchers.IO) {
                    val res = repository.restoreWorkbook(docName, previous.rev)
                    repository.refreshChunksFromWorkbook(docName)
                    res
                }
                refreshDocuments()
                status = "Undid last change of \"$docName\": restored v${previous.rev} as snapshot v${result.newRevision.rev}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Could not undo: ${e.message}"
            } finally {
                busy = false
            }
        }
    }

    /** Writes the chosen snapshot as a new file to a SAF destination picked by the user. */
    fun exportSnapshotTo(uri: Uri, docName: String, rev: Int?) {
        viewModelScope.launch {
            status = "Saving a copy..."
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = repository.exportWorkbook(docName, rev)
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                        ?: error("Could not open the destination file")
                    out.use { it.write(bytes) }
                    bytes.size
                }
            }
            status = result.fold(
                onSuccess = { size -> "Saved a copy of \"$docName\" (${formatBytes(size.toLong())})" },
                onFailure = { "Could not save the copy: ${it.message}" }
            )
        }
    }

    // ------------------------------------------------------------------ document editor

    fun openEditor(docName: String) {
        val chunks = repository.chunksForDocument(docName)
        if (chunks.isEmpty()) {
            status = "There is nothing to edit in $docName"
            return
        }
        editorOriginalName = docName
        editorName = repository.suggestedEditedName(docName)
        editorChunks = chunks.map { EditableChunk(it.source, it.text) }
        editorOpen = true
        status = ""
    }

    fun closeEditor() {
        editorOpen = false
        status = ""
    }

    fun updateEditorName(value: String) {
        editorName = value
    }

    fun updateChunkSource(index: Int, value: String) {
        editorChunks = editorChunks.mapIndexed { i, chunk ->
            if (i == index) chunk.copy(source = value) else chunk
        }
    }

    fun updateChunkText(index: Int, value: String) {
        editorChunks = editorChunks.mapIndexed { i, chunk ->
            if (i == index) chunk.copy(text = value) else chunk
        }
    }

    fun removeChunk(index: Int) {
        if (editorChunks.size <= 1) return
        editorChunks = editorChunks.filterIndexed { i, _ -> i != index }
    }

    fun addChunk() {
        editorChunks = editorChunks + EditableChunk("Section ${editorChunks.size + 1}", "")
    }

    fun saveEditor() {
        if (busy) return
        val chunks = editorChunks.map { ParsedChunk(editorOriginalName, it.source, it.text) }
        viewModelScope.launch {
            busy = true
            status = "Saving new document..."
            val result = repository.saveEditedDocument(editorName, chunks)
            busy = false
            result.fold(
                onSuccess = { newName ->
                    editorOpen = false
                    refresh()
                    status = "Saved \"$newName\" as a new cached document (original unchanged)"
                },
                onFailure = { status = "Could not save: ${it.message}" }
            )
        }
    }
}
