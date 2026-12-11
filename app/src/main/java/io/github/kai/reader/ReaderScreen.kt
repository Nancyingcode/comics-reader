package io.github.kai.reader

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import android.view.Window
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

private const val PAGE_PREVIEW_WIDTH_PX = 96
private const val RECENT_STRIP_BYTES = 16 * 1024 * 1024
private val ControlsTravel = 8.dp
private enum class PlaybackSheetMode { Start, Resume }

@Composable
internal fun ReaderScreen(
    chapter: LocalChapter,
    chapters: List<OpenedChapter>,
    readingMode: String?,
    window: Window,
    fitFullPageWhenImmersive: Boolean,
    readerInFront: Boolean,
    images: LocalImages,
    thumbnails: ImageLoader,
    indexedAt: Long,
    initialAnchor: ReadingAnchor?,
    onAnchor: (ReadingAnchor, IntRange?) -> Unit,
    onSaveAnchor: () -> Unit,
    onChapterList: () -> Unit,
    previousEdge: ReaderChapterEdge?,
    nextEdge: ReaderChapterEdge?,
    onLoadEdge: (chapterId: String, retry: Boolean) -> Unit,
    onReloadChapter: (String) -> Unit,
    onSaveOffline: (String) -> Unit,
    onClose: () -> Unit,
    appearance: ReaderAppearance,
    appearanceError: String?,
    onUpdateAppearance: ((ReaderAppearance) -> ReaderAppearance) -> Unit,
    playbackSpeed: ReaderPlaybackSpeed,
    onPlaybackSpeed: (ReaderPlaybackSpeed) -> Unit,
    superResolution: ReaderSuperResolution,
) {
    val firstPage = chapter.pages.firstOrNull() ?: return
    val position = remember {
        ReadingPosition(initialAnchor ?: ReadingAnchor(firstPage.id, 0.0))
    }
    val content = remember(chapters) { ReaderContent(chapters) }
    val reportAnchor by rememberUpdatedState(onAnchor)
    val persistAnchor = { reportAnchor(position.anchor(), position.viewport?.visibleChapters()) }
    val close = {
        persistAnchor()
        onClose()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    var controlsVisible by rememberSaveable { mutableStateOf(false) }
    var progressDragging by remember { mutableStateOf(false) }
    var playingSpeed by remember { mutableStateOf<ReaderPlaybackSpeed?>(null) }
    var lastSpeed by remember { mutableStateOf<ReaderPlaybackSpeed?>(null) }
    var playbackSheet by remember { mutableStateOf<PlaybackSheetMode?>(null) }
    val selectedSpeed = lastSpeed ?: playbackSpeed
    var headerHeightPx by remember { mutableIntStateOf(0) }
    val controlsReveal = remember { Animatable(if (controlsVisible) 1f else 0f) }
    var retainControlsSpace by remember { mutableStateOf(controlsVisible) }
    val showControlsSpace = controlsVisible || retainControlsSpace
    val fitFullPage = fitFullPageWhenImmersive && !showControlsSpace
    LaunchedEffect(controlsReveal, controlsVisible) {
        if (controlsVisible) {
            retainControlsSpace = true
            controlsReveal.animateTo(1f, tween(160, easing = LinearOutSlowInEasing))
        } else if (retainControlsSpace) {
            controlsReveal.animateTo(0f, tween(120, easing = FastOutLinearInEasing))
            // Releasing the space recreates the viewport. A new drag may have started during the fade.
            snapshotFlow { position.viewport?.isMoving == true }.first { !it }
            if (!controlsVisible) retainControlsSpace = false
        }
    }
    var editingAppearance by rememberSaveable { mutableStateOf(false) }
    var previewContrast by rememberSaveable { mutableStateOf<Float?>(null) }
    val shownAppearance = previewContrast?.let(appearance::adjustContrast) ?: appearance
    val filter = remember(shownAppearance) {
        if (shownAppearance.showContrast) contrastFilter(shownAppearance.contrast) else null
    }
    val context = LocalContext.current.applicationContext
    val superResolutionSupported = superResolution.isSupported
    val superResolutionReady by superResolution.ready.collectAsStateWithLifecycle(initialValue = false)
    val enhancing = shownAppearance.showSuperResolution
    val enhancement = remember(superResolution, enhancing, superResolutionReady) {
        ReaderEnhancement(context, superResolution)
    }
    // 逐帧滚动会在帧之间释放列表，后台推理仍须等用户暂停播放。
    val canEnhance = enhancing && superResolutionReady && !enhancement.failed && !editingAppearance &&
        playingSpeed == null && lifecycleState == Lifecycle.State.RESUMED
    val playbackReady = readerInFront && lifecycleState == Lifecycle.State.RESUMED && !showControlsSpace
    LaunchedEffect(readerInFront) {
        if (!readerInFront) {
            playingSpeed = null
            playbackSheet = null
        }
    }
    val previews = remember(images) { mutableStateMapOf<String, ImageBitmap>() }
    val measured = remember { mutableStateMapOf<String, ReaderPage>() }
    val failures = remember { mutableStateMapOf<String, PageReadFailure>() }
    LaunchedEffect(content) {
        measured.keys.retainAll(content.pageIds)
        failures.keys.retainAll(content.pageIds)
    }
    val scrollScope = rememberCoroutineScope()
    val readingScroll = remember {
        object : NestedScrollConnection {
            private var pendingHide: Job? = null

            fun cancelPendingHide() {
                pendingHide?.cancel()
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val isReadingScroll = source == NestedScrollSource.UserInput && available.y != 0f
                if (isReadingScroll) playingSpeed = null
                if (isReadingScroll && controlsVisible && pendingHide?.isActive != true) {
                    // 工具栏收起会改变视口，等滚动停稳后再调整布局。
                    pendingHide = scrollScope.launch {
                        snapshotFlow { position.viewport?.isMoving == true }.first { !it }
                        controlsVisible = false
                    }
                }
                return Offset.Zero
            }

        }
    }

    BackHandler(onBack = close)
    DisposableEffect(lifecycle, position) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                playingSpeed = null
                playbackSheet = null
                persistAnchor()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            persistAnchor()
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (showControlsSpace) {
            ReaderHeader(
                chapter.name, readingMode, close, enabled = controlsVisible,
                modifier = Modifier.onSizeChanged { headerHeightPx = it.height }
                    .readerControlsMotion(controlsReveal.asState(), -ControlsTravel, controlsVisible),
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            if (width > 0 && height > 0) {
                val resolvedPages = measured.toMap()
                // Changing the list state during a drag or fling would interrupt it when remote sizes arrive.
                val appliedSizes = position.viewport?.takeIf { current ->
                    val sameViewportSize = current.matchesViewport(width, height, fitFullPage)
                    val hasNewSizes = current.measuredPages != resolvedPages
                    sameViewportSize && hasNewSizes && (current.isMoving || progressDragging)
                }?.measuredPages ?: resolvedPages
                val pages = remember(content, appliedSizes, width, height) {
                    content.pages.map { it.source.withReaderDimensions(appliedSizes, width, height) }
                }
                val viewport = remember(content, pages, appliedSizes, width, height, fitFullPage) {
                    val previous = Snapshot.withoutReadObservation { position.viewport }
                    val sharedList = previous?.takeIf { it.matchesViewport(width, height, fitFullPage) &&
                        it.measuredPages == appliedSizes }?.listState
                    val layout = ReaderLayout(pages, width, height, fitFullPage)
                    val requestedAnchor = Snapshot.withoutReadObservation { previous?.readingAnchor() } ?: position.initialAnchor
                    val anchorChapter = content.byPage[requestedAnchor.pageId]?.chapter?.chapter
                    val restoresChapterEnd = requestedAnchor.fraction == 1.0 && anchorChapter?.pages?.last()?.id == requestedAnchor.pageId
                    val viewportAnchor = when {
                        restoresChapterEnd -> {
                            val chapterLayout = ReaderLayout(
                                anchorChapter.pages.map { it.withReaderDimensions(appliedSizes, width, height) },
                                width, height, fitFullPage,
                            )
                            chapterLayout.atProgress(1.0).anchor
                        }
                        fitFullPage && sharedList == null -> requestedAnchor.copy(fraction = 0.0)
                        else -> requestedAnchor
                    }
                    val start = layout.atAnchor(viewportAnchor)
                    val restoredAnchor = if (fitFullPage && !restoresChapterEnd && sharedList == null) start.anchor else requestedAnchor
                    // 章节插入、移除时保留 LazyListState，按条带 key 维持手势、惯性和画面位置。
                    val frames = if (sharedList != null) previous.frames else if (fitFullPageWhenImmersive) {
                        ReaderTransitionFrames(position.viewport?.captureFrame())
                    } else null
                    ReaderViewport(content, layout, fitFullPage, start, restoredAnchor, appliedSizes, frames, sharedList)
                }
                SideEffect { position.viewport = viewport }
                val currentViewport by rememberUpdatedState(viewport)
                val currentNextEdge by rememberUpdatedState(nextEdge)
                val speed = playingSpeed
                LaunchedEffect(viewport.listState, speed, playbackReady) {
                    if (speed == null || !playbackReady) return@LaunchedEffect
                    snapshotFlow { !viewport.isMoving }.first { it }
                    val isPlaying = {
                        playingSpeed == speed && !controlsVisible && lifecycle.currentState == Lifecycle.State.RESUMED
                    }
                    viewport.play(speed, isPlaying, { currentViewport }, { currentNextEdge })
                    if (isPlaying()) {
                        playingSpeed = null
                        controlsVisible = true
                    }
                }
                // 弹窗和工具栏需要方向键导航；只有正文独占输入时才接管摇杆。
                val controllerEnabled = readerInFront && !controlsVisible && !editingAppearance && playbackSheet == null &&
                    lifecycleState == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused
                if (controllerEnabled) {
                    ReaderControllerBinding(window, viewport.listState, height, onManualInput = { playingSpeed = null }) { direction, turnPage ->
                        viewport.step(direction, turnPage, scrollScope)
                    }
                }
                LaunchedEffect(viewport) {
                    snapshotFlow { viewport.readingAnchor() to viewport.visibleChapters() }.collect { (anchor, visible) ->
                        val isCurrentViewport = position.viewport === viewport
                        if (isCurrentViewport && anchor == viewport.readingAnchor()) reportAnchor(anchor, visible)
                    }
                }

                if (content.missingSizes > resolvedPages.size) {
                    val nearby by remember(viewport) { derivedStateOf { viewport.nearbyPageIndexes(content.pages.size) } }
                    val candidates = nearby.map { content.pages[it].source }
                    // 先取得目标页尺寸，再预取邻页，避免网络慢时邻页占满可用连接。
                    val focus = candidates.firstOrNull()
                    fun needsMeasurement(page: ReaderPage) =
                        !page.hasDimensions && page.id !in resolvedPages && page.id !in failures
                    val requested = if (focus != null && needsMeasurement(focus)) listOf(focus) else candidates
                    for (page in requested) {
                        if (!needsMeasurement(page)) continue
                        key(page.id) {
                            LaunchedEffect(images, page) {
                                try {
                                    measured[page.id] = images.resolveRemotePage(page)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    failures[page.id] = pageReadFailure(failure)
                                }
                            }
                        }
                    }
                }
                PagePreviewLoader(viewport, images, previews)
                val allowInference = if (canEnhance) rememberSuperResolutionPermission(viewport) else null
                val recentStrips = remember(images, width) {
                    object : LruCache<ReaderStrip, Bitmap>(RECENT_STRIP_BYTES) {
                        override fun sizeOf(key: ReaderStrip, value: Bitmap) = value.allocationByteCount
                    }
                }
                LazyColumn(
                    state = viewport.listState,
                    flingBehavior = rememberChapterFling(viewport.listState, previousEdge, nextEdge),
                    modifier = Modifier.fillMaxSize().readerTransition(viewport, filter)
                        .nestedScroll(readingScroll)
                        .pointerInput(Unit) {
                            var tapStartedAtRest = false
                            var tapStartedDuringPlayback = false
                            detectTapGestures(
                                onPress = {
                                    tapStartedAtRest = !currentViewport.isMoving
                                    tapStartedDuringPlayback = playingSpeed != null
                                    if (tapStartedDuringPlayback) playingSpeed = null
                                },
                                onTap = {
                                    if (tapStartedDuringPlayback) {
                                        readingScroll.cancelPendingHide()
                                        controlsVisible = true
                                    } else if (tapStartedAtRest && !currentViewport.isMoving) {
                                        readingScroll.cancelPendingHide()
                                        controlsVisible = !controlsVisible
                                    }
                                },
                            )
                        },
                ) {
                    val layout = viewport.layout
                    // 补齐邻页尺寸会改变下标，已显示的图块应继续使用现有位图。
                    items(layout.stripCount, key = layout::stripKey) { index ->
                        val globalStrip = remember(layout, index) { layout.strip(index) }
                        val page = content.pages[globalStrip.pageNumber - 1]
                        val strip = globalStrip.copy(pageNumber = page.number)
                        val source = page.source
                        val chapterId = page.chapter.chapter.id
                        val reload = { persistAnchor(); onReloadChapter(chapterId) }
                        val saveOffline = { onSaveOffline(chapterId) }
                        val stripKey = layout.stripKey(index)
                        if (!source.hasDimensions && source.id !in appliedSizes) {
                            val failure = failures[source.id]
                            RegisterPlaybackStrip(viewport, stripKey, if (failure == null) PlaybackContent.Loading else PlaybackContent.Failed)
                            Box(Modifier.fillMaxWidth().stripFrame(strip, fitImage = false), contentAlignment = Alignment.Center) {
                                if (failure == null) CircularProgressIndicator() else {
                                    RegisterStripFrame(viewport.frames, stripKey, null)
                                    PageRetry(failure, onRetry = { failures.remove(source.id) }, onReload = reload, onSaveOffline = saveOffline)
                                }
                            }
                        } else {
                            val visibleRows by remember(viewport, index) {
                                derivedStateOf { viewport.enhancementRows(index, strip) }
                            }
                            val displayWidth = strip.fittedPage?.widthPx ?: width
                            MangaStrip(
                                strip, displayWidth, images, previews[strip.page.id], recentStrips, filter,
                                viewport, stripKey,
                                enhancement, if (canEnhance) visibleRows else null,
                                allowInference = allowInference?.value == true, onReload = reload, onSaveOffline = saveOffline,
                            )
                        }
                    }
                }
                val atStart by remember(viewport) { derivedStateOf { viewport.isAtChapterStart } }
                val atEnd by remember(viewport) { derivedStateOf { viewport.isAtChapterEnd } }
                if (atStart && previousEdge != null) {
                    ReaderEdgeStatus(previousEdge, onLoadEdge, onSaveOffline, Modifier.align(Alignment.TopCenter))
                }
                if (atEnd && nextEdge != null) {
                    ReaderEdgeStatus(nextEdge, onLoadEdge, onSaveOffline, Modifier.align(Alignment.BottomCenter))
                }
                if (showControlsSpace) {
                    val chapterLayout = remember(chapter.pages, appliedSizes, width, height, fitFullPage) {
                        ReaderLayout(chapter.pages.map { it.withReaderDimensions(appliedSizes, width, height) }, width, height, fitFullPage)
                    }
                    val inChapter = chapterLayout.atAnchor(viewport.readingAnchor())
                    ChapterProgressPanel(
                        layout = chapterLayout,
                        current = inChapter,
                        chapterId = chapter.id,
                        indexedAt = indexedAt,
                        thumbnails = thumbnails,
                        decodedPage = { previews[it] },
                        colorFilter = filter,
                        onSeek = { progress ->
                            val target = viewport.layout.atAnchor(chapterLayout.atProgress(progress).anchor)
                            if (target != viewport.location()) {
                                viewport.frames?.previous = viewport.captureFrame()
                                viewport.seek(target, scrollScope)
                            }
                        },
                        onDragging = { dragging ->
                            progressDragging = dragging
                            if (dragging) {
                                readingScroll.cancelPendingHide()
                                if (viewport.listState.isScrollInProgress) {
                                    scrollScope.launch { viewport.listState.stopScroll(MutatePriority.PreventUserInput) }
                                }
                            }
                        },
                        onAppearance = { editingAppearance = true },
                        onSaveProgress = {
                            persistAnchor()
                            onSaveAnchor()
                            Toast.makeText(context, "已记录当前位置", Toast.LENGTH_SHORT).show()
                        },
                        onChapterList = {
                            persistAnchor()
                            onChapterList()
                        },
                        playbackSpeed = selectedSpeed,
                        canStartPlayback = !viewport.isAtChapterEnd && if (fitFullPageWhenImmersive) {
                            content.pages.size > 1
                        } else {
                            viewport.layout.scrollablePx > headerHeightPx
                        },
                        onPlayback = {
                            readingScroll.cancelPendingHide()
                            playbackSheet = PlaybackSheetMode.Start
                        },
                        enabled = controlsVisible,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .readerControlsMotion(controlsReveal.asState(), ControlsTravel, controlsVisible)
                            .fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                if (speed != null && playbackReady) {
                    val loading by remember(viewport) {
                        derivedStateOf { viewport.playbackContent() == PlaybackContent.Loading }
                    }
                    ReaderPlaybackControls(
                        speed, loading,
                        onPause = {
                            playingSpeed = null
                            controlsVisible = true
                        },
                        onSpeed = {
                            playingSpeed = null
                            playbackSheet = PlaybackSheetMode.Resume
                        },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                    )
                }
            }
        }
    }
    if (editingAppearance) {
        fun updateAppearance(change: (ReaderAppearance) -> ReaderAppearance) {
            val draft = previewContrast
            onUpdateAppearance { current ->
                change(draft?.let(current::adjustContrast) ?: current)
            }
            previewContrast = null
        }
        val commit = { if (previewContrast != null) updateAppearance { it } }
        val superResolutionStatus = when {
            !superResolutionSupported -> "此设备暂不支持 2× 超分"
            enhancing && enhancement.failed -> "2× 超分暂不可用"
            enhancing && !superResolutionReady -> "设备过热，已暂缓超分"
            else -> null
        }
        AppearanceSheet(
            shownAppearance, appearanceError, superResolutionSupported, superResolutionStatus,
            onPreview = { previewContrast = it }, onCommit = commit,
            onSuperResolution = { enabled -> updateAppearance { it.setSuperResolution(enabled) } },
            onToggle = { updateAppearance(ReaderAppearance::toggleOriginal) },
            onDismiss = { commit(); editingAppearance = false },
        )
    }
    playbackSheet?.let { mode ->
        ReaderPlaybackSheet(
            selectedSpeed, resuming = mode == PlaybackSheetMode.Resume,
            onPlay = { speed ->
                playbackSheet = null
                lastSpeed = speed
                onPlaybackSpeed(speed)
                controlsVisible = false
                playingSpeed = speed
            },
            onDismiss = {
                playbackSheet = null
                controlsVisible = true
            },
        )
    }
}

@Composable
private fun rememberSuperResolutionPermission(viewport: ReaderViewport): State<Boolean> {
    val settled = remember(viewport) { mutableStateOf<SuperResolutionScrollSample?>(null) }
    LaunchedEffect(viewport) {
        val policy = SuperResolutionScrollPolicy()
        snapshotFlow { viewport.enhancementSample() }.collectLatest { sample ->
            settled.value = null
            val waitMs = policy.settleDelayMs(sample, SystemClock.uptimeMillis()) ?: return@collectLatest
            delay(waitMs)
            if (viewport.enhancementSample() == sample) settled.value = sample
        }
    }
    return remember(viewport, settled) {
        derivedStateOf(structuralEqualityPolicy()) {
            val ready = settled.value
            // A new viewport position can be visible before snapshotFlow delivers its next sample.
            ready != null && ready == viewport.enhancementSample()
        }
    }
}

private class ReadingPosition(val initialAnchor: ReadingAnchor) {
    var viewport by mutableStateOf<ReaderViewport?>(null)

    fun anchor(): ReadingAnchor = viewport?.readingAnchor() ?: initialAnchor
}

private data class ReaderBookPage(val source: ReaderPage, val chapter: OpenedChapter, val number: Int)

private class ReaderContent(chapters: List<OpenedChapter>) {
    val pages = chapters.flatMap { opened ->
        opened.chapter.pages.mapIndexed { index, page -> ReaderBookPage(page, opened, index + 1) }
    }
    val byPage = pages.associateBy { it.source.id }
    val pageIds: Set<String> get() = byPage.keys
    val missingSizes = pages.count { !it.source.hasDimensions }
    val nextChapterId = chapters.last().nextChapterId
}

private val ReaderPage.hasDimensions: Boolean get() = width > 0 && height > 0

private fun ReaderPage.withReaderDimensions(measured: Map<String, ReaderPage>, width: Int, height: Int): ReaderPage =
    if (hasDimensions) this else measured[id] ?: copy(width = width, height = height)

@OptIn(ExperimentalFoundationApi::class)
private class ReaderViewport(
    private val content: ReaderContent,
    val layout: ReaderLayout,
    private val fitFullPage: Boolean,
    private val initialLocation: ReaderLocation,
    private val restoredAnchor: ReadingAnchor,
    val measuredPages: Map<String, ReaderPage>,
    val frames: ReaderTransitionFrames?,
    sharedList: LazyListState?,
) {
    val listState = sharedList ?: LazyListState(
        cacheWindow = LazyLayoutCacheWindow(1f, 1f),
        firstVisibleItemIndex = initialLocation.stripIndex,
        firstVisibleItemScrollOffset = initialLocation.offsetPx,
    )
    private var pendingSeek by mutableStateOf<Seek?>(null)
    private var seekRevision by mutableIntStateOf(0)
    private var movedFromStart = false
    val playbackStrips = mutableStateMapOf<String, PlaybackContent>()
    val isMoving: Boolean get() = pendingSeek != null || listState.isScrollInProgress
    val isSeeking: Boolean get() = pendingSeek != null
    fun matchesViewport(width: Int, height: Int, fit: Boolean): Boolean =
        layout.widthPx == width && layout.viewportHeightPx == height && fitFullPage == fit

    private val visibleStrips by derivedStateOf {
        listState.layoutInfo.visibleItemsInfo.filter { it.index in 0 until layout.stripCount && it.key == layout.stripKey(it.index) }
    }

    fun visibleChapters(): IntRange? {
        val first = visibleStrips.firstOrNull() ?: return null
        val last = visibleStrips.last()
        return chapterPosition(first)..chapterPosition(last)
    }

    private fun chapterPosition(item: LazyListItemInfo): Int =
        content.pages[layout.strip(item.index).pageNumber - 1].chapter.chapterPosition

    fun captureFrame(): List<PositionedStrip>? {
        val buffer = frames ?: return null
        buffer.previous?.let { return it }
        return visibleStrips.mapNotNull { item ->
            val bitmap = buffer.loaded[item.key] ?: return@mapNotNull null
            val strip = layout.strip(item.index)
            val width = strip.fittedPage?.widthPx ?: layout.widthPx
            PositionedStrip(bitmap, IntOffset((layout.widthPx - width) / 2, item.offset), IntSize(width, strip.heightPx))
        }.takeIf { it.isNotEmpty() }
    }
    val isAtChapterStart: Boolean get() =
        listState.layoutInfo.visibleItemsInfo.isNotEmpty() && !listState.canScrollBackward
    val isAtChapterEnd: Boolean get() =
        listState.layoutInfo.visibleItemsInfo.isNotEmpty() && !listState.canScrollForward

    fun playbackContent(): PlaybackContent {
        val visible = visibleStrips
        var loading = visible.isEmpty()
        for (item in visible) {
            when (playbackStrips[item.key]) {
                PlaybackContent.Failed -> return PlaybackContent.Failed
                PlaybackContent.Ready -> Unit
                else -> loading = true
            }
        }
        return if (loading) PlaybackContent.Loading else PlaybackContent.Ready
    }

    suspend fun play(
        speed: ReaderPlaybackSpeed,
        isPlaying: () -> Boolean,
        viewport: () -> ReaderViewport,
        nextEdge: () -> ReaderChapterEdge?,
    ) {
        var previousFrame: Long? = null
        while (isPlaying()) {
            val current = viewport()
            val content = current.playbackContent()
            if (content == PlaybackContent.Loading) {
                previousFrame = null
                snapshotFlow { viewport().playbackContent() }.first { it != PlaybackContent.Loading }
                continue
            }
            if (content == PlaybackContent.Failed) return
            if (current.isAtChapterEnd) {
                fun canWaitForNext() = nextEdge()?.let { it.failure == null } == true
                if (!canWaitForNext()) return
                previousFrame = null
                snapshotFlow { !viewport().isAtChapterEnd || !canWaitForNext() }.first { it }
                continue
            }
            val now = withFrameNanos { it }
            if (!isPlaying()) return
            if (viewport().playbackContent() != PlaybackContent.Ready) continue
            val before = previousFrame
            previousFrame = now
            if (before == null) continue
            // 释放帧间的滚动锁，让手势可立即接管，也让远程图片尺寸及时更新视口。
            val elapsedMs = (now - before).coerceAtMost(50_000_000L) / 1_000_000f
            listState.scroll { scrollBy(layout.viewportHeightPx * elapsedMs / speed.intervalMs) }
        }
    }

    fun location(): ReaderLocation {
        pendingSeek?.let { return it.target }
        val first = visibleStrips.firstOrNull() ?: return initialLocation
        if (first.index != listState.firstVisibleItemIndex) return initialLocation
        return layout.atStrip(first.index, listState.firstVisibleItemScrollOffset)
    }

    fun readingAnchor(location: ReaderLocation = location()): ReadingAnchor {
        // A short final page can be fully visible even when the top of the viewport is on the previous page.
        if (seekRevision != 0 || location != initialLocation) movedFromStart = true
        if (!movedFromStart) return restoredAnchor
        val lastPage = content.pages.last()
        // 书末很短的一章可能只有屏幕下半部分能显示，续读仍应定位到最后一章。
        if (content.nextChapterId == null && isAtChapterEnd &&
            content.byPage[location.anchor.pageId]?.chapter !== lastPage.chapter
        ) return ReadingAnchor(lastPage.source.id, 1.0)
        return location.anchor
    }

    fun previewPages(): List<ReaderPage> {
        val target = pendingSeek?.target
        if (target != null) return layout.previewPages(target.stripIndex, target.stripIndex)
        val visible = visibleStrips
        val first = visible.firstOrNull()?.index ?: initialLocation.stripIndex
        val last = visible.lastOrNull()?.index ?: first
        return layout.previewPages(first, last)
    }

    fun nearbyPageIndexes(count: Int): List<Int> {
        val visible = visibleStrips
        val target = pendingSeek?.target
        val first = target?.pageNumber?.minus(1) ?: visible.firstOrNull()?.let { layout.strip(it.index).pageNumber - 1 }
            ?: (initialLocation.pageNumber - 1)
        val last = if (target != null) first else visible.lastOrNull()?.let { layout.strip(it.index).pageNumber - 1 } ?: first
        return (listOf(first) + (first + 1..minOf(last + 1, count - 1)) + listOf(first - 1)).filter { it in 0 until count }
    }

    fun enhancementRows(index: Int, strip: ReaderStrip): IntRange? {
        if (isMoving) return null
        val layoutInfo = listState.layoutInfo
        val key = layout.stripKey(index)
        val item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return null
        val imageTop = item.offset
        val top = (layoutInfo.viewportStartOffset - imageTop).coerceAtLeast(0)
        val bottom = (layoutInfo.viewportEndOffset - imageTop).coerceAtMost(strip.heightPx)
        return (top until bottom).takeUnless(IntRange::isEmpty)
    }

    fun enhancementSample(): SuperResolutionScrollSample {
        val moving = isMoving
        val hasVisiblePosition = !moving && listState.layoutInfo.visibleItemsInfo.isNotEmpty()
        val position = if (hasVisiblePosition) {
            SuperResolutionViewportPosition(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        } else null
        return SuperResolutionScrollSample(moving, position, seekRevision)
    }

    fun seek(location: ReaderLocation, scope: CoroutineScope) {
        val seek = Seek(location)
        pendingSeek = seek
        // An immediate jump can start and finish between two observations of the list state.
        seekRevision++
        scope.launch {
            if (pendingSeek !== seek) return@launch
            try {
                listState.scrollToItem(seek.target.stripIndex, seek.target.offsetPx)
            } finally {
                // An earlier suspended request can complete after the next slider gesture.
                if (pendingSeek === seek) pendingSeek = null
            }
        }
    }

    fun step(direction: Int, turnPage: Boolean, scope: CoroutineScope) {
        val current = location()
        val target = layout.stepReading(current, direction, turnPage)
        if (target != current) seek(target, scope)
    }

    private class Seek(val target: ReaderLocation)
}

@Composable
private fun ReaderHeader(
    name: String,
    readingMode: String?,
    onClose: () -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onClose, enabled = enabled) { Text("返回") }
            Text(
                name,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (readingMode != null) {
                Text(readingMode, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun ReaderEdgeStatus(
    edge: ReaderChapterEdge,
    onLoad: (String, Boolean) -> Unit,
    onSaveOffline: (String) -> Unit,
    modifier: Modifier,
) {
    LaunchedEffect(edge) {
        if (edge.failure == null) onLoad(edge.chapterId, false)
    }
    Surface(modifier.padding(12.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp) {
        if (edge.failure == null) {
            CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp).semantics { contentDescription = "正在加载相邻章节" })
        } else {
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(edge.failure, style = MaterialTheme.typography.bodySmall)
                if (edge.needsOffline) {
                    TextButton(onClick = { onSaveOffline(edge.chapterId) }) { Text("保存离线") }
                } else {
                    TextButton(onClick = { onLoad(edge.chapterId, true) }) { Text("重试加载章节") }
                }
            }
        }
    }
}

@Composable
private fun rememberChapterFling(
    listState: LazyListState,
    previousEdge: ReaderChapterEdge?,
    nextEdge: ReaderChapterEdge?,
): FlingBehavior {
    val defaultFling = ScrollableDefaults.flingBehavior()
    val previous by rememberUpdatedState(previousEdge)
    val next by rememberUpdatedState(nextEdge)
    return remember(defaultFling, listState) {
        object : FlingBehavior {
            override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
                var velocity = initialVelocity
                while (true) {
                    velocity = with(defaultFling) { performFling(velocity) }
                    if (velocity == 0f) return velocity
                    val forward = velocity > 0f
                    fun edge() = if (forward) next else previous
                    fun canScroll() = if (forward) listState.canScrollForward else listState.canScrollBackward
                    val waitingForChapter = edge()?.let { it.failure == null } == true && !canScroll()
                    if (!waitingForChapter) return velocity
                    // 预读尚未完成时短暂保留剩余速度，新手势仍可立即接管。
                    val attached = withTimeoutOrNull(2_000) {
                        snapshotFlow {
                            val pending = edge()
                            canScroll() || pending == null || pending.failure != null
                        }.first { it }
                        canScroll()
                    }
                    if (attached != true) return velocity
                }
            }
        }
    }
}

private fun Modifier.readerControlsMotion(reveal: State<Float>, hiddenOffset: Dp, enabled: Boolean): Modifier {
    // Only the controls' layers move. Measuring intermediate heights would reset the strip viewport.
    val motion = clipToBounds().graphicsLayer {
        val progress = reveal.value
        alpha = progress
        translationY = hiddenOffset.toPx() * (1f - progress)
    }
    return if (enabled) motion else motion.clearAndSetSemantics { hideFromAccessibility() }
}

private sealed interface StripImage {
    data object Loading : StripImage
    data class Failed(val failure: PageReadFailure) : StripImage
    data class Ready(val bitmap: ImageBitmap) : StripImage
}

private data class PositionedStrip(val bitmap: ImageBitmap, val offset: IntOffset, val size: IntSize)

private class ReaderTransitionFrames(previous: List<PositionedStrip>?) {
    // 仅持有已组成的图块和切换前的一屏，复用解码结果，避免头显同步截屏或重复分配整屏位图。
    val loaded = mutableStateMapOf<String, ImageBitmap?>()
    var previous by mutableStateOf(previous)
}

@Composable
private fun RegisterStripFrame(frames: ReaderTransitionFrames?, key: String, bitmap: ImageBitmap?) {
    if (frames == null) return
    DisposableEffect(frames, key, bitmap) {
        frames.loaded[key] = bitmap
        onDispose { frames.loaded.remove(key) }
    }
}

@Composable
private fun RegisterPlaybackStrip(viewport: ReaderViewport, key: String, content: PlaybackContent) {
    DisposableEffect(viewport, key, content) {
        viewport.playbackStrips[key] = content
        onDispose { viewport.playbackStrips.remove(key) }
    }
}

@Composable
private fun Modifier.readerTransition(viewport: ReaderViewport, colorFilter: ColorFilter?): Modifier {
    val frames = viewport.frames ?: return this
    val previous = frames.previous ?: return this
    val background = MaterialTheme.colorScheme.surface
    LaunchedEffect(viewport, previous) {
        snapshotFlow {
            val visible = viewport.listState.layoutInfo.visibleItemsInfo
            // 解码失败也应放行，让用户看到重试入口。触摸滚动优先响应新的阅读位置。
            !viewport.isSeeking && (viewport.listState.isScrollInProgress ||
                (visible.isNotEmpty() && visible.all { frames.loaded.containsKey(it.key) }))
        }.first { it }
        frames.previous = null
    }
    return drawWithContent {
        drawContent()
        drawRect(background)
        clipRect {
            previous.forEach { drawImage(it.bitmap, dstOffset = it.offset, dstSize = it.size, colorFilter = colorFilter) }
        }
    }
}

@Composable
private fun PagePreviewLoader(
    viewport: ReaderViewport,
    images: LocalImages,
    previews: MutableMap<String, ImageBitmap>,
) {
    val pages by remember(viewport) { derivedStateOf(structuralEqualityPolicy()) { viewport.previewPages() } }
    val previewSlot = remember(images) { Semaphore(1) }
    for (page in pages) {
        key(page.id) {
            DisposableEffect(images, page) {
                onDispose { previews.remove(page.id) }
            }
            LaunchedEffect(images, page) {
                val bitmap = try {
                    // Leave the other decode slot available for on-screen detail.
                    previewSlot.withPermit { images.decode(page, 0, page.height, PAGE_PREVIEW_WIDTH_PX) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@LaunchedEffect
                }
                previews[page.id] = bitmap.asImageBitmap()
            }
        }
    }
}

@Composable
private fun MangaStrip(
    strip: ReaderStrip,
    width: Int,
    images: LocalImages,
    preview: ImageBitmap?,
    recentStrips: LruCache<ReaderStrip, Bitmap>,
    colorFilter: ColorFilter?,
    viewport: ReaderViewport,
    stripKey: String,
    enhancement: ReaderEnhancement,
    visibleRows: IntRange?,
    allowInference: Boolean,
    onReload: () -> Unit,
    onSaveOffline: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val cached = remember(strip, recentStrips) { if (strip.keepRecentBitmap) recentStrips.get(strip) else null }
    val image by key(images, strip.page, strip.sourceTop, strip.sourceBottom, width, attempt) {
        val initial = cached?.let { StripImage.Ready(it.asImageBitmap()) } ?: StripImage.Loading
        produceState<StripImage>(initial) {
            if (cached != null) return@produceState
            value = try {
                val bitmap = images.decode(strip.page, strip.sourceTop, strip.sourceBottom, width)
                if (strip.keepRecentBitmap) recentStrips.put(strip, bitmap)
                StripImage.Ready(bitmap.asImageBitmap())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                StripImage.Failed(pageReadFailure(failure))
            }
        }
    }

    if (image !is StripImage.Loading) {
        RegisterStripFrame(viewport.frames, stripKey, (image as? StripImage.Ready)?.bitmap)
    }
    val playbackContent = when (image) {
        StripImage.Loading -> PlaybackContent.Loading
        is StripImage.Ready -> PlaybackContent.Ready
        is StripImage.Failed -> PlaybackContent.Failed
    }
    RegisterPlaybackStrip(viewport, stripKey, playbackContent)
    Box(
        modifier = Modifier.fillMaxWidth().stripFrame(strip, fitImage = image !is StripImage.Failed),
        contentAlignment = Alignment.Center,
    ) {
        val pageDescription = if (strip.sourceTop == 0) "第 ${strip.pageNumber} 页" else null
        when (val displayed = image) {
            is StripImage.Ready -> {
                Image(
                    bitmap = displayed.bitmap,
                    contentDescription = pageDescription,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.FillBounds,
                    colorFilter = colorFilter,
                )
                if (visibleRows != null) {
                    SuperResolutionLayer(strip, visibleRows, images, enhancement, colorFilter, allowInference)
                }
            }
            else -> {
                if (preview != null) MangaStripPreview(strip, preview, pageDescription, colorFilter)
                if (displayed is StripImage.Failed) {
                    PageRetry(displayed.failure, onRetry = { attempt++ }, onReload = onReload, onSaveOffline = onSaveOffline)
                }
            }
        }
    }
}

private data class PageReadFailure(val message: String, val chapterChanged: Boolean, val needsOffline: Boolean)

private fun pageReadFailure(failure: Exception) = PageReadFailure(
    failure.localizedMessage ?: "无法读取此页。",
    chapterChanged = failure is RemoteContentChanged,
    needsOffline = failure is RemoteOfflineRequired,
)

@Composable
private fun PageRetry(failure: PageReadFailure, onRetry: () -> Unit, onReload: () -> Unit, onSaveOffline: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(failure.message, color = MaterialTheme.colorScheme.onSurface)
        if (failure.needsOffline) {
            TextButton(onClick = onSaveOffline) { Text("保存离线") }
        } else if (failure.chapterChanged) {
            TextButton(onClick = onReload) { Text("重新打开章节") }
        } else {
            TextButton(onClick = onRetry) { Text("重试此页") }
        }
    }
}

@Composable
private fun MangaStripPreview(strip: ReaderStrip, preview: ImageBitmap, description: String?, colorFilter: ColorFilter?) {
    val slice = remember(strip, preview) { strip.previewSlice(preview.height) }
    val semantics = if (description == null) Modifier else Modifier.semantics { contentDescription = description }
    Canvas(Modifier.fillMaxSize().then(semantics)) {
        val scaleY = size.height / slice.visibleRows
        clipRect {
            withTransform({
                translate(top = (-slice.topWithinSlice * scaleY).toFloat())
                scale(size.width / preview.width, scaleY.toFloat(), Offset.Zero)
            }) {
                val cropSize = IntSize(preview.width, slice.rowCount)
                drawImage(
                    image = preview,
                    srcOffset = IntOffset(0, slice.firstRow),
                    srcSize = cropSize,
                    dstSize = cropSize,
                    filterQuality = FilterQuality.Low,
                    colorFilter = colorFilter,
                )
            }
        }
    }
}

private fun Modifier.stripFrame(strip: ReaderStrip, fitImage: Boolean) = layout { measurable, constraints ->
    val image = strip.fittedPage?.takeIf { fitImage }
    val width = image?.widthPx ?: constraints.maxWidth
    val placeable = measurable.measure(Constraints.fixed(width, strip.heightPx))
    layout(constraints.maxWidth, strip.itemHeightPx) {
        placeable.placeRelative((constraints.maxWidth - width) / 2, 0)
    }
}
