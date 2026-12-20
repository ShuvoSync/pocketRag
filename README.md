# PocketRAG

Offline Android RAG app for querying PDF, CSV &amp; Excel files (and editing spreadsheets from chat) using quantized local LLMs (llama.cpp / GGUF). Zero cloud, zero subscriptions, 100% private.

## What it does

### 1. Setup screen (launch)

Shows your device's available RAM, storage and CPU, and suggests a model that fits:

| Model | File | Size | Needs RAM |
|---|---|---|---|
| Qwen2.5 0.5B Instruct Q4_K_M | `Qwen2.5-0.5B-Instruct-Q4_K_M.gguf` | 379 MB | 1.5 GB |
| Gemma 3 1B IT Q4_K_M | `google_gemma-3-1b-it-Q4_K_M.gguf` | 769 MB | 2.5 GB |
| Qwen2.5 1.5B Instruct Q4_K_M | `Qwen2.5-1.5B-Instruct-Q4_K_M.gguf` | 940 MB | 4 GB |
| Llama 3.2 3B Instruct Q4_K_M | `Llama-3.2-3B-Instruct-Q4_K_M.gguf` | 1.9 GB | 6.5 GB |

- Models larger than the phone's RAM are hidden (never suggested).
- The app marks the largest model that fits RAM **and** CPU core count as **Best fit**, and only offers downloads when there is enough free storage.
- **Manual model choice:** nothing is downloaded, selected or started automatically.
  - Each compatible card has **Download <size>** (in-app download from Hugging Face with progress bar and **Cancel**). When it finishes, the card just offers **Use this model**.
  - Tap **Use this model** on any downloaded model to select it (highlighted with **Selected**). Only then does **Continue with …** become enabled.
  - Downloaded cards also have **Delete model** to free storage (deleting the selected model clears the selection).
- **Documents (cached):** PDF/CSV/XLSX files are parsed once and stored in SQLite FTS5 (`pocketrag.db`), with their URI permissions persisted so the cache survives restarts. Each cached document has **Edit** and **Remove**.
  - Imported `.xlsx` and `.csv` files also get an editable working-copy snapshot (`spreadsheet snapshot v1`) and show **Save copy** and **History (N)** right on the setup screen — no need to enter a chat to export or restore them.

### 2. Document editor

**Edit** opens the cached chunks (pages/row batches) of a document so you can change the text, edit the source label, remove a section or add a new one.
**Saving always creates a new cached document** (default name like `report (edited).pdf`, auto-numbered if it exists). The original file and its cached copy are never modified. Snapshots preserve the page/row sources for citations.

### 3. Chats

- Each chat is saved in `pocketrag_chats.db` with its title and its own **document scope**.
- **Chats** button lists all chats (title, documents, message count); you can **Open**, **Rename**, or **Delete** (with confirmation) each one, or start a **New chat** and pick documents with checkboxes.
- **Renaming:** use **Rename** in the chats list, or simply tap the chat title in an open chat. A chat you renamed keeps your name; the auto-title from the first question only applies while the chat is still called "New chat".
- **Docs (N)** in a chat edits which cached documents that chat searches.
- Entering chat opens your most recent chat; with no chats yet, a first chat is created with all cached documents so you can chat right away.
- **Conversation memory:** each question includes the last few turns (up to 6 recent messages, ~1200 characters, clipped per message) so follow-ups like "and the second one?" work. If keyword search finds nothing for a follow-up, it retries using terms from your previous question.
- Answers stream in (2K context, max 256 tokens) with source citations; **Stop** cancels generation.

### 4. Editing spreadsheets from chat (Excel `.xlsx` and CSV snapshots)

When you import an `.xlsx` or `.csv` file, the app keeps an **editable working copy** of the sheet on the device (`files/workbooks/<doc>/rev_<n>.json`). Your original file is only ever read — never written.

- In a chat that includes an imported `.xlsx` or `.csv` document, you can give commands such as *"add a column Total = Qty * Price"*, *"set B2 to 100"*, *"delete row 5"*, *"add a row …"*, plus for `.xlsx`: *"rename sheet Sales to Revenue"*, *"add a sheet Summary"* or *"delete sheet Notes"*.
- CSV files are treated as a single-sheet workbook (sheet `CSV`); data actions (`set_cell`, `add_column`, `add_row`, `update_row`, `delete_row`) work, sheet actions are rejected. CSV parsing handles quoted fields, doubled quotes and multiline cells.
- The model sees a compact outline of the workbook (sheet names, columns, sample rows) and answers edit commands with a strict JSON action list. The app validates those actions against the current snapshot and shows an **Apply / Discard** preview with the exact changes it would make — nothing is saved until you tap **Apply**. Applying stores a **new numbered snapshot** (v2, v3, …) and re-indexes the document so later questions see the new values; invalid actions are rejected before the preview appears.
- The chat shows `Sheet: <file> · snapshot vN` with **Undo**, **Save copy** and **History (N)**:
  - **Undo** (shown once there are at least two snapshots) restores the snapshot from before the current one as a new snapshot in one tap — the previous state is never deleted.
  - **Save copy** opens Android's "create document" screen (default name `<name> (edited).xlsx` or `.csv`) and writes a brand-new file with all changes from the current snapshot. The original file is never overwritten.
  - **History (N)** lists every snapshot (imported v1, edits, restores). Each revision can be exported with **Save copy**; older revisions can be **Restore**d (restoring creates yet another new snapshot, so nothing is lost).
