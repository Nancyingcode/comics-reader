package io.github.kai.reader

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val PanelColor = Color(0xFFF4F7FB)
private val PanelContentColor = Color(0xFF19242C)
private val ActiveTrackColor = Color(0xFF2A6887)
private val InactiveTrackColor = Color(0xFFDCEAF4)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChapterProgressPanel(
    layout: ReaderLayout,
    current: ReaderLocation,
    onSeek: (Double) -> Unit,
    onAppearance: () -> Unit,
    onSaveProgress: () -> Unit,
    onChapterList: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragProgress by remember { mutableStateOf<Float?>(null) }
    val progress = dragProgress ?: current.progress.toFloat()
    val preview = dragProgress?.let { layout.atProgress(it.toDouble()) } ?: current
    val canSeek = layout.scrollablePx > 0
    val label = if (layout.pageCount == 1 && canSeek) {
        "本章 ${(progress * 100).roundToInt()}%"
    } else {
        val page = if (preview.progress == 1.0) layout.pageCount else preview.pageNumber
        "第 $page / ${layout.pageCount} 页"
    }

    Box(modifier) {
        Surface(
            color = PanelColor,
            contentColor = PanelContentColor,
            shape = RoundedCornerShape(16.dp),
            shadowElevation = 3.dp,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Slider(
                    value = progress,
                    onValueChange = { dragProgress = it },
                    onValueChangeFinished = {
                        dragProgress?.let { onSeek(it.toDouble()) }
                        dragProgress = null
                    },
                    enabled = canSeek,
                    thumb = { ProgressThumb(canSeek) },
                    track = { DottedProgressTrack(it.value) },
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = "章节进度"
                        stateDescription = label
                    },
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    ProgressAction(R.drawable.ic_reader_chapter_start, "跳到章首", enabled = canSeek) { onSeek(0.0) }
                    ProgressAction(R.drawable.ic_reader_quality, "画质", onClick = onAppearance)
                    ProgressAction(R.drawable.ic_reader_save_progress, "保存阅读进度", onClick = onSaveProgress)
                    ProgressAction(R.drawable.ic_reader_chapter_list, "目录", onClick = onChapterList)
                    ProgressAction(R.drawable.ic_reader_chapter_end, "跳到章尾", enabled = canSeek) { onSeek(1.0) }
                }
            }
        }
        if (dragProgress != null) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).offset(y = (-32).dp),
                color = PanelColor,
                contentColor = PanelContentColor,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(label, Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun ProgressThumb(enabled: Boolean) {
    Canvas(Modifier.width(10.dp).height(44.dp)) {
        drawRoundRect(PanelColor, cornerRadius = CornerRadius(5.dp.toPx()))
        val barWidth = 4.dp.toPx()
        drawRoundRect(
            color = if (enabled) ActiveTrackColor else PanelContentColor.copy(alpha = 0.38f),
            topLeft = Offset((size.width - barWidth) / 2, 0f),
            size = Size(barWidth, size.height),
            cornerRadius = CornerRadius(barWidth / 2),
        )
    }
}

@Composable
private fun DottedProgressTrack(progress: Float) {
    Canvas(Modifier.fillMaxWidth().height(16.dp)) {
        val filledWidth = size.width * progress
        val corners = CornerRadius(size.height / 2)
        val dotInset = 7.dp.toPx().coerceAtMost(size.width / 2)
        val dotSpan = size.width - 2 * dotInset
        val dotIntervals = (dotSpan / 7.dp.toPx()).roundToInt().coerceAtLeast(1)
        val dotRadius = 1.7.dp.toPx()
        val direction = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
        scale(scaleX = direction, scaleY = 1f) {
            drawRoundRect(InactiveTrackColor, cornerRadius = corners)
            clipRect(right = filledWidth) { drawRoundRect(ActiveTrackColor, cornerRadius = corners) }
            for (index in 0..dotIntervals) {
                val x = dotInset + dotSpan * index / dotIntervals
                drawCircle(
                    color = if (x < filledWidth) PanelColor else PanelContentColor,
                    radius = dotRadius,
                    center = Offset(x, center.y),
                )
            }
        }
    }
}

@Composable
private fun ProgressAction(@DrawableRes icon: Int, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), contentDescription = label)
    }
}
