package com.imaging.capability.ui.panel

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs

internal data class MediaItem(val id: Long, val uri: Uri, val name: String, val isRaw: Boolean)

/** Only edit the symmetric difference of two successive ranges. Never toggle an item twice. */
internal class SelectionRange<T>(
    private val start: Int, private val key: (Int) -> T, private val selection: MutableMap<T, Boolean>,
) {
    private var cursor = start
    private val prior = mutableMapOf<T, Boolean>()
    val adding = !selection.containsKey(key(start))
    var count = 0
        private set

    init { paint(start) }

    private fun set(id: T, selected: Boolean) {
        if (selected) selection[id] = true else selection.remove(id)
    }

    private fun paint(index: Int) {
        val id = key(index)
        prior.putIfAbsent(id, selection.containsKey(id))
        if (prior[id] != adding) count++
        set(id, adding)
    }

    fun move(to: Int): Boolean {
        if (to == cursor) return false
        val step = if (to > cursor) 1 else -1
        while (cursor != to) {
            if (abs(cursor + step - start) < abs(cursor - start)) {
                val old = key(cursor)
                if (prior[old] != adding) count--
                set(old, prior.getValue(old))
                cursor += step
            } else {
                cursor += step
                paint(cursor)
            }
        }
        return true
    }

    fun cancel() = prior.forEach { (id, old) -> set(id, old) }

    /**
     * Save-time only: undo this range's touched keys on a detached copy of the current keys.
     * [prior] is a sparse delta, so neither drag movement nor commit pays for the full selection.
     * The live map is only read and is never mutated by this reconstruction.
     */
    fun committedKeys(currentKeys: Collection<T>): List<T> {
        val restored = HashSet<T>(currentKeys.size)
        restored.addAll(currentKeys)
        prior.forEach { (id, old) -> if (old) restored.add(id) else restored.remove(id) }
        return restored.toList()
    }
}

/** Active drags contain a provisional preview; persist the pre-drag membership instead. */
internal fun <T> savedSelectionKeys(selected: Map<T, Boolean>, active: SelectionRange<T>?): List<T> =
    if (active == null) selected.keys.toList() else active.committedKeys(selected.keys)

/**
 * Keep "what you see is what you deliver" when the album switches to the RAW-only filter: every
 * selected key that is not in [rawUris] is removed and the number of removed items is returned.
 * Pure Kotlin (works for any key type, including Uri in production and String in JVM tests).
 * Filter changes are rare, so collecting stale keys before removing them is safe even when
 * [selected] is a Compose SnapshotStateMap.
 */
internal fun <T> pruneSelectionForRawFilter(selected: MutableMap<T, Boolean>, rawUris: Set<T>): Int {
    if (selected.isEmpty()) return 0
    val stale = ArrayList<T>()
    for (key in selected.keys) {
        if (key !in rawUris) stale.add(key)
    }
    if (stale.isEmpty()) return 0
    var removed = 0
    for (key in stale) {
        if (selected.remove(key) != null) removed++
    }
    return removed
}

