package io.github.kai.reader

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import coil3.ImageLoader
import kotlin.math.roundToInt

private val PanelColor = Color(0xFFF4F7FB)
private val PanelContentColor = Color(0xFF19242C)
private val ActiveTrackColor = Color(0xFF2A6887)
private val InactiveTrackColor = Color(0xFFDCEAF4)
private val ProgressThumbWidth = 10.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChapterProgressPanel(
    layout: ReaderLayout,
    current: ReaderLocation,
    chapterId: String,
    indexedAt: Long,
    thumbnails: ImageLoader,
    decodedPage: (String) -> ImageBitmap?,
    colorFilter: ColorFilter?,
    onSeek: (Double) -> Unit,
    onDragging: (Boolean) -> Unit,
    onAppearance: () -> Unit,
    onSaveProgress: () -> Unit,
    onChapterList: () -> Unit,
    playbackSpeed: ReaderPlaybackSpeed,
    canStartPlayback: Boolean,
    onPlayback: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val canSeek = layout.scrollablePx > 0
    val seekEnabled = enabled && canSeek
    var dragProgress by remember(seekEnabled) { mutableStateOf<Float?>(null) }
    var dragging by remember(seekEnabled) { mutableStateOf(false) }
    val updateDragging by rememberUpdatedState(onDragging)
    val currentProgress by rememberUpdatedState(current.progress.toFloat())
    val interactions = remember(seekEnabled) {
        SliderInteractions { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    dragging = true
                    dragProgress = currentProgress
                    updateDragging(true)
                }
                is DragInteraction.Cancel -> {
                    dragProgress = null
                    dragging = false
                    updateDragging(false)
                }
                else -> Unit
            }
        }
    }
    DisposableEffect(seekEnabled) {
        onDispose { updateDragging(false) }
    }
    val progress = dragProgress ?: current.progress.toFloat()
    val preview = dragProgress?.let { layout.atProgress(it.toDouble()) } ?: current
    val label = if (layout.pageCount == 1 && canSeek) {
        "本章 ${(progress * 100).roundToInt()}%"
    } else {
        val page = if (preview.progress == 1.0) layout.pageCount else preview.pageNumber
        "第 $page / ${layout.pageCount} 页"
    }

    Surface(
        modifier = modifier,
        color = PanelColor,
        contentColor = PanelContentColor,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row(
                Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
                    .clickable(enabled = enabled && canStartPlayback, role = Role.Button, onClick = onPlayback)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val content = if (canStartPlayback) PanelContentColor else PanelContentColor.copy(alpha = 0.38f)
                val icon = if (canStartPlayback) ActiveTrackColor else content
                Icon(painterResource(R.drawable.ic_reader_play), contentDescription = null, tint = icon)
                Text("自动播放", color = content, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.weight(1f))
                Text("${playbackSpeed.label}  ›", color = content, style = MaterialTheme.typography.labelLarge)
            }
            HorizontalDivider(color = InactiveTrackColor)
            Box(Modifier.fillMaxWidth()) {
                Slider(
                    value = progress,
                    onValueChange = { dragProgress = it },
                    onValueChangeFinished = {
                        if (seekEnabled) dragProgress?.let { onSeek(it.toDouble()) }
                        dragProgress = null
                        dragging = false
                        updateDragging(false)
                    },
                    enabled = seekEnabled,
                    interactionSource = interactions,
                    thumb = { ProgressThumb(canSeek) },
                    track = { DottedProgressTrack(it.value) },
                    modifier = Modifier.fillMaxWidth().semantics {
                        contentDescription = "章节进度"
                        stateDescription = label
                    },
                )
                if (seekEnabled && dragging) {
                    val target = layout.progressPreview(preview)
                    ProgressPreviewPopup(
                        target, progress, label, chapterId, indexedAt, thumbnails, colorFilter, decodedPage(target.page.id),
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                ProgressAction(R.drawable.ic_reader_chapter_start, "跳到章首", seekEnabled) { onSeek(0.0) }
                ProgressAction(R.drawable.ic_reader_quality, "画质", enabled, onAppearance)
                ProgressAction(R.drawable.ic_reader_save_progress, "保存阅读进度", enabled, onSaveProgress)
                ProgressAction(R.drawable.ic_reader_chapter_list, "目录", enabled, onChapterList)
                ProgressAction(R.drawable.ic_reader_chapter_end, "跳到章尾", seekEnabled) { onSeek(1.0) }
            }
        }
    }
}

