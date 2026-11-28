package tech.devline.scropy_ui.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import tech.devline.scropy_ui.adb.AdbConnection
import tech.devline.scropy_ui.ui.components.ConsoleNotice
import tech.devline.scropy_ui.ui.components.SvgIcon

@Composable
fun rememberTerminalWorkspace(connection: AdbConnection): TerminalWorkspace {
    val context = LocalContext.current
    val workspace = remember(context, connection) { TerminalWorkspace(context, connection) }
    DisposableEffect(workspace) {
        onDispose { workspace.close() }
    }
    return workspace
}

@Composable
fun TerminalPane(workspace: TerminalWorkspace, modifier: Modifier = Modifier) {
    var showTools by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val compactHeight = maxHeight < 280.dp
        Column(Modifier.fillMaxSize()) {
            if (!compactHeight) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SvgIcon("terminal", null, Modifier.size(16.dp), MaterialTheme.colorScheme.primary)
                    Text(workspace.status, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${workspace.columns} × ${workspace.rows}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            workspace.error?.let { error ->
                ConsoleNotice(error, isError = true,
                    modifier = Modifier.heightIn(max = 104.dp).verticalScroll(rememberScrollState()).padding(8.dp))
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (workspace.view != null && workspace.rendererAvailable) {
                    AndroidView(
                        factory = { workspace.attach()!! },
                        modifier = Modifier.fillMaxSize(),
                        onReset = null,
                        onRelease = { workspace.detach() },
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = workspace::showKeyboard, enabled = workspace.running) {
                        SvgIcon("keyboard", "Show terminal keyboard")
                    }
                    Box {
                        IconButton(onClick = { showTools = true }) { SvgIcon("more", "Terminal tools") }
                        DropdownMenu(expanded = showTools, onDismissRequest = { showTools = false }) {
                            DropdownMenuItem(text = { Text("Copy selection") },
                                leadingIcon = { SvgIcon("copy", null) },
                                onClick = { showTools = false; workspace.copySelection() })
                            DropdownMenuItem(text = { Text("Select all output") },
                                leadingIcon = { SvgIcon("file-text", null) },
                                onClick = { showTools = false; workspace.selectAll() })
                            DropdownMenuItem(text = { Text("Paste…") }, enabled = workspace.running,
                                leadingIcon = { SvgIcon("clipboard", null) },
                                onClick = { showTools = false; workspace.requestPaste() })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Larger text") }, enabled = workspace.fontSize < 26,
                                onClick = { workspace.changeFontSize(1) })
                            DropdownMenuItem(text = { Text("Smaller text") }, enabled = workspace.fontSize > 10,
                                onClick = { workspace.changeFontSize(-1) })
                            DropdownMenuItem(text = { Text("Clear scrollback") },
                                leadingIcon = { SvgIcon("trash", null) },
                                onClick = { showTools = false; workspace.clearScrollback() })
                        }
                    }
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TerminalKey("Esc", workspace.running) { workspace.key("\u001b") }
                        TerminalKey("Tab", workspace.running) { workspace.key("\t") }
                        TerminalKey("Enter", workspace.running) { workspace.key("\r") }
                        TerminalKey("Ctrl+C", workspace.running) { workspace.key("\u0003") }
                        for ((icon, description, code) in listOf(
                            Triple("arrow-up", "Previous command or up", "A"),
                            Triple("arrow-down", "Next command or down", "B"),
                            Triple("arrow-left", "Move cursor left", "D"),
                            Triple("arrow-right", "Move cursor right", "C"),
                        )) {
                            IconButton(onClick = { workspace.arrow(code) }, enabled = workspace.running) {
                                SvgIcon(icon, description)
                            }
                        }
                        TerminalKey("Ctrl+D", workspace.running) { workspace.key("\u0004") }
                        TerminalKey("Ctrl+Z", workspace.running) { workspace.key("\u001a") }
                        TerminalKey("Ctrl+L", workspace.running) { workspace.key("\u000c") }
                        TerminalKey("Ctrl+R", workspace.running) { workspace.key("\u0012") }
                        TerminalKey("Home", workspace.running) { workspace.arrow("H") }
                        TerminalKey("End", workspace.running) { workspace.arrow("F") }
                        TerminalKey("PgUp", workspace.running) { workspace.key("\u001b[5~") }
                        TerminalKey("PgDn", workspace.running) { workspace.key("\u001b[6~") }
                    }
                }
            }
        }
    }

    workspace.pendingPaste?.let { text ->
        AlertDialog(
            onDismissRequest = workspace::cancelPaste,
            icon = { SvgIcon("clipboard", null) },
            title = { Text("Paste into remote shell?") },
            text = {
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Pasted text may execute commands, especially if it contains line breaks. Review it before continuing.",
                        style = MaterialTheme.typography.bodySmall)
                    Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
            },
            confirmButton = {
                TextButton(onClick = workspace::confirmPaste, enabled = workspace.running) { Text("Paste") }
            },
            dismissButton = { TextButton(onClick = workspace::cancelPaste) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TerminalKey(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 10.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace))
    }
}