/** Low-pass pointer tracking shared by all lifting/rebounding gallery cells. */
internal class GalleryDrag(
    val grid: LazyGridState,
    val items: List<MediaItem>,
    val selected: MutableMap<Uri, Boolean>,
    val view: View,
    val image: (Long) -> Bitmap? = { null },
) {
    var range by mutableStateOf<SelectionRange<Uri>?>(null)
        private set
    var pointer by mutableStateOf(Offset.Zero)
    var adding by mutableStateOf(false)
    var count by mutableIntStateOf(0)

    /**
     * Per-cell spring state. Every cell the finger sweeps through gets its own pose; released
     * cells keep rippling home after the finger has moved on or lifted.
     */
    val cellMotion = GalleryCellMotionController()

    /**
     * Snapshot-observable mirror of the moving cells only. Each frame writes just the entries
     * whose pose changed and removes ids that reached Rest, so settled cells read nothing.
     */
    val cellPoses = mutableStateMapOf<Long, CellMotionPose>()

    private var lastHaptic = 0L

    internal val feedbackSettling: Boolean
        get() = range == null && cellMotion.hasRunningAnimations

    /** Pose to apply to the graphicsLayer of [id]; Rest for every settled or unrelated cell. */
    fun poseFor(id: Long): CellMotionPose = cellPoses[id] ?: CellMotionPose.Rest

    fun hit(pos: Offset, clamp: Boolean): Int? {
        val layout = grid.layoutInfo
        // LazyGrid item offsets exclude content padding. When clamping at the bottom edge, aim
        // half a pixel above the last available pixel: the final row ends exactly at
        // localY == viewport - beforePadding - afterPadding, which failed the half-open
        // `localY < offset.y + height` test and made edge auto-scroll stop on the previous row.
        val localY = if (clamp) {
            val maxLocal = maxOf(0f, (layout.viewportSize.height - layout.beforeContentPadding -
                layout.afterContentPadding).toFloat() - 0.5f)
            (pos.y - layout.beforeContentPadding).coerceIn(0f, maxLocal)
        } else pos.y - layout.beforeContentPadding
        val item = layout.visibleItemsInfo.firstOrNull {
            val x = pos.x - it.offset.x
            x >= 0 && x < it.size.width && localY >= it.offset.y && localY < it.offset.y + it.size.height
        } ?: return null
        return item.index.takeIf { items.getOrNull(it)?.id == item.key }
    }

    fun start(index: Int, pos: Offset, held: Boolean, uptimeMillis: Long = SystemClock.uptimeMillis()) {
        pointer = pos
        val density = view.resources.displayMetrics.density
        cellMotion.begin(
            items[index].id,
            pos.x / density,
            pos.y / density,
            uptimeMillis,
            ValueAnimator.areAnimatorsEnabled(),
        )
        publishCellPoses()
        val drag = SelectionRange(index, { items[it].uri }, selected)
        adding = drag.adding
        count = 1
        range = drag
        view.performHapticFeedback(if (held) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.GESTURE_START)
        lastHaptic = SystemClock.uptimeMillis()
    }

    /**
     * [pointerSample] is false only for the auto-scroll re-hit: that tick reuses the held pointer
     * and must not inject a synthetic zero-velocity sample into the time-based feel. The tick
     * throttling is deliberately much slower there (140 ms instead of 55 ms) so holding a finger
     * still at the edge cannot produce a continuous haptic buzz.
     */
    fun move(pos: Offset, uptimeMillis: Long = SystemClock.uptimeMillis(), pointerSample: Boolean = true) {
        val drag = range ?: return
        if (pointerSample) pointer = pos
        val density = view.resources.displayMetrics.density
        val hoveredIndex = hit(pos, true)
        val hoveredId = hoveredIndex?.let { items[it].id }
        cellMotion.move(
            hoveredId,
            pos.x / density,
            pos.y / density,
            uptimeMillis,
            pointerSample,
            ValueAnimator.areAnimatorsEnabled(),
        )
        publishCellPoses()
        val index = hoveredIndex ?: return
        if (!drag.move(index) || count == drag.count) return
        count = drag.count
        val now = SystemClock.uptimeMillis()
        if (now - lastHaptic >= selectionTickIntervalMs(pointerSample)) {
            lastHaptic = now
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                else HapticFeedbackConstants.CLOCK_TICK,
            )
        }
    }

    fun finish(commit: Boolean) {
        val drag = range ?: return
        if (!commit) drag.cancel()
        else if (drag.count > 1) view.performHapticFeedback(HapticFeedbackConstants.GESTURE_END)
        range = null
        // Both commit and cancel keep the instantaneous cell positions/velocities and let every
        // lifted cell spring smoothly home. Cancellation gets no extra outward fling velocity.
        cellMotion.end(SystemClock.uptimeMillis(), commit, ValueAnimator.areAnimatorsEnabled())
        publishCellPoses()
    }

    /**
     * Safe external cancellation for filter switches (All <-> RAW). Restores the pre-drag
     * membership, drops the provisional range and releases every lifted/rebounding cell to Rest
     * immediately so no stale pose can bleed into the new item set.
     */
    fun cancelActiveDrag() {
        val drag = range
        if (drag != null) {
            drag.cancel()
            range = null
        }
        cellMotion.clear()
        cellPoses.clear()
        count = 0
        adding = false
        lastHaptic = 0L
    }

    /** Keys that should survive state save: never the provisional drag preview. */
    fun committedKeys(): List<Uri> = savedSelectionKeys(selected, range)

    /** Called by the headless GalleryDragEffect frame loop while active and during rebound. */
    internal fun advanceFeedback(uptimeMillis: Long) {
        if (range == null && !cellMotion.hasRunningAnimations) return
        cellMotion.advance(uptimeMillis, ValueAnimator.areAnimatorsEnabled())
        publishCellPoses()
    }

    /** Only changed moving cells are written; settled ids are removed from the observable map. */
    private fun publishCellPoses() {
        val motionCells = cellMotion.cells
        val active = motionCells.entries.iterator()
        while (active.hasNext()) {
            val entry = active.next()
            val id = entry.key
            val pose = entry.value.toPose()
            if (pose == CellMotionPose.Rest) {
                if (cellPoses.containsKey(id)) cellPoses.remove(id)
            } else if (cellPoses[id] != pose) {
                cellPoses[id] = pose
            }
        }
        if (cellPoses.isNotEmpty()) {
            val keys = cellPoses.keys.iterator()
            while (keys.hasNext()) {
                if (!motionCells.containsKey(keys.next())) keys.remove()
            }
        }
    }
}

