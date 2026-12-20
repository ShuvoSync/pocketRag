package com.pocketrag

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.pocketrag.ui.ChatScreen
import com.pocketrag.ui.ChatViewModel
import com.pocketrag.ui.SetupScreen
import com.pocketrag.ui.SetupViewModel

class MainActivity : ComponentActivity() {
    private var onBackground: (() -> Unit)? = null

    override fun onStop() {
        super.onStop()
        // Never keep the LLM resident in RAM while the app is in the background.
        onBackground?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                val setupVm: SetupViewModel = viewModel()
                val chatVm: ChatViewModel = viewModel()
                var chatting by rememberSaveable { mutableStateOf(false) }
                val sessionActive = chatVm.sessionActive
                // After process death rememberSaveable may restore chatting=true,
                // but the new ChatViewModel has no active session. Fall back to setup.
                LaunchedEffect(chatting, sessionActive) {
                    if (chatting && !sessionActive) chatting = false
                }
                SideEffect { onBackground = { chatVm.onAppBackgrounded() } }

                val mimeTypes = remember {
                    arrayOf(
                        "application/pdf",
                        "text/csv",
                        "text/comma-separated-values",
                        "application/csv",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    )
                }

                // "Save copy": asks the user where to create a brand-new file
                // (.xlsx or .csv, matching the snapshot). Originals are never overwritten.
                var pendingExport by remember { mutableStateOf<ExportRequest?>(null) }
                val onExportResult: (Uri?) -> Unit = { uri ->
                    val request = pendingExport
                    pendingExport = null
                    if (uri != null && request != null) {
                        if (request.fromChat) {
                            chatVm.exportSnapshotTo(uri, request.docName, request.rev)
                        } else {
                            setupVm.exportSnapshotTo(uri, request.docName, request.rev)
                        }
                    }
                }
                val xlsxExportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    )
                ) { uri -> onExportResult(uri) }
                val csvExportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("text/csv")
                ) { uri -> onExportResult(uri) }
                val exportCopy: (Boolean, String, Int?, String) -> Unit = { fromChat, docName, rev, suggestedName ->
                    pendingExport = ExportRequest(docName, rev, suggestedName, fromChat)
                    if (suggestedName.endsWith(".csv", ignoreCase = true)) {
                        csvExportLauncher.launch(suggestedName)
                    } else {
                        xlsxExportLauncher.launch(suggestedName)
                    }
                }

                var pendingImport by remember { mutableStateOf<PendingImportRequest?>(null) }

                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    uri ?: return@rememberLauncherForActivityResult
                    // Keep read access across restarts so cached docs can be re-indexed.
                    try {
                        contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    } catch (_: SecurityException) {
                        // Some providers do not offer persistable permissions.
                    }
                    val name = displayName(uri)
                    val fromChat = chatting && sessionActive
                    val existing = (if (fromChat) chatVm.documents else setupVm.documents).any { it.name == name }
                    if (existing) {
                        // Importing a same-name file would replace its chunks (and reset
                        // spreadsheet snapshots to v1) — ask first.
                        pendingImport = PendingImportRequest(fromChat, uri, name)
                    } else if (fromChat) {
                        chatVm.addDocument(uri, name)
                    } else {
                        setupVm.addDocument(uri, name)
                    }
                }

                if (chatting && sessionActive) {
                    ChatScreen(
                        vm = chatVm,
                        onPickFile = { picker.launch(mimeTypes) },
                        onBack = {
                            chatVm.closeSession()
                            chatting = false
                            setupVm.refresh()
                        },
                        onExportCopy = { docName, rev, suggestedName ->
                            exportCopy(true, docName, rev, suggestedName)
                        }
                    )
                } else {
                    SetupScreen(
                        vm = setupVm,
                        onPickFile = { picker.launch(mimeTypes) },
                        onStartChat = { model ->
                            chatVm.startSession(model, setupVm.documents)
                            chatting = true
                        },
                        onExportCopy = { docName, rev, suggestedName ->
                            exportCopy(false, docName, rev, suggestedName)
                        }
                    )
                }

                pendingImport?.let { request ->
                    val snapshotCount = if (request.fromChat) {
                        chatVm.workbooks.firstOrNull { it.docName == request.name }?.revisions?.size
                    } else {
                        setupVm.workbooks[request.name]?.revisions?.size
                    }
                    AlertDialog(
                        onDismissRequest = { pendingImport = null },
                        title = { Text("Replace cached document?") },
                        text = {
                            Text(
                                buildString {
                                    append("A cached document named \"${request.name}\" already exists. Importing this file will replace its cached search chunks")
                                    if (snapshotCount != null && snapshotCount > 0) {
                                        append(" and reset its spreadsheet snapshots (currently $snapshotCount) to a new snapshot v1")
                                    }
                                    append(". Your original file is not touched.")
                                }
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                pendingImport = null
                                if (request.fromChat) {
                                    chatVm.addDocument(request.uri, request.name)
                                } else {
                                    setupVm.addDocument(request.uri, request.name)
                                }
                            }) { Text("Replace") }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingImport = null }) { Text("Cancel") }
                        }
                    )
                }
            }
        }
    }

    private data class PendingImportRequest(
        val fromChat: Boolean,
        val uri: Uri,
        val name: String
    )

    private data class ExportRequest(
        val docName: String,
        val rev: Int?,
        val suggestedName: String,
        val fromChat: Boolean
    )

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else "document"
        } ?: "document"
}
