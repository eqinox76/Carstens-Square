package dev.lelonio.square.ui.glass

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import dev.lelonio.square.ui.glass.backdrop.backdrops.layerBackdrop
import dev.lelonio.square.ui.glass.backdrop.backdrops.rememberLayerBackdrop
import kotlin.math.roundToInt

private const val SearchMorphDurationMs = 320
private val SearchMorphEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Always-expanded bottom navigation bar with a smooth morph into the search field.
 *
 * The tab bar stays at full width with all tabs visible while browsing, and morphs
 * between the 5-tab capsule and a compact return button beside the search input field
 * when search mode is active.
 */
@Composable
fun SquareBottomBar(
    searchMode: Boolean,
    tabsCount: Int,
    selectedTabIndex: Int,
    rowHeight: Dp,
    spacing: Dp,
    surfaceColor: Color,
    surfaceShape: Shape,
    surfaceModifier: Modifier,
    selectedTabIcon: @Composable () -> Unit,
    selectedTabTitle: @Composable () -> Unit,
    onSelectedTabClick: () -> Unit,
    searchIcon: @Composable () -> Unit,
    searchTitle: @Composable () -> Unit,
    tabs: @Composable () -> Unit,
    searchBarContent: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    val search = animateFloatAsState(
        targetValue = if (searchMode) 1f else 0f,
        animationSpec = tween(SearchMorphDurationMs, easing = SearchMorphEasing),
        label = "barSearchMorph",
    )
    val searchModeState = rememberUpdatedState(searchMode)
    val searchActive by remember { derivedStateOf { searchModeState.value || search.value > 0f } }
    val surfaceBackdrop = rememberLayerBackdrop()

    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            // 0: navigation glass surface.
            Box(
                Modifier
                    .layerBackdrop(surfaceBackdrop)
                    .background(surfaceColor, surfaceShape)
                    .clip(surfaceShape)
                    .then(surfaceModifier),
            )
            // 1: full-width tabs, clipped to the shrinking navigation capsule during search morph.
            Box(
                Modifier
                    .graphicsLayer { alpha = 1f - search.value }
                    .drawWithContent {
                        val s = search.value.coerceIn(0f, 1f)
                        if (s == 0f) {
                            drawContent()
                        } else {
                            val width = lerp(size.width, size.height, s)
                            val outline = Path().apply {
                                addRoundRect(RoundRect(0f, 0f, width, size.height, CornerRadius(size.height / 2f)))
                            }
                            clipPath(outline) { this@drawWithContent.drawContent() }
                        }
                    }
                    .then(
                        if (searchMode) {
                            Modifier
                                .clearAndSetSemantics {}
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            awaitPointerEvent(PointerEventPass.Initial)
                                                .changes.forEach { it.consume() }
                                        }
                                    }
                                }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                CompositionLocalProvider(
                    LocalLiquidBottomTabsSurfaceBackdrop provides surfaceBackdrop,
                ) {
                    tabs()
                }
            }
            // 2: left return button while searching.
            Box(
                Modifier
                    .graphicsLayer { alpha = search.value }
                    .then(
                        if (searchMode) {
                            Modifier.clickable(interactionSource = null, indication = null) {
                                onSelectedTabClick()
                            }
                        } else {
                            Modifier.clearAndSetSemantics {}
                        },
                    ),
            ) {
                if (searchActive) {
                    MorphTabContent(
                        icon = selectedTabIcon,
                        title = selectedTabTitle,
                        titleFraction = { 1f - search.value },
                    )
                }
            }
            // 3: search pill glass surface.
            Box(Modifier.graphicsLayer { alpha = search.value }) {
                if (searchActive) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .background(surfaceColor, surfaceShape)
                            .clip(surfaceShape)
                            .then(surfaceModifier),
                    )
                }
            }
            // 4: transitional search icon as the search tab detaches into the input pill.
            Box(
                Modifier
                    .graphicsLayer { alpha = search.value * (1f - search.value) }
                    .clearAndSetSemantics {},
            ) {
                if (searchActive) {
                    MorphTabContent(
                        icon = searchIcon,
                        title = searchTitle,
                        titleFraction = { 1f },
                    )
                }
            }
            // 5: search input field.
            Box(
                Modifier
                    .graphicsLayer { alpha = search.value }
                    .then(if (!searchMode) Modifier.clearAndSetSemantics {} else Modifier),
            ) {
                if (searchActive) {
                    searchBarContent(Modifier.fillMaxWidth().height(rowHeight))
                }
            }
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = rowHeight.roundToPx()
        val circle = height.coerceAtMost(width)
        val spacingPx = spacing.roundToPx()
        val s = search.value.coerceIn(0f, 1f)
        val count = tabsCount.coerceAtLeast(1)
        val inset = 4.dp.toPx()
        val tabWidth = (width - 2f * inset) / count
        val searchCenter = inset + tabWidth * (count - 0.5f)
        val navWidth = lerp(width.toFloat(), circle.toFloat(), s).roundToInt()
        val expandedSearchWidth = (width - circle - spacingPx).coerceAtLeast(circle)
        val searchWidth = lerp(circle.toFloat(), expandedSearchWidth.toFloat(), s).roundToInt()
        val searchX = lerp(searchCenter - circle / 2f, (width - expandedSearchWidth).toFloat(), s).roundToInt()
        val selectedX = lerp(
            inset + tabWidth * (selectedTabIndex.coerceIn(0, count - 1) + 0.5f) - circle / 2f,
            0f,
            s,
        ).roundToInt()

        val navSurface = children[0].measure(Constraints.fixed(navWidth, height))
        val tabsPlaceable = children[1].measure(Constraints.fixed(width, height))
        val selectedButton = children[2].measure(Constraints.fixed(circle, height))
        val searchSurface = children[3].measure(Constraints.fixed(searchWidth, height))
        val searchControl = children[4].measure(Constraints.fixed(circle, height))
        val field = children[5].measure(Constraints.fixed(searchWidth, height))

        layout(width, height) {
            navSurface.placeRelative(0, 0)
            tabsPlaceable.placeRelative(0, 0)
            selectedButton.placeRelative(selectedX, 0)
            searchSurface.placeRelative(searchX, 0)
            searchControl.placeRelative(searchX, 0)
            field.placeRelative(searchX, 0)
        }
    }
}

@Composable
private fun MorphTabContent(
    icon: @Composable () -> Unit,
    title: @Composable () -> Unit,
    titleFraction: () -> Float,
) {
    Layout(
        content = {
            Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) { icon() }
            Box(Modifier.graphicsLayer { alpha = titleFraction() }) { title() }
        },
    ) { children, constraints ->
        val iconPx = 26.dp.roundToPx()
        val iconPlaceable = children[0].measure(Constraints.fixed(iconPx, iconPx))
        val titlePlaceable = children[1].measure(Constraints(maxWidth = constraints.maxWidth))
        val gap = 2.dp.roundToPx()
        val fullTop = (constraints.maxHeight - iconPlaceable.height - gap - titlePlaceable.height) / 2f
        val top = lerp((constraints.maxHeight - iconPlaceable.height) / 2f, fullTop, titleFraction()).roundToInt()
        layout(constraints.maxWidth, constraints.maxHeight) {
            iconPlaceable.placeRelative((constraints.maxWidth - iconPlaceable.width) / 2, top)
            titlePlaceable.placeRelative((constraints.maxWidth - titlePlaceable.width) / 2, top + iconPlaceable.height + gap)
        }
    }
}
