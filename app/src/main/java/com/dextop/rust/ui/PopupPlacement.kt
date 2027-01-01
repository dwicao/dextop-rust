package com.dextop.rust.ui

/** Placement result for a custom popup anchored to a view. */
data class PopupPlacement(
    val heightPx: Int,
    val showAbove: Boolean,
    val yOffsetPx: Int
)

/**
 * Chooses side + clamped height so a popup always fits on screen:
 * below when it fits there, else above when it fits there, else the
 * roomier side with height clamped to the available space (content
 * scrolls). [yOffsetPx] is relative to the anchor for
 * `PopupWindow.showAsDropDown(anchor, xOff, yOffsetPx)`.
 *
 * Pure math so placement can be unit-tested without views.
 */
fun computePopupPlacement(
    anchorTopPx: Int,
    anchorHeightPx: Int,
    screenHeightPx: Int,
    desiredHeightPx: Int,
    marginPx: Int,
    gapPx: Int
): PopupPlacement {
    val availBelow = screenHeightPx - (anchorTopPx + anchorHeightPx) - marginPx
    val availAbove = anchorTopPx - marginPx
    return when {
        desiredHeightPx <= availBelow ->
            PopupPlacement(desiredHeightPx, false, gapPx)
        desiredHeightPx <= availAbove ->
            PopupPlacement(desiredHeightPx, true, -(anchorHeightPx + desiredHeightPx + gapPx))
        availAbove >= availBelow && availAbove > 0 ->
            PopupPlacement(availAbove, true, -(anchorHeightPx + availAbove + gapPx))
        else ->
            PopupPlacement(availBelow.coerceAtLeast(0), false, gapPx)
    }
}
