package com.purpleume.rtc

import com.purpleume.rtc.internal.CameraControl
import com.purpleume.rtc.internal.Cover
import com.purpleume.rtc.internal.Direction
import com.purpleume.rtc.internal.IceCandidateInit
import com.purpleume.rtc.internal.IceServer
import com.purpleume.rtc.internal.IceState
import com.purpleume.rtc.internal.LogSink
import com.purpleume.rtc.internal.MediaCapture
import com.purpleume.rtc.internal.MediaHandle
import com.purpleume.rtc.internal.RtcPeer
import com.purpleume.rtc.internal.RtcPeerEvents
import com.purpleume.rtc.internal.RtcPeerFactory
import com.purpleume.rtc.internal.RtcTransceiver
import com.purpleume.rtc.internal.SendEncoding
import com.purpleume.rtc.internal.SignalSocket
import com.purpleume.rtc.internal.SocketFactory
import com.purpleume.rtc.internal.SocketListener
import com.purpleume.rtc.internal.ViewBinder
import com.purpleume.rtc.internal.ViewWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** A syntactically valid connection token (the signature is never checked by a client). */
internal fun makeToken(region: String? = "sjc", room: String = "standup", exp: Long? = null, extra: Map<String, Any> = emptyMap()): String {
    fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
    val payload = JSONObject().put("sub", "user-42").put("room", room)
    if (region != null) payload.put("region", region)
    if (exp != null) payload.put("exp", exp)
    for ((k, v) in extra) payload.put(k, v)
    return b64("""{"alg":"EdDSA","typ":"JWT"}""") + "." + b64(payload.toString()) + ".c2lnbmF0dXJlLXNpZ25hdHVyZQ"
}

internal const val FAKE_SDP_SECRET = "a=ice-pwd:SuperSecretIcePassword"
internal const val TURN_CREDENTIAL = "pZ0x3kq1mJ8mF0aQ2n7b6Yc4dUs="

internal fun wireTrack(sid: String, kind: String = "video", source: String = "camera", muted: Boolean = false, moderation: String = "clear"): JSONObject =
    JSONObject().put("sid", sid).put("kind", kind).put("source", source).put("muted", muted).put("moderation", moderation)

internal fun wireParticipant(sid: String, identity: String, vararg tracks: JSONObject): JSONObject =
    JSONObject().put("sid", sid).put("identity", identity).put("name", identity.uppercase())
        .put("joinedAt", "2026-11-15T09:00:02Z").put("tracks", JSONArray(tracks.toList()))

/** One accepted WebSocket on the fake server. */
internal class FakeSocket(val url: String, private val listener: SocketListener, private val net: FakeNet) : SignalSocket {
    val sent = ArrayList<JSONObject>()
    var closedByClient: Int? = null
    var open = false
    var participantSid = ""
    var session = 0

    override fun send(text: String): Boolean {
        val m = JSONObject(text)
        sent.add(m)
        net.onClientMessage(this, m)
        return true
    }

    override fun close(code: Int) {
        if (closedByClient == null) closedByClient = code
        open = false
    }

    fun accept() {
        open = true
        listener.onOpen()
    }

    fun push(message: JSONObject) = listener.onText(message.toString())
    fun pushRaw(text: String) = listener.onText(text)

    /** The server (or the network) ends the connection. */
    fun serverClose(code: Int, reason: String = "") {
        open = false
        listener.onClosed(code, reason)
    }

    fun sentOf(type: String): List<JSONObject> = sent.filter { it.optString("type") == type }
    val offers: List<JSONObject> get() = sentOf("offer")
}

/**
 * A scripted in-memory media node: accepts sockets, answers `join`, `offer` and `ping`
 * the way the real server does, unless a test takes over.
 */
internal class FakeNet : SocketFactory {
    val sockets = ArrayList<FakeSocket>()
    val last: FakeSocket get() = sockets.last()

    /** The server cannot be reached at all. */
    var unreachable = false