internal const val POINTER_TICK_INTERVAL_MS = 55L
internal const val AUTO_SCROLL_TICK_INTERVAL_MS = 140L

/** Active finger movement keeps the crisp 55 ms cadence; synthetic edge ticks slow to 140 ms. */
internal fun selectionTickIntervalMs(pointerSample: Boolean): Long =
    if (pointerSample) POINTER_TICK_INTERVAL_MS else AUTO_SCROLL_TICK_INTERVAL_MS

internal enum class RangeDragIntent { HorizontalSelection, VerticalScroll }

internal const val RANGE_HORIZONTAL_DOMINANCE = 1.5f

/**
 * Decide who owns a pointer that has just crossed touch slop. Pure logic, no selection state:
 * a horizontal-dominant swipe always starts a range drag, even from zero selected items, while
 * anything else returns [RangeDragIntent.VerticalScroll] so LazyVerticalGrid scrolls natively.
 */
internal fun classifyRangeDragIntent(deltaX: Float, deltaY: Float, touchSlop: Float): RangeDragIntent? {
    if (deltaX * deltaX + deltaY * deltaY <= touchSlop * touchSlop) return null
    return if (abs(deltaX) > abs(deltaY) * RANGE_HORIZONTAL_DOMINANCE) {
        RangeDragIntent.HorizontalSelection
    } else {
        RangeDragIntent.VerticalScroll
    }
}

/**
 * Multi-select range drag. Real system gesture insets plus a 24 dp minimum protect both side
 * edges. A horizontal-dominant movement past touch slop starts selecting immediately even with
 * no prior selection; a vertical-dominant one returns at once and leaves the event to the grid.
 * Holding still until the long-press timeout lifts the anchor cell and allows free-direction
 * dragging. While the finger stays on the grid, edge auto-scroll is driven by the frame loop
 * below with the same held pointer.
 */
