package com.purpleume.rtc

import android.content.Intent
import android.view.View
import com.purpleume.rtc.internal.Cover
import com.purpleume.rtc.internal.MediaHandle
import com.purpleume.rtc.internal.ViewBinder
import com.purpleume.rtc.internal.coverFor
import org.webrtc.MediaStreamTrack
import org.webrtc.SurfaceViewRenderer

// ---------------------------------------------------------------------------
// Tracks and publications
// ---------------------------------------------------------------------------

/**
 * A playable media track: a local track you publish, or a remote track you are subscribed to.
 *
 * Video is rendered by attaching a renderer. Audio needs no attaching: remote audio plays
 * through the device's audio output as soon as it is subscribed (see [AudioRouter] for the route).
 */
class Track internal constructor(
    /** Server-assigned track id (`tr_...`). */
    val sid: String,
    val kind: TrackKind,
    val source: TrackSource,
    internal val handle: MediaHandle,
    private val binder: ViewBinder,
) {
    private val views = ArrayList<Any>()
    private var cover = Cover.NONE

    /** The underlying WebRTC track, for custom rendering or processing. Sinks you add yourself are neither blurred by `autoBlur` nor covered by the moderation placeholder. */
    val mediaStreamTrack: MediaStreamTrack? get() = handle.native as? MediaStreamTrack

    /** Renderers this track is currently attached to. */
    val attachedRenderers: List<View> get() = synchronized(this) { views.filterIsInstance<View>() }

    /**
     * Render the track into [renderer]. The SDK initialises the renderer with its shared EGL
     * context if you have not done so. Attaching the same renderer twice is a no-op. Never throws.
     * Call from the main thread. No-op for audio tracks.
     */
    fun attach(renderer: SurfaceViewRenderer): SurfaceViewRenderer {
        attachView(renderer)
        return renderer
    }

    /** Same as [attach] for the SDK's TextureView-based renderer (the one that can show a real blur). */
    fun attach(renderer: TextureViewRenderer): TextureViewRenderer {
        attachView(renderer)
        return renderer
    }

    /**
     * Stop rendering into [renderer], or into every attached renderer when `null`, and undo any
     * moderation blur or placeholder the SDK applied. Renderers are not released. Returns the
     * detached renderers.
     */
    fun detach(renderer: View? = null): List<View> = detachView(renderer).filterIsInstance<View>()

    internal fun attachView(view: Any) {
        if (kind != TrackKind.VIDEO) return
        synchronized(this) {
            if (views.any { it === view }) return
            views.add(view)
            try {
                binder.bind(handle, view, cover)
            } catch (_: Throwable) {
                // attach never throws.
            }
        }
    }

    internal fun detachView(view: Any?): List<Any> = synchronized(this) {
        val targets = if (view == null) views.toList() else views.filter { it === view }
        for (v in targets) {
            try {
                binder.unbind(handle, v, cover)
            } catch (_: Throwable) {
                // detach never throws.
            }
            views.removeAll { it === v }
        }
        targets
    }

    /** Blur, black out or uncover every attached view (and views attached later). */
    internal fun setCover(next: Cover) = synchronized(this) {
        val previous = cover
        if (previous == next) return
        cover = next
        for (v in views) runCatching { binder.setCover(handle, v, previous, next) }
    }

    internal val currentCover: Cover get() = synchronized(this) { cover }

    /** Hand the attached views to the track that replaces this one after a rejoin (same media, new sid). */
    internal fun releaseViews(): List<Any> = synchronized(this) {
        val out = views.toList()
        views.clear()
        if (cover != Cover.NONE) for (v in out) runCatching { binder.setCover(handle, v, cover, Cover.NONE) }
        out
    }

    /** Counterpart of [releaseViews]; the views are still bound to the same media. */
    internal fun adoptViews(carried: List<Any>) = synchronized(this) {
        for (v in carried) {
            if (views.any { it === v }) continue
            views.add(v)
            if (cover != Cover.NONE) runCatching { binder.setCover(handle, v, Cover.NONE, cover) }
        }
    }
}

