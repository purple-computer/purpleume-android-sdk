package com.purpleume.rtc

import android.content.Context
import com.purpleume.rtc.internal.CameraControl
import com.purpleume.rtc.internal.CloseAction
import com.purpleume.rtc.internal.CloseInfo
import com.purpleume.rtc.internal.Direction
import com.purpleume.rtc.internal.DroppingFlow
import com.purpleume.rtc.internal.EVENT_BUFFER
import com.purpleume.rtc.internal.IceCandidateInit
import com.purpleume.rtc.internal.IceServer
import com.purpleume.rtc.internal.IceState
import com.purpleume.rtc.internal.JOIN_TIMEOUT_MS
import com.purpleume.rtc.internal.LogSink
import com.purpleume.rtc.internal.Logger
import com.purpleume.rtc.internal.MediaCapture
import com.purpleume.rtc.internal.MediaHandle
import com.purpleume.rtc.internal.Negotiator
import com.purpleume.rtc.internal.OFFER_TIMEOUT_MS
import com.purpleume.rtc.internal.OPEN_TIMEOUT_MS
import com.purpleume.rtc.internal.RtcPeer
import com.purpleume.rtc.internal.RtcPeerEvents
import com.purpleume.rtc.internal.RtcPeerFactory
import com.purpleume.rtc.internal.RtcTransceiver
import com.purpleume.rtc.internal.SendEncoding
import com.purpleume.rtc.internal.SignalClosedException
import com.purpleume.rtc.internal.SignalingConnection
import com.purpleume.rtc.internal.SocketFactory
import com.purpleume.rtc.internal.StatsSample
import com.purpleume.rtc.internal.TokenClaims
import com.purpleume.rtc.internal.AdaptiveSettings
import com.purpleume.rtc.internal.ViewBinder
import com.purpleume.rtc.internal.ViewSight
import com.purpleume.rtc.internal.ViewWatcher
import com.purpleume.rtc.internal.adaptiveState
import com.purpleume.rtc.internal.lowerQuality
import com.purpleume.rtc.internal.cameraBitrate
import com.purpleume.rtc.internal.capBitrate
import com.purpleume.rtc.internal.classifyClose
import com.purpleume.rtc.internal.closeCodeForKicked
import com.purpleume.rtc.internal.decodeToken
import com.purpleume.rtc.internal.intendedLayers
import com.purpleume.rtc.internal.isExpired
import com.purpleume.rtc.internal.normalizeStats
import com.purpleume.rtc.internal.overrideUrl
import com.purpleume.rtc.internal.parseLayers
import com.purpleume.rtc.internal.qualityOf
import com.purpleume.rtc.internal.reasonWithoutRetry
import com.purpleume.rtc.internal.reconnectDelay
import com.purpleume.rtc.internal.regionUrl
import com.purpleume.rtc.internal.reconnectExhausted
import com.purpleume.rtc.internal.resolvePolicy
import com.purpleume.rtc.internal.resolveUrl
import com.purpleume.rtc.internal.screenBitrate
import com.purpleume.rtc.internal.screenEncodings
import com.purpleume.rtc.internal.screenShareSize
import com.purpleume.rtc.internal.sendEncodings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

/** How long `publish*` and `subscribe` wait for the server before failing with `timeout`. */
internal const val OPERATION_TIMEOUT_MS = 15_000L

/** A duration for a message: `12.3 s`. */
internal fun seconds(ms: Long): String = String.format(java.util.Locale.ROOT, "%.1f s", maxOf(0L, ms) / 1000.0)

/** How long [ConnectOptions.getToken] may take before the attempt counts as failed. */
internal const val TOKEN_TIMEOUT_MS = 10_000L
private const val QUALITY_INTERVAL_MS = 5_000L

/** ICE often recovers from `disconnected` by itself; restart only when it does not. */
private const val ICE_DISCONNECTED_GRACE_MS = 3_000L
internal const val SDK_VERSION = "0.1.0-beta.5"

/** `trackModerationStatus` (and `moderation` paused) messages kept for tracks of our own whose sid the answer has not told us yet. */
private const val MAX_EARLY_STATUS = 16

/** What a `trackModerationStatus`, or a `moderation` paused ([pause] set), said about one track. */
private class TrackStatus(
    val moderation: TrackModerationState,
    val reason: String?,
    val failMode: ModerationFailMode,
    val pause: ModerationPause? = null,
)

private val RFC3339 = Regex("""(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?([Zz]|[+-]\d{2}:\d{2})""")

/**
 * An RFC 3339 time (`2027-01-07T00:00:00Z`, with or without a fraction, `Z` or an offset) in
 * milliseconds since the Unix epoch; `null` when absent or malformed (java.time needs Android 8).
 */
internal fun rfc3339Millis(raw: Any?): Long? {
    val g = RFC3339.matchEntire(raw as? String ?: return null)?.groupValues ?: return null
    val cal = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.ROOT).apply {
        isLenient = false
        clear()
        // A leap second (`:60`) is taken as the last second of its minute.
        set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), minOf(g[6].toInt(), 59))
        set(java.util.Calendar.MILLISECOND, g[7].take(3).padEnd(3, '0').toInt())
    }
    val base = runCatching { cal.timeInMillis }.getOrNull() ?: return null
    val off = g[8]
    if (off == "Z" || off == "z") return base
    val minutes = off.substring(1, 3).toInt() * 60 + off.substring(4, 6).toInt()
    return if (off[0] == '-') base + minutes * 60_000L else base - minutes * 60_000L
}

/**
 * The pause in a `Track.moderationPause` object or a `moderation` paused message. Any reason is
 * passed on (new ones appear without a new SDK); a missing one is `""`.
 */
private fun pauseOf(obj: JSONObject?): ModerationPause =
    ModerationPause((obj?.opt("reason") as? String) ?: "", rfc3339Millis(obj?.opt("resumesAt")))

/** Everything a room needs from the outside world. Tests pass fakes; [Room.connect] passes the real ones. */
internal class RoomDeps(
    /** A scope on a single-threaded dispatcher: all room state is confined to it. */
    val scope: CoroutineScope,
    val sockets: SocketFactory,
    val peers: RtcPeerFactory,
    val capture: MediaCapture,
    val binder: ViewBinder,
    val now: () -> Long,
    val random: () -> Double,
    val logSink: LogSink,
    /** Diagnostic platform string of `join.client.platform`, e.g. `android/34`. */
    val platform: String,
    /** True while something (a foreground service) keeps the process alive in the background. */
    val keepsAliveInBackground: () -> Boolean = { false },
    /** Called once when the room reached `DISCONNECTED`. */
    val onFinalized: () -> Unit = {},
    /**
     * Where to connect in a region, best first, ending with the home ([ConnectOptions.edge]):
     * `(region, homeUrl, apiUrl, exclude, room)`, room being the token's room or `""`. `null`:
     * always the home.
     */
    val chooseEndpoints: (suspend (region: String, homeUrl: String, apiUrl: String, exclude: List<String>, room: String) -> List<ConnectionInfo>)? = null,
    /** Watches the views of remote video for adaptive stream. The default watches nothing. */
    val watcher: ViewWatcher = ViewWatcher { _, _, _ -> {} },
)

/** One view adaptive stream watches, and what it showed the last time it was reported. */
private class WatchedView(val publication: RemoteTrackPublication) {
    var sight = ViewSight(visible = true, heightPx = null)
    var stop: () -> Unit = {}
}

/** One run of adaptive stream, from [Room.autoPrioritizeVisible] until it is stopped. */
private class AdaptiveRun(val settings: AdaptiveSettings) {
    val views = LinkedHashMap<Any, WatchedView>()
    val dirty = LinkedHashSet<RemoteTrackPublication>()
    var flush: Job? = null
}

/** Something the local participant publishes, or is about to. Survives a rejoin. */
private class PubSlot(
    val source: TrackSource,
    val kind: TrackKind,
    val media: MediaHandle,
    /** The SDK captured the track and releases it when the publication ends. */
    val owned: Boolean,
    val encodings: List<SendEncoding>,
    /** What `publications[].layers` announces: decided once, with the encodings. `null` for a single encoding. */
    val layers: List<TrackLayer>?,
    var transceiver: RtcTransceiver,
) {
    var deferred = CompletableDeferred<LocalTrackPublication>()
    var publication: LocalTrackPublication? = null

    /**
     * The user muted the track (`setMuted`, or the SDK's own background mute). Kept apart from
     * the server's mute: a mute the server lifts leaves the user's own in force.
     */
    var userMuted = false

    /** The server muted the track (REST): only the server can unmute it. */
    var serverMuted = false

    /** The track sid the server's mute was last stated for (see `onOwnTrackMuted`). */
    var serverMutedSid: String? = null

    /** The SDK muted the camera when the app went to the background; it unmutes it on return. */
    var backgroundMuted = false

    /** Views to hand to the next Track object after a rejoin. */
    var carry: List<Any> = emptyList()

    /** When an offer first carried this track (`RoomDeps.now`), for the timeout message. */
    var offeredAt: Long? = null
}

/** A remote track the client receives, or asked to receive. */
private class SubSlot(
    val publication: RemoteTrackPublication,
    val participant: RemoteParticipant,
    val transceiver: RtcTransceiver,
    val order: Long,
) {
    val deferred = CompletableDeferred<Track>()

    /**
     * The offer that bound this subscription has been answered. Only then may
     * `subscriptionQuality` address its mid (protocol section 3.2).
     */
    var established = false

    /** The quality the server was last told for this binding. */
    var sentQuality = VideoQuality.AUTO
}

/**
 * Before `joined`, a failure that says the node itself cannot take us (unreachable, going
 * away, restarting, full): the next endpoint of the region is worth a try.
 */
private fun nodeUnavailable(f: JoinFailure): Boolean {
    val c = f.closeCode
    return c == null || c == 1001 || c == 1006 || c == 1011 || c == 1012 || c == 1013 || c == 4002 || c == 4503
}

/** A failed attempt to open a connection and join. */
private class JoinFailure(
    val error: PurpleumeException,
    /** Close code that decides the retry policy; `null` for a plain network failure. */
    val closeCode: Int?,
    val retryAfterMs: Long? = null,
) : Exception(error.message)

/** Thrown inside an offer cycle whose connection was replaced underneath it. */
private fun stale() = err(PurpleumeErrorCode.ABORTED, "negotiation was superseded")

private fun notConnected() = err(PurpleumeErrorCode.NOT_CONNECTED, "the room is not connected")

/**
 * A connection to one room as one participant.
 *
 * Create with [Room.connect]. A room object is single-use: once `DISCONNECTED`, connect again
 * to get a new one. All members are safe to use from any thread; suspend functions may be
 * called from any dispatcher.
 */
