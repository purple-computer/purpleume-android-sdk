package com.purpleume.rtc

/*
 * Vocabulary shared with the Web SDK (sdk/js/src/api.ts) and the REST API.
 * Every enum carries the wire string in `value`; enums may gain members in minor
 * versions, so always keep an `else` branch.
 */

/** What a track captures. */
enum class TrackSource(val value: String) {
    CAMERA("camera"),
    MICROPHONE("microphone"),
    SCREEN("screen");

    companion object {
        internal fun of(value: Any?): TrackSource? = entries.firstOrNull { it.value == value }
    }
}

/** Media kind of a track. */
enum class TrackKind(val value: String) {
    AUDIO("audio"),
    VIDEO("video");

    companion object {
        internal fun of(value: Any?): TrackKind? = entries.firstOrNull { it.value == value }
    }
}

/** Category a video track was flagged for. [UNKNOWN] stands for a category this SDK version does not know. */
enum class ModerationCategory(val value: String) {
    SEXUAL("sexual"),
    VIOLENCE("violence"),
    DANGEROUS("dangerous"),
    UNKNOWN("unknown");

    companion object {
        internal fun of(value: Any?): ModerationCategory = entries.firstOrNull { it.value == value } ?: UNKNOWN
    }
}

/**
 * Action the project configured for a moderation category.
 *
 * - [NOTIFY]: event only.
 * - [BLUR]: clients blur the track while it is flagged (see [ModerationOptions.autoBlur]).
 * - [BLOCK]: the server stops forwarding the track; the SDK shows a black placeholder on its
 *   renderers meanwhile, whatever [ModerationOptions.autoBlur] says.
 * - [DISCONNECT]: the server removes the participant.
 */
enum class ModerationAction(val value: String) {
    NOTIFY("notify"),
    BLUR("blur"),
    BLOCK("block"),
    DISCONNECT("disconnect");

    companion object {
        /** An unknown action is treated as `notify` (protocol section 8). */
        internal fun of(value: Any?): ModerationAction = entries.firstOrNull { it.value == value } ?: NOTIFY
    }
}

/** Whether a track is currently flagged. */
enum class ModerationState(val value: String) { FLAGGED("flagged"), CLEAR("clear") }

/**
 * Moderation state of a publication. `OFF`: not moderated. `UNAVAILABLE`: the track is not being
 * analysed: moderation is down for the room ([RoomEvent.ModerationStatus]) or this one track
 * cannot be analysed ([RoomEvent.TrackModerationStatus]). With fail mode `CLOSED` the server
 * withholds the track meanwhile.
 */
enum class TrackModerationState(val value: String) {
    OFF("off"),
    CLEAR("clear"),
    FLAGGED("flagged"),
    UNAVAILABLE("unavailable");

    companion object {
        internal fun of(value: Any?): TrackModerationState = entries.firstOrNull { it.value == value } ?: OFF
    }
}

/** What happens to moderated video while moderation is unavailable. */
enum class ModerationFailMode(val value: String) {
    OPEN("open"),
    CLOSED("closed");

    companion object {
        /** An unknown fail mode is `open` (protocol section 8). */
        internal fun of(value: Any?): ModerationFailMode = if (value == "closed") CLOSED else OPEN
    }
}

/** How media reaches the server. `RELAY` means through a TURN relay. */
enum class ConnectionType(val value: String) { UDP("udp"), TCP("tcp"), RELAY("relay") }

/** Coarse quality of a participant's connection. `LOST` means no media is flowing. */
enum class ConnectionQuality(val value: String) { EXCELLENT("excellent"), GOOD("good"), POOR("poor"), LOST("lost") }

/** Logcat verbosity of the SDK. */
enum class LogLevel { DEBUG, INFO, WARN, ERROR, SILENT }

/**
 * Lifecycle of a [Room]: `CONNECTING` -> `CONNECTED` <-> `RECONNECTING` -> `DISCONNECTED`.
 * `DISCONNECTED` is final; call [Room.connect] again for a new room object.
 */
enum class RoomState(val value: String) {
    CONNECTING("connecting"),
    CONNECTED("connected"),
    RECONNECTING("reconnecting"),
    DISCONNECTED("disconnected"),
}

/**
 * Highest quality wanted for a video subscription (protocol section 4.10).
 * `LOW` is the lowest simulcast layer, `MEDIUM` the middle one, `HIGH` and `AUTO` the best one;
 * the server never sends more than the downlink can carry.
 */
