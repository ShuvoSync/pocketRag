package com.pocketrag.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pocketrag.data.ChatMessage
import com.pocketrag.data.ChatRole
import com.pocketrag.data.ChatSession
import com.pocketrag.data.DocRef
import com.pocketrag.sheet.WorkbookInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onPickFile: () -> Unit,
    onBack: () -> Unit,
    onExportCopy: (docName: String, rev: Int?, suggestedName: String) -> Unit
) {
    if (vm.showChatList) {
        ChatsListScreen(vm = vm, onPickFile = onPickFile, onBack = onBack)
    } else {
        ConversationScreen(vm = vm, onPickFile = onPickFile, onBack = onBack, onExportCopy = onExportCopy)
    }
}

// --------------------------------------------------------------------- chat list

@Composable
private fun ChatsListScreen(
    vm: ChatViewModel,
    onPickFile: () -> Unit,
    onBack: () -> Unit
) {
    var showNewChat by remember { mutableStateOf(false) }
    var renameChat by remember { mutableStateOf<ChatSession?>(null) }
    var deleteChat by remember { mutableStateOf<ChatSession?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Chats", style = MaterialTheme.typography.titleLarge)
                Text(
                    "${vm.modelName} · ${modelStateLabel(vm)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = onBack) { Text("Change model") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { showNewChat = true }) { Text("New chat") }
            OutlinedButton(onClick = onPickFile) { Text("Add document") }
        }

        if (vm.status.isNotBlank()) {
            Text(
                vm.status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (vm.chats.isEmpty()) {
            Text(
                "No chats yet. Tap New chat and pick which cached documents this chat should use.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 24.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(vm.chats, key = { it.id }) { chat ->
                    ChatRow(
                        chat = chat,
                        isActive = chat.id == vm.activeChatId,
                        onOpen = { vm.openChat(chat.id) },
                        onRename = { renameChat = chat },
                        onDelete = { deleteChat = chat }
                    )
                }
            }
        }
    }

    if (showNewChat) {
        DocPickerDialog(
            title = "New chat — choose documents",
            allDocs = vm.documents,
            initialSelected = vm.documents.map { it.name },
            confirmLabel = "Start chat",
            onDismiss = { showNewChat = false },
            onConfirm = { docs ->
                showNewChat = false
                vm.newChat(docs)
            },
            onAddDocument = {
                showNewChat = false
                onPickFile()
            }
        )
    }

    renameChat?.let { chat ->
        RenameChatDialog(
            initial = chat.title,
            onDismiss = { renameChat = null },
            onConfirm = { newName ->
                renameChat = null
                vm.renameChat(chat.id, newName)
            }
        )
    }

    deleteChat?.let { chat ->
        AlertDialog(
            onDismissRequest = { deleteChat = null },
            title = { Text("Delete chat?") },
            text = {
                Text(
                    "Delete \"${chat.title}\" and its ${chat.messageCount} message(s)? This cannot be undone. " +
                        "Cached documents and spreadsheet snapshots are kept."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteChat = null
                    vm.deleteChat(chat.id)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteChat = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ChatRow(
    chat: ChatSession,
    isActive: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (isActive) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        } else {
            CardDefaults.cardColors()
        }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    chat.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val docsLabel = if (chat.docNames.isEmpty()) {
                    "No documents"
                } else {
                    "${chat.docNames.size} doc(s): " + chat.docNames.joinToString(", ")
                }
                Text(
                    docsLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${chat.messageCount} message(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            TextButton(
                onClick = onOpen,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) { Text("Open") }
            TextButton(
                onClick = onRename,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) { Text("Rename") }
            TextButton(
                onClick = onDelete,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) { Text("Delete") }
        }
    }
}

@Composable
private fun RenameChatDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename chat") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 80) name = it },
                label = { Text("Chat name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

// --------------------------------------------------------------------- conversation

@Composable
private fun ConversationScreen(
    vm: ChatViewModel,
    onPickFile: () -> Unit,
    onBack: () -> Unit,
    onExportCopy: (docName: String, rev: Int?, suggestedName: String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var editDocs by remember { mutableStateOf(false) }
    var historyDoc by remember { mutableStateOf<String?>(null) }
    var renameOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val chatWorkbooks = vm.workbooks.filter { it.docName in vm.chatDocs }

    val itemCount = vm.messages.size + if (vm.streamingText.isNotEmpty()) 1 else 0
    LaunchedEffect(itemCount, vm.streamingText.length) {
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.openChatList() }) { Text("Chats") }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { renameOpen = true }
            ) {
                Text(
                    vm.chatTitle,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${vm.modelName} · ${modelStateLabel(vm)} · tap title to rename",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(onClick = onBack) { Text("Change model") }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = { vm.toggleModel() },
                enabled = !vm.modelLoading
            ) {
                Text(
                    when {
                        vm.modelLoading -> "Loading…"
                        vm.modelLoaded -> "Unload model"
                        else -> "Load model"
                    }
                )
            }
            OutlinedButton(onClick = { editDocs = true }) {
                Text("Docs (${vm.chatDocs.size})")
            }
            if (vm.generating) {
                OutlinedButton(onClick = { vm.stop() }) { Text("Stop") }
            }
        }

        Text(
            if (vm.chatDocs.isEmpty()) {
                "No documents in this chat — tap Docs to choose."
            } else {
                "Docs: " + vm.chatDocs.joinToString(", ")
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        // Editable spreadsheets (xlsx/csv): the original stays untouched; edits become snapshots.
        chatWorkbooks.forEach { info ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Sheet: ${info.docName} · snapshot v${info.currentRev}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (info.revisions.size > 1) {
                    TextButton(
                        onClick = { vm.undoLastWorkbookEdit(info.docName) },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                    ) { Text("Undo") }
                }
                TextButton(
                    onClick = {
                        onExportCopy(info.docName, info.currentRev, suggestedExportName(info.docName))
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("Save copy") }
                TextButton(
                    onClick = { historyDoc = info.docName },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) { Text("History (${info.revisions.size})") }
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (vm.messages.isEmpty() && vm.streamingText.isEmpty()) {
                item {
                    Text(
                        "Ask a question about this chat's documents, or give a command to edit an imported Excel or CSV sheet (for example \"add a column Total = Qty * Price\"). Follow-up questions remember recent turns. Proposed edits wait for your Apply/Discard confirmation, then save as a new snapshot that you can undo; your original file is never changed. The model stays off (and out of RAM) until your first message.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 36.dp)
                    )
                }
            }
            items(vm.messages) { message ->
                MessageBubble(message)
            }
            if (vm.streamingText.isNotEmpty()) {
                item {
                    MessageBubble(ChatMessage(ChatRole.ASSISTANT, vm.streamingText, vm.citations))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Ask about this chat's documents") },
                modifier = Modifier.weight(1f),
                maxLines = 4,
                enabled = !vm.generating
            )
            Spacer(Modifier.width(6.dp))
            Button(
                onClick = {
                    val q = query.trim()
                    if (q.isNotEmpty() && !vm.generating) {
                        query = ""
                        vm.ask(q)
                    }
                },
                enabled = query.isNotBlank() && !vm.generating
            ) { Text("Ask") }
        }

        if (vm.status.isNotBlank()) {
            Text(
                vm.status,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (renameOpen) {
        RenameChatDialog(
            initial = vm.chatTitle,
            onDismiss = { renameOpen = false },
            onConfirm = { newName ->
                renameOpen = false
                val id = vm.activeChatId
                if (id != null) vm.renameChat(id, newName)
            }
        )
    }

    if (editDocs) {
        DocPickerDialog(
            title = "Documents for this chat",
            allDocs = vm.documents,
            initialSelected = vm.chatDocs,
            confirmLabel = "Save",
            onDismiss = { editDocs = false },
            onConfirm = { docs ->
                editDocs = false
                vm.updateActiveChatDocs(docs)
            },
            onAddDocument = {
                editDocs = false
                onPickFile()
            }
        )
    }

    val openWorkbook = historyDoc?.let { doc -> chatWorkbooks.firstOrNull { it.docName == doc } }
    if (openWorkbook != null) {
        SnapshotHistoryDialog(
            info = openWorkbook,
            onDismiss = { historyDoc = null },
            onSaveCopy = { rev ->
                onExportCopy(openWorkbook.docName, rev, suggestedExportName(openWorkbook.docName))
            },
            onRestore = { rev ->
                historyDoc = null
                vm.restoreSnapshot(openWorkbook.docName, rev)
            }
        )
    }

    vm.pendingWorkbookEdit?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.discardPendingEdit() },
            title = { Text("Apply spreadsheet edit?") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Review the proposed change. Apply saves it as a new snapshot; Discard leaves your spreadsheets unchanged. Your original file is never changed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    pending.previews.forEach { line ->
                        Text("• $line", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.applyPendingEdit() }) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { vm.discardPendingEdit() }) { Text("Discard") }
            }
        )
    }
}

fun suggestedExportName(docName: String): String {
    val base = docName.substringBeforeLast('.', docName)
    val ext = docName.substringAfterLast('.', "xlsx").ifBlank { "xlsx" }
    return "$base (edited).$ext"
}

@Composable
fun SnapshotHistoryDialog(
    info: WorkbookInfo,
    onDismiss: () -> Unit,
    onSaveCopy: (Int) -> Unit,
    onRestore: (Int) -> Unit
) {
    val formatter = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "Snapshots — ${info.docName}",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Every edit is saved on this device as a numbered snapshot. Your original file is never changed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                info.revisions.sortedByDescending { it.rev }.forEach { revision ->
                    val isCurrent = revision.rev == info.currentRev
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = if (isCurrent) {
                            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                        } else {
                            CardDefaults.cardColors()
                        }
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "v${revision.rev} · ${revision.label}" + if (isCurrent) " · current" else "",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                revision.summary.ifBlank { revision.label },
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                formatter.format(Date(revision.createdAt)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(onClick = { onSaveCopy(revision.rev) }) { Text("Save copy") }
                                if (!isCurrent) {
                                    TextButton(onClick = { onRestore(revision.rev) }) { Text("Restore") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

private fun modelStateLabel(vm: ChatViewModel): String = when {
    vm.modelLoading -> "loading model…"
    vm.modelLoaded -> "model loaded (in RAM)"
    else -> "model off (loads on ask)"
}

// --------------------------------------------------------------------- messages & picker

@Composable
private fun MessageBubble(message: ChatMessage) {
    val isUser = message.role == ChatRole.USER
    Box(modifier = Modifier.fillMaxWidth()) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (isUser) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.fillMaxWidth(if (isUser) 0.88f else 1f)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(message.text, style = MaterialTheme.typography.bodyMedium)
                if (message.sources.isNotEmpty()) {
                    Text(
                        "Sources: " + message.sources.joinToString(", "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun DocPickerDialog(
    title: String,
    allDocs: List<DocRef>,
    initialSelected: List<String>,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
    onAddDocument: (() -> Unit)? = null
) {
    var selected by remember(initialSelected) { mutableStateOf(initialSelected.toSet()) }
    val availableNames = allDocs.map { it.name }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (allDocs.isEmpty()) {
                    Text(
                        "No cached documents yet. Add a PDF, CSV or Excel file first.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                allDocs.forEach { doc ->
                    val checked = doc.name in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selected = if (checked) selected - doc.name else selected + doc.name
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = {
                                selected = if (checked) selected - doc.name else selected + doc.name
                            }
                        )
                        Text(
                            doc.name,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${doc.chunkCount} chunks",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (onAddDocument != null) {
                    TextButton(onClick = onAddDocument) { Text("+ Add document") }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(availableNames.filter { it in selected }) },
                enabled = selected.isNotEmpty()
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