/** A track a participant has announced to the room. */
abstract class TrackPublication internal constructor(
    /** Server-assigned track id (`tr_...`). Stable across a resumed reconnect. */
    val sid: String,
    val kind: TrackKind,
    val source: TrackSource,
) {
    /** True while the publisher (or the server, through the REST API) has muted the track. */
    @Volatile
    var muted: Boolean = false
        internal set

    /** Current moderation state of the track. */
    @Volatile
    var moderation: TrackModerationState = TrackModerationState.OFF
        internal set

    /**
     * The simulcast layers of a video track, lowest resolution first. `null` for audio and for
     * video sent as a single encoding.
     */
    @Volatile
    var layers: List<TrackLayer>? = null
        internal set

    /** Action in force while flagged. */
    @Volatile
    internal var moderationAction: ModerationAction? = null

    /** Fail mode a `trackModerationStatus` gave for this track while it is unavailable; `null` when the room's applies. */
    @Volatile
    internal var failMode: ModerationFailMode? = null

    /** The reason that came with [failMode], when the server gave one. */
    @Volatile
    internal var failReason: String? = null

    /** The playable track, when there is one. */
    abstract val track: Track?

    internal fun wantedCover(roomFailMode: ModerationFailMode): Cover = coverFor(kind, moderation, moderationAction, failMode, roomFailMode)
}

/** A track published by the local participant. Attach [track] for a self-view. */
class LocalTrackPublication internal constructor(
    sid: String,
    kind: TrackKind,
    source: TrackSource,
    override val track: Track,
) : TrackPublication(sid, kind, source)

internal interface SubscriptionHost {
    suspend fun subscribe(publication: RemoteTrackPublication): Track
    suspend fun unsubscribe(publication: RemoteTrackPublication)
    suspend fun setQuality(publication: RemoteTrackPublication, quality: VideoQuality)
    suspend fun setPriority(publication: RemoteTrackPublication, priority: Int)
}

/** A track published by a remote participant. */
class RemoteTrackPublication internal constructor(
    sid: String,
    kind: TrackKind,
    source: TrackSource,
    private val host: SubscriptionHost,
) : TrackPublication(sid, kind, source) {
    /** True when subscribed, or when a subscription is being established. */
    @Volatile
    var subscribed: Boolean = false
        internal set

    /** The remote track; set once `TrackSubscribed` has fired, until `TrackUnsubscribed`. */
    @Volatile
    override var track: Track? = null
        internal set

    /** Highest quality wanted for this subscription. Default [VideoQuality.AUTO]. */
    @Volatile
    var quality: VideoQuality = VideoQuality.AUTO
        internal set

    /**
     * True while the server has stopped sending this subscription because the downlink cannot
     * carry it. Show a placeholder; the subscription itself stays in place.
     */
    @Volatile
    var paused: Boolean = false
        internal set

    /**
     * Bandwidth priority among your video subscriptions: higher values are served first when
     * the downlink is short (screen shares always come first on the server). Default `0`.
     */
    @Volatile
    var priority: Int = 0
        internal set

    @Volatile
    internal var gone: PurpleumeException? = null

    /**
     * Start receiving the track. Returns the track once media can be attached; returns
     * immediately when already subscribed.
     *
     * @throws PurpleumeException `FORBIDDEN`, `NOT_CONNECTED`, `LIMIT_EXCEEDED`, `TIMEOUT`.
     */
    suspend fun subscribe(): Track = host.subscribe(this)

    /** Stop receiving the track and detach it from all renderers. No-op when not subscribed. */
    suspend fun unsubscribe() = host.unsubscribe(this)

    /**
     * Change the highest quality wanted. Takes effect at the next keyframe of the chosen layer,
     * without renegotiation. Remembered for later subscriptions of this publication. No effect on
     * audio and on tracks with a single encoding.
     */
    suspend fun setQuality(quality: VideoQuality) = host.setQuality(this, quality)

    /** Change [priority]. Give visible or pinned tracks a higher value than off-screen ones. */
    suspend fun setPriority(priority: Int) = host.setPriority(this, priority)
}