enum class VideoQuality(val value: String) { LOW("low"), MEDIUM("medium"), HIGH("high"), AUTO("auto") }

/**
 * One simulcast layer of a video track, lowest resolution first in [TrackPublication.layers]
 * (the Web SDK's `TrackLayer`). `rid` is `q` (quarter), `h` (half) or `f` (full resolution); a
 * track has two layers (`h`, `f`) or three. Sizes are hints: what the publisher intended until
 * the server has measured the layer, `null` when unknown.
 */
data class TrackLayer(val rid: String, val width: Int? = null, val height: Int? = null)

/** Front or back camera. */
enum class CameraFacing { FRONT, BACK }

/**
 * Why a room ended. Aligned with the server's close reasons and the Web SDK.
 *
 * `SERVER_RESTART` / `IDLE_TIMEOUT` are reported only when automatic reconnection is disabled.
 */
enum class DisconnectReason(val value: String) {
    CLIENT_INITIATED("client_initiated"),
    KICKED("kicked"),
    ROOM_CLOSED("room_closed"),
    REPLACED("replaced"),
    UNAUTHORIZED("unauthorized"),
    FORBIDDEN("forbidden"),
    RATE_LIMITED("rate_limited"),
    REGION_AT_CAPACITY("region_at_capacity"),
    PROTOCOL_ERROR("protocol_error"),
    SERVER_RESTART("server_restart"),
    IDLE_TIMEOUT("idle_timeout"),
    RECONNECT_FAILED("reconnect_failed"),
    UNKNOWN("unknown"),
}

// ---------------------------------------------------------------------------
// Options
// ---------------------------------------------------------------------------

/** Automatic reconnection policy: exponential delays with full jitter from [initialDelayMs] up to [maxDelayMs]. */
data class ReconnectPolicy(
    /** Attempts before giving up with `reconnect_failed`. */
    val maxAttempts: Int = 10,
    /** Delay before the first attempt. */
    val initialDelayMs: Long = 300,
    /** Upper bound for the delay between attempts. */
    val maxDelayMs: Long = 5000,
)

/** Client-side moderation behaviour. */
data class ModerationOptions(
    /**
     * Blur renderers attached through [Track.attach] while their track is flagged with action
     * `blur`, and unblur them afterwards. Default `true`.
     *
     * **The blur may appear as a black placeholder:** only a [TextureViewRenderer] on
     * Android 12+ (API 31) gets a real blur (`RenderEffect`). Everything else (any renderer
     * below API 31, and `SurfaceViewRenderer` on every API level, whose surface a
     * `RenderEffect` cannot reach) stops receiving frames and is cleared to opaque black until
     * the flag clears.
     *
     * Set to `false` to render flagged tracks yourself from the `Moderation`,
     * `ModerationStatus` and `TrackModerationStatus` events. This option controls the blur
     * only: a track the server withholds always gets the black placeholder, whatever this
     * option says, so the renderer does not keep showing the last frame that arrived. That is
     * a track flagged with action `block`, and a track that is `UNAVAILABLE` (not analysed)
     * while the fail mode is `CLOSED`, remote tracks and your own preview alike.
     */
    val autoBlur: Boolean = true,
)

/** Where call audio plays. */
enum class AudioRoute { SPEAKER, EARPIECE, WIRED_HEADSET, BLUETOOTH }

/** How the SDK handles the device's audio session. */
data class AudioOptions(
    /**
     * Let the room drive [AudioRouter]: `MODE_IN_COMMUNICATION`, audio focus, and route selection
     * while connected; everything is restored on disconnect. Set to `false` to manage audio yourself.
     */
    val manageAudio: Boolean = true,
    /**
     * Route used when no headset is connected. Default [AudioRoute.SPEAKER] (video-call behaviour).
     * A wired or Bluetooth headset always wins over this default while it is connected.
     */
    val defaultRoute: AudioRoute = AudioRoute.SPEAKER,
)

