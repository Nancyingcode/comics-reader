package io.github.kai.reader

import kotlin.math.roundToLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderLayoutTest {
    @Test
    fun picoLandscapeWindowFitsEverySourceRowInsideAPortraitReadingArea() {
        val pages = listOf(
            ReaderPage("portrait", "portrait.jpg", 800, 1200),
            ReaderPage("spread", "spread.png", 1600, 800),
            ReaderPage("scroll", "scroll.webp", 320, 64_000),
        )
        val layout = ReaderLayout(pages, 1922, 1082, fitFullPage = true)

        assertEquals(pages.size, layout.stripCount)
        pages.forEachIndexed { index, page ->
            val strip = layout.strip(index)
            val fitted = checkNotNull(strip.fittedPage)
            assertEquals(page, strip.page)
            assertEquals(0, strip.sourceTop)
            assertEquals(page.height, strip.sourceBottom)
            assertEquals(fitted.heightPx, strip.heightPx)
            assertEquals(strip.heightPx, strip.itemHeightPx)
        }
        val portrait = checkNotNull(layout.strip(0).fittedPage)
        assertEquals(721, portrait.widthPx)
        assertEquals(1082, portrait.heightPx)
        val spread = checkNotNull(layout.strip(1).fittedPage)
        assertEquals(1082 * 0.75, spread.widthPx.toDouble(), 0.5)
        assertEquals(406, spread.heightPx)
        assertEquals((portrait.heightPx + spread.heightPx).toLong(), layout.scrollablePx)
        assertEquals(layout.atStrip(2, 0), layout.atStrip(1, spread.heightPx))
        assertEquals(0.5, layout.atStrip(1, 0).progress, 0.0)
        val scroll = checkNotNull(layout.strip(2).fittedPage)
        assertEquals(5, scroll.widthPx)
        assertEquals(1082, scroll.heightPx)
    }

    @Test
    fun picoPortraitWindowFitsWidePagesToTheAvailableWidth() {
        val page = ReaderPage("spread", "spread.png", 1600, 800)
        val layout = ReaderLayout(listOf(page), 1082, 1922, fitFullPage = true)
        val fitted = checkNotNull(layout.strip(0).fittedPage)

        assertEquals(1082, fitted.widthPx)
        assertEquals(541, fitted.heightPx)
        assertEquals(1922, layout.strip(0).itemHeightPx)
        assertEquals(0L, layout.scrollablePx)
    }

    @Test
    fun picoControllerAndSliderLandOnWholePagesIncludingTheChapterEnds() {
        val pages = listOf(1200, 64_000, 400).mapIndexed { index, height ->
            ReaderPage("page-$index", "$index.png", 800, height)
        }
        val layout = ReaderLayout(pages, 1922, 1082, fitFullPage = true)
        val first = layout.atStrip(0, 0)
        val middle = layout.atStrip(1, 0)
        val last = layout.atStrip(2, 0)

        assertEquals(2164L, layout.scrollablePx)
        assertEquals(ReadingAnchor(pages[1].id, 0.0), middle.anchor)
        assertEquals(first, layout.stepReading(first, -1, true))
        assertEquals(middle, layout.stepReading(first, 1, true))
        assertEquals(last, layout.stepReading(middle, 1, true))
        assertEquals(last, layout.stepReading(last, 1, true))
        assertEquals(middle, layout.stepReading(last, -1, true))
        assertEquals(first, layout.atProgress(0.0))
        assertEquals(first, layout.atProgress(0.20))
        assertEquals(middle, layout.atProgress(0.30))
        assertEquals(middle, layout.atProgress(0.70))
        assertEquals(last, layout.atProgress(0.80))
        assertEquals(last, layout.atProgress(1.0))
    }

    @Test
    fun picoRestoresAnOldAnchorAndExpandsTheSamePageToWindowWidthWithControls() {
        val pages = (1..3).map { ReaderPage("page-$it", "$it.png", 800, 1600) }
        val fullscreen = ReaderLayout(pages, 1922, 1082, fitFullPage = true)
        val withControls = ReaderLayout(pages, 1922, 840)
        val reopened = fullscreen.restoreViewport(null, ReadingAnchor(pages[1].id, 0.75))

        assertEquals(fullscreen.atStrip(1, 0), reopened)
        assertEquals(ReadingAnchor(pages[1].id, 0.0), reopened.anchor)
        val resized = withControls.restoreViewport(reopened, null)
        assertEquals(reopened.anchor, resized.anchor)
        val strips = (0 until withControls.stripCount).map(withControls::strip).filter { it.page == pages[1] }
        assertTrue(strips.all { it.fittedPage == null })
        assertEquals(3844, strips.sumOf { it.heightPx })
        assertEquals(reopened, fullscreen.restoreViewport(resized, null))
        assertEquals(withControls.atProgress(1.0), withControls.restoreViewport(fullscreen.atProgress(1.0), null))
    }

    @Test
    fun picoPlaybackKeepsItsOffsetWhenTheNextPageFinishesLoading() {
        val current = ReaderPage("current", "1.jpg", 720, 1280)
        val next = ReaderPage("next", "2.jpg", 0, 0)
        for ((width, height) in listOf(1082 to 1922, 1922 to 1082)) {
            val estimate = next.copy(width = width, height = height)
            val before = ReaderLayout(listOf(current, estimate), width, height, fitFullPage = true)
            val measured = next.copy(width = 720, height = 360)
            val after = ReaderLayout(listOf(current, measured), width, height, fitFullPage = true)
            val offset = (height * 950L / ReaderPlaybackSpeed.Quadruple.intervalMs).toInt()
            val playing = before.atStrip(0, offset)

            val previousSizes = mapOf(current.id to current)
            val appliedSizes = previousSizes + (next.id to measured)
            assertTrue(playing.anchor.canKeepPageOffset(true, previousSizes, appliedSizes))
            assertFalse(playing.anchor.canKeepPageOffset(false, previousSizes, appliedSizes))
            assertEquals(playing, after.atStrip(0, offset))
            assertEquals(playing, after.restoreViewport(playing, null))
        }
    }

    @Test
    fun picoOpeningPreservesAnExplicitChapterEnd() {
        val chapterEnd = ReadingAnchor("last", 1.0)
        assertEquals(chapterEnd, chapterEnd.forReaderOpening(fitFullPage = true))
    }

    @Test
    fun picoRemapsTheFractionWhenTheVisiblePageChangesHeight() {
        val current = ReaderPage("current", "1.jpg", 720, 1280)
        val next = ReaderPage("next", "2.jpg", 720, 1280)
        val before = ReaderLayout(listOf(current, next), 1082, 1922, fitFullPage = true)
        val measured = listOf(current.copy(height = 480), next)
        val after = ReaderLayout(measured, 1082, 1922, fitFullPage = true)
        val playing = before.atStrip(0, 961)

        assertFalse(playing.anchor.canKeepPageOffset(true, emptyMap(), mapOf(current.id to measured.first())))
        assertEquals(after.atStrip(0, 361), after.atAnchor(playing.anchor))
    }

    @Test
    fun controllerTurnsAtPageBoundariesWithoutSkippingLongImages() {
        val pages = listOf(600, 2800, 300).mapIndexed { index, height ->
            ReaderPage("page-$index", "$index.png", 1000, height)
        }
        val layout = ReaderLayout(pages, 1000, 1000)
        val start = layout.atProgress(0.0)
        val second = layout.stepReading(start, 1, true)
        assertEquals(ReadingAnchor("page-1", 0.0), second.anchor)
        val middle = layout.stepReading(second, 1, true)
        assertEquals(layout.atAnchor(ReadingAnchor("page-1", 1000.0 / 2800)), middle)
        val nearEnd = layout.stepReading(middle, 1, true)
        val end = layout.stepReading(nearEnd, 1, true)
        assertEquals(layout.atProgress(1.0), end)
        assertEquals(end, layout.stepReading(end, 1, true))
        assertEquals(second, layout.stepReading(middle, -1, true))
        assertEquals(start, layout.stepReading(second, -1, true))
        assertEquals(start, layout.stepReading(start, -1, true))
    }

    @Test
    fun controllerSmallStepsUseTheViewportAndClampToTheChapter() {
        val layout = ReaderLayout(listOf(ReaderPage("long", "long.png", 900, 1600)), 900, 600)
        val start = layout.atProgress(0.0)
        val next = layout.stepReading(start, 1, false)
        assertEquals(layout.atAnchor(ReadingAnchor("long", 100.0 / 1600)), next)
        assertEquals(start, layout.stepReading(next, -1, false))
        val end = layout.atProgress(1.0)
        assertEquals(end, layout.stepReading(end, 1, false))
    }

    @Test
    fun measuringRemotePagesPreservesAnInteriorAnchorAndAnExplicitChapterEnd() {
        val estimated = (1..42).map { ReaderPage("page-$it", "$it.png", 960, 1600) }
        val original = ReaderLayout(estimated, 960, 1600)
        val pages = estimated.toMutableList().apply {
            this[0] = first().copy(height = 3500)
            this[41] = last().copy(height = 8200)
        }
        val measured = ReaderLayout(pages, 960, 1600)
        val interior = original.atAnchor(ReadingAnchor("page-18", 0.375))
        val restored = measured.restoreViewport(interior, null)
        assertEquals(interior.anchor, restored.anchor)
        val end = measured.restoreViewport(original.atProgress(1.0), null)
        assertEquals(measured.atProgress(1.0), end)
        assertEquals("page-42", end.anchor.pageId)
    }

    @Test
    fun resizingTheViewportPreservesTheReadingAnchorAndTheChapterEnd() {
        val page = ReaderPage("long", "long.png", width = 1000, height = 4500)
        val fullscreen = ReaderLayout(listOf(page), 1000, 1600)
        val withControls = ReaderLayout(listOf(page), 1000, 1360)
        val interior = fullscreen.atAnchor(ReadingAnchor(page.id, 0.375))

        assertEquals(interior.anchor, withControls.restoreViewport(interior, null).anchor)
        val resizedEnd = withControls.restoreViewport(fullscreen.atProgress(1.0), null)
        assertEquals(withControls.atProgress(1.0), resizedEnd)
        assertEquals(fullscreen.atProgress(1.0), fullscreen.restoreViewport(resizedEnd, null))
    }

    @Test
    fun measuringANeighborKeepsTheVisibleStripsIdentities() {
        val estimated = ReaderPage("neighbor", "1.png", 960, 1600)
        val visible = ReaderPage("visible", "2.png", 960, 3800)
        val initial = ReaderLayout(listOf(estimated, visible), 960, 1600)
        val updated = ReaderLayout(listOf(estimated.copy(height = 4500), visible), 960, 1600)
        val previous = initial.atAnchor(ReadingAnchor(visible.id, 0.375))
        val current = updated.restoreViewport(previous, null)

        assertNotEquals(previous.stripIndex, current.stripIndex)
        assertEquals(initial.strip(previous.stripIndex), updated.strip(current.stripIndex))
        assertEquals(initial.stripKey(previous.stripIndex), updated.stripKey(current.stripIndex))
        assertEquals(updated.stripCount, (0 until updated.stripCount).map(updated::stripKey).toSet().size)
    }

    @Test
    fun stripsCoverAllSourceRowsAndProjectToTheExactPageHeight() {
        val page = ReaderPage("odd", "odd.webp", width = 3001, height = 20_803)
        val width = 1080
        val layout = ReaderLayout(listOf(page), width, 1799)
        val strips = (0 until layout.stripCount).map(layout::strip)

        assertTrue(strips.size > 1)
        assertEquals(0, strips.first().sourceTop)
        assertEquals(page.height, strips.last().sourceBottom)
        strips.zipWithNext().forEach { (current, next) ->
            assertEquals(current.sourceBottom, next.sourceTop)
        }
        strips.forEach { strip ->
            assertTrue(strip.heightPx > 0)
            val sample = boundedImageSampleSize(page.width, strip.sourceBottom - strip.sourceTop, width)
            assertEquals(0, strip.sourceTop % sample)
        }
        val projectedHeight = (page.height.toDouble() * width / page.width).roundToLong()
        assertEquals(projectedHeight, strips.sumOf { it.heightPx }.toLong())
    }

    @Test
    fun aSubpixelTailRemainsPartOfTheLastVisibleStrip() {
        val page = ReaderPage("tail", "tail.png", width = 4000, height = 8001)
        val layout = ReaderLayout(listOf(page), 1000, 1000)

        assertEquals(2, layout.stripCount)
        assertEquals(4000, layout.strip(1).sourceTop)
        assertEquals(page.height, layout.strip(1).sourceBottom)
        assertEquals(1000, layout.strip(1).heightPx)
    }

    @Test
    fun webpStripStartsAreEvenAtFullResolution() {
        val page = ReaderPage("webp", "long.webp", width = 800, height = 5001)
        val layout = ReaderLayout(listOf(page), 800, 733)
        val strips = (0 until layout.stripCount).map(layout::strip)

        assertTrue(strips.size > 1)
        assertTrue(strips.all { it.sourceTop % 2 == 0 })
        assertEquals(page.height, strips.last().sourceBottom)
    }

    @Test
    fun mixedPageHeightsMapProgressToTheRightPageAndTheChapterBottom() {
        val pages = (1..42).map { number ->
            ReaderPage("page-$number", "$number.jpg", width = 1000, height = 730 + number * 31)
        }
        val viewportHeight = 670
        val layout = ReaderLayout(pages, 1000, viewportHeight)
        val totalHeight = pages.sumOf { it.height }.toLong()
        val page18 = pages[17]
        val page18Offset = pages.take(17).sumOf { it.height } + 123

        val target = layout.atProgress(page18Offset.toDouble() / layout.scrollablePx)
        assertEquals(totalHeight - viewportHeight, layout.scrollablePx)
        assertEquals(18, target.pageNumber)
        assertEquals(page18.id, target.anchor.pageId)
        assertEquals(123.0 / page18.height, target.anchor.fraction, 0.0)
        assertEquals(target, layout.atStrip(target.stripIndex, target.offsetPx))

        val end = layout.atProgress(1.0)
        assertEquals(42, end.pageNumber)
        assertEquals(1.0, end.progress, 0.0)
        assertEquals((pages.last().height - viewportHeight).toDouble() / pages.last().height, end.anchor.fraction, 0.0)
    }

    @Test
    fun aSingleLongImageRestoresItsAnchorAfterRotation() {
        val page = ReaderPage("long", "long.png", width = 1234, height = 20_125)
        val portrait = ReaderLayout(listOf(page), 1080, 2200)
        val landscape = ReaderLayout(listOf(page), 2200, 1080)

        val target = portrait.atProgress(0.63)
        val reopened = portrait.atAnchor(target.anchor)
        val rotated = landscape.atAnchor(target.anchor)
        assertEquals(target, reopened)
        assertEquals(page.id, rotated.anchor.pageId)
        val sourceRowDrift = (rotated.anchor.fraction - target.anchor.fraction) * page.height
        assertEquals(0.0, sourceRowDrift, 1.0)
        assertEquals(rotated, landscape.atStrip(rotated.stripIndex, rotated.offsetPx))
    }

    @Test
    fun seekPreviewUsesTheVisiblePartOfALongPage() {
        val page = ReaderPage("long", "long.png", width = 1000, height = 8000)
        val layout = ReaderLayout(listOf(page), 1000, 1200)
        val first = checkNotNull(layout.progressPreview(layout.atProgress(0.20)).region).rows(page.height)
        val second = checkNotNull(layout.progressPreview(layout.atProgress(0.80)).region).rows(page.height)
        val end = checkNotNull(layout.progressPreview(layout.atProgress(1.0)).region).rows(page.height)

        assertTrue(first.first >= 1360 && first.last < 2560)
        assertTrue(second.first >= 5440 && second.last < 6640)
        assertEquals(6800 until 8000, end)
    }

    @Test
    fun chapterEndPreviewIncludesAShortLastPageWhenTheTopAnchorIsEarlier() {
        val first = ReaderPage("first", "1.png", width = 1000, height = 1700)
        val last = ReaderPage("last", "2.png", width = 1000, height = 230)
        val layout = ReaderLayout(listOf(first, last), 1000, 1000)
        val end = layout.atProgress(1.0)

        assertEquals(first.id, end.anchor.pageId)
        val preview = layout.progressPreview(end)
        assertEquals(last.id, preview.page.id)
        assertEquals(2, preview.pageNumber)
        assertNull(preview.region)
    }

    @Test
    fun regularSeekPreviewReusesThePageThumbnailAcrossOffsets() {
        val pages = (1..4).map { ReaderPage("page-$it", "$it.png", width = 1000, height = 1500) }
        val layout = ReaderLayout(pages, 1000, 1200)
        val early = layout.atAnchor(ReadingAnchor("page-2", 0.1))
        val late = layout.atAnchor(ReadingAnchor("page-2", 0.65))

        assertEquals(layout.progressPreview(early), layout.progressPreview(late))
        assertNull(layout.progressPreview(early).region)
    }

    @Test
    fun anchorsSurvivePageReorderingAndShortChaptersDoNotScroll() {
        val first = ReaderPage("first", "1.png", width = 1000, height = 1000)
        val second = ReaderPage("second", "2.png", width = 1000, height = 1000)
        val reordered = ReaderLayout(listOf(second, first), 1000, 500)
        val anchor = ReadingAnchor(first.id, 0.25)
        assertEquals(2, reordered.atAnchor(anchor).pageNumber)
        assertEquals(anchor, reordered.atAnchor(anchor).anchor)
        assertEquals(second.id, reordered.atAnchor(ReadingAnchor("missing", 0.5)).anchor.pageId)

        val short = ReaderLayout(listOf(first), 100, 500)
        assertEquals(0L, short.scrollablePx)
        assertEquals(short.atProgress(0.0), short.atProgress(1.0))
    }

    @Test
    fun wholePagePreviewsStayLocalToTheViewportAndRespectSourceBudgets() {
        val jpeg = ReaderPage("jpeg", "long.jpg", width = 960, height = 64_800, isBaselineJpeg = true)
        val smallPng = ReaderPage("small-png", "thin.png", width = 200, height = 8000)
        val shortPage = ReaderPage("short", "regular.jpg", width = 960, height = 1200)
        val bigPng = ReaderPage("big-png", "large.png", width = 960, height = 64_800)
        val bigJpeg = ReaderPage("big-jpeg", "too-large.jpg", width = 960, height = 90_000, isBaselineJpeg = true)
        val layout = ReaderLayout(listOf(jpeg, smallPng, shortPage, bigPng, bigJpeg), 960, 1500)
        val firstStrips = (0 until layout.stripCount).groupBy { layout.strip(it).page.id }.mapValues { it.value.first() }
        val nearSmallPng = firstStrips.getValue(smallPng.id)
        val nearBigPng = firstStrips.getValue(bigPng.id)
        val nearBigJpeg = firstStrips.getValue(bigJpeg.id)

        assertEquals(listOf(smallPng, jpeg), layout.previewPages(nearSmallPng, nearSmallPng))
        assertTrue(layout.previewPages(nearBigPng, nearBigJpeg).isEmpty())
        assertTrue(layout.strip(nearBigPng).keepRecentBitmap)
        assertTrue(layout.strip(nearBigJpeg).keepRecentBitmap)
    }

    @Test
    fun previewStripsShareFractionalEdgesEvenWithOnlyOnePreviewRow() {
        val page = ReaderPage("thin", "thin.png", width = 200, height = 8001)
        val layout = ReaderLayout(listOf(page), 960, 1500)
        val slices = (0 until layout.stripCount).map { layout.strip(it).previewSlice(previewHeight = 1) }

        assertTrue(slices.size > 1)
        assertTrue(slices.all { it.firstRow == 0 && it.rowCount == 1 && it.visibleRows > 0 })
        slices.zipWithNext().forEach { (current, next) ->
            assertEquals(current.topWithinSlice + current.visibleRows, next.topWithinSlice, 1e-12)
        }
        assertEquals(0.0, slices.first().topWithinSlice, 0.0)
        val last = slices.last()
        assertEquals(1.0, last.topWithinSlice + last.visibleRows, 1e-12)
    }
}
