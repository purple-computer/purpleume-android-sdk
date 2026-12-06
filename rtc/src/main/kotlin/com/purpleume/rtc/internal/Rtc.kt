package com.purpleume.rtc.internal

import com.purpleume.rtc.CameraFacing
import com.purpleume.rtc.CameraOptions
import com.purpleume.rtc.ConnectionQuality
import com.purpleume.rtc.ConnectionType
import com.purpleume.rtc.MicrophoneOptions
import com.purpleume.rtc.ModerationAction
import com.purpleume.rtc.ModerationFailMode
import com.purpleume.rtc.RoomStats
import com.purpleume.rtc.ScreenOptions
import com.purpleume.rtc.TrackKind
import com.purpleume.rtc.TrackLayer
import com.purpleume.rtc.TrackModerationState
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

/*
 * The seam between the protocol/state logic (pure JVM, unit-tested with fakes) and
 * native WebRTC + Android (com.purpleume.rtc.android.*).
 */

/** An `RTCIceServer`, passed to the PeerConnection unmodified. */
internal class IceServer(val urls: List<String>, val username: String?, val credential: String?) {
    // The credential must never be printed.
    override fun toString(): String = "IceServer(urls=$urls)"
}

internal class IceCandidateInit(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int?)

internal enum class IceState { NEW, CHECKING, CONNECTED, DISCONNECTED, FAILED, CLOSED }

internal enum class Direction { SEND_ONLY, RECV_ONLY, INACTIVE }

/** One RTP send encoding. A single encoding has `rid == null`. */
internal data class SendEncoding(val rid: String?, val scaleDownBy: Double, val maxBitrate: Int?)

/** A media track: local (captured or app-provided) or the receiving end of a transceiver. */
internal interface MediaHandle {
    val kind: TrackKind
    var enabled: Boolean

    /** Capture size for local video, 0 when unknown. */
    val width: Int
    val height: Int

    /** The `org.webrtc.MediaStreamTrack`, when there is one. */
    val native: Any?

    /** Called when capture ends by itself (the user stopped screen sharing from the system UI). */
    var onEnded: (() -> Unit)?

    /** Stop capturing and free the track. Only called for tracks the SDK captured. */
    fun release()
}

/** Extra controls of a camera the SDK captured. */
internal interface CameraControl {
    suspend fun switchCamera(): CameraFacing

    /** Stop the capturer but keep the track (app went to the background). */
    fun pause()

    fun resume()
}

/** Captures local media. Implementations check runtime permissions and never show UI. */
internal interface MediaCapture {
    suspend fun camera(options: CameraOptions): MediaHandle
    suspend fun microphone(options: MicrophoneOptions): MediaHandle
    suspend fun screen(permissionResult: Any, options: ScreenOptions): MediaHandle

    /** Wrap an application-owned `org.webrtc.MediaStreamTrack`. */
    fun wrap(track: Any): MediaHandle
}

internal interface RtcTransceiver {
    /** Assigned once a local description that contains the section was set. */
    val mid: String?
    var direction: Direction

    /** Number of send encodings the transceiver was created with (0 for receive transceivers). */
    val encodingCount: Int

    fun replaceTrack(track: MediaHandle?)
    /** Set the encodings' bitrate caps and, for a single encoding, its `scaleResolutionDownBy`. */
    fun setMaxBitrates(encodings: List<SendEncoding>)

    /** The remote track of this transceiver. Media is mapped by mid only. */
    val receiverTrack: MediaHandle
}

internal interface RtcPeerEvents {
    fun onIceCandidate(candidate: IceCandidateInit)
    fun onIceState(state: IceState)
}

/** One PeerConnection. Calls are made from the room's dispatcher; events may come from any thread. */
internal interface RtcPeer {
    val hasLocalOffer: Boolean
    val hasRemoteDescription: Boolean
    val iceState: IceState

