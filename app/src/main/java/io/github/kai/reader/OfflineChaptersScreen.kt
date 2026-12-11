package io.github.kai.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import kotlinx.coroutines.CancellationException

@Composable
internal fun OfflineChaptersScreen(
    book: BookSummary,
    covers: ImageLoader,
    reader: ReaderViewModel,
    selectedIds: List<String>,
    onSelectionChange: (List<String>) -> Unit,
    onBack: () -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    var toRemove by remember { mutableStateOf<OfflineChapter?>(null) }
    val result by produceState<Result<List<OfflineChapter>>?>(null, book, retry, reader.offlineRevision) {
        value = try {
            Result.success(reader.offlineChapters(book))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    val chapters = result?.getOrNull()
    val saved = chapters.orEmpty().mapNotNull(OfflineChapter::savedBytes)
    val selection = chapters.orEmpty().filter { it.savedBytes == null && it.chapter.id in selectedIds }
    val estimated = selection.mapNotNull(OfflineChapter::estimatedBytes)
    val saveLabel = if (estimated.isNotEmpty() && estimated.size == selection.size) {
        "保存所选章节 · 约 ${formatBytes(estimated.sum())}"
    } else "保存所选章节"

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_library_back), "返回") }
                Text("离线章节", style = MaterialTheme.typography.titleLarge)
            }
            if (chapters == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (result == null) CircularProgressIndicator()
                    else TextButton(onClick = { retry++ }) { Text("重试加载章节") }
                }
                return@Column
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        BookCover(book, covers, Modifier.size(68.dp, 94.dp))
                        Column {
                            Text(book.name, style = MaterialTheme.typography.headlineSmall)
                            Text("WebDAV", style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Surface(
                        Modifier.fillMaxWidth().padding(top = 16.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(painterResource(R.drawable.ic_dav_download), null)
                            Column(Modifier.weight(1f)) {
                                Text("离线占用", style = MaterialTheme.typography.labelLarge)
                                Text(formatBytes(saved.sum()), style = MaterialTheme.typography.headlineSmall)
                            }
                            Text("已保存 ${saved.size} 章")
                        }
                    }
                    Text("选择章节", Modifier.padding(top = 20.dp, bottom = 10.dp),
                        style = MaterialTheme.typography.titleMedium)
                    HorizontalDivider()
                }
                items(chapters, key = { it.chapter.id }) { entry ->
                    val id = entry.chapter.id
                    OfflineChapterRow(entry, id in selectedIds, onToggle = { checked ->
                        onSelectionChange(if (checked) selectedIds + id else selectedIds - id)
                    }, onRead = { reader.readOffline(id) }, onRemove = { toRemove = entry })
                    HorizontalDivider()
                }
            }
            Button(
                onClick = { reader.saveOffline(selection.map { it.chapter.id }) },
                enabled = selection.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 48.dp),
            ) { Text(saveLabel) }
        }
    }
    toRemove?.let { entry ->
        AlertDialog(
            onDismissRequest = { toRemove = null },
            title = { Text("删除离线章节") },
            text = { Text("删除「${entry.chapter.name}」将释放 ${formatBytes(checkNotNull(entry.savedBytes))}。阅读进度会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    toRemove = null
                    onSelectionChange(selectedIds - entry.chapter.id)
                    reader.removeOffline(entry.chapter.id)
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { toRemove = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun OfflineChapterRow(
    entry: OfflineChapter,
    selected: Boolean,
    onToggle: (Boolean) -> Unit,
    onRead: () -> Unit,
    onRemove: () -> Unit,
) {
    val saved = entry.savedBytes
    val modifier = if (saved == null) Modifier.toggleable(selected, role = Role.Checkbox, onValueChange = onToggle)
        else Modifier
    Row(Modifier.fillMaxWidth().then(modifier).heightIn(min = 64.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(entry.chapter.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val label = when {
                saved != null -> "已保存 · ${formatBytes(saved)}"
                entry.estimatedBytes != null -> "约 ${formatBytes(entry.estimatedBytes)}"
                else -> "大小待确认"
            }
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (saved == null) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Checkbox(checked = selected, onCheckedChange = null)
            }
        } else {
            TextButton(onClick = onRead) { Text("离线阅读") }
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_library_more), "离线章节操作")
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("删除离线", color = MaterialTheme.colorScheme.error) }, onClick = {
                        menu = false
                        onRemove()
                    })
                }
            }
        }
    }
}
