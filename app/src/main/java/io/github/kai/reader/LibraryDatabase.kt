package io.github.kai.reader

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

data class BookSummary(
    val id: String,
    val name: String,
    val sourceUri: String,
    val isArchive: Boolean,
    val cover: ReaderPage,
    val chapterCount: Int,
    val pageCount: Int,
    val indexedAt: Long,
    val lastChapterName: String?,
    val lastPageNumber: Int?,
    val lastPageFraction: Double?,
    val lastReadAt: Long?,
    val isRemote: Boolean = false,
    val unindexedChapterCount: Int = 0,
    val isFavorite: Boolean = false,
    val lastChapterId: String? = null,
)

internal val BookSummary.isWebDav: Boolean
    get() = isRemote && RemoteLocation.fromId(sourceUri)?.isWebDav == true

data class ChapterSummary(
    val id: String,
    val name: String,
    val pageCount: Int,
    val lastPageNumber: Int?,
    val lastPageFraction: Double?,
    val isRemote: Boolean = false,
    val isOffline: Boolean = false,
    val position: Int = 0,
    val sourceVersion: String? = null,
) {
    val isIndexed: Boolean get() = !isRemote || pageCount > 0
}

internal data class LibraryImage(
    val id: String,
    val name: String,
    val width: Int,
    val height: Int,
    val isBaselineJpeg: Boolean,
    val remoteVersion: String? = null,
) {
    constructor(page: ReaderPage) : this(
        page.id, page.name, page.width, page.height, page.isBaselineJpeg, page.remoteVersion,
    )

    fun readerPage() = ReaderPage(id, name, width, height, isBaselineJpeg, remoteVersion = remoteVersion)
}

@Entity(tableName = "books", indices = [Index(value = ["sourceKey", "isArchive"], unique = true)])
internal data class LibraryBook(
    @PrimaryKey val id: String,
    val sourceKey: String,
    val sourceUri: String,
    val isArchive: Boolean,
    val name: String,
    @Embedded(prefix = "cover_") val cover: LibraryImage,
    val chapterCount: Int,
    val pageCount: Int,
    val indexedAt: Long,
    val lastChapterKey: String?,
    val lastReadAt: Long?,
    @ColumnInfo(defaultValue = "0") val isFavorite: Boolean = false,
)

@Entity(tableName = "bookshelves", indices = [Index(value = ["name"], unique = true)])
internal data class LibraryShelf(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(collate = ColumnInfo.NOCASE) val name: String,
)

