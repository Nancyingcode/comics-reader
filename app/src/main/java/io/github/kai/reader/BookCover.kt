package io.github.kai.reader

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.BitmapImage
import coil3.ImageLoader
import coil3.asImage
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private data class ThumbnailRequest(
    val page: ReaderPage,
    val width: Int,
    val height: Int,
    val chapterId: String?,
    val region: PagePreviewRegion?,
    val seekPreview: Boolean,
    val cacheKey: String,
)

private data class DavCoverRequest(val entry: RemoteDavEntry, val width: Int, val height: Int)

private const val PAGE_THUMBNAIL_WIDTH = 224
private const val PAGE_THUMBNAIL_HEIGHT = 374
// When a fling settles, only start as many Coil requests as the grid can actually serve.
private val gridRequests = Semaphore(4)

internal fun coverImageLoader(context: Context, images: LocalImages): ImageLoader {
    val seekSlot = Semaphore(1)
    // Fast scrolling can compose several remote covers before any network request completes.
    val davSlots = Semaphore(3)
    val factory = Fetcher.Factory<ThumbnailRequest> { request, _, _ ->
        Fetcher {
            val (page, width, height, chapterId, region, seekPreview, cacheKey) = request
            val cache = images.pageThumbnails
            val generation = cache.generation.takeIf { chapterId != null && region == null && !page.isWebDav }
            val cached = if (generation != null) cache.read(cacheKey) else null
            val bitmap = cached ?: if (chapterId == null) {
                if (isRemoteCoverPlaceholder(page.id)) davSlots.withPermit { images.thumbnail(page, width, height) }
                else images.thumbnail(page, width, height)
            } else if (seekPreview) {
                seekSlot.withPermit { images.preview(chapterId, page, width, height, region, interactive = true, online = true) }
            } else images.preview(chapterId, page, width, height, region, false)
            if (cached == null && generation != null) cache.remember(cacheKey, bitmap, generation)
            ImageFetchResult(bitmap.asImage(shareable = true), isSampled = true, dataSource = DataSource.DISK)
        }
    }
    val davFactory = Fetcher.Factory<DavCoverRequest> { (entry, width, height), _, _ ->
        Fetcher {
            davSlots.withPermit {
                val page = images.remote.previewWebDavCover(entry) ?: throw IOException("这个条目暂无封面。")
                val bitmap = images.thumbnail(page, width, height)
                ImageFetchResult(bitmap.asImage(shareable = true), isSampled = true, dataSource = DataSource.NETWORK)
            }
        }
    }
    return ImageLoader.Builder(context.applicationContext).components {
        add(factory)
        add(davFactory)
    }.build()
}

internal fun ImageLoader.cachedPageThumbnail(page: ReaderPage, chapterId: String, indexedAt: Long): ImageBitmap? {
    val key = thumbnailKey(page, chapterId, indexedAt, PAGE_THUMBNAIL_WIDTH, PAGE_THUMBNAIL_HEIGHT, null)
    return cachedThumbnail(key)
}

private fun ImageLoader.cachedThumbnail(key: String): ImageBitmap? {
    val cached = memoryCache?.get(MemoryCache.Key(key))?.image as? BitmapImage
    return cached?.bitmap?.asImageBitmap()
}

private fun thumbnailKey(page: ReaderPage, chapterId: String?, indexedAt: Long, width: Int, height: Int, region: PagePreviewRegion?): String {
    // The remote edition identifies every entry already. Local archives can also supply a CRC after opening.
    val version = page.remoteVersion ?: page.archiveVersion
    return "$chapterId/${page.id}/$version/$indexedAt/${width}x$height/$region"
}

@Composable
internal fun rememberSeekPreviewPainter(
    target: ReaderProgressPreview,
    chapterId: String,
    indexedAt: Long,
    loader: ImageLoader,
    cropWidth: Int,
    cropHeight: Int,
) = key(target, chapterId, indexedAt, cropWidth, cropHeight, loader) {
    val context = LocalContext.current
    val request = remember(context) {
        val width = if (target.region == null) PAGE_THUMBNAIL_WIDTH else cropWidth
        val height = if (target.region == null) PAGE_THUMBNAIL_HEIGHT else cropHeight
        val cacheKey = thumbnailKey(target.page, chapterId, indexedAt, width, height, target.region)
        val data = ThumbnailRequest(target.page, width, height, chapterId, target.region, true, cacheKey)
        data.imageRequest(context)
    }
    rememberAsyncImagePainter(request, loader)
}

private fun ThumbnailRequest.imageRequest(context: Context): ImageRequest =
    ImageRequest.Builder(context).data(this).size(width, height).memoryCacheKey(cacheKey).build()

@Composable
internal fun BookCover(
    book: BookSummary,
    loader: ImageLoader,
    modifier: Modifier,
    contentScale: ContentScale = ContentScale.Fit,
) {
    CoverThumbnail(book.cover, book.indexedAt, loader, modifier, "${book.name}封面", contentScale,
        fallbackIcon = if (book.isWebDav) R.drawable.ic_library_shelf else null)
}

@Composable
internal fun CoverThumbnail(
    page: ReaderPage,
    indexedAt: Long,
    loader: ImageLoader,
    modifier: Modifier,
    description: String,
    contentScale: ContentScale,
    fallbackIcon: Int? = null,
) {
    BoxWithConstraints(modifier.thumbnailFrame()) {
        ThumbnailContent(
            page, null, indexedAt, loader, constraints.maxWidth.coerceAtLeast(1),
            constraints.maxHeight.coerceAtLeast(1), description, contentScale, fallbackIcon,
        )
    }
}

