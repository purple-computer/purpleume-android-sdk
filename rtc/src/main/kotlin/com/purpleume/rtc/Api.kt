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

/**
 * What a [RoomEvent.Moderation] says about a track. [FLAGGED] / [CLEAR]: a flag was raised or
 * lifted. [PAUSED]: the account's moderation is paused (the Free plan's monthly limit, or a
 * sign-up under review); no video is analysed (with fail mode `open` it keeps flowing, with
 * `closed` the server holds it back) and the SDK shows no blur and no placeholder. [RESUMED]: it is analysed again (the publication is `CLEAR`).
 */
enum class ModerationState(val value: String) { FLAGGED("flagged"), CLEAR("clear"), PAUSED("paused"), RESUMED("resumed") }

/**
 * Why a track's moderation is paused and until when ([TrackPublication.moderationPause]).
 *
 * @property reason `"quota"` (the Free plan's moderation minutes, or its free allowance, are used
 *   up) or `"review"` (the account's sign-up is under review). Treat unknown values as opaque.
 * @property resumesAt When moderation resumes by itself, milliseconds since the Unix epoch;
 *   usually set with `"quota"` (the next billing period), `null` when no date is known.
 *
 * Compares by value (not a `data class`, so that it can grow without breaking binary
 * compatibility).
 */
class ModerationPause(val reason: String, val resumesAt: Long?) {
    private fun fields(): List<Any?> = listOf(reason, resumesAt)
    override fun equals(other: Any?): Boolean = other is ModerationPause && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ModerationPause(reason=$reason, resumesAt=$resumesAt)"
}

/**
 * Moderation state of a publication. `OFF`: not moderated. `UNAVAILABLE`: the track is not being
 * analysed: moderation is down for the room ([RoomEvent.ModerationStatus]) or this one track
 * cannot be analysed ([RoomEvent.TrackModerationStatus]). With fail mode `CLOSED` the server
 * withholds the track meanwhile. `PAUSED`: the account's moderation is paused
 * ([TrackPublication.moderationPause] says why); the track flows unanalysed, whatever the fail
 * mode, and is neither blurred nor covered.
 */
enum class TrackModerationState(val value: String) {
    OFF("off"),
    CLEAR("clear"),
    FLAGGED("flagged"),
    UNAVAILABLE("unavailable"),
    PAUSED("paused");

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
class TrackLayer internal constructor(
    val rid: String,
    val width: Int? = null,
    val height: Int? = null,
) {
    private fun fields(): List<Any?> = listOf(rid, width, height)
    override fun equals(other: Any?): Boolean = other is TrackLayer && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "TrackLayer(rid=$rid, width=$width, height=$height)"
}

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
//
// Compatibility: the option and value types are plain classes, not data classes, so that a
// member can be added without breaking apps built against an earlier version (a data class
// changes `copy` and `componentN` with every member). An option class keeps its constructor
// with defaults and has a `Builder` (`newBuilder()` replaces `copy`); a new member goes last,
// and the previous constructor stays as a hidden deprecated overload. Value types the SDK
// hands out (`ConnectionInfo`, `RoomStats`, ...) have no public constructor. `api/rtc.api`
// records the public API and `./gradlew :rtc:apiCheck` fails on an unrecorded change.

/** Automatic reconnection policy: exponential delays with full jitter from [initialDelayMs] up to [maxDelayMs]. */
/** [ReconnectPolicy.maxAttempts] by default: with it the SDK also goes on until a minute after the resume window. */
internal const val DEFAULT_MAX_ATTEMPTS = 10

/** How long the default policy goes on after the resume window has ended (see [ReconnectPolicy.maxAttempts]). */
internal const val PAST_WINDOW_MS = 60_000L

class ReconnectPolicy(
    /**
     * Attempts before giving up with `reconnect_failed`. At the default (10) the SDK also goes on
     * after the tenth attempt until a minute after the server's resume window, counted from the
     * drop, as the Web SDK does when `maxAttempts` is not set: a network that takes a while to come
     * back (airplane mode, a Wi-Fi handover) still ends in a resumed or a new session. Any other
     * value stops exactly there.
     */
    val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    /** Delay before the first attempt. */
    val initialDelayMs: Long = 300,
    /** Upper bound for the delay between attempts. */
    val maxDelayMs: Long = 5000,
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [ReconnectPolicy]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: ReconnectPolicy) {
        constructor() : this(ReconnectPolicy())

        private var maxAttempts: Int = from.maxAttempts
        private var initialDelayMs: Long = from.initialDelayMs
        private var maxDelayMs: Long = from.maxDelayMs

        fun maxAttempts(value: Int): Builder = apply { maxAttempts = value }
        fun initialDelayMs(value: Long): Builder = apply { initialDelayMs = value }
        fun maxDelayMs(value: Long): Builder = apply { maxDelayMs = value }
        fun build(): ReconnectPolicy = ReconnectPolicy(maxAttempts, initialDelayMs, maxDelayMs)
    }

