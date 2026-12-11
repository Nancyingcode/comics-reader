package io.github.kai.reader

import java.util.Base64

internal data class ArchiveLocation(val sourceUri: String, val path: String) {
    fun pageId(): String = toId(PAGE_PREFIX)
    fun chapterId(): String = toId(CHAPTER_PREFIX)

    private fun toId(prefix: String): String = "$prefix${sourceUri.encoded()}:${path.encoded()}"

    companion object {
        private const val PAGE_PREFIX = "kai-archive-page:"
        private const val CHAPTER_PREFIX = "kai-archive-chapter:"

        fun fromPageId(id: String): ArchiveLocation? = fromId(id, PAGE_PREFIX)
        fun fromChapterId(id: String): ArchiveLocation? = fromId(id, CHAPTER_PREFIX)

        private fun fromId(id: String, prefix: String): ArchiveLocation? {
            if (!id.startsWith(prefix)) return null
            val fields = id.removePrefix(prefix).split(':', limit = 2)
            require(fields.size == 2) { "压缩包位置无效" }
            val decoder = Base64.getUrlDecoder()
            return ArchiveLocation(
                decoder.decode(fields[0]).toString(Charsets.UTF_8),
                decoder.decode(fields[1]).toString(Charsets.UTF_8),
            )
        }

        private fun String.encoded(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(toByteArray(Charsets.UTF_8))
    }
}

internal data class ArchiveCatalog(val cover: ReaderPage?, val chapters: List<LocalChapter>)

internal fun catalogArchive(
    sourceUri: String,
    title: String,
    entryNames: List<String>,
    splitByFolder: Boolean,
    displayPath: (String) -> String = { it },
): ArchiveCatalog {
    val pictures = entryNames.mapNotNull { key -> archiveImage(key, displayPath(key)) }.distinctBy(ArchiveImage::parts)
        .sortedWith { left, right -> comparePaths(left.parts, right.parts) }
    val pages = pictures.filterNot { isCoverImage(it.name) }
    if (pages.isEmpty()) return ArchiveCatalog(null, emptyList())

    val sharedFolder = commonFolder(pages.asSequence().map(ArchiveImage::parent))
    // 发行包可能套有外层目录。该层及其上层的封面属于整部作品。
    val covers = pictures.filter { picture ->
        isCoverImage(picture.name) && sharedFolder.take(picture.parent.size) == picture.parent
    }
    val cover = covers.minByOrNull { it.parent.size }
    val chapterPages = if (splitByFolder) {
        pages.groupBy { picture -> picture.parent.take(sharedFolder.size + 1) }
    } else mapOf(emptyList<String>() to pages)

    val chapterPaths = if (splitByFolder && pictures.any { it.parts != it.legacyParts }) {
        archiveChapterPaths(entryNames, chapterPages)
    } else emptyMap()
    val chapters = chapterPages.entries.sortedWith { left, right -> comparePaths(left.key, right.key) }
        .map { (folder, images) ->
            val location = ArchiveLocation(sourceUri, chapterPaths[folder] ?: folder.joinToString("/"))
            LocalChapter(location.chapterId(), folder.lastOrNull() ?: title, images.map { it.page(sourceUri) })
        }
    return ArchiveCatalog(cover?.page(sourceUri), chapters)
}

private data class ArchiveImage(val entryName: String, val parts: List<String>, val legacyParts: List<String>?) {
    val name: String get() = parts.last()
    val parent: List<String> get() = parts.dropLast(1)