    fun setIceServers(servers: List<IceServer>)
    fun addSendTransceiver(track: MediaHandle, encodings: List<SendEncoding>): RtcTransceiver
    fun addRecvTransceiver(kind: TrackKind): RtcTransceiver
    suspend fun createOffer(iceRestart: Boolean): String
    suspend fun setLocalOffer(sdp: String)
    suspend fun rollback()
    suspend fun setRemoteAnswer(sdp: String)
    fun addIceCandidate(candidate: IceCandidateInit)

    /** The stats report as plain maps: `type`, `id`, plus the members of each entry. */
    suspend fun getStats(): List<Map<String, Any?>>
    fun close()
}

internal fun interface RtcPeerFactory {
    fun create(iceServers: List<IceServer>, events: RtcPeerEvents): RtcPeer
}

/** What the SDK puts over the views of a track. */
internal enum class Cover {
    NONE,

    /** Flagged with action `blur`: a real blur where the view can show one, a placeholder elsewhere. */
    BLUR,

    /** The server withholds the track: an opaque black placeholder on every view. */
    PLACEHOLDER,
}

/** Binds tracks to views. Views are `Any` here so the logic runs without Android. */
internal interface ViewBinder {
    fun bind(track: MediaHandle, view: Any, cover: Cover)
    fun unbind(track: MediaHandle, view: Any, cover: Cover)
    fun setCover(track: MediaHandle, view: Any, from: Cover, to: Cover)
}

/** How a flagged track is hidden on one view. */
internal enum class BlurMode { RENDER_EFFECT, PLACEHOLDER }

/**
 * `RenderEffect` exists from API 31 and only affects content drawn through the view hierarchy:
 * a TextureView is, a SurfaceView's surface is composited separately and would stay sharp.
 */
internal fun blurModeFor(sdkInt: Int, isTextureView: Boolean): BlurMode =
    if (sdkInt >= 31 && isTextureView) BlurMode.RENDER_EFFECT else BlurMode.PLACEHOLDER

/** What one view shows under a cover: whether frames still reach it, and whether it carries the blur effect. */
internal data class ViewTreatment(val rendering: Boolean, val effect: Boolean)

/** A view keeps receiving frames only when uncovered or really blurred; everything else is the black placeholder. */
internal fun treatmentFor(cover: Cover, mode: BlurMode): ViewTreatment {
    val effect = cover == Cover.BLUR && mode == BlurMode.RENDER_EFFECT
    return ViewTreatment(rendering = cover == Cover.NONE || effect, effect = effect)
}

/**
 * What belongs over a track's views (protocol section 4.8): a blur while flagged with action
 * `blur`; a placeholder while the server withholds the track, which it does for a flag with
 * action `block` and for a track that is not analysed under fail mode `closed`.
 *
 * @param trackFailMode fail mode a `trackModerationStatus` gave for this track; `null` when the room's applies.
 */
internal fun coverFor(
    kind: TrackKind,
    moderation: TrackModerationState,
    action: ModerationAction?,
    trackFailMode: ModerationFailMode?,
    roomFailMode: ModerationFailMode,
): Cover = when {
    kind != TrackKind.VIDEO -> Cover.NONE
    moderation == TrackModerationState.FLAGGED -> when (action) {
        ModerationAction.BLUR -> Cover.BLUR
        ModerationAction.BLOCK -> Cover.PLACEHOLDER
        else -> Cover.NONE
    }
    moderation == TrackModerationState.UNAVAILABLE ->
        if ((trackFailMode ?: roomFailMode) == ModerationFailMode.CLOSED) Cover.PLACEHOLDER else Cover.NONE
    else -> Cover.NONE
}

// ---------------------------------------------------------------------------
// Simulcast layout and bitrates
// ---------------------------------------------------------------------------

/** Default send cap for a camera of the given capture size, bits per second. */
internal fun cameraBitrate(width: Int, height: Int): Int {
    val pixels = width.toLong() * height
    return when {
        pixels >= 3840L * 2160 -> 8_000_000
        pixels >= 1920L * 1080 -> 2_500_000
        pixels >= 1280L * 720 -> 1_500_000
        pixels >= 640L * 360 -> 800_000
        else -> 400_000
    }
}