// Slider runs its finished callback after both a drag stop and a drag cancellation.
private class SliderInteractions(
    private val source: MutableInteractionSource = MutableInteractionSource(),
    private val onInteraction: (Interaction) -> Unit,
) : MutableInteractionSource by source {
    override suspend fun emit(interaction: Interaction) {
        onInteraction(interaction)
        source.emit(interaction)
    }

    override fun tryEmit(interaction: Interaction): Boolean {
        onInteraction(interaction)
        return source.tryEmit(interaction)
    }
}

@Composable
private fun ProgressPreviewPopup(
    target: ReaderProgressPreview,
    progress: Float,
    label: String,
    chapterId: String,
    indexedAt: Long,
    thumbnails: ImageLoader,
    colorFilter: ColorFilter?,
    alreadyDecoded: ImageBitmap?,
) {
    val density = LocalDensity.current
    val position = remember(density, progress) {
        with(density) { ProgressPreviewPosition(progress, (ProgressThumbWidth / 2).roundToPx(), 12.dp.roundToPx()) }
    }
    val readyBitmap = alreadyDecoded ?: remember(target, chapterId, indexedAt, thumbnails) {
        if (target.region == null) thumbnails.cachedPageThumbnail(target.page, chapterId, indexedAt) else null
    }
    // Start only the current target while the popup window is being attached and measured.
    val painter = if (readyBitmap == null) with(density) {
        rememberSeekPreviewPainter(target, chapterId, indexedAt, thumbnails, 116.dp.roundToPx(), 146.dp.roundToPx())
    } else null
    Popup(
        popupPositionProvider = position,
        properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier = Modifier.width(126.dp),
            color = PanelColor,
            contentColor = PanelContentColor,
            shape = RoundedCornerShape(10.dp),
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.padding(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val frame = Modifier.fillMaxWidth().height(146.dp)
                if (readyBitmap == null) {
                    Image(
                        painter = checkNotNull(painter),
                        contentDescription = null,
                        modifier = frame.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                        colorFilter = colorFilter,
                    )
                } else {
                    Canvas(frame) {
                        val rows = target.region?.rows(readyBitmap.height) ?: (0 until readyBitmap.height)
                        val rowCount = rows.last - rows.first + 1
                        val scale = minOf(size.width / readyBitmap.width, size.height / rowCount)
                        val width = (readyBitmap.width * scale).roundToInt().coerceAtLeast(1)
                        val height = (rowCount * scale).roundToInt().coerceAtLeast(1)
                        drawImage(
                            readyBitmap,
                            srcOffset = IntOffset(0, rows.first),
                            srcSize = IntSize(readyBitmap.width, rowCount),
                            dstOffset = IntOffset((size.width.toInt() - width) / 2, (size.height.toInt() - height) / 2),
                            dstSize = IntSize(width, height),
                            colorFilter = colorFilter,
                        )
                    }
                }
                Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

private class ProgressPreviewPosition(
    private val progress: Float,
    private val thumbInset: Int,
    private val gap: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val fraction = if (layoutDirection == LayoutDirection.Rtl) 1f - progress else progress
        val trackWidth = (anchorBounds.width - thumbInset * 2).coerceAtLeast(0)
        val thumbX = anchorBounds.left + thumbInset + (trackWidth * fraction).roundToInt()
        val x = (thumbX - popupContentSize.width / 2).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val y = (anchorBounds.top - popupContentSize.height - gap).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

@Composable
private fun ProgressThumb(enabled: Boolean) {
    Canvas(Modifier.width(ProgressThumbWidth).height(44.dp)) {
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
private fun ProgressAction(@DrawableRes icon: Int, label: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), contentDescription = label)
    }
}
