package io.github.kai.reader

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
import coil3.request.ImageRequest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private data class ThumbnailRequest(
    val page: ReaderPage,
    val width: Int,
    val height: Int,
    val chapterId: String?,
    val region: PagePreviewRegion?,
    val seekPreview: Boolean,
    val cacheKey: String,
)

private const val PAGE_THUMBNAIL_WIDTH = 224
private const val PAGE_THUMBNAIL_HEIGHT = 374

internal fun coverImageLoader(context: Context, images: LocalImages): ImageLoader {
    // Keep several transfers in flight while image decoding retains its separate concurrency limit.
    val gridSlots = Semaphore(4)
    val seekSlot = Semaphore(1)
    val factory = Fetcher.Factory<ThumbnailRequest> { request, _, _ ->
        Fetcher {
            val (page, width, height, chapterId, region, seekPreview, cacheKey) = request
            val cache = images.pageThumbnails
            val generation = cache.generation.takeIf { chapterId != null && region == null }
            val cached = if (generation != null) cache.read(cacheKey) else null
            val bitmap = cached ?: if (chapterId == null) {
                images.thumbnail(page, width, height)
            } else {
                val slot = if (seekPreview) seekSlot else gridSlots
                slot.withPermit { images.preview(chapterId, page, width, height, region, seekPreview) }
            }
            if (cached == null && generation != null) cache.remember(cacheKey, bitmap, generation)
            ImageFetchResult(bitmap.asImage(shareable = true), isSampled = true, dataSource = DataSource.DISK)
        }
    }
    return ImageLoader.Builder(context.applicationContext).components { add(factory) }.build()
}

internal fun ImageLoader.cachedPageThumbnail(page: ReaderPage, chapterId: String, indexedAt: Long): ImageBitmap? {
    val key = thumbnailKey(page, chapterId, indexedAt, PAGE_THUMBNAIL_WIDTH, PAGE_THUMBNAIL_HEIGHT, null)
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
    Thumbnail(book.cover, book.indexedAt, loader, modifier, "${book.name}封面", contentScale = contentScale)
}

@Composable
internal fun PageThumbnail(
    page: ReaderPage,
    chapterId: String,
    indexedAt: Long,
    loader: ImageLoader,
    modifier: Modifier,
    region: PagePreviewRegion? = null,
    colorFilter: ColorFilter? = null,
    canRetry: Boolean = false,
) {
    Thumbnail(page, indexedAt, loader, modifier, null, chapterId, region, colorFilter, canRetry)
}

@Composable
private fun Thumbnail(
    page: ReaderPage,
    indexedAt: Long,
    loader: ImageLoader,
    modifier: Modifier,
    description: String?,
    chapterId: String? = null,
    region: PagePreviewRegion? = null,
    colorFilter: ColorFilter? = null,
    canRetry: Boolean = false,
    contentScale: ContentScale = ContentScale.Fit,
) {
    BoxWithConstraints(
        modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        val useSharedThumbnail = chapterId != null && region == null
        val width = if (useSharedThumbnail) PAGE_THUMBNAIL_WIDTH else constraints.maxWidth.coerceAtLeast(1)
        val height = if (useSharedThumbnail) PAGE_THUMBNAIL_HEIGHT else constraints.maxHeight.coerceAtLeast(1)
        val context = LocalContext.current
        val cacheKey = remember(page.id, page.remoteVersion, page.archiveVersion, chapterId, indexedAt, width, height, region) {
            thumbnailKey(page, chapterId, indexedAt, width, height, region)
        }
        val data = remember(page, cacheKey) {
            ThumbnailRequest(page, width, height, chapterId, region, false, cacheKey)
        }
        var attempt by remember(cacheKey) { mutableIntStateOf(0) }
        val request = remember(context, data, cacheKey, attempt) {
            data.imageRequest(context)
        }
        key(cacheKey, attempt) {
            var failed by remember { mutableStateOf(false) }
            AsyncImage(
                model = request,
                imageLoader = loader,
                contentDescription = description,
                contentScale = contentScale,
                colorFilter = colorFilter,
                modifier = Modifier.fillMaxSize(),
                onError = { failed = true },
            )
            if (failed && canRetry) {
                TextButton(onClick = { attempt++ }, modifier = Modifier.align(Alignment.Center)) { Text("重试") }
            }
        }
    }
}