/** Default send cap for a screen share of the given size, bits per second. */
internal fun screenBitrate(width: Int, height: Int): Int {
    val pixels = width.toLong() * height
    return when {
        pixels >= 3840L * 2160 -> 5_000_000
        pixels > 1920L * 1080 -> 2_500_000
        else -> 1_500_000
    }
}

/**
 * Largest screen-share picture, width x height, the server forwards in a room of each class
 * (`joined.limits.maxResolution`). The same values as the server's internal/sfu/roomclass.go:
 * one class step above the room (2560x1440, 3840x2160, 7680x4320) with its 1.5 times slack.
 * A class not listed here is not scaled (O3 KU7).
 */
internal val SCREEN_MAX_PIXELS: Map<String, Long> = mapOf(
    "720p" to 2560L * 1440 * 3 / 2,
    "1080p" to 3840L * 2160 * 3 / 2,
    "2160p" to 7680L * 4320 * 3 / 2,
)

/**
 * Size a screen share of [width] x [height] is scaled down to in a room of [maxResolution],
 * keeping its proportions (both sides even), or `null` when it already fits, its size is
 * unknown or the class is unknown.
 */
internal fun screenShareSize(width: Int, height: Int, maxResolution: String?): Pair<Int, Int>? {
    val max = SCREEN_MAX_PIXELS[maxResolution ?: return null] ?: return null
    if (width <= 0 || height <= 0 || width.toLong() * height <= max) return null
    val scale = sqrt(max.toDouble() / (width.toDouble() * height))
    var w = (width * scale / 2).toInt() * 2
    var h = (height * scale / 2).toInt() * 2
    // Floating point may land one step over; step down until it fits.
    while (w.toLong() * h > max) {
        if (w.toDouble() / width >= h.toDouble() / height) w -= 2 else h -= 2
    }
    return max(w, 2) to max(h, 2)
}

/**
 * The single encoding of a screen share: scaled down by the encoder to at most
 * [screenShareSize] for the room's class, and capped at [total].
 */
internal fun screenEncodings(width: Int, height: Int, total: Int?, maxResolution: String?): List<SendEncoding> {
    val fit = screenShareSize(width, height, maxResolution)
    val scale = if (fit == null) 1.0 else max(width.toDouble() / fit.first, height.toDouble() / fit.second)
    return listOf(SendEncoding(null, scale, total))
}

/** Apply the caller's wish, the SDK default and the server limit (0 = no limit). */
internal fun capBitrate(wanted: Int?, fallback: Int?, limit: Int): Int? {
    val value = if (wanted != null && wanted > 0) wanted else fallback
    if (value == null) return if (limit > 0) limit else null
    return if (limit > 0) min(value, limit) else value
}

/*
 * How many layers a camera is sent as, their rids, their sizes and their bitrates are fixed by
 * protocol section 4.10, so that a track looks the same whichever SDK published it. The Web
 * SDK (sdk/js/src/simulcast.ts) implements the same functions and asserts the same numbers.
 */

/** Shorter side (pixels) from which a camera is sent as two layers (`h`, `f`). */
internal const val TWO_LAYERS_MIN_SIDE = 270

/** Shorter side (pixels) from which a camera is sent as three layers (`q`, `h`, `f`). */
internal const val THREE_LAYERS_MIN_SIDE = 540

/** Number of encodings for a capture of [width] x [height]. A size that is not known (0) gets 3. */
internal fun layerCount(width: Int, height: Int): Int {
    val side = min(width, height)
    return when {
        side <= 0 -> 3
        side < TWO_LAYERS_MIN_SIDE -> 1
        side < THREE_LAYERS_MIN_SIDE -> 2
        else -> 3
    }
}

/**
 * Split a total send bitrate over [count] layers, lowest first: 1 : 3 : 11 for three, 1 : 3 for
 * two. The parts always add up to exactly [total], because the server's `maxCameraBitrate`
 * applies to the sum.
 */