    /** Accept the WebSocket but never answer anything. */
    var silent = false
    var autoOpen = true
    var answerPings = true

    /** Hold `offer`s instead of answering; see [answer]. */
    var holdOffers = false
    val heldOffers = ArrayList<Pair<FakeSocket, JSONObject>>()

    /** Accept `resume` (same participant sid) when the session is known. */
    var acceptResume = true
    var participants = JSONArray()
    var grants: JSONObject = JSONObject().put("publish", true).put("subscribe", true).put("sources", JSONArray(listOf("camera", "microphone", "screen")))
    var moderation: JSONObject = JSONObject().put("enabled", true).put("available", true).put("failMode", "open")
    var maxCameraBitrate = 1_500_000

    /** `joined.limits.maxResolution`; `null`: a server that predates the member. */
    var maxResolution: String? = null
    var pingIntervalMs = 10_000
    var resumeWindowMs = 60_000

    /**
     * Runs right after `joined` is pushed, before the room's thread runs: frames pushed here
     * are queued ahead of the room picking up `joined` (the real socket's reader can do that).
     */
    var afterJoined: ((FakeSocket) -> Unit)? = null

    /** Reply to `join` with this instead of `joined` (then close with the code). */
    var joinError: Pair<JSONObject, Int>? = null

    /** Close code sent instead of answering `join`, without an error message. */
    var joinClose: Int? = null

    /** mid -> code for `answer.rejected`. */
    val reject = HashMap<String, String>()

    /** mid -> `limit` of its entry in `answer.rejected`; none for a server that predates the member. */
    val rejectLimit = HashMap<String, String>()

    /** `participant.tracks` of a resumed `joined`. `null`: a server that predates the member. */
    var ownTracks: JSONArray? = null

    /** `joined.data`; `null`: the server offers no messages. */
    var data: JSONObject? = null

    /** Reply to `hello` on /data; `null`: none. */
    var dataReady: JSONObject? = JSONObject().put("type", "ready").put("canSend", true).put("pingIntervalMs", 25_000)

    /** Reply to the next `offer` with this error instead of an answer. */
    var offerError: JSONObject? = null

    private var sessions = 0
    private var resumeTokens = 0
    private var currentSid = ""

    override fun open(url: String, listener: SocketListener): SignalSocket {
        if (unreachable) throw IllegalStateException("unreachable")
        val s = FakeSocket(url, listener, this)
        sockets.add(s)
        if (autoOpen) s.accept()
        return s
    }

    fun joinedMessage(socket: FakeSocket, join: JSONObject): JSONObject {
        val resume = join.optJSONObject("resume")
        val resumed = acceptResume && resume != null && resume.optString("participantSid") == currentSid && currentSid.isNotEmpty()
        if (!resumed) {
            sessions++
            currentSid = "pa_local_$sessions"
        }
        socket.participantSid = currentSid
        socket.session = sessions
        return JSONObject()
            .put("type", "joined").put("replyTo", join.optInt("id")).put("resumed", resumed)
            .put(
                "participant",
                JSONObject().put("sid", currentSid).put("identity", "user-42").put("name", "Aiko").put("grants", grants)
                    .apply { if (resumed) ownTracks?.let { put("tracks", it) } },
            )
            .put("room", JSONObject().put("name", "standup").put("sid", "rm_$sessions"))
            .put("region", "sjc")
            .put(
                "iceServers",
                JSONArray()
                    .put(JSONObject().put("urls", JSONArray(listOf("stun:turn.sjc.purpleume.com:3478"))))
                    .put(
                        JSONObject().put("urls", JSONArray(listOf("turn:turn.sjc.purpleume.com:3478?transport=udp")))
                            .put("username", "1794787200:pa").put("credential", TURN_CREDENTIAL),
                    ),
            )
            .put("participants", participants)
            .put(
                "limits",
                JSONObject().put("maxPublishTracks", 4).put("maxSubscribeTracks", 50).put("maxParticipants", 50)
                    .put("maxCameraBitrate", maxCameraBitrate).put("maxScreenBitrate", if (maxCameraBitrate == 0) 0 else 2_500_000)
                    .put("maxMessageBytes", 65536).apply { maxResolution?.let { put("maxResolution", it) } },
            )
            .put("resumeToken", "rt_resume_token_${++resumeTokens}")
            .put("resumeWindowMs", resumeWindowMs).put("pingIntervalMs", pingIntervalMs)
            .put("moderation", moderation)
            .apply { data?.let { put("data", it) } }
    }

