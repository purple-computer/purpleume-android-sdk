package com.purpleume.rtc.android

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import com.purpleume.rtc.TrackKind
import com.purpleume.rtc.internal.Direction
import com.purpleume.rtc.internal.IceCandidateInit
import com.purpleume.rtc.internal.IceServer
import com.purpleume.rtc.internal.IceState
import com.purpleume.rtc.internal.MediaHandle
import com.purpleume.rtc.internal.PendingCalls
import com.purpleume.rtc.internal.RtcPeer
import com.purpleume.rtc.internal.RtcPeerEvents
import com.purpleume.rtc.internal.RtcTransceiver
import com.purpleume.rtc.internal.SendEncoding
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SimulcastVideoEncoderFactory
import org.webrtc.SoftwareVideoEncoderFactory
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Process-wide WebRTC objects: one EGL context and one PeerConnectionFactory, created on
 * first use and kept until [release] (see `PurpleumeRtc`). Renderers and capturers share the
 * EGL context so frames stay on the GPU.
 */
internal object RtcEngine {
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null

    // Holds the application context only (never an Activity), for the life of the process or until release().
    @SuppressLint("StaticFieldLeak")
    private var adm: JavaAudioDeviceModule? = null
    private var initialized = false

    @Synchronized
    fun egl(): EglBase = egl ?: EglBase.create().also { egl = it }

    @Synchronized
    fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        val app = context.applicationContext
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
            initialized = true
        }
        val eglContext = egl().eglBaseContext
        // Hardware H.264 and VP8 where the device has them, libvpx otherwise. The simulcast
        // factory gives every layer its own encoder instance (hardware encoders cannot encode
        // several resolutions at once).
        val hardwareFirst = DefaultVideoEncoderFactory(eglContext, /* enableIntelVp8Encoder = */ true, /* enableH264HighProfile = */ false)
        val encoder = SimulcastVideoEncoderFactory(hardwareFirst, SoftwareVideoEncoderFactory())
        val decoder = DefaultVideoDecoderFactory(eglContext)
        val audio = JavaAudioDeviceModule.builder(app)
            // Use the platform echo canceller / noise suppressor when the device has one;
            // WebRTC's software processing covers the rest (see MicrophoneOptions).
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .createAudioDeviceModule()
        adm = audio
        return PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    /** Free the factory and the EGL context. Only safe when no room and no initialised renderer is alive. */
    @Synchronized
    fun release() {
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        runCatching { egl?.release() }
        factory = null
        adm = null
        egl = null
    }
}

/** A native track behind the SDK's [MediaHandle]. */
internal open class NativeMedia(
    private val track: MediaStreamTrack,
    override val width: Int = 0,
    override val height: Int = 0,
) : MediaHandle {
    override val kind: TrackKind = if (track.kind() == MediaStreamTrack.AUDIO_TRACK_KIND) TrackKind.AUDIO else TrackKind.VIDEO
    override val native: Any get() = track

    @Volatile
    override var onEnded: (() -> Unit)? = null

    override var enabled: Boolean
        get() = runCatching { track.enabled() }.getOrDefault(false)
        set(value) {
            // The track may already be disposed with its PeerConnection.
            runCatching { track.setEnabled(value) }
        }

    override fun release() = Unit
}

private val KEPT_CODECS = setOf("VP8", "H264", "RTX", "RED", "ULPFEC", "FLEXFEC-03")

/**
 * Offer only what protocol v1 carries (VP8 and H.264 plus their repair formats), VP8 first.
 * It keeps the SDP small (about 2 KB per video section instead of 6 KB) and makes the server's
 * "first supported codec in the offer" choice predictable.
 */
private fun videoCodecs(caps: RtpCapabilities): List<RtpCapabilities.CodecCapability> =
    caps.codecs.filter { it.name.uppercase() in KEPT_CODECS }.sortedBy { if (it.name.equals("VP8", true)) 0 else 1 }