@Entity(
    tableName = "bookshelf_books",
    primaryKeys = ["shelfId", "bookId"],
    foreignKeys = [
        ForeignKey(entity = LibraryShelf::class, parentColumns = ["id"], childColumns = ["shelfId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = LibraryBook::class, parentColumns = ["id"], childColumns = ["bookId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("bookId")],
)
internal data class LibraryShelfBook(val shelfId: Long, val bookId: String)

internal data class Bookshelf(
    @Embedded val shelf: LibraryShelf,
    @Relation(
        parentColumn = "id",
        entityColumn = "shelfId",
        entity = LibraryShelfBook::class,
        projection = ["bookId"],
    )
    val bookIds: List<String>,
) {
    val id: Long get() = shelf.id
    val name: String get() = shelf.name
}

@Entity(
    tableName = "chapters",
    primaryKeys = ["bookId", "id"],
    foreignKeys = [ForeignKey(
        entity = LibraryBook::class,
        parentColumns = ["id"],
        childColumns = ["bookId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["bookId", "sourceKey"], unique = true), Index(value = ["bookId", "position"])],
)
internal data class LibraryChapter(
    val bookId: String,
    val id: String,
    val sourceKey: String,
    val name: String,
    val position: Int,
    val pageCount: Int,
    val sourceVersion: String? = null,
)

@Entity(
    tableName = "pages",
    primaryKeys = ["bookId", "chapterId", "id"],
    foreignKeys = [ForeignKey(
        entity = LibraryChapter::class,
        parentColumns = ["bookId", "id"],
        childColumns = ["bookId", "chapterId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [
        Index(value = ["bookId", "chapterId", "sourceKey"], unique = true),
        Index(value = ["bookId", "chapterId", "position"]),
    ],
)
internal data class LibraryPage(
    val bookId: String,
    val chapterId: String,
    val sourceKey: String,
    val position: Int,
    @Embedded val image: LibraryImage,
)

@Entity(
    tableName = "reading_progress",
    primaryKeys = ["bookId", "chapterKey"],
    foreignKeys = [ForeignKey(
        entity = LibraryBook::class,
        parentColumns = ["id"],
        childColumns = ["bookId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["chapterKey", "updatedAt"])],
)
internal data class LibraryProgress(
    val bookId: String,
    // A chapter can disappear from a refreshed index and still be restored if it returns.
    val chapterKey: String,
    val pageKey: String,
    val pagePosition: Int?,
    val pageFraction: Double,
    val updatedAt: Long,
)

internal data class BookSummaryRow(
    @Embedded val book: LibraryBook,
    val lastChapterId: String?,
    val lastChapterName: String?,
    val lastPageNumber: Int?,
    val lastPageFraction: Double?,
    val unindexedChapterCount: Int,
) {
    fun summary(): BookSummary {
        val isRemote = RemoteLocation.fromId(book.sourceUri) != null
        return BookSummary(
            book.id, book.name, book.sourceUri, book.isArchive, book.cover.readerPage(), book.chapterCount,
            book.pageCount, book.indexedAt, lastChapterName, lastPageNumber, lastPageFraction, book.lastReadAt,
            isRemote, if (isRemote) unindexedChapterCount else 0, book.isFavorite, lastChapterId,
        )
    }
}

internal data class ChapterSummaryRow(
    val id: String,
    val name: String,
    val position: Int,
    val pageCount: Int,
    val sourceVersion: String?,
    val lastPageNumber: Int?,
    val lastPageFraction: Double?,
) {
    fun summary(isRemote: Boolean, isOffline: Boolean) =
        ChapterSummary(id, name, pageCount, lastPageNumber, lastPageFraction, isRemote, isOffline, position, sourceVersion)
}

private const val PAGE_PROGRESS_COLUMNS = """
    CASE WHEN r.pageKey IS NULL OR c.pageCount = 0 THEN NULL
         WHEN p.position IS NOT NULL THEN p.position + 1
         ELSE MIN(COALESCE(r.pagePosition, 0) + 1, c.pageCount) END AS lastPageNumber,
    CASE WHEN p.position IS NOT NULL THEN r.pageFraction ELSE NULL END AS lastPageFraction
"""

private const val PROGRESS_JOINS = """
    LEFT JOIN reading_progress r ON r.bookId = c.bookId AND r.chapterKey = c.sourceKey
    LEFT JOIN pages p ON p.bookId = c.bookId AND p.chapterId = c.id AND p.sourceKey = r.pageKey
"""

private const val BOOK_SUMMARIES = """
    SELECT b.*, c.id AS lastChapterId, c.name AS lastChapterName, $PAGE_PROGRESS_COLUMNS,
        (SELECT COUNT(*) FROM chapters pending WHERE pending.bookId = b.id AND pending.pageCount = 0)
            AS unindexedChapterCount
    FROM books b
    LEFT JOIN chapters c ON c.bookId = b.id AND c.sourceKey = b.lastChapterKey
    $PROGRESS_JOINS
"""

private const val CHAPTER_SUMMARIES = """
    SELECT c.id, c.name, c.position, c.pageCount, c.sourceVersion, $PAGE_PROGRESS_COLUMNS
    FROM chapters c $PROGRESS_JOINS
    WHERE c.bookId = :bookId
"""

@Dao
internal interface LibraryDao {
    @Query("$BOOK_SUMMARIES ORDER BY b.lastReadAt DESC, b.indexedAt DESC, b.name")
    fun observeBooks(): Flow<List<BookSummaryRow>>

    @Transaction
    @Query("SELECT * FROM bookshelves ORDER BY name, id")
    fun observeBookshelves(): Flow<List<Bookshelf>>

    @Query("SELECT id FROM bookshelves")
    suspend fun bookshelfIds(): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBookshelf(shelf: LibraryShelf): Long

    @Query("UPDATE OR IGNORE bookshelves SET name = :name WHERE id = :shelfId")
    suspend fun renameBookshelf(shelfId: Long, name: String): Int

    @Query("DELETE FROM bookshelves WHERE id = :shelfId")
    suspend fun deleteBookshelf(shelfId: Long)

    @Query("DELETE FROM bookshelf_books WHERE bookId = :bookId")
    suspend fun clearBookShelves(bookId: String)

    @Insert
    suspend fun putShelfBooks(books: List<LibraryShelfBook>)

    @Query("UPDATE books SET isFavorite = :isFavorite WHERE id = :bookId")
    suspend fun setFavorite(bookId: String, isFavorite: Boolean)

    @Query("$BOOK_SUMMARIES WHERE b.id = :bookId")
    suspend fun bookSummary(bookId: String): BookSummaryRow?

    @Query("SELECT * FROM books WHERE id = :bookId")
    suspend fun book(bookId: String): LibraryBook?

    @Query("SELECT * FROM books WHERE sourceKey = :sourceKey AND isArchive = :isArchive")
    suspend fun bookForSource(sourceKey: String, isArchive: Boolean): LibraryBook?

    @Query("$CHAPTER_SUMMARIES AND c.id = :chapterId")
    suspend fun chapterSummary(bookId: String, chapterId: String): ChapterSummaryRow?

    @Query("$CHAPTER_SUMMARIES AND c.position >= :start AND c.position < :end ORDER BY c.position")
    suspend fun chapterWindow(bookId: String, start: Int, end: Int): List<ChapterSummaryRow>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY position")
    suspend fun chapters(bookId: String): List<LibraryChapter>

    @Query("""
        SELECT id FROM chapters AS chapter WHERE bookId = :bookId
        AND NOT EXISTS(SELECT 1 FROM chapters AS other WHERE other.id = chapter.id AND other.bookId != :bookId)
    """)
    suspend fun unsharedChapterIds(bookId: String): List<String>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND id = :chapterId")
    suspend fun chapter(bookId: String, chapterId: String): LibraryChapter?

    @Query("SELECT id FROM chapters WHERE bookId = :bookId AND position = :position LIMIT 1")
    suspend fun chapterIdAt(bookId: String, position: Int): String?

    @Query("""
        SELECT c.* FROM chapters c
        LEFT JOIN reading_progress r ON r.bookId = c.bookId AND r.chapterKey = c.sourceKey
        WHERE c.bookId = :bookId AND (c.pageCount > 0 OR :canOpenUnindexed)
        ORDER BY c.sourceKey IS :lastChapterKey DESC, r.updatedAt DESC, c.position
        LIMIT 1
    """)
    suspend fun chapterToResume(bookId: String, lastChapterKey: String?, canOpenUnindexed: Boolean): LibraryChapter?

    @Query("SELECT * FROM pages WHERE bookId = :bookId AND chapterId = :chapterId ORDER BY position")
    suspend fun pages(bookId: String, chapterId: String): List<LibraryPage>

    @Query("""
        SELECT * FROM pages WHERE bookId = :bookId AND chapterId = :chapterId
        AND position >= :start AND position < :end ORDER BY position
    """)
    suspend fun pageWindow(bookId: String, chapterId: String, start: Int, end: Int): List<LibraryPage>

    @Query("SELECT position FROM pages WHERE bookId = :bookId AND chapterId = :chapterId AND sourceKey = :pageKey")
    suspend fun pagePosition(bookId: String, chapterId: String, pageKey: String): Int?

    @Query("SELECT EXISTS(SELECT 1 FROM pages WHERE bookId = :bookId AND id = :pageId)")
    suspend fun hasPage(bookId: String, pageId: String): Boolean

    @Query("""
        SELECT p.* FROM chapters c JOIN pages p ON p.bookId = c.bookId AND p.chapterId = c.id
        WHERE c.bookId = :bookId ORDER BY c.position, p.position LIMIT 1
    """)
    suspend fun firstPage(bookId: String): LibraryPage?

    @Query("SELECT * FROM reading_progress WHERE bookId = :bookId")
    suspend fun bookProgress(bookId: String): List<LibraryProgress>

    @Query("SELECT * FROM reading_progress WHERE bookId = :bookId AND chapterKey = :chapterKey")
    suspend fun chapterProgress(bookId: String, chapterKey: String): LibraryProgress?

    @Query("SELECT * FROM reading_progress WHERE chapterKey = :chapterKey ORDER BY updatedAt DESC LIMIT 1")
    suspend fun latestProgressForSource(chapterKey: String): LibraryProgress?

    @Query("SELECT MAX(lastReadAt) FROM books")
    suspend fun latestReadAt(): Long?

    @Upsert
    suspend fun putBook(book: LibraryBook)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBook(bookId: String)

    @Query("UPDATE books SET lastChapterKey = :chapterKey, lastReadAt = :readAt WHERE id = :bookId")
    suspend fun markRead(bookId: String, chapterKey: String, readAt: Long)

    @Insert
    suspend fun putChapters(chapters: List<LibraryChapter>)

    @Query("UPDATE chapters SET pageCount = :pageCount, sourceVersion = :sourceVersion WHERE bookId = :bookId AND id = :chapterId")
    suspend fun updateChapterIndex(bookId: String, chapterId: String, pageCount: Int, sourceVersion: String?)

    @Query("DELETE FROM chapters WHERE bookId = :bookId")
    suspend fun deleteChapters(bookId: String)

    @Insert
    suspend fun putPages(pages: List<LibraryPage>)

    @Query("DELETE FROM pages WHERE bookId = :bookId AND chapterId = :chapterId")
    suspend fun deletePages(bookId: String, chapterId: String)

    @Upsert
    suspend fun putProgress(progress: List<LibraryProgress>)

    @Upsert
    suspend fun putProgress(progress: LibraryProgress)
}

@Database(
    entities = [
        LibraryBook::class, LibraryChapter::class, LibraryPage::class, LibraryProgress::class,
        LibraryShelf::class, LibraryShelfBook::class,
    ],
    version = 3,
    exportSchema = true,
)
internal abstract class LibraryDatabase : RoomDatabase() {
    abstract fun library(): LibraryDao
}

internal val LIBRARY_MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN cover_remoteVersion TEXT")
        db.execSQL("ALTER TABLE chapters ADD COLUMN sourceVersion TEXT")
        db.execSQL("ALTER TABLE pages ADD COLUMN remoteVersion TEXT")
    }
}

internal val LIBRARY_MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN isFavorite INTEGER NOT NULL DEFAULT 0")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS bookshelves (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                name TEXT NOT NULL COLLATE NOCASE
            )
        """.trimIndent())
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_bookshelves_name ON bookshelves (name)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS bookshelf_books (
                shelfId INTEGER NOT NULL,
                bookId TEXT NOT NULL,
                PRIMARY KEY (shelfId, bookId),
                FOREIGN KEY (shelfId) REFERENCES bookshelves (id) ON DELETE CASCADE,
                FOREIGN KEY (bookId) REFERENCES books (id) ON DELETE CASCADE
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_bookshelf_books_bookId ON bookshelf_books (bookId)")
    }
}
