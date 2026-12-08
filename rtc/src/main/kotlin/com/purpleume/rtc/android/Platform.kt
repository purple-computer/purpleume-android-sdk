package com.purpleume.rtc.android

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import android.view.View
import com.purpleume.rtc.AudioRouter
import com.purpleume.rtc.ConnectOptions
import com.purpleume.rtc.LogLevel
import com.purpleume.rtc.PurpleumeRtc
import com.purpleume.rtc.Room
import com.purpleume.rtc.RoomDeps
import com.purpleume.rtc.RoomForegroundService
import com.purpleume.rtc.RoomState
import com.purpleume.rtc.TextureViewRenderer
import com.purpleume.rtc.defaultEdgeChooser
import com.purpleume.rtc.internal.BlurMode
import com.purpleume.rtc.internal.Cover
import com.purpleume.rtc.internal.ForegroundTracker
import com.purpleume.rtc.internal.LogSink
import com.purpleume.rtc.internal.MediaHandle
import com.purpleume.rtc.internal.SignalSocket
import com.purpleume.rtc.internal.SocketFactory
import com.purpleume.rtc.internal.SocketListener
import com.purpleume.rtc.internal.ViewBinder
import com.purpleume.rtc.internal.blurModeFor
import com.purpleume.rtc.internal.treatmentFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "purpleume"

/** Blur radius in pixels: strong enough that shapes are not recognisable at call-tile sizes. */
private const val BLUR_RADIUS = 48f

internal val LogcatSink = LogSink { level, line ->
    when (level) {
        LogLevel.DEBUG -> Log.d(TAG, line)
        LogLevel.INFO -> Log.i(TAG, line)
        LogLevel.WARN -> Log.w(TAG, line)
        else -> Log.e(TAG, line)
    }
}

/** WebSocket transport over OkHttp. Failures and server closes both surface as `onClosed`. */
internal class OkHttpSockets(private val client: OkHttpClient) : SocketFactory {
    override fun open(url: String, listener: SocketListener): SignalSocket {
        val reported = AtomicBoolean(false)
        fun closed(code: Int, reason: String) {
            if (reported.compareAndSet(false, true)) listener.onClosed(code, reason)
        }
        // The URL carries no secret: the token travels in the `join` message only.
        val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()
            override fun onMessage(webSocket: WebSocket, text: String) = listener.onText(text)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                closed(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed(code, reason)

            // No close frame was seen: an abnormal closure in WebSocket terms.
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = closed(1006, "connection failed")
        })
        return object : SignalSocket {
            override fun send(text: String): Boolean = ws.send(text)
            override fun close(code: Int) {
                if (!ws.close(code, null)) ws.cancel()
            }
        }
    }
}

/** Binds tracks to `SurfaceViewRenderer` / [TextureViewRenderer] and hides flagged video. */
internal object AndroidViewBinder : ViewBinder {
    private val main = Handler(Looper.getMainLooper())

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) runCatching(block) else main.post { runCatching(block) }
    }

    private fun mode(view: Any) = blurModeFor(Build.VERSION.SDK_INT, view is TextureView)
    private fun sink(view: Any) = view as? VideoSink
    private fun video(track: MediaHandle) = track.native as? VideoTrack

    private fun effect(view: Any, on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31 && view is View) {
            view.setRenderEffect(if (on) RenderEffect.createBlurEffect(BLUR_RADIUS, BLUR_RADIUS, Shader.TileMode.CLAMP) else null)
        }
    }

    private fun clear(view: Any) {
        when (view) {
            is SurfaceViewRenderer -> view.clearImage()
            is TextureViewRenderer -> view.clearImage()
        }
    }

    override fun bind(track: MediaHandle, view: Any, cover: Cover) = onMain {
        when (view) {
            is SurfaceViewRenderer -> PurpleumeRtc.initRenderer(view)
            is TextureViewRenderer -> PurpleumeRtc.initRenderer(view)
        }
        val t = treatmentFor(cover, mode(view))
        // With the placeholder, the track is simply not rendered.
        if (t.rendering) sink(view)?.let { video(track)?.addSink(it) } else clear(view)
        if (t.effect) effect(view, true)
    }

    override fun unbind(track: MediaHandle, view: Any, cover: Cover) = onMain {
        if (treatmentFor(cover, mode(view)).effect) effect(view, false)
        // The native track may already be disposed with its PeerConnection.
        runCatching { sink(view)?.let { video(track)?.removeSink(it) } }
        clear(view)
    }

    override fun setCover(track: MediaHandle, view: Any, from: Cover, to: Cover) = onMain {
        val m = mode(view)
        val before = treatmentFor(from, m)
        val after = treatmentFor(to, m)
        if (before.effect != after.effect) effect(view, after.effect)
        if (before.rendering && !after.rendering) {
            runCatching { sink(view)?.let { video(track)?.removeSink(it) } }
            clear(view)
        } else if (!before.rendering && after.rendering) {
            runCatching { sink(view)?.let { video(track)?.addSink(it) } }
        }
    }
}