// ---------------------------------------------------------------------------
// Participants
// ---------------------------------------------------------------------------

/** Someone in the room. Use [isLocal] to tell [LocalParticipant] from [RemoteParticipant]. */
abstract class Participant internal constructor(
    sid: String,
    /** Your id for the participant, from the token. Unique within the room. */
    val identity: String,
    name: String?,
    metadata: String?,
) {
    /** Server-assigned id of this participant session (`pa_...`). Changes when a reconnect could not resume. */
    @Volatile
    var sid: String = sid
        internal set

    @Volatile
    var name: String? = name
        internal set

    @Volatile
    var metadata: String? = metadata
        internal set

    /** Latest connection quality. `GOOD` until the first measurement. */
    @Volatile
    var connectionQuality: ConnectionQuality = ConnectionQuality.GOOD
        internal set

    abstract val isLocal: Boolean

    /** The participant's publications, keyed by track sid (an immutable snapshot). */
    abstract val publications: Map<String, TrackPublication>

    /** First publication with the given source, if any. */
    open fun getPublication(source: TrackSource): TrackPublication? = publications.values.firstOrNull { it.source == source }
}

/** A participant other than you. */
class RemoteParticipant internal constructor(sid: String, identity: String, name: String?, metadata: String?) :
    Participant(sid, identity, name, metadata) {
    override val isLocal: Boolean get() = false

    @Volatile
    override var publications: Map<String, RemoteTrackPublication> = emptyMap()
        internal set

    override fun getPublication(source: TrackSource): RemoteTrackPublication? = publications.values.firstOrNull { it.source == source }
}

internal interface PublishHost {
    suspend fun publishCamera(options: CameraOptions): LocalTrackPublication
    suspend fun publishMicrophone(options: MicrophoneOptions): LocalTrackPublication
    suspend fun publishScreen(permissionResult: Any, options: ScreenOptions): LocalTrackPublication
    suspend fun publishTrack(track: Any, kind: TrackKind, options: PublishTrackOptions): LocalTrackPublication
    suspend fun unpublish(publication: LocalTrackPublication?, source: TrackSource?)
    suspend fun setMuted(publication: LocalTrackPublication?, source: TrackSource?, muted: Boolean)
    suspend fun switchCamera(): CameraFacing

    /** Video published by the local participant is being analysed right now. */
    val videoModerated: Boolean

    /** Why video the project wanted moderated is not, when that is the case. */
    val unmoderatedReason: String?
}

/**
 * You. Obtained from [Room.localParticipant].
 *
 * All `publish*` methods throw [PurpleumeException] with `FORBIDDEN` when the token does not
 * allow the source, `NOT_CONNECTED` when the room is not connected, `LIMIT_EXCEEDED` when a
 * plan limit is hit, `INVALID_REQUEST` when the source is already published, and `TIMEOUT`.
 * Capture errors: `DEVICE_PERMISSION_DENIED` (the runtime permission is not granted; the SDK
 * never asks for it), `DEVICE_NOT_FOUND`, `DEVICE_IN_USE`.
 */