internal fun splitBitrate(total: Int, count: Int): List<Int> {
    val sum = max(count, total)
    return when (count) {
        3 -> {
            val q = max(1, sum / 15)
            // Long arithmetic: 3 * total overflows an Int above 715 Mbit/s.
            val h = max(1, (sum.toLong() * 3 / 15).toInt())
            listOf(q, h, sum - q - h)
        }
        2 -> {
            val h = max(1, sum / 4)
            listOf(h, sum - h)
        }
        else -> listOf(sum)
    }
}

/**
 * Send encodings for a video publication: the single encoding when [simulcast] is off or the
 * capture is small, otherwise two (`h`, `f`) or three (`q`, `h`, `f`) layers, lowest first,
 * whose bitrates add up to [total].
 */
internal fun sendEncodings(simulcast: Boolean, width: Int, height: Int, total: Int?): List<SendEncoding> {
    val count = if (simulcast) layerCount(width, height) else 1
    val bitrates = total?.let { splitBitrate(it, count) }
    return when (count) {
        3 -> listOf(
            SendEncoding("q", 4.0, bitrates?.get(0)),
            SendEncoding("h", 2.0, bitrates?.get(1)),
            SendEncoding("f", 1.0, bitrates?.get(2)),
        )
        2 -> listOf(
            SendEncoding("h", 2.0, bitrates?.get(0)),
            SendEncoding("f", 1.0, bitrates?.get(1)),
        )
        else -> listOf(SendEncoding(null, 1.0, total))
    }
}

/** Round down to an even number of pixels, at least 2. */
private fun even(n: Double): Int = max(2, (n / 2).toInt() * 2)

/**
 * `publications[].layers` for [encodings]: the intended size of each layer (capture size over
 * its scale, rounded down to even), or the rid alone when the capture size is unknown. `null`
 * for a single encoding, which must not announce layers.
 */
internal fun intendedLayers(encodings: List<SendEncoding>, width: Int, height: Int): List<TrackLayer>? {
    if (encodings.size < 2) return null
    val known = width > 0 && height > 0
    return encodings.mapNotNull { e ->
        val rid = e.rid ?: return@mapNotNull null
        if (known) TrackLayer(rid, even(width / e.scaleDownBy), even(height / e.scaleDownBy)) else TrackLayer(rid)
    }
}

/** Layers from the wire (`Track.layers`): unknown rids and malformed entries are dropped; `null` when none is left. */
internal fun parseLayers(raw: org.json.JSONArray?): List<TrackLayer>? {
    raw ?: return null
    val out = ArrayList<TrackLayer>()
    for (i in 0 until raw.length()) {
        val l = raw.optJSONObject(i) ?: continue
        val rid = l.opt("rid") as? String ?: continue
        if (rid != "q" && rid != "h" && rid != "f") continue
        fun size(key: String): Int? = (l.opt(key) as? Number)?.toInt()?.takeIf { it > 0 }
        out.add(TrackLayer(rid, size("width"), size("height")))
    }
    return out.ifEmpty { null }
}

// ---------------------------------------------------------------------------
// Stats
// ---------------------------------------------------------------------------

/** Counters kept between two `getStats()` calls to turn totals into rates. */
internal data class StatsSample(
    val timestamp: Long,
    val bytesSent: Double,
    val bytesReceived: Double,
    val packetsSent: Double,
    val packetsReceived: Double,
    val lostInbound: Double,
    val lostOutbound: Double,
)

private fun num(v: Any?): Double? = (v as? Number)?.toDouble()?.takeIf { it.isFinite() }

/**
 * Normalise a stats report. Bitrates and the receive-side loss are differences against
 * [previous], so the first call reports `0` / `null` for them.
 */