    fun answerMessage(socket: FakeSocket, offer: JSONObject): JSONObject {
        val pubs = JSONArray()
        val rejected = JSONArray()
        offer.getJSONArray("publications").let { a ->
            for (i in 0 until a.length()) {
                val mid = a.getJSONObject(i).getString("mid")
                if (mid in reject) rejected.put(JSONObject().put("mid", mid).put("code", reject[mid]).apply { rejectLimit[mid]?.let { put("limit", it) } })
                else pubs.put(JSONObject().put("mid", mid).put("trackSid", "tr_s${socket.session}_m$mid"))
            }
        }
        offer.getJSONArray("subscriptions").let { a ->
            for (i in 0 until a.length()) {
                val mid = a.getJSONObject(i).getString("mid")
                if (mid in reject) rejected.put(JSONObject().put("mid", mid).put("code", reject[mid]).apply { rejectLimit[mid]?.let { put("limit", it) } })
            }
        }
        val answer = JSONObject().put("type", "answer").put("replyTo", offer.getInt("id"))
            .put("sdp", "v=0\r\nanswer\r\n$FAKE_SDP_SECRET\r\n").put("publications", pubs)
        if (rejected.length() > 0) answer.put("rejected", rejected)
        return answer
    }

    /** Answer the oldest held offer. */
    fun answer() {
        val (socket, offer) = heldOffers.removeAt(0)
        socket.push(answerMessage(socket, offer))
    }

    fun onClientMessage(socket: FakeSocket, m: JSONObject) {
        if (silent) return
        when (m.optString("type")) {
            "join" -> {
                val error = joinError
                val close = joinClose
                when {
                    error != null -> {
                        socket.push(JSONObject(error.first.toString()).put("type", "error").put("fatal", true).put("replyTo", m.optInt("id")))
                        socket.serverClose(error.second)
                    }
                    close != null -> socket.serverClose(close)
                    else -> {
                        socket.push(joinedMessage(socket, m))
                        afterJoined?.invoke(socket)
                    }
                }
            }
            "offer" -> {
                val error = offerError
                when {
                    error != null -> {
                        offerError = null
                        socket.push(JSONObject(error.toString()).put("type", "error").put("fatal", false).put("replyTo", m.optInt("id")))
                    }
                    holdOffers -> heldOffers.add(socket to m)
                    else -> socket.push(answerMessage(socket, m))
                }
            }
            "hello" -> dataReady?.let { socket.push(it) }
            "ping" -> if (answerPings) socket.push(JSONObject().put("type", "pong").put("ts", m.opt("ts")).put("serverTime", 1))
        }
    }
}

internal class FakeMedia(override val kind: TrackKind, override val width: Int = 0, override val height: Int = 0, val label: String = "") :
    MediaHandle, CameraControl {
    override var enabled = true
    override val native: Any? = null
    override var onEnded: (() -> Unit)? = null
    var released = false
    var paused = false
    var facing = CameraFacing.FRONT

    override fun release() {
        released = true
    }

    override suspend fun switchCamera(): CameraFacing {
        facing = if (facing == CameraFacing.FRONT) CameraFacing.BACK else CameraFacing.FRONT
        return facing
    }

    override fun pause() {
        paused = true
    }

    override fun resume() {
        paused = false
    }
}

internal class FakeCapture : MediaCapture {
    val captured = ArrayList<FakeMedia>()
    var cameraOptions: CameraOptions? = null
    var failure: PurpleumeException? = null