internal class WebRtcTransceiver(private val t: RtpTransceiver, override val encodingCount: Int) : RtcTransceiver {
    override val mid: String? get() = runCatching { t.mid }.getOrNull()

    override var direction: Direction
        get() = when (t.direction) {
            RtpTransceiver.RtpTransceiverDirection.SEND_ONLY -> Direction.SEND_ONLY
            RtpTransceiver.RtpTransceiverDirection.RECV_ONLY -> Direction.RECV_ONLY
            else -> Direction.INACTIVE
        }
        set(value) {
            t.setDirection(
                when (value) {
                    Direction.SEND_ONLY -> RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
                    Direction.RECV_ONLY -> RtpTransceiver.RtpTransceiverDirection.RECV_ONLY
                    Direction.INACTIVE -> RtpTransceiver.RtpTransceiverDirection.INACTIVE
                },
            )
        }

    override fun replaceTrack(track: MediaHandle?) {
        // takeOwnership = false: the capturer (or the application) owns the track.
        t.sender.setTrack(track?.native as? MediaStreamTrack, false)
    }

    override fun setMaxBitrates(encodings: List<SendEncoding>) {
        val sender = t.sender
        val params = sender.parameters
        for ((i, e) in params.encodings.withIndex()) {
            val wanted = encodings.firstOrNull { it.rid != null && it.rid == e.rid } ?: encodings.getOrNull(i) ?: continue
            e.maxBitrateBps = wanted.maxBitrate
            // A single encoding: a screen share scaled down for the room's class, or 1 again when
            // a reused transceiver sends something else. Simulcast layers keep their own.
            if (e.rid == null) e.scaleResolutionDownBy = wanted.scaleDownBy
        }
        sender.parameters = params
    }

    override val receiverTrack: MediaHandle by lazy { NativeMedia(t.receiver.track()!!) }
}