internal fun Modifier.galleryRange(
    drag: GalleryDrag,
    systemEdgeLeftPx: Float = 0f,
    systemEdgeRightPx: Float = 0f,
) = pointerInput(drag, systemEdgeLeftPx, systemEdgeRightPx) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val gestureInsets = drag.view.rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures())
        val systemLeftPx = gestureInsets?.left?.toFloat() ?: 0f
        val systemRightPx = gestureInsets?.right?.toFloat() ?: 0f
        // Explicit px parameters win when larger; root insets are the automatic fallback.
        val minEdge = 24.dp.toPx()
        val leftEdge = maxOf(minEdge, maxOf(systemEdgeLeftPx, systemLeftPx))
        val rightEdge = maxOf(minEdge, maxOf(systemEdgeRightPx, systemRightPx))
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (down.isConsumed || down.position.x < leftEdge || down.position.x > size.width - rightEdge ||
            drag.grid.isScrollInProgress) return@awaitEachGesture
        // Ignore touches inside the floating top/bottom bar padding zones so dragging top-bar
        // controls (close, 全部|RAW, gallery, file) never flashes 1 frame of multi-select on
        // thumbnails scrolling underneath.
        val layoutInfo = drag.grid.layoutInfo
        if (down.position.y < layoutInfo.beforeContentPadding ||
            down.position.y > size.height - layoutInfo.afterContentPadding) return@awaitEachGesture
        val anchor = drag.hit(down.position, false) ?: return@awaitEachGesture
        var current = down
        val horizontal: Boolean? = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var accepted = false
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (change.id != down.id || !change.pressed || change.isConsumed) break
                current = change
                val delta = change.position - down.position
                if (delta.getDistance() > slop) {
                    accepted = classifyRangeDragIntent(delta.x, delta.y, slop) ==
                        RangeDragIntent.HorizontalSelection
                    break
                }
            }
            accepted
        }
        if (horizontal == false) return@awaitEachGesture
        if (horizontal == true) current.consume()
        drag.start(anchor, down.position, held = horizontal == null, uptimeMillis = down.uptimeMillis)
        var commit = false
        try {
            drag.move(current.position, current.uptimeMillis)
            while (true) {
                val c = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                // A different pointer, a consumed event, or a non-up release cancels the range.
                if (c.id != down.id || c.isConsumed) break
                if (c.changedToUpIgnoreConsumed()) {
                    // Genuine unconsumed lift-off: include its final coordinate before committing.
                    drag.move(c.position, c.uptimeMillis)
                    c.consume()
                    commit = true
                    break
                }
                if (!c.pressed) break
                c.consume()
                drag.move(c.position, c.uptimeMillis)
            }
        } finally {
            drag.finish(commit)
        }
    }
}

/**
 * Headless frame driver for gallery range selection. It emits no UI at all: the old 78 dp floating
 * finger thumbnail and its badge are gone, and the photo cells themselves carry the pose through
 * [GalleryDrag.cellPoses]. It only advances cell physics while a drag is live or while released
 * cells still have rebound ripples, and handles vertical edge auto-scroll during the drag.
 */
@Composable
internal fun GalleryDragEffect(drag: GalleryDrag) {
    val density = LocalDensity.current.density
    val active = drag.range != null
    val rebounding = !active && drag.cellPoses.isNotEmpty()
    LaunchedEffect(drag, active, rebounding) {
        if (active) {
            var last = withFrameNanos { it }
            while (drag.range != null) {
                val now = withFrameNanos { it }
                val dt = ((now - last) * 1e-9f).coerceIn(0f, .04f)
                last = now
                val uptimeMillis = SystemClock.uptimeMillis()
                drag.advanceFeedback(uptimeMillis)
                val info = drag.grid.layoutInfo
                val y = drag.pointer.y
                val band = 48f * density
                val direction = when {
                    y < info.beforeContentPadding + band -> (y - info.beforeContentPadding - band) / band
                    y > info.viewportSize.height - info.afterContentPadding - band ->
                        (y - info.viewportSize.height + info.afterContentPadding + band) / band
                    else -> 0f
                }.coerceIn(-1f, 1f)
                if (direction != 0f) {
                    // Always re-hit after asking the grid to scroll, even when scrollBy returns 0
                    // (already at the end or the layout for the last scroll has not been measured
                    // until this frame). Checking only the scroll result left the selection one row
                    // short at the bottom edge and could lag by a frame while scrolling.
                    drag.grid.scrollBy(direction * abs(direction) * density * 780f * dt)
                    drag.move(drag.pointer, uptimeMillis, pointerSample = false)
                }
            }
        }
        // Keep requesting frames only while some released cell still has visible rebound motion.
        while (drag.cellMotion.hasRunningAnimations) {
            withFrameNanos { }
            drag.advanceFeedback(SystemClock.uptimeMillis())
        }
    }
}

/** Backwards-compatible call site inside the gallery Box; now a pure side-effect driver. */
@Composable
internal fun BoxScope.GalleryLift(drag: GalleryDrag) {
    GalleryDragEffect(drag)
}
