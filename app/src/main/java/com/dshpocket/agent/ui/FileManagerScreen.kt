package com.dshpocket.agent.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dshpocket.agent.core.BaseEngine
import com.dshpocket.agent.i18n.t
import com.dshpocket.agent.ui.components.PocketCard
import com.dshpocket.agent.ui.theme.LocalPocketAccents
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class FileEntry(val name: String, val isDir: Boolean, val size: String, val time: String)

/** 单引号转义，防止文件名里的 ' 破坏 shell 命令。 */
private fun shq(path: String): String = "'" + path.replace("'", "'\\''") + "'"

private sealed interface Op {
    data object Menu : Op
    data object NewFolder : Op
    data class Rename(val entry: FileEntry) : Op
    data class Move(val entry: FileEntry) : Op
    data class Delete(val entry: FileEntry) : Op
    data class Edit(val entry: FileEntry) : Op
}

/**
 * 容器文件管理：浏览 /root，支持删除、移动、重命名、编辑文件。
 * 所有操作都经 GuestShell 在 proot 容器内执行，路径统一转义。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileManagerScreen(engine: BaseEngine) {
    val settings by engine.settings.settings.collectAsStateWithLifecycle()
    val accents = LocalPocketAccents.current
    val scope = rememberCoroutineScope()

    var currentDir by remember { mutableStateOf("/root") }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var toast by remember { mutableStateOf<String?>(null) }
    var op by remember { mutableStateOf<Op?>(null) }
    var menuEntry by remember { mutableStateOf<FileEntry?>(null) }
    var inputText by remember { mutableStateOf("") }
    var editorText by remember { mutableStateOf("") }

    suspend fun refresh(dir: String) {
        loading = true
        error = null
        val result = runCatching {
            val cmd = "ls -la --time-style=long-iso ${shq(dir)} 2>&1"
            val out = engine.shell.runChecked(cmd, settings, timeoutMs = 30_000)
            if (out.exitCode != 0) {
                error = out.text.take(300)
                emptyList()
            } else {
                out.lines.mapNotNull { parseLsLine(it) }
                    .filter { it.name != "." && it.name != ".." }
                    .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
            }
        }
        result.onFailure { error = it.message ?: t("读取失败", "Read failed") }
        result.getOrNull()?.let { entries = it }
        loading = false
    }

    LaunchedEffect(currentDir) { refresh(currentDir) }

    LaunchedEffect(toast) {
        if (toast != null) { delay(2200); toast = null }
    }

    fun fullPath(name: String): String = if (currentDir == "/") "/$name" else "$currentDir/$name"

    fun runAction(cmd: String, successMsg: String) {
        scope.launch {
            val result = runCatching { engine.shell.runChecked(cmd, settings, timeoutMs = 60_000) }
            val out = result.getOrNull()
            toast = if (out?.exitCode == 0) successMsg
                    else out?.text?.take(200) ?: result.exceptionOrNull()?.message ?: t("操作失败", "Failed")
            refresh(currentDir)
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                PocketCard(contentPadding = 14.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { if (currentDir != "/") currentDir = currentDir.substringBeforeLast('/').ifEmpty { "/" } },
                            enabled = currentDir != "/",
                        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, t("返回上级", "Parent")) }
                        Spacer(Modifier.width(4.dp))
                        Text(
                            currentDir, style = MaterialTheme.typography.titleSmall,
                            color = accents.cyan, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { inputText = ""; op = Op.NewFolder }) {
                            Icon(BaseIcons.NewFolder, t("新建文件夹", "New folder"))
                        }
                    }
                }
            }

            if (loading) {
                item { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
            }

            if (error != null) {
                item {
                    PocketCard(contentPadding = 16.dp) {
                        Text(error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { scope.launch { refresh(currentDir) } }) { Text(t("重试", "Retry")) }
                    }
                }
            }

            items(entries, key = { it.name }) { entry ->
                PocketCard(
                    modifier = Modifier.combinedClickable(
                        onClick = { if (entry.isDir) currentDir = fullPath(entry.name) else { menuEntry = entry; inputText = ""; op = Op.Menu } },
                        onLongClick = { menuEntry = entry; inputText = ""; op = Op.Menu },
                    ),
                    contentPadding = 12.dp,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (entry.isDir) BaseIcons.Folder else BaseIcons.File,
                            contentDescription = null,
                            tint = if (entry.isDir) accents.amber else accents.cyan,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(entry.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${if (entry.isDir) t("文件夹", "Folder") else entry.size} · ${entry.time}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
        }

        if (toast != null) {
            Box(Modifier.align(Alignment.BottomCenter).padding(16.dp)) {
                PocketCard(contentPadding = 12.dp) { Text(toast ?: "", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }

    when (val current = op) {
        Op.Menu -> {
            val entry = menuEntry
            if (entry != null) {
                AlertDialog(
                    onDismissRequest = { op = null },
                    title = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    text = {
                        Column {
                            TextButton(onClick = {
                                scope.launch {
                                    // 传 POCKET_WELCOMED=1 抑制登录 shell 的欢迎 banner，
                                    // 否则 banner 会混进 cat 输出、编辑保存后被写进文件内容。
                                    val out = runCatching {
                                        engine.shell.runChecked(
                                            "cat ${shq(fullPath(entry.name))}",
                                            settings,
                                            extraEnv = mapOf("POCKET_WELCOMED" to "1"),
                                            timeoutMs = 30_000,
                                        )
                                    }.getOrNull()
                                    editorText = out?.lines?.joinToString("\n") ?: ""
                                    op = Op.Edit(entry)
                                }
                            }) { Icon(BaseIcons.Edit, null); Spacer(Modifier.width(8.dp)); Text(t("编辑", "Edit")) }
                            TextButton(onClick = { inputText = entry.name; op = Op.Rename(entry) }) {
                                Icon(BaseIcons.Edit, null); Spacer(Modifier.width(8.dp)); Text(t("重命名", "Rename"))
                            }
                            TextButton(onClick = { inputText = ""; op = Op.Move(entry) }) {
                                Icon(BaseIcons.Move, null); Spacer(Modifier.width(8.dp)); Text(t("移动", "Move"))
                            }
                            TextButton(onClick = { op = Op.Delete(entry) }) {
                                Icon(BaseIcons.Delete, null); Spacer(Modifier.width(8.dp)); Text(t("删除", "Delete"), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    },
                    confirmButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
                )
            }
        }
        Op.NewFolder -> {
            AlertDialog(
                onDismissRequest = { op = null },
                title = { Text(t("新建文件夹", "New folder")) },
                text = { OutlinedTextField(value = inputText, onValueChange = { inputText = it }, singleLine = true, label = { Text(t("名称", "Name")) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)) },
                confirmButton = {
                    TextButton(onClick = {
                        op = null
                        val name = inputText.trim()
                        if (name.isNotEmpty() && !name.contains('/')) runAction("mkdir -p ${shq(fullPath(name))}", t("已创建", "Created"))
                        else toast = t("名称无效（不能含 / 或为空）", "Invalid name (no / and not empty)")
                    }) { Text(t("确定", "OK")) }
                },
                dismissButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
            )
        }
        is Op.Rename -> {
            val entry = current.entry
            AlertDialog(
                onDismissRequest = { op = null },
                title = { Text(t("重命名", "Rename")) },
                text = { OutlinedTextField(value = inputText, onValueChange = { inputText = it }, singleLine = true, label = { Text(t("新名称", "New name")) }) },
                confirmButton = {
                    TextButton(onClick = {
                        op = null
                        val name = inputText.trim()
                        if (name.isNotEmpty() && !name.contains('/')) runAction("mv ${shq(fullPath(entry.name))} ${shq(fullPath(name))}", t("已重命名", "Renamed"))
                        else toast = t("名称无效", "Invalid name")
                    }) { Text(t("确定", "OK")) }
                },
                dismissButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
            )
        }
        is Op.Move -> {
            val entry = current.entry
            AlertDialog(
                onDismissRequest = { op = null },
                title = { Text(t("移动到", "Move to")) },
                text = {
                    Column {
                        Text(t("输入目标目录的绝对路径：", "Destination directory (absolute path):"), style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(value = inputText, onValueChange = { inputText = it }, singleLine = true, label = { Text(t("目标目录", "Destination")) }, placeholder = { Text("/root/workspace") })
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        op = null
                        val dest = inputText.trim().trimEnd('/')
                        if (dest.startsWith("/")) runAction("mkdir -p ${shq(dest)} && mv ${shq(fullPath(entry.name))} ${shq(dest)}/", t("已移动", "Moved"))
                        else toast = t("目标目录无效", "Invalid destination")
                    }) { Text(t("移动", "Move")) }
                },
                dismissButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
            )
        }
        is Op.Delete -> {
            val entry = current.entry
            AlertDialog(
                onDismissRequest = { op = null },
                title = { Text(t("确认删除", "Confirm delete")) },
                text = { Text(t("确定删除「${entry.name}」吗？此操作不可撤销。", "Delete \"${entry.name}\"? This cannot be undone.")) },
                confirmButton = {
                    TextButton(onClick = { op = null; runAction("rm -rf -- ${shq(fullPath(entry.name))}", t("已删除", "Deleted")) }) {
                        Text(t("删除", "Delete"), color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
            )
        }
        is Op.Edit -> {
            val entry = current.entry
            AlertDialog(
                onDismissRequest = { op = null },
                // 撑满宽度（默认宽度太窄），并放大内容区到接近整屏，方便编辑长文件。
                properties = DialogProperties(usePlatformDefaultWidth = false),
                modifier = Modifier.fillMaxWidth(0.94f),
                title = { Text(t("编辑：", "Edit: ") + entry.name) },
                text = {
                    OutlinedTextField(
                        value = editorText,
                        onValueChange = { editorText = it },
                        modifier = Modifier.fillMaxWidth().height(520.dp),
                        label = { Text(t("文件内容", "File content")) },
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        op = null
                        val cmd = "cat > ${shq(fullPath(entry.name))} <<'DSH_FILE_EOF'\n$editorText\nDSH_FILE_EOF"
                        runAction(cmd, t("已保存", "Saved"))
                    }) { Text(t("保存", "Save")) }
                },
                dismissButton = { TextButton(onClick = { op = null }) { Text(t("取消", "Cancel")) } },
            )
        }
        null -> {}
    }
}

/** 解析 `ls -la` 的一行。 */
private fun parseLsLine(line: String): FileEntry? {
    if (line.isBlank()) return null
    val parts = line.split(Regex("\\s+"), limit = 8)
    if (parts.size < 8) return null
    val isDir = parts[0].startsWith('d')
    return FileEntry(parts[7], isDir, parts[4], "${parts[5]} ${parts[6]}")
}
