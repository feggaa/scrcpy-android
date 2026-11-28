package tech.devline.scropy_ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import tech.devline.scropy_ui.ui.components.SvgIcon
import tech.devline.scropy_ui.ui.components.ConsoleSectionLabel
import tech.devline.scropy_ui.ui.components.ConsoleEmptyState
import tech.devline.scropy_ui.ui.components.ConsoleNotice
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.adb.AdbSync
import tech.devline.scropy_ui.adb.DirEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

// ─── Transfer model ───────────────────────────────────────────────────────────

enum class TransferDirection { UPLOAD, DOWNLOAD }
enum class TransferStatus   { RUNNING, SUCCESS, FAILED }

data class TransferJob(
    val id: String                = UUID.randomUUID().toString(),
    val direction: TransferDirection,
    val name: String,
    val remotePath: String,
    val localPath: String,
    val totalBytes: Long          = -1L,
    val transferredBytes: Long    = 0L,
    val status: TransferStatus    = TransferStatus.RUNNING,
    val error: String?            = null,
)

private suspend fun withTransferProgress(
    onProgress: (Long) -> Unit,
    transfer: suspend ((Long) -> Unit) -> Unit,
) = coroutineScope {
    val transferred = AtomicLong(0L)
    var lastReported = -1L
    fun publish() {
        val bytes = transferred.get()
        if (bytes != lastReported) {
            onProgress(bytes)
            lastReported = bytes
        }
    }
    // Sample I/O counts on the caller's UI context without queueing a task per chunk.
    val updates = launch {
        while (true) {
            delay(100)
            publish()
        }
    }
    try {
        transfer { transferred.set(it) }
    } finally {
        updates.cancel()
        publish()
    }
}

private data class UploadMetadata(val name: String, val size: Long)

private suspend fun readUploadMetadata(resolver: ContentResolver, uri: Uri, fallbackName: String): UploadMetadata =
    withContext(Dispatchers.IO) {
        var displayName: String? = null
        var size = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) displayName = cursor.getString(nameColumn)
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                }
            }
        }
        // Provider display names are filenames, not paths or document identifiers.
        val name = displayName?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() && it != "." && it != ".." && '\u0000' !in it }
            ?: run {
                val extension = runCatching {
                    MimeTypeMap.getSingleton().getExtensionFromMimeType(resolver.getType(uri))
                }.getOrNull()?.takeIf { it.isNotBlank() }
                fallbackName + (extension?.let { ".$it" } ?: "")
            }
        if (size < 0L) {
            size = runCatching {
                resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            }.getOrDefault(-1L)
        }
        UploadMetadata(name, size)
    }

// ─── Sort mode ────────────────────────────────────────────────────────────────

enum class SortMode(val label: String) {
    NAME("Name"),
    SIZE("Size"),
    DATE("Date Modified"),
}

// ─── Sync helper ──────────────────────────────────────────────────────────────

/**
 * Opens a fresh "sync:" stream, executes [block] on an [AdbSync] instance,
 * then gracefully quits and closes the stream.
 * Each file operation should call this independently to stay stateless.
 */
internal suspend fun <T> withSync(conn: AdbConnection, block: AdbSync.() -> T): T =
    withContext(Dispatchers.IO) {
        val stream = conn.open("sync:")
        val sync   = AdbSync(stream.inputStream, stream.outputStream)
        try {
            block(sync)
        } finally {
            runCatching { sync.quit() }
            runCatching { stream.close() }
        }
    }

// ─── Path / format helpers ────────────────────────────────────────────────────

internal fun joinPath(dir: String, name: String): String =
    if (dir == "/") "/$name"
    else if (dir.endsWith('/')) "$dir$name"
    else "$dir/$name"