class LocalParticipant internal constructor(
    sid: String,
    identity: String,
    name: String?,
    metadata: String?,
    permissions: ParticipantPermissions,
    private val host: PublishHost,
) : Participant(sid, identity, name, metadata) {
    override val isLocal: Boolean get() = true

    @Volatile
    override var publications: Map<String, LocalTrackPublication> = emptyMap()
        internal set

    /** What the token allows. */
    @Volatile
    var permissions: ParticipantPermissions = permissions
        internal set

    /**
     * True while video you publish is being analysed by moderation: it is enabled for you and
     * [Room.moderationStatus] says it is available. A single track can still be `UNAVAILABLE`
     * on its own ([RoomEvent.TrackModerationStatus]); see its [TrackPublication.moderation].
     */
    val videoModerated: Boolean get() = host.videoModerated

    /**
     * Set when your project asked for your video to be moderated and it is not:
     * `"remote_not_allowed"` (frames could only be analysed in another region and the project
     * does not allow that) or `"region_none"` (the region offers no moderation).
     * [videoModerated] is then false for the whole session. Treat unknown values as opaque.
     * `null` otherwise. Check it after connecting.
     */
    val unmoderatedReason: String? get() = host.unmoderatedReason

    override fun getPublication(source: TrackSource): LocalTrackPublication? = publications.values.firstOrNull { it.source == source }

    /** Capture the camera (Camera2) and publish it. Needs the `CAMERA` permission to be granted already. */
    suspend fun publishCamera(options: CameraOptions = CameraOptions()): LocalTrackPublication = host.publishCamera(options)

    /** Capture the microphone and publish it. Needs the `RECORD_AUDIO` permission to be granted already. */
    suspend fun publishMicrophone(options: MicrophoneOptions = MicrophoneOptions()): LocalTrackPublication = host.publishMicrophone(options)

    /**
     * Share the screen (video only). [permissionResult] is the `data` Intent your activity
     * received for [ScreenShare.createPermissionIntent] with `RESULT_OK`. The SDK starts its
     * `mediaProjection` foreground service, captures, publishes, and stops the service when the
     * track is unpublished. When the user ends sharing from the system UI, the SDK unpublishes
     * the track and emits `TrackUnpublished`.
     */
    suspend fun publishScreen(permissionResult: Intent, options: ScreenOptions = ScreenOptions()): LocalTrackPublication =
        host.publishScreen(permissionResult, options)

    /** Publish a WebRTC track you created yourself. You keep ownership: the SDK never disposes it. */
    suspend fun publishTrack(track: MediaStreamTrack, options: PublishTrackOptions): LocalTrackPublication =
        host.publishTrack(track, if (track.kind() == MediaStreamTrack.AUDIO_TRACK_KIND) TrackKind.AUDIO else TrackKind.VIDEO, options)

    /** Stop publishing one publication. Tracks the SDK captured are stopped. No-op when it is not published. */
    suspend fun unpublish(publication: LocalTrackPublication) = host.unpublish(publication, null)

    /** Stop publishing every publication with the given source. */
    suspend fun unpublish(source: TrackSource) = host.unpublish(null, source)

    /** Mute or unmute one publication. A muted track stays published but sends no media. */
    suspend fun setMuted(publication: LocalTrackPublication, muted: Boolean) = host.setMuted(publication, null, muted)

    /** Mute or unmute every publication with the given source. */
    suspend fun setMuted(source: TrackSource, muted: Boolean) = host.setMuted(null, source, muted)

    /**
     * Switch the published camera between front and back. Returns the facing now in use.
     *
     * @throws PurpleumeException `NOT_CONNECTED` when no SDK-captured camera is published,
     * `DEVICE_NOT_FOUND` when the device has a single camera.
     */
    suspend fun switchCamera(): CameraFacing = host.switchCamera()
}

// ---------------------------------------------------------------------------
// Events
// ---------------------------------------------------------------------------

/**
 * Everything a [Room] reports, as one sealed hierarchy collected from [Room.events].
 * The event set and the field names match the Web SDK's `RoomEventMap` (`trackPaused` is
 * [TrackPaused], and so on). The one exception is [ConnectionQualityChanged], the Web SDK's
 * `connectionQuality`: that name is taken by the enum here.
 */
sealed class RoomEvent {
    /** A remote participant joined. Not emitted for participants already present at connect. */
    data class ParticipantJoined(val participant: RemoteParticipant) : RoomEvent()

    /** A remote participant left. Their tracks were unpublished first. */
    data class ParticipantLeft(val participant: RemoteParticipant) : RoomEvent()

    /** A publication appeared (local or remote). */
    data class TrackPublished(val participant: Participant, val publication: TrackPublication) : RoomEvent()

