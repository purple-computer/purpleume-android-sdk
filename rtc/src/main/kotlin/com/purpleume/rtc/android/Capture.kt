package com.purpleume.rtc.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import com.purpleume.rtc.CameraFacing
import com.purpleume.rtc.CameraOptions
import com.purpleume.rtc.MicrophoneOptions
import com.purpleume.rtc.PurpleumeErrorCode
import com.purpleume.rtc.PurpleumeException
import com.purpleume.rtc.ScreenCaptureService
import com.purpleume.rtc.ScreenOptions
import com.purpleume.rtc.err
import com.purpleume.rtc.internal.CameraControl
import com.purpleume.rtc.internal.MediaCapture
import com.purpleume.rtc.internal.MediaHandle
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** How long publishing a camera waits for its first frame to learn the real size. */
private const val FIRST_FRAME_TIMEOUT_MS = 2_000L

/** The SDK checks permissions and reports them as errors; asking the user is the application's job. */
internal fun hasPermission(context: Context, permission: String): Boolean =
    context.checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

private class CameraMedia(
    track: VideoTrack,
    private val source: VideoSource,
    private val capturer: CameraVideoCapturer,
    private val helper: SurfaceTextureHelper,
    private val enumerator: Camera2Enumerator,
    private var facing: CameraFacing,
    /** The size of the first frame, as displayed (rotation applied): what the layers are made from. */
    width: Int,
    height: Int,
    /** The size asked of the camera, used again when capture restarts. */
    private val captureWidth: Int,
    private val captureHeight: Int,
    private val fps: Int,
) : NativeMedia(track, width, height), CameraControl {
    private val videoTrack = track
    private var capturing = true
    private var released = false

    /** Lost before anyone listened: told to the first listener. */
    private var lostUnreported = false

    override var onEnded: (() -> Unit)?
        get() = super.onEnded
        set(value) {
            val tell = synchronized(this) {
                super.onEnded = value
                (value != null && lostUnreported).also { if (it) lostUnreported = false }
            }
            if (tell) value?.invoke()
        }

    /** The camera failed or was taken by another app while capturing: the publication ends. */
    fun lost() {
        val tell = synchronized(this) {
            if (released || !capturing) return
            super.onEnded.also { if (it == null) lostUnreported = true }
        }
        tell?.invoke()
    }

    override suspend fun switchCamera(): CameraFacing {
        if (enumerator.deviceNames.size < 2) throw err(PurpleumeErrorCode.DEVICE_NOT_FOUND, "this device has a single camera")
        val front = suspendCancellableCoroutine { cont ->
            capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                    if (cont.isActive) cont.resume(isFrontCamera)
                }

                override fun onCameraSwitchError(error: String?) {
                    if (cont.isActive) cont.resumeWithException(err(PurpleumeErrorCode.DEVICE_IN_USE, "the camera could not be switched"))
                }
            })
        }
        facing = if (front) CameraFacing.FRONT else CameraFacing.BACK
        return facing
    }

    @Synchronized
    override fun pause() {
        if (released || !capturing) return
        capturing = false
        runCatching { capturer.stopCapture() }
    }

    @Synchronized
    override fun resume() {
        if (released || capturing) return
        capturing = true
        runCatching { capturer.startCapture(captureWidth, captureHeight, fps) }
    }

    @Synchronized
    override fun release() {
        if (released) return
        released = true
        runCatching { capturer.stopCapture() }
        runCatching { capturer.dispose() }
        runCatching { helper.dispose() }
        runCatching { videoTrack.dispose() }
        runCatching { source.dispose() }
    }
}

private class DisposableMedia(track: MediaStreamTrack, width: Int, height: Int, private val dispose: () -> Unit) :
    NativeMedia(track, width, height) {
    private var released = false

    @Synchronized
    override fun release() {
        if (released) return
        released = true
        dispose()
    }
}

internal class AndroidCapture(private val context: Context) : MediaCapture {

    override suspend fun camera(options: CameraOptions): MediaHandle {
        if (!hasPermission(context, Manifest.permission.CAMERA)) {
            throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "the CAMERA permission is not granted")
        }
        val enumerator = Camera2Enumerator(context)
        val names = try {
            enumerator.deviceNames.toList()
        } catch (e: Exception) {
            throw err(PurpleumeErrorCode.DEVICE_NOT_FOUND, "cameras cannot be listed", e)
        }
        val wantFront = options.facing == CameraFacing.FRONT
        val name = if (options.deviceId != null) {
            names.firstOrNull { it == options.deviceId }
        } else {
            // Fall back to any camera: a device with only a back camera still publishes.
            names.firstOrNull { enumerator.isFrontFacing(it) == wantFront } ?: names.firstOrNull()
        } ?: throw err(PurpleumeErrorCode.DEVICE_NOT_FOUND, "no camera matches the request")

        val factory = RtcEngine.factory(context)
        var media: CameraMedia? = null
        // The camera failed or was taken (by another app, or by a second capture) while it was
        // still opening, before there is a media to report it on.
        val lostWhileOpening = AtomicBoolean(false)
        val events = object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(error: String?) {
                media?.lost() ?: lostWhileOpening.set(true)
            }

            override fun onCameraDisconnected() {
                media?.lost() ?: lostWhileOpening.set(true)
            }

