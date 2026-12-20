package com.pocketrag.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pocketrag.data.DocRef
import com.pocketrag.llm.DeviceStats
import com.pocketrag.llm.ModelSpec
import com.pocketrag.sheet.WorkbookInfo

@Composable
fun SetupScreen(
    vm: SetupViewModel,
    onPickFile: () -> Unit,
    onStartChat: (ModelSpec) -> Unit,
    onExportCopy: (docName: String, rev: Int?, suggestedName: String) -> Unit
) {
    var historyDoc by remember { mutableStateOf<String?>(null) }
    var removeDoc by remember { mutableStateOf<String?>(null) }
    var deleteModel by remember { mutableStateOf<ModelUi?>(null) }

    if (vm.editorOpen) {
        DocumentEditorScreen(vm)
        return
    }

    val stats = vm.stats
    val visibleModels = vm.modelList
        .filter { it.fitsRam }
        .sortedWith(compareByDescending<ModelUi> { it.recommended }.thenBy { it.spec.sizeBytes })
    val hiddenCount = vm.modelList.count { !it.fitsRam }
    val selected = vm.selectedModel

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("PocketRAG", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Private, offline chat with your PDFs and spreadsheets. Nothing leaves this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DeviceCard(stats)

        Text("Local models", style = MaterialTheme.typography.titleMedium)
        Text(
            "Models are downloaded once (Wi-Fi recommended) and run fully offline. Pick a model yourself: download it, tap \"Use this model\", then Continue.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        visibleModels.forEach { model ->
            ModelRow(
                ui = model,
                selected = model.spec.id == vm.selectedModelId,
                downloadingId = vm.downloadingId,
                downloadFraction = vm.downloadFraction,
                downloadText = vm.downloadText,
                onSelect = { vm.selectModel(model.spec) },
                onDownload = { vm.download(model.spec) },
                onCancel = { vm.cancelDownload() },
                onDelete = { deleteModel = model }
            )
        }

        if (hiddenCount > 0) {
            Text(
                "$hiddenCount larger model(s) hidden — they need more RAM than this phone has.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        HorizontalDivider()

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Documents", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(
                "${vm.documents.size} cached",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            "Documents are parsed once and cached on the device, so the next launch is instant.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (vm.documents.isEmpty()) {
            Text(
                "No documents yet. Add a PDF, CSV or XLSX file.",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            vm.documents.forEach { doc ->
                val workbook = vm.workbooks[doc.name]
                DocumentRow(
                    doc = doc,
                    workbook = workbook,
                    onEdit = { vm.openEditor(doc.name) },
                    onRemove = { removeDoc = doc.name },
                    onSaveCopy = {
                        if (workbook != null) {
                            onExportCopy(doc.name, workbook.currentRev, suggestedExportName(doc.name))
                        }
                    },
                    onHistory = { historyDoc = doc.name },
                    onUndo = { vm.undoLastEdit(doc.name) }
                )
            }
        }

        OutlinedButton(
            onClick = onPickFile,
            enabled = !vm.busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Add PDF / CSV / Excel")
        }
        if (vm.busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Spacer(Modifier.height(4.dp))

        val anyDownloaded = vm.modelList.any { it.downloaded && it.fitsRam }
        Button(
            onClick = {
                val model = selected
                if (model != null && model.downloaded) onStartChat(model.spec)
            },
            enabled = selected?.downloaded == true && !vm.busy && vm.downloadingId == null,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                when {
                    selected?.downloaded == true -> "Continue with ${selected.spec.displayName}"
                    anyDownloaded -> "Select a downloaded model to continue"
                    else -> "Download a model to continue"
                }
            )
        }

        if (vm.status.isNotBlank()) {
            Text(
                vm.status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(Modifier.height(8.dp))
    }

    val openWorkbook = historyDoc?.let { name -> vm.workbooks[name] }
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

    removeDoc?.let { name ->
        val snapCount = vm.workbooks[name]?.revisions?.size ?: 0
        AlertDialog(
            onDismissRequest = { removeDoc = null },
            title = { Text("Remove document?") },
            text = {
                Text(
                    buildString {
                        append("Remove \"$name\" from this device? Its cached chunks will be deleted")
                        if (snapCount > 0) append(" along with $snapCount spreadsheet snapshot(s)")
                        append(". Your original file is not touched.")
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    removeDoc = null
                    vm.removeDocument(name)
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { removeDoc = null }) { Text("Cancel") }
            }
        )
    }

    deleteModel?.let { model ->
        AlertDialog(
            onDismissRequest = { deleteModel = null },
            title = { Text("Delete model?") },
            text = {
                Text(
                    "Delete ${model.spec.displayName} from this device? You can download it again later." +
                        (if (model.spec.id == vm.selectedModelId) {
                            " It is currently selected, so you'll need to choose another model."
                        } else {
                            ""
                        })
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteModel = null
                    vm.deleteModel(model.spec)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteModel = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun DeviceCard(stats: DeviceStats) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("This device", style = MaterialTheme.typography.titleMedium)
            StatRow("RAM", "${formatGb(stats.availRamGb)} GB free of ${formatGb(stats.totalRamGb)} GB")
            val usedFraction = if (stats.totalRamGb <= 0.0) {
                0f
            } else {
                ((stats.totalRamGb - stats.availRamGb) / stats.totalRamGb).toFloat().coerceIn(0f, 1f)
            }
            LinearProgressIndicator(progress = { usedFraction }, modifier = Modifier.fillMaxWidth())
            StatRow("Storage", "${formatGb(stats.freeStorageGb)} GB free of ${formatGb(stats.totalStorageGb)} GB")
            StatRow("CPU", "${stats.cpuCores} cores · ${stats.abi}")
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(72.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ModelRow(
    ui: ModelUi,
    selected: Boolean,
    downloadingId: String?,
    downloadFraction: Float,
    downloadText: String,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val spec = ui.spec
    val downloading = downloadingId == spec.id

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (selected) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        } else {
            CardDefaults.cardColors()
        }
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    spec.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                val badge = listOfNotNull(
                    "Best fit".takeIf { ui.recommended },
                    "Selected".takeIf { selected }
                ).joinToString(" · ")
                if (badge.isNotEmpty()) {
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Text(
                "${formatParams(spec.paramsB)} parameters · ${formatBytes(spec.sizeBytes)} · needs ${formatRamGb(spec.minRamGb)} GB RAM",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                spec.note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            when {
                downloading -> {
                    LinearProgressIndicator(
                        progress = { downloadFraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            downloadText,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        TextButton(onClick = onCancel) { Text("Cancel") }
                    }
                }

                ui.downloaded -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!selected) {
                            TextButton(onClick = onSelect) { Text("Use this model") }
                        }
                        TextButton(onClick = onDelete) { Text("Delete model") }
                    }
                }

                !ui.fitsStorage -> {
                    Text(
                        "Not enough free storage — needs ${formatBytes(spec.sizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                else -> {
                    Button(onClick = onDownload, enabled = downloadingId == null) {
                        Text("Download ${formatBytes(spec.sizeBytes)}")
                    }
                }
            }
        }
    }
}

@Composable
private fun DocumentRow(
    doc: DocRef,
    workbook: WorkbookInfo?,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    onSaveCopy: () -> Unit,
    onHistory: () -> Unit,
    onUndo: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        doc.name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${doc.chunkCount} chunks cached" +
                            if (workbook != null) " · spreadsheet snapshot v${workbook.currentRev}" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onEdit) { Text("Edit") }
                TextButton(onClick = onRemove) { Text("Remove") }
            }
            if (workbook != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (workbook.revisions.size > 1) {
                        TextButton(onClick = onUndo) { Text("Undo") }
                    }
                    TextButton(onClick = onSaveCopy) { Text("Save copy") }
                    TextButton(onClick = onHistory) { Text("History (${workbook.revisions.size})") }
                }
            }
        }
    }
}

@Composable
private fun DocumentEditorScreen(vm: SetupViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Edit document",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { vm.closeEditor() }) { Text("Cancel") }
        }
        Text(
            "Editing \"${vm.editorOriginalName}\"",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            "Saving creates a NEW cached document. Your original file and its cached copy are not changed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
        OutlinedTextField(
            value = vm.editorName,
            onValueChange = { vm.updateEditorName(it) },
            label = { Text("New document name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${vm.editorChunks.size} section(s)",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { vm.addChunk() }) { Text("+ Add section") }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(vm.editorChunks) { index, chunk ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = chunk.source,
                                onValueChange = { vm.updateChunkSource(index, it) },
                                label = { Text("Source (page / rows)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { vm.removeChunk(index) },
                                enabled = vm.editorChunks.size > 1
                            ) { Text("Remove") }
                        }
                        OutlinedTextField(
                            value = chunk.text,
                            onValueChange = { vm.updateChunkText(index, it) },
                            label = { Text("Text") },
                            minLines = 4,
                            maxLines = 12,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        if (vm.status.isNotBlank()) {
            Text(
                vm.status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        if (vm.busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Button(
            onClick = { vm.saveEditor() },
            enabled = !vm.busy && vm.editorName.isNotBlank(),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text("Save as new document")
        }
    }
}