@Composable
internal fun WebDavEntryCover(entry: RemoteDavEntry, loader: ImageLoader, modifier: Modifier) {
    BoxWithConstraints(modifier.thumbnailFrame(), contentAlignment = Alignment.Center) {
        val context = LocalContext.current
        val width = constraints.maxWidth.coerceAtLeast(1)
        val height = constraints.maxHeight.coerceAtLeast(1)
        val request = remember(context, entry, width, height) {
            val version = entry.version?.takeIf { !entry.isDirectory && it.canMatch }
            ImageRequest.Builder(context).data(DavCoverRequest(entry, width, height)).size(width, height)
                .apply {
                    if (version == null) memoryCachePolicy(CachePolicy.DISABLED)
                    else memoryCacheKey("dav/${entry.location.id}/${version.encode()}/${width}x$height")
                }.build()
        }
        val icon = if (entry.isDirectory) R.drawable.ic_dav_folder else R.drawable.ic_library_shelf
        CoverImage(request, loader, "${entry.name}封面", ContentScale.Crop, icon)
    }
}

@Composable
internal fun PageThumbnail(
    page: ReaderPage,
    chapterId: String,
    indexedAt: Long,
    loader: ImageLoader,
    modifier: Modifier,
    deferGridLoads: () -> Boolean,
) {
    val cacheKey = remember(page, chapterId, indexedAt) {
        thumbnailKey(page, chapterId, indexedAt, PAGE_THUMBNAIL_WIDTH, PAGE_THUMBNAIL_HEIGHT, null)
    }
    key(cacheKey, loader) {
        val hit = remember { loader.cachedThumbnail(cacheKey) }
        var bitmap by remember { mutableStateOf(hit) }
        // A completed page only invalidates drawing; adjacent tiles need no new composition or layout.
        val background = MaterialTheme.colorScheme.surfaceVariant
        Box(modifier.drawWithCache {
            val radius = CornerRadius(8.dp.toPx())
            val outline = Path().apply { addRoundRect(RoundRect(Rect(0f, 0f, size.width, size.height), radius)) }
            onDrawBehind {
                drawRoundRect(background, cornerRadius = radius)
                val image = bitmap ?: return@onDrawBehind
                val scale = minOf(size.width / image.width, size.height / image.height)
                val target = IntSize((scale * image.width).roundToInt(), (scale * image.height).roundToInt())
                if (target.width <= 0 || target.height <= 0) return@onDrawBehind
                val inset = IntOffset(((size.width - target.width) / 2).roundToInt(), ((size.height - target.height) / 2).roundToInt())
                // Letterboxed bitmaps already clear the corners; neither case needs a per-tile graphics layer.
                if (inset.x >= radius.x || inset.y >= radius.y) {
                    drawImage(image, dstSize = target, dstOffset = inset)
                } else clipPath(outline) { drawImage(image, dstSize = target, dstOffset = inset) }
            }
        }, contentAlignment = Alignment.Center) {
            if (hit != null) return@Box
            var admitted by remember { mutableStateOf(!deferGridLoads()) }
            if (!admitted) {
                if (deferGridLoads()) return@Box
                SideEffect { admitted = true }
            }
            val context = LocalContext.current
            var attempt by remember { mutableIntStateOf(0) }
            var failed by remember { mutableStateOf(false) }
            LaunchedEffect(attempt) {
                failed = false
                val decoded = gridRequests.withPermit {
                    withContext(Dispatchers.Default) {
                        val request = ThumbnailRequest(page, PAGE_THUMBNAIL_WIDTH, PAGE_THUMBNAIL_HEIGHT,
                            chapterId, null, false, cacheKey)
                        val result = loader.execute(request.imageRequest(context)) as? SuccessResult
                        (result?.image as? BitmapImage)?.bitmap?.asImageBitmap()
                    }
                }
                bitmap = decoded
                failed = decoded == null
            }
            if (failed) TextButton(onClick = { attempt++ }) { Text("重试") }
        }
    }
}

@Composable
private fun Modifier.thumbnailFrame() =
    clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)

@Composable
private fun ThumbnailContent(
    page: ReaderPage,
    chapterId: String?,
    indexedAt: Long,
    loader: ImageLoader,
    width: Int,
    height: Int,
    description: String?,
    contentScale: ContentScale,
    fallbackIcon: Int? = null,
) {
    val cacheKey = remember(page.id, page.remoteVersion, page.archiveVersion, chapterId, indexedAt, width, height) {
        thumbnailKey(page, chapterId, indexedAt, width, height, null)
    }
    val hit = remember(cacheKey, loader) { loader.cachedThumbnail(cacheKey) }
    if (hit != null) {
        Image(hit, description, Modifier.fillMaxSize(), contentScale = contentScale)
        return
    }
    val context = LocalContext.current
    val request = remember(context, page, cacheKey) {
        ThumbnailRequest(page, width, height, chapterId, null, false, cacheKey).imageRequest(context)
    }
    CoverImage(request, loader, description, contentScale, fallbackIcon)
}

@Composable
private fun CoverImage(
    request: ImageRequest,
    loader: ImageLoader,
    description: String?,
    contentScale: ContentScale,
    fallbackIcon: Int?,
) {
    Box(contentAlignment = Alignment.Center) {
        var loaded by remember(request) { mutableStateOf(false) }
        if (fallbackIcon != null && !loaded) {
            Icon(painterResource(fallbackIcon), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
        }
        AsyncImage(model = request, imageLoader = loader, contentDescription = description,
            contentScale = contentScale, modifier = Modifier.fillMaxSize(), onSuccess = { loaded = true })
    }
}