/** Options for [Room.connect]. */
class ConnectOptions(
    /** Override the server URL (local development, proxies). By default it is derived from the token's region. */
    val rtcUrl: String? = null,
    /** Subscribe to every remote track as it is published. */
    val autoSubscribe: Boolean = true,
    /**
     * Called when the SDK needs a fresh connection token: on reconnection after the original
     * token has expired, after the server rejected it, and after a server restart.
     */
    val getToken: (suspend () -> String)? = null,
    /** Reconnection policy, or `null` to disable reconnection. */
    val reconnect: ReconnectPolicy? = ReconnectPolicy(),
    val moderation: ModerationOptions = ModerationOptions(),
    val logLevel: LogLevel = LogLevel.WARN,
    val audio: AudioOptions = AudioOptions(),
    /**
     * Choose the node to connect to among the region's edges and cores. Default [EdgeMode.AUTO].
     *
     * Users normally connect through an edge; the cores (Fremont, Amsterdam) are a cover for
     * when no edge can be used. Edges accept the same token and speak the same protocol. With
     * [EdgeMode.AUTO], before connecting the SDK looks up the region ([listRegions]) and measures
     * the round-trip time to each edge and each core in parallel, for at most about 1.5 s. It
     * connects to the edge with the best score (median round-trip time plus 0.5 ms per percent
     * of reported load), avoiding edges at 90 % load or more. Only when no edge answers does it
     * connect to the core with the lowest round-trip time; without cores (older servers) or when
     * none answers either, to the region's URL (`rtcUrl`, else the one derived from the token).
     * When an endpoint cannot be reached or is unavailable before the room is joined, the next
     * one is tried: the other edges, then the cores, then the region's URL. A lookup that fails
     * means the region's URL. A choice of an edge is remembered for about a minute per region.
     *
     * A room connected through an edge stays on it: when the room moves between cores, the edge
     * follows it and the connection is kept. A room connected to a core directly chooses again
     * and joins as a new session when that connection is lost.
     *
     * [EdgeMode.OFF] always connects to the region's URL. An explicit [rtcUrl] wins over both.
     * [Room.connectionInfo] says where the room went.
     */
    val edge: EdgeMode = EdgeMode.AUTO,
    /** REST API base URL used to look up edges ([EdgeMode.AUTO]). Default `https://api.purpleume.com`. */
    val apiUrl: String = DEFAULT_API_URL,
)

/** See [ConnectOptions.edge]. */
enum class EdgeMode {
    /** Measure the region's edges (and its cores, a cover) and connect to the best edge. */
    AUTO,

    /** Always connect to the region's URL. */
    OFF,
}

/** Which kind of node a room is connected to ([ConnectionInfo.via]). */
enum class ConnectionVia {
    /** The region's own URL (listed, derived from the token, or [ConnectOptions.rtcUrl]): the last resort. */
    HOME,

    /** One of the region's edge nodes: the normal case. */
    EDGE,

    /** One of the region's cores, directly: a cover while no edge can be used. */
    CORE,
}

/** Where a room is connected, from [Room.connectionInfo]. */
data class ConnectionInfo(
    /** Signaling URL of the node in use (or last tried while connecting). */
    val url: String,
    val via: ConnectionVia,
    /** Id of the edge, when [via] is [ConnectionVia.EDGE]. */
    val edgeId: String? = null,
    /** Median round-trip time measured to this endpoint when it was chosen, when it was measured. */
    val rttMs: Double? = null,
    /** Id of the core, when [via] is [ConnectionVia.CORE]. */
    val coreId: String? = null,
)

/** Options for [LocalParticipant.publishCamera]. */
data class CameraOptions(
    /** Camera2 device id. Default: the first camera facing [facing]. */
    val deviceId: String? = null,
    val facing: CameraFacing = CameraFacing.FRONT,
    val width: Int = 1280,
    val height: Int = 720,
    val frameRate: Int = 30,
    /** Upper bound for the encoded bitrate (all simulcast layers together), bits per second. Default: chosen from the resolution. */
    val maxBitrate: Int? = null,
    /**
     * Send several layers of the same picture so the server can give each subscriber the size
     * its screen and downlink call for. The number follows the capture size, the same way in
     * every purpleUMe SDK: three layers (rids `q`, `h`, `f`) when the shorter side is at least
     * 540 pixels, two (`h`, `f`) from 270 pixels, a single encoding below that. The bitrate
     * budget is split 1 : 3 : 11 (three layers) or 1 : 3 (two). [TrackPublication.layers] of the
     * returned publication says which it was. Set to `false` to send a single encoding.
     */
    val simulcast: Boolean = true,
)

/** Options for [LocalParticipant.publishMicrophone]. */
data class MicrophoneOptions(
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
)

/** Options for [LocalParticipant.publishScreen]. */
data class ScreenOptions(
    val frameRate: Int = 15,
    /** Upper bound for the encoded bitrate, bits per second. Default: chosen from the resolution. */
    val maxBitrate: Int? = null,
    /**
     * Notification of the screen-share foreground service. Default: a minimal ongoing
     * notification in the channel `purpleume_screen_share`.
     */
    val notification: android.app.Notification? = null,
)