    private fun fields(): List<Any?> = listOf(maxAttempts, initialDelayMs, maxDelayMs)
    override fun equals(other: Any?): Boolean = other is ReconnectPolicy && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ReconnectPolicy(maxAttempts=$maxAttempts, initialDelayMs=$initialDelayMs, maxDelayMs=$maxDelayMs)"
}

/**
 * Options for adaptive stream ([Room.autoPrioritizeVisible]). Heights are compared in physical
 * pixels, the unit of `View.getHeight()`.
 */
class AdaptiveStreamOptions(
    /** Request [VideoQuality.LOW] for a track whose tallest visible view is at most this high. Default `240`. */
    val lowMaxHeight: Int = 240,
    /** Request [VideoQuality.MEDIUM] up to this height, and no cap above it. Default `480`. */
    val mediumMaxHeight: Int = 480,
    /** Fraction of a view (0 to 1) that must be on screen for it to count as visible. Default `0.1`. */
    val visibleRatio: Double = 0.1,
    /** Changes are collected for this long before they are sent, so scrolling does not flood the server. Default `200`. */
    val debounceMs: Long = 200,
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [AdaptiveStreamOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: AdaptiveStreamOptions) {
        constructor() : this(AdaptiveStreamOptions())

        private var lowMaxHeight: Int = from.lowMaxHeight
        private var mediumMaxHeight: Int = from.mediumMaxHeight
        private var visibleRatio: Double = from.visibleRatio
        private var debounceMs: Long = from.debounceMs

        fun lowMaxHeight(value: Int): Builder = apply { lowMaxHeight = value }
        fun mediumMaxHeight(value: Int): Builder = apply { mediumMaxHeight = value }
        fun visibleRatio(value: Double): Builder = apply { visibleRatio = value }
        fun debounceMs(value: Long): Builder = apply { debounceMs = value }
        fun build(): AdaptiveStreamOptions = AdaptiveStreamOptions(lowMaxHeight, mediumMaxHeight, visibleRatio, debounceMs)
    }

    private fun fields(): List<Any?> = listOf(lowMaxHeight, mediumMaxHeight, visibleRatio, debounceMs)
    override fun equals(other: Any?): Boolean = other is AdaptiveStreamOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "AdaptiveStreamOptions(lowMaxHeight=$lowMaxHeight, mediumMaxHeight=$mediumMaxHeight, visibleRatio=$visibleRatio, debounceMs=$debounceMs)"
}

/** Client-side moderation behaviour. */
class ModerationOptions(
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
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [ModerationOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: ModerationOptions) {
        constructor() : this(ModerationOptions())

        private var autoBlur: Boolean = from.autoBlur

        fun autoBlur(value: Boolean): Builder = apply { autoBlur = value }
        fun build(): ModerationOptions = ModerationOptions(autoBlur)
    }

    private fun fields(): List<Any?> = listOf(autoBlur)
    override fun equals(other: Any?): Boolean = other is ModerationOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ModerationOptions(autoBlur=$autoBlur)"
}

/** Where call audio plays. */
enum class AudioRoute { SPEAKER, EARPIECE, WIRED_HEADSET, BLUETOOTH }