            override fun onCameraFreezed(error: String?) = Unit
            override fun onCameraOpening(cameraName: String?) = Unit
            override fun onFirstFrameAvailable() = Unit
            override fun onCameraClosed() = Unit
        }
        val capturer = enumerator.createCapturer(name, events)
            ?: throw err(PurpleumeErrorCode.DEVICE_NOT_FOUND, "the camera could not be opened")
        val source = factory.createVideoSource(false)
        val helper = SurfaceTextureHelper.create("PurpleumeCamera", RtcEngine.egl().eglBaseContext)
        try {
            capturer.initialize(helper, context, source.capturerObserver)
            capturer.startCapture(options.width, options.height, options.frameRate)
        } catch (e: Exception) {
            runCatching { capturer.dispose() }
            runCatching { helper.dispose() }
            runCatching { source.dispose() }
            throw err(PurpleumeErrorCode.DEVICE_IN_USE, "the camera could not be started (it may be in use)", e)
        }
        val track = factory.createVideoTrack("camera-" + UUID.randomUUID(), source)
        val facing = if (enumerator.isFrontFacing(name)) CameraFacing.FRONT else CameraFacing.BACK
        // The camera picks the nearest size it supports, and a phone held upright turns it: the
        // layers are sized from what the first frame shows, not from what was asked.
        val (w, h) = firstFrameSize(track) ?: (options.width to options.height)
        val made = CameraMedia(track, source, capturer, helper, enumerator, facing, w, h, options.width, options.height, options.frameRate)
        media = made
        if (lostWhileOpening.get()) {
            // Publishing a camera that sends no frames would show the others a black picture
            // and the user no error.
            made.release()
            throw err(PurpleumeErrorCode.DEVICE_IN_USE, "the camera was lost while it was starting (it may be in use)")
        }
        return made
    }

    /** Width and height of the first frame as displayed, or `null` when none comes in time. */
    private suspend fun firstFrameSize(track: VideoTrack): Pair<Int, Int>? {
        var sink: VideoSink? = null
        return try {
            withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val got = AtomicBoolean(false)
                    val s = VideoSink { frame ->
                        val size = frame.rotatedWidth to frame.rotatedHeight
                        // Frames come on the capture thread, one after another: resume once.
                        if (size.first > 0 && size.second > 0 && got.compareAndSet(false, true)) cont.resume(size)
                    }
                    sink = s
                    track.addSink(s)
                }
            }
        } finally {
            sink?.let { runCatching { track.removeSink(it) } }
        }
    }

    override suspend fun microphone(options: MicrophoneOptions): MediaHandle {
        if (!hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "the RECORD_AUDIO permission is not granted")
        }
        val factory = RtcEngine.factory(context)
        val constraints = MediaConstraints().apply {
            fun flag(name: String, on: Boolean) = mandatory.add(MediaConstraints.KeyValuePair(name, on.toString()))
            flag("googEchoCancellation", options.echoCancellation)
            flag("googNoiseSuppression", options.noiseSuppression)
            flag("googAutoGainControl", options.autoGainControl)
            flag("googHighpassFilter", options.noiseSuppression)
        }
        val source: AudioSource = factory.createAudioSource(constraints)
        val track: AudioTrack = factory.createAudioTrack("microphone-" + UUID.randomUUID(), source)
        return DisposableMedia(track, 0, 0) {
            runCatching { track.dispose() }
            runCatching { source.dispose() }
        }
    }

    override suspend fun screen(permissionResult: Any, options: ScreenOptions): MediaHandle {
        val data = permissionResult as? Intent
            ?: throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "screen capture needs the result Intent of the consent dialog")
        // Android 10+ refuses getMediaProjection() unless a mediaProjection foreground service is
        // already running; Android 14+ additionally wants it started after the consent was given.
        try {
            ScreenCaptureService.start(context, options.notification)
        } catch (e: PurpleumeException) {
            throw e
        } catch (e: Exception) {
            throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "the screen-share foreground service could not be started", e)
        }

        val factory = RtcEngine.factory(context)
        val (width, height) = screenSize()
        lateinit var media: DisposableMedia
        val capturer = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {
            override fun onStop() {
                // The user ended sharing from the system UI (or the device locked on Android 15).
                media.onEnded?.invoke()
            }
        })
        val source = factory.createVideoSource(true)
        val helper = SurfaceTextureHelper.create("PurpleumeScreen", RtcEngine.egl().eglBaseContext)
        try {
            capturer.initialize(helper, context, source.capturerObserver)
            capturer.startCapture(width, height, options.frameRate)
        } catch (e: Exception) {
            runCatching { capturer.dispose() }
            runCatching { helper.dispose() }
            runCatching { source.dispose() }
            ScreenCaptureService.stop(context)
            // SecurityException: the consent token is stale or was already used (they are single-use on Android 14+).
            throw err(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, "screen capture was not allowed", e)
        }
        val track = factory.createVideoTrack("screen-" + UUID.randomUUID(), source)
        media = DisposableMedia(track, width, height) {
            runCatching { capturer.stopCapture() }
            runCatching { capturer.dispose() }
            runCatching { helper.dispose() }
            runCatching { track.dispose() }
            runCatching { source.dispose() }
            ScreenCaptureService.stop(context)
        }
        return media
    }

    /** Display size with the long side capped at 1920 and even dimensions (encoders want them). */
    private fun screenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        var w = metrics.widthPixels
        var h = metrics.heightPixels
        val long = maxOf(w, h)
        if (long > 1920) {
            w = w * 1920 / long
            h = h * 1920 / long
        }
        return (w and 1.inv()) to (h and 1.inv())
    }

    override fun wrap(track: Any): MediaHandle {
        val native = track as? MediaStreamTrack ?: throw err(PurpleumeErrorCode.INVALID_REQUEST, "publishTrack needs an org.webrtc.MediaStreamTrack")
        val ended = runCatching { native.state() == MediaStreamTrack.State.ENDED }.getOrDefault(true)
        if (ended) throw err(PurpleumeErrorCode.INVALID_REQUEST, "the track has ended")
        return NativeMedia(native)
    }
}
