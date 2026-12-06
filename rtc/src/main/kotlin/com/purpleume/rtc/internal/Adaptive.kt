package com.purpleume.rtc.internal

import com.purpleume.rtc.AdaptiveStreamOptions
import com.purpleume.rtc.VideoQuality

/**
 * Adaptive stream (the Web SDK's `adaptive.ts`): derive, from the views a remote video track is
 * rendered into, whether anyone can see it and how large it is shown. This file only decides;
 * the room turns the decisions into subscription order and `subscriptionQuality` messages.
 */

/**
 * Watches views for adaptive stream. Views are `Any` here so the logic runs without Android.
 */
internal fun interface ViewWatcher {
    /**
     * Report whether at least [visibleRatio] of [view] is on screen, and its height in physical
     * pixels (`null` while unknown), each time either changes, from any thread. Returns what
     * stops the watching. Never throws; a view it cannot watch is never reported.
     */
    fun watch(view: Any, visibleRatio: Double, onChange: (visible: Boolean, heightPx: Int?) -> Unit): () -> Unit
}

/** What one watched view showed the last time it was reported. */
internal class ViewSight(val visible: Boolean, val heightPx: Int?)

/** What the watched views of one track call for. */
internal data class AdaptiveState(
    /** At least one view is on screen. */
    val visible: Boolean,
    /** Quality worth receiving for the size it is shown at. */
    val quality: VideoQuality,
)

/** [AdaptiveStreamOptions] with out-of-range values replaced by the defaults. */
internal class AdaptiveSettings(options: AdaptiveStreamOptions) {
    val lowMax: Int = options.lowMaxHeight.takeIf { it > 0 } ?: 240
    val mediumMax: Int = maxOf(options.mediumMaxHeight.takeIf { it > 0 } ?: 480, lowMax)
    val visibleRatio: Double = options.visibleRatio.takeIf { it > 0 && it.isFinite() }?.coerceAtMost(1.0) ?: 0.1
    val debounceMs: Long = options.debounceMs.takeIf { it >= 0 } ?: 200
}

/**
 * The state of one track from its watched views; `null` when none is watched (adaptive stream
 * then has no say). A view not reported yet counts as visible and of unknown size, so nothing is
 * held back on a guess.
 */
internal fun adaptiveState(views: Collection<ViewSight>, settings: AdaptiveSettings): AdaptiveState? {
    if (views.isEmpty()) return null
    var visible = false
    var tallest: Int? = 0
    for (v in views) {
        if (!v.visible) continue
        visible = true
        // One visible view of unknown size is enough to ask for everything.
        val h = v.heightPx
        tallest = if (h == null || tallest == null) null else maxOf(tallest, h)
    }
    if (!visible) return AdaptiveState(false, VideoQuality.LOW)
    val h = tallest ?: return AdaptiveState(true, VideoQuality.AUTO)
    val quality = when {
        h <= settings.lowMax -> VideoQuality.LOW
        h <= settings.mediumMax -> VideoQuality.MEDIUM
        else -> VideoQuality.AUTO
    }
    return AdaptiveState(true, quality)
}

private fun rank(q: VideoQuality) = when (q) {
    VideoQuality.LOW -> 0
    VideoQuality.MEDIUM -> 1
    VideoQuality.HIGH, VideoQuality.AUTO -> 2
}

/** The lower of two qualities. `HIGH` and `AUTO` select the same layer; the first argument wins a tie. */
internal fun lowerQuality(a: VideoQuality, b: VideoQuality): VideoQuality = if (rank(b) < rank(a)) b else a