    /** A publication went away (local or remote). */
    data class TrackUnpublished(val participant: Participant, val publication: TrackPublication) : RoomEvent()

    /** A remote track is ready to attach. */
    data class TrackSubscribed(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val track: Track) : RoomEvent()

    /** A remote track stopped being received and was detached. */
    data class TrackUnsubscribed(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val track: Track) : RoomEvent()

    /** A publication was muted or unmuted. */
    data class TrackMuted(val participant: Participant, val publication: TrackPublication, val muted: Boolean) : RoomEvent()

    /** A video track was flagged or cleared. The participant may be you. */
    data class Moderation(
        val participant: Participant,
        val publication: TrackPublication,
        val state: ModerationState,
        val category: ModerationCategory,
        val action: ModerationAction,
    ) : RoomEvent()

    /**
     * Moderation became unavailable or recovered for this room, or the region that analyses its
     * frames changed. An event with `available == true` whose [processedIn] differs from before
     * is a fail-over, not a recovery: nothing was interrupted.
     */
    data class ModerationStatus(
        val available: Boolean,
        val failMode: ModerationFailMode,
        /** Region that analyses the frames from now on; `null` when unknown or nowhere. */
        val processedIn: String? = null,
    ) : RoomEvent()

    /**
     * One video track stopped being analysed, or is analysed again, while moderation as a whole
     * is available. While [moderation] is `UNAVAILABLE` and [failMode] is `CLOSED` the server
     * does not forward the track, and the SDK shows a black placeholder on the renderers
     * attached to it (whatever `autoBlur` says). The participant may be you.
     */
    data class TrackModerationStatus(
        val participant: Participant,
        val publication: TrackPublication,
        /** The track's new [TrackPublication.moderation]: `UNAVAILABLE`, `CLEAR` or `FLAGGED`. */
        val moderation: TrackModerationState,
        /**
         * With `UNAVAILABLE`: why the track is not analysed. `"project_concurrency"`,
         * `"node_concurrency"`, `"remote_not_allowed"`, `"region_none"`, `"unsupported_codec"`;
         * treat unknown values as opaque.
         */
        val reason: String?,
        /** What happens to this track while it is `UNAVAILABLE`. */
        val failMode: ModerationFailMode,
    ) : RoomEvent()

    /** The connection was lost and a reconnect attempt is starting. Emitted once per attempt. */
    data class Reconnecting(val attempt: Int, val delayMs: Long) : RoomEvent()

    /**
     * The connection is back. `resumed == false` means the SDK joined again: sids changed, local
     * tracks were republished and subscriptions restored.
     */
    data class Reconnected(val resumed: Boolean) : RoomEvent()

    /** The room ended. Final; emitted exactly once per room. */
    data class Disconnected(val reason: DisconnectReason, val error: PurpleumeException? = null) : RoomEvent()

    /** A participant's connection quality changed. */
    data class ConnectionQualityChanged(val participant: Participant, val quality: ConnectionQuality) : RoomEvent()

    /** The server throttled this client. The room stays connected. */
    data class RateLimited(val retryAfterMs: Long?) : RoomEvent()

    /**
     * A plan or project limit stopped an operation. The room stays connected. [limit] is the
     * identifier the server named: `"publish_tracks"` or `"subscribe_tracks"` today. When the
     * server names none: the limit the refused operation is subject to, or `"unknown"`. Treat
     * unknown values as opaque.
     */
    data class LimitExceeded(val limit: String, val message: String) : RoomEvent()

    /**
     * The server stopped sending a subscribed video track: the downlink cannot carry it.
     * [reason] is `"bandwidth"` today; values the SDK does not know are reported as `"bandwidth"`.
     */
    data class TrackPaused(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val reason: String) : RoomEvent()

    /**
     * A paused track is being sent again. Not emitted when the pause ends because the
     * subscription ended. [reason] is why it had been paused.
     */
    data class TrackResumed(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val reason: String) : RoomEvent()
}
