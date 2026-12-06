package com.purpleume.rtc.internal

/**
 * Whether the app is in the foreground, from activity start/stop callbacks. Pure logic, driven
 * from the main thread only (the Android side posts everything there); not thread-safe by design.
 *
 * The callbacks are registered when the first room connects, so activities started before that
 * are never seen starting. Instead of guessing how many there were, the started activities are
 * tracked by identity, and when none of the tracked ones is left, [visibleNow] (the process
 * importance) decides whether an activity we never saw is still on screen.
 */
internal class ForegroundTracker(
    /** The process has a visible activity right now (process importance). */
    private val visibleNow: () -> Boolean,
    /** Run after a delay on the main thread; returns a function that cancels it. */
    private val schedule: (delayMs: Long, block: () -> Unit) -> (() -> Unit),
    private val onChange: (foreground: Boolean) -> Unit,
) {
    private val started = ArrayList<Any>()
    private var cancelPending: (() -> Unit)? = null

    /** Started activities that were already on screen before tracking began. */
    private var untracked = false

    var foreground = true
        private set

    /** Tracking begins (late: activities may already be started). */
    fun begin() {
        foreground = visibleNow()
        untracked = foreground
    }

    fun activityStarted(activity: Any) {
        if (started.none { it === activity }) started.add(activity)
        cancelPending?.invoke()
        cancelPending = null
        set(true)
    }

    fun activityStopped(activity: Any) {
        started.removeAll { it === activity }
        if (started.isNotEmpty()) return
        cancelPending?.invoke()
        // An activity restart (rotation) stops and starts within milliseconds; that is not "background".
        cancelPending = schedule(BACKGROUND_DELAY_MS) {
            cancelPending = null
            if (started.isNotEmpty()) return@schedule
            if (untracked && visibleNow()) return@schedule // One we never saw start is still visible.
            untracked = false
            set(false)
        }
    }

    private fun set(value: Boolean) {
        if (foreground == value) return
        foreground = value
        onChange(value)
    }

    companion object {
        const val BACKGROUND_DELAY_MS = 700L
    }
}