    fun page(sourceUri: String) = ReaderPage(ArchiveLocation(sourceUri, entryName).pageId(), name, 0, 0)
}

private fun archiveImage(key: String, displayPath: String): ArchiveImage? {
    val parts = visibleArchiveParts(displayPath) ?: return null
    if (!isImageFile(parts.last())) return null
    if (key == displayPath) return ArchiveImage(key, parts, parts)
    val legacyPath = key.substringBefore('\u0000')
    if (key != legacyPath && key != "$legacyPath\u0000$displayPath") return null
    val lookupParts = archivePathParts(legacyPath) ?: return null
    // Big5 等编码的尾字节可能是 0x5c。旧解码器因多拆出一层目录而漏收的页没有旧进度键。
    val legacyParts = lookupParts.takeUnless { it.any(::isIgnoredSourceName) }
    return ArchiveImage(key, parts, legacyParts)
}

private fun archivePathParts(name: String): List<String>? {
    val parts = name.replace('\\', '/').split('/')
    val hasDrive = parts.first().let { it.length >= 2 && it[0].isLetter() && it[1] == ':' }
    if (parts.first().isEmpty() || hasDrive || parts.any { it == ".." || it == "." || '\u0000' in it }) return null
    return parts
}

private fun visibleArchiveParts(name: String): List<String>? =
    archivePathParts(name)?.takeUnless { it.any(::isIgnoredSourceName) }

private fun archiveChapterPaths(
    entryNames: List<String>,
    chapterPages: Map<List<String>, List<ArchiveImage>>,
): Map<List<String>, String> {
    // 进度和离线章都引用旧目录。按旧编目规则找回目录，避免封面被正确识别后改变共同父目录。
    val legacyParents = entryNames.asSequence().mapNotNull { visibleArchiveParts(it.substringBefore('\u0000')) }
        .filter { isImageFile(it.last()) && !isCoverImage(it.last()) }.map { it.dropLast(1) }
    val depth = commonFolder(legacyParents).size + 1
    val candidates = chapterPages.mapValues { (_, pages) ->
        pages.mapNotNullTo(mutableSetOf()) { it.legacyParts?.dropLast(1)?.take(depth)?.joinToString("/") }
    }
    val uses = candidates.values.flatten().groupingBy { it }.eachCount()
    return candidates.mapValues { (folder, paths) ->
        // 多个真实章节可能被旧解码器折叠为同一名称，此时不能把同一阅读进度分配给它们。
        paths.singleOrNull()?.takeIf { uses[it] == 1 } ?: "\u0000folder/${folder.joinToString("/")}"
    }
}

private fun commonFolder(parents: Sequence<List<String>>): List<String> {
    val folders = parents.iterator()
    if (!folders.hasNext()) return emptyList()
    var shared = folders.next()
    while (shared.isNotEmpty() && folders.hasNext()) {
        val commonSize = shared.zip(folders.next()).takeWhile { (left, right) -> left == right }.size
        shared = shared.take(commonSize)
    }
    return shared
}

private fun comparePaths(left: List<String>, right: List<String>): Int {
    for (index in 0 until minOf(left.size, right.size)) {
        val order = compareImageNames(left[index], right[index])
        if (order != 0) return order
    }
    return left.size.compareTo(right.size)
}

internal fun isCoverImage(name: String): Boolean = name.substringBeforeLast('.').lowercase() in coverNames

internal fun isIgnoredSourceName(name: String): Boolean =
    name.isBlank() || name.startsWith('.') || name.lowercase() in systemSourceNames

internal fun isImageFile(name: String, mime: String? = null): Boolean =
    mime in imageMimeTypes || name.substringAfterLast('.', "").lowercase() in imageExtensions

internal fun String.isComicArchive(): Boolean = substringAfterLast('.', "").lowercase() in archiveExtensions

internal fun String.archiveTitle(): String = if (isComicArchive()) substringBeforeLast('.') else this

internal val imageMimeTypes = setOf("image/jpeg", "image/png", "image/webp")
private val imageExtensions = setOf("jpg", "jpeg", "png", "webp")
private val archiveExtensions = setOf("cbz", "zip")
private val coverNames = setOf("cover", "封面")
private val systemSourceNames = setOf(
    "__macosx", "@eadir", "thumbnails", "thumbs.db", "desktop.ini", "comicinfo.xml",
    "folder.jpg", "folder.png", "thumb.jpg", "thumbnail.jpg", "thumbnail.png",
)
