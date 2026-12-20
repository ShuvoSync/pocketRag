package com.pocketrag.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pocketrag.data.ChatMessage
import com.pocketrag.data.ChatRole
import com.pocketrag.data.ChatSession
import com.pocketrag.data.ChatStore
import com.pocketrag.data.DocRef
import com.pocketrag.data.DocumentRepository
import com.pocketrag.llm.LlamaEngine
import com.pocketrag.llm.ModelManager
import com.pocketrag.llm.ModelSpec
import com.pocketrag.sheet.ActionParser
import com.pocketrag.sheet.EditAction
import com.pocketrag.sheet.EditException
import com.pocketrag.sheet.WorkbookInfo
import com.pocketrag.sheet.outline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A validated spreadsheet edit waiting for the user to Apply or Discard it. */
data class PendingWorkbookEdit(
    val chatId: Long,
    val previews: List<String>
)

/**
 * Owns the local LLM lifecycle and the chat sessions.
 *
 * RAM rules:
 *  - Entering the chat screen does NOT load the model; the first question loads it.
 *  - The model can be unloaded at any time with [unloadModel] (header toggle),
 *    when leaving the chat ([closeSession]) and when the app goes to background.
 *  - Every engine operation (load / generate / unload) is serialized through one
 *    mutex, because the native bridge keeps a single global model/context.
 */
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = DocumentRepository(app)
    private val modelManager = ModelManager(app)
    private val chatStore = ChatStore(app)

    private var engine: LlamaEngine? = null
    private val engineLock = Mutex()
    private var currentModel: ModelSpec? = null
    private var genJob: Job? = null
    private var loadJob: Job? = null
    private var sessionToken = 0
    private var askToken = 0

    // ---- Chat session state ----
    var documents by mutableStateOf<List<DocRef>>(emptyList())
        private set
    var chats by mutableStateOf<List<ChatSession>>(emptyList())
        private set
    var activeChatId by mutableStateOf<Long?>(null)
        private set
    var showChatList by mutableStateOf(false)
        private set
    var chatDocs by mutableStateOf<List<String>>(emptyList())
        private set
    var chatTitle by mutableStateOf("New chat")
        private set
    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        private set
    var streamingText by mutableStateOf("")
        private set
    var citations by mutableStateOf<List<String>>(emptyList())
        private set
    var status by mutableStateOf("")
        private set

    /** Editable Excel working copies (snapshots) for documents in this chat. */
    var workbooks by mutableStateOf<List<WorkbookInfo>>(emptyList())
        private set

    /** A spreadsheet edit proposed by the model, waiting for Apply / Discard. */
    var pendingWorkbookEdit by mutableStateOf<PendingWorkbookEdit?>(null)
        private set
    private var pendingEditActions: Map<String, List<EditAction>> = emptyMap()
    private var workbookBusy = false

    // ---- Model state ----
    var modelName by mutableStateOf("")
        private set
    var modelLoaded by mutableStateOf(false)
        private set
    var modelLoading by mutableStateOf(false)
        private set
    var generating by mutableStateOf(false)
        private set

    val activeChat: ChatSession? get() = chats.firstOrNull { it.id == activeChatId }

    /** True once a model has been chosen for this chat session; false on a fresh/restored process. */
    val sessionActive: Boolean get() = currentModel != null

    // ------------------------------------------------------------------ session

    /** Called when the user confirms a model on the setup screen. Does not load the model. */
    fun startSession(model: ModelSpec, docs: List<DocRef>) {
        clearPendingEdit()
        sessionToken++
        askToken++
        genJob?.cancel()
        loadJob?.cancel()
        genJob = null
        loadJob = null
        currentModel = model
        modelName = model.displayName
        modelLoaded = false
        modelLoading = false
        generating = false
        messages = emptyList()
        streamingText = ""
        citations = emptyList()
        showChatList = false
        activeChatId = null
        documents = repository.documents()
        refreshWorkbooks()

        val available = documents.map { it.name }.toSet()
        // Drop references to documents the user removed from the cache without
        // changing chat timestamps/order.
        chatStore.pruneMissingDocuments(available)
        refreshChats()

        val recent = chats.firstOrNull()
        if (recent != null) {
            openChat(recent.id)
            status = "Model off — it loads automatically when you ask"
        } else {
            val seeded = docs.map { it.name }.filter { it in available }
            val id = chatStore.createChat(seeded)
            refreshChats()
            openChat(id)
            status = "Chat ready. Model loads on your first question."
        }
    }

    fun openChatList() {
        stopGenerationInternal()
        showChatList = true
        refreshChats()
    }

    fun openChat(chatId: Long) {
        val chat = chats.firstOrNull { it.id == chatId }
            ?: chatStore.listChats().firstOrNull { it.id == chatId }
            ?: return
        if (chatId != activeChatId) {
            stopGenerationInternal()
            clearPendingEdit()
        }
        activeChatId = chat.id
        chatTitle = chat.title
        val available = documents.map { it.name }.toSet()
        chatDocs = chat.docNames.filter { it in available }
        messages = chatStore.messages(chat.id)
        streamingText = ""
        citations = emptyList()
        showChatList = false
    }

    fun newChat(docNames: List<String>) {
        stopGenerationInternal()
        val available = documents.map { it.name }.toSet()
        val selected = docNames.filter { it in available }.distinct()
        val id = chatStore.createChat(selected)
        refreshChats()
        openChat(id)
        status = if (modelLoaded) {
            "New chat ready"
        } else {
            "New chat ready. Model loads on your first question."
        }
    }

    fun updateActiveChatDocs(docNames: List<String>) {
        val chatId = activeChatId ?: return
        val available = documents.map { it.name }.toSet()
        val selected = docNames.filter { it in available }.distinct()
        chatStore.updateChatDocuments(chatId, selected)
        chatDocs = selected
        refreshChats()
        status = "Documents for this chat updated"
    }

    /** Manually renames a chat (from the chat list or the open chat's title). */
    fun renameChat(chatId: Long, newTitle: String) {
        val title = newTitle.trim().replace(Regex("\\s+"), " ").take(80)
        if (title.isEmpty()) {
            status = "Chat name cannot be empty"
            return
        }
        val existing = chats.firstOrNull { it.id == chatId }
            ?: chatStore.listChats().firstOrNull { it.id == chatId }
            ?: return
        if (existing.title == title) return
        chatStore.setTitle(chatId, title)
        if (chatId == activeChatId) chatTitle = title
        refreshChats()
        status = "Renamed chat to \"$title\""
    }

    fun deleteChat(chatId: Long) {
        if (pendingWorkbookEdit?.chatId == chatId) clearPendingEdit()
        if (chatId == activeChatId) {
            stopGenerationInternal()
            activeChatId = null
        }
        chatStore.deleteChat(chatId)
        refreshChats()
        if (activeChatId == null) {
            messages = emptyList()
            chatDocs = emptyList()
            streamingText = ""
            citations = emptyList()
            showChatList = true
        }
        status = "Chat deleted"
    }

    fun addDocument(uri: Uri, name: String) {
        viewModelScope.launch {
            status = "Indexing $name..."
            val result = repository.ingest(uri, name)
            documents = repository.documents()
            refreshWorkbooks()
            if (result.isSuccess && activeChatId != null && !showChatList) {
                val updated = (chatDocs + name).distinct()
                chatStore.updateChatDocuments(activeChatId!!, updated)
                chatDocs = updated
                refreshChats()
            }
            status = result.fold(
                onSuccess = { "Indexed $it chunks from $name" },
                onFailure = { "Could not read $name: ${it.message}" }
            )
        }
    }

    // ------------------------------------------------------------------ model lifecycle

    /** Single button in the chat header: loads when off, frees RAM when on. */
    fun toggleModel() {
        if (modelLoaded || modelLoading) unloadModel() else loadModel()
    }

    /** Explicitly loads the model (without asking a question). */
    fun loadModel() {
        if (currentModel == null || modelLoaded || modelLoading) return
        val token = sessionToken
        loadJob = viewModelScope.launch {
            try {
                engineLock.withLock {
                    val model = currentModel ?: return@withLock
                    if (modelLoaded || token != sessionToken) return@withLock
                    modelLoading = true
                    status = "Loading $modelName..."
                    var error: String? = null
                    val ok = try {
                        withContext(Dispatchers.IO) {
                            val eng = engine ?: LlamaEngine().also { engine = it }
                            eng.loadModel(
                                modelManager.localModelFile(model).absolutePath,
                                2048,
                                Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                            )
                        }
                    } catch (e: CancellationException) {
                        unloadAfterCancelledLoadLocked()
                        throw e
                    } catch (t: Throwable) {
                        error = t.message
                        false
                    }
                    modelLoading = false
                    modelLoaded = ok
                    if (token == sessionToken) {
                        status = when {
                            ok -> "Model loaded — using RAM while chat is open"
                            error != null -> "Could not start the model engine: $error"
                            else -> "Could not load $modelName. Re-download it from setup."
                        }
                    }
                }
            } finally {
                modelLoading = false
            }
        }
    }

    /** Frees the model from RAM. Safe to call at any time (idle, generating or loading). */
    fun unloadModel() {
        val oldGen = genJob
        val oldLoad = loadJob
        val token = sessionToken
        askToken++
        engine?.stop()
        oldGen?.cancel()
        oldLoad?.cancel()
        generating = false
        streamingText = ""
        viewModelScope.launch {
            engineLock.withLock {
                oldGen?.cancelAndJoin()
                oldLoad?.cancelAndJoin()
                val eng = engine
                if (eng != null) {
                    withContext(Dispatchers.IO) { eng.unload() }
                    engine = null
                }
                modelLoaded = false
                modelLoading = false
                if (token == sessionToken && currentModel != null && !generating) {
                    status = "Model off — RAM freed. It loads again when you ask."
                }
            }
        }
    }

    /** Called from the activity's onStop: never keep the LLM resident in the background. */
    fun onAppBackgrounded() {
        if (engine != null || modelLoaded || modelLoading) unloadModel()
    }

    // ------------------------------------------------------------------ ask / generate

    fun ask(question: String) {
        val model = currentModel ?: return
        val chatId = activeChatId ?: return
        if (generating || genJob?.isActive == true) {
            status = "Still generating — wait or tap Stop"
            return
        }
        if (pendingWorkbookEdit != null) {
            status = "Apply or Discard the pending spreadsheet edit first"
            return
        }

        // Snapshot the recent turns before the new user message is appended:
        // they are passed to the model as conversation memory for follow-ups.
        val memory = conversationMemory(messages)
        val previousQuestion = messages.lastOrNull { it.role == ChatRole.USER }?.text

        val userMessage = ChatMessage(ChatRole.USER, question)
        messages = messages + userMessage
        chatStore.addMessage(chatId, userMessage)
        // Auto-title only an untouched default chat; manual renames always win.
        if (messages.size == 1 && chatTitle == "New chat") {
            val title = if (question.length > 48) question.take(48) + "…" else question
            chatStore.setTitle(chatId, title)
            chatTitle = title
        }
        refreshChats()

        citations = emptyList()
        streamingText = ""
        generating = true
        status = "Preparing..."
        val token = sessionToken
        val myAsk = ++askToken
        val scopedDocs = chatDocs

        genJob = viewModelScope.launch {
            try {
                engineLock.withLock {
                    // Search the chat's documents and inspect any editable spreadsheet
                    // workbooks. File/DB work runs off the main thread.
                    val prepared = withContext(Dispatchers.IO) {
                        var found = repository.search(question, limit = 4, docNames = scopedDocs)
                        if (found.isEmpty() && !previousQuestion.isNullOrBlank()) {
                            // Follow-up questions often lack keywords; retry with the prior question's terms.
                            found = repository.search(
                                "$question ${previousQuestion.take(120)}",
                                limit = 4,
                                docNames = scopedDocs
                            )
                        }
                        val editable = scopedDocs.filter { repository.hasWorkbook(it) }
                        val outlines = editable.mapNotNull { doc ->
                            repository.workbookModel(doc)?.let { model -> model.outline(doc) }
                        }
                        PreparedContext(found, editable, outlines)
                    }
                    val hits = prepared.hits
                    val editableDocs = prepared.editableDocs
                    if (hits.isEmpty() && editableDocs.isEmpty() && memory.isEmpty()) {
                        val text = if (scopedDocs.isEmpty()) {
                            "This chat has no documents selected yet. Add or select documents for this chat, then ask again."
                        } else {
                            "I couldn't find anything about that in this chat's documents. Try different words, or add another document."
                        }
                        appendAssistant(chatId, ChatMessage(ChatRole.ASSISTANT, text))
                        status = "No matching content"
                        return@withLock
                    }

                    // Load lazily only when a question actually matches content.
                    if (!ensureModelLoadedLocked(model, token)) {
                        appendAssistant(
                            chatId,
                            ChatMessage(
                                ChatRole.ASSISTANT,
                                "I couldn't load ${model.displayName}. Open setup and make sure the model is downloaded."
                            )
                        )
                        return@withLock
                    }
                    if (token != sessionToken) return@withLock

                    val eng = engine ?: return@withLock
                    val sources = hits.map { "${it.docName} (${it.source})" }.distinct()
                    citations = sources
                    val contextBlock = if (hits.isEmpty()) {
                        "(no matching text chunks)"
                    } else {
                        hits.joinToString("\n---\n") {
                            "[${it.docName} | ${it.source}]\n${it.text}"
                        }
                    }
                    val workbookRules = if (editableDocs.isNotEmpty()) {
                        buildWorkbookRules(editableDocs, prepared.outlines)
                    } else {
                        ""
                    }
                    val prompt = buildString {
                        appendLine("You are a private offline assistant. Answer strictly from the context below.")
                        appendLine("Cite the source page or row. If the answer is not in the context, say you don't know.")
                        if (workbookRules.isNotEmpty()) {
                            appendLine()
                            appendLine(workbookRules)
                            appendLine()
                        }
                        if (memory.isNotEmpty()) {
                            appendLine("Recent conversation (older turns, useful for follow-ups; prefer the context below for facts):")
                            appendLine(memory)
                            appendLine()
                        }
                        appendLine("Context:")
                        appendLine(contextBlock)
                        appendLine()
                        append("Question: ")
                        append(question)
                    }

                    status = "Generating..."
                    var answer = ""
                    var cancelled = false
                    try {
                        eng.generateStream(prompt).collect { piece ->
                            answer += piece
                            streamingText = answer
                        }
                    } catch (e: CancellationException) {
                        cancelled = true
                        throw e
                    } catch (e: Exception) {
                        status = "Generation failed: ${e.message}"
                    } finally {
                        val text = answer.trim()
                        if (text.isNotEmpty()) {
                            // If the model answered a spreadsheet edit command with
                            // actions JSON, validate it and ask the user to confirm
                            // before saving a snapshot. Skipped when cancelled.
                            val proposed = if (myAsk == askToken && editableDocs.isNotEmpty()) {
                                proposeWorkbookActions(text, editableDocs, chatId)
                            } else {
                                null
                            }
                            if (proposed != null) {
                                appendAssistant(chatId, ChatMessage(ChatRole.ASSISTANT, proposed))
                            } else {
                                appendAssistant(chatId, ChatMessage(ChatRole.ASSISTANT, text, sources))
                            }
                        } else if (!cancelled && myAsk == askToken && status == "Generating...") {
                            val message = "The model returned an empty answer. Try shortening the question " +
                                "or reducing the documents in this chat."
                            status = "Empty answer"
                            appendAssistant(chatId, ChatMessage(ChatRole.ASSISTANT, message))
                        }
                        if (myAsk == askToken) {
                            streamingText = ""
                            if (status == "Generating...") status = "Done"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                // Only clear the flags if a newer ask/stop/unload has not taken over.
                if (myAsk == askToken) {
                    generating = false
                    modelLoading = false
                }
            }
        }
    }

    /** Stops generation only; the model stays loaded for the next question. */
    fun stop() {
        askToken++
        engine?.stop()
        genJob?.cancel()
        generating = false
        streamingText = ""
        status = "Stopped"
    }

    private fun stopGenerationInternal() {
        if (generating || genJob?.isActive == true) {
            askToken++
            engine?.stop()
            genJob?.cancel()
        }
        generating = false
        streamingText = ""
    }

    // ------------------------------------------------------------------ Excel editing / snapshots

    private data class PreparedContext(
        val hits: List<com.pocketrag.parser.ParsedChunk>,
        val editableDocs: List<String>,
        val outlines: List<String>
    )

    /**
     * Short "recent turns" block (up to 6 newest messages / ~1200 chars) so
     * follow-up questions can refer to what was just discussed.
     */
    private fun conversationMemory(history: List<ChatMessage>): String {
        if (history.isEmpty()) return ""
        val lines = mutableListOf<String>()
        var budget = 1200
        for (message in history.asReversed()) {
            if (lines.size >= 6) break
            val text = message.text.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) continue
            val clipped = if (text.length > 320) text.take(320) + "…" else text
            val speaker = if (message.role == ChatRole.USER) "User" else "Assistant"
            val line = "$speaker: $clipped"
            if (line.length > budget) break
            lines += line
            budget -= line.length + 1
        }
        return lines.asReversed().joinToString("\n")
    }

    private fun buildWorkbookRules(editableDocs: List<String>, outlines: List<String>): String = buildString {
        appendLine("SPREADSHEET EDITING — editable spreadsheet working copies in this chat (Excel .xlsx and CSV): ${editableDocs.joinToString(", ")}")
        outlines.forEach { appendLine(it) }
        appendLine("The user's original files are never changed; every applied edit is saved as a new snapshot.")
        appendLine("If the user asks to change the spreadsheet (set a cell, add a column or row, update or delete a row, add/rename/delete a sheet), reply with ONLY one JSON object and nothing else (no prose, no markdown):")
        appendLine("{\"actions\":[{\"op\":\"add_column\",\"doc\":\"<workbook name>\",\"sheet\":\"<sheet name>\",\"header\":\"Total\",\"formula\":\"=B{r}*C{r}\"}]}")
        appendLine("Allowed \"op\" values and their fields:")
        appendLine(" - \"set_cell\": \"cell\" (like \"B2\"), \"value\"")
        appendLine(" - \"add_column\": \"header\", plus either \"formula\" (a row template where {r} is replaced by the row number, e.g. \"=B{r}*C{r}\") or \"values\" (array of cell values)")
        appendLine(" - \"add_row\": \"values\" (array of cell values, appended as the next row)")
        appendLine(" - \"update_row\": \"row\" (1-based row number), \"values\" (array)")
        appendLine(" - \"delete_row\": \"row\" (1-based row number)")
        appendLine(" - \"add_sheet\": \"name\"")
        appendLine(" - \"rename_sheet\": \"sheet\" (current name), \"name\" (new name)")
        appendLine(" - \"delete_sheet\": \"sheet\"")
        appendLine("Every action may include \"doc\" (the workbook name); it is required when more than one workbook is listed. Use the exact sheet names and column letters from the outline above. Prefer formulas for calculated columns (start with \"=\"). Row 1 is usually headers; data starts at row 2.")
        appendLine("CSV workbooks have a single sheet named \"CSV\" and only support data actions (set_cell, add_column, add_row, update_row, delete_row); never use sheet actions on a CSV file.")
        append("If the user is only asking a question and not asking to modify the spreadsheet, do NOT output JSON; answer normally from the context.")
    }

    /**
     * If [raw] contains a spreadsheet actions block, validates it against the
     * current working copies (without saving) and opens a confirm dialog.
     * Returns an assistant message (proposal or validation error), or null when
     * [raw] is a normal answer.
     */
    private suspend fun proposeWorkbookActions(raw: String, editableDocs: List<String>, chatId: Long): String? {
        if (editableDocs.isEmpty()) return null
        val actions = ActionParser.extractActions(raw) ?: return null

        val grouped = LinkedHashMap<String, MutableList<EditAction>>()
        for (action in actions) {
            if (action.doc.isNullOrBlank() && editableDocs.size > 1) {
                status = "Edit not applied"
                return "Couldn't prepare the spreadsheet change: more than one workbook is in this chat " +
                    "(${editableDocs.joinToString(", ")}), so each action needs a \"doc\" field naming its workbook."
            }
            val target = resolveWorkbookDoc(action.doc, editableDocs)
            if (target == null) {
                status = "Edit not applied"
                return "Couldn't prepare the spreadsheet change: workbook \"${action.doc ?: "?"}\" is not part of this chat " +
                    "(workbooks here: ${editableDocs.joinToString(", ")})."
            }
            grouped.getOrPut(target) { mutableListOf() } += action
        }

        val previews = mutableListOf<String>()
        try {
            withContext(Dispatchers.IO) {
                for ((doc, docActions) in grouped) {
                    val summaries = repository.previewWorkbookActions(doc, docActions)
                    previews += "\"$doc\": " + summaries.joinToString("; ")
                }
            }
        } catch (e: EditException) {
            status = "Edit not applied"
            return "Couldn't prepare the spreadsheet change: ${e.message}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "Edit not applied"
            return "Couldn't prepare the spreadsheet change: ${e.message ?: e.javaClass.simpleName}"
        }

        pendingEditActions = grouped.mapValues { it.value.toList() }
        pendingWorkbookEdit = PendingWorkbookEdit(
            chatId = chatId,
            previews = previews
        )
        status = "Review spreadsheet edit"
        return buildString {
            appendLine("Proposed spreadsheet change (not saved yet):")
            previews.forEach { appendLine("• $it") }
            append("Use Apply to save it as a new snapshot, or Discard to ignore it.")
        }
    }

    /** Applies the edit the user just confirmed in the pending preview dialog. */
    fun applyPendingEdit() {
        if (generating || genJob?.isActive == true) {
            status = "Wait for the current answer to finish"
            return
        }
        if (workbookBusy) {
            status = "Wait for the current spreadsheet operation to finish"
            return
        }
        val pending = pendingWorkbookEdit ?: return
        val grouped = pendingEditActions
        clearPendingEdit()
        if (pending.chatId != activeChatId) return
        workbookBusy = true
        viewModelScope.launch {
            status = "Saving snapshot..."
            val summaries = mutableListOf<String>()
            try {
                withContext(Dispatchers.IO) {
                    for ((doc, docActions) in grouped) {
                        val result = repository.applyWorkbookActions(doc, docActions)
                        repository.refreshChunksFromWorkbook(doc)
                        summaries += "\"$doc\" → snapshot v${result.newRevision.rev}: " +
                            result.summaries.joinToString("; ")
                    }
                }
            } catch (e: EditException) {
                status = "Edit not applied"
                appendAssistant(
                    pending.chatId,
                    ChatMessage(ChatRole.ASSISTANT, "Couldn't apply the spreadsheet change: ${e.message}")
                )
                return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Edit not applied"
                appendAssistant(
                    pending.chatId,
                    ChatMessage(
                        ChatRole.ASSISTANT,
                        "Couldn't apply the spreadsheet change: ${e.message ?: e.javaClass.simpleName}"
                    )
                )
                return@launch
            } finally {
                workbookBusy = false
            }
            documents = repository.documents()
            refreshWorkbooks()
            status = "Snapshot saved"
            appendAssistant(pending.chatId, ChatMessage(ChatRole.ASSISTANT, savedSnapshotMessage(summaries)))
        }
    }

    /** Discards the proposed edit; no snapshot is saved. */
    fun discardPendingEdit() {
        val pending = pendingWorkbookEdit ?: return
        clearPendingEdit()
        status = "Edit discarded — no snapshot saved"
        appendAssistant(
            pending.chatId,
            ChatMessage(ChatRole.ASSISTANT, "Discarded the proposed spreadsheet change — no snapshot was saved.")
        )
    }

    private fun clearPendingEdit() {
        pendingWorkbookEdit = null
        pendingEditActions = emptyMap()
    }

    private fun savedSnapshotMessage(summaries: List<String>): String = buildString {
        appendLine("Saved a new snapshot.")
        summaries.forEach { appendLine("• $it") }
        append("The original file was not changed. Use \"Save copy\" above the chat to export this snapshot as a new file on your device (same format as the original).")
    }

    /** One-tap undo: restores the revision before the current snapshot as a new snapshot. */
    fun undoLastWorkbookEdit(docName: String) {
        if (generating || genJob?.isActive == true) {
            status = "Wait for the current answer to finish"
            return
        }
        if (workbookBusy) {
            status = "Wait for the current spreadsheet operation to finish"
            return
        }
        val info = workbooks.firstOrNull { it.docName == docName } ?: repository.workbookInfo(docName)
        val previous = info?.previousRevision()
        if (previous == null) {
            status = "Nothing to undo for \"$docName\""
            return
        }
        workbookBusy = true
        viewModelScope.launch {
            status = "Undoing last change..."
            try {
                val result = withContext(Dispatchers.IO) {
                    val res = repository.restoreWorkbook(docName, previous.rev)
                    repository.refreshChunksFromWorkbook(docName)
                    res
                }
                documents = repository.documents()
                refreshWorkbooks()
                status = "Undid last change of \"$docName\": restored v${previous.rev} as snapshot v${result.newRevision.rev}"
                activeChatId?.let { chatId ->
                    appendAssistant(
                        chatId,
                        ChatMessage(
                            ChatRole.ASSISTANT,
                            "Undid the last change to \"$docName\": restored snapshot v${previous.rev} as new snapshot v${result.newRevision.rev}."
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Could not undo: ${e.message}"
            } finally {
                workbookBusy = false
            }
        }
    }

    private fun resolveWorkbookDoc(requested: String?, docs: List<String>): String? {
        if (docs.isEmpty()) return null
        // Only default to the sole workbook; with several workbooks the action
        // must name its target (validated in proposeWorkbookActions).
        if (requested.isNullOrBlank()) return docs.singleOrNull()
        docs.firstOrNull { it.equals(requested, ignoreCase = true) }?.let { return it }
        val requestedBase = requested
            .removeSuffix(".xlsx").removeSuffix(".XLSX")
            .removeSuffix(".csv").removeSuffix(".CSV")
            .trim()
        docs.firstOrNull {
            it.contains(requested, ignoreCase = true) ||
                it.substringBeforeLast('.').equals(requestedBase, ignoreCase = true)
        }?.let { return it }
        docs.firstOrNull {
            requested.contains(it.substringBeforeLast('.'), ignoreCase = true)
        }?.let { return it }
        return null
    }

    private fun refreshWorkbooks() {
        workbooks = documents.mapNotNull { doc -> repository.workbookInfo(doc.name) }
    }

    /** Restores an older snapshot's content as a new snapshot and re-indexes it. */
    fun restoreSnapshot(docName: String, rev: Int) {
        if (workbookBusy) {
            status = "Wait for the current spreadsheet operation to finish"
            return
        }
        workbookBusy = true
        viewModelScope.launch {
            status = "Restoring snapshot v$rev..."
            try {
                val result = withContext(Dispatchers.IO) {
                    val res = repository.restoreWorkbook(docName, rev)
                    repository.refreshChunksFromWorkbook(docName)
                    res
                }
                documents = repository.documents()
                refreshWorkbooks()
                status = "Restored v$rev of \"$docName\" as new snapshot v${result.newRevision.rev}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = "Could not restore the snapshot: ${e.message}"
            } finally {
                workbookBusy = false
            }
        }
    }

    /** Writes the chosen snapshot as a fresh .xlsx to a SAF destination chosen by the user. */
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

    private fun appendAssistant(chatId: Long, message: ChatMessage) {
        if (chatId == activeChatId) {
            messages = messages + message
        }
        chatStore.addMessage(chatId, message)
        refreshChats()
    }

    /** Must be called while holding [engineLock]. */
    private suspend fun ensureModelLoadedLocked(model: ModelSpec, token: Int): Boolean {
        if (modelLoaded && engine != null) return true
        modelLoading = true
        status = "Loading ${model.displayName}..."
        var error: String? = null
        val ok = try {
            withContext(Dispatchers.IO) {
                val eng = engine ?: LlamaEngine().also { engine = it }
                eng.loadModel(
                    modelManager.localModelFile(model).absolutePath,
                    2048,
                    Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
                )
            }
        } catch (e: CancellationException) {
            unloadAfterCancelledLoadLocked()
            throw e
        } catch (t: Throwable) {
            error = t.message
            false
        }
        modelLoading = false
        modelLoaded = ok
        if (!ok && token == sessionToken) {
            status = if (error != null) {
                "Could not start the model engine: $error"
            } else {
                "Could not load ${model.displayName}. Re-download it from setup."
            }
        }
        return ok
    }

    /**
     * The native load is not interruptible: if the coroutine was cancelled while
     * loading, the model may already sit in RAM. Free it before rethrowing.
     * Must be called while holding [engineLock].
     */
    private suspend fun unloadAfterCancelledLoadLocked() {
        modelLoading = false
        val eng = engine ?: return
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { eng.unload() }
        }
        engine = null
        modelLoaded = false
    }

    // ------------------------------------------------------------------ teardown

    /** Leaving the chat screen: frees the model from RAM and clears ephemeral state. */
    fun closeSession() {
        clearPendingEdit()
        sessionToken++
        askToken++
        val oldGen = genJob
        val oldLoad = loadJob
        engine?.stop()
        oldGen?.cancel()
        oldLoad?.cancel()
        genJob = null
        loadJob = null
        currentModel = null
        modelName = ""
        modelLoaded = false
        modelLoading = false
        generating = false
        activeChatId = null
        showChatList = false
        chatDocs = emptyList()
        chatTitle = "New chat"
        messages = emptyList()
        streamingText = ""
        citations = emptyList()
        status = ""
        workbooks = emptyList()

        viewModelScope.launch {
            engineLock.withLock {
                oldGen?.cancelAndJoin()
                oldLoad?.cancelAndJoin()
                val eng = engine
                if (eng != null) {
                    withContext(Dispatchers.IO) { eng.unload() }
                    engine = null
                }
            }
        }
    }

    private fun refreshChats() {
        chats = chatStore.listChats()
    }

    override fun onCleared() {
        // viewModelScope is cancelled before onCleared, but a native load/generate
        // call may still be unwinding. Stop it, then unload on a background thread
        // once the engine lock is free so a context is never freed while in use.
        val eng = engine
        engine = null
        if (eng != null) {
            eng.stop()
            val unloader = Thread {
                runBlocking {
                    engineLock.withLock {
                        runCatching { eng.unload() }
                    }
                }
            }
            unloader.name = "pocketrag-llama-unload"
            unloader.isDaemon = true
            unloader.start()
        }
        super.onCleared()
    }
}