/** Reports a change of the default network (Wi-Fi to cellular and back). */
private class NetworkMonitor(context: Context, private val onChange: () -> Unit) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var last: Network? = null
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = last
            last = network
            // The first callback only tells us the network we are already on.
            if (previous != null && previous != network) onChange()
        }

        override fun onLost(network: Network) {
            // Keep `last`: the next onAvailable is then seen as a change.
        }
    }

    fun start() {
        registered = runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess
    }

    fun stop() {
        if (registered) runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }
}

/**
 * Foreground/background of the whole app, from activity callbacks (no androidx dependency).
 * Every piece of state lives on the main thread: callbacks arrive there, and [add] posts there.
 */
internal object AppLifecycle : Application.ActivityLifecycleCallbacks {
    interface Listener {
        fun onBackground()
        fun onForeground()
    }

    private val listeners = CopyOnWriteArraySet<Listener>()
    private val main = Handler(Looper.getMainLooper())
    private var registered = false

    private val tracker = ForegroundTracker(
        visibleNow = ::processVisible,
        schedule = { delayMs, block ->
            val r = Runnable(block)
            main.postDelayed(r, delayMs)
            ({ main.removeCallbacks(r) })
        },
        onChange = { foreground -> listeners.forEach { if (foreground) it.onForeground() else it.onBackground() } },
    )

    /** A visible activity, in front or not. A foreground service alone (125) is not visible. */
    private fun processVisible(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        runCatching { ActivityManager.getMyMemoryState(state) }
        return state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    fun add(context: Context, listener: Listener) {
        val app = context.applicationContext as? Application
        onMain {
            if (!registered) {
                registered = true
                tracker.begin()
                app?.registerActivityLifecycleCallbacks(this)
            }
            listeners.add(listener)
            if (!tracker.foreground) listener.onBackground()
        }
    }

    fun remove(listener: Listener) {
        // Through the main thread too, so that it cannot overtake an add() still in the queue.
        onMain { listeners.remove(listener) }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    override fun onActivityStarted(activity: Activity) = tracker.activityStarted(activity)
    override fun onActivityStopped(activity: Activity) = tracker.activityStopped(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** Wires a [Room] to the real device. */
internal object Platform {
    // One thread for the state of every room: rooms are cheap and the thread never blocks for long.
    private val dispatcher by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "purpleume-rtc").apply { isDaemon = true } }.asCoroutineDispatcher()
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            // Keepalive is the protocol's own `ping` message.
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun connect(context: Context, token: String, options: ConnectOptions): Room {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var roomRef = WeakReference<Room>(null)
        val lifecycle = object : AppLifecycle.Listener {
            override fun onBackground() {
                roomRef.get()?.onAppBackground()
            }

            override fun onForeground() {
                roomRef.get()?.onAppForeground()
            }
        }
        val network = NetworkMonitor(context) { roomRef.get()?.onNetworkChanged() }
        val audio = if (options.audio.manageAudio) AudioRouter(context, options.audio.defaultRoute) else null
        val cleaned = AtomicBoolean(false)
        val cleanup = {
            if (cleaned.compareAndSet(false, true)) {
                network.stop()
                AppLifecycle.remove(lifecycle)
                audio?.stop()
                scope.cancel()
            }
        }
        val deps = RoomDeps(
            scope = scope,
            sockets = OkHttpSockets(http),
            peers = { servers, events -> WebRtcPeer(RtcEngine.factory(context), servers, events) },
            capture = AndroidCapture(context),
            binder = AndroidViewBinder,
            now = System::currentTimeMillis,
            random = Math::random,
            logSink = LogcatSink,
            platform = "android/${Build.VERSION.SDK_INT}",
            keepsAliveInBackground = { RoomForegroundService.isRunning },
            onFinalized = cleanup,
            chooseEndpoints = { region, homeUrl, apiUrl, exclude, room -> defaultEdgeChooser.choose(region, homeUrl, apiUrl, exclude, room = room) },
            watcher = AndroidViewWatcher,
        )
        val room = Room.connectWith(token, options, deps)
        roomRef = WeakReference(room)
        room.audio = audio
        audio?.start()
        network.start()
        AppLifecycle.add(context, lifecycle)
        // The room may have ended while the monitors were being started.
        if (room.state.value == RoomState.DISCONNECTED) {
            cleaned.set(false)
            cleanup()
        }
        return room
    }
}