/** How the SDK handles the device's audio session. */
class AudioOptions(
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
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [AudioOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: AudioOptions) {
        constructor() : this(AudioOptions())

        private var manageAudio: Boolean = from.manageAudio
        private var defaultRoute: AudioRoute = from.defaultRoute

        fun manageAudio(value: Boolean): Builder = apply { manageAudio = value }
        fun defaultRoute(value: AudioRoute): Builder = apply { defaultRoute = value }
        fun build(): AudioOptions = AudioOptions(manageAudio, defaultRoute)
    }

    private fun fields(): List<Any?> = listOf(manageAudio, defaultRoute)
    override fun equals(other: Any?): Boolean = other is AudioOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "AudioOptions(manageAudio=$manageAudio, defaultRoute=$defaultRoute)"
}

/** Options for [Room.connect]. */
class ConnectOptions(
    /** Override the server URL (local development, proxies). By default it is derived from the token's region. */
    val rtcUrl: String? = null,
    /** Subscribe to every remote track as it is published. */
    val autoSubscribe: Boolean = true,
    /**
     * Called when the SDK needs a fresh connection token: on reconnection after the original
     * token has expired, after the server rejected it, and after a server restart. A call that
     * has not returned after 10 seconds is cancelled and counts as a failure.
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
    /**
     * Send and receive small text messages ([Room.sendMessage], [Room.messages]). They use a
     * connection of their own, opened after joining and only with this option; whatever happens
     * to it, the call goes on.
     */
    val messages: Boolean = false,
    /**
     * Turn adaptive stream on from the start: the same as calling [Room.autoPrioritizeVisible]
     * right after connecting. Default `null` (off).
     */
    val adaptiveStream: AdaptiveStreamOptions? = null,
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
class ConnectionInfo internal constructor(
    /** Signaling URL of the node in use (or last tried while connecting). */
    val url: String,
    val via: ConnectionVia,
    /** Id of the edge, when [via] is [ConnectionVia.EDGE]. */
    val edgeId: String? = null,
    /** Median round-trip time measured to this endpoint when it was chosen, when it was measured. */
    val rttMs: Double? = null,
    /** Id of the core, when [via] is [ConnectionVia.CORE]. */
    val coreId: String? = null,
) {
    internal fun copy(url: String = this.url, via: ConnectionVia = this.via, edgeId: String? = this.edgeId, rttMs: Double? = this.rttMs, coreId: String? = this.coreId): ConnectionInfo = ConnectionInfo(url, via, edgeId, rttMs, coreId)

    private fun fields(): List<Any?> = listOf(url, via, edgeId, rttMs, coreId)
    override fun equals(other: Any?): Boolean = other is ConnectionInfo && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ConnectionInfo(url=$url, via=$via, edgeId=$edgeId, rttMs=$rttMs, coreId=$coreId)"
}

/** Options for [LocalParticipant.publishCamera]. */
class CameraOptions(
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
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [CameraOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: CameraOptions) {
        constructor() : this(CameraOptions())

        private var deviceId: String? = from.deviceId
        private var facing: CameraFacing = from.facing
        private var width: Int = from.width
        private var height: Int = from.height
        private var frameRate: Int = from.frameRate
        private var maxBitrate: Int? = from.maxBitrate
        private var simulcast: Boolean = from.simulcast

        fun deviceId(value: String?): Builder = apply { deviceId = value }
        fun facing(value: CameraFacing): Builder = apply { facing = value }
        fun width(value: Int): Builder = apply { width = value }
        fun height(value: Int): Builder = apply { height = value }
        fun frameRate(value: Int): Builder = apply { frameRate = value }
        fun maxBitrate(value: Int?): Builder = apply { maxBitrate = value }
        fun simulcast(value: Boolean): Builder = apply { simulcast = value }
        fun build(): CameraOptions = CameraOptions(deviceId, facing, width, height, frameRate, maxBitrate, simulcast)
    }

    private fun fields(): List<Any?> = listOf(deviceId, facing, width, height, frameRate, maxBitrate, simulcast)
    override fun equals(other: Any?): Boolean = other is CameraOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "CameraOptions(deviceId=$deviceId, facing=$facing, width=$width, height=$height, frameRate=$frameRate, maxBitrate=$maxBitrate, simulcast=$simulcast)"
}

/** Options for [LocalParticipant.publishMicrophone]. */
class MicrophoneOptions(
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [MicrophoneOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: MicrophoneOptions) {
        constructor() : this(MicrophoneOptions())

        private var echoCancellation: Boolean = from.echoCancellation
        private var noiseSuppression: Boolean = from.noiseSuppression
        private var autoGainControl: Boolean = from.autoGainControl

        fun echoCancellation(value: Boolean): Builder = apply { echoCancellation = value }
        fun noiseSuppression(value: Boolean): Builder = apply { noiseSuppression = value }
        fun autoGainControl(value: Boolean): Builder = apply { autoGainControl = value }
        fun build(): MicrophoneOptions = MicrophoneOptions(echoCancellation, noiseSuppression, autoGainControl)
    }

    private fun fields(): List<Any?> = listOf(echoCancellation, noiseSuppression, autoGainControl)
    override fun equals(other: Any?): Boolean = other is MicrophoneOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "MicrophoneOptions(echoCancellation=$echoCancellation, noiseSuppression=$noiseSuppression, autoGainControl=$autoGainControl)"
}

/** Options for [LocalParticipant.publishScreen]. */
class ScreenOptions(
    val frameRate: Int = 15,
    /** Upper bound for the encoded bitrate, bits per second. Default: chosen from the resolution. */
    val maxBitrate: Int? = null,
    /**
     * Notification of the screen-share foreground service. Default: a minimal ongoing
     * notification in the channel `purpleume_screen_share`.
     */
    val notification: android.app.Notification? = null,
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [ScreenOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: ScreenOptions) {
        constructor() : this(ScreenOptions())

        private var frameRate: Int = from.frameRate
        private var maxBitrate: Int? = from.maxBitrate
        private var notification: android.app.Notification? = from.notification

        fun frameRate(value: Int): Builder = apply { frameRate = value }
        fun maxBitrate(value: Int?): Builder = apply { maxBitrate = value }
        fun notification(value: android.app.Notification?): Builder = apply { notification = value }
        fun build(): ScreenOptions = ScreenOptions(frameRate, maxBitrate, notification)
    }

    private fun fields(): List<Any?> = listOf(frameRate, maxBitrate, notification)
    override fun equals(other: Any?): Boolean = other is ScreenOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ScreenOptions(frameRate=$frameRate, maxBitrate=$maxBitrate, notification=$notification)"
}

/** Options for [LocalParticipant.publishTrack]. */
class PublishTrackOptions(
    /** What the track captures. Must match the track's kind (`MICROPHONE` is audio; `CAMERA` and `SCREEN` are video). */
    val source: TrackSource,
    /**
     * Upper bound for the encoded bitrate of a video track (`CAMERA` or `SCREEN`), bits per
     * second. Default: chosen by the SDK. Ignored for a `MICROPHONE` track: audio is sent at the
     * bitrate the Opus encoder chooses.
     */
    val maxBitrate: Int? = null,
    /**
     * Publish a `CAMERA` video track as simulcast, like [CameraOptions.simulcast]. Default
     * `false`, as in the Web SDK: a track you produced yourself is sent as it is. The SDK cannot
     * read the size of such a track, so it sends three layers and announces them without sizes.
     * Ignored for other sources; a screen share is never simulcast.
     */
    val simulcast: Boolean = false,
) {
    /** A builder that starts from this value (the replacement for `copy`). */
    fun newBuilder(): Builder = Builder(this)

    /** Builds a [PublishTrackOptions]; what is not set keeps its default. For Java and for changing one value of an existing one. */
    class Builder internal constructor(from: PublishTrackOptions) {
        constructor(source: TrackSource) : this(PublishTrackOptions(source))

        private var source: TrackSource = from.source
        private var maxBitrate: Int? = from.maxBitrate
        private var simulcast: Boolean = from.simulcast

        fun source(value: TrackSource): Builder = apply { source = value }
        fun maxBitrate(value: Int?): Builder = apply { maxBitrate = value }
        fun simulcast(value: Boolean): Builder = apply { simulcast = value }
        fun build(): PublishTrackOptions = PublishTrackOptions(source, maxBitrate, simulcast)
    }

    private fun fields(): List<Any?> = listOf(source, maxBitrate, simulcast)
    override fun equals(other: Any?): Boolean = other is PublishTrackOptions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "PublishTrackOptions(source=$source, maxBitrate=$maxBitrate, simulcast=$simulcast)"
}

/** What the connection token allows the local participant to do. */
class ParticipantPermissions internal constructor(
    val canPublish: Boolean,
    val canSubscribe: Boolean,
    val sources: List<TrackSource>,
    /**
     * May send messages ([Room.sendMessage]): the server offered messages for this session
     * (`joined.data`) and the token does not forbid it (`grants.message`). `false` on a server
     * without messages. (`0.1.0-beta.1` reports `true` also without the offer.)
     */
    val canSendMessages: Boolean = true,
) {
    private fun fields(): List<Any?> = listOf(canPublish, canSubscribe, sources, canSendMessages)
    override fun equals(other: Any?): Boolean = other is ParticipantPermissions && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ParticipantPermissions(canPublish=$canPublish, canSubscribe=$canSubscribe, sources=$sources, canSendMessages=$canSendMessages)"
}

/**
 * The limits the server applies to this room session (`joined.limits`), as it sent them. A field
 * is `null` when the server did not send it (an older server, or before the room joined). Read
 * from [Room.limits]; updated on every resume and rejoin. Since `0.1.0-beta.2`.
 */
class RoomLimits internal constructor(
    /** Most tracks this participant may publish at once. */
    val maxPublishTracks: Int? = null,
    /** Most tracks this participant may receive at once. */
    val maxSubscribeTracks: Int? = null,
    /** Most participants in the room. */
    val maxParticipants: Int? = null,
    /** Bitrate cap of a camera track, in bits per second (all simulcast layers together). `0` in an audio room. */
    val maxCameraBitrate: Int? = null,
    /** Bitrate cap of a screen share, in bits per second. `0` in an audio room. */
    val maxScreenBitrate: Int? = null,
    /**
     * The room's class, the token's `maxResolution`: `"audio"`, `"720p"`, `"1080p"` or `"2160p"`.
     * In an `"audio"` room video cannot be published: `publishCamera`, `publishScreen` and a video
     * `publishTrack` fail with `FORBIDDEN` before anything is captured. Treat unknown values as
     * opaque.
     */
    val maxResolution: String? = null,
    /** Largest message payload, in bytes. */
    val maxMessageBytes: Int? = null,
) {
    private fun fields(): List<Any?> = listOf(maxPublishTracks, maxSubscribeTracks, maxParticipants, maxCameraBitrate, maxScreenBitrate, maxResolution, maxMessageBytes)
    override fun equals(other: Any?): Boolean = other is RoomLimits && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "RoomLimits(maxPublishTracks=$maxPublishTracks, maxSubscribeTracks=$maxSubscribeTracks, maxParticipants=$maxParticipants, maxCameraBitrate=$maxCameraBitrate, maxScreenBitrate=$maxScreenBitrate, maxResolution=$maxResolution, maxMessageBytes=$maxMessageBytes)"
}

// ---------------------------------------------------------------------------
// Stats, regions, RTT
// ---------------------------------------------------------------------------

/** Normalized connection summary from [Room.getStats]. Values are `null` until measured. */
class RoomStats internal constructor(
    val rttMs: Double?,
    /** Fraction (0-1) of packets lost over the last few seconds, the worse of sending and receiving. */
    val packetLoss: Double?,
    val bitrateUp: Long,
    val bitrateDown: Long,
    val connectionType: ConnectionType?,
    /** Milliseconds since the Unix epoch. */
    val timestamp: Long,
) {
    private fun fields(): List<Any?> = listOf(rttMs, packetLoss, bitrateUp, bitrateDown, connectionType, timestamp)
    override fun equals(other: Any?): Boolean = other is RoomStats && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "RoomStats(rttMs=$rttMs, packetLoss=$packetLoss, bitrateUp=$bitrateUp, bitrateDown=$bitrateDown, connectionType=$connectionType, timestamp=$timestamp)"
}

/**
 * Latest moderation availability for a room ([Room.moderationStatus]), and where its frames
 * are analysed.
 */
class ModerationStatus internal constructor(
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
) {
    private fun fields(): List<Any?> = listOf(available, failMode, processedIn)
    override fun equals(other: Any?): Boolean = other is ModerationStatus && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "ModerationStatus(available=$available, failMode=$failMode, processedIn=$processedIn)"
}

/** A region rooms can live in, from [listRegions]. */
class RegionInfo internal constructor(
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
) {
    internal fun copy(id: String = this.id, name: String = this.name, status: String = this.status, pingUrl: String = this.pingUrl, moderationMode: String = this.moderationMode, moderationProcessedIn: String? = this.moderationProcessedIn, rtcUrl: String? = this.rtcUrl, edges: List<EdgeInfo> = this.edges, cores: List<RegionCore> = this.cores): RegionInfo = RegionInfo(id, name, status, pingUrl, moderationMode, moderationProcessedIn, rtcUrl, edges, cores)

    private fun fields(): List<Any?> = listOf(id, name, status, pingUrl, moderationMode, moderationProcessedIn, rtcUrl, edges, cores)
    override fun equals(other: Any?): Boolean = other is RegionInfo && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "RegionInfo(id=$id, name=$name, status=$status, pingUrl=$pingUrl, moderationMode=$moderationMode, moderationProcessedIn=$moderationProcessedIn, rtcUrl=$rtcUrl, edges=$edges, cores=$cores)"
}

/**
 * A core of a region (see [ConnectOptions.edge]): a site where rooms live (Fremont, Amsterdam).
 * Users normally connect through an edge; a core takes users directly only as a cover when no
 * edge can be used.
 */
class RegionCore internal constructor(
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
) {
    private fun fields(): List<Any?> = listOf(id, name, status, rtcUrl, pingUrl)
    override fun equals(other: Any?): Boolean = other is RegionCore && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "RegionCore(id=$id, name=$name, status=$status, rtcUrl=$rtcUrl, pingUrl=$pingUrl)"
}

/**
 * An edge media node of a region (see [ConnectOptions.edge]). Edges accept the region's
 * tokens and speak the same protocol as its home.
 */
class EdgeInfo internal constructor(
    /** Stable id of the edge, e.g. `"sjc-e1"`. */
    val id: String,
    /** Display name. */
    val name: String,
    /** Signaling URL of the edge. */
    val rtcUrl: String,
    /** Endpoint for [measureRtt]. */
    val pingUrl: String,
    /**
     * Location of the edge, e.g. `"nrt"`. Edges of one location share a network path; the SDK
     * sends all participants of a room to the same edge of a location. `null` when the server
     * lists none (the edge is then a location of its own).
     */
    val pop: String? = null,
) {
    private fun fields(): List<Any?> = listOf(id, name, rtcUrl, pingUrl, pop)
    override fun equals(other: Any?): Boolean = other is EdgeInfo && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "EdgeInfo(id=$id, name=$name, rtcUrl=$rtcUrl, pingUrl=$pingUrl, pop=$pop)"
}

/** Result of [measureRtt]. */
class RttResult internal constructor(
    val region: String?,
    /** Median round-trip time of the successful samples. */
    val rttMs: Double,
    val minMs: Double,
    /** Interquartile range of the successful samples. */
    val jitterMs: Double,
    val samples: List<Double>,
) {
    internal fun copy(region: String? = this.region, rttMs: Double = this.rttMs, minMs: Double = this.minMs, jitterMs: Double = this.jitterMs, samples: List<Double> = this.samples): RttResult = RttResult(region, rttMs, minMs, jitterMs, samples)

    private fun fields(): List<Any?> = listOf(region, rttMs, minMs, jitterMs, samples)
    override fun equals(other: Any?): Boolean = other is RttResult && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "RttResult(region=$region, rttMs=$rttMs, minMs=$minMs, jitterMs=$jitterMs, samples=$samples)"
}
