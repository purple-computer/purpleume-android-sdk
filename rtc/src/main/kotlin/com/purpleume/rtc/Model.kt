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

    /** Told about every view attached (`true`) or detached (`false`), outside the lock. Adaptive stream uses it. */
    @Volatile
    internal var viewListener: ((track: Track, view: Any, attached: Boolean) -> Unit)? = null

    private fun tell(view: Any, attached: Boolean) {
        try {
            viewListener?.invoke(this, view, attached)
        } catch (_: Throwable) {
            // attach and detach never throw.
        }
    }

    /** Views this track is attached to, renderers or not. */
    internal val attachedViews: List<Any> get() = synchronized(this) { views.toList() }

    /** The underlying WebRTC track, for custom rendering or processing. Sinks you add yourself are neither blurred by `autoBlur` nor covered by the moderation placeholder. */
    val mediaStreamTrack: MediaStreamTrack? get() = handle.native as? MediaStreamTrack

    /** Renderers this track is currently attached to. */
    val attachedRenderers: List<View> get() = synchronized(this) { views.filterIsInstance<View>() }

    /**
     * Render the track into [renderer]. The SDK initialises the renderer with its shared EGL
     * context if you have not done so. Attaching the same renderer twice is a no-op. Never throws.
     * Call from the main thread. No-op for audio tracks.
     *
     * The track keeps the renderer (and so its activity) until it is detached: call [detach] when
     * the view is destroyed, or a rotation leaves the old activity in memory for the rest of the call.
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
        tell(view, true)
    }

    internal fun detachView(view: Any?): List<Any> {
        val targets = synchronized(this) {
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
        for (v in targets) tell(v, false)
        return targets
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
    internal fun releaseViews(): List<Any> {
        val out = synchronized(this) {
            val out = views.toList()
            views.clear()
            if (cover != Cover.NONE) for (v in out) runCatching { binder.setCover(handle, v, cover, Cover.NONE) }
            out
        }
        for (v in out) tell(v, false)
        return out
    }

    /** Counterpart of [releaseViews]; the views are still bound to the same media. */
    internal fun adoptViews(carried: List<Any>) {
        val adopted = synchronized(this) {
            val adopted = ArrayList<Any>()
            for (v in carried) {
                if (views.any { it === v }) continue
                views.add(v)
                adopted.add(v)
                if (cover != Cover.NONE) runCatching { binder.setCover(handle, v, Cover.NONE, cover) }
            }
            adopted
        }
        for (v in adopted) tell(v, true)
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
     * Why the track's moderation is paused, and until when. Set exactly while [moderation] is
     * `PAUSED`, `null` otherwise.
     */
    @Volatile
    var moderationPause: ModerationPause? = null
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
) : TrackPublication(sid, kind, source) {
    /**
     * True while the server has muted the track (the REST API, for example a host muting a
     * participant). Only the server can lift it: `setMuted(..., false)` throws `FORBIDDEN`
     * meanwhile. [muted] is true as well.
     */
    @Volatile
    var mutedByServer: Boolean = false
        internal set

    /**
     * True while you have muted the track yourself (`setMuted`, or the SDK's camera mute while the
     * app is in the background). Kept apart from [mutedByServer]: you can mute a track the server
     * has muted, and it stays muted when the server lifts its mute. [muted] is
     * `mutedByPublisher || mutedByServer`.
     */
    @Volatile
    var mutedByPublisher: Boolean = false
        internal set
}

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

    /**
     * Highest quality wanted for this subscription. Default [VideoQuality.AUTO]. With adaptive
     * stream on, the server is asked for the lower of this and what the views call for.
     */
    @Volatile
    var quality: VideoQuality = VideoQuality.AUTO
        internal set

    /** Adaptive stream: a view is on screen. `null` when it has no say. Room-confined. */
    internal var autoVisible: Boolean? = null

    /** Adaptive stream: quality the rendered size calls for. Room-confined. */
    internal var autoQuality: VideoQuality? = null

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

    /**
     * Mute or unmute one publication. A muted track stays published but sends no media. Unmuting
     * a track the server has muted ([LocalTrackPublication.mutedByServer]) throws `FORBIDDEN`
     * and changes nothing; muting it is allowed, and your mute then stays when the server lifts
     * its own.
     */
    suspend fun setMuted(publication: LocalTrackPublication, muted: Boolean) = host.setMuted(publication, null, muted)

    /** Mute or unmute every publication with the given source. The same rules as for one publication apply. */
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
    class ParticipantJoined internal constructor(val participant: RemoteParticipant) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant)
        override fun equals(other: Any?): Boolean = other is ParticipantJoined && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "ParticipantJoined(participant=$participant)"
    }

    /**
     * A remote participant left. Their tracks were unpublished first. [reason] is the server's
     * `participantLeft.reason` (`"left"`, `"kicked"`, `"banned"`, `"replaced"`, `"timeout"`,
     * `"account_suspended"`, `"moderation"`, `"server_restart"`, ...; treat unknown values as
     * opaque), or `null` when the SDK found them gone while reconnecting. Since `0.1.0-beta.2`.
     */
    class ParticipantLeft internal constructor(val participant: RemoteParticipant, val reason: String? = null) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, reason)
        override fun equals(other: Any?): Boolean = other is ParticipantLeft && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "ParticipantLeft(participant=$participant, reason=$reason)"
    }

    /** A publication appeared (local or remote). */
    class TrackPublished internal constructor(val participant: Participant, val publication: TrackPublication) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication)
        override fun equals(other: Any?): Boolean = other is TrackPublished && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackPublished(participant=$participant, publication=$publication)"
    }

    /** A publication went away (local or remote). */
    class TrackUnpublished internal constructor(val participant: Participant, val publication: TrackPublication) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication)
        override fun equals(other: Any?): Boolean = other is TrackUnpublished && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackUnpublished(participant=$participant, publication=$publication)"
    }

    /** A remote track is ready to attach. */
    class TrackSubscribed internal constructor(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val track: Track) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, track)
        override fun equals(other: Any?): Boolean = other is TrackSubscribed && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackSubscribed(participant=$participant, publication=$publication, track=$track)"
    }

    /** A remote track stopped being received and was detached. */
    class TrackUnsubscribed internal constructor(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val track: Track) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, track)
        override fun equals(other: Any?): Boolean = other is TrackUnsubscribed && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackUnsubscribed(participant=$participant, publication=$publication, track=$track)"
    }

    /**
     * A publication was muted or unmuted. For your own publications it also fires when who holds
     * the mute changes ([LocalTrackPublication.mutedByServer],
     * [LocalTrackPublication.mutedByPublisher]) while [muted] stays the same.
     */
    class TrackMuted internal constructor(val participant: Participant, val publication: TrackPublication, val muted: Boolean) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, muted)
        override fun equals(other: Any?): Boolean = other is TrackMuted && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackMuted(participant=$participant, publication=$publication, muted=$muted)"
    }

    /**
     * A video track was flagged or cleared, or the account's moderation was paused or resumed
     * for it. The participant may be you.
     */
    class Moderation internal constructor(
        val participant: Participant,
        val publication: TrackPublication,
        val state: ModerationState,
        /** Category that triggered (or had triggered) the flag; `null` with `PAUSED` / `RESUMED`. */
        val category: ModerationCategory?,
        /** Action applied (`FLAGGED`) or lifted (`CLEAR`); `null` with `PAUSED` / `RESUMED`. */
        val action: ModerationAction?,
        /**
         * Id of the moderation incident (`inc_...`), the same id as in the REST API and webhooks.
         * `null` when the server sent none. Since `0.1.0-beta.2`.
         */
        val incidentId: String? = null,
        /** With `PAUSED`: why, as [ModerationPause.reason]. `null` otherwise. */
        val reason: String? = null,
        /**
         * With `PAUSED`: when moderation resumes by itself, milliseconds since the Unix epoch.
         * `null` when no date is known, and with the other states.
         */
        val resumesAt: Long? = null,
    ) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, state, category, action, incidentId, reason, resumesAt)
        override fun equals(other: Any?): Boolean = other is Moderation && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String =
            "Moderation(participant=$participant, publication=$publication, state=$state, category=$category, action=$action, incidentId=$incidentId, reason=$reason, resumesAt=$resumesAt)"
    }

    /**
     * Moderation became unavailable or recovered for this room, or the region that analyses its
     * frames changed. An event with `available == true` whose [processedIn] differs from before
     * is a fail-over, not a recovery: nothing was interrupted.
     */
    class ModerationStatus internal constructor(
        val available: Boolean,
        val failMode: ModerationFailMode,
        /** Region that analyses the frames from now on; `null` when unknown or nowhere. */
        val processedIn: String? = null,
    ) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(available, failMode, processedIn)
        override fun equals(other: Any?): Boolean = other is ModerationStatus && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "ModerationStatus(available=$available, failMode=$failMode, processedIn=$processedIn)"
    }

    /**
     * One video track stopped being analysed, or is analysed again, while moderation as a whole
     * is available. While [moderation] is `UNAVAILABLE` and [failMode] is `CLOSED` the server
     * does not forward the track, and the SDK shows a black placeholder on the renderers
     * attached to it (whatever `autoBlur` says). The participant may be you.
     */
    class TrackModerationStatus internal constructor(
        val participant: Participant,
        val publication: TrackPublication,
        /**
         * The track's new [TrackPublication.moderation]: `UNAVAILABLE`, `CLEAR`, `FLAGGED`, or
         * `OFF` when the project's settings no longer moderate the track (its cover is lifted).
         */
        val moderation: TrackModerationState,
        /**
         * With `UNAVAILABLE`: why the track is not analysed. `"project_concurrency"`,
         * `"node_concurrency"`, `"remote_not_allowed"`, `"region_none"`, `"unsupported_codec"`;
         * treat unknown values as opaque.
         */
        val reason: String?,
        /** What happens to this track while it is `UNAVAILABLE`. */
        val failMode: ModerationFailMode,
    ) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, moderation, reason, failMode)
        override fun equals(other: Any?): Boolean = other is TrackModerationStatus && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackModerationStatus(participant=$participant, publication=$publication, moderation=$moderation, reason=$reason, failMode=$failMode)"
    }

    /** The connection was lost and a reconnect attempt is starting. Emitted once per attempt. */
    class Reconnecting internal constructor(val attempt: Int, val delayMs: Long) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(attempt, delayMs)
        override fun equals(other: Any?): Boolean = other is Reconnecting && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "Reconnecting(attempt=$attempt, delayMs=$delayMs)"
    }

    /**
     * The connection is back. `resumed == false` means the SDK joined again: sids changed, local
     * tracks were republished and subscriptions restored.
     */
    class Reconnected internal constructor(val resumed: Boolean) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(resumed)
        override fun equals(other: Any?): Boolean = other is Reconnected && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "Reconnected(resumed=$resumed)"
    }

    /** The room ended. Final; emitted exactly once per room. */
    class Disconnected internal constructor(val reason: DisconnectReason, val error: PurpleumeException? = null) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(reason, error)
        override fun equals(other: Any?): Boolean = other is Disconnected && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "Disconnected(reason=$reason, error=$error)"
    }

    /** A participant's connection quality changed. */
    class ConnectionQualityChanged internal constructor(val participant: Participant, val quality: ConnectionQuality) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, quality)
        override fun equals(other: Any?): Boolean = other is ConnectionQualityChanged && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "ConnectionQualityChanged(participant=$participant, quality=$quality)"
    }

    /** The server throttled this client. The room stays connected. */
    class RateLimited internal constructor(val retryAfterMs: Long?) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(retryAfterMs)
        override fun equals(other: Any?): Boolean = other is RateLimited && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "RateLimited(retryAfterMs=$retryAfterMs)"
    }

    /**
     * A plan or project limit stopped an operation. The room stays connected. [limit] is the
     * identifier the server named: `"publish_tracks"` or `"subscribe_tracks"` today. When the
     * server names none: the limit the refused operation is subject to, or `"unknown"`. Treat
     * unknown values as opaque.
     */
    class LimitExceeded internal constructor(val limit: String, val message: String) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(limit, message)
        override fun equals(other: Any?): Boolean = other is LimitExceeded && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "LimitExceeded(limit=$limit, message=$message)"
    }

    /**
     * The server stopped sending a subscribed video track: the downlink cannot carry it.
     * [reason] is `"bandwidth"` today; values the SDK does not know are reported as `"bandwidth"`.
     */
    class TrackPaused internal constructor(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val reason: String) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, reason)
        override fun equals(other: Any?): Boolean = other is TrackPaused && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackPaused(participant=$participant, publication=$publication, reason=$reason)"
    }

    /**
     * A paused track is being sent again. Not emitted when the pause ends because the
     * subscription ended. [reason] is why it had been paused.
     */
    class TrackResumed internal constructor(val participant: RemoteParticipant, val publication: RemoteTrackPublication, val reason: String) : RoomEvent() {
        private fun fields(): List<Any?> = listOf(participant, publication, reason)
        override fun equals(other: Any?): Boolean = other is TrackResumed && other.fields() == fields()
        override fun hashCode(): Int = fields().hashCode()
        override fun toString(): String = "TrackResumed(participant=$participant, publication=$publication, reason=$reason)"
    }
}