internal class WebRtcPeer(
    private val factory: PeerConnectionFactory,
    iceServers: List<IceServer>,
    private val events: RtcPeerEvents,
) : RtcPeer, PeerConnection.Observer {

    private val config = PeerConnection.RTCConfiguration(toNative(iceServers)).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        // Keep gathering so a new network interface produces candidates for the ICE restart.
        continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
    }
    private val pc: PeerConnection = factory.createPeerConnection(config, this)
        ?: throw IllegalStateException("PeerConnection could not be created")

    @Volatile
    override var iceState: IceState = IceState.NEW
        private set

    @Volatile
    private var closed = false

    /** Offers, descriptions and stats in flight: [close] fails them, as dispose() may never call back. */
    private val calls = PendingCalls { IllegalStateException("the connection was closed") }

    override val hasLocalOffer: Boolean get() = !closed && pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER
    override val hasRemoteDescription: Boolean get() = !closed && pc.remoteDescription != null

    private fun toNative(servers: List<IceServer>): List<PeerConnection.IceServer> = servers.map { s ->
        // Passed through unmodified (protocol section 7).
        val b = PeerConnection.IceServer.builder(s.urls)
        s.username?.let { b.setUsername(it) }
        s.credential?.let { b.setPassword(it) }
        b.createIceServer()
    }

    override fun setIceServers(servers: List<IceServer>) {
        config.iceServers = toNative(servers)
        pc.setConfiguration(config)
    }

    override fun addSendTransceiver(track: MediaHandle, encodings: List<SendEncoding>): RtcTransceiver {
        val native = track.native as MediaStreamTrack
        val simulcast = encodings.size > 1
        val init = if (simulcast) {
            // Layers are fixed at creation: rids q/h/f, lowest first.
            RtpTransceiver.RtpTransceiverInit(
                RtpTransceiver.RtpTransceiverDirection.SEND_ONLY,
                listOf("purpleume"),
                encodings.map { e ->
                    RtpParameters.Encoding(e.rid, true, e.scaleDownBy).apply { maxBitrateBps = e.maxBitrate }
                },
            )
        } else {
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("purpleume"))
        }
        val t = pc.addTransceiver(native, init) ?: throw IllegalStateException("addTransceiver failed")
        val wrapped = WebRtcTransceiver(t, encodings.size)
        if (track.kind == TrackKind.VIDEO) {
            runCatching { t.setCodecPreferences(videoCodecs(factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO))) }
        }
        if (!simulcast) runCatching { wrapped.setMaxBitrates(encodings) }
        return wrapped
    }

    override fun addRecvTransceiver(kind: TrackKind): RtcTransceiver {
        val type = if (kind == TrackKind.AUDIO) MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO else MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
        val t = pc.addTransceiver(type, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
            ?: throw IllegalStateException("addTransceiver failed")
        if (kind == TrackKind.VIDEO) {
            // Both VP8 and H.264 must be offered on every receive section; transport-cc stays untouched.
            runCatching { t.setCodecPreferences(videoCodecs(factory.getRtpReceiverCapabilities(type))) }
        }
        return WebRtcTransceiver(t, 0)
    }

    private suspend fun sdpCall(block: (SdpObserver) -> Unit): SessionDescription? = calls.await { resume, fail ->
        block(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) = resume(sdp)

            override fun onSetSuccess() = resume(null)

            override fun onCreateFailure(error: String?) {
                // The text can quote SDP lines; it only travels as a cause and is redacted when logged.
                fail(IllegalStateException("createOffer failed"))
            }

            override fun onSetFailure(error: String?) = fail(IllegalStateException("setDescription failed"))
        })
    }

    override suspend fun createOffer(iceRestart: Boolean): String {
        if (iceRestart) pc.restartIce()
        val sdp = sdpCall { pc.createOffer(it, MediaConstraints()) }
        return sdp?.description ?: throw IllegalStateException("createOffer returned nothing")
    }

    override suspend fun setLocalOffer(sdp: String) {
        sdpCall { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
    }

    override suspend fun rollback() {
        sdpCall { pc.setLocalDescription(it, SessionDescription(SessionDescription.Type.ROLLBACK, "")) }
    }

    override suspend fun setRemoteAnswer(sdp: String) {
        sdpCall { pc.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    override fun addIceCandidate(candidate: IceCandidateInit) {
        if (closed || candidate.candidate.isEmpty()) return
        runCatching { pc.addIceCandidate(IceCandidate(candidate.sdpMid ?: "", candidate.sdpMLineIndex ?: 0, candidate.candidate)) }
    }

    override suspend fun getStats(): List<Map<String, Any?>> = calls.await { resume, _ ->
        pc.getStats { report ->
            val out = report.statsMap.values.map { s ->
                HashMap<String, Any?>(s.members).apply {
                    put("type", s.type)
                    put("id", s.id)
                }
            }
            resume(out)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        calls.close()
        // dispose() closes the connection and frees its senders, receivers and remote tracks.
        runCatching { pc.dispose() }
    }

    // --- PeerConnection.Observer ---------------------------------------------

    override fun onIceCandidate(candidate: IceCandidate?) {
        candidate ?: return
        events.onIceCandidate(IceCandidateInit(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex))
    }

    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
        val mapped = when (state) {
            PeerConnection.IceConnectionState.CHECKING -> IceState.CHECKING
            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> IceState.CONNECTED
            PeerConnection.IceConnectionState.DISCONNECTED -> IceState.DISCONNECTED
            PeerConnection.IceConnectionState.FAILED -> IceState.FAILED
            PeerConnection.IceConnectionState.CLOSED -> IceState.CLOSED
            else -> IceState.NEW
        }
        iceState = mapped
        events.onIceState(mapped)
    }

    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
    override fun onAddStream(stream: MediaStream?) = Unit
    override fun onRemoveStream(stream: MediaStream?) = Unit
    override fun onDataChannel(channel: DataChannel?) = Unit
    override fun onRenegotiationNeeded() = Unit

    // Remote media is taken from the transceiver bound to a mid, never from this callback.
    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
}
