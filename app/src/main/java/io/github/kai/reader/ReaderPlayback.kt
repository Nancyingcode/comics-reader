package io.github.kai.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal enum class ReaderPlaybackSpeed(val label: String, val intervalMs: Long) {
    Half("0.5×", 24_000L),
    Normal("1×", 12_000L),
    Fast("1.5×", 8_000L),
    Double("2×", 6_000L),
    Quadruple("4×", 3_000L),
}

internal enum class PlaybackContent { Loading, Ready, Failed }

private val PlaybackAccent = Color(0xFF2A6887)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderPlaybackSheet(
    speed: ReaderPlaybackSpeed,
    resuming: Boolean,
    onPlay: (ReaderPlaybackSpeed) -> Unit,
    onDismiss: () -> Unit,
) {
    var selected by remember { mutableStateOf(speed) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("自动播放", style = MaterialTheme.typography.titleLarge)
            Text("播放倍速")
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in ReaderPlaybackSpeed.entries) {
                    val checked = option == selected
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (checked) PlaybackAccent else MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = if (checked) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).selectable(checked, role = Role.RadioButton) { selected = option },
                    ) {
                        Text(
                            option.label,
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp).wrapContentSize(),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
            Button(
                onClick = { onPlay(selected) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = PlaybackAccent),
            ) { Text(if (resuming) "继续播放" else "开始播放") }
        }
    }
}

@Composable
internal fun ReaderPlaybackControls(
    speed: ReaderPlaybackSpeed,
    loading: Boolean,
    onPause: () -> Unit,
    onSpeed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = Color(0xE6323539),
        contentColor = Color.White,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (loading) Text("等待图片加载", modifier = Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.labelMedium)
            IconButton(onClick = onPause) {
                Icon(painterResource(R.drawable.ic_reader_pause), contentDescription = "暂停自动播放")
            }
            VerticalDivider(Modifier.height(20.dp), color = Color.White.copy(alpha = 0.38f))
            TextButton(
                onClick = onSpeed,
                colors = ButtonDefaults.textButtonColors(contentColor = Color.White),
                modifier = Modifier.semantics { contentDescription = "播放倍速 ${speed.label}" },
            ) { Text("${speed.label}  ⌃") }
        }
    }
}