    private fun make(kind: TrackKind, w: Int, h: Int, label: String): FakeMedia {
        failure?.let { throw it }
        return FakeMedia(kind, w, h, label).also { captured.add(it) }
    }

    /** While set, opening the camera waits for it (the real one waits up to 2 s for a first frame). */
    var cameraGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var cameraOpens = 0

    override suspend fun camera(options: CameraOptions): MediaHandle {
        cameraOptions = options
        cameraOpens++
        cameraGate?.await()
        return make(TrackKind.VIDEO, options.width, options.height, "camera")
    }

    override suspend fun microphone(options: MicrophoneOptions): MediaHandle = make(TrackKind.AUDIO, 0, 0, "microphone")
    override suspend fun screen(permissionResult: Any, options: ScreenOptions): MediaHandle = make(TrackKind.VIDEO, 1920, 1080, "screen")
    override fun wrap(track: Any): MediaHandle = track as FakeMedia
}

internal class FakeTransceiver(val kind: TrackKind, val encodings: List<SendEncoding>, val sending: Boolean) : RtcTransceiver {
    override var mid: String? = null
    override var direction: Direction = if (sending) Direction.SEND_ONLY else Direction.RECV_ONLY
    override val encodingCount: Int get() = encodings.size
    var track: MediaHandle? = null
    var bitrates: List<SendEncoding> = encodings
    override val receiverTrack: MediaHandle = FakeMedia(kind, label = "remote")

    override fun replaceTrack(track: MediaHandle?) {
        this.track = track
    }

    override fun setMaxBitrates(encodings: List<SendEncoding>) {
        bitrates = encodings
    }
}

internal class FakePeer(val iceServers: List<IceServer>, val events: RtcPeerEvents) : RtcPeer {
    val transceivers = ArrayList<FakeTransceiver>()
    val offers = ArrayList<Boolean>()
    val added = ArrayList<IceCandidateInit>()
    var rollbacks = 0
    var closed = false
    var appliedIceServers: List<IceServer>? = null
    var failCreateOffer = false
    var stats: List<Map<String, Any?>> = emptyList()

    override var hasLocalOffer = false
    override var hasRemoteDescription = false
    override var iceState = IceState.NEW

    override fun setIceServers(servers: List<IceServer>) {
        appliedIceServers = servers
    }

    override fun addSendTransceiver(track: MediaHandle, encodings: List<SendEncoding>): RtcTransceiver =
        FakeTransceiver(track.kind, encodings, true).also {
            it.track = track
            transceivers.add(it)
        }

    override fun addRecvTransceiver(kind: TrackKind): RtcTransceiver = FakeTransceiver(kind, emptyList(), false).also { transceivers.add(it) }

    override suspend fun createOffer(iceRestart: Boolean): String {
        if (failCreateOffer) throw IllegalStateException("no codecs")
        offers.add(iceRestart)
        return "v=0\r\noffer ${offers.size}\r\n$FAKE_SDP_SECRET\r\n"
    }

    override suspend fun setLocalOffer(sdp: String) {
        hasLocalOffer = true
        // Like a real PeerConnection: mids are assigned in creation order by the first offer that contains the section.
        transceivers.forEachIndexed { i, t -> if (t.mid == null) t.mid = i.toString() }
    }

    override suspend fun rollback() {
        rollbacks++
        hasLocalOffer = false
    }

    override suspend fun setRemoteAnswer(sdp: String) {
        hasLocalOffer = false
        hasRemoteDescription = true
    }

    override fun addIceCandidate(candidate: IceCandidateInit) {
        added.add(candidate)
    }

    override suspend fun getStats(): List<Map<String, Any?>> = stats

    override fun close() {
        closed = true
    }

    fun ice(state: IceState) {
        iceState = state
        events.onIceState(state)
    }

    fun mid(mid: String): FakeTransceiver = transceivers.first { it.mid == mid }
}

internal class FakePeers : RtcPeerFactory {
    val peers = ArrayList<FakePeer>()
    val last: FakePeer get() = peers.last()

