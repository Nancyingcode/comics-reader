package io.github.kai.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun BookActionsDialog(
    book: BookSummary,
    editing: Boolean,
    onDismiss: () -> Unit,
    onFavorite: () -> Unit,
    onOrganize: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(book.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                DropdownMenuItem(enabled = !editing, text = {
                    Text(if (book.isFavorite) "取消收藏" else "收藏")
                }, onClick = onFavorite)
                DropdownMenuItem(enabled = !editing, text = { Text("加入书架") }, onClick = onOrganize)
                DropdownMenuItem(text = {
                    Text("删除图书", color = MaterialTheme.colorScheme.error)
                }, onClick = onDelete)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun BookShelvesDialog(
    book: BookSummary,
    shelves: List<Bookshelf>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (List<Long>, String?) -> Unit,
) {
    val initialSelection = remember(book.id) { shelves.filter { book.id in it.bookIds }.map(Bookshelf::id) }
    var selected by rememberSaveable(book.id) { mutableStateOf(initialSelection) }
    var newShelfName by rememberSaveable(book.id) { mutableStateOf("") }
    val name = newShelfName.trim().takeIf { it.isNotEmpty() }
    val changed = selected.toSet() != initialSelection.toSet() || name != null
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("加入书架") },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 264.dp)) {
                items(shelves, key = { it.id }) { shelf ->
                    val checked = shelf.id in selected
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = checked,
                            enabled = !saving,
                            role = Role.Checkbox,
                            onValueChange = { include ->
                                selected = if (include) selected + shelf.id else selected - shelf.id
                            },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, onCheckedChange = null, enabled = !saving, modifier = Modifier.padding(end = 12.dp))
                        Text(shelf.name, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                item {
                    OutlinedTextField(
                        value = newShelfName,
                        onValueChange = { newShelfName = it },
                        label = { Text(if (shelves.isEmpty()) "新书架名称" else "新建书架（选填）") },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selected, name) }, enabled = changed && !saving) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
    )
}

@Composable
internal fun BookshelfNameDialog(
    shelf: Bookshelf? = null,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var input by rememberSaveable(shelf?.id) { mutableStateOf(shelf?.name.orEmpty()) }
    val name = input.trim()
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(if (shelf == null) "新建书架" else "重命名书架") },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                singleLine = true,
                label = { Text("书架名称") },
                modifier = Modifier.fillMaxWidth(),
                enabled = !saving,
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name) },
                enabled = !saving && name.isNotEmpty() && name != shelf?.name,
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
    )
}
