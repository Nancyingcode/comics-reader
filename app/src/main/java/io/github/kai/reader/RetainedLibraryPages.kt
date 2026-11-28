package io.github.kai.reader

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout

@Composable
internal fun <T : Enum<T>> RetainedLibraryPages(
    pages: List<T>,
    selectedPage: () -> T,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    Layout(
        modifier = modifier,
        content = {
            pages.forEach { page ->
                key(page) {
                    Box(Modifier.fillMaxSize().graphicsLayer()) { content(page) }
                }
            }
        },
    ) { children, constraints ->
        val measured = children.map { it.measure(constraints) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            // Selection only changes placement, so visited lists keep their composition and layers.
            // Unplaced pages are excluded from drawing, hit testing, and accessibility.
            measured.getOrNull(pages.indexOf(selectedPage()))?.place(0, 0)
        }
    }
}

@Composable
internal fun StopScrollWhenHidden(state: ScrollableState, isActive: () -> Boolean) {
    LaunchedEffect(state, isActive) {
        snapshotFlow(isActive).collect { active ->
            // A retained list can otherwise continue flinging after the user leaves its page.
            if (!active && state.isScrollInProgress) state.stopScroll(MutatePriority.PreventUserInput)
        }
    }
}
