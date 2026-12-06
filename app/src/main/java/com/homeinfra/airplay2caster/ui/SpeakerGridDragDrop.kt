package com.homeinfra.airplay2caster.ui

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp

/**
 * Coordinates long-press drag-and-drop reordering for a [LazyVerticalGrid] in both
 * 1-column list mode and 2..5-column grid mode, including edge auto-scrolling.
 */
@Stable
internal class SpeakerGridDragDropState(
    val gridState: LazyGridState,
    private val autoScrollThresholdPx: Float,
    private val maxAutoScrollStepPx: Float,
    var horizontalContentPaddingPx: Float,
    var onMove: (fromId: String, toId: String) -> Unit,
    var onDragStart: () -> Unit,
    var onDragEnd: () -> Unit
) {
    var draggingKey by mutableStateOf<String?>(null)
        private set

    private var draggingItemInitialOffset by mutableStateOf(IntOffset.Zero)
    private var draggedDistance by mutableStateOf(Offset.Zero)

    val isDragging: Boolean
        get() = draggingKey != null

    fun onDragStart(pointerOffset: Offset, validSpeakerIds: Set<String>): Boolean {
        val layoutInfo = gridState.layoutInfo
        val contentX = pointerOffset.x - horizontalContentPaddingPx
        val contentY = pointerOffset.y - layoutInfo.beforeContentPadding
        val hitItem = layoutInfo.visibleItemsInfo.firstOrNull { item ->
            val key = item.key as? String ?: return@firstOrNull false
            key in validSpeakerIds &&
                contentX >= item.offset.x &&
                contentX <= item.offset.x + item.size.width &&
                contentY >= item.offset.y &&
                contentY <= item.offset.y + item.size.height
        } ?: return false

        val hitKey = hitItem.key as? String ?: return false
        draggingKey = hitKey
        draggingItemInitialOffset = hitItem.offset
        draggedDistance = Offset.Zero
        onDragStart()
        return true
    }

    fun onDrag(dragAmount: Offset, validSpeakerIds: Set<String>) {
        if (draggingKey == null) return
        draggedDistance += dragAmount
        checkForSwap(validSpeakerIds)
    }

    fun onDragEndOrCancel() {
        if (draggingKey != null) {
            onDragEnd()
        }
        draggingKey = null
        draggingItemInitialOffset = IntOffset.Zero
        draggedDistance = Offset.Zero
    }

    fun visualOffsetFor(key: String): Offset {
        if (key != draggingKey) return Offset.Zero
        val currentItem = findVisibleItem(key) ?: return Offset.Zero
        return Offset(
            x = draggingItemInitialOffset.x + draggedDistance.x - currentItem.offset.x,
            y = draggingItemInitialOffset.y + draggedDistance.y - currentItem.offset.y
        )
    }

    internal fun checkForSwap(validSpeakerIds: Set<String>): Boolean {
        val key = draggingKey ?: return false
        val currentItem = findVisibleItem(key) ?: return false
        val centerX = draggingItemInitialOffset.x + draggedDistance.x + currentItem.size.width / 2f
        val centerY = draggingItemInitialOffset.y + draggedDistance.y + currentItem.size.height / 2f

        val target = gridState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            val candidateKey = item.key as? String ?: return@firstOrNull false
            candidateKey != key &&
                candidateKey in validSpeakerIds &&
                centerX >= item.offset.x &&
                centerX <= item.offset.x + item.size.width &&
                centerY >= item.offset.y &&
                centerY <= item.offset.y + item.size.height
        } ?: return false

        val targetKey = target.key as? String ?: return false
        val anchorIndex = gridState.firstVisibleItemIndex
        val anchorScrollOffset = gridState.firstVisibleItemScrollOffset
        onMove(key, targetKey)
        if (currentItem.index == anchorIndex || target.index == anchorIndex) {
            gridState.requestScrollToItem(anchorIndex, anchorScrollOffset)
        }
        return true
    }

    internal fun autoScrollDeltaPx(): Float {
        val key = draggingKey ?: return 0f
        val currentItem = findVisibleItem(key) ?: return 0f
        val layoutInfo = gridState.layoutInfo
        val itemTop = draggingItemInitialOffset.y + draggedDistance.y
        val itemBottom = itemTop + currentItem.size.height
        val topBoundary = layoutInfo.viewportStartOffset + autoScrollThresholdPx
        val bottomBoundary = layoutInfo.viewportEndOffset - autoScrollThresholdPx

        return when {
            itemTop < topBoundary -> {
                val ratio = ((topBoundary - itemTop) / autoScrollThresholdPx).coerceIn(0f, 1f)
                -maxAutoScrollStepPx * ratio
            }
            itemBottom > bottomBoundary -> {
                val ratio = ((itemBottom - bottomBoundary) / autoScrollThresholdPx).coerceIn(0f, 1f)
                maxAutoScrollStepPx * ratio
            }
            else -> 0f
        }
    }

    private fun findVisibleItem(key: String): LazyGridItemInfo? =
        gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
}

@Composable
internal fun rememberSpeakerGridDragDropState(
    gridState: LazyGridState,
    horizontalContentPaddingPx: Float,
    validSpeakerIds: Set<String>,
    onMove: (fromId: String, toId: String) -> Unit,
    onDragStart: () -> Unit,
    onDragEnd: () -> Unit
): SpeakerGridDragDropState {
    val density = LocalDensity.current
    val thresholdPx = with(density) { 72.dp.toPx() }
    val maxStepPx = with(density) { 14.dp.toPx() }

    val state = remember(gridState) {
        SpeakerGridDragDropState(
            gridState = gridState,
            autoScrollThresholdPx = thresholdPx,
            maxAutoScrollStepPx = maxStepPx,
            horizontalContentPaddingPx = horizontalContentPaddingPx,
            onMove = onMove,
            onDragStart = onDragStart,
            onDragEnd = onDragEnd
        )
    }
    state.horizontalContentPaddingPx = horizontalContentPaddingPx
    state.onMove = onMove
    state.onDragStart = onDragStart
    state.onDragEnd = onDragEnd

    val currentValidIds by rememberUpdatedState(validSpeakerIds)

    LaunchedEffect(state.isDragging) {
        if (!state.isDragging) return@LaunchedEffect
        while (state.isDragging) {
            withFrameMillis { }
            val delta = state.autoScrollDeltaPx()
            if (delta != 0f) {
                val consumed = state.gridState.scrollBy(delta)
                if (consumed != 0f) {
                    state.checkForSwap(currentValidIds)
                }
            }
        }
    }

    return state
}