class Room private constructor(
    private var token: String,
    private var claims: TokenClaims,
    /** Where to try, best first; the home is last. */
    private var endpoints: List<ConnectionInfo>,
    private val options: ConnectOptions,
    private val deps: RoomDeps,
) : SubscriptionHost, PublishHost {

    companion object {
        /**
         * Join the room named in the token. The server is chosen from the token's region.
         * Returns once joined, with [remoteParticipants] already populated; nothing is
         * published until you call a `publish*` method. Cancelling the calling coroutine
         * aborts the connect.
         *
         * @param context any context; the application context is kept.
         * @param token connection token minted by your server. Never an API key.
         * @throws PurpleumeException `INVALID_TOKEN`, `UNAUTHORIZED`, `FORBIDDEN`,
         * `ACCOUNT_SUSPENDED`, `REGION_AT_CAPACITY`, `RATE_LIMITED`, `LIMIT_EXCEEDED`,
         * `CONNECTION_FAILED`, `TIMEOUT`.
         */
        suspend fun connect(context: Context, token: String, options: ConnectOptions = ConnectOptions()): Room =
            com.purpleume.rtc.android.Platform.connect(context.applicationContext, token, options)

        /** Entry point shared by [connect] and the JVM tests. */
        internal suspend fun connectWith(token: String, options: ConnectOptions, deps: RoomDeps): Room {
            val claims = decodeToken(token)
            val endpoints = endpointsFor(claims, options, deps, null)
            val room = Room(token, claims, endpoints, options, deps)
            try {
                withContext(deps.scope.coroutineContext.minusKey(Job)) {
                    room.start()
                    // The application gets the room from here: keep its events until it
                    // collects them. On the room's dispatcher, so no event slips between.
                    room._events.holdForFirstCollector()
                }
            } catch (c: CancellationException) {
                // Cancelled just as the room was joined: nobody gets the room to disconnect it.
                withContext(NonCancellable) { room.disconnect() }
                throw c
            }
            return room
        }

        /**
         * Where to connect for [claims], best first, ending with the region's URL: an explicit
         * `rtcUrl`, the region's URL alone ([EdgeMode.OFF]), or the region's edges (then its cores
         * as a cover) by measurement.
         */
        private suspend fun endpointsFor(claims: TokenClaims, options: ConnectOptions, deps: RoomDeps, exclude: String?): List<ConnectionInfo> {
            val rtcUrl = options.rtcUrl
            if (!rtcUrl.isNullOrEmpty()) return listOf(ConnectionInfo(overrideUrl(rtcUrl), ConnectionVia.HOME))
            val home = ConnectionInfo(regionUrl(claims.region), ConnectionVia.HOME)
            val choose = deps.chooseEndpoints
            if (options.edge == EdgeMode.OFF || choose == null) return listOf(home)
            val list = try {
                choose(claims.region, home.url, options.apiUrl, listOfNotNull(exclude), claims.room ?: "")
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                // Choosing never makes a connect fail: the home is always there.
                emptyList()
            }
            return list.ifEmpty { listOf(home) }
        }
    }

    /** Signaling URL in use (or being tried). */
    private var url: String = endpoints.firstOrNull()?.url ?: regionUrl(claims.region)

    /**
     * The node the room is connected to: normally one of the region's edges, a core while no
     * edge can be used ([ConnectOptions.edge]). Changes only when a reconnect moves the room to
     * another node.
     */
    @Volatile
    var connectionInfo: ConnectionInfo = endpoints.firstOrNull() ?: ConnectionInfo(url, ConnectionVia.HOME)
        private set

    private fun setEndpoint(e: ConnectionInfo) {
        url = e.url
        connectionInfo = e
    }

    private val scope = deps.scope
    private val dispatcher = deps.scope.coroutineContext.minusKey(Job)
    private val log = Logger(options.logLevel, deps.logSink)

    private val _state = MutableStateFlow(RoomState.CONNECTING)
    private val _events = DroppingFlow<RoomEvent>(EVENT_BUFFER) { lost ->
        log.warn("room.events dropped $lost events: a collector is too slow (up to $EVENT_BUFFER are buffered); this warning is shown once")
    }

    /** Current lifecycle state. */
    val state: StateFlow<RoomState> = _state.asStateFlow()

    /**
     * Room events. A hot flow without replay. The first collector also receives what happened
     * since [connect] returned, so that nothing is lost between `connect` and the first
     * `collect`; later collectors see events from when they start. Up to 256 are buffered for a
     * slow collector (and before the first one), then the oldest are dropped, with a warning in
     * the log the first time.
     */
    val events: SharedFlow<RoomEvent> = _events

    private val _messages = DroppingFlow<RoomMessage>(EVENT_BUFFER) { lost ->
        log.warn("room.messages dropped $lost messages: a collector is too slow (up to $EVENT_BUFFER are buffered); this warning is shown once")
    }
    private val _messagesState = MutableStateFlow(MessagesState.OFF)

    /**
     * Messages that arrive ([ConnectOptions.messages]). A hot flow without replay, apart from
     * [events] so that a busy chat cannot push those out: up to 256 are buffered for a slow
     * collector, then the oldest are dropped, with a warning in the log the first time.
     */
    val messages: SharedFlow<RoomMessage> = _messages

    /**
     * Whether messages can be sent and received right now. From `CONNECTING` back to `OPEN`
     * means that messages may have been missed in between.
     */
    val messagesState: StateFlow<MessagesState> = _messagesState.asStateFlow()

    /** Test hook: sees every event synchronously, on the room's dispatcher. */
    internal var eventTap: ((RoomEvent) -> Unit)? = null

    /** Room name, from the token. */
    @Volatile
    var name: String = claims.room ?: ""
        private set

    /** Id of this room session (`rm_...`). */
    @Volatile
    var sid: String = ""
        private set

    /** Region the room lives in. */
    @Volatile
    var region: String = claims.region
        private set

    /** You. */
    lateinit var localParticipant: LocalParticipant
        private set

    /** Everyone else, keyed by identity (an immutable snapshot). */
    @Volatile
    var remoteParticipants: Map<String, RemoteParticipant> = emptyMap()
        private set

    /**
     * The limits the server applies to this session (`joined.limits`), updated on every resume
     * and rejoin. [RoomLimits.maxResolution] `"audio"` means video cannot be published.
     */
    @Volatile
    var limits: RoomLimits = RoomLimits()
        private set

    /** Latest moderation availability for this room, and where its frames are analysed. */
    @Volatile
    var moderationStatus: ModerationStatus = ModerationStatus(true, ModerationFailMode.OPEN)
        private set

    /**
     * Audio routing for this room (speaker, earpiece, wired, Bluetooth). `null` when
     * [AudioOptions.manageAudio] is off.
     */
    @Volatile
    var audio: AudioRouter? = null
        internal set

    @Volatile
    private var moderationEnabled = false

    @Volatile
    override var unmoderatedReason: String? = null
        private set

    override val videoModerated: Boolean get() = moderationEnabled && moderationStatus.available

    /** Status of tracks of our own that arrived before the answer named them. */
    private val earlyStatus = LinkedHashMap<String, TrackStatus>()

    /** Server mutes (`trackMuted {by: "server"}`) of tracks of our own that arrived before the answer named them. */
    private val earlyMute = LinkedHashMap<String, Boolean>()

    /** Tracks that were paused when the session was resumed and that the server has not confirmed yet. */
    private val pauseUnconfirmed = LinkedHashSet<RemoteTrackPublication>()
    private val bySid = HashMap<String, RemoteParticipant>()

    private val autoSubscribe = options.autoSubscribe
    private val autoBlur = options.moderation.autoBlur
    private val policy = resolvePolicy(options.reconnect)
    private val getToken = options.getToken

    /** Only with [ConnectOptions.messages]. */
    private val messageConnection: MessageConnection? = if (!options.messages) {
        null
    } else {
        MessageConnection(scope, deps.sockets, log, deps.now, deps.random, _messagesState) { m ->
            m.participant = m.from?.let { bySid[it.sid] }
            _messages.tryEmit(m)
        }
    }

    /** Nothing that goes wrong with the messages may reach the call. */
    private fun onMessages(block: MessageConnection.() -> Unit) {
        try {
            messageConnection?.block()
        } catch (e: Throwable) {
            log.error("messages failed", e)
        }
    }

    private var signal: SignalingConnection? = null

    /** A connection that is still opening or joining, so it can be cancelled. */
    private var connecting: SignalingConnection? = null
    private var pc: RtcPeer? = null
    private val negotiator = Negotiator(scope, {
        try {
            performOffer(it)
        } finally {
            setOfferStage("idle")
        }
    }) { _state.value == RoomState.CONNECTED && pc != null && signal?.isOpen == true }
    private var resumeToken = ""
    private var resumeWindowMs = 60_000L
    private var maxCameraBitrate = 0
    private var maxScreenBitrate = 0

    private val pubSlots = ArrayList<PubSlot>()

    /**
     * The sources whose capture is being started by a publish call. A
     * second call for the same source while the first one is still opening the device is refused
     * before it captures: a second capture of the camera would take it from the first one, which
     * would then be published without frames. Confined to the room's dispatcher.
     */
    private val claimed = HashSet<TrackSource>()
    private val subSlots = LinkedHashMap<String, SubSlot>()
    private var subOrder = 0L

    // Transceivers made inactive whose mid the server has not seen inactive yet. They join the
    // idle pool only after an offer told the server; reusing one earlier would keep the old
    // track sid alive on the server.
    private val releasing = LinkedHashMap<RtcTransceiver, Pair<Boolean, TrackKind>>()

    // Separate pools: a mid that received must never be reused for sending.
    private val idleSend = ArrayList<Pair<RtcTransceiver, TrackKind>>()
    private val idleRecv = ArrayList<Pair<RtcTransceiver, TrackKind>>()
    private val pendingCandidates = ArrayList<IceCandidateInit>()
    private val pendingMutes = LinkedHashMap<Int, Pair<PubSlot, Boolean>>()

    /** Ids of `subscriptionQuality` messages: an error for one of them is not worth a warning. */
    private val qualityIds = LinkedHashSet<Int>()

    private var loopId = 0
    private var restartJob: Job? = null
    private var iceJob: Job? = null
    private var monitorJob: Job? = null
    private var lastSample: StatsSample? = null
    private var inBackground = false
    private var warnedBackgroundMicrophone = false

    // --- public surface ------------------------------------------------------

    /**
     * Take a normalized summary of the connection.
     *
     * @throws PurpleumeException `NOT_CONNECTED` unless the state is `CONNECTED`.
     */
    suspend fun getStats(): RoomStats = onRoom {
        val peer = pc
        if (_state.value != RoomState.CONNECTED || peer == null) throw notConnected()
        sampleStats(peer)
    }

    /**
     * Send a small text message to everyone else in the room, or to the identities in [to] (up
     * to 16). Returns when the server has accepted it. Messages are not stored: they reach
     * whoever has messages open at that moment. After `TIMEOUT` or `CONNECTION_FAILED` it may
     * have been delivered all the same.
     *
     * @param payload 1 to 4096 bytes of UTF-8.
     * @param topic tells kinds of messages apart, for example `"chat"`: 1 to 64 letters, digits or `_ . : -`.
     * @throws PurpleumeException `NOT_CONNECTED` (see [messagesState]), `INVALID_REQUEST`,
     * `FORBIDDEN` (the token does not allow it), `NOT_FOUND` (none of [to] is in the room),
     * `RATE_LIMITED`, `TIMEOUT`, `CONNECTION_FAILED`.
     */
    suspend fun sendMessage(payload: String, topic: String? = null, to: List<String>? = null): SentMessage = onRoom {
        val m = messageConnection
            ?: throw err(PurpleumeErrorCode.NOT_CONNECTED, "connect with ConnectOptions(messages = true) to use messages", retryable = false)
        m.send(payload, topic, to)
    }

    /**
     * Adaptive stream: let what is on screen decide what is received. Off by default.
     *
     * For every remote video track attached through [Track.attach], the SDK watches its views
     * (position on screen and size, at each frame the window draws) and
     * - puts tracks with a view on screen ahead of those scrolled away or hidden, within the same
     *   [RemoteTrackPublication.priority];
     * - requests [VideoQuality.LOW] while no view is visible or the view is at most
     *   [AdaptiveStreamOptions.lowMaxHeight] pixels high, [VideoQuality.MEDIUM] up to
     *   [AdaptiveStreamOptions.mediumMaxHeight], and no cap above that.
     *
     * [RemoteTrackPublication.setQuality] still applies as an upper bound, and tracks you render
     * yourself (sinks on [Track.mediaStreamTrack]) are left alone. Calling it again replaces the
     * previous options. Call [AutoCloseable.close] on the result to turn it off; what it asked for
     * is then undone. Never throws.
     */
    fun autoPrioritizeVisible(options: AdaptiveStreamOptions = AdaptiveStreamOptions()): AutoCloseable {
        val run = AdaptiveRun(AdaptiveSettings(options))
        scope.launch { startAdaptive(run) }
        return AutoCloseable { scope.launch { if (adaptive === run) stopAdaptive() } }
    }

    /**
     * Leave the room: stops tracks the SDK captured, detaches all tracks, and emits
     * `Disconnected(CLIENT_INITIATED)`. Safe to call in any state and more than once. Never throws.
     */
    suspend fun disconnect() {
        try {
            onRoom {
                if (_state.value == RoomState.DISCONNECTED) return@onRoom
                // `leave` releases the session at once instead of holding it for the resume window.
                signal?.takeIf { it.isOpen }?.send(JSONObject().put("type", "leave"))
                finalize(DisconnectReason.CLIENT_INITIATED, null)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            log.error("disconnect failed", e)
        }
    }

    private suspend fun <T> onRoom(block: suspend () -> T): T = withContext(dispatcher) { block() }

    private fun emit(event: RoomEvent) {
        try {
            eventTap?.invoke(event)
        } catch (e: Throwable) {
            log.error("event tap failed", e)
        }
        _events.tryEmit(event)
    }

    // --- connecting ----------------------------------------------------------

    private suspend fun start() {
        if (endpoints.isEmpty()) endpoints = listOf(ConnectionInfo(url, ConnectionVia.HOME))
        try {
            var i = 0
            while (true) {
                val endpoint = endpoints[i]
                setEndpoint(endpoint)
                try {
                    val (s, joined) = openAndJoin(token, null)
                    adopt(s, joined, askedResume = false, initial = true)
                    options.adaptiveStream?.let { startAdaptive(AdaptiveRun(AdaptiveSettings(it))) }
                    return
                } catch (e: JoinFailure) {
                    // Before `joined`, an unreachable or unavailable node is passed over for the next one.
                    if (!nodeUnavailable(e) || i + 1 >= endpoints.size) throw e
                    log.info("${endpoint.url} is unavailable, trying the next endpoint", e.error)
                    i++
                }
            }
        } catch (e: JoinFailure) {
            abandon()
            throw e.error
        } catch (c: CancellationException) {
            abandon()
            throw c
        } catch (e: Throwable) {
            abandon()
            throw toError(e, PurpleumeErrorCode.CONNECTION_FAILED)
        }
    }

    /** A connect that never produced a room: nothing to report, only to release. */
    private fun abandon() {
        _state.value = RoomState.DISCONNECTED
        runCatching { deps.onFinalized() }
    }

    /** Open a socket and join. Throws a [JoinFailure]. */
    private suspend fun openAndJoin(token: String, resume: Pair<String, String>?): Pair<SignalingConnection, JSONObject> {
        val s = SignalingConnection(url, log, scope, deps.now, deps.sockets)
        connecting = s
        try {
            try {
                s.open(OPEN_TIMEOUT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw joinFailure(e, unreachableMessage(url))
            }
            log.debug(if (resume != null) "joining (resume)" else "joining", mapOf("url" to url))
            val join = JSONObject().put("type", "join").put("token", token)
            if (resume != null) join.put("resume", JSONObject().put("participantSid", resume.first).put("resumeToken", resume.second))
            join.put("client", JSONObject().put("sdk", "android").put("version", SDK_VERSION).put("platform", deps.platform))
            val reply = try {
                s.request(join, JOIN_TIMEOUT_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw joinFailure(e, "the connection closed before the room was joined")
            }
            if (reply.optString("type") == "error") {
                // The close code is authoritative; it follows the fatal error at once.
                val info = s.waitClosed(1000)
                val error = fromWireError(reply)
                val code = if (info != null && !info.local) info.code else closeCodeForWire(reply.optString("code"))
                throw JoinFailure(error, code, error.retryAfterMs)
            }
            if (!isJoined(reply)) {
                throw JoinFailure(err(PurpleumeErrorCode.INTERNAL, "unexpected reply to join", retryable = false), 4400)
            }
            return s to reply
        } catch (c: CancellationException) {
            s.leave()
            throw c
        } catch (e: Throwable) {
            s.close()
            throw e
        } finally {
            if (connecting === s) connecting = null
        }
    }

    /**
     * The text of the error for a WebSocket that did not open. The socket gives no
     * usable reason, so the text names the host and the usual cause: on a network
     * that passes plain HTTPS, a proxy, a firewall or a VPN can still stop WebSocket
     * connections.
     */
    private fun unreachableMessage(url: String): String {
        val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
        return "the server could not be reached" +
            (if (host.isNotEmpty()) ": no WebSocket connection to $host" else "") +
            ". A proxy, a firewall or a VPN may be blocking it; test the network at https://purpleume.com/network-test/"
    }

    private fun joinFailure(e: Exception, message: String): JoinFailure {
        if (e is JoinFailure) return e
        if (e is SignalClosedException) {
            val info = e.info
            val fatal = info.fatalError
            if (fatal != null) {
                val error = fromWireError(fatal)
                return JoinFailure(error, if (info.local) closeCodeForWire(fatal.optString("code")) else info.code, error.retryAfterMs)
            }
            if (info.local) return JoinFailure(err(PurpleumeErrorCode.CONNECTION_FAILED, message), null)
            return JoinFailure(err(codeForClose(info.code), info.kickedMessage ?: "$message (close code ${info.code})", reason = info.kickedReason), info.code)
        }
        return JoinFailure(toError(e, PurpleumeErrorCode.CONNECTION_FAILED, message), null)
    }

    private fun isJoined(m: JSONObject): Boolean {
        val p = m.optJSONObject("participant")
        return m.optString("type") == "joined" && p?.opt("sid") is String && p.opt("identity") is String &&
            m.optJSONObject("room")?.opt("sid") is String && m.optJSONArray("participants") != null
    }

    private fun parseLimits(o: JSONObject): RoomLimits {
        fun int(k: String) = (o.opt(k) as? Number)?.toInt()
        return RoomLimits(
            maxPublishTracks = int("maxPublishTracks"),
            maxSubscribeTracks = int("maxSubscribeTracks"),
            maxParticipants = int("maxParticipants"),
            maxCameraBitrate = int("maxCameraBitrate"),
            maxScreenBitrate = int("maxScreenBitrate"),
            maxResolution = (o.opt("maxResolution") as? String)?.ifEmpty { null },
            maxMessageBytes = int("maxMessageBytes"),
        )
    }

    private fun permissionsOf(joined: JSONObject): ParticipantPermissions {
        val g = joined.optJSONObject("participant")?.optJSONObject("grants")
        val sources = g?.optJSONArray("sources")?.let { a -> (0 until a.length()).mapNotNull { TrackSource.of(a.opt(it)) } }
        return ParticipantPermissions(
            canPublish = g?.opt("publish") != false,
            canSubscribe = g?.opt("subscribe") != false,
            sources = sources ?: TrackSource.entries.toList(),
            // Like the Go and Python SDKs: only a session the server offered messages for can send.
            canSendMessages = joined.optJSONObject("data") != null && g?.opt("message") != false,
        )
    }

    private fun parseIceServers(raw: JSONArray?): List<IceServer>? {
        raw ?: return null
        return (0 until raw.length()).mapNotNull { i ->
            val o = raw.optJSONObject(i) ?: return@mapNotNull null
            val urls = when (val u = o.opt("urls")) {
                is JSONArray -> (0 until u.length()).mapNotNull { u.opt(it) as? String }
                is String -> listOf(u)
                else -> emptyList()
            }
            if (urls.isEmpty()) null else IceServer(urls, o.opt("username") as? String, o.opt("credential") as? String)
        }
    }

    /** Make [s] the room's connection and apply what `joined` says. */
    private fun adopt(s: SignalingConnection, joined: JSONObject, askedResume: Boolean, initial: Boolean) {
        signal = s
        resumeToken = joined.optString("resumeToken", "")
        (joined.opt("resumeWindowMs") as? Number)?.let { resumeWindowMs = it.toLong() }
        joined.optJSONObject("limits")?.let {
            val l = parseLimits(it)
            limits = l
            l.maxCameraBitrate?.let { b -> maxCameraBitrate = b }
            l.maxScreenBitrate?.let { b -> maxScreenBitrate = b }
        }
        pendingMutes.clear()
        qualityIds.clear()
        s.onMessage = { m -> handleMessage(s, m) }
        s.onClose = { info -> handleSignalClose(s, info) }
        s.startKeepalive(joined.optLong("pingIntervalMs", 10_000))

        val before = moderationStatus
        val mod = joined.optJSONObject("moderation")
        moderationEnabled = mod?.opt("enabled") == true
        // Only meaningful while moderation is off for us; any string is passed on.
        unmoderatedReason = if (moderationEnabled) null else (mod?.opt("unmoderatedReason") as? String)?.ifEmpty { null }
        moderationStatus = ModerationStatus(
            mod?.opt("available") != false,
            ModerationFailMode.of(mod?.opt("failMode")),
            // Absent: the server did not say, or frames are analysed nowhere.
            (mod?.opt("processedIn") as? String)?.ifEmpty { null },
        )
        earlyStatus.clear()
        earlyMute.clear()

        val lp = joined.getJSONObject("participant")
        val resumed = askedResume && joined.opt("resumed") == true && pc != null &&
            ::localParticipant.isInitialized && lp.optString("sid") == localParticipant.sid
        _state.value = RoomState.CONNECTED
        if (resumed) applyResumed(joined) else applyFresh(joined)
        settleAvailability(ownOnly = true)
        startMonitor()
        if (!initial) {
            if (before != moderationStatus) emitModerationStatus()
            emit(RoomEvent.Reconnected(resumed))
        }
        onMessages { update(url, lp.optString("sid"), joined.optJSONObject("data")) }
        // Messages that arrived between `joined` and this point (for example the
        // `subscriptionPaused` the server repeats after a resume) are handled now, in order.
        s.adopted()
    }

    private fun emitModerationStatus() {
        val now = moderationStatus
        emit(RoomEvent.ModerationStatus(now.available, now.failMode, now.processedIn))
    }

    /**
     * A new session: on first connect, or when a reconnect could not resume. Everything tied
     * to the old PeerConnection is discarded; what the application had published and
     * subscribed to is set up again.
     */
    private fun applyFresh(joined: JSONObject) {
        val lp = joined.getJSONObject("participant")
        if (!::localParticipant.isInitialized) {
            localParticipant = LocalParticipant(
                lp.getString("sid"), lp.getString("identity"), lp.opt("name") as? String, lp.opt("metadata") as? String,
                permissionsOf(joined), this,
            )
        } else {
            localParticipant.sid = lp.getString("sid")
            localParticipant.name = lp.opt("name") as? String
            localParticipant.metadata = lp.opt("metadata") as? String
            localParticipant.permissions = permissionsOf(joined)
        }
        val room = joined.getJSONObject("room")
        name = room.optString("name", name)
        sid = room.getString("sid")
        (joined.opt("region") as? String)?.let { region = it }

        // Remember what was subscribed (and how), by who and what: sids do not survive.
        class Wanted(val subscribed: Boolean, val quality: VideoQuality, val priority: Int)

        val wanted = HashMap<String, Wanted>()
        fun key(identity: String, source: TrackSource, kind: TrackKind) = "$identity\n${source.value}\n${kind.value}"
        for (p in remoteParticipants.values) {
            for (pub in p.publications.values) wanted[key(p.identity, pub.source, pub.kind)] = Wanted(pub.subscribed, pub.quality, pub.priority)
        }
        // A new session starts with nothing paused; the server says what is.
        pauseUnconfirmed.clear()
        for (p in remoteParticipants.values) dropPublications(p, false)
        for (slot in pubSlots) {
            val pub = slot.publication
            if (pub != null) {
                slot.carry = pub.track.releaseViews()
                slot.publication = null
                localParticipant.publications -= pub.sid
                emit(RoomEvent.TrackUnpublished(localParticipant, pub))
            }
            if (slot.deferred.isCompleted) slot.deferred = CompletableDeferred()
            // The new session's track is a new one: a mute by the server did not come along (the
            // server tells the new publication if it still holds one). The user's own mute
            // stands and is sent with the publication.
            slot.serverMuted = false
            slot.serverMutedSid = null
            slot.media.enabled = !slot.userMuted
        }
        val wire = wireParticipants(joined)
        val incoming = wire.map { it.optString("identity") }.toSet()
        for (p in remoteParticipants.values.toList()) if (p.identity !in incoming) removeParticipant(p, false)
        bySid.clear()

        closePeer()
        createPeer(parseIceServers(joined.optJSONArray("iceServers")) ?: emptyList())
        negotiator.reset()
        for (slot in pubSlots) {
            try {
                slot.transceiver = sendTransceiver(slot.media, slot.kind, slot.encodings)
            } catch (e: Exception) {
                log.error("could not republish a track", e)
            }
        }

        for (w in wire) {
            val identity = w.optString("identity")
            val existing = remoteParticipants[identity]
            if (existing == null) {
                addParticipant(w)
                continue
            }
            existing.sid = w.optString("sid")
            existing.name = w.opt("name") as? String
            existing.metadata = w.opt("metadata") as? String
            bySid[existing.sid] = existing
            for (t in wireTracks(w)) {
                val source = TrackSource.of(t.opt("source"))!!
                val kind = TrackKind.of(t.opt("kind"))!!
                val prior = wanted[key(identity, source, kind)]
                addPublication(existing, t, prior?.subscribed ?: autoSubscribe, prior?.quality, prior?.priority)
            }
        }
        if (pubSlots.isNotEmpty()) negotiator.request()
        negotiator.kick()
    }

    /**
     * The session was resumed. Events sent during the gap were not replayed, so the room is
     * reconciled against `joined.participants`, then ICE is restarted with an offer that
     * repeats the complete state.
     */
    private fun applyResumed(joined: JSONObject) {
        val lp = joined.getJSONObject("participant")
        localParticipant.name = lp.opt("name") as? String
        localParticipant.metadata = lp.opt("metadata") as? String
        localParticipant.permissions = permissionsOf(joined)

        // Our own tracks are not in `joined.participants`; what happened to them during the gap
        // is stated in `participant.tracks`. A server that predates the member sends none: the
        // local state stays as it was.
        lp.optJSONArray("tracks")?.let { own ->
            for (i in 0 until own.length()) own.optJSONObject(i)?.let { reconcileOwnTrack(it) }
        }

        val wire = wireParticipants(joined)
        val incoming = wire.map { it.optString("sid") }.toSet()
        for (p in remoteParticipants.values.toList()) if (p.sid !in incoming) removeParticipant(p, true)
        for (w in wire) {
            val p = bySid[w.optString("sid")]
            if (p == null) {
                addParticipant(w)
                continue
            }
            p.name = w.opt("name") as? String
            p.metadata = w.opt("metadata") as? String
            val tracks = wireTracks(w).associateBy { it.optString("sid") }
            for (pub in p.publications.values.toList()) if (pub.sid !in tracks) removePublication(p, pub, true)
            for (t in tracks.values) {
                val pub = p.publications[t.optString("sid")]
                if (pub == null) {
                    addPublication(p, t, autoSubscribe, null, null)
                    continue
                }
                val muted = t.opt("muted") == true
                if (pub.muted != muted) {
                    pub.muted = muted
                    emit(RoomEvent.TrackMuted(p, pub, muted))
                }
                pub.layers = parseLayers(t.optJSONArray("layers"))
                setWireModeration(pub, t)
            }
        }
        // Pauses and resumes during the gap were not replayed. Nothing is paused unless the
        // server says so again, which it does right after `joined`; what it leaves out is
        // reported as resumed once the offer below has been answered (see settlePauseState).
        // The set is not emptied first: what an earlier resume left unconfirmed, because its
        // offer was never answered, is still owed its `TrackResumed`.
        for (slot in subSlots.values) {
            val pub = slot.publication
            if (!pub.paused) continue
            pub.paused = false
            pauseUnconfirmed.add(pub)
        }

        parseIceServers(joined.optJSONArray("iceServers"))?.let { servers -> pc?.let { applyIceServers(it, servers) } }
        // The offer that was in flight when the socket dropped is abandoned; performOffer rolls
        // it back before creating the ICE-restart offer.
        negotiator.reset()
        negotiator.request(iceRestart = true)
    }

    private fun wireParticipants(joined: JSONObject): List<JSONObject> {
        val a = joined.optJSONArray("participants") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.opt("sid") is String && it.opt("identity") is String }
    }

    private fun isWireTrack(t: JSONObject?): Boolean =
        t != null && t.opt("sid") is String && TrackKind.of(t.opt("kind")) != null && TrackSource.of(t.opt("source")) != null

    private fun wireTracks(w: JSONObject): List<JSONObject> {
        val a = w.optJSONArray("tracks") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { isWireTrack(it) }
    }

    // --- PeerConnection ------------------------------------------------------

    private fun createPeer(iceServers: List<IceServer>) {
        lateinit var peer: RtcPeer
        peer = deps.peers.create(iceServers, object : RtcPeerEvents {
            override fun onIceCandidate(candidate: IceCandidateInit) {
                scope.launch {
                    if (pc !== peer) return@launch
                    val c = JSONObject().put("candidate", candidate.candidate)
                    candidate.sdpMid?.let { c.put("sdpMid", it) }
                    candidate.sdpMLineIndex?.let { c.put("sdpMLineIndex", it) }
                    signal?.send(JSONObject().put("type", "candidate").put("candidate", c))
                }
            }

            override fun onIceState(state: IceState) {
                scope.launch { if (pc === peer) handleIceState(peer, state) }
            }
        })
        pc = peer
    }

    private fun handleIceState(peer: RtcPeer, state: IceState) {
        log.debug("ICE $state")
        iceJob?.cancel()
        iceJob = null
        if (state == IceState.FAILED) {
            setQuality(ConnectionQuality.LOST)
            negotiator.request(iceRestart = true)
        } else if (state == IceState.DISCONNECTED) {
            iceJob = scope.launch {
                delay(ICE_DISCONNECTED_GRACE_MS)
                iceJob = null
                if (pc !== peer || peer.iceState != IceState.DISCONNECTED) return@launch
                setQuality(ConnectionQuality.LOST)
                negotiator.request(iceRestart = true)
            }
        }
    }

    private fun closePeer() {
        val peer = pc
        pc = null
        iceJob?.cancel()
        iceJob = null
        releasing.clear()
        idleSend.clear()
        idleRecv.clear()
        pendingCandidates.clear()
        lastSample = null
        try {
            peer?.close()
        } catch (_: Exception) {
            // Already closed.
        }
    }

    private fun applyIceServers(peer: RtcPeer, servers: List<IceServer>) {
        try {
            peer.setIceServers(servers)
        } catch (e: Exception) {
            log.warn("could not apply new ICE servers", e)
        }
    }

    /** A `sendonly` transceiver for [track]: an idle one that sent the same way before, or a new one. */
    private fun sendTransceiver(track: MediaHandle, kind: TrackKind, encodings: List<SendEncoding>): RtcTransceiver {
        val peer = pc ?: throw notConnected()
        // Switching simulcast on or off (or the set of layers) needs a new transceiver: two
        // layers (h, f) and three (q, h, f) differ in their number, so the count tells them apart.
        val i = idleSend.indexOfLast { it.second == kind && it.first.encodingCount == encodings.size }
        if (i >= 0) {
            val idle = idleSend.removeAt(i).first
            idle.direction = Direction.SEND_ONLY
            idle.replaceTrack(track)
            // The cap is best effort; the server enforces its own.
            runCatching { idle.setMaxBitrates(encodings) }
            return idle
        }
        return peer.addSendTransceiver(track, encodings)
    }

    private fun recvTransceiver(kind: TrackKind): RtcTransceiver {
        val peer = pc ?: throw notConnected()
        val i = idleRecv.indexOfLast { it.second == kind }
        if (i >= 0) {
            val idle = idleRecv.removeAt(i).first
            idle.direction = Direction.RECV_ONLY
            return idle
        }
        return peer.addRecvTransceiver(kind)
    }

    private fun deactivate(t: RtcTransceiver, send: Boolean, kind: TrackKind) {
        try {
            // Never stop(): a stopped section becomes port 0, which the server does not handle.
            t.direction = Direction.INACTIVE
            if (send) t.replaceTrack(null)
        } catch (_: Exception) {
            // The PeerConnection is closed; nothing to deactivate.
        }
        releasing[t] = send to kind
    }

    // --- negotiation ---------------------------------------------------------

    /**
     * Subscriptions in bandwidth-priority order: highest [RemoteTrackPublication.priority] first,
     * then (adaptive stream) visible before unknown before hidden, then oldest first.
     */
    private fun orderedSubs(): List<SubSlot> = subSlots.values.sortedWith(
        compareByDescending<SubSlot> { it.publication.priority }
            .thenByDescending { when (it.publication.autoVisible) { null -> 1; true -> 2; false -> 0 } }
            .thenBy { it.order },
    )

    /** The quality to ask the server for: the lower of what the application and adaptive stream want. */
    private fun wantedQuality(pub: RemoteTrackPublication): VideoQuality = lowerQuality(pub.quality, pub.autoQuality ?: VideoQuality.AUTO)

    /** One offer/answer exchange carrying the complete desired state. Driven by the [Negotiator]. */
    /** The step of the offer/answer exchange in progress, and since when; see [offerStageNote]. */
    private var offerStage = "idle"
    private var offerStageSince = 0L

    private fun setOfferStage(stage: String) {
        offerStage = stage
        offerStageSince = deps.now()
    }

    /** Where the offer/answer exchange stands, for a timeout message. */
    private fun offerStageNote(now: Long): String = when {
        offerStage != "idle" -> "$offerStage for ${seconds(now - offerStageSince)}"
        signal?.isOpen == true -> "no offer in progress"
        else -> "no offer in progress, signaling not connected"
    }

    private suspend fun performOffer(iceRestart: Boolean) {
        val peer = pc ?: throw stale()
        val s = signal ?: throw stale()
        fun live() = pc === peer && signal === s && _state.value == RoomState.CONNECTED

        var pubs: List<PubSlot> = emptyList()
        var subs: List<SubSlot> = emptyList()
        var released: List<RtcTransceiver> = emptyList()
        val sdp: String
        try {
            if (peer.hasLocalOffer) peer.rollback()
            if (!live()) throw stale()
            // The offer describes the transceivers as they are right now; the lists sent with
            // it must describe the same moment.
            pubs = pubSlots.toList()
            subs = orderedSubs()
            released = releasing.keys.toList()
            setOfferStage("creating an offer")
            val offer = peer.createOffer(iceRestart)
            if (!live()) throw stale()
            peer.setLocalOffer(offer)
            sdp = offer
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            if (!live()) throw stale()
            val reason = err(PurpleumeErrorCode.CONNECTION_FAILED, "WebRTC could not create an offer", e)
            failNew(pubs, subs, reason)
            throw reason
        }
        if (!live()) throw stale()

        val publications = JSONArray()
        for (slot in pubs) {
            val mid = slot.transceiver.mid ?: continue
            val p = JSONObject().put("mid", mid).put("source", slot.source.value)
            // Simulcast only: a single encoding must not announce layers. The sizes are the
            // intended ones, as integers; the rid alone when the capture size is unknown.
            slot.layers?.let { announced ->
                val layers = JSONArray()
                for (l in announced) {
                    val o = JSONObject().put("rid", l.rid)
                    if (l.width != null && l.height != null) o.put("width", l.width).put("height", l.height)
                    layers.put(o)
                }
                p.put("layers", layers)
            }
            publications.put(p)
        }
        val subscriptions = JSONArray()
        for (slot in subs) {
            val mid = slot.transceiver.mid ?: continue
            val sub = JSONObject().put("mid", mid).put("trackSid", slot.publication.sid)
            // Declarative like the rest of the offer: an omitted quality would reset it to auto.
            if (slot.publication.kind == TrackKind.VIDEO) {
                slot.sentQuality = wantedQuality(slot.publication)
                sub.put("quality", slot.sentQuality.value)
            }
            subscriptions.put(sub)
        }
        log.debug("offer", mapOf("publications" to publications, "subscriptions" to subscriptions, "iceRestart" to iceRestart))

        val sent = deps.now()
        for (slot in pubs) if (slot.transceiver.mid != null && slot.offeredAt == null) slot.offeredAt = sent
        setOfferStage("waiting for the answer")
        val reply = try {
            s.request(JSONObject().put("type", "offer").put("sdp", sdp).put("publications", publications).put("subscriptions", subscriptions), OFFER_TIMEOUT_MS)
        } catch (e: PurpleumeException) {
            // No answer in time: the signaling connection is treated as dead (section 5.1).
            if (e.code == PurpleumeErrorCode.TIMEOUT && live()) s.drop()
            throw e
        }
        if (!live()) throw stale()

        if (reply.optString("type") == "error") {
            val reason = fromWireError(reply)
            log.warn("the server refused the offer", mapOf("code" to reply.opt("code"), "message" to reply.opt("message")))
            try {
                peer.rollback()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                // Nothing to roll back.
            }
            if (!live()) throw stale()
            noteServerPushback(reply)
            failNew(pubs, subs, reason)
            throw reason
        }
        val answerSdp = reply.opt("sdp") as? String
        if (reply.optString("type") != "answer" || answerSdp == null) throw err(PurpleumeErrorCode.INTERNAL, "unexpected reply to offer")
        try {
            peer.setRemoteAnswer(answerSdp)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            if (!live()) throw stale()
            val reason = err(PurpleumeErrorCode.CONNECTION_FAILED, "WebRTC rejected the answer", e)
            failNew(pubs, subs, reason)
            throw reason
        }
        if (!live()) throw stale()
        setOfferStage("applying the answer")
        for (c in pendingCandidates) peer.addIceCandidate(c)
        pendingCandidates.clear()

        val accepted = HashMap<String, String>()
        reply.optJSONArray("publications")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { accepted[it.optString("mid")] = it.optString("trackSid") }
        }
        val rejected = HashMap<String, JSONObject>()
        reply.optJSONArray("rejected")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { rejected[it.optString("mid")] = it }
        }

        for (slot in pubs) {
            val mid = slot.transceiver.mid
            if (mid == null || slot !in pubSlots) continue
            val refusal = rejected[mid]
            val trackSid = accepted[mid]
            if (refusal != null || trackSid.isNullOrEmpty()) rejectPublication(slot, refusal?.optString("code") ?: "internal", refusal?.opt("limit"))
            else if (slot.publication?.sid != trackSid) establishPublication(slot, trackSid)
        }
        for (slot in subs) {
            val mid = slot.transceiver.mid
            if (mid == null || subSlots[slot.publication.sid] !== slot) continue
            val refusal = rejected[mid]
            if (refusal != null) {
                rejectSubscription(slot, refusal.optString("code"), refusal.opt("limit"))
                continue
            }
            if (!slot.established) establishSubscription(slot)
            // A quality asked for while this offer was on its way could not be sent then.
            syncQuality(slot)
        }
        // The server has now seen these sections inactive: their mids may be reused.
        for (t in released) {
            val (send, kind) = releasing.remove(t) ?: continue
            (if (send) idleSend else idleRecv).add(t to kind)
        }
        settlePauseState()
    }

    /** Tell the server the wanted quality of an answered subscription, without renegotiating. */
    private fun syncQuality(slot: SubSlot) {
        val pub = slot.publication
        val mid = slot.transceiver.mid
        // Not answered yet: `subscriptionQuality` must not be sent (protocol section 3.2). The
        // offer states the value, and what changed meanwhile is sent once the answer is in.
        val quality = wantedQuality(pub)
        if (!slot.established || mid == null || pub.kind != TrackKind.VIDEO || quality == slot.sentQuality) return
        if (_state.value != RoomState.CONNECTED) return
        val s = signal?.takeIf { it.isOpen } ?: return
        slot.sentQuality = quality
        val id = s.send(JSONObject().put("type", "subscriptionQuality").put("mid", mid).put("quality", quality.value))
        qualityIds.add(id)
        if (qualityIds.size > 32) qualityIds.remove(qualityIds.first())
    }

    private fun setPaused(slot: SubSlot, paused: Boolean) {
        val pub = slot.publication
        // After a resume the server repeats what is paused. For a track that was paused before,
        // that is confirmation, not news.
        val wasPaused = pauseUnconfirmed.remove(pub) || pub.paused
        pub.paused = paused
        if (wasPaused == paused) return
        emit(if (paused) RoomEvent.TrackPaused(slot.participant, pub, "bandwidth") else RoomEvent.TrackResumed(slot.participant, pub, "bandwidth"))
    }

    /** The resume offer was answered: what the server did not name as paused again has resumed. */
    private fun settlePauseState() {
        if (pauseUnconfirmed.isEmpty()) return
        val pubs = pauseUnconfirmed.toList()
        pauseUnconfirmed.clear()
        for (pub in pubs) {
            val slot = subSlots[pub.sid]
            if (slot != null && slot.publication === pub && !pub.paused) emit(RoomEvent.TrackResumed(slot.participant, pub, "bandwidth"))
        }
    }

    /** Fail what this offer was meant to set up; what was already established is left alone. */
    private fun failNew(pubs: List<PubSlot>, subs: List<SubSlot>, reason: PurpleumeException) {
        for (slot in pubs) if (slot.publication == null && slot in pubSlots) dropSlot(slot, reason)
        for (slot in subs) if (!slot.established && subSlots[slot.publication.sid] === slot) endSubscription(slot.publication, reason)
    }

    private fun rejectedError(code: String, what: String, limit: String?): PurpleumeException {
        val why = when (code) {
            "forbidden" -> "the token does not allow it"
            "not_found" -> "the track no longer exists"
            "limit_exceeded" -> "a limit of this session was reached"
            "invalid_request" -> "the request was not valid"
            else -> code
        }
        return PurpleumeException(publicCode(code), "$what was refused: $why", limit = limit, serverCode = code.ifEmpty { null })
    }

    /**
     * [limit] is `rejected[].limit`, passed on as the server wrote it. A server that sends none
     * can only have meant the one limit a publication (a subscription) is subject to.
     */
    private fun rejectPublication(slot: PubSlot, code: String, limit: Any?) {
        val named = if (code == "limit_exceeded") limitName(limit) ?: "publish_tracks" else null
        val reason = rejectedError(code, "publishing the ${slot.source.value}", named)
        log.warn(reason.message ?: "")
        if (named != null) emit(RoomEvent.LimitExceeded(named, reason.message ?: ""))
        dropSlot(slot, reason)
    }

    private fun rejectSubscription(slot: SubSlot, code: String, limit: Any?) {
        val named = if (code == "limit_exceeded") limitName(limit) ?: "subscribe_tracks" else null
        val reason = rejectedError(code, "subscribing to ${slot.publication.sid}", named)
        log.warn(reason.message ?: "")
        if (named != null) emit(RoomEvent.LimitExceeded(named, reason.message ?: ""))
        endSubscription(slot.publication, reason)
    }

    private fun establishPublication(slot: PubSlot, trackSid: String) {
        val lp = localParticipant
        slot.publication?.let { old ->
            // The server gave the mid a new track id: the old publication is over.
            slot.carry = old.track.releaseViews()
            lp.publications -= old.sid
            emit(RoomEvent.TrackUnpublished(lp, old))
        }
        val track = Track(trackSid, slot.kind, slot.source, slot.media, deps.binder)
        track.adoptViews(slot.carry)
        slot.carry = emptyList()
        val pub = LocalTrackPublication(trackSid, slot.kind, slot.source, track)
        pub.layers = slot.layers
        if (slot.kind == TrackKind.VIDEO && moderationEnabled) {
            pub.moderation = if (moderationStatus.available) TrackModerationState.CLEAR else TrackModerationState.UNAVAILABLE
        }
        slot.publication = pub
        lp.publications += (trackSid to pub)
        // The server may have told us about this track before it told us its sid.
        val early = earlyStatus.remove(trackSid)?.takeIf { slot.kind == TrackKind.VIDEO }
        early?.let { applyTrackStatus(pub, it) }
        earlyMute.remove(trackSid)?.let {
            slot.serverMuted = it
            slot.serverMutedSid = if (it) trackSid else null
        }
        applyMute(slot, false)
        applyCover(pub)
        // A track the user muted before a rejoin stays muted: the new server session does not know.
        if (slot.userMuted) signal?.send(JSONObject().put("type", "mute").put("trackSid", trackSid).put("muted", true))
        emit(RoomEvent.TrackPublished(lp, pub))
        // A pause that came before the sid is told now, as it would have been.
        early?.pause?.let { emit(RoomEvent.Moderation(lp, pub, ModerationState.PAUSED, null, null, null, it.reason, it.resumesAt)) }
        slot.deferred.complete(pub)
    }

    private fun establishSubscription(slot: SubSlot) {
        val pub = slot.publication
        slot.established = true
        // Media is mapped by mid only: the receiver of the transceiver we bound to this track.
        val track = Track(pub.sid, pub.kind, pub.source, slot.transceiver.receiverTrack, deps.binder)
        if (pub.kind == TrackKind.VIDEO) {
            // Views are attached on the main thread; adaptive stream lives on the room's.
            track.viewListener = { t, view, attached -> scope.launch { adaptiveView(t, view, attached) } }
        }
        pub.track = track
        applyCover(pub)
        emit(RoomEvent.TrackSubscribed(slot.participant, pub, track))
        slot.deferred.complete(track)
    }

    // --- publishing ----------------------------------------------------------

    private fun checkPublish(source: TrackSource, kind: TrackKind) {
        if (_state.value != RoomState.CONNECTED) throw notConnected()
        val perms = localParticipant.permissions
        if (!perms.canPublish || source !in perms.sources) {
            throw err(PurpleumeErrorCode.FORBIDDEN, "the token does not allow publishing the ${source.value}")
        }
        // An audio room forwards no video: fail before the camera or the screen is captured.
        if (kind == TrackKind.VIDEO && limits.maxResolution == "audio") {
            throw err(PurpleumeErrorCode.FORBIDDEN, "this room is audio only (maxResolution \"audio\"): video cannot be published")
        }
        if (pubSlots.any { it.source == source && it.kind == kind }) {
            throw err(PurpleumeErrorCode.INVALID_REQUEST, "a ${source.value} ${kind.value} track is already published")
        }
    }

    /**
     * Run a publish of a capture the SDK makes, with [source] claimed from before the capture
     * starts until the call ends. Refuses a second call for a source being published.
     */
    private suspend fun <T> claiming(source: TrackSource, kind: TrackKind, block: suspend () -> T): T {
        checkPublish(source, kind)
        if (!claimed.add(source)) {
            throw err(PurpleumeErrorCode.INVALID_REQUEST, "a ${source.value} ${kind.value} track is already being published")
        }
        try {
            return block()
        } finally {
            claimed.remove(source)
        }
    }

    override suspend fun publishCamera(options: CameraOptions): LocalTrackPublication = onRoom {
        claiming(TrackSource.CAMERA, TrackKind.VIDEO) {
            val media = deps.capture.camera(options)
            val w = if (media.width > 0) media.width else options.width
            val h = if (media.height > 0) media.height else options.height
            val total = capBitrate(options.maxBitrate, cameraBitrate(w, h), maxCameraBitrate)
            // The number of layers and their sizes come from the capture size, decided once here.
            val encodings = sendEncodings(options.simulcast, w, h, total)
            publishOwned(media, TrackSource.CAMERA, encodings, intendedLayers(encodings, w, h))
        }
    }

    override suspend fun publishMicrophone(options: MicrophoneOptions): LocalTrackPublication = onRoom {
        claiming(TrackSource.MICROPHONE, TrackKind.AUDIO) {
            val media = deps.capture.microphone(options)
            publishOwned(media, TrackSource.MICROPHONE, listOf(SendEncoding(null, 1.0, null)), null)
        }
    }

    override suspend fun publishScreen(permissionResult: Any, options: ScreenOptions): LocalTrackPublication = onRoom {
        claiming(TrackSource.SCREEN, TrackKind.VIDEO) { publishScreenClaimed(permissionResult, options) }
    }

    private suspend fun publishScreenClaimed(permissionResult: Any, options: ScreenOptions): LocalTrackPublication {
        val media = deps.capture.screen(permissionResult, options)
        val w = if (media.width > 0) media.width else 1920
        val h = if (media.height > 0) media.height else 1080
        // A screen share is always a single encoding: the server refuses a simulcast one. One
        // larger than the room forwards is scaled down by the encoder; the default
        // bitrate follows what is sent.
        val (sw, sh) = screenShareSize(w, h, limits.maxResolution) ?: (w to h)
        val total = capBitrate(options.maxBitrate, screenBitrate(sw, sh), maxScreenBitrate)
        return publishOwned(media, TrackSource.SCREEN, screenEncodings(w, h, total, limits.maxResolution), null)
    }

    override suspend fun publishTrack(track: Any, kind: TrackKind, options: PublishTrackOptions): LocalTrackPublication = onRoom {
        val source = options.source
        if ((source == TrackSource.MICROPHONE) != (kind == TrackKind.AUDIO)) {
            throw err(PurpleumeErrorCode.INVALID_REQUEST, "a ${kind.value} track cannot be published as ${source.value}")
        }
        val media = try {
            deps.capture.wrap(track)
        } catch (e: Exception) {
            throw toError(e, PurpleumeErrorCode.INVALID_REQUEST, "the track cannot be published")
        }
        val encodings = if (kind == TrackKind.AUDIO) {
            listOf(SendEncoding(null, 1.0, null))
        } else {
            val limit = if (source == TrackSource.CAMERA) maxCameraBitrate else maxScreenBitrate
            val total = capBitrate(options.maxBitrate, null, limit)
            if (source == TrackSource.SCREEN) {
                screenEncodings(media.width, media.height, total, limits.maxResolution)
            } else {
                sendEncodings(source == TrackSource.CAMERA && options.simulcast, media.width, media.height, total)
            }
        }
        // A size that cannot be read stays unknown (0): three layers, announced without sizes.
        startPublish(media, source, false, encodings, intendedLayers(encodings, media.width, media.height))
    }

    private suspend fun publishOwned(
        media: MediaHandle,
        source: TrackSource,
        encodings: List<SendEncoding>,
        layers: List<TrackLayer>?,
    ): LocalTrackPublication {
        try {
            return startPublish(media, source, true, encodings, layers)
        } catch (e: Throwable) {
            // Do not leave the camera on for a publication that never happened.
            runCatching { media.release() }
            throw e
        }
    }

    private suspend fun startPublish(
        media: MediaHandle,
        source: TrackSource,
        owned: Boolean,
        encodings: List<SendEncoding>,
        layers: List<TrackLayer>?,
    ): LocalTrackPublication {
        val kind = media.kind
        // Checked again: capturing took time and the room may have changed.
        checkPublish(source, kind)
        val transceiver = try {
            sendTransceiver(media, kind, encodings)
        } catch (e: Exception) {
            throw toError(e, PurpleumeErrorCode.CONNECTION_FAILED, "the track could not be added to the connection")
        }
        val slot = PubSlot(source, kind, media, owned, encodings, layers, transceiver)
        pubSlots.add(slot)
        if (owned) {
            // Capture ended by itself: the user stopped sharing from the system UI.
            media.onEnded = { scope.launch { runCatching { removeSlots(listOf(slot)) } } }
            if (inBackground && source == TrackSource.CAMERA && !deps.keepsAliveInBackground()) pauseForBackground(slot)
        }
        negotiator.request()
        val deferred = slot.deferred
        val published = try {
            withTimeoutOrNull(OPERATION_TIMEOUT_MS) { deferred.await() }
        } catch (c: CancellationException) {
            // The caller went away (its scope was cancelled, e.g. on rotation). Nobody is left to
            // receive the publication: give the slot back instead of leaving it to block the next
            // publish, or to announce a track whose capture has been released.
            withContext(NonCancellable) { abandonSlot(slot) }
            throw c
        }
        return published ?: run {
            val now = deps.now()
            val offered = slot.offeredAt?.let { "in an offer sent ${seconds(now - it)} ago" } ?: "not in an offer yet"
            val detail = "${slot.source.value} $offered; ${offerStageNote(now)}"
            log.warn("publish timed out: $detail")
            if (slot.publication == null && slot in pubSlots) {
                dropSlot(slot, err(PurpleumeErrorCode.TIMEOUT, "publish timed out"))
                negotiator.request()
            }
            throw err(PurpleumeErrorCode.TIMEOUT, "publish timed out after $OPERATION_TIMEOUT_MS ms ($detail)")
        }
    }

    /** The caller of a publish gave up: undo the slot, whether or not it was established meanwhile. */
    private suspend fun abandonSlot(slot: PubSlot) {
        if (slot !in pubSlots) return
        if (slot.publication == null) {
            dropSlot(slot, err(PurpleumeErrorCode.INTERNAL, "publish cancelled"))
            negotiator.request()
        } else {
            runCatching { removeSlots(listOf(slot)) }
        }
    }

    /** Remove a slot without telling anyone but its own caller. */
    private fun dropSlot(slot: PubSlot, reason: PurpleumeException) {
        if (!pubSlots.remove(slot)) return
        deactivate(slot.transceiver, true, slot.kind)
        releaseMedia(slot)
        slot.deferred.completeExceptionally(reason)
    }

    private fun releaseMedia(slot: PubSlot) {
        slot.media.onEnded = null
        if (slot.owned) runCatching { slot.media.release() }
    }

    private fun matching(publication: LocalTrackPublication?, source: TrackSource?): List<PubSlot> =
        pubSlots.filter { if (publication != null) it.publication === publication else it.source == source }

    private suspend fun removeSlots(slots: List<PubSlot>) {
        var changed = false
        for (slot in slots) {
            if (!pubSlots.remove(slot)) continue
            changed = true
            deactivate(slot.transceiver, true, slot.kind)
            releaseMedia(slot)
            val pub = slot.publication
            if (pub != null) {
                pub.track.detachView(null)
                localParticipant.publications -= pub.sid
                emit(RoomEvent.TrackUnpublished(localParticipant, pub))
            } else {
                slot.deferred.completeExceptionally(err(PurpleumeErrorCode.ABORTED, "unpublished before the publication completed"))
            }
        }
        if (changed && _state.value != RoomState.DISCONNECTED) negotiator.request().await()
    }

    override suspend fun unpublish(publication: LocalTrackPublication?, source: TrackSource?) = onRoom {
        if (_state.value != RoomState.CONNECTED) throw notConnected()
        removeSlots(matching(publication, source))
    }

    override suspend fun setMuted(publication: LocalTrackPublication?, source: TrackSource?, muted: Boolean) = onRoom {
        if (_state.value != RoomState.CONNECTED) throw notConnected()
        val slots = matching(publication, source)
        // Only the server lifts its own mute (protocol section 4.5). Refused here, before anything
        // changes: no media leaves for the round trip to the server's refusal. Muting is always
        // allowed, also while the server mutes the track: the user's mute then outlasts the server's.
        if (!muted && slots.any { it.serverMuted }) {
            throw err(PurpleumeErrorCode.FORBIDDEN, "the server muted this track; only the server can unmute it", retryable = false)
        }
        for (slot in slots) {
            // What the application asks for wins over the SDK's own background mute.
            slot.backgroundMuted = false
            setUserMute(slot, muted)
        }
    }

    /** Mute or unmute one of our tracks for the user, tell the server and the application. */
    private fun setUserMute(slot: PubSlot, muted: Boolean) {
        if (slot.userMuted == muted) return
        slot.userMuted = muted
        // Stop sending as well: the track stays published, but no media leaves.
        applyMute(slot, true)
        val pub = slot.publication ?: return // Sent once the publication is established.
        val id = signal?.send(JSONObject().put("type", "mute").put("trackSid", pub.sid).put("muted", muted))
        if (id != null) {
            pendingMutes[id] = slot to !muted
            // `mute` has no success reply; forget old entries instead of waiting forever.
            if (pendingMutes.size > 32) pendingMutes.remove(pendingMutes.keys.first())
        }
    }

    /**
     * Make a publication of our own send, and report, what the user's and the server's mutes
     * together call for. `TrackMuted` fires when `muted` or who holds the mute changed ([emit]).
     */
    private fun applyMute(slot: PubSlot, emit: Boolean) {
        val muted = slot.userMuted || slot.serverMuted
        slot.media.enabled = !muted
        val pub = slot.publication ?: return
        val changed = pub.muted != muted || pub.mutedByServer != slot.serverMuted || pub.mutedByPublisher != slot.userMuted
        pub.muted = muted
        pub.mutedByServer = slot.serverMuted
        pub.mutedByPublisher = slot.userMuted
        if (changed && emit) emit(RoomEvent.TrackMuted(localParticipant, pub, muted))
    }

    /**
     * `trackMuted` for a track of our own. Only the server reports our own tracks, and only when
     * its mute changed (REST); `muted` is the effective state (protocol section 3.3). So a
     * message while the server's mute of this very track is in force is its lift, even with
     * `muted: true`: the server then still holds the publisher's own mute.
     */
    private fun onOwnTrackMuted(slot: PubSlot, trackSid: String, muted: Boolean) {
        val lift = !muted || (slot.serverMuted && slot.serverMutedSid == trackSid)
        if (lift) {
            slot.serverMuted = false
            slot.serverMutedSid = null
            // The server still holds a mute of ours the user has lifted since (a `mute` lost
            // with a socket, or not sent while the server muted the track): what the user
            // chose stands.
            if (muted && !slot.userMuted) signal?.send(JSONObject().put("type", "mute").put("trackSid", trackSid).put("muted", false))
        } else {
            slot.serverMuted = true
            slot.serverMutedSid = trackSid
        }
        applyMute(slot, true)
    }

    /**
     * The camera stops capturing in the background. Mute it too, as iOS does, so that others see
     * a muted camera rather than a frozen picture.
     */
    private fun pauseForBackground(slot: PubSlot) {
        runCatching { (slot.media as? CameraControl)?.pause() }
        if (!slot.userMuted) {
            slot.backgroundMuted = true
            setUserMute(slot, true)
        }
    }

    override suspend fun switchCamera(): CameraFacing = onRoom {
        val control = pubSlots.firstOrNull { it.source == TrackSource.CAMERA && it.owned }?.media as? CameraControl
            ?: throw err(PurpleumeErrorCode.NOT_CONNECTED, "no camera captured by the SDK is published")
        control.switchCamera()
    }

    // --- subscribing ---------------------------------------------------------

    override suspend fun subscribe(publication: RemoteTrackPublication): Track = onRoom {
        if (_state.value != RoomState.CONNECTED) throw notConnected()
        publication.gone?.let { throw it }
        if (!localParticipant.permissions.canSubscribe) throw err(PurpleumeErrorCode.FORBIDDEN, "the token does not allow subscribing")
        val participant = ownerOf(publication) ?: throw err(PurpleumeErrorCode.NOT_CONNECTED, "the publication is gone")
        val deferred = try {
            startSubscription(participant, publication)
        } catch (e: Exception) {
            throw toError(e, PurpleumeErrorCode.CONNECTION_FAILED)
        }
        withTimeoutOrNull(OPERATION_TIMEOUT_MS) { deferred.await() } ?: run {
            val detail = offerStageNote(deps.now())
            log.warn("subscribe timed out: $detail")
            val slot = subSlots[publication.sid]
            if (slot != null && !slot.established) {
                endSubscription(publication, err(PurpleumeErrorCode.TIMEOUT, "subscribe timed out"))
                negotiator.request()
            }
            throw err(PurpleumeErrorCode.TIMEOUT, "subscribe timed out after $OPERATION_TIMEOUT_MS ms ($detail)")
        }
    }

    override suspend fun unsubscribe(publication: RemoteTrackPublication) = onRoom {
        if (_state.value != RoomState.CONNECTED) throw notConnected()
        if (endSubscription(publication, err(PurpleumeErrorCode.ABORTED, "unsubscribed before the subscription completed"))) {
            negotiator.request().await()
        }
    }

    override suspend fun setQuality(publication: RemoteTrackPublication, quality: VideoQuality) = onRoom {
        if (publication.quality == quality) return@onRoom
        // Remembered either way: every later offer repeats it.
        publication.quality = quality
        val slot = subSlots[publication.sid]
        if (slot != null && slot.publication === publication) syncQuality(slot)
    }

    override suspend fun setPriority(publication: RemoteTrackPublication, priority: Int) = onRoom {
        if (publication.priority == priority) return@onRoom
        val before = orderedSubs()
        publication.priority = priority
        // The order of `offer.subscriptions` is the priority: only a changed order needs an offer.
        if (_state.value == RoomState.CONNECTED && before != orderedSubs()) negotiator.request()
    }

    // --- adaptive stream -----------------------------------------------------

    private var adaptive: AdaptiveRun? = null

    private fun startAdaptive(run: AdaptiveRun) {
        stopAdaptive()
        if (_state.value == RoomState.DISCONNECTED) return
        adaptive = run
        // Views attached before are watched as well as the ones attached later.
        for (slot in subSlots.values) {
            val track = slot.publication.track ?: continue
            if (track.kind != TrackKind.VIDEO) continue
            for (view in track.attachedViews) watchView(run, slot.publication, view)
        }
    }

    /** Turn adaptive stream off and undo what it asked for. */
    private fun stopAdaptive() {
        val run = adaptive ?: return
        adaptive = null
        run.flush?.cancel()
        for (w in run.views.values) runCatching { w.stop() }
        run.views.clear()
        run.dirty.clear()
        val before = orderedSubs()
        for (p in remoteParticipants.values) {
            for (pub in p.publications.values) {
                if (pub.autoVisible == null && pub.autoQuality == null) continue
                pub.autoVisible = null
                pub.autoQuality = null
                subSlots[pub.sid]?.takeIf { it.publication === pub }?.let { syncQuality(it) }
            }
        }
        if (_state.value == RoomState.CONNECTED && before != orderedSubs()) negotiator.request()
    }

    /** A view of a remote video track was attached or detached. */
    private fun adaptiveView(track: Track, view: Any, attached: Boolean) {
        val run = adaptive ?: return
        if (!attached) {
            val w = run.views.remove(view) ?: return
            runCatching { w.stop() }
            touch(run, w.publication)
            return
        }
        val pub = subSlots[track.sid]?.publication?.takeIf { it.track === track } ?: return
        watchView(run, pub, view)
    }

    private fun watchView(run: AdaptiveRun, pub: RemoteTrackPublication, view: Any) {
        if (run.views.containsKey(view)) return
        val w = WatchedView(pub)
        run.views[view] = w
        w.stop = try {
            deps.watcher.watch(view, run.settings.visibleRatio) { visible, height ->
                scope.launch {
                    if (adaptive !== run || run.views[view] !== w) return@launch
                    w.sight = ViewSight(visible, height)
                    touch(run, pub)
                }
            }
        } catch (e: Throwable) {
            log.warn("adaptive stream cannot watch a view", e)
            run.views.remove(view)
            return
        }
    }

    /** Collect changes for [AdaptiveSettings.debounceMs], then apply them together. */
    private fun touch(run: AdaptiveRun, pub: RemoteTrackPublication) {
        if (adaptive !== run) return
        run.dirty.add(pub)
        if (run.flush != null) return
        run.flush = scope.launch {
            delay(run.settings.debounceMs)
            run.flush = null
            if (adaptive !== run) return@launch
            val pubs = run.dirty.toList()
            run.dirty.clear()
            val before = orderedSubs()
            for (p in pubs) {
                val state = adaptiveState(run.views.values.filter { it.publication === p }.map { it.sight }, run.settings)
                p.autoVisible = state?.visible
                p.autoQuality = state?.quality
                subSlots[p.sid]?.takeIf { it.publication === p }?.let { syncQuality(it) }
            }
            // The order of `offer.subscriptions` is the priority: only a changed order needs an offer.
            if (_state.value == RoomState.CONNECTED && before != orderedSubs()) negotiator.request()
        }
    }

    private fun ownerOf(pub: RemoteTrackPublication): RemoteParticipant? =
        remoteParticipants.values.firstOrNull { it.publications[pub.sid] === pub }

    private fun startSubscription(participant: RemoteParticipant, pub: RemoteTrackPublication): CompletableDeferred<Track> {
        subSlots[pub.sid]?.let { return it.deferred }
        val slot = SubSlot(pub, participant, recvTransceiver(pub.kind), subOrder++)
        subSlots[pub.sid] = slot
        pub.subscribed = true
        negotiator.request()
        return slot.deferred
    }

    /** Stop receiving [pub]. Returns false when it was not subscribed. The caller requests the offer. */
    private fun endSubscription(pub: RemoteTrackPublication, reason: PurpleumeException): Boolean {
        val slot = subSlots[pub.sid]
        if (slot == null || slot.publication !== pub) return false
        subSlots.remove(pub.sid)
        pub.subscribed = false
        // A pause ends with the subscription; no `subscriptionResumed` follows.
        pub.paused = false
        pauseUnconfirmed.remove(pub)
        deactivate(slot.transceiver, false, pub.kind)
        val track = pub.track
        pub.track = null
        if (slot.established && track != null) {
            track.detachView(null)
            emit(RoomEvent.TrackUnsubscribed(slot.participant, pub, track))
        } else {
            slot.deferred.completeExceptionally(reason)
        }
        return true
    }

    // --- remote participants -------------------------------------------------

    private fun addParticipant(w: JSONObject) {
        val identity = w.optString("identity")
        // An identity is unique in a room: a leftover with another sid is gone.
        remoteParticipants[identity]?.let { removeParticipant(it, true) }
        val p = RemoteParticipant(w.optString("sid"), identity, w.opt("name") as? String, w.opt("metadata") as? String)
        remoteParticipants += (identity to p)
        bySid[p.sid] = p
        emit(RoomEvent.ParticipantJoined(p))
        for (t in wireTracks(w)) addPublication(p, t, autoSubscribe, null, null)
    }

    private fun removeParticipant(p: RemoteParticipant, negotiate: Boolean, reason: String? = null) {
        dropPublications(p, negotiate)
        if (remoteParticipants[p.identity] === p) remoteParticipants -= p.identity
        if (bySid[p.sid] === p) bySid.remove(p.sid)
        emit(RoomEvent.ParticipantLeft(p, reason))
    }

    private fun dropPublications(p: RemoteParticipant, negotiate: Boolean) {
        for (pub in p.publications.values.toList()) removePublication(p, pub, negotiate)
    }

    private fun addPublication(p: RemoteParticipant, t: JSONObject, subscribe: Boolean, quality: VideoQuality?, priority: Int?) {
        val trackSid = t.optString("sid")
        if (trackSid in p.publications) return
        val pub = RemoteTrackPublication(trackSid, TrackKind.of(t.opt("kind"))!!, TrackSource.of(t.opt("source"))!!, this)
        pub.muted = t.opt("muted") == true
        pub.layers = parseLayers(t.optJSONArray("layers"))
        quality?.let { pub.quality = it }
        priority?.let { pub.priority = it }
        setWireModeration(pub, t)
        p.publications += (trackSid to pub)
        emit(RoomEvent.TrackPublished(p, pub))
        if (!subscribe || !localParticipant.permissions.canSubscribe || pc == null) return
        try {
            startSubscription(p, pub)
        } catch (e: Exception) {
            log.warn("could not subscribe", e)
        }
    }

    private fun removePublication(p: RemoteParticipant, pub: RemoteTrackPublication, negotiate: Boolean) {
        val gone = err(PurpleumeErrorCode.NOT_CONNECTED, "the publication is gone")
        val wasSubscribed = endSubscription(pub, gone)
        pub.gone = gone
        p.publications -= pub.sid
        emit(RoomEvent.TrackUnpublished(p, pub))
        // The server already stopped sending; the offer only frees the mid.
        if (wasSubscribed && negotiate) negotiator.request()
    }

    // --- moderation ----------------------------------------------------------

    private fun setWireModeration(pub: TrackPublication, t: JSONObject) {
        pub.moderation = TrackModerationState.of(t.opt("moderation"))
        pub.moderationAction = if (pub.moderation == TrackModerationState.FLAGGED) ModerationAction.of(t.opt("moderationAction")) else null
        pub.moderationPause = if (pub.moderation == TrackModerationState.PAUSED) pauseOf(t.optJSONObject("moderationPause")) else null
        // A `Track` object carries no fail mode: the room's applies.
        pub.failMode = null
        pub.failReason = null
        applyCover(pub)
    }

    /**
     * Blur, black out or uncover the views of a track, as its moderation state calls for.
     * `autoBlur = false` drops only the blur: the placeholder for a withheld track is always
     * applied.
     */
    private fun applyCover(pub: TrackPublication) {
        val wanted = pub.wantedCover(moderationStatus.failMode)
        pub.track?.setCover(
            if (wanted == com.purpleume.rtc.internal.Cover.BLUR && !autoBlur) com.purpleume.rtc.internal.Cover.NONE else wanted,
        )
    }

    /**
     * Bring tracks in line with the room's availability (protocol section 4.8): while
     * moderation is down a `CLEAR` track is `UNAVAILABLE`; once it is back, a track the outage
     * (not a reason of its own) made unavailable is `CLEAR`. After `joined`, remote tracks
     * already carry the server's word, so only our own are touched then.
     */
    private fun settleAvailability(ownOnly: Boolean) {
        val available = moderationStatus.available
        val pubs = if (ownOnly) localParticipant.publications.values.toList() else allPublications()
        for (pub in pubs) {
            if (!available && pub.moderation == TrackModerationState.CLEAR) {
                pub.moderation = TrackModerationState.UNAVAILABLE
                pub.failMode = null
            } else if (available && pub.moderation == TrackModerationState.UNAVAILABLE && pub.failMode == null) {
                pub.moderation = TrackModerationState.CLEAR
            }
        }
        // The fail mode of the room may have changed too.
        for (pub in allPublications()) applyCover(pub)
    }

    private fun applyTrackStatus(pub: TrackPublication, status: TrackStatus) {
        pub.moderation = status.moderation
        // The action of a flag comes with `moderation`; a status never changes it.
        if (status.moderation != TrackModerationState.FLAGGED) pub.moderationAction = null
        pub.failMode = if (status.moderation == TrackModerationState.UNAVAILABLE) status.failMode else null
        pub.failReason = if (status.moderation == TrackModerationState.UNAVAILABLE) status.reason else null
        pub.moderationPause = if (status.moderation == TrackModerationState.PAUSED) status.pause else null
    }

    /**
     * `moderation` paused / resumed (protocol section 4.8 "Paused moderation"): the account's
     * moderation stopped or started again. A paused track flows unanalysed: no blur, no
     * placeholder, and any fail mode of its own is gone.
     */
    private fun onModerationPause(m: JSONObject, state: ModerationState) {
        val trackSid = m.opt("trackSid") as? String ?: return
        val pause = if (state == ModerationState.PAUSED) pauseOf(m) else null
        val found = findPublication(m.opt("participantSid"), trackSid)
        if (found == null) {
            // About a track of our own whose sid the answer has not told us yet.
            if (m.opt("participantSid") == localParticipant.sid) {
                if (pause != null) {
                    earlyStatus[trackSid] = TrackStatus(TrackModerationState.PAUSED, null, ModerationFailMode.OPEN, pause)
                    if (earlyStatus.size > MAX_EARLY_STATUS) earlyStatus.remove(earlyStatus.keys.first())
                } else if (earlyStatus[trackSid]?.moderation == TrackModerationState.PAUSED) {
                    earlyStatus.remove(trackSid)
                }
            }
            return
        }
        val (p, pub) = found
        if (pub.kind != TrackKind.VIDEO) return
        if (pause != null) {
            pub.moderation = TrackModerationState.PAUSED
            pub.moderationPause = pause
            pub.moderationAction = null
            pub.failMode = null
            pub.failReason = null
        } else if (pub.moderation != TrackModerationState.FLAGGED) {
            // A flag in force when the pause began stays until a verdict clears it.
            pub.moderation = TrackModerationState.CLEAR
            pub.moderationPause = null
            pub.moderationAction = null
            pub.failMode = null
            pub.failReason = null
        }
        applyCover(pub)
        emit(RoomEvent.Moderation(p, pub, state, null, null, null, pause?.reason, pause?.resumesAt))
    }

    /**
     * Bring one of our own publications in line with its entry in `joined.participant.tracks`
     * after a resume (protocol section 4.6), and tell the application what the messages missed
     * during the gap would have. An entry for a sid we do not know is ignored.
     */
    private fun reconcileOwnTrack(t: JSONObject) {
        val trackSid = t.opt("sid") as? String ?: return
        val slot = pubSlots.firstOrNull { it.publication?.sid == trackSid } ?: return
        val pub = slot.publication ?: return
        val lp = localParticipant

        // Mute. A mute made by the server is the server's to lift; our own is ours to state, and
        // is kept apart from the server's.
        val listed = t.opt("muted") == true
        if (listed && t.opt("mutedBy") == "server") {
            // As on `trackMuted {muted: true, by: "server"}`.
            slot.serverMuted = true
            slot.serverMutedSid = trackSid
            // The server takes the publisher's own mute while it mutes the track too; ours may
            // have been lost with the socket. (An unmute cannot be said now: it is said when the
            // server lifts its mute.)
            if (slot.userMuted) signal?.send(JSONObject().put("type", "mute").put("trackSid", trackSid).put("muted", true))
        } else {
            // An unknown `mutedBy` counts as `publisher` (section 8). A server mute from before
            // the drop was lifted during it.
            slot.serverMuted = false
            slot.serverMutedSid = null
            if (slot.userMuted != listed) {
                // Our last `mute` was lost with the socket. What the user chose stands (a
                // reconnect never unmutes): say it again.
                signal?.send(JSONObject().put("type", "mute").put("trackSid", trackSid).put("muted", slot.userMuted))
            }
        }
        applyMute(slot, true)

        // Moderation: video only, and only a state this SDK knows.
        if (pub.kind != TrackKind.VIDEO) return
        val state = when (t.opt("moderation")) {
            "off" -> TrackModerationState.OFF
            "clear" -> TrackModerationState.CLEAR
            "flagged" -> TrackModerationState.FLAGGED
            "unavailable" -> TrackModerationState.UNAVAILABLE
            "paused" -> TrackModerationState.PAUSED
            else -> return
        }
        val action = if (state == TrackModerationState.FLAGGED) ModerationAction.of(t.opt("moderationAction")) else null
        val pause = if (state == TrackModerationState.PAUSED) pauseOf(t.optJSONObject("moderationPause")) else null
        val wasPaused = pub.moderation == TrackModerationState.PAUSED
        val pauseChanged = pub.moderationPause != pause
        // The track's own status: present only while it is unavailable for a reason of its own.
        val own = state == TrackModerationState.UNAVAILABLE && t.opt("moderationFailMode") is String
        val failMode = if (own) ModerationFailMode.of(t.opt("moderationFailMode")) else null
        val reason = if (own) (t.opt("moderationReason") as? String)?.ifEmpty { null } else null
        val hadOwn = pub.moderation == TrackModerationState.UNAVAILABLE && pub.failMode != null
        val changed = pub.moderation != state || pub.failMode != failMode || pub.failReason != reason || pauseChanged
        pub.moderation = state
        pub.moderationAction = action
        pub.failMode = failMode
        pub.failReason = reason
        pub.moderationPause = pause
        applyCover(pub)
        if (!changed) return
        // A pause that began, changed or ended during the gap, as the missed `moderation` said.
        if (pause != null) {
            emit(RoomEvent.Moderation(lp, pub, ModerationState.PAUSED, null, null, null, pause.reason, pause.resumesAt))
        } else if (wasPaused && state != TrackModerationState.OFF) {
            emit(RoomEvent.Moderation(lp, pub, ModerationState.RESUMED, null, null, null))
        }
        // What the missed `trackModerationStatus` would have said. A flag raised or cleared
        // during the gap is on the publication, like for a remote track reconciled from
        // `joined.participants`: the `moderation` message that was missed (its category) is
        // not available.
        if (failMode != null) {
            emit(RoomEvent.TrackModerationStatus(lp, pub, TrackModerationState.UNAVAILABLE, reason, failMode))
        } else if (hadOwn && state == TrackModerationState.CLEAR) {
            emit(RoomEvent.TrackModerationStatus(lp, pub, TrackModerationState.CLEAR, null, moderationStatus.failMode))
        }
    }

    private fun allPublications(): List<TrackPublication> =
        localParticipant.publications.values + remoteParticipants.values.flatMap { it.publications.values }

    private fun findPublication(participantSid: Any?, trackSid: Any?): Pair<Participant, TrackPublication>? {
        if (trackSid !is String) return null
        localParticipant.publications[trackSid]?.let { return localParticipant to it }
        val hinted = (participantSid as? String)?.let { bySid[it] }
        for (p in if (hinted != null) listOf(hinted) else remoteParticipants.values) {
            p.publications[trackSid]?.let { return p to it }
        }
        return null
    }

    // --- server messages -----------------------------------------------------

    private fun handleMessage(s: SignalingConnection, m: JSONObject) {
        if (s !== signal || _state.value == RoomState.DISCONNECTED) return
        try {
            dispatch(m)
        } catch (e: Exception) {
            log.error("could not handle \"${m.optString("type")}\"", e)
        }
    }

    private fun dispatch(m: JSONObject) {
        when (val type = m.optString("type")) {
            "candidate" -> {
                val c = m.optJSONObject("candidate") ?: return
                val line = c.opt("candidate") as? String ?: return
                val peer = pc ?: return
                val init = IceCandidateInit(line, c.opt("sdpMid") as? String, (c.opt("sdpMLineIndex") as? Number)?.toInt())
                // Candidates can overtake the answer they belong to.
                if (!peer.hasRemoteDescription) pendingCandidates.add(init) else peer.addIceCandidate(init)
            }
            "negotiate" -> {
                parseIceServers(m.optJSONArray("iceServers"))?.let { servers -> pc?.let { applyIceServers(it, servers) } }
                log.debug("server asked for an offer", mapOf("reason" to m.opt("reason"), "iceRestart" to m.opt("iceRestart")))
                negotiator.request(iceRestart = m.opt("iceRestart") == true)
            }
            "participantJoined" -> {
                val w = m.optJSONObject("participant") ?: return
                val wsid = w.opt("sid") as? String ?: return
                if (w.opt("identity") !is String || wsid == localParticipant.sid || wsid in bySid) return
                addParticipant(w)
            }
            "participantLeft" -> {
                val p = (m.opt("participantSid") as? String)?.let { bySid[it] } ?: return
                // Any string is passed on: new reasons appear without a new SDK.
                removeParticipant(p, true, (m.opt("reason") as? String)?.ifEmpty { null })
            }
            "trackPublished" -> {
                val p = (m.opt("participantSid") as? String)?.let { bySid[it] } ?: return
                val t = m.optJSONObject("track")
                if (isWireTrack(t)) addPublication(p, t!!, autoSubscribe, null, null)
            }
            "trackUnpublished" -> {
                val (p, pub) = findPublication(m.opt("participantSid"), m.opt("trackSid")) ?: return
                if (p is RemoteParticipant && pub is RemoteTrackPublication) removePublication(p, pub, true)
            }
            "trackMuted" -> {
                val muted = m.opt("muted") == true
                val found = findPublication(m.opt("participantSid"), m.opt("trackSid"))
                if (found == null) {
                    // A server mute of a track of our own whose sid the answer has not told us yet
                    // (the server tells the publisher of a muted source right after the answer).
                    val trackSid = m.opt("trackSid") as? String
                    if (trackSid != null && m.opt("participantSid") == localParticipant.sid && m.opt("by") == "server") {
                        earlyMute[trackSid] = muted
                        if (earlyMute.size > MAX_EARLY_STATUS) earlyMute.remove(earlyMute.keys.first())
                    }
                    return
                }
                val (p, pub) = found
                if (p.isLocal) {
                    // Only the server reports our own tracks: it muted or unmuted us (REST).
                    pubSlots.firstOrNull { it.publication === pub }?.let { onOwnTrackMuted(it, pub.sid, muted) }
                    return
                }
                if (pub.muted == muted) return
                pub.muted = muted
                emit(RoomEvent.TrackMuted(p, pub, muted))
            }
            "subscriptionPaused", "subscriptionResumed" -> {
                // Bound by mid; the track sid guards against a mid that was rebound meanwhile.
                val mid = m.opt("mid") as? String ?: return
                val slot = subSlots.values.firstOrNull { it.transceiver.mid == mid } ?: return
                val trackSid = m.opt("trackSid") as? String
                if (trackSid != null && trackSid != slot.publication.sid) return
                // Any reason, known or not, is a pause for lack of bandwidth (section 3.3).
                setPaused(slot, type == "subscriptionPaused")
            }
            "moderation" -> {
                // A state this SDK does not know changes nothing (section 8).
                val state = when (m.opt("state")) {
                    "flagged" -> ModerationState.FLAGGED
                    "clear" -> ModerationState.CLEAR
                    "paused" -> ModerationState.PAUSED
                    "resumed" -> ModerationState.RESUMED
                    else -> return
                }
                if (state == ModerationState.PAUSED || state == ModerationState.RESUMED) {
                    onModerationPause(m, state)
                    return
                }
                val (p, pub) = findPublication(m.opt("participantSid"), m.opt("trackSid")) ?: return
                val action = ModerationAction.of(m.opt("action"))
                pub.moderation = if (state == ModerationState.FLAGGED) TrackModerationState.FLAGGED else TrackModerationState.CLEAR
                pub.moderationAction = if (state == ModerationState.FLAGGED) action else null
                pub.moderationPause = null
                pub.failMode = null
                pub.failReason = null
                applyCover(pub)
                val incidentId = (m.opt("incidentId") as? String)?.ifEmpty { null }
                emit(RoomEvent.Moderation(p, pub, state, ModerationCategory.of(m.opt("category")), action, incidentId))
            }
            "moderationStatus" -> {
                val available = m.opt("available") != false
                // The server leaves `processedIn` out when frames are analysed nowhere (moderation
                // is down, or the project keeps its frames in a region that cannot analyse them):
                // an absent member is that statement, not "unchanged".
                val processedIn = (m.opt("processedIn") as? String)?.ifEmpty { null }
                moderationStatus = ModerationStatus(available, ModerationFailMode.of(m.opt("failMode")), processedIn)
                if (available) {
                    // Recovery covers every track; the ones still not analysed for a reason of
                    // their own are named again right behind this message.
                    for (pub in allPublications()) {
                        if (pub.moderation != TrackModerationState.UNAVAILABLE) continue
                        pub.moderation = TrackModerationState.CLEAR
                        pub.failMode = null
                        pub.failReason = null
                    }
                }
                settleAvailability(ownOnly = false)
                emitModerationStatus()
            }
            "trackModerationStatus" -> {
                val trackSid = m.opt("trackSid") as? String ?: return
                // A state this SDK does not know changes nothing (section 8).
                val moderation = when (m.opt("moderation")) {
                    "unavailable" -> TrackModerationState.UNAVAILABLE
                    "clear" -> TrackModerationState.CLEAR
                    "flagged" -> TrackModerationState.FLAGGED
                    // The project's settings no longer moderate the track.
                    "off" -> TrackModerationState.OFF
                    else -> return
                }
                val status = TrackStatus(
                    moderation,
                    // Any string is passed on: new reasons appear without a new SDK.
                    if (moderation == TrackModerationState.UNAVAILABLE) (m.opt("reason") as? String)?.ifEmpty { null } else null,
                    ModerationFailMode.of(m.opt("failMode")),
                )
                val found = findPublication(m.opt("participantSid"), trackSid)
                if (found == null) {
                    // About a track of our own whose sid the answer has not told us yet.
                    if (m.opt("participantSid") == localParticipant.sid) {
                        earlyStatus[trackSid] = status
                        if (earlyStatus.size > MAX_EARLY_STATUS) earlyStatus.remove(earlyStatus.keys.first())
                    }
                    return
                }
                val (p, pub) = found
                if (pub.kind != TrackKind.VIDEO) return
                applyTrackStatus(pub, status)
                applyCover(pub)
                emit(RoomEvent.TrackModerationStatus(p, pub, status.moderation, status.reason, status.failMode))
            }
            "serverRestart" -> scheduleDrainRejoin((m.opt("graceMs") as? Number)?.toLong() ?: 0)
            "error" -> {
                val replyTo = (m.opt("replyTo") as? Number)?.toInt()
                val mute = replyTo?.let { pendingMutes.remove(it) }
                if (mute != null) {
                    revertMute(mute.first, mute.second, m)
                    return
                }
                if (replyTo != null && qualityIds.remove(replyTo)) {
                    log.debug("the server ignored a quality change", mapOf("code" to m.opt("code")))
                    return
                }
                if (!noteServerPushback(m)) {
                    log.warn("server error", mapOf("code" to m.opt("code"), "message" to m.opt("message"), "fatal" to m.opt("fatal")))
                }
            }
            // Advisory; the close code that follows is authoritative.
            "kicked" -> Unit
            // Unknown message types are not errors (section 8).
            else -> log.debug("ignored message \"$type\"")
        }
    }

    /** Surface `rate_limited` / `limit_exceeded` as events. Returns false for other codes. */
    private fun noteServerPushback(wire: JSONObject): Boolean {
        when (wire.optString("code")) {
            "rate_limited" -> {
                val after = wire.optDouble("retryAfter", 0.0)
                emit(RoomEvent.RateLimited(if (after > 0) (after * 1000).toLong() else null))
            }
            "limit_exceeded" -> emit(
                RoomEvent.LimitExceeded(limitName(wire.opt("limit")) ?: "unknown", wire.opt("message") as? String ?: "a limit was exceeded"),
            )
            else -> return false
        }
        return true
    }

    private fun revertMute(slot: PubSlot, previous: Boolean, wire: JSONObject) {
        log.warn("the server refused the mute change", mapOf("code" to wire.opt("code"), "message" to wire.opt("message")))
        if (slot.publication == null || slot !in pubSlots || slot.userMuted == previous) return
        slot.userMuted = previous
        applyMute(slot, true)
    }

    // --- reconnection --------------------------------------------------------

    private fun handleSignalClose(s: SignalingConnection, info: CloseInfo) {
        if (s !== signal || _state.value == RoomState.DISCONNECTED) return
        signal = null
        log.info("signaling closed (${info.code})")
        // After a `kicked` the session is over whatever code the close carries.
        val announced = info.kickedReason != null || info.kickedMessage != null
        val action = classifyClose(info.code).let {
            if (announced && it !is CloseAction.Final) classifyClose(closeCodeForKicked(info.kickedReason)) else it
        }
        if (action is CloseAction.Final) {
            finalize(action.reason, closeError(action.reason, info))
            return
        }
        // A rejected token can only be replaced through getToken.
        if (policy == null || (action == CloseAction.Token && getToken == null)) {
            val reason = reasonWithoutRetry(action, info.code)
            finalize(reason, closeError(reason, info))
            return
        }
        val retryAfter = info.fatalError?.optDouble("retryAfter", 0.0)?.takeIf { it > 0 }
        enterReconnecting(action, retryAfter?.let { (it * 1000).toLong() }, false)
    }

    private fun closeError(reason: DisconnectReason, info: CloseInfo): PurpleumeException? {
        info.fatalError?.let { return fromWireError(it) }
        // The advisory `kicked` that preceded the close: its message and reason are kept, whatever the close code.
        val text = info.kickedMessage
        val why = info.kickedReason
        return when (reason) {
            // Removed by the REST API or by moderation: `reason` says which (kicked, banned, moderation).
            DisconnectReason.KICKED -> err(PurpleumeErrorCode.FORBIDDEN, text ?: "the participant was removed from the room", reason = why)
            DisconnectReason.ROOM_CLOSED, DisconnectReason.REPLACED ->
                if (text == null && why == null) null else err(PurpleumeErrorCode.NOT_CONNECTED, text ?: "the session was ended by the server", retryable = false, reason = why)
            DisconnectReason.SERVER_RESTART, DisconnectReason.IDLE_TIMEOUT -> null
            DisconnectReason.UNAUTHORIZED -> err(PurpleumeErrorCode.UNAUTHORIZED, text ?: "the connection token was rejected", retryable = false, reason = why)
            DisconnectReason.FORBIDDEN -> err(PurpleumeErrorCode.FORBIDDEN, text ?: "the server refused this participant", reason = why)
            DisconnectReason.RATE_LIMITED -> err(PurpleumeErrorCode.RATE_LIMITED, text ?: "the client was rate limited", reason = why)
            DisconnectReason.REGION_AT_CAPACITY -> err(PurpleumeErrorCode.REGION_AT_CAPACITY, text ?: "the region is at capacity", reason = why)
            DisconnectReason.PROTOCOL_ERROR ->
                err(PurpleumeErrorCode.INVALID_REQUEST, text ?: "the server rejected a message from this SDK; it may be outdated", retryable = false, reason = why)
            else -> err(PurpleumeErrorCode.CONNECTION_FAILED, text ?: "the connection was lost (close code ${info.code})", reason = why)
        }
    }

    private fun enterReconnecting(action: CloseAction, retryAfterMs: Long?, immediate: Boolean) {
        _state.value = RoomState.RECONNECTING
        onMessages { pause() }
        stopMonitor()
        restartJob?.cancel()
        restartJob = null
        negotiator.reset()
        val id = ++loopId
        scope.launch {
            try {
                reconnectLoop(id, action, retryAfterMs, immediate)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Throwable) {
                log.error("reconnect loop failed", e)
                finalize(DisconnectReason.RECONNECT_FAILED, toError(e, PurpleumeErrorCode.INTERNAL))
            }
        }
    }

    private suspend fun reconnectLoop(id: Int, first: CloseAction, firstRetryAfterMs: Long?, immediate: Boolean) {
        val policy = policy ?: return
        fun isStale() = id != loopId || _state.value != RoomState.RECONNECTING
        val droppedAt = deps.now()
        var action = first
        var retryAfterMs = firstRetryAfterMs
        // A drained node holds the session state: nothing to resume, ever.
        var fresh = first == CloseAction.Fresh
        // A core taken directly is only a cover for when no edge can be used. When that
        // connection is lost the core may have gone silent and the room moved to the other core
        // (a resume holds only on the node that issued it), and the edges may answer again:
        // choose again and join as a new session. A room on an edge is left alone: when the room
        // moves between cores the edge follows it and keeps the connection, and after a plain
        // network drop the session is resumed on the same edge.
        val coreDirect = connectionInfo.via == ConnectionVia.CORE
        var fetchedForRestart = false
        var tokenRetried = false
        var lastError: PurpleumeException? = null
        // After a drain the region's endpoints are chosen again, without the draining node.
        var reselected = false
        var nextEndpoint = 0

        var attempt = 0
        while (true) {
            attempt++
            if (reconnectExhausted(policy, attempt, deps.now() - droppedAt, resumeWindowMs)) {
                finalize(
                    DisconnectReason.RECONNECT_FAILED,
                    lastError ?: err(PurpleumeErrorCode.CONNECTION_FAILED, "the connection could not be re-established"),
                )
                return
            }
            if (action == CloseAction.Fresh || (coreDirect && action == CloseAction.Resume)) fresh = true
            val delayMs = if (attempt == 1 && immediate) 0 else reconnectDelay(action, attempt, policy, retryAfterMs, deps.random)
            emit(RoomEvent.Reconnecting(attempt, delayMs))
            if (delayMs > 0) delay(delayMs)
            if (isStale()) return

            // A new token is needed when the server rejected this one, when it has expired,
            // and once after a server restart.
            val rejected = action == CloseAction.Token
            if (rejected && (tokenRetried || getToken == null)) {
                finalize(
                    DisconnectReason.UNAUTHORIZED,
                    lastError ?: err(PurpleumeErrorCode.UNAUTHORIZED, "the connection token was rejected", retryable = false),
                )
                return
            }
            if (getToken != null && (rejected || isExpired(claims, deps.now()) || (fresh && !fetchedForRestart))) {
                if (rejected) tokenRetried = true
                try {
                    // An application that never answers must not keep the room in RECONNECTING.
                    val next = withTimeoutOrNull(TOKEN_TIMEOUT_MS) { getToken.invoke() }
                        ?: throw err(PurpleumeErrorCode.TIMEOUT, "getToken did not return within $TOKEN_TIMEOUT_MS ms")
                    if (isStale()) return
                    val nextClaims = decodeToken(next)
                    // The node in use accepts any token of its region; only another region moves the room.
                    if (!options.rtcUrl.isNullOrEmpty() || nextClaims.region != claims.region) {
                        val home = ConnectionInfo(resolveUrl(nextClaims, options.rtcUrl), ConnectionVia.HOME)
                        endpoints = listOf(home)
                        setEndpoint(home)
                    }
                    token = next
                    claims = nextClaims
                    fetchedForRestart = true
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    if (isStale()) return
                    lastError = toError(e, PurpleumeErrorCode.UNAUTHORIZED, "getToken failed")
                    log.warn("getToken failed", e)
                    if (rejected) {
                        finalize(DisconnectReason.UNAUTHORIZED, lastError)
                        return
                    }
                    action = CloseAction.Resume
                    continue
                }
            }

            // A drained node (or a lost core) is left for another one of the region (a resume goes back to the same node).
            if (fresh && !reselected) {
                reselected = true
                val draining = url
                val list = endpointsFor(claims, options, deps, draining)
                if (isStale()) return
                endpoints = list
                nextEndpoint = 0
                setEndpoint(list[0])
                if (url != draining) log.info("moving off $draining to $url")
            }

            val resume = if (!fresh && resumeToken.isNotEmpty() && deps.now() - droppedAt < resumeWindowMs) localParticipant.sid to resumeToken else null
            try {
                val (s, joined) = openAndJoin(token, resume)
                if (isStale()) {
                    s.leave()
                    return
                }
                adopt(s, joined, resume != null, false)
                return
            } catch (e: JoinFailure) {
                if (isStale()) return
                lastError = e.error
                log.info("reconnect attempt $attempt failed", e.error)
                if (reselected && nodeUnavailable(e) && nextEndpoint + 1 < endpoints.size) {
                    nextEndpoint++
                    setEndpoint(endpoints[nextEndpoint])
                }
                val next = if (e.closeCode != null) classifyClose(e.closeCode) else CloseAction.Resume
                if (next is CloseAction.Final) {
                    finalize(next.reason, e.error)
                    return
                }
                action = next
                retryAfterMs = e.retryAfterMs
            }
        }
    }

    /** `serverRestart`: move off the draining node at a random moment in the first half of the grace period. */
    private fun scheduleDrainRejoin(graceMs: Long) {
        // Without reconnection the server's `4002` close ends the room.
        if (policy == null || restartJob != null) return
        val wait = (deps.random() * (maxOf(0L, graceMs) / 2.0)).roundToLong()
        log.info("server is restarting, rejoining in $wait ms")
        restartJob = scope.launch {
            delay(wait)
            restartJob = null
            if (_state.value != RoomState.CONNECTED) return@launch
            val s = signal
            signal = null
            // End the old session cleanly so it does not linger for the resume window.
            if (s?.isOpen == true) s.send(JSONObject().put("type", "leave"))
            s?.close()
            enterReconnecting(CloseAction.Fresh, null, true)
        }
    }

    private fun finalize(reason: DisconnectReason, error: PurpleumeException?) {
        if (_state.value == RoomState.DISCONNECTED) return
        _state.value = RoomState.DISCONNECTED
        onMessages { stop() }
        stopAdaptive()
        loopId++
        stopMonitor()
        // Not cancelled when it is the job running this very code (a drain rejoin that gave up).
        restartJob = null

        val pending = if (reason == DisconnectReason.CLIENT_INITIATED) {
            err(PurpleumeErrorCode.ABORTED, "the room was disconnected")
        } else {
            err(PurpleumeErrorCode.NOT_CONNECTED, "the room is disconnected")
        }
        negotiator.stop(pending)
        val s = signal
        signal = null
        s?.close()
        // A rejoin in flight: the session it opens or resumes is not wanted any more.
        connecting?.leave()

        for (slot in pubSlots) {
            releaseMedia(slot)
            val pub = slot.publication
            if (pub != null) pub.track.detachView(null) else slot.deferred.completeExceptionally(pending)
        }
        pubSlots.clear()
        for (slot in subSlots.values) if (!slot.established) slot.deferred.completeExceptionally(pending)
        subSlots.clear()
        for (p in remoteParticipants.values) {
            for (pub in p.publications.values) {
                pub.track?.detachView(null)
                pub.track = null
                pub.subscribed = false
                pub.paused = false
                pub.gone = pending
            }
        }
        closePeer()
        log.info("disconnected (${reason.value})")
        emit(RoomEvent.Disconnected(reason, error))
        runCatching { deps.onFinalized() }
    }

    // --- platform signals (lifecycle, network) -------------------------------

    /** The default network changed (Wi-Fi to cellular, ...): the old ICE path is gone or about to be. */
    internal fun onNetworkChanged() {
        scope.launch {
            if (_state.value != RoomState.CONNECTED || pc == null) return@launch
            log.info("network changed, restarting ICE")
            onMessages { probe() }
            negotiator.request(iceRestart = true)
        }
    }

    /** No activity is visible any more. Without a foreground service the camera must stop capturing. */
    internal fun onAppBackground() {
        scope.launch {
            inBackground = true
            if (deps.keepsAliveInBackground()) return@launch
            for (slot in pubSlots) if (slot.source == TrackSource.CAMERA && slot.owned) pauseForBackground(slot)
            // Android 9+ may give a background app silence from the microphone while the call,
            // and its minutes, go on. Said once per room, for the developer.
            if (!warnedBackgroundMicrophone && pubSlots.any { it.source == TrackSource.MICROPHONE && it.owned }) {
                warnedBackgroundMicrophone = true
                log.warn("the app went to the background without RoomForegroundService: Android may silence the microphone while the call stays connected")
            }
        }
    }

    internal fun onAppForeground() {
        scope.launch {
            inBackground = false
            onMessages { probe() }
            for (slot in pubSlots) {
                if (slot.source != TrackSource.CAMERA || !slot.owned) continue
                runCatching { (slot.media as? CameraControl)?.resume() }
                // Lift only our own background mute: a mute by the server is the server's to lift.
                if (slot.backgroundMuted) {
                    slot.backgroundMuted = false
                    if (!slot.serverMuted) {
                        setUserMute(slot, false)
                    } else {
                        // An unmute is refused while the server mutes the track: it is said when
                        // the server lifts its mute (`onOwnTrackMuted`).
                        slot.userMuted = false
                        applyMute(slot, true)
                    }
                }
            }
            // Media may have died while the process was frozen; do not wait for the ICE timers.
            val peer = pc
            if (_state.value == RoomState.CONNECTED && peer != null && (peer.iceState == IceState.DISCONNECTED || peer.iceState == IceState.FAILED)) {
                negotiator.request(iceRestart = true)
            }
        }
    }

    // --- stats and quality ---------------------------------------------------

    private suspend fun sampleStats(peer: RtcPeer): RoomStats {
        val report = try {
            peer.getStats()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            throw err(PurpleumeErrorCode.INTERNAL, "statistics are not available", e)
        }
        val (stats, sample) = normalizeStats(report, lastSample, deps.now())
        // Keep a baseline at least a second old so rates are not computed over a blink.
        val last = lastSample
        if (pc === peer && (last == null || sample.timestamp - last.timestamp >= 1000)) lastSample = sample
        return stats
    }

    private fun startMonitor() {
        stopMonitor()
        monitorJob = scope.launch {
            while (true) {
                delay(QUALITY_INTERVAL_MS)
                val peer = pc
                if (_state.value != RoomState.CONNECTED || peer == null) continue
                if (peer.iceState == IceState.FAILED || peer.iceState == IceState.DISCONNECTED) {
                    setQuality(ConnectionQuality.LOST)
                    continue
                }
                try {
                    val s = sampleStats(peer)
                    if (pc === peer && (s.rttMs != null || s.packetLoss != null)) setQuality(qualityOf(s))
                } catch (_: PurpleumeException) {
                    // No stats this round.
                }
            }
        }
    }

    private fun stopMonitor() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun setQuality(quality: ConnectionQuality) {
        if (!::localParticipant.isInitialized || _state.value == RoomState.DISCONNECTED) return
        val lp = localParticipant
        if (lp.connectionQuality == quality) return
        lp.connectionQuality = quality
        emit(RoomEvent.ConnectionQualityChanged(lp, quality))
    }
}