- The **setup screen** shows the same workbook snapshot version on each `.xlsx`/`.csv` document row with **Undo**, **Save copy** and **History (N)** buttons, so you can undo/export/restore without opening a chat.
- Export details:
  - `.xlsx` is generated by a small built-in XLSX writer (values, formulas, multiple sheets, inline strings) with no heavy Office dependency; cell styling/formatting from the original is not carried over.
  - `.csv` is written as UTF-8 CSV with proper quoting for commas, quotes and newlines.
- Formulas in `.xlsx` are kept as formulas; CSV cells are plain text (a formula-like string is exported as text). The app does not evaluate formulas itself.

### 5. LLM RAM lifecycle

The model is **only in RAM while you are actively using it**:

- Entering chat does **not** load the model; the first question that matches content loads it lazily.
- **Unload model / Load model** button in the chat header gives explicit control.
- On the first question, a chat with no matching content does not even load the model (once a conversation has history, follow-ups are always sent with that recent history).
- Leaving chat (**Change model**) unloads the model.
- The app unloads the model in `onStop()` (app backgrounded, screen off, or while the file picker is open).
- Every load / generate / unload is serialized through one mutex; cancelling while loading unloads the non-interruptible native load.

## Project layout

```
app/                 Android app (Kotlin, Jetpack Compose, Material 3)
  MainActivity.kt    Setup <-> Chat navigation, SAF picker, persisted URI permissions, onStop unload
  ui/                SetupScreen, SetupViewModel (+ editor), ChatScreen, ChatViewModel, Format
  llm/               ModelManager (device stats, recommendation, downloader), LlamaEngine
  parser/            PdfParser (PDFBox-Android), ExcelParser (CSV + fastexcel + workbook model)
  sheet/             WorkbookModel/Editor/ActionParser, WorkbookStore (snapshots), XlsxWriter (export), CsvCodec (CSV read/write)
  retrieval/         FtsIndex (SQLite FTS5 chunks, doc registry, scoped search)
  data/              DocRef, DocumentRepository, ChatModels, ChatStore
llama/               JNI bridge + C++ llama.cpp integration (pocketrag-llama.so)
```

## Build

Requirements: Android Studio (or Gradle 8.9+, Android SDK 35, NDK, CMake 3.22.1+, JDK 17). arm64-v8a only, minSdk 28. `gradle.properties` already enables AndroidX (`android.useAndroidX=true`), which the AndroidX/Compose dependencies require.

1. Fetch a current llama.cpp into the native folder (not checked in). The JNI bridge uses the current memory API (`llama_get_memory` / `llama_memory_clear`), not the removed `llama_kv_cache_clear`:

```bash
cd llama/src/main/cpp
git clone --depth 1 https://github.com/ggml-org/llama.cpp.git
```

If the build reports missing `llama.cpp` sources, this clone step has not been run; CMake stops with the exact clone command.

2. Build and install:

```bash
gradle wrapper          # once, if there is no gradlew
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

(The root `build.gradle.kts` pins AGP 8.7.3 and Kotlin 2.0.21.)

## Use

1. Open the app → setup screen shows RAM / storage / CPU, models and cached documents.
2. Download the model you want (Wi-Fi recommended) from the fitting models shown, then tap **Use this model** on its card. Nothing is auto-selected.
3. Add PDF / CSV / Excel documents, optionally **Edit** one to save an edited copy. Imported Excel/CSV rows also have **Save copy** and **History**.
4. Tap **Continue with <model>**.
5. You land in your most recent chat (or a new chat with all documents). Use **Chats** to switch, **Rename** or tap the title to rename a chat, **New chat** to pick a different document set, **Docs (N)** to change this chat's documents, and **Load/Unload model** to control RAM use.
6. Ask questions (follow-ups remember recent turns); the model loads on the first matching question and frees itself when you leave or background the app.
7. For an imported Excel or CSV file, give editing commands in chat. Each proposed edit is validated and shown for you to **Apply** or **Discard**; applied edits create a snapshot. Use **Undo** to roll back the last change in one tap, **Save copy** to export a new `.xlsx`/`.csv` on your device, and **History** to review/restore/export older snapshots. The same snapshot tools are on the setup screen document rows.

## Notes

- Internet permission is only used for the one-time model download from Hugging Face; everything else runs locally.
- Retrieval is FTS5 keyword matching (no embeddings), so rephrasing or synonyms may miss.
- Re-uploading the same file replaces its old chunks; for `.xlsx` and `.csv` it also restarts its snapshots at v1. Editing in the setup editor saves a separate new text document (not a spreadsheet).
- Formulas in `.xlsx` are kept as formulas (both in snapshots and exported `.xlsx`); the app does not evaluate them, so search indexes the formula text rather than its computed result. CSV cells are plain text; a formula-like value is exported as literal CSV text.
- **Unsaved changes:** nothing is written to disk when the model proposes a spreadsheet edit; you must tap **Apply** in the confirmation dialog. **Discard** (or dismissing the dialog) leaves the workbook unchanged; both choices are recorded in the chat.
- **Cleanup:** removing a cached document asks for confirmation (showing how many snapshots will be lost), deletes its chunks and workbook snapshots, removes it from every chat's document scope, and never touches your original file. Importing a file with the same name as a cached document also asks first, since it replaces the chunks and restarts snapshots at v1.
- Small local models (0.5B–3B) may occasionally mis-plan sheet edits (wrong cell reference or invalid JSON); invalid actions are rejected with a clear error before you are asked to apply anything, valid proposals are shown for confirmation first, and you can Undo or restore any previous snapshot. CSV files accept only data actions (no add/rename/delete sheet) and export their single first sheet. Command-based workbook edits run on the working copy — formatting, charts, pivot tables and merged cells are not preserved on export.
- `llama.cpp` is expected at `llama/src/main/cpp/llama.cpp`; the build produces `libpocketrag-llama.so`.