internal fun formatSize(bytes: Long): String = when {
    bytes < 0L            -> "—"
    bytes < 1_024L        -> "$bytes B"
    bytes < 1_048_576L    -> "${"%.1f".format(bytes / 1_024.0)} KB"
    bytes < 1_073_741_824L-> "${"%.1f".format(bytes / 1_048_576.0)} MB"
    else                  -> "${"%.2f".format(bytes / 1_073_741_824.0)} GB"
}

private val dateFormatter = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault())

internal fun formatDate(epochSec: Long): String =
    if (epochSec <= 0L) "—" else dateFormatter.format(Date(epochSec * 1000L))

// ─── Shell helper (delete / mkdir / rename) ───────────────────────────────────

internal suspend fun runShell(conn: AdbConnection, cmd: String): String =
    withContext(Dispatchers.IO) {
        runCatching {
            val s   = conn.open("shell:$cmd")
            val buf = ByteArray(4096)
            val sb  = StringBuilder()
            while (true) {
                val n = s.inputStream.read(buf)
                if (n < 0) break
                sb.append(String(buf, 0, n, Charsets.UTF_8))
            }
            s.close()
            sb.toString().trim()
        }.getOrElse { it.message ?: "error" }
    }

// ─── File Manager Tab (embedded inside ShellTerminalScreen) ──────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FileManagerTab(
    conn: AdbConnection,
    transfers: MutableList<TransferJob>,
    transferScope: CoroutineScope,
    onSwitchToTransfers: () -> Unit,
) {
    val ctx   = LocalContext.current
    val scope = rememberCoroutineScope()

    // ── Navigation ────────────────────────────────────────────────────────
    var pathStack by remember { mutableStateOf(listOf("/sdcard")) }
    val currentPath = pathStack.last()

    // ── Directory content ─────────────────────────────────────────────────
    var entries  by remember { mutableStateOf<List<DirEntry>>(emptyList()) }
    var loading  by remember { mutableStateOf(false) }
    var listErr  by remember { mutableStateOf<String?>(null) }
    var sortMode by remember { mutableStateOf(SortMode.NAME) }

    // ── Dialog / menu state ───────────────────────────────────────────────
    var selectedEntry        by remember { mutableStateOf<DirEntry?>(null) }
    var showEntrySheet       by remember { mutableStateOf(false) }
    var showNewFolderDialog  by remember { mutableStateOf(false) }
    var newFolderName        by remember { mutableStateOf("") }
    var showDeleteConfirm    by remember { mutableStateOf<DirEntry?>(null) }
    var showRenameDialog     by remember { mutableStateOf<DirEntry?>(null) }
    var renameText           by remember { mutableStateOf("") }
    var showSortMenu         by remember { mutableStateOf(false) }
    var showPathInput        by remember { mutableStateOf(false) }
    var manualPathText       by remember { mutableStateOf("") }

    // ── Load directory ────────────────────────────────────────────────────
    fun loadDir(path: String) {
        loading = true; listErr = null
        scope.launch {
            runCatching { withSync(conn) { listDir(path) } }
                .fold(
                    onSuccess = { list ->
                        val nameComp = Comparator<DirEntry> { a, b ->
                            a.name.compareTo(b.name, ignoreCase = true)
                        }
                        val comp = when (sortMode) {
                            SortMode.NAME -> nameComp
                            SortMode.SIZE -> compareBy<DirEntry> { it.size }.then(nameComp)
                            SortMode.DATE -> compareBy<DirEntry> { it.mtime }.then(nameComp)
                        }
                        entries = list.sortedWith(
                            compareBy<DirEntry> { !it.isDirectory }.then(comp)
                        )
                        loading = false
                    },
                    onFailure = { e -> listErr = e.message; loading = false; entries = emptyList() },
                )
        }
    }

    // ── File picker (upload) ──────────────────────────────────────────────
    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val fallbackName = "upload_${System.currentTimeMillis()}"
        val destinationDirectory = currentPath
        val jobIndex = transfers.size
        transfers.add(
            TransferJob(
                direction  = TransferDirection.UPLOAD,
                name       = fallbackName,
                remotePath = joinPath(destinationDirectory, fallbackName),
                localPath  = uri.toString(),
            )
        )
        onSwitchToTransfers()
        transferScope.launch {
            runCatching {
                val metadata = readUploadMetadata(ctx.contentResolver, uri, fallbackName)
                val destPath = joinPath(destinationDirectory, metadata.name)
                transfers[jobIndex] = transfers[jobIndex].copy(
                    name = metadata.name,
                    remotePath = destPath,
                    totalBytes = metadata.size,
                )
                withTransferProgress(onProgress = { bytes ->
                    transfers[jobIndex] = transfers[jobIndex].copy(transferredBytes = bytes)
                }) { reportProgress ->
                    withSync(conn) {
                        val input = ctx.contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("The selected file could not be opened")
                        input.use { inp -> pushFileFrom(inp, destPath, onProgress = reportProgress) }
                    }
                }
            }.fold(
                onSuccess = {
                    val j = transfers[jobIndex]
                    transfers[jobIndex] = j.copy(
                        status = TransferStatus.SUCCESS,
                        totalBytes = j.transferredBytes,
                    )
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    transfers[jobIndex] = transfers[jobIndex].copy(
                        status = TransferStatus.FAILED,
                        error  = e.message,
                    )
                },
            )
        }
    }

    var pendingDownload by remember { mutableStateOf<TransferJob?>(null) }
    val downloadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val request = pendingDownload
        pendingDownload = null
        if (uri == null || request == null) return@rememberLauncherForActivityResult
        val jobIndex = transfers.size
        transfers.add(request.copy(localPath = uri.toString()))
        onSwitchToTransfers()
        transferScope.launch {
            runCatching {
                withTransferProgress(onProgress = { bytes ->
                    transfers[jobIndex] = transfers[jobIndex].copy(transferredBytes = bytes)
                }) { reportProgress ->
                    withSync(conn) {
                        val output = ctx.contentResolver.openOutputStream(uri, "wt")
                            ?: throw java.io.IOException("The selected destination could not be opened for writing")
                        output.buffered().use { pullFileTo(request.remotePath, it, onProgress = reportProgress) }
                    }
                }
            }.fold(
                onSuccess = {
                    val j = transfers[jobIndex]
                    transfers[jobIndex] = j.copy(
                        status = TransferStatus.SUCCESS,
                        totalBytes = j.transferredBytes,
                    )
                },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    transfers[jobIndex] = transfers[jobIndex].copy(
                        status = TransferStatus.FAILED,
                        error = e.message,
                    )
                },
            )
        }
    }

    // ── Handle hardware back in file browser ──────────────────────────────
    BackHandler(enabled = pathStack.size > 1) {
        pathStack = pathStack.dropLast(1)
    }

    // ── Auto-load when path changes ───────────────────────────────────────
    LaunchedEffect(currentPath) { loadDir(currentPath) }

    // ─────────────────────────────────────────────────────────────────────
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compactHeight = maxHeight < 360.dp
        Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (!compactHeight) {
                            Row(
                                modifier = Modifier.heightIn(min = 48.dp).padding(end = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SvgIcon("folder", null, tint = MaterialTheme.colorScheme.primary)
                                ConsoleSectionLabel("REMOTE FILES")
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (compactHeight) {
                                IconButton(onClick = { uploadLauncher.launch("*/*") }, modifier = Modifier.size(48.dp)) {
                                    SvgIcon("upload", "Upload file to current directory", tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                            Box {
                                IconButton(onClick = { showSortMenu = true }, modifier = Modifier.size(48.dp)) {
                                    SvgIcon("sort", "Sort files: ${sortMode.label}")
                                }
                                DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                    ConsoleSectionLabel("SORT BY", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                                    SortMode.entries.forEach { mode ->
                                        DropdownMenuItem(
                                            text = { Text(mode.label) },
                                            onClick = { sortMode = mode; showSortMenu = false; loadDir(currentPath) },
                                            leadingIcon = {
                                                SvgIcon(
                                                    if (sortMode == mode) "check" else "sort",
                                                    if (sortMode == mode) "Selected" else null,
                                                    tint = if (sortMode == mode) MaterialTheme.colorScheme.primary
                                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = { showNewFolderDialog = true }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("plus", "Create folder")
                            }
                            IconButton(onClick = { manualPathText = currentPath; showPathInput = true }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("keyboard", "Enter directory path")
                            }
                            IconButton(onClick = { loadDir(currentPath) }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("refresh", "Refresh directory")
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        if (pathStack.size > 1 && !showPathInput) {
                            IconButton(onClick = { pathStack = pathStack.dropLast(1) }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("arrow-left", "Previous directory")
                            }
                        }
                        if (showPathInput) {
                            OutlinedTextField(
                                value = manualPathText,
                                onValueChange = { manualPathText = it },
                                modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                                singleLine = true,
                                label = { Text("Directory path") },
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                shape = RoundedCornerShape(8.dp),
                            )
                            IconButton(onClick = {
                                val p = manualPathText.trim()
                                if (p.isNotEmpty()) pathStack = pathStack + p
                                showPathInput = false; manualPathText = ""
                            }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("arrow-right", "Open directory", tint = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = { showPathInput = false; manualPathText = "" }, modifier = Modifier.size(48.dp)) {
                                SvgIcon("close", "Cancel path entry")
                            }
                        } else {
                            PathBreadcrumb(
                                pathStack = pathStack,
                                modifier = Modifier.weight(1f),
                                onTap = { idx -> pathStack = pathStack.subList(0, idx + 1) },
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // ── File list ─────────────────────────────────────────────────────
            Box(modifier = Modifier.weight(1f)) {
                when {
                    loading -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.height(12.dp))
                        Text("Reading directory…", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace)
                    }

                    listErr != null -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        ConsoleNotice(listErr.orEmpty(), isError = true)
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { loadDir(currentPath) }, modifier = Modifier.heightIn(min = 48.dp)) {
                            SvgIcon("refresh", null)
                            Spacer(Modifier.width(8.dp))
                            Text("Retry directory")
                        }
                    }

                    entries.isEmpty() -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        ConsoleEmptyState(
                            icon = "folder",
                            title = "Directory is empty",
                            description = "Upload a file or create a folder to get started.",
                        )
                    }

                    else -> {
                        val listState = rememberLazyListState()
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            itemsIndexed(entries, key = { _, e -> e.name }) { _, entry ->
                                FileRow(
                                    entry     = entry,
                                    onTap     = {
                                        if (entry.isDirectory) {
                                            pathStack = pathStack + joinPath(currentPath, entry.name)
                                        } else {
                                            selectedEntry = entry
                                            showEntrySheet = true
                                        }
                                    },
                                    onOptions = { selectedEntry = entry; showEntrySheet = true },
                                )
                                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
            }

            if (!compactHeight) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Surface(color = MaterialTheme.colorScheme.surface) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Column(Modifier.heightIn(min = 48.dp).padding(end = 12.dp), verticalArrangement = Arrangement.Center) {
                            Text(
                                if (loading) "Reading…" else "${entries.size} items",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text("Sorted by ${sortMode.label.lowercase()}", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Button(
                            onClick = { uploadLauncher.launch("*/*") },
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            SvgIcon("upload", null)
                            Spacer(Modifier.width(8.dp))
                            Text("Upload file")
                        }
                    }
                }
            }
        }
    }

    // ── Bottom sheet: file / folder actions ───────────────────────────────
    if (showEntrySheet) {
        val entry = selectedEntry ?: return
        ModalBottomSheet(
            onDismissRequest = { showEntrySheet = false },
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
            ) {
                ConsoleSectionLabel(if (entry.isDirectory) "FOLDER ACTIONS" else "FILE ACTIONS")
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SvgIcon(if (entry.isDirectory) "folder" else fileIcon(entry.name), null,
                        tint = MaterialTheme.colorScheme.primary)
                    Text(
                        entry.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                if (!entry.isDirectory) {
                    Text(
                        "${formatSize(entry.size)}  ·  ${formatDate(entry.mtime)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()

                if (!entry.isDirectory) {
                    // ── Download ─────────────────────────────────────────
                    ListItem(
                        headlineContent  = { Text("Download to this device") },
                        leadingContent   = { SvgIcon("download", null, tint = MaterialTheme.colorScheme.primary) },
                        supportingContent = { Text("Choose where to save and the file name") },
                        modifier         = Modifier.clickable {
                            showEntrySheet = false
                            pendingDownload = TransferJob(
                                direction = TransferDirection.DOWNLOAD,
                                name = entry.name,
                                remotePath = joinPath(currentPath, entry.name),
                                localPath = "",
                                totalBytes = entry.size,
                            )
                            downloadLauncher.launch(entry.name)
                        },
                    )
                    HorizontalDivider()
                }

                // ── Rename ────────────────────────────────────────────────
                ListItem(
                    headlineContent  = { Text("Rename") },
                    leadingContent   = { SvgIcon("edit", null) },
                    modifier         = Modifier.clickable {
                        showEntrySheet = false
                        renameText     = entry.name
                        showRenameDialog = entry
                    },
                )
                HorizontalDivider()

                // ── Delete ────────────────────────────────────────────────
                ListItem(
                    headlineContent  = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                    leadingContent   = { SvgIcon("trash", null, tint = MaterialTheme.colorScheme.error) },
                    modifier         = Modifier.clickable {
                        showEntrySheet  = false
                        showDeleteConfirm = entry
                    },
                )
            }
        }
    }

    // ── Dialog: new folder ────────────────────────────────────────────────
    if (showNewFolderDialog) {
        FileConsoleDialog(
            onDismissRequest = { showNewFolderDialog = false; newFolderName = "" },
            icon = "folder",
            title = "Create folder",
            text = {
                Text("Create a directory in", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(currentPath, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value         = newFolderName,
                    onValueChange = { newFolderName = it },
                    label         = { Text("Folder name") },
                    singleLine    = true,
                    textStyle     = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    shape         = RoundedCornerShape(8.dp),
                    modifier      = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                    enabled = newFolderName.isNotBlank(),
                    onClick = {
                        val name = newFolderName.trim()
                        showNewFolderDialog = false; newFolderName = ""
                        scope.launch {
                            runShell(conn, "mkdir -p '${joinPath(currentPath, name)}'")
                            loadDir(currentPath)
                        }
                    },
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false; newFolderName = "" },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            },
        )
    }

    // ── Dialog: rename ────────────────────────────────────────────────────
    showRenameDialog?.let { entry ->
        FileConsoleDialog(
            onDismissRequest = { showRenameDialog = null; renameText = "" },
            icon = "edit",
            title = "Rename entry",
            text = {
                ConsoleSectionLabel("CURRENT NAME")
                Text(entry.name, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value         = renameText,
                    onValueChange = { renameText = it },
                    label         = { Text("New name") },
                    singleLine    = true,
                    textStyle     = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    shape         = RoundedCornerShape(8.dp),
                    modifier      = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                    enabled = renameText.isNotBlank() && renameText != entry.name,
                    onClick = {
                        val newName = renameText.trim()
                        showRenameDialog = null; renameText = ""
                        scope.launch {
                            val src = joinPath(currentPath, entry.name)
                            val dst = joinPath(currentPath, newName)
                            runShell(conn, "mv '$src' '$dst'")
                            loadDir(currentPath)
                        }
                    },
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = null; renameText = "" },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            },
        )
    }

    // ── Dialog: delete confirm ─────────────────────────────────────────────
    showDeleteConfirm?.let { entry ->
        val isDir = entry.isDirectory
        FileConsoleDialog(
            onDismissRequest = { showDeleteConfirm = null },
            icon = "trash",
            title = "Delete ${if (isDir) "folder" else "file"}?",
            isDestructive = true,
            text = {
                Text(entry.name, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(12.dp))
                ConsoleNotice(
                    message = if (isDir) "This folder and all its contents will be permanently deleted. This cannot be undone."
                        else "This file will be permanently deleted. This cannot be undone.",
                    isError = true,
                )
            },
            confirmButton = {
                Button(
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                    onClick = {
                        showDeleteConfirm = null
                        scope.launch {
                            val path = joinPath(currentPath, entry.name)
                            runShell(conn, if (isDir) "rm -rf '$path'" else "rm -f '$path'")
                            loadDir(currentPath)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = null },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
            },
        )
    }
}

// ─── Transfers panel (shared tab) ─────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TransfersPanel(transfers: List<TransferJob>) {
    val running = transfers.count { it.status == TransferStatus.RUNNING }
    val completed = transfers.count { it.status == TransferStatus.SUCCESS }
    val failed = transfers.count { it.status == TransferStatus.FAILED }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 1120.dp).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "transfer-header") {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SvgIcon("upload", null, tint = MaterialTheme.colorScheme.primary)
                        ConsoleSectionLabel("TRANSFER HISTORY")
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Files sent to and received from your device. Newest first.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (transfers.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TransferStatusLabel("clock", "$running active")
                            TransferStatusLabel("check-circle", "$completed complete")
                            TransferStatusLabel("alert", "$failed failed", isError = failed > 0)
                        }
                    }
                }
            }
            if (transfers.isEmpty()) {
                item(key = "transfer-empty") {
                    ConsoleEmptyState(
                        icon = "download",
                        title = "No transfers yet",
                        description = "Use the Files tab to upload a file or select a remote file to download. Your transfer history will appear here.",
                    )
                }
            }
            items(transfers.reversed(), key = { it.id }) { job -> TransferJobRow(job) }
        }
    }
}

@Composable
private fun TransferStatusLabel(icon: String, text: String, isError: Boolean = false) {
    val color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Surface(color = color.copy(alpha = 0.08f), shape = RoundedCornerShape(6.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SvgIcon(icon, null, modifier = Modifier.size(16.dp), tint = color)
            Text(text, style = MaterialTheme.typography.labelSmall, color = color, fontFamily = FontFamily.Monospace)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferJobRow(job: TransferJob) {
    val uploading = job.direction == TransferDirection.UPLOAD
    val progress = if (job.totalBytes > 0L) {
        (job.transferredBytes.toDouble() / job.totalBytes).coerceIn(0.0, 1.0)
    } else 0.0
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        SvgIcon(if (uploading) "upload" else "download", null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(if (uploading) "UPLOAD" else "DOWNLOAD", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontFamily = FontFamily.Monospace)
                    Text(job.name, style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when (job.status) {
                    TransferStatus.RUNNING -> TransferStatusLabel("clock",
                        if (job.totalBytes >= 0 && job.transferredBytes >= job.totalBytes) "Finishing…" else "In progress")
                    TransferStatus.SUCCESS -> TransferStatusLabel("check-circle", "Complete")
                    TransferStatus.FAILED -> TransferStatusLabel("alert", "Failed", isError = true)
                }
                Text(
                    when {
                        job.status == TransferStatus.SUCCESS -> formatSize(job.transferredBytes)
                        job.totalBytes > 0 -> "${formatSize(job.transferredBytes)} / ${formatSize(job.totalBytes)} (${(progress * 100).toInt()}%)"
                        job.totalBytes == 0L -> "${formatSize(job.transferredBytes)} / 0 B"
                        else -> "${formatSize(job.transferredBytes)} transferred · size unknown"
                    },
                    modifier = Modifier.padding(vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Text(
                "REMOTE  ${job.remotePath}", style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "LOCAL   ${job.localPath}", style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (job.status == TransferStatus.RUNNING) {
                if (job.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { progress.toFloat() },
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(4.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                }
            } else if (job.status == TransferStatus.FAILED && job.error != null) {
                ConsoleNotice(job.error, isError = true)
            }
        }
    }
}

// ─── File row ─────────────────────────────────────────────────────────────────

@Composable
private fun FileRow(
    entry: DirEntry,
    onTap: () -> Unit,
    onOptions: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 600.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = if (entry.isDirectory) "Open folder" else "Show file actions", onClick = onTap)
                .heightIn(min = 64.dp)
                .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), shape = RoundedCornerShape(8.dp)) {
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    SvgIcon(
                        if (entry.isDirectory) "folder" else fileIcon(entry.name),
                        if (entry.isDirectory) "Folder" else "File",
                        tint = if (entry.isDirectory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!wide) {
                    Text(
                        buildString {
                            append(if (entry.isDirectory) "Folder" else formatSize(entry.size))
                            if (entry.mtime > 0) append("  ·  ${formatDate(entry.mtime)}")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (wide) {
                Text(
                    if (entry.isDirectory) "Folder" else formatSize(entry.size),
                    modifier = Modifier.width(88.dp),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    formatDate(entry.mtime),
                    modifier = Modifier.width(120.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (entry.isDirectory) {
                SvgIcon("chevron-right", null, modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onOptions, modifier = Modifier.size(48.dp)) {
                SvgIcon("more", "Actions for ${entry.name}")
            }
        }
    }
}

private fun fileIcon(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "apk"                          -> "archive"
        "jpg", "jpeg", "png", "gif",
        "webp", "bmp", "heic"         -> "image"
        "mp4", "mkv", "avi", "mov",
        "webm", "3gp"                 -> "video"
        "mp3", "m4a", "ogg", "flac",
        "wav", "aac"                  -> "music"
        "pdf"                          -> "file-text"
        "zip", "tar", "gz", "xz",
        "bz2", "7z", "rar"            -> "archive"
        "txt", "log", "md"            -> "file-text"
        "xml", "json", "yaml", "yml",
        "cfg", "conf", "ini"          -> "code"
        "db", "sqlite", "sqlite3"     -> "file"
        else                           -> "file"
    }
}

// ─── Path breadcrumb ─────────────────────────────────────────────────────────

@Composable
private fun PathBreadcrumb(
    pathStack: List<String>,
    modifier: Modifier = Modifier,
    onTap: (Int) -> Unit,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(pathStack) {
        if (pathStack.isNotEmpty()) listState.animateScrollToItem(pathStack.size - 1)
    }

    LazyRow(
        state = listState,
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(pathStack) { idx, path ->
            val seg = path.substringAfterLast('/').ifEmpty { "/" }
            val isLast = idx == pathStack.lastIndex
            if (idx > 0) {
                SvgIcon("chevron-right", null, modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(
                onClick = { onTap(idx) },
                enabled = !isLast,
                modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp, max = 280.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurface),
            ) {
                if (idx == 0) {
                    SvgIcon("home", null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(seg, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FileConsoleDialog(
    onDismissRequest: () -> Unit,
    icon: String,
    title: String,
    isDestructive: Boolean = false,
    text: @Composable ColumnScope.() -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().imePadding().padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = maxHeight),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Column(
                        modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            SvgIcon(icon, null,
                                tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(20.dp))
                        text()
                        Spacer(Modifier.height(16.dp))
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        dismissButton()
                        Spacer(Modifier.width(8.dp))
                        confirmButton()
                    }
                }
            }
        }
    }
}
