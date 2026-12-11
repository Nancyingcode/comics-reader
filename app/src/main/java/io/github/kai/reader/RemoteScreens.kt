package io.github.kai.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import java.util.Locale

@Composable
internal fun RemoteSourceDialog(
    webDav: Boolean,
    onDismiss: () -> Unit,
    onConnect: (String, String, String, String) -> Unit,
    onLink: (String) -> Unit,
) {
    // 签名链接、口令可能含凭据，不写入 Activity 的状态备份。
    var url by remember { mutableStateOf("") }
    var rootPath by rememberSaveable { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (webDav) "连接 WebDAV" else "HTTPS 压缩包直链") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(url, { url = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (webDav) "服务地址" else "压缩包链接") },
                    placeholder = { if (webDav) Text("https://") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                if (webDav) {
                    if (url.trimStart().startsWith("http:", ignoreCase = true)) {
                        Text("HTTP 明文传输，漫画和登录信息可能被窃取或篡改。建议使用 HTTPS。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    } else {
                        Text("建议使用 HTTPS 加密连接。", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedTextField(rootPath, { rootPath = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text("根目录（可选）") })
                    OutlinedTextField(username, { username = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text("用户名（可选）") })
                    OutlinedTextField(password, { password = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        label = { Text("密码（可选）") }, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                }
            }
        }, confirmButton = {
            Button(enabled = url.isNotBlank(), onClick = {
                if (webDav) onConnect(url.trim(), rootPath.trim(), username, password) else onLink(url.trim())
            }) { Text(if (webDav) "连接" else "导入") }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun SavedWebDavConnectionsDialog(
    connections: List<SavedWebDavConnection>?,
    onDismiss: () -> Unit,
    onManualConnect: () -> Unit,
    onReconnect: (RemoteLocation) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("连接 WebDAV") },
        text = {
            if (connections == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                SavedWebDavConnections(connections, onReconnect)
            }
        },
        confirmButton = { TextButton(onClick = onManualConnect) { Text("手动连接") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SavedWebDavConnections(
    connections: List<SavedWebDavConnection>,
    onReconnect: (RemoteLocation) -> Unit,
) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
        item { Text("已保存的连接", style = MaterialTheme.typography.titleSmall) }
        items(connections, key = { it.location.id }) { connection ->
            val location = connection.location
            Row(
                Modifier.fillMaxWidth().clickable { onReconnect(location) }
                    .heightIn(min = 48.dp).padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    val url = location.url
                    val address = url.toString().removeSuffix(url.encodedPath) + location.displayPath
                    Text(address, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                    if (connection.username.isNotEmpty()) {
                        Text(connection.username, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (url.scheme == "http") {
                        Text("HTTP 明文传输，漫画和登录信息可能被窃取或篡改。建议使用 HTTPS。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                Text("重连", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
internal fun WebDavScreen(
    browser: WebDavBrowser,
    covers: ImageLoader,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onBrowse: (RemoteDavEntry) -> Unit,
    onImport: (RemoteDavEntry?) -> Unit,
    onRetry: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 840.dp).fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = if (browser.canGoBack) onBack else onClose, enabled = !browser.loading || !browser.canGoBack) {
                    Icon(painterResource(R.drawable.ic_library_back), if (browser.canGoBack) "上一级" else "返回")
                }
                Text("WebDAV 书库", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                if (browser.canGoBack) TextButton(onClick = onClose) { Text("关闭") }
            }
            if (browser.server != null) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(10.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(painterResource(R.drawable.ic_dav_server), null, tint = MaterialTheme.colorScheme.primary)
                        Text(browser.server, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!browser.loading && browser.error == null) {
                            Box(Modifier.size(8.dp).background(Color(0xFF277448), CircleShape))
                            Text("已连接", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            val crumb = browser.path.trim('/').takeIf(String::isNotEmpty)?.replace("/", "  ›  ")
            Text(crumb?.let { "根目录  ›  $it" } ?: "根目录",
                Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            when {
                browser.loading -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (browser.server == null) Text("正在连接…", style = MaterialTheme.typography.bodyMedium)
                }
                browser.error != null -> {
                    Text(browser.error, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onRetry) { Text("重试") }
                }
                else -> WebDavContents(browser, covers, onBrowse, onImport, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WebDavContents(
    browser: WebDavBrowser,
    covers: ImageLoader,
    onBrowse: (RemoteDavEntry) -> Unit,
    onImport: (RemoteDavEntry?) -> Unit,
    modifier: Modifier,
) {
    val entries = browser.entries
    val foldersAndArchives = remember(entries) { entries.filter { it.isDirectory || it.isArchive }.sortedBy { !it.isDirectory } }
    val imageCount = remember(entries) { entries.count { it.isImage && !isCoverImage(it.location.displayName) } }
    Column(modifier) {
        LazyColumn(Modifier.weight(1f)) {
            if (imageCount > 0) {
                item {
                    val cover = remember(entries) { entries.davCover() }
                    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (cover != null) {
                            CoverThumbnail(cover, 0, covers, Modifier.size(66.dp, 92.dp), "当前目录封面",
                                ContentScale.Crop, R.drawable.ic_dav_folder)
                        }
                        Column {
                            Text("当前目录", style = MaterialTheme.typography.titleMedium)
                            Text("$imageCount 张漫画页", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
            items(foldersAndArchives, key = { it.location.id }) { entry ->
                WebDavEntryRow(entry, covers, onBrowse, onImport)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (imageCount == 0 && foldersAndArchives.isEmpty()) {
                item { Text("此目录没有可导入的漫画", Modifier.padding(vertical = 16.dp)) }
            }
        }
        Button(onClick = { onImport(null) }, enabled = imageCount > 0 || foldersAndArchives.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Text("将此目录加入书库")
        }
    }
}

@Composable
private fun WebDavEntryRow(
    entry: RemoteDavEntry,
    covers: ImageLoader,
    onBrowse: (RemoteDavEntry) -> Unit,
    onImport: (RemoteDavEntry) -> Unit,
) {
    val face = if (entry.isDirectory) Modifier.size(46.dp, 56.dp) else Modifier.size(66.dp, 92.dp)
    val openFolder = if (entry.isDirectory) Modifier.clickable(onClickLabel = "进入目录") { onBrowse(entry) } else Modifier
    Row(Modifier.fillMaxWidth().then(openFolder).padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        WebDavEntryCover(entry, covers, face)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(entry.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!entry.isDirectory) {
                val format = entry.location.displayName.substringAfterLast('.').uppercase(Locale.ROOT)
                Text("$format 压缩包", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (entry.isDirectory) {
            Icon(painterResource(R.drawable.ic_dav_next), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            OutlinedButton(onClick = { onImport(entry) }) { Text("导入") }
        }
    }
}

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576 -> String.format(Locale.ROOT, "%.2f MiB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
internal fun OperationScreen(operation: LibraryOperation?, onCancel: (() -> Unit)?) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val progress = operation?.progress
            Text(operation?.label ?: "正在读取漫画…", style = MaterialTheme.typography.titleMedium)
            if (progress == null) CircularProgressIndicator() else {
                val bytes = progress.downloadedBytes
                val total = progress.totalBytes
                if (total != null && total > 0L) {
                    val fraction = (bytes.toDouble() / total).coerceIn(0.0, 1.0)
                    LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
                    val percent = "${(fraction * 100).toInt()}%"
                    Text(if (progress.isByteProgress) "$percent · ${formatBytes(bytes)} / ${formatBytes(total)}" else percent)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("已下载 ${formatBytes(bytes)}")
                }
            }
            if (onCancel != null) TextButton(onClick = onCancel) { Text("取消") }
        }
    }
}
