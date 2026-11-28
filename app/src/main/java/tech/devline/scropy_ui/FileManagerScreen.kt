package tech.devline.scropy_ui

import android.os.Environment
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.adb.AdbSync
import tech.devline.scropy_ui.adb.DirEntry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileManagerTab(
    conn: AdbConnection,
    transfers: MutableList<TransferJob>,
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
        val rawName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?: "upload_${System.currentTimeMillis()}"
        val destPath = joinPath(currentPath, rawName)
        val jobIndex = transfers.size
        transfers.add(
            TransferJob(
                direction  = TransferDirection.UPLOAD,
                name       = rawName,
                remotePath = destPath,
                localPath  = uri.toString(),
                totalBytes = runCatching {
                    ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                }.getOrElse { -1L },
            )
        )
        onSwitchToTransfers()
        scope.launch {
            runCatching {
                withSync(conn) {
                    ctx.contentResolver.openInputStream(uri)!!.use { inp ->
                        pushFileFrom(inp, destPath)
                    }
                }
            }.fold(
                onSuccess = {
                    val j = transfers[jobIndex]
                    transfers[jobIndex] = j.copy(
                        status = TransferStatus.SUCCESS,
                        transferredBytes = j.totalBytes,
                    )
                    loadDir(currentPath)
                },
                onFailure = { e ->
                    transfers[jobIndex] = transfers[jobIndex].copy(
                        status = TransferStatus.FAILED,
                        error  = e.message,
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
    Column(modifier = Modifier.fillMaxSize()) {

        // ── Top row: breadcrumb + actions ─────────────────────────────────
        Surface(tonalElevation = 2.dp) {
            Row(
                modifier          = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (pathStack.size > 1) {
                    IconButton(
                        onClick = { pathStack = pathStack.dropLast(1) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Up", modifier = Modifier.size(18.dp))
                    }
                }

                if (showPathInput) {
                    OutlinedTextField(
                        value       = manualPathText,
                        onValueChange = { manualPathText = it },
                        modifier    = Modifier.weight(1f).height(48.dp),
                        singleLine  = true,
                        placeholder = { Text("Enter path…", fontSize = 12.sp) },
                        textStyle   = androidx.compose.ui.text.TextStyle(
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                        ),
                    )
                    IconButton(onClick = {
                        val p = manualPathText.trim()
                        if (p.isNotEmpty()) {
                            pathStack = pathStack + p
                        }
                        showPathInput = false; manualPathText = ""
                    }, modifier = Modifier.size(36.dp)) {
                        Text("↵", fontSize = 18.sp)
                    }
                    IconButton(
                        onClick = { showPathInput = false; manualPathText = "" },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Cancel", modifier = Modifier.size(18.dp))
                    }
                } else {
                    PathBreadcrumb(
                        pathStack = pathStack,
                        modifier  = Modifier.weight(1f),
                        onTap     = { idx -> pathStack = pathStack.subList(0, idx + 1) },
                    )
                    // Sort menu
                    Box {
                        IconButton(onClick = { showSortMenu = true }, modifier = Modifier.size(36.dp)) {
                            Text("⇅", fontSize = 16.sp)
                        }
                        DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                            Text(
                                "Sort by",
                                style    = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                            SortMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text          = { Text(mode.label) },
                                    onClick       = { sortMode = mode; showSortMenu = false; loadDir(currentPath) },
                                    leadingIcon   = if (sortMode == mode) ({ Text("✓") }) else null,
                                )
                            }
                        }
                    }
                    // New folder
                    IconButton(onClick = { showNewFolderDialog = true }, modifier = Modifier.size(36.dp)) {
                        Text("✚", fontSize = 16.sp)
                    }
                    // Go-to-path
                    IconButton(onClick = { manualPathText = currentPath; showPathInput = true }, modifier = Modifier.size(36.dp)) {
                        Text("⌨", fontSize = 16.sp)
                    }
                    // Refresh
                    IconButton(onClick = { loadDir(currentPath) }, modifier = Modifier.size(36.dp)) {
                        Text("↺", fontSize = 16.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(1.dp))

        // ── File list ─────────────────────────────────────────────────────
        Box(modifier = Modifier.weight(1f)) {
            when {
                loading -> Box(
                    modifier            = Modifier.fillMaxSize(),
                    contentAlignment    = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(12.dp))
                        Text("Loading…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                listErr != null -> Box(
                    modifier            = Modifier.fillMaxSize(),
                    contentAlignment    = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                        Text("⚠ $listErr",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(onClick = { loadDir(currentPath) }) { Text("Retry") }
                    }
                }

                entries.isEmpty() -> Box(
                    modifier            = Modifier.fillMaxSize(),
                    contentAlignment    = Alignment.Center,
                ) {
                    Text(
                        "Empty directory",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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

        // ── Upload FAB row ────────────────────────────────────────────────
        Surface(tonalElevation = 2.dp) {
            Row(
                modifier         = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                Button(onClick = { uploadLauncher.launch("*/*") }) {
                    Text("⬆  Upload to ${currentPath.substringAfterLast('/')}")
                }
            }
        }
    }

    // ── Bottom sheet: file / folder actions ───────────────────────────────
    if (showEntrySheet) {
        val entry = selectedEntry ?: return
        ModalBottomSheet(onDismissRequest = { showEntrySheet = false }) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 48.dp),
            ) {
                Text(
                    entry.name,
                    style    = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
                        leadingContent   = { Text("⬇", fontSize = 20.sp) },
                        modifier         = Modifier.clickable {
                            showEntrySheet = false
                            val srcPath  = joinPath(currentPath, entry.name)
                            val destDir  = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                                ?: ctx.filesDir
                            val destFile = File(destDir, entry.name)
                            val jobIndex = transfers.size
                            transfers.add(
                                TransferJob(
                                    direction    = TransferDirection.DOWNLOAD,
                                    name         = entry.name,
                                    remotePath   = srcPath,
                                    localPath    = destFile.absolutePath,
                                    totalBytes   = entry.size,
                                )
                            )
                            onSwitchToTransfers()
                            scope.launch {
                                runCatching {
                                    destFile.parentFile?.mkdirs()
                                    withSync(conn) {
                                        destFile.outputStream().buffered().use { out ->
                                            pullFileTo(srcPath, out)
                                        }
                                    }
                                }.fold(
                                    onSuccess = {
                                        transfers[jobIndex] = transfers[jobIndex].copy(
                                            status           = TransferStatus.SUCCESS,
                                            transferredBytes = entry.size,
                                        )
                                    },
                                    onFailure = { e ->
                                        transfers[jobIndex] = transfers[jobIndex].copy(
                                            status = TransferStatus.FAILED,
                                            error  = e.message,
                                        )
                                    },
                                )
                            }
                        },
                    )
                    HorizontalDivider()
                }

                // ── Rename ────────────────────────────────────────────────
                ListItem(
                    headlineContent  = { Text("Rename") },
                    leadingContent   = { Text("✏", fontSize = 20.sp) },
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
                    leadingContent   = { Text("🗑", fontSize = 20.sp) },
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
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false; newFolderName = "" },
            title = { Text("New Folder") },
            text  = {
                OutlinedTextField(
                    value         = newFolderName,
                    onValueChange = { newFolderName = it },
                    label         = { Text("Folder name") },
                    singleLine    = true,
                    modifier      = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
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
                TextButton(onClick = { showNewFolderDialog = false; newFolderName = "" }) { Text("Cancel") }
            },
        )
    }

    // ── Dialog: rename ────────────────────────────────────────────────────
    showRenameDialog?.let { entry ->
        AlertDialog(
            onDismissRequest = { showRenameDialog = null; renameText = "" },
            title = { Text("Rename") },
            text  = {
                OutlinedTextField(
                    value         = renameText,
                    onValueChange = { renameText = it },
                    label         = { Text("New name") },
                    singleLine    = true,
                    modifier      = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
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
                TextButton(onClick = { showRenameDialog = null; renameText = "" }) { Text("Cancel") }
            },
        )
    }

    // ── Dialog: delete confirm ─────────────────────────────────────────────
    showDeleteConfirm?.let { entry ->
        val isDir = entry.isDirectory
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = null },
            icon  = { Text("⚠", fontSize = 24.sp) },
            title = { Text("Delete ${if (isDir) "folder" else "file"}") },
            text  = {
                Text(
                    "\"${entry.name}\"${if (isDir) " and all its contents" else ""} will be permanently deleted.",
                )
            },
            confirmButton = {
                Button(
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
                TextButton(onClick = { showDeleteConfirm = null }) { Text("Cancel") }
            },
        )
    }
}

// ─── Transfers panel (shared tab) ─────────────────────────────────────────────

@Composable
fun TransfersPanel(transfers: List<TransferJob>) {
    if (transfers.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("⇅", fontSize = 36.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Text(
                    "No transfers yet.\nUse the Files tab to upload or download.",
                    style    = MaterialTheme.typography.bodySmall,
                    color    = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    LazyColumn(
        modifier      = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(transfers.reversed(), key = { it.id }) { job ->
            TransferJobRow(job)
        }
    }
}

@Composable
private fun TransferJobRow(job: TransferJob) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier          = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (job.direction == TransferDirection.UPLOAD) "⬆" else "⬇",
                fontSize = 22.sp,
                modifier = Modifier.padding(end = 12.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    job.name,
                    style    = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    job.remotePath,
                    style    = MaterialTheme.typography.bodySmall,
                    color    = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (job.status == TransferStatus.RUNNING && job.totalBytes > 0) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress   = { (job.transferredBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f) },
                        modifier   = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${formatSize(job.transferredBytes)} / ${formatSize(job.totalBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (job.status == TransferStatus.RUNNING) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else if (job.status == TransferStatus.FAILED && job.error != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        job.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(Modifier.width(8.dp))
            val (badge, badgeColor) = when (job.status) {
                TransferStatus.RUNNING -> Pair("…",  MaterialTheme.colorScheme.primary)
                TransferStatus.SUCCESS -> Pair("✓",  Color(0xFF4CAF50))
                TransferStatus.FAILED  -> Pair("✗",  MaterialTheme.colorScheme.error)
            }
            Text(badge, fontSize = 18.sp, color = badgeColor)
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
    Row(
        modifier          = Modifier
            .fillMaxWidth()
            .clickable(onClick = onTap)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text     = if (entry.isDirectory) "📁" else fileIcon(entry.name),
            fontSize = 22.sp,
            modifier = Modifier.padding(end = 12.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                entry.name,
                style    = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!entry.isDirectory || entry.size > 0) {
                Text(
                    buildString {
                        if (!entry.isDirectory) append(formatSize(entry.size))
                        if (!entry.isDirectory && entry.mtime > 0) append("  ·  ")
                        if (entry.mtime > 0) append(formatDate(entry.mtime))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (entry.isDirectory) {
            Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp))
        }
        IconButton(onClick = onOptions, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.MoreVert, contentDescription = "Options",
                modifier = Modifier.size(18.dp))
        }
    }
}

private fun fileIcon(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "apk"                          -> "📦"
        "jpg", "jpeg", "png", "gif",
        "webp", "bmp", "heic"         -> "🖼"
        "mp4", "mkv", "avi", "mov",
        "webm", "3gp"                 -> "🎬"
        "mp3", "m4a", "ogg", "flac",
        "wav", "aac"                  -> "🎵"
        "pdf"                          -> "📕"
        "zip", "tar", "gz", "xz",
        "bz2", "7z", "rar"            -> "🗜"
        "txt", "log", "md", "xml",
        "json", "yaml", "yml",
        "cfg", "conf", "ini"          -> "📄"
        "db", "sqlite", "sqlite3"     -> "🗃"
        else                           -> "📄"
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

    LaunchedEffect(pathStack.size) {
        if (pathStack.isNotEmpty()) listState.animateScrollToItem(pathStack.size - 1)
    }

    LazyRow(
        state                = listState,
        modifier             = modifier,
        verticalAlignment    = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        itemsIndexed(pathStack) { idx, path ->
            val seg = path.substringAfterLast('/').ifEmpty { "/" }
            val isLast = idx == pathStack.lastIndex

            if (idx > 0) {
                Text(
                    " / ",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text  = seg,
                style = MaterialTheme.typography.labelSmall,
                color = if (isLast) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.primary,
                modifier = if (!isLast)
                    Modifier.clickable { onTap(idx) }.padding(horizontal = 2.dp)
                else
                    Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}
