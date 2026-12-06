package com.purpleume.rtc.android

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import com.purpleume.rtc.internal.ViewWatcher

/**
 * Watches the renderers of remote video for adaptive stream: how much of each is on screen
 * (clipped by its parents, scroll containers included) and how high it is, checked at every
 * frame the window draws and at every layout. Only changes are reported.
 */
internal object AndroidViewWatcher : ViewWatcher {
    private val main = Handler(Looper.getMainLooper())

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching(block) else main.post { runCatching(block) }
    }

    override fun watch(view: Any, visibleRatio: Double, onChange: (visible: Boolean, heightPx: Int?) -> Unit): () -> Unit {
        val v = view as? View ?: return {}
        val watch = ViewWatch(v, visibleRatio, onChange)
        onMain { watch.start() }
        return { onMain { watch.stop() } }
    }
}

/** One view being watched. Main thread only. */
private class ViewWatch(
    private val view: View,
    private val ratio: Double,
    private val onChange: (visible: Boolean, heightPx: Int?) -> Unit,
) : ViewTreeObserver.OnPreDrawListener, ViewTreeObserver.OnGlobalLayoutListener, View.OnAttachStateChangeListener {
    private val rect = Rect()
    private var observer: ViewTreeObserver? = null
    private var stopped = false
    private var reported = false
    private var lastVisible = false
    private var lastHeight: Int? = null

    fun start() {
        if (stopped) return
        view.addOnAttachStateChangeListener(this)
        if (view.isAttachedToWindow) listen()
        check()
    }

    fun stop() {
        stopped = true
        view.removeOnAttachStateChangeListener(this)
        unlisten()
    }

    private fun listen() {
        unlisten()
        val o = view.viewTreeObserver
        o.addOnPreDrawListener(this)
        o.addOnGlobalLayoutListener(this)
        observer = o
    }

    private fun unlisten() {
        val registered = observer ?: return
        observer = null
        // A detached view's observer is merged into the window's on attach; remove from the live one.
        val o = registered.takeIf { it.isAlive } ?: view.viewTreeObserver
        if (!o.isAlive) return
        o.removeOnPreDrawListener(this)
        o.removeOnGlobalLayoutListener(this)
    }

    override fun onPreDraw(): Boolean {
        check()
        return true
    }

    override fun onGlobalLayout() = check()

    override fun onViewAttachedToWindow(v: View) {
        listen()
        check()
    }

    override fun onViewDetachedFromWindow(v: View) {
        unlisten()
        report(false, view.height.takeIf { it > 0 })
    }

    private fun check() {
        if (stopped) return
        // Not measured yet: saying "hidden" now would ask for the low layer on a guess.
        if (!view.isLaidOut) return
        val w = view.width
        val h = view.height
        val visible = view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE &&
            w > 0 && h > 0 && view.getGlobalVisibleRect(rect) &&
            rect.width().toLong() * rect.height() >= ratio * w.toLong() * h
        report(visible, h.takeIf { it > 0 })
    }

    private fun report(visible: Boolean, height: Int?) {
        if (stopped) return
        if (reported && visible == lastVisible && height == lastHeight) return
        reported = true
        lastVisible = visible
        lastHeight = height
        onChange(visible, height)
    }
}