/** Options for [LocalParticipant.publishTrack]. */
data class PublishTrackOptions(
    /** What the track captures. Must match the track's kind (`MICROPHONE` is audio; `CAMERA` and `SCREEN` are video). */
    val source: TrackSource,
    val maxBitrate: Int? = null,
    /**
     * Publish a `CAMERA` video track as simulcast, like [CameraOptions.simulcast]. Default
     * `false`, as in the Web SDK: a track you produced yourself is sent as it is. The SDK cannot
     * read the size of such a track, so it sends three layers and announces them without sizes.
     * Ignored for other sources; a screen share is never simulcast.
     */
    val simulcast: Boolean = false,
)

/** What the connection token allows the local participant to do. */
data class ParticipantPermissions(
    val canPublish: Boolean,
    val canSubscribe: Boolean,
    val sources: List<TrackSource>,
)

// ---------------------------------------------------------------------------
// Stats, regions, RTT
// ---------------------------------------------------------------------------

/** Normalized connection summary from [Room.getStats]. Values are `null` until measured. */
data class RoomStats(
    val rttMs: Double?,
    /** Fraction (0-1) of packets lost over the last few seconds, the worse of sending and receiving. */
    val packetLoss: Double?,
    val bitrateUp: Long,
    val bitrateDown: Long,
    val connectionType: ConnectionType?,
    /** Milliseconds since the Unix epoch. */
    val timestamp: Long,
)

/**
 * Latest moderation availability for a room ([Room.moderationStatus]), and where its frames
 * are analysed.
 */
data class ModerationStatus(
    /** False while moderation is unavailable. */
    val available: Boolean,
    /** What happens to moderated video while unavailable. */
    val failMode: ModerationFailMode,
    /**
     * Region whose moderation service analyses the frames right now. It differs from
     * [Room.region] when the room's region has no moderation of its own or has failed over to
     * another one. `null` when the server did not say, or while frames are analysed nowhere.
     */
    val processedIn: String? = null,
)

/** A region rooms can live in, from [listRegions]. */
data class RegionInfo(
    val id: String,
    val name: String,
    /** `available`, `degraded`, `unavailable` or `planned`. */
    val status: String,
    val pingUrl: String,
    /** `local`, `remote` or `none`. */
    val moderationMode: String,
    /** Region that analyses frames when [moderationMode] is `remote`. */
    val moderationProcessedIn: String?,
    /** Signaling URL of the region's home, when listed. */
    val rtcUrl: String? = null,
    /** Edge media nodes of the region that can be used now (see [ConnectOptions.edge]). Users normally connect through one. */
    val edges: List<EdgeInfo> = emptyList(),
    /**
     * Cores of the region (`global`: Fremont and Amsterdam), with their status. Not for normal
     * use: the SDK connects to a core directly only when no edge can be used. Measure them with
     * [measureRtt] to show them next to the edges. Empty when the server lists none.
     */
    val cores: List<RegionCore> = emptyList(),
)

/**
 * A core of a region (see [ConnectOptions.edge]): a site where rooms live (Fremont, Amsterdam).
 * Users normally connect through an edge; a core takes users directly only as a cover when no
 * edge can be used.
 */
data class RegionCore(
    /** Stable id of the core, e.g. `"sjc"`. */
    val id: String,
    /** Display name, e.g. `"Fremont"`. */
    val name: String,
    /** `available`, `degraded`, `unavailable` or `planned`; only the first two can take users. */
    val status: String,
    /** Signaling URL of the core. */
    val rtcUrl: String,
    /** Endpoint for [measureRtt]. */
    val pingUrl: String,
)

/**
 * An edge media node of a region (see [ConnectOptions.edge]). Edges accept the region's
 * tokens and speak the same protocol as its home.
 */
data class EdgeInfo(
    /** Stable id of the edge, e.g. `"sjc-e1"`. */
    val id: String,
    /** Display name. */
    val name: String,
    /** Signaling URL of the edge. */
    val rtcUrl: String,
    /** Endpoint for [measureRtt]. */
    val pingUrl: String,
)

/** Result of [measureRtt]. */
data class RttResult(
    val region: String?,
    /** Median round-trip time of the successful samples. */
    val rttMs: Double,
    val minMs: Double,
    /** Interquartile range of the successful samples. */
    val jitterMs: Double,
    val samples: List<Double>,
)
