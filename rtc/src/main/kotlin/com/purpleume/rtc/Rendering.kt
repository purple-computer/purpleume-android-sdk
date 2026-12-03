package com.purpleume.rtc

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import com.purpleume.rtc.android.RtcEngine
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch

/**
 * Process-wide WebRTC resources of the SDK.
 *
 * The SDK keeps one EGL context and one `PeerConnectionFactory` for the whole process. They
 * are created on first use and live until [release]; rooms and renderers share them.
 */
object PurpleumeRtc {
    private val initialised: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap())

    /** The shared EGL context, for initialising renderers or capturers of your own. */
    val eglContext: EglBase.Context get() = RtcEngine.egl().eglBaseContext

    /**
     * Initialise a renderer with the shared EGL context. [Track.attach] does this for you; call
     * it yourself only to configure the renderer (mirror, scaling) before the first attach.
     * Safe to call more than once. Call `renderer.release()` when the view goes away.
     */
    fun initRenderer(renderer: SurfaceViewRenderer) {
        synchronized(initialised) {
            if (!initialised.add(renderer)) return
        }
        try {
            renderer.init(eglContext, null)
        } catch (_: IllegalStateException) {
            // Already initialised by the application.
        }
    }

    /** See [initRenderer]. */
    fun initRenderer(renderer: TextureViewRenderer) = renderer.init(eglContext)

    /** Forget a renderer you released, so that a later attach initialises it again. */
    fun forgetRenderer(renderer: SurfaceViewRenderer) {
        synchronized(initialised) { initialised.remove(renderer) }
    }

    /**
     * Free the EGL context and the factory. Call only when every room is disconnected and every
     * renderer is released (for example from a test, or when the feature is torn down for good);
     * most apps never call it. The next [Room.connect] creates them again.
     */
    fun release() {
        synchronized(initialised) { initialised.clear() }
        RtcEngine.release()
    }
}

/**
 * A video renderer backed by a `TextureView`.
 *
 * Unlike `SurfaceViewRenderer` it is drawn through the view hierarchy, so view effects apply
 * to the video: this is the renderer on which `autoBlur` shows a real blur (Android 12+).
 * It also animates, clips and overlaps like any other view. It costs one extra GPU copy per
 * frame; prefer `SurfaceViewRenderer` for a full-screen video where that matters.
 */
class TextureViewRenderer @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TextureView(context, attrs), VideoSink, TextureView.SurfaceTextureListener {

    private val renderer = EglRenderer("PurpleumeTextureRenderer")
    private var initialised = false

    init {
        surfaceTextureListener = this
    }

    /** Initialise with an EGL context ([PurpleumeRtc.eglContext]). No-op when already initialised. */
    @Synchronized
    fun init(eglContext: EglBase.Context) {
        if (initialised) return
        initialised = true
        renderer.init(eglContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        surfaceTexture?.let { renderer.createEglSurface(it) }
        if (width > 0 && height > 0) renderer.setLayoutAspectRatio(width / height.toFloat())
    }

    /** Free the renderer's GL resources. Call when the view is destroyed. */
    @Synchronized
    fun release() {
        if (!initialised) return
        initialised = false
        renderer.release()
    }

    /** Mirror the picture horizontally (front-camera self-view). */
    fun setMirror(mirror: Boolean) = renderer.setMirror(mirror)

    /** Show a black frame until the next video frame arrives. */
    fun clearImage() {
        if (initialised) renderer.clearImage()
    }

    override fun onFrame(frame: VideoFrame) {
        if (initialised) renderer.onFrame(frame)
    }

    private fun drawBlack() {
        val buffer = JavaI420Buffer.allocate(2, 2)
        for (i in 0 until buffer.dataY.capacity()) buffer.dataY.put(i, 16)
        for (i in 0 until buffer.dataU.capacity()) buffer.dataU.put(i, 128.toByte())
        for (i in 0 until buffer.dataV.capacity()) buffer.dataV.put(i, 128.toByte())
        val frame = VideoFrame(buffer, 0, System.nanoTime())
        renderer.onFrame(frame)
        frame.release()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialised) {
            renderer.createEglSurface(surface)
            // A TextureView is transparent until its first frame. Start black, so that a track that
            // is already withheld (the placeholder was asked for before this surface existed) is
            // covered rather than see-through. A frame, not clearImage(): that one jumps the render
            // thread's queue, so it would run before the surface above exists and do nothing.
            drawBlack()
            if (height > 0) renderer.setLayoutAspectRatio(width / height.toFloat())
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialised && height > 0) renderer.setLayoutAspectRatio(width / height.toFloat())
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (initialised) {
            // The EGL surface must be gone before the SurfaceTexture is released.
            val done = CountDownLatch(1)
            renderer.releaseEglSurface { done.countDown() }
            runCatching { done.await(1, java.util.concurrent.TimeUnit.SECONDS) }
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
}