internal fun normalizeStats(all: List<Map<String, Any?>>, previous: StatsSample?, now: Long): Pair<RoomStats, StatsSample> {
    val byId = all.associateBy { it["id"] }
    val transport = all.firstOrNull { it["type"] == "transport" && it["selectedCandidatePairId"] is String }
    val pairs = all.filter { it["type"] == "candidate-pair" }
    val pair = transport?.let { byId[it["selectedCandidatePairId"]] }
        ?: pairs.firstOrNull { it["selected"] == true }
        ?: pairs.firstOrNull { it["nominated"] == true && it["state"] == "succeeded" }

    var bytesSent = 0.0
    var bytesReceived = 0.0
    var packetsSent = 0.0
    var packetsReceived = 0.0
    var lostInbound = 0.0
    var lostOutbound = 0.0
    var remoteRtt: Double? = null
    var fractionLost: Double? = null
    for (s in all) {
        when (s["type"]) {
            "outbound-rtp" -> {
                bytesSent += num(s["bytesSent"]) ?: 0.0
                packetsSent += num(s["packetsSent"]) ?: 0.0
            }
            "inbound-rtp" -> {
                bytesReceived += num(s["bytesReceived"]) ?: 0.0
                packetsReceived += num(s["packetsReceived"]) ?: 0.0
                lostInbound += max(0.0, num(s["packetsLost"]) ?: 0.0)
            }
            "remote-inbound-rtp" -> {
                lostOutbound += max(0.0, num(s["packetsLost"]) ?: 0.0)
                num(s["roundTripTime"])?.let { remoteRtt = max(remoteRtt ?: 0.0, it) }
                num(s["fractionLost"])?.let { fractionLost = max(fractionLost ?: 0.0, it) }
            }
        }
    }
    val sample = StatsSample(now, bytesSent, bytesReceived, packetsSent, packetsReceived, lostInbound, lostOutbound)
    val rttSeconds = pair?.let { num(it["currentRoundTripTime"]) } ?: remoteRtt

    var up = 0L
    var down = 0L
    var lossIn: Double? = null
    var lossOut = fractionLost
    val dt = if (previous != null) now - previous.timestamp else 0
    if (previous != null && dt > 0) {
        up = max(0, ((bytesSent - previous.bytesSent) * 8000 / dt).roundToLong())
        down = max(0, ((bytesReceived - previous.bytesReceived) * 8000 / dt).roundToLong())
        val lost = lostInbound - previous.lostInbound
        val received = packetsReceived - previous.packetsReceived
        if (lost >= 0 && received >= 0 && lost + received > 0) lossIn = lost / (lost + received)
        if (lossOut == null) {
            val lostOut = lostOutbound - previous.lostOutbound
            val sent = packetsSent - previous.packetsSent
            if (lostOut >= 0 && sent > 0) lossOut = min(1.0, lostOut / sent)
        }
    }
    val loss = if (lossIn == null && lossOut == null) null else min(1.0, max(lossIn ?: 0.0, lossOut ?: 0.0))

    val local = pair?.let { p -> all.firstOrNull { it["id"] == p["localCandidateId"] } }
    val type = when {
        local == null -> null
        local["candidateType"] == "relay" -> ConnectionType.RELAY
        (local["protocol"] as? String)?.lowercase() == "tcp" -> ConnectionType.TCP
        else -> ConnectionType.UDP
    }
    val stats = RoomStats(
        rttMs = rttSeconds?.let { Math.round(it * 1000 * 10) / 10.0 },
        packetLoss = loss,
        bitrateUp = up,
        bitrateDown = down,
        connectionType = type,
        timestamp = now,
    )
    return stats to sample
}

/** Coarse quality from a stats summary. `LOST` is decided from the ICE state, not here. */
internal fun qualityOf(stats: RoomStats): ConnectionQuality {
    val rtt = stats.rttMs ?: 0.0
    val loss = stats.packetLoss ?: 0.0
    return when {
        rtt > 400 || loss > 0.05 -> ConnectionQuality.POOR
        rtt > 150 || loss > 0.01 -> ConnectionQuality.GOOD
        else -> ConnectionQuality.EXCELLENT
    }
}