    /** Runs while the room sets itself up from `joined`. */
    var onCreate: () -> Unit = {}

    override fun create(iceServers: List<IceServer>, events: RtcPeerEvents): RtcPeer {
        onCreate()
        return FakePeer(iceServers, events).also { peers.add(it) }
    }
}

internal class FakeBinder : ViewBinder {
    /** view -> what covers it, for every bound view. */
    val bound = LinkedHashMap<Any, Cover>()

    /** Every change of cover, as `from to to`. */
    val changes = ArrayList<Pair<Cover, Cover>>()

    override fun bind(track: MediaHandle, view: Any, cover: Cover) {
        bound[view] = cover
    }

    override fun unbind(track: MediaHandle, view: Any, cover: Cover) {
        bound.remove(view)
    }

    override fun setCover(track: MediaHandle, view: Any, from: Cover, to: Cover) {
        check(bound[view] == from) { "cover changed from $from but the view had ${bound[view]}" }
        changes.add(from to to)
        bound[view] = to
    }
}

/** Adaptive stream's watcher: records what is watched and reports when a test says so. */
internal class FakeWatcher : ViewWatcher {
    private val callbacks = LinkedHashMap<Any, (Boolean, Int?) -> Unit>()

    /** Views watched right now, in the order they started. */
    val watched: List<Any> get() = callbacks.keys.toList()

    /** `visibleRatio` of every watch, in order. */
    val ratios = ArrayList<Double>()

    override fun watch(view: Any, visibleRatio: Double, onChange: (visible: Boolean, heightPx: Int?) -> Unit): () -> Unit {
        callbacks[view] = onChange
        ratios.add(visibleRatio)
        return { if (callbacks[view] === onChange) callbacks.remove(view) }
    }

    /** What the platform would report for [view]. */
    fun report(view: Any, visible: Boolean, heightPx: Int?) {
        callbacks.getValue(view)(visible, heightPx)
    }
}

/** Everything a room test needs, on the virtual clock of [scope]. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Harness(val scope: TestScope) {
    val net = FakeNet()
    val peers = FakePeers()
    val capture = FakeCapture()
    val binder = FakeBinder()
    val watcher = FakeWatcher()
    val logs = ArrayList<String>()
    val events = ArrayList<RoomEvent>()
    var random = 0.5
    var foregroundService = false
    var finalized = 0
    val roomScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler))

    val deps = RoomDeps(
        scope = roomScope,
        sockets = net,
        peers = peers,
        capture = capture,
        binder = binder,
        now = { scope.testScheduler.currentTime },
        random = { random },
        logSink = LogSink { level, line -> logs.add("$level $line") },
        platform = "android/test",
        keepsAliveInBackground = { foregroundService },
        onFinalized = { finalized++ },
        watcher = watcher,
    )

    suspend fun connect(token: String = makeToken(), options: ConnectOptions = ConnectOptions(logLevel = LogLevel.DEBUG)): Room {
        val room = Room.connectWith(token, options, deps)
        room.eventTap = { events.add(it) }
        return room
    }

    val pc: FakePeer get() = peers.last
    val ws: FakeSocket get() = net.last
    fun settle() = scope.testScheduler.runCurrent()
    fun advance(ms: Long) {
        scope.testScheduler.advanceTimeBy(ms)
        scope.testScheduler.runCurrent()
    }

    inline fun <reified T : RoomEvent> eventsOf(): List<T> = events.filterIsInstance<T>()
}

/** Run a room scenario on virtual time and release the room's scope afterwards. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun roomTest(block: suspend Harness.() -> Unit) = runTest {
    val h = Harness(this)
    try {
        h.block()
    } finally {
        h.roomScope.cancel()
    }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
internal fun JSONObject.mids(field: String): List<String> = getJSONArray(field).objects().map { it.getString("mid") }

internal suspend fun failure(block: suspend () -> Unit): PurpleumeException {
    try {
        block()
    } catch (e: PurpleumeException) {
        return e
    }
    throw AssertionError("expected a PurpleumeException")
}
