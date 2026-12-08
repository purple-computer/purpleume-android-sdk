package com.purpleume.rtc

import com.purpleume.rtc.internal.Cover
import com.purpleume.rtc.internal.Direction
import com.purpleume.rtc.internal.IceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Web SDK's scenarios (sdk/js/test/room.test.ts), ported: a scripted in-memory server,
 * fake PeerConnections and a virtual clock. Nothing here touches native WebRTC or a device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomTest {

    private val ben = "pa_ben"

    private fun Harness.withBen(vararg tracks: JSONObject) {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", *tracks))
    }

    private fun msg(type: String) = JSONObject().put("type", type)

    // --- connect and join ----------------------------------------------------

    @Test
    fun `derives the URL from the token region and sends the token only in join`() = roomTest {
        val token = makeToken(region = "sjc")
        val room = connect(token)
        assertEquals("wss://sjc.rtc.purpleume.com/rtc?v=1", ws.url)
        assertFalse(ws.url.contains(token))
        val join = ws.sent[0]
        assertEquals("join", join.getString("type"))
        assertEquals(token, join.getString("token"))
        assertEquals(1, join.getInt("id"))
        assertFalse(join.has("resume"))
        assertEquals("android", join.getJSONObject("client").getString("sdk"))
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals("standup", room.name)
        assertEquals("rm_1", room.sid)
        assertEquals("sjc", room.region)
        assertEquals("pa_local_1", room.localParticipant.sid)
        assertEquals("user-42", room.localParticipant.identity)
        assertTrue(room.localParticipant.isLocal)
        // No `joined.data`: the server offers no messages, so none can be sent.
        assertEquals(ParticipantPermissions(true, true, TrackSource.entries.toList(), canSendMessages = false), room.localParticipant.permissions)
    }

    @Test
    fun `creates one PeerConnection with the unmodified iceServers`() = roomTest {
        connect()
        assertEquals(1, peers.peers.size)
        assertEquals(listOf("stun:turn.sjc.purpleume.com:3478"), pc.iceServers[0].urls)
        assertEquals("1794787200:pa", pc.iceServers[1].username)
        assertEquals(TURN_CREDENTIAL, pc.iceServers[1].credential)
        // Nothing is offered until something is published or subscribed.
        assertTrue(ws.offers.isEmpty())
    }

    @Test
    fun `populates remoteParticipants before connect returns`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        val p = room.remoteParticipants.getValue("user-7")
        assertEquals(ben, p.sid)
        assertEquals("USER-7", p.name)
        assertFalse(p.isLocal)
        assertEquals(TrackSource.CAMERA, p.publications.getValue("tr_cam").source)
        assertSame(p.publications["tr_cam"], p.getPublication(TrackSource.CAMERA))
    }

    @Test
    fun `uses the rtcUrl override but still requires a region in the token`() = roomTest {
        connect(options = ConnectOptions(rtcUrl = "http://10.0.2.2:7880"))
        assertEquals("ws://10.0.2.2:7880/rtc?v=1", ws.url)
        assertEquals(PurpleumeErrorCode.INVALID_TOKEN, failure { connect(makeToken(region = null), ConnectOptions(rtcUrl = "ws://x")) }.code)
    }

    @Test
    fun `rejects malformed tokens with invalid_token without opening a socket`() = roomTest {
        assertEquals(PurpleumeErrorCode.INVALID_TOKEN, failure { connect("not-a-token") }.code)
        assertTrue(net.sockets.isEmpty())
    }

    @Test
    fun `maps a fatal join error to the public code and does not retry`() = roomTest {
        net.joinError = JSONObject().put("code", "token_expired").put("message", "token is past exp") to 4401
        val e = failure { connect() }
        assertEquals(PurpleumeErrorCode.UNAUTHORIZED, e.code)
        assertFalse(e.retryable)
        assertEquals(1, net.sockets.size)
        assertEquals(1, finalized)

        net.joinError = JSONObject().put("code", "banned").put("message", "banned") to 4403
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { connect() }.code)
        net.joinError = JSONObject().put("code", "account_suspended").put("message", "x") to 4403
        assertEquals(PurpleumeErrorCode.ACCOUNT_SUSPENDED, failure { connect() }.code)
        net.joinError = JSONObject().put("code", "region_at_capacity").put("message", "x") to 4503
        assertTrue(failure { connect() }.retryable)
        net.joinError = null
        net.joinClose = 4403
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { connect() }.code)
        assertEquals(5, net.sockets.size)
    }

    @Test
    fun `reports rate limiting at join with retryAfterMs`() = roomTest {
        net.joinError = JSONObject().put("code", "rate_limited").put("message", "slow").put("retryAfter", 12) to 4429
        val e = failure { connect() }
        assertEquals(PurpleumeErrorCode.RATE_LIMITED, e.code)
        assertEquals(12_000L, e.retryAfterMs)
    }

    @Test
    fun `fails with connection_failed when the server cannot be reached`() = roomTest {
        net.unreachable = true
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { connect() }.code)
        net.unreachable = false
        net.joinClose = 1006
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { connect() }.code)
    }

    @Test
    fun `fails with timeout when the socket never opens or joined never arrives`() = roomTest {
        net.autoOpen = false
        assertEquals(PurpleumeErrorCode.TIMEOUT, failure { connect() }.code)
        assertEquals(10_000L, scope.testScheduler.currentTime)
        assertNotNull(ws.closedByClient)
        net.autoOpen = true
        net.silent = true
        assertEquals(PurpleumeErrorCode.TIMEOUT, failure { connect() }.code)
        assertEquals(20_000L, scope.testScheduler.currentTime)
        assertEquals(RoomState.DISCONNECTED.value, "disconnected")
    }

    @Test
    fun `cancelling the caller aborts the connect and closes the socket`() = roomTest {
        net.silent = true
        net.autoOpen = false
        var thrown: Throwable? = null
        val job = scope.launch {
            try {
                connect()
            } catch (e: Throwable) {
                thrown = e
                throw e
            }
        }
        settle()
        assertEquals(1, net.sockets.size)
        job.cancel()
        settle()
        assertTrue(thrown is CancellationException)
        assertNotNull(ws.closedByClient)
        assertEquals(1, finalized)
    }

    @Test
    fun `cancelling the caller after join was sent leaves the session`() = roomTest {
        // Otherwise the server holds it for the resume window and the others see a ghost.
        net.silent = true
        val job = scope.launch { connect() }
        settle()
        assertEquals(listOf("join"), ws.sent.map { it.getString("type") })
        job.cancel()
        settle()
        assertEquals(listOf("join", "leave"), ws.sent.map { it.getString("type") })
        assertNotNull(ws.closedByClient)
        assertEquals(1, finalized)
    }

    @Test
    fun `cancelling the caller just as the room is joined leaves the session`() = roomTest {
        // The room is set up, but the cancelled caller never gets it to disconnect it.
        var returned = false
        lateinit var job: Job
        peers.onCreate = { job.cancel() }
        job = scope.launch {
            connect()
            returned = true
        }
        settle()
        assertFalse(returned)
        assertEquals(1, ws.sentOf("leave").size)
        assertNotNull(ws.closedByClient)
        assertEquals(1, finalized)
    }

    // --- publishing ----------------------------------------------------------

    @Test
    fun `publishes camera and microphone with a complete declarative offer`() = roomTest {
        val room = connect()
        val lp = room.localParticipant
        val mic = lp.publishMicrophone()
        val cam = lp.publishCamera()

        assertEquals(2, ws.offers.size)
        val offer = ws.offers[1]
        assertTrue(offer.getString("sdp").startsWith("v=0"))
        val pubs = offer.getJSONArray("publications").objects()
        assertEquals(listOf("0" to "microphone", "1" to "camera"), pubs.map { it.getString("mid") to it.getString("source") })
        assertEquals(0, offer.getJSONArray("subscriptions").length())
        assertTrue("offer ids increase", ws.offers[1].getInt("id") > ws.offers[0].getInt("id"))

        assertEquals("tr_s1_m0", mic.sid)
        assertEquals(TrackKind.AUDIO, mic.kind)
        assertEquals("tr_s1_m1", cam.sid)
        assertEquals(TrackSource.CAMERA, cam.source)
        assertSame(cam, lp.publications["tr_s1_m1"])
        assertSame(mic, lp.getPublication(TrackSource.MICROPHONE))
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(TrackModerationState.OFF, mic.moderation)
        assertEquals(Direction.SEND_ONLY, pc.mid("1").direction)
        assertSame(capture.captured[1], pc.mid("1").track)
        val published = eventsOf<RoomEvent.TrackPublished>()
        assertEquals(listOf(mic, cam), published.map { it.publication })
        assertSame(lp, published[0].participant)
    }

    @Test
    fun `camera is sent as three simulcast layers whose bitrates fit the server limit`() = roomTest {
        net.maxCameraBitrate = 1_200_000
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val expected = listOf(TrackLayer("q", 320, 180), TrackLayer("h", 640, 360), TrackLayer("f", 1280, 720))
        assertEquals(expected, cam.layers)
        val enc = pc.mid("0").encodings
        assertEquals(listOf("q", "h", "f"), enc.map { it.rid })
        assertEquals(listOf(4.0, 2.0, 1.0), enc.map { it.scaleDownBy })
        // 1 : 3 : 11 of the budget, adding up to exactly the server limit.
        assertEquals(listOf(80_000, 240_000, 880_000), enc.map { it.maxBitrate })
        val layers = ws.offers[0].getJSONArray("publications").getJSONObject(0).getJSONArray("layers").objects()
        assertEquals(listOf("q", "h", "f"), layers.map { it.getString("rid") })
        assertEquals(listOf(320 to 180, 640 to 360, 1280 to 720), layers.map { it.getInt("width") to it.getInt("height") })
        // Capture defaults of the contract.
        assertEquals(CameraOptions(), capture.cameraOptions)
        assertEquals(1280 to 720, capture.cameraOptions!!.width to capture.cameraOptions!!.height)
        assertEquals(30, capture.cameraOptions!!.frameRate)
    }

    @Test
    fun `simulcast can be switched off and is never used for a screen share`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera(CameraOptions(simulcast = false, maxBitrate = 900_000))
        assertNull(cam.layers)
        assertEquals(1, pc.mid("0").encodings.size)
        assertNull(pc.mid("0").encodings[0].rid)
        assertEquals(900_000, pc.mid("0").encodings[0].maxBitrate)
        assertFalse(ws.offers[0].getJSONArray("publications").getJSONObject(0).has("layers"))

        val screen = room.localParticipant.publishScreen0()
        assertNull(screen.layers)
        assertEquals(1, pc.mid("1").encodings.size)
        val pub = ws.offers[1].getJSONArray("publications").getJSONObject(1)
        assertEquals("screen", pub.getString("source"))
        assertFalse(pub.has("layers"))
    }

    @Test
    fun `a mid-sized capture is sent as two layers, h and f, and a small one as a single encoding`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera(CameraOptions(width = 640, height = 360))
        val enc = pc.mid("0").encodings
        assertEquals(listOf("h", "f"), enc.map { it.rid })
        assertEquals(listOf(2.0, 1.0), enc.map { it.scaleDownBy })
        // 800 kbit/s for 640x360, split 1 : 3.
        assertEquals(listOf(200_000, 600_000), enc.map { it.maxBitrate })
        assertEquals(listOf(TrackLayer("h", 320, 180), TrackLayer("f", 640, 360)), cam.layers)
        val layers = ws.offers[0].getJSONArray("publications").getJSONObject(0).getJSONArray("layers").objects()
        assertEquals(listOf("h" to 320, "f" to 640), layers.map { it.getString("rid") to it.getInt("width") })

        room.localParticipant.unpublish(cam)
        val small = room.localParticipant.publishCamera(CameraOptions(width = 426, height = 240))
        assertNull(small.layers)
        val single = pc.transceivers.last().encodings
        assertEquals(listOf<String?>(null), single.map { it.rid })
        assertEquals(400_000, single[0].maxBitrate)
        assertFalse("a single encoding announces no layers", ws.offers.last().getJSONArray("publications").getJSONObject(0).has("layers"))
        // Three different sets of encodings never share a transceiver.
        room.localParticipant.unpublish(small)
        room.localParticipant.publishCamera()
        assertEquals(3, pc.transceivers.size)
    }

    @Test
    fun `a simulcast track of unknown size announces its rids without sizes`() = roomTest {
        val room = connect()
        val mine = FakeMedia(TrackKind.VIDEO)
        val pub = room.localParticipant.hostOf().publishTrack(mine, TrackKind.VIDEO, PublishTrackOptions(TrackSource.CAMERA, simulcast = true))
        assertEquals(listOf(TrackLayer("q"), TrackLayer("h"), TrackLayer("f")), pub.layers)
        val layers = ws.offers[0].getJSONArray("publications").getJSONObject(0).getJSONArray("layers").objects()
        assertEquals(listOf("q", "h", "f"), layers.map { it.getString("rid") })
        assertTrue(layers.none { it.has("width") || it.has("height") })
        assertEquals(1_500_000, pc.mid("0").encodings.sumOf { it.maxBitrate!! })

        // Not simulcast unless asked, as in the Web SDK.
        room.localParticipant.unpublish(pub)
        val plain = room.localParticipant.hostOf().publishTrack(mine, TrackKind.VIDEO, PublishTrackOptions(TrackSource.CAMERA))
        assertNull(plain.layers)
        assertFalse(ws.offers.last().getJSONArray("publications").getJSONObject(0).has("layers"))
    }

    /** `publishScreen` without the Android Intent (the consent result is opaque to the room logic). */
    private suspend fun LocalParticipant.publishScreen0(): LocalTrackPublication = hostOf().publishScreen(Any(), ScreenOptions())

    private fun LocalParticipant.hostOf(): PublishHost {
        val f = LocalParticipant::class.java.getDeclaredField("host")
        f.isAccessible = true
        return f.get(this) as PublishHost
    }

    @Test
    fun `sends one offer for changes made in the same turn`() = roomTest {
        val room = connect()
        val a = scope.async { room.localParticipant.publishMicrophone() }
        val b = scope.async { room.localParticipant.publishCamera() }
        a.await()
        b.await()
        assertEquals(1, ws.offers.size)
        assertEquals(2, ws.offers[0].getJSONArray("publications").length())
    }

    @Test
    fun `surfaces rejected publications as errors and releases the captured track`() = roomTest {
        val room = connect()
        net.reject["0"] = "limit_exceeded"
        val e = failure { room.localParticipant.publishCamera() }
        assertEquals(PurpleumeErrorCode.LIMIT_EXCEEDED, e.code)
        assertTrue(capture.captured[0].released)
        assertTrue(room.localParticipant.publications.isEmpty())
        assertEquals("publish_tracks", eventsOf<RoomEvent.LimitExceeded>().single().limit)
        assertEquals(Direction.INACTIVE, pc.mid("0").direction)
        assertTrue(eventsOf<RoomEvent.TrackPublished>().isEmpty())

        net.reject["1"] = "forbidden"
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.localParticipant.publishMicrophone() }.code)
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `checks grants, state and duplicates before capturing`() = roomTest {
        net.grants = JSONObject().put("publish", true).put("subscribe", true).put("sources", JSONArray(listOf("microphone")))
        val room = connect()
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.localParticipant.publishCamera() }.code)
        assertTrue(capture.captured.isEmpty())
        room.localParticipant.publishMicrophone()
        assertEquals(PurpleumeErrorCode.INVALID_REQUEST, failure { room.localParticipant.publishMicrophone() }.code)
        assertEquals(1, capture.captured.size)
        // A video track cannot be published as a microphone.
        val video = FakeMedia(TrackKind.VIDEO)
        val host = room.localParticipant.hostOf()
        assertEquals(PurpleumeErrorCode.INVALID_REQUEST, failure { host.publishTrack(video, TrackKind.VIDEO, PublishTrackOptions(TrackSource.MICROPHONE)) }.code)
        room.disconnect()
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.localParticipant.publishMicrophone() }.code)
    }

    @Test
    fun `capture failures keep their device error code`() = roomTest {
        val room = connect()
        for (code in listOf(PurpleumeErrorCode.DEVICE_PERMISSION_DENIED, PurpleumeErrorCode.DEVICE_NOT_FOUND, PurpleumeErrorCode.DEVICE_IN_USE)) {
            capture.failure = err(code, "capture failed")
            assertEquals(code, failure { room.localParticipant.publishCamera() }.code)
        }
        assertTrue(ws.offers.isEmpty())
    }

    @Test
    fun `publishTrack leaves ownership with the application`() = roomTest {
        val room = connect()
        val mine = FakeMedia(TrackKind.VIDEO, 640, 480)
        val pub = room.localParticipant.hostOf().publishTrack(mine, TrackKind.VIDEO, PublishTrackOptions(TrackSource.CAMERA, simulcast = false))
        room.localParticipant.unpublish(pub)
        assertFalse(mine.released)
    }

    @Test
    fun `unpublishes with an inactive transceiver, an offer without it, and the owned track released`() = roomTest {
        val room = connect()
        val lp = room.localParticipant
        lp.publishMicrophone()
        val cam = lp.publishCamera()
        val view = Any()
        cam.track.attachView(view)
        lp.unpublish(TrackSource.CAMERA)

        val t = pc.mid("1")
        assertEquals(Direction.INACTIVE, t.direction)
        assertNull(t.track)
        assertEquals(listOf("0"), ws.offers.last().mids("publications"))
        assertTrue(capture.captured[1].released)
        assertFalse(capture.captured[0].released)
        assertNull(lp.getPublication(TrackSource.CAMERA))
        assertSame(cam, eventsOf<RoomEvent.TrackUnpublished>().single().publication)
        assertTrue(binder.bound.isEmpty())
        // No-op when nothing matches.
        val offers = ws.offers.size
        lp.unpublish(TrackSource.SCREEN)
        assertEquals(offers, ws.offers.size)

        // The freed mid is reused for sending, with a new track sid from the server's point of view.
        val again = lp.publishCamera()
        assertEquals(2, pc.transceivers.size)
        assertEquals(Direction.SEND_ONLY, t.direction)
        assertSame(capture.captured[2], t.track)
        assertEquals("tr_s1_m1", again.sid)
        assertNotSame(cam, again)
    }

    @Test
    fun `switching simulcast off uses a new transceiver`() = roomTest {
        val room = connect()
        room.localParticipant.publishCamera()
        room.localParticipant.unpublish(TrackSource.CAMERA)
        room.localParticipant.publishCamera(CameraOptions(simulcast = false))
        assertEquals(2, pc.transceivers.size)
        assertEquals(Direction.INACTIVE, pc.mid("0").direction)
        assertEquals(listOf("1"), ws.offers.last().mids("publications"))
    }

    @Test
    fun `unpublishes the screen when the user stops sharing from the system UI`() = roomTest {
        val room = connect()
        val screen = room.localParticipant.publishScreen0()
        capture.captured[0].onEnded!!.invoke()
        settle()
        assertTrue(capture.captured[0].released)
        assertTrue(room.localParticipant.publications.isEmpty())
        assertSame(screen, eventsOf<RoomEvent.TrackUnpublished>().single().publication)
        assertTrue(ws.offers.last().getJSONArray("publications").length() == 0)
    }

    @Test
    fun `switches the published camera`() = roomTest {
        val room = connect()
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.localParticipant.switchCamera() }.code)
        room.localParticipant.publishCamera()
        assertEquals(CameraFacing.BACK, room.localParticipant.switchCamera())
        assertEquals(CameraFacing.FRONT, room.localParticipant.switchCamera())
    }

    // --- subscribing ---------------------------------------------------------

    @Test
    fun `auto-subscribes to tracks present at join and published later, mapping media by mid`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        val offer = ws.offers.single()
        val sub = offer.getJSONArray("subscriptions").getJSONObject(0)
        assertEquals("0", sub.getString("mid"))
        assertEquals("tr_cam", sub.getString("trackSid"))
        assertEquals("auto", sub.getString("quality"))
        assertEquals(Direction.RECV_ONLY, pc.mid("0").direction)

        val p = room.remoteParticipants.getValue("user-7")
        val pub = p.getPublication(TrackSource.CAMERA)!!
        assertTrue(pub.subscribed)
        val subscribed = eventsOf<RoomEvent.TrackSubscribed>().single()
        assertSame(pub.track, subscribed.track)
        assertSame("the receiver of the transceiver bound to that mid", pc.mid("0").receiverTrack, pub.track!!.handle)

        ws.push(msg("trackPublished").put("participantSid", ben).put("track", wireTrack("tr_mic", kind = "audio", source = "microphone", moderation = "off")))
        settle()
        assertEquals(2, ws.offers.size)
        val subs = ws.offers[1].getJSONArray("subscriptions").objects()
        assertEquals(listOf("tr_cam", "tr_mic"), subs.map { it.getString("trackSid") })
        assertFalse("audio has no quality", subs[1].has("quality"))
        assertEquals(TrackKind.AUDIO, pc.mid("1").kind)
        assertEquals(2, eventsOf<RoomEvent.TrackSubscribed>().size)
        // Already subscribed: returns the same track at once, without another offer.
        assertSame(pub.track, pub.subscribe())
        assertEquals(2, ws.offers.size)
    }

    @Test
    fun `does not subscribe with autoSubscribe off until subscribe is called`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        settle()
        assertTrue(ws.offers.isEmpty())
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        assertFalse(pub.subscribed)
        assertNull(pub.track)
        val track = pub.subscribe()
        assertEquals("tr_cam", track.sid)
        assertEquals(TrackKind.VIDEO, track.kind)
        assertTrue(pub.subscribed)
        assertEquals(1, ws.offers.size)
    }

    @Test
    fun `unsubscribes with an inactive transceiver and reuses the mid only for receiving`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_screen", source = "screen"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        val track = cam.track!!
        val view = Any()
        track.attachView(view)
        cam.unsubscribe()

        val t = pc.mid("0")
        // Never stop(): the direction goes inactive and the subscription is left out of the offer.
        assertEquals(Direction.INACTIVE, t.direction)
        assertEquals(listOf("1"), ws.offers.last().mids("subscriptions"))
        assertFalse(cam.subscribed)
        assertNull(cam.track)
        assertSame(track, eventsOf<RoomEvent.TrackUnsubscribed>().single().track)
        assertTrue(binder.bound.isEmpty())
        cam.unsubscribe() // no-op

        // Publishing video must not take the mid that received.
        room.localParticipant.publishCamera()
        assertEquals(3, pc.transceivers.size)
        assertEquals(Direction.INACTIVE, t.direction)
        assertEquals(listOf("2"), ws.offers.last().mids("publications"))

        // Subscribing again takes it back.
        cam.subscribe()
        assertEquals(3, pc.transceivers.size)
        assertEquals(Direction.RECV_ONLY, t.direction)
        assertEquals(setOf("0", "1"), ws.offers.last().mids("subscriptions").toSet())
    }

    @Test
    fun `a mid is not reused before the server has seen it inactive`() = roomTest {
        withBen(wireTrack("tr_a"), wireTrack("tr_b"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        val p = room.remoteParticipants.getValue("user-7")
        p.publications.getValue("tr_a").subscribe()
        net.holdOffers = true
        val un = scope.async { p.publications.getValue("tr_a").unsubscribe() }
        val sub = scope.async { p.publications.getValue("tr_b").subscribe() }
        settle()
        net.holdOffers = false
        while (net.heldOffers.isNotEmpty()) {
            net.answer()
            settle()
        }
        un.await()
        sub.await()
        // tr_b got a transceiver of its own: mid 0 was still bound to tr_a on the server.
        assertEquals(2, pc.transceivers.size)
        assertEquals(listOf("1"), ws.offers.last().mids("subscriptions"))
    }

    @Test
    fun `frees the subscription when the track is unpublished or the participant leaves`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_mic", kind = "audio", source = "microphone"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        ws.push(msg("trackUnpublished").put("participantSid", ben).put("trackSid", "tr_cam"))
        settle()
        assertEquals(Direction.INACTIVE, pc.mid("0").direction)
        assertEquals(listOf("1"), ws.offers.last().mids("subscriptions"))
        assertFalse("tr_cam" in p.publications)
        assertEquals(1, eventsOf<RoomEvent.TrackUnsubscribed>().size)
        assertSame(cam, eventsOf<RoomEvent.TrackUnpublished>().single().publication)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { cam.subscribe() }.code)

        ws.push(msg("participantLeft").put("participantSid", ben).put("reason", "some_new_reason"))
        settle()
        assertTrue(room.remoteParticipants.isEmpty())
        assertEquals(0, ws.offers.last().getJSONArray("subscriptions").length())
        assertEquals(2, eventsOf<RoomEvent.TrackUnpublished>().size)
        assertSame(p, eventsOf<RoomEvent.ParticipantLeft>().single().participant)
        // Tracks are unpublished before the participant is reported gone.
        assertTrue(events.indexOfLast { it is RoomEvent.TrackUnpublished } < events.indexOfLast { it is RoomEvent.ParticipantLeft })

        ws.push(msg("participantJoined").put("participant", wireParticipant("pa_cy", "user-9")))
        settle()
        assertEquals("pa_cy", eventsOf<RoomEvent.ParticipantJoined>().single().participant.sid)
    }

    @Test
    fun `surfaces rejected subscriptions as errors`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        net.reject["0"] = "not_found"
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { pub.subscribe() }.code)
        assertFalse(pub.subscribed)
        assertEquals(Direction.INACTIVE, pc.mid("0").direction)
        net.reject["0"] = "limit_exceeded"
        net.reject["1"] = "limit_exceeded"
        assertEquals(PurpleumeErrorCode.LIMIT_EXCEEDED, failure { pub.subscribe() }.code)
        assertEquals("subscribe_tracks", eventsOf<RoomEvent.LimitExceeded>().single().limit)
    }

    @Test
    fun `refuses to subscribe without the grant`() = roomTest {
        net.grants = JSONObject().put("publish", true).put("subscribe", false)
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        assertTrue(ws.offers.isEmpty())
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { pub.subscribe() }.code)
        assertFalse(room.localParticipant.permissions.canSubscribe)
    }

    // --- simulcast: quality, priority, pause ---------------------------------

    @Test
    fun `exposes track layers and changes quality without renegotiating`() = roomTest {
        val layers = JSONArray()
            .put(JSONObject().put("rid", "q").put("width", 320).put("height", 180))
            .put(JSONObject().put("rid", "x").put("width", 1)) // an unknown rid is ignored
            .put(JSONObject().put("rid", "h").put("width", 640).put("height", 360))
            .put(JSONObject().put("rid", "f"))
        withBen(wireTrack("tr_cam").put("layers", layers), wireTrack("tr_mic", kind = "audio", source = "microphone"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        assertEquals(listOf(TrackLayer("q", 320, 180), TrackLayer("h", 640, 360), TrackLayer("f", null, null)), cam.layers)
        assertNull(p.publications.getValue("tr_mic").layers)
        assertEquals(VideoQuality.AUTO, cam.quality)

        cam.setQuality(VideoQuality.LOW)
        assertEquals(1, ws.offers.size)
        val q = ws.sentOf("subscriptionQuality").single()
        assertEquals("0", q.getString("mid"))
        assertEquals("low", q.getString("quality"))
        cam.setQuality(VideoQuality.LOW)
        assertEquals(1, ws.sentOf("subscriptionQuality").size)

        // The server forgets it at the next offer unless the offer repeats it.
        room.localParticipant.publishMicrophone()
        assertEquals("low", ws.offers.last().getJSONArray("subscriptions").getJSONObject(0).getString("quality"))

        // A not_found for a quality change (the subscription just ended) is not an event.
        ws.push(msg("error").put("replyTo", q.getInt("id")).put("code", "not_found").put("message", "no subscription").put("fatal", false))
        settle()
        assertTrue(logs.none { it.startsWith("WARN") && it.contains("server error") })
    }

    @Test
    fun `a quality chosen before subscribing travels in the offer`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        cam.setQuality(VideoQuality.MEDIUM)
        assertTrue(ws.sentOf("subscriptionQuality").isEmpty())
        cam.subscribe()
        assertEquals("medium", ws.offers.single().getJSONArray("subscriptions").getJSONObject(0).getString("quality"))
    }

    @Test
    fun `does not send subscriptionQuality before the subscription has been answered`() = roomTest {
        withBen(wireTrack("tr_cam"))
        net.holdOffers = true
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        assertEquals("auto", ws.offers.single().getJSONArray("subscriptions").getJSONObject(0).getString("quality"))

        // The offer is on its way: the mid must not be addressed yet.
        cam.setQuality(VideoQuality.LOW)
        settle()
        assertTrue(ws.sentOf("subscriptionQuality").isEmpty())
        assertEquals(1, ws.offers.size)

        // Answered: the value that could not travel in the offer is sent now.
        net.answer()
        settle()
        val q = ws.sentOf("subscriptionQuality").single()
        assertEquals("0" to "low", q.getString("mid") to q.getString("quality"))
        assertEquals(1, ws.offers.size)
        // And every later offer repeats it.
        net.holdOffers = false
        room.localParticipant.publishMicrophone()
        assertEquals("low", ws.offers.last().getJSONArray("subscriptions").getJSONObject(0).getString("quality"))
        assertEquals(1, ws.sentOf("subscriptionQuality").size)
    }

    @Test
    fun `never sends subscriptionQuality for a subscription the answer rejected`() = roomTest {
        withBen(wireTrack("tr_cam"))
        net.holdOffers = true
        net.reject["0"] = "not_found"
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        cam.setQuality(VideoQuality.LOW)
        net.answer()
        settle()
        assertFalse(cam.subscribed)
        assertTrue(ws.sentOf("subscriptionQuality").isEmpty())
    }

    @Test
    fun `orders subscriptions by priority, which is the server's bandwidth priority`() = roomTest {
        withBen(wireTrack("tr_a"), wireTrack("tr_b", source = "screen"))
        net.participants.put(wireParticipant("pa_cy", "user-9", wireTrack("tr_c")))
        val room = connect()
        settle()
        fun order() = ws.offers.last().getJSONArray("subscriptions").objects().map { it.getString("trackSid") }
        assertEquals(listOf("tr_a", "tr_b", "tr_c"), order())
        val c = room.remoteParticipants.getValue("user-9").publications.getValue("tr_c")
        c.setPriority(10)
        settle()
        assertEquals(listOf("tr_c", "tr_a", "tr_b"), order())
        assertEquals(10, c.priority)
        val offers = ws.offers.size
        c.setPriority(20) // same order: nothing to tell the server
        settle()
        assertEquals(offers, ws.offers.size)
    }

    @Test
    fun `reports paused and resumed subscriptions and forgets a pause with the subscription`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        ws.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_cam").put("reason", "something_new"))
        settle()
        assertTrue(cam.paused)
        val paused = eventsOf<RoomEvent.TrackPaused>().single()
        assertSame(cam, paused.publication)
        assertEquals("bandwidth", paused.reason)
        assertEquals("no renegotiation", 1, ws.offers.size)
        ws.push(msg("subscriptionResumed").put("mid", "0").put("trackSid", "tr_cam"))
        settle()
        assertFalse(cam.paused)
        assertEquals("bandwidth", eventsOf<RoomEvent.TrackResumed>().single().reason)

        // A stale notification for a mid that now carries another track is ignored.
        ws.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_other").put("reason", "bandwidth"))
        ws.push(msg("subscriptionPaused").put("mid", "9").put("trackSid", "tr_cam").put("reason", "bandwidth"))
        settle()
        assertFalse(cam.paused)

        ws.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_cam").put("reason", "bandwidth"))
        settle()
        assertTrue(cam.paused)
        cam.unsubscribe()
        assertFalse(cam.paused)
    }

    // --- negotiation queue ---------------------------------------------------

    @Test
    fun `keeps one offer outstanding and coalesces later changes into the next one`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val mic = scope.async { room.localParticipant.publishMicrophone() }
        settle()
        assertEquals(1, ws.offers.size)
        val cam = scope.async { room.localParticipant.publishCamera() }
        val screen = scope.async { room.localParticipant.publishScreen0() }
        settle()
        assertEquals("nothing is sent while an offer is outstanding", 1, ws.offers.size)
        net.answer()
        settle()
        assertEquals(2, ws.offers.size)
        assertEquals(listOf("0", "1", "2"), ws.offers[1].mids("publications"))
        net.answer()
        settle()
        assertEquals("tr_s1_m0", mic.await().sid)
        assertEquals("tr_s1_m1", cam.await().sid)
        assertEquals("tr_s1_m2", screen.await().sid)
        assertEquals(2, ws.offers.size)
    }

    @Test
    fun `rolls back and fails the new publication on negotiation_failed`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        net.offerError = JSONObject().put("code", "negotiation_failed").put("message", "no common codec")
        val e = failure { room.localParticipant.publishCamera() }
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, e.code)
        assertEquals(1, pc.rollbacks)
        assertTrue(capture.captured[1].released)
        // What was already established is left alone.
        assertSame(mic, room.localParticipant.getPublication(TrackSource.MICROPHONE))
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `fails the publication when WebRTC cannot create an offer`() = roomTest {
        val room = connect()
        pc.failCreateOffer = true
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { room.localParticipant.publishCamera() }.code)
        assertTrue(capture.captured[0].released)
        pc.failCreateOffer = false
        room.localParticipant.publishMicrophone()
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `applies new iceServers from negotiate before offering, with an ICE restart when asked`() = roomTest {
        val room = connect()
        room.localParticipant.publishMicrophone()
        val servers = JSONArray().put(JSONObject().put("urls", JSONArray(listOf("turn:new.example:3478"))).put("username", "u2").put("credential", "c2"))
        ws.push(msg("negotiate").put("iceRestart", true).put("iceServers", servers).put("reason", "credentials_refresh"))
        // Several negotiate requests collapse into one offer.
        ws.push(msg("negotiate").put("iceRestart", false))
        settle()
        assertEquals(listOf("turn:new.example:3478"), pc.appliedIceServers!!.single().urls)
        assertEquals("c2", pc.appliedIceServers!!.single().credential)
        assertEquals(listOf(false, true), pc.offers)
        assertEquals(2, ws.offers.size)
        assertEquals("the offer repeats the complete state", listOf("0"), ws.offers[1].mids("publications"))

        ws.push(msg("negotiate").put("iceRestart", false))
        settle()
        assertEquals(listOf(false, true, false), pc.offers)
    }

    @Test
    fun `trickles local candidates and queues remote ones until the answer is applied`() = roomTest {
        val room = connect()
        pc.events.onIceCandidate(com.purpleume.rtc.internal.IceCandidateInit("candidate:1 1 udp 1 192.0.2.1 5 typ host", "0", 0))
        settle()
        val sent = ws.sentOf("candidate").single().getJSONObject("candidate")
        assertEquals("0", sent.getString("sdpMid"))
        assertEquals(0, sent.getInt("sdpMLineIndex"))

        net.holdOffers = true
        val mic = scope.async { room.localParticipant.publishMicrophone() }
        settle()
        ws.push(msg("candidate").put("candidate", JSONObject().put("candidate", "candidate:2 1 udp 1 198.51.100.10 40012 typ host").put("sdpMid", "0")))
        settle()
        assertTrue("no remote description yet", pc.added.isEmpty())
        net.answer()
        settle()
        mic.await()
        assertEquals("0", pc.added.single().sdpMid)
        ws.push(msg("candidate").put("candidate", JSONObject().put("candidate", "candidate:3").put("sdpMLineIndex", 0)))
        settle()
        assertEquals(2, pc.added.size)
    }

    @Test
    fun `restarts ICE by itself when ICE fails, and after a grace period when it stays disconnected`() = roomTest {
        val room = connect()
        room.localParticipant.publishMicrophone()
        pc.ice(IceState.FAILED)
        settle()
        assertEquals(listOf(false, true), pc.offers)
        assertEquals(ConnectionQuality.LOST, room.localParticipant.connectionQuality)

        pc.ice(IceState.DISCONNECTED)
        advance(2_000)
        pc.ice(IceState.CONNECTED) // recovered by itself
        advance(5_000)
        assertEquals(2, pc.offers.size)
        pc.ice(IceState.DISCONNECTED)
        advance(3_000)
        assertEquals(listOf(false, true, true), pc.offers)
    }

    // --- mute ----------------------------------------------------------------

    @Test
    fun `mutes locally and tells the server`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        room.localParticipant.setMuted(TrackSource.MICROPHONE, true)
        assertTrue(mic.muted)
        assertFalse(capture.captured[0].enabled)
        val mute = ws.sentOf("mute").single()
        assertEquals(mic.sid, mute.getString("trackSid"))
        assertTrue(mute.getBoolean("muted"))
        assertEquals(1, ws.offers.size)
        assertTrue(eventsOf<RoomEvent.TrackMuted>().single().muted)
        room.localParticipant.setMuted(mic, true) // already muted
        assertEquals(1, ws.sentOf("mute").size)
        room.localParticipant.setMuted(mic, false)
        assertTrue(capture.captured[0].enabled)
        assertFalse(ws.sentOf("mute")[1].getBoolean("muted"))
    }

    @Test
    fun `follows a server mute and refuses an unmute at once, before any media leaves`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        ws.push(msg("trackMuted").put("participantSid", "pa_local_1").put("trackSid", mic.sid).put("muted", true).put("by", "server"))
        settle()
        assertTrue(mic.muted)
        assertTrue(mic.mutedByServer)
        assertFalse(mic.mutedByPublisher)
        assertFalse(capture.captured[0].enabled)

        val refused = failure { room.localParticipant.setMuted(mic, false) }
        assertEquals(PurpleumeErrorCode.FORBIDDEN, refused.code)
        assertFalse(refused.retryable)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.localParticipant.setMuted(TrackSource.MICROPHONE, false) }.code)
        assertTrue(mic.muted)
        assertFalse(capture.captured[0].enabled)
        assertTrue(ws.sentOf("mute").isEmpty())
        assertEquals(RoomState.CONNECTED, room.state.value)

        // Lifted, and the user had not muted: the microphone sends again.
        ws.push(msg("trackMuted").put("participantSid", "pa_local_1").put("trackSid", mic.sid).put("muted", false).put("by", "server"))
        settle()
        assertFalse(mic.muted)
        assertFalse(mic.mutedByServer)
        assertTrue(capture.captured[0].enabled)
        assertEquals(listOf(true, false), eventsOf<RoomEvent.TrackMuted>().map { it.muted })
    }

    @Test
    fun `reports remote mute changes`() = roomTest {
        withBen(wireTrack("tr_cam", muted = true))
        val room = connect()
        settle()
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        assertTrue(pub.muted)
        ws.push(msg("trackMuted").put("participantSid", ben).put("trackSid", "tr_cam").put("muted", false).put("by", "publisher"))
        ws.push(msg("trackMuted").put("participantSid", ben).put("trackSid", "tr_cam").put("muted", false).put("by", "publisher"))
        settle()
        assertFalse(pub.muted)
        assertEquals(1, eventsOf<RoomEvent.TrackMuted>().size)
    }

    // --- moderation ----------------------------------------------------------

    private fun moderation(trackSid: String, participantSid: String, state: String, action: String, category: String = "sexual") =
        msg("moderation").put("trackSid", trackSid).put("participantSid", participantSid).put("state", state)
            .put("category", category).put("action", action).put("incidentId", "inc_1")

    @Test
    fun `blurs attached views while flagged with action blur and restores them on clear`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        pub.track!!.attachView(view)
        pub.track!!.attachView(view) // twice is a no-op
        assertEquals(mapOf<Any, Cover>(view to Cover.NONE), binder.bound)

        ws.push(moderation("tr_cam", ben, "flagged", "blur"))
        settle()
        assertEquals(Cover.BLUR, binder.bound[view])
        assertEquals(TrackModerationState.FLAGGED, pub.moderation)
        val e = eventsOf<RoomEvent.Moderation>().single()
        assertEquals(ModerationState.FLAGGED, e.state)
        assertEquals(ModerationCategory.SEXUAL, e.category)
        assertEquals(ModerationAction.BLUR, e.action)
        assertSame(pub, e.publication)

        // A view attached while flagged starts out hidden.
        val late = Any()
        pub.track!!.attachView(late)
        assertEquals(Cover.BLUR, binder.bound[late])

        ws.push(moderation("tr_cam", ben, "clear", "blur"))
        settle()
        assertEquals(mapOf<Any, Cover>(view to Cover.NONE, late to Cover.NONE), binder.bound)
        assertEquals(TrackModerationState.CLEAR, pub.moderation)
        assertEquals(listOf(view), pub.track!!.detachView(view))
        assertEquals(1, binder.bound.size)
    }

    @Test
    fun `applies the state a late joiner learns from joined and trackPublished`() = roomTest {
        withBen(wireTrack("tr_cam", moderation = "flagged").put("moderationAction", "blur"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        assertEquals(TrackModerationState.FLAGGED, cam.moderation)
        assertEquals(Cover.BLUR, cam.track!!.currentCover)
        val view = Any()
        cam.track!!.attachView(view)
        assertEquals(Cover.BLUR, binder.bound[view])

        ws.push(msg("trackPublished").put("participantSid", ben).put("track", wireTrack("tr_scr", source = "screen", moderation = "flagged").put("moderationAction", "blur")))
        settle()
        assertEquals(Cover.BLUR, p.publications.getValue("tr_scr").track!!.currentCover)
    }

    @Test
    fun `blurs the local preview too - the publisher receives moderation for its own track`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val view = Any()
        cam.track.attachView(view)
        ws.push(moderation(cam.sid, "pa_local_1", "flagged", "blur"))
        settle()
        assertEquals(Cover.BLUR, binder.bound[view])
        val e = eventsOf<RoomEvent.Moderation>().single()
        assertSame(room.localParticipant, e.participant)
        assertSame(cam, e.publication)
    }

    @Test
    fun `does not blur for notify or unknown actions, shows a placeholder for block, and no blur with autoBlur off`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        pub.track!!.attachView(view)
        // `block`: the server stops forwarding; the renderer must not keep showing the last frame.
        for ((action, cover) in listOf("notify" to Cover.NONE, "block" to Cover.PLACEHOLDER, "something_new" to Cover.NONE)) {
            ws.push(moderation("tr_cam", ben, "flagged", action, category = "brand_new"))
            settle()
            assertEquals(cover, binder.bound[view])
        }
        val seen = eventsOf<RoomEvent.Moderation>()
        // An unknown action is treated as notify; an unknown category does not crash.
        assertEquals(listOf(ModerationAction.NOTIFY, ModerationAction.BLOCK, ModerationAction.NOTIFY), seen.map { it.action })
        assertEquals(ModerationCategory.UNKNOWN, seen[0].category)
        room.disconnect()

        val h2 = Harness(scope)
        h2.net.participants = JSONArray().put(wireParticipant(ben, "user-7", wireTrack("tr_cam")))
        val room2 = h2.connect(options = ConnectOptions(moderation = ModerationOptions(autoBlur = false)))
        h2.settle()
        val pub2 = room2.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        pub2.track!!.attachView(view)
        h2.ws.push(moderation("tr_cam", ben, "flagged", "blur"))
        h2.settle()
        // autoBlur = false: no blur for action `blur`...
        assertEquals(Cover.NONE, h2.binder.bound[view])
        assertEquals(TrackModerationState.FLAGGED, pub2.moderation)
        assertEquals(1, h2.eventsOf<RoomEvent.Moderation>().size)
        // ...but the placeholder for `block` stays: a withheld track is always covered.
        h2.ws.push(moderation("tr_cam", ben, "flagged", "block"))
        h2.settle()
        assertEquals(Cover.PLACEHOLDER, h2.binder.bound[view])
        h2.ws.push(moderation("tr_cam", ben, "clear", "block"))
        h2.settle()
        assertEquals(Cover.NONE, h2.binder.bound[view])
        room2.disconnect()
    }

    @Test
    fun `with autoBlur off the local preview still gets the placeholder for block but no blur`() = roomTest {
        val room = connect(options = ConnectOptions(moderation = ModerationOptions(autoBlur = false)))
        val cam = room.localParticipant.publishCamera()
        val view = Any()
        cam.track.attachView(view)
        ws.push(moderation(cam.sid, "pa_local_1", "flagged", "block"))
        settle()
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        ws.push(moderation(cam.sid, "pa_local_1", "flagged", "blur"))
        settle()
        assertEquals(Cover.NONE, binder.bound[view])
    }

    @Test
    fun `tracks moderation availability`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        assertEquals(ModerationStatus(true, ModerationFailMode.OPEN), room.moderationStatus)
        val cam = room.localParticipant.publishCamera()
        val remote = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        settle()
        assertEquals(ModerationStatus(false, ModerationFailMode.CLOSED), room.moderationStatus)
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(TrackModerationState.UNAVAILABLE, remote.moderation)
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed"))
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(listOf(false, true), eventsOf<RoomEvent.ModerationStatus>().map { it.available })
    }

    @Test
    fun `exposes where frames are processed and treats a changed region as a fail-over`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "open").put("processedIn", "sjc")
        val room = connect()
        assertEquals(ModerationStatus(true, ModerationFailMode.OPEN, "sjc"), room.moderationStatus)
        assertTrue(room.localParticipant.videoModerated)
        assertNull(room.localParticipant.unmoderatedReason)
        val cam = room.localParticipant.publishCamera()
        val view = Any()
        cam.track.attachView(view)

        // Fail-over to another region: still available, nothing interrupted, processed elsewhere.
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "open").put("processedIn", "ams"))
        settle()
        assertEquals("ams", room.moderationStatus.processedIn)
        assertEquals(listOf(RoomEvent.ModerationStatus(true, ModerationFailMode.OPEN, "ams")), eventsOf<RoomEvent.ModerationStatus>())
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])

        // Unavailable everywhere: the server leaves processedIn out, which means "nowhere", and
        // the local video is not moderated right now.
        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        settle()
        assertEquals(ModerationStatus(false, ModerationFailMode.CLOSED, null), room.moderationStatus)
        assertFalse(room.localParticipant.videoModerated)

        // Recovered in the other region.
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed").put("processedIn", "ams"))
        settle()
        assertEquals(ModerationStatus(true, ModerationFailMode.CLOSED, "ams"), room.moderationStatus)

        // Available, but this project's frames are analysed nowhere (it keeps them in the region
        // and only another region could analyse them): absent again, not "unchanged".
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed"))
        settle()
        assertEquals(ModerationStatus(true, ModerationFailMode.CLOSED, null), room.moderationStatus)
        // An empty string is the same as absent.
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed").put("processedIn", ""))
        settle()
        assertNull(room.moderationStatus.processedIn)
    }

    @Test
    fun `emits ModerationStatus after a reconnect when the processing region changed meanwhile`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "open").put("processedIn", "sjc")
        connect()
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "open").put("processedIn", "ams")
        ws.serverClose(1006)
        advance(150)
        assertEquals(listOf(RoomEvent.ModerationStatus(true, ModerationFailMode.OPEN, "ams")), eventsOf<RoomEvent.ModerationStatus>())
        assertTrue(eventsOf<RoomEvent.Reconnected>().single().resumed)
    }

    @Test
    fun `shows a placeholder for moderated video while moderation is down with fail mode closed`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_scr", source = "screen", moderation = "off"))
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val view = Any()
        val unmoderated = Any()
        p.publications.getValue("tr_cam").track!!.attachView(view)
        p.publications.getValue("tr_scr").track!!.attachView(unmoderated)
        val cam = room.localParticipant.publishCamera()
        val self = Any()
        cam.track.attachView(self)

        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        settle()
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        assertEquals(Cover.PLACEHOLDER, binder.bound[self])
        // Video that is not moderated keeps flowing and stays visible.
        assertEquals(Cover.NONE, binder.bound[unmoderated])

        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed"))
        settle()
        assertEquals(Cover.NONE, binder.bound[view])
        assertEquals(Cover.NONE, binder.bound[self])

        // Fail mode open: unavailable, but nothing is withheld and nothing is covered.
        ws.push(msg("moderationStatus").put("available", false).put("failMode", "open"))
        settle()
        assertEquals(TrackModerationState.UNAVAILABLE, p.publications.getValue("tr_cam").moderation)
        assertEquals(Cover.NONE, binder.bound[view])
    }

    // --- trackModerationStatus -------------------------------------------------

    private fun trackStatus(trackSid: String, participantSid: String, moderation: String, reason: String? = null, failMode: String = "closed"): JSONObject {
        val m = msg("trackModerationStatus").put("trackSid", trackSid).put("participantSid", participantSid)
            .put("moderation", moderation).put("failMode", failMode)
        if (reason != null) m.put("reason", reason)
        return m
    }

    @Test
    fun `trackModerationStatus updates the publication, emits the event and covers only that track`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_scr", source = "screen"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        val view = Any()
        val other = Any()
        cam.track!!.attachView(view)
        p.publications.getValue("tr_scr").track!!.attachView(other)

        ws.push(trackStatus("tr_cam", ben, "unavailable", "project_concurrency"))
        settle()
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        assertEquals(Cover.NONE, binder.bound[other])
        assertEquals(
            listOf(RoomEvent.TrackModerationStatus(p, cam, TrackModerationState.UNAVAILABLE, "project_concurrency", ModerationFailMode.CLOSED)),
            eventsOf<RoomEvent.TrackModerationStatus>(),
        )
        // The room as a whole is still available.
        assertTrue(room.moderationStatus.available)
        assertTrue(eventsOf<RoomEvent.ModerationStatus>().isEmpty())
        // A view attached meanwhile is covered too.
        val late = Any()
        cam.track!!.attachView(late)
        assertEquals(Cover.PLACEHOLDER, binder.bound[late])

        ws.push(trackStatus("tr_cam", ben, "clear"))
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
        assertEquals(Cover.NONE, binder.bound[late])
        val cleared = eventsOf<RoomEvent.TrackModerationStatus>().last()
        assertEquals(TrackModerationState.CLEAR, cleared.moderation)
        assertNull(cleared.reason)
    }

    @Test
    fun `trackModerationStatus accepts unknown reasons, keeps the track visible with fail mode open, and ignores unknown states`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)

        ws.push(trackStatus("tr_cam", ben, "unavailable", "reason_from_the_future", failMode = "open"))
        settle()
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
        assertEquals("reason_from_the_future", eventsOf<RoomEvent.TrackModerationStatus>().single().reason)

        // A fail mode the SDK does not know is `open`; a state it does not know changes nothing.
        ws.push(trackStatus("tr_cam", ben, "unavailable", failMode = "half_open"))
        ws.push(trackStatus("tr_cam", ben, "quarantined"))
        ws.push(trackStatus("tr_gone", ben, "unavailable"))
        settle()
        assertEquals(
            listOf(ModerationFailMode.OPEN, ModerationFailMode.OPEN),
            eventsOf<RoomEvent.TrackModerationStatus>().map { it.failMode },
        )
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `the placeholder goes when moderationStatus reports recovery, unless the track is named again`() = roomTest {
        withBen(wireTrack("tr_a"), wireTrack("tr_b", source = "screen"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val a = p.publications.getValue("tr_a")
        val b = p.publications.getValue("tr_b")
        val viewA = Any()
        val viewB = Any()
        a.track!!.attachView(viewA)
        b.track!!.attachView(viewB)
        ws.push(trackStatus("tr_a", ben, "unavailable", "project_concurrency"))
        ws.push(trackStatus("tr_b", ben, "unavailable", "unsupported_codec"))
        settle()
        assertEquals(listOf(Cover.PLACEHOLDER, Cover.PLACEHOLDER), listOf(binder.bound[viewA], binder.bound[viewB]))

        // The whole service went away and came back; only tr_b is still not analysed.
        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed").put("processedIn", "sjc"))
        ws.push(trackStatus("tr_b", ben, "unavailable", "unsupported_codec"))
        settle()
        assertEquals(TrackModerationState.CLEAR, a.moderation)
        assertEquals(Cover.NONE, binder.bound[viewA])
        assertEquals(TrackModerationState.UNAVAILABLE, b.moderation)
        assertEquals(Cover.PLACEHOLDER, binder.bound[viewB])
    }

    @Test
    fun `a track already unavailable when joining gets the fail mode of the room`() = roomTest {
        withBen(wireTrack("tr_cam", moderation = "unavailable"))
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        ws.push(trackStatus("tr_cam", ben, "clear"))
        settle()
        assertEquals(Cover.NONE, binder.bound[view])
    }

    @Test
    fun `trackModerationStatus covers the local preview, also when it arrives before the answer names the track`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val publishing = scope.async { room.localParticipant.publishCamera() }
        settle()
        // The server knows the track before the client does.
        ws.push(trackStatus("tr_s1_m0", "pa_local_1", "unavailable", "node_concurrency"))
        settle()
        assertTrue(eventsOf<RoomEvent.TrackModerationStatus>().isEmpty())
        net.answer()
        settle()
        val cam = publishing.await()
        assertEquals("tr_s1_m0", cam.sid)
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        val self = Any()
        cam.track.attachView(self)
        assertEquals(Cover.PLACEHOLDER, binder.bound[self])

        ws.push(trackStatus(cam.sid, "pa_local_1", "clear"))
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[self])
        val e = eventsOf<RoomEvent.TrackModerationStatus>().single()
        assertSame(room.localParticipant, e.participant)
        assertSame(cam, e.publication)
    }

    @Test
    fun `with autoBlur off an unavailable track under fail mode closed still gets the placeholder`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(moderation = ModerationOptions(autoBlur = false)))
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        ws.push(trackStatus("tr_cam", ben, "unavailable"))
        settle()
        // autoBlur turns off the blur only: a withheld track is always covered.
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(1, eventsOf<RoomEvent.TrackModerationStatus>().size)
        ws.push(trackStatus("tr_cam", ben, "clear"))
        settle()
        assertEquals(Cover.NONE, binder.bound[view])
    }

    // --- moderation at join ------------------------------------------------------

    @Test
    fun `surfaces unmoderatedReason and that the local video is not moderated`() = roomTest {
        net.moderation = JSONObject().put("enabled", false).put("available", true).put("failMode", "open").put("unmoderatedReason", "remote_not_allowed")
        val room = connect()
        assertFalse(room.localParticipant.videoModerated)
        assertEquals("remote_not_allowed", room.localParticipant.unmoderatedReason)
        assertEquals(TrackModerationState.OFF, room.localParticipant.publishCamera().moderation)
    }

    @Test
    fun `has no unmoderatedReason when moderation is simply not asked for`() = roomTest {
        net.moderation = JSONObject().put("enabled", false).put("available", true).put("failMode", "open")
        val room = connect()
        assertFalse(room.localParticipant.videoModerated)
        assertNull(room.localParticipant.unmoderatedReason)
    }

    @Test
    fun `a join the region cannot moderate fails with forbidden and the reason, without retrying`() = roomTest {
        net.joinError = JSONObject().put("code", "forbidden").put("message", "moderation is required and not available in this region")
            .put("reason", "moderation_unavailable_in_region") to 4403
        val e = failure { connect() }
        assertEquals(PurpleumeErrorCode.FORBIDDEN, e.code)
        assertEquals("moderation_unavailable_in_region", e.reason)
        assertFalse(e.retryable)
        assertEquals(1, net.sockets.size)

        // An unknown reason is carried through; none is null.
        net.joinError = JSONObject().put("code", "forbidden").put("message", "no").put("reason", "something_new") to 4403
        assertEquals("something_new", failure { connect() }.reason)
        net.joinError = JSONObject().put("code", "forbidden").put("message", "no") to 4403
        assertNull(failure { connect() }.reason)
    }

    @Test
    fun `messages that arrive right behind joined are kept and handled in order, on connect and on reconnect`() = roomTest {
        // The reader queues the next frames before the room has picked up `joined`.
        net.afterJoined = { s ->
            s.push(msg("participantJoined").put("participant", wireParticipant("pa_cy", "user-9")))
            s.push(msg("participantLeft").put("participantSid", "pa_cy").put("reason", "left"))
            s.push(msg("participantJoined").put("participant", wireParticipant("pa_dz", "user-10")))
        }
        val room = connect()
        settle()
        assertNull("joined, then left: the order was kept", room.remoteParticipants["user-9"])
        assertNotNull(room.remoteParticipants["user-10"])

        // The same on the reconnect path, without a resume (a new session).
        net.acceptResume = false
        net.afterJoined = { s -> s.push(msg("participantJoined").put("participant", wireParticipant("pa_ex", "user-11"))) }
        ws.serverClose(1006)
        advance(150)
        settle()
        assertTrue(eventsOf<RoomEvent.Reconnected>().isNotEmpty())
        assertNotNull(room.remoteParticipants["user-11"])
        assertEquals(listOf("user-11"), eventsOf<RoomEvent.ParticipantJoined>().map { it.participant.identity })
    }

    @Test
    fun `after a resume a pause the server names again right after joined is confirmation, not news`() = roomTest {
        withBen(wireTrack("tr_a"), wireTrack("tr_b", source = "screen"))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val a = p.publications.getValue("tr_a")
        val b = p.publications.getValue("tr_b")
        ws.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_a").put("reason", "bandwidth"))
        ws.push(msg("subscriptionPaused").put("mid", "1").put("trackSid", "tr_b").put("reason", "bandwidth"))
        settle()
        assertEquals(2, eventsOf<RoomEvent.TrackPaused>().size)

        net.holdOffers = true
        ws.serverClose(1006)
        advance(150)
        // `joined {resumed: true}` clears every pause ...
        assertTrue(eventsOf<RoomEvent.Reconnected>().single().resumed)
        assertFalse(a.paused)
        assertFalse(b.paused)
        // ... and the server repeats, before it has even seen the ICE-restart offer, what is still paused.
        ws.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_a").put("reason", "bandwidth"))
        settle()
        assertTrue(a.paused)
        assertEquals("no second TrackPaused for tr_a", 2, eventsOf<RoomEvent.TrackPaused>().size)
        assertTrue("nothing is reported as resumed before the answer", eventsOf<RoomEvent.TrackResumed>().isEmpty())

        net.answer()
        settle()
        // tr_b was not named again: its pause ended during the gap.
        assertEquals(listOf(b), eventsOf<RoomEvent.TrackResumed>().map { it.publication })
        assertTrue(a.paused)
        assertFalse(b.paused)
    }

    // --- reconnection --------------------------------------------------------

    @Test
    fun `resumes after a socket drop - same session, ICE restart, complete state`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_mic", kind = "audio", source = "microphone"))
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        settle()
        val first = ws
        val firstPc = pc
        val camPub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        first.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_cam").put("reason", "bandwidth"))
        settle()
        assertTrue(camPub.paused)

        // While away: Ben unpublished the microphone, muted the camera, and Cy joined.
        net.participants = JSONArray()
            .put(wireParticipant(ben, "user-7", wireTrack("tr_cam", muted = true)))
            .put(wireParticipant("pa_cy", "user-9", wireTrack("tr_cy")))
        first.serverClose(1006)
        settle()
        assertEquals(RoomState.RECONNECTING, room.state.value)
        val reconnecting = eventsOf<RoomEvent.Reconnecting>().single()
        assertEquals(1, reconnecting.attempt)
        assertEquals(150L, reconnecting.delayMs)
        advance(150)

        val second = ws
        assertNotSame(first, second)
        val join = second.sent[0]
        assertEquals("pa_local_1", join.getJSONObject("resume").getString("participantSid"))
        assertEquals("rt_resume_token_1", join.getJSONObject("resume").getString("resumeToken"))
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertTrue(eventsOf<RoomEvent.Reconnected>().single().resumed)

        assertSame("the PeerConnection is kept", firstPc, pc)
        assertFalse(firstPc.closed)
        assertEquals("pa_local_1", room.localParticipant.sid)
        assertSame(mic, room.localParticipant.getPublication(TrackSource.MICROPHONE))
        assertTrue("always an ICE restart after a resume", firstPc.offers.last())
        val offer = second.offers.single()
        assertEquals(listOf("2"), offer.mids("publications"))
        // tr_mic vanished during the gap; tr_cy is new.
        assertEquals(setOf("tr_cam", "tr_cy"), offer.getJSONArray("subscriptions").objects().map { it.getString("trackSid") }.toSet())
        assertEquals("tr_s1_m2", mic.sid)

        // Reconciled against joined.participants.
        assertTrue(camPub.muted)
        assertFalse("a pause not repeated by the server is over", camPub.paused)
        assertFalse("tr_mic" in room.remoteParticipants.getValue("user-7").publications)
        assertNotNull(room.remoteParticipants["user-9"])
        assertEquals(1, eventsOf<RoomEvent.ParticipantJoined>().size)
        assertTrue(eventsOf<RoomEvent.Disconnected>().isEmpty())

        // The pause was not named again by the time the ICE-restart offer was answered: it is over.
        assertEquals(1, eventsOf<RoomEvent.TrackPaused>().size)
        assertSame(camPub, eventsOf<RoomEvent.TrackResumed>().single().publication)

        // A pause that happens later is news again.
        second.push(msg("subscriptionPaused").put("mid", "0").put("trackSid", "tr_cam").put("reason", "bandwidth"))
        settle()
        assertTrue(camPub.paused)
        assertEquals(2, eventsOf<RoomEvent.TrackPaused>().size)

        // The next drop uses the latest resume token.
        second.serverClose(1001)
        advance(150)
        assertEquals("rt_resume_token_2", ws.sent[0].getJSONObject("resume").getString("resumeToken"))
    }

    @Test
    fun `abandons the offer in flight when the socket drops and rolls it back`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val cam = scope.async { room.localParticipant.publishCamera() }
        settle()
        assertTrue(pc.hasLocalOffer)
        net.holdOffers = false
        ws.serverClose(1006)
        advance(150)
        // The request was carried over: rolled back, then offered again with an ICE restart.
        assertEquals(1, pc.rollbacks)
        assertEquals(listOf(false, true), pc.offers)
        assertEquals("tr_s1_m0", cam.await().sid)
        assertEquals(listOf("0"), ws.offers.single().mids("publications"))
    }

    @Test
    fun `falls back to a fresh session when the server answers resumed false, and republishes`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        val lp = room.localParticipant
        val mic = lp.publishMicrophone()
        val cam = lp.publishCamera()
        lp.setMuted(mic, true)
        settle()
        val selfView = Any()
        cam.track.attachView(selfView)
        val oldPc = pc
        val remoteOld = room.remoteParticipants.getValue("user-7")
        val remoteTrackOld = remoteOld.publications.getValue("tr_cam")
        events.clear()

        net.acceptResume = false
        net.participants = JSONArray().put(wireParticipant("pa_ben_2", "user-7", wireTrack("tr_cam_2")))
        ws.serverClose(1006)
        advance(150)

        assertTrue(ws.sent[0].has("resume"))
        assertFalse(eventsOf<RoomEvent.Reconnected>().single().resumed)
        // joined.resumed=false: the old PeerConnection is discarded.
        assertTrue(oldPc.closed)
        assertNotSame(oldPc, pc)
        assertEquals("pa_local_2", lp.sid)
        assertEquals("rm_2", room.sid)

        // Local tracks are republished from the same media, with new sids.
        val offer = ws.offers.last()
        assertEquals(listOf("microphone", "camera"), offer.getJSONArray("publications").objects().map { it.getString("source") })
        val mic2 = lp.getPublication(TrackSource.MICROPHONE)!!
        val cam2 = lp.getPublication(TrackSource.CAMERA)!!
        assertNotSame(mic, mic2)
        assertEquals("tr_s2_m0", mic2.sid)
        assertSame(capture.captured[1], cam2.track.handle)
        assertFalse(capture.captured[1].released)
        assertEquals(listOf("q", "h", "f"), pc.mid("1").encodings.map { it.rid })
        // The self-view keeps rendering on the new Track object.
        assertTrue(cam2.track.detachView(null).single() === selfView)
        // A track muted before the rejoin stays muted in the new session.
        assertTrue(mic2.muted)
        val mute = ws.sentOf("mute").single()
        assertEquals("tr_s2_m0", mute.getString("trackSid"))

        // Remote: same identity, new sids; the subscription is restored.
        val remote = room.remoteParticipants.getValue("user-7")
        assertSame(remoteOld, remote)
        assertEquals("pa_ben_2", remote.sid)
        assertFalse(remoteTrackOld.subscribed)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { remoteTrackOld.subscribe() }.code)
        assertTrue(remote.publications.getValue("tr_cam_2").subscribed)
        assertEquals(listOf("tr_cam_2"), offer.getJSONArray("subscriptions").objects().map { it.getString("trackSid") })

        assertEquals(3, eventsOf<RoomEvent.TrackUnpublished>().size)
        assertEquals(3, eventsOf<RoomEvent.TrackPublished>().size)
        assertEquals(1, eventsOf<RoomEvent.TrackUnsubscribed>().size)
        assertEquals(1, eventsOf<RoomEvent.TrackSubscribed>().size)
        assertTrue(eventsOf<RoomEvent.ParticipantLeft>().isEmpty())
    }

    @Test
    fun `restores explicit subscriptions and their quality after a fresh rejoin with autoSubscribe off`() = roomTest {
        withBen(wireTrack("tr_cam"), wireTrack("tr_mic", kind = "audio", source = "microphone"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        cam.subscribe()
        cam.setQuality(VideoQuality.LOW)
        net.acceptResume = false
        net.participants = JSONArray().put(wireParticipant("pa_ben_2", "user-7", wireTrack("tr_cam_2"), wireTrack("tr_mic_2", kind = "audio", source = "microphone")))
        ws.serverClose(1006)
        advance(150)
        val subs = ws.offers.single().getJSONArray("subscriptions").objects()
        assertEquals(listOf("tr_cam_2"), subs.map { it.getString("trackSid") })
        assertEquals("low", subs[0].getString("quality"))
    }

    @Test
    fun `asks getToken for a new token when the original has expired`() = roomTest {
        var asked = 0
        val fresh = makeToken(exp = 9_999_999_999)
        val room = connect(makeToken(exp = 100), ConnectOptions(getToken = { asked++; fresh }))
        // Virtual time 0 is before exp=100s; move past it.
        advance(200_000)
        ws.serverClose(1006)
        advance(150)
        assertEquals(1, asked)
        assertEquals(fresh, ws.sent[0].getString("token"))
        // The window (60 s) has not passed since the drop: still a resume.
        assertTrue(ws.sent[0].has("resume"))
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `ends with unauthorized when the token expired and there is no getToken`() = roomTest {
        val room = connect(makeToken(exp = 100))
        advance(200_000)
        val first = ws
        net.joinError = JSONObject().put("code", "token_expired").put("message", "expired") to 4401
        first.serverClose(1006)
        advance(1_000)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        val d = eventsOf<RoomEvent.Disconnected>().single()
        assertEquals(DisconnectReason.UNAUTHORIZED, d.reason)
        assertEquals(PurpleumeErrorCode.UNAUTHORIZED, d.error!!.code)
        assertEquals(2, net.sockets.size)
    }

    @Test
    fun `joins afresh after serverRestart, after a random delay within half the grace period`() = roomTest {
        var asked = 0
        val room = connect(options = ConnectOptions(getToken = { asked++; makeToken() }))
        val mic = room.localParticipant.publishMicrophone()
        val first = ws
        val oldPc = pc
        random = 0.5
        first.push(msg("serverRestart").put("graceMs", 30_000))
        first.push(msg("serverRestart").put("graceMs", 30_000)) // repeated: still one rejoin
        advance(7_499)
        assertEquals("media keeps flowing until the client moves", RoomState.CONNECTED, room.state.value)
        assertEquals(1, net.sockets.size)
        advance(1)
        // random 0.5 of graceMs / 2 = 7.5 s.
        assertEquals(2, net.sockets.size)
        assertEquals("leave", first.sent.last().getString("type"))
        assertNotNull(first.closedByClient)
        // The state lives on the draining node: a fresh join, no resume.
        assertFalse(ws.sent[0].has("resume"))
        assertEquals(1, asked)
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals(0L, eventsOf<RoomEvent.Reconnecting>().single().delayMs)
        assertFalse("presented as a reconnection, not as leaving", eventsOf<RoomEvent.Reconnected>().single().resumed)
        assertTrue(eventsOf<RoomEvent.Disconnected>().isEmpty())
        assertTrue(oldPc.closed)
        assertEquals("pa_local_2", room.localParticipant.sid)
        val again = room.localParticipant.getPublication(TrackSource.MICROPHONE)!!
        assertNotSame(mic, again)
        assertEquals("tr_s2_m0", again.sid)
    }

    @Test
    fun `rejoins without resume when the drained node closes with 4002 first`() = roomTest {
        val room = connect()
        room.localParticipant.publishCamera()
        random = 1.0
        ws.push(msg("serverRestart").put("graceMs", 30_000))
        settle()
        ws.serverClose(4002)
        settle()
        assertEquals(250L, eventsOf<RoomEvent.Reconnecting>().single().delayMs)
        advance(250)
        assertEquals(2, net.sockets.size)
        assertFalse(ws.sent[0].has("resume"))
        assertFalse(eventsOf<RoomEvent.Reconnected>().single().resumed)
        assertEquals(listOf("camera"), ws.offers.single().getJSONArray("publications").objects().map { it.getString("source") })
        // The drain timer that was pending does not rejoin a second time.
        advance(20_000)
        assertEquals(2, net.sockets.size)
    }

    @Test
    fun `server restart ends the room when reconnection is disabled`() = roomTest {
        val room = connect(options = ConnectOptions(reconnect = null))
        ws.push(msg("serverRestart").put("graceMs", 1000))
        advance(1000)
        assertEquals(RoomState.CONNECTED, room.state.value)
        ws.serverClose(4002)
        settle()
        assertEquals(DisconnectReason.SERVER_RESTART, eventsOf<RoomEvent.Disconnected>().single().reason)
        assertEquals(1, net.sockets.size)

        val h2 = Harness(scope)
        val room2 = h2.connect(options = ConnectOptions(reconnect = null))
        h2.ws.serverClose(4408)
        h2.settle()
        assertEquals(DisconnectReason.IDLE_TIMEOUT, h2.eventsOf<RoomEvent.Disconnected>().single().reason)
        assertEquals(RoomState.DISCONNECTED, room2.state.value)
    }

    @Test
    fun `fetches a new token and joins once after 4401`() = roomTest {
        var asked = 0
        val fresh = makeToken(extra = mapOf("jti" to "second"))
        val room = connect(options = ConnectOptions(getToken = { asked++; fresh }))
        ws.serverClose(4401)
        advance(150)
        assertEquals(1, asked)
        assertEquals(fresh, ws.sent[0].getString("token"))
        assertEquals(RoomState.CONNECTED, room.state.value)

        // Rejected again right away: no second fetch, the room ends.
        net.joinError = JSONObject().put("code", "unauthorized").put("message", "bad token") to 4401
        ws.serverClose(4401)
        advance(10_000)
        assertEquals(2, asked)
        assertEquals(DisconnectReason.UNAUTHORIZED, eventsOf<RoomEvent.Disconnected>().single().reason)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
    }

    @Test
    fun `ends with unauthorized after 4401 without getToken`() = roomTest {
        val room = connect()
        ws.serverClose(4401)
        settle()
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        assertEquals(DisconnectReason.UNAUTHORIZED, eventsOf<RoomEvent.Disconnected>().single().reason)
        assertTrue(eventsOf<RoomEvent.Reconnecting>().isEmpty())
    }

    @Test
    fun `waits retryAfter after 4429 and at least one second without it`() = roomTest {
        val room = connect()
        random = 0.0
        ws.push(msg("error").put("code", "rate_limited").put("message", "slow down").put("fatal", true).put("retryAfter", 4))
        ws.serverClose(4429)
        settle()
        assertEquals(4000L, eventsOf<RoomEvent.Reconnecting>().single().delayMs)
        advance(3_999)
        assertEquals(1, net.sockets.size)
        advance(1)
        assertEquals(2, net.sockets.size)
        assertEquals(RoomState.CONNECTED, room.state.value)

        ws.serverClose(4429)
        settle()
        assertEquals(1000L, eventsOf<RoomEvent.Reconnecting>().last().delayMs)
    }

    @Test
    fun `backs off from 2 s when the region is at capacity`() = roomTest {
        connect()
        random = 1.0
        net.joinError = JSONObject().put("code", "region_at_capacity").put("message", "full") to 4503
        ws.serverClose(4503)
        advance(2_000)
        advance(4_000)
        net.joinError = null
        advance(8_000)
        assertEquals(listOf(2000L, 4000L, 8000L), eventsOf<RoomEvent.Reconnecting>().map { it.delayMs })
        assertEquals(1, eventsOf<RoomEvent.Reconnected>().size)
    }

    @Test
    fun `gives up with reconnect_failed after maxAttempts`() = roomTest {
        val room = connect(options = ConnectOptions(reconnect = ReconnectPolicy(maxAttempts = 3, initialDelayMs = 100, maxDelayMs = 1000)))
        val cam = scope.async { runCatching { room.localParticipant.publishCamera() } }
        net.holdOffers = true
        settle()
        random = 1.0
        net.unreachable = true
        ws.serverClose(1006)
        advance(100 + 200 + 400)
        assertEquals(listOf(1, 2, 3), eventsOf<RoomEvent.Reconnecting>().map { it.attempt })
        assertEquals(listOf(100L, 200L, 400L), eventsOf<RoomEvent.Reconnecting>().map { it.delayMs })
        val d = eventsOf<RoomEvent.Disconnected>().single()
        assertEquals(DisconnectReason.RECONNECT_FAILED, d.reason)
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, d.error!!.code)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, (cam.await().exceptionOrNull() as PurpleumeException).code)
        assertTrue(capture.captured[0].released)
        assertEquals(1, finalized)
    }

    @Test
    fun `stops resuming once the resume window has passed`() = roomTest {
        net.resumeWindowMs = 1_000
        connect(options = ConnectOptions(reconnect = ReconnectPolicy(maxAttempts = 10, initialDelayMs = 800, maxDelayMs = 800)))
        random = 1.0
        net.unreachable = true
        ws.serverClose(1006)
        advance(800)
        net.unreachable = false
        advance(800)
        // 1.6 s after the drop: the session is gone on the server, so do not ask for it.
        assertFalse(ws.sent[0].has("resume"))
        assertFalse(eventsOf<RoomEvent.Reconnected>().single().resumed)
    }

    @Test
    fun `treats a silent server as a dead connection after twice the ping interval and resumes`() = roomTest {
        val room = connect()
        val first = ws
        advance(10_000)
        assertEquals(1, first.sentOf("ping").size)
        assertTrue(first.sentOf("ping")[0].has("ts"))
        net.answerPings = false
        advance(10_000)
        assertEquals(RoomState.CONNECTED, room.state.value)
        advance(10_000)
        assertEquals(RoomState.RECONNECTING, room.state.value)
        assertNotNull(first.closedByClient)
        net.answerPings = true
        advance(5_000)
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertTrue(ws.sent[0].has("resume"))
    }

    @Test
    fun `treats an unanswered offer as a dead connection after 10 s`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val cam = scope.async { room.localParticipant.publishCamera() }
        settle()
        val first = ws
        advance(9_999)
        assertEquals(RoomState.CONNECTED, room.state.value)
        net.holdOffers = false
        advance(1)
        assertEquals(RoomState.RECONNECTING, room.state.value)
        assertNotNull(first.closedByClient)
        advance(5_000)
        // The publication survives the reconnect.
        assertEquals("tr_s1_m0", cam.await().sid)
    }

    @Test
    fun `refuses publish and subscribe while reconnecting`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        net.unreachable = true
        ws.serverClose(1006)
        settle()
        assertEquals(RoomState.RECONNECTING, room.state.value)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.localParticipant.publishCamera() }.code)
        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { pub.subscribe() }.code)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.getStats() }.code)
    }

    @Test
    fun `final close codes end the room without retrying`() = roomTest {
        val cases = listOf(
            4000 to DisconnectReason.KICKED,
            4001 to DisconnectReason.ROOM_CLOSED,
            4003 to DisconnectReason.REPLACED,
            4400 to DisconnectReason.PROTOCOL_ERROR,
            4403 to DisconnectReason.FORBIDDEN,
            // Unknown 4xxx: do not retry.
            4777 to DisconnectReason.UNKNOWN,
            1000 to DisconnectReason.UNKNOWN,
        )
        for ((code, reason) in cases) {
            val h = Harness(scope)
            val room = h.connect()
            val media = h.capture
            room.localParticipant.publishMicrophone()
            if (code == 4000) h.ws.push(msg("kicked").put("reason", "moderation").put("message", "Removed by video moderation"))
            h.ws.serverClose(code)
            h.advance(60_000)
            assertEquals("close $code", reason, h.eventsOf<RoomEvent.Disconnected>().single().reason)
            assertEquals(RoomState.DISCONNECTED, room.state.value)
            assertEquals("close $code must not reconnect", 1, h.net.sockets.size)
            assertTrue(media.captured[0].released)
            assertTrue(h.pc.closed)
        }
    }

    // --- server pushback and forward compatibility ---------------------------

    @Test
    fun `emits rateLimited and limitExceeded for non-fatal errors and stays connected`() = roomTest {
        val room = connect()
        ws.push(msg("error").put("code", "rate_limited").put("message", "slow").put("fatal", false).put("retryAfter", 2))
        ws.push(msg("error").put("code", "limit_exceeded").put("message", "too many publishers").put("fatal", false).put("limit", "publishers_per_room"))
        ws.push(msg("error").put("code", "brand_new").put("message", "?").put("fatal", false))
        settle()
        assertEquals(2000L, eventsOf<RoomEvent.RateLimited>().single().retryAfterMs)
        val limit = eventsOf<RoomEvent.LimitExceeded>().single()
        assertEquals("publishers_per_room", limit.limit)
        assertEquals("too many publishers", limit.message)
        assertEquals(RoomState.CONNECTED, room.state.value)
    }

    @Test
    fun `ignores unknown message types, unknown fields, the reserved relay field and bad frames`() = roomTest {
        val room = connect()
        ws.push(msg("somethingFromTheFuture").put("x", 1))
        ws.push(msg("participantJoined").put("relay", JSONObject().put("hop", 1)).put("extra", JSONArray().put(1))
            .put("participant", wireParticipant("pa_x", "user-x").put("unknownField", JSONObject())))
        ws.pushRaw("not json")
        ws.pushRaw("[1,2,3]")
        ws.pushRaw("{\"noType\":true}")
        ws.pushRaw("{\"type\":42}")
        ws.push(msg("trackPublished").put("participantSid", "pa_x").put("track", wireTrack("tr_weird", source = "hologram")))
        ws.push(msg("trackPublished").put("participantSid", "pa_x").put("track", wireTrack("tr_ok").put("codec", "vp8")))
        ws.push(msg("moderation").put("trackSid", "tr_missing").put("participantSid", "pa_x").put("state", "flagged").put("category", "sexual").put("action", "blur"))
        ws.push(msg("kicked").put("reason", "moderation"))
        settle()
        assertEquals(RoomState.CONNECTED, room.state.value)
        val p = room.remoteParticipants.getValue("user-x")
        assertEquals(setOf("tr_ok"), p.publications.keys)
        assertTrue(eventsOf<RoomEvent.Disconnected>().isEmpty())
    }

    // --- events --------------------------------------------------------------

    @Test
    fun `publishes state as a StateFlow and events as a SharedFlow`() = roomTest {
        val room = connect()
        val seen = ArrayList<RoomEvent>()
        val collector = scope.launch { room.events.collect { seen.add(it) } }
        settle()
        ws.push(msg("participantJoined").put("participant", wireParticipant("pa_x", "user-x")))
        settle()
        assertEquals("user-x", (seen.single() as RoomEvent.ParticipantJoined).participant.identity)
        assertEquals(RoomState.CONNECTED, room.state.value)
        room.disconnect()
        settle()
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        assertTrue(seen.last() is RoomEvent.Disconnected)
        collector.cancel()
    }

    // --- disconnect ----------------------------------------------------------

    @Test
    fun `disconnect leaves, releases captured tracks, detaches, and is idempotent`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val mine = FakeMedia(TrackKind.AUDIO)
        room.localParticipant.hostOf().publishTrack(mine, TrackKind.AUDIO, PublishTrackOptions(TrackSource.MICROPHONE))
        settle()
        val remote = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        cam.track.attachView("self")
        remote.track!!.attachView("remote")
        val socket = ws

        room.disconnect()
        assertEquals("leave", socket.sent.last().getString("type"))
        assertNotNull(socket.closedByClient)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        assertTrue(pc.closed)
        assertTrue(capture.captured[0].released)
        assertFalse("application-owned tracks are never released", mine.released)
        assertTrue(binder.bound.isEmpty())
        assertFalse(remote.subscribed)
        val d = eventsOf<RoomEvent.Disconnected>().single()
        assertEquals(DisconnectReason.CLIENT_INITIATED, d.reason)
        assertNull(d.error)
        assertEquals(1, finalized)

        room.disconnect()
        room.disconnect()
        assertEquals(1, eventsOf<RoomEvent.Disconnected>().size)
        assertEquals(1, finalized)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.getStats() }.code)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { remote.subscribe() }.code)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.localParticipant.unpublish(cam) }.code)
        // Nothing fires after the final event.
        advance(120_000)
        assertEquals(1, net.sockets.size)
    }

    @Test
    fun `disconnect cancels a reconnect in progress and fails pending operations`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val cam = scope.async { runCatching { room.localParticipant.publishCamera() } }
        settle()
        net.unreachable = true
        ws.serverClose(1006)
        settle()
        assertEquals(RoomState.RECONNECTING, room.state.value)
        room.disconnect()
        assertEquals(PurpleumeErrorCode.ABORTED, (cam.await().exceptionOrNull() as PurpleumeException).code)
        advance(60_000)
        assertEquals(1, eventsOf<RoomEvent.Reconnecting>().size)
        assertEquals(DisconnectReason.CLIENT_INITIATED, eventsOf<RoomEvent.Disconnected>().single().reason)
    }

    @Test
    fun `disconnect while rejoining leaves the session`() = roomTest {
        val room = connect()
        net.silent = true
        ws.serverClose(1006)
        advance(5_000)
        assertEquals(2, net.sockets.size)
        assertEquals(listOf("join"), ws.sent.map { it.getString("type") })
        room.disconnect()
        assertEquals(listOf("join", "leave"), ws.sent.map { it.getString("type") })
        assertNotNull(ws.closedByClient)
    }

    // --- stats and quality ---------------------------------------------------

    private fun statsReport(bytes: Int, rtt: Double) = listOf(
        mapOf("type" to "transport", "id" to "T", "selectedCandidatePairId" to "P"),
        mapOf("type" to "candidate-pair", "id" to "P", "localCandidateId" to "L", "currentRoundTripTime" to rtt),
        mapOf("type" to "local-candidate", "id" to "L", "candidateType" to "relay", "protocol" to "udp"),
        mapOf("type" to "outbound-rtp", "id" to "O", "bytesSent" to bytes, "packetsSent" to 10),
    )

    @Test
    fun `normalises getStats from the selected candidate pair`() = roomTest {
        val room = connect()
        pc.stats = statsReport(0, 0.03)
        val first = room.getStats()
        assertEquals(30.0, first.rttMs!!, 0.001)
        assertEquals(ConnectionType.RELAY, first.connectionType)
        assertEquals(0L, first.bitrateUp)
        advance(2_000)
        pc.stats = statsReport(250_000, 0.03)
        assertEquals(1_000_000L, room.getStats().bitrateUp)
    }

    @Test
    fun `reports local connection quality changes`() = roomTest {
        val room = connect()
        pc.stats = statsReport(0, 0.5)
        advance(5_000)
        assertEquals(ConnectionQuality.POOR, room.localParticipant.connectionQuality)
        pc.stats = statsReport(0, 0.02)
        advance(5_000)
        pc.ice(IceState.FAILED)
        advance(5_000)
        val seen = eventsOf<RoomEvent.ConnectionQualityChanged>()
        assertEquals(listOf(ConnectionQuality.POOR, ConnectionQuality.EXCELLENT, ConnectionQuality.LOST), seen.map { it.quality })
        assertSame(room.localParticipant, seen[0].participant)
    }

    // --- Android signals: network and lifecycle ------------------------------

    @Test
    fun `restarts ICE when the default network changes`() = roomTest {
        val room = connect()
        room.localParticipant.publishMicrophone()
        room.onNetworkChanged()
        room.onNetworkChanged()
        settle()
        assertEquals(listOf(false, true), pc.offers)
        assertEquals(listOf("0"), ws.offers.last().mids("publications"))
        // While reconnecting the reconnect loop owns recovery.
        net.unreachable = true
        ws.serverClose(1006)
        settle()
        room.onNetworkChanged()
        settle()
        assertEquals(2, pc.offers.size)
    }

    @Test
    fun `pauses camera capture in the background unless a foreground service is running`() = roomTest {
        val room = connect()
        room.localParticipant.publishCamera()
        room.localParticipant.publishMicrophone()
        val camera = capture.captured[0]
        room.onAppBackground()
        settle()
        assertTrue(camera.paused)
        assertFalse("the microphone is not touched", capture.captured[1].paused)
        assertEquals("the connection stays up", RoomState.CONNECTED, room.state.value)
        pc.iceState = IceState.DISCONNECTED
        room.onAppForeground()
        settle()
        assertFalse(camera.paused)
        assertTrue("media that died while frozen is restarted at once", pc.offers.last())

        foregroundService = true
        room.onAppBackground()
        settle()
        assertFalse(camera.paused)
    }

    // --- logging -------------------------------------------------------------

    @Test
    fun `never prints tokens, resume tokens, SDP or TURN credentials, even at debug level`() = roomTest {
        withBen(wireTrack("tr_cam"))
        val token = makeToken()
        val fresh = makeToken(extra = mapOf("jti" to "fresh"))
        val room = connect(token, ConnectOptions(logLevel = LogLevel.DEBUG, getToken = { fresh }))
        room.localParticipant.publishCamera()
        ws.push(msg("negotiate").put("iceRestart", true).put("iceServers", JSONArray().put(JSONObject().put("urls", "turn:x").put("credential", "another-credential"))))
        ws.push(msg("unknownWithSecrets").put("token", token).put("sdp", "v=0 secret"))
        net.offerError = JSONObject().put("code", "negotiation_failed").put("message", "bad line $FAKE_SDP_SECRET")
        runCatching { room.localParticipant.publishMicrophone() }
        ws.serverClose(4401)
        advance(1_000)
        ws.serverClose(1006)
        advance(1_000)
        room.disconnect()
        val text = logs.joinToString("\n")
        assertTrue("debug logging was on", logs.any { it.startsWith("DEBUG") } && logs.size > 10)
        for (secret in listOf(token, token.split('.')[1], fresh.split('.')[1], "rt_resume_token", "SuperSecretIcePassword", TURN_CREDENTIAL, "another-credential", "v=0")) {
            assertFalse("log contains $secret", text.contains(secret))
        }
    }

    @Test
    fun `prints nothing below the configured level`() = roomTest {
        val room = connect(options = ConnectOptions(logLevel = LogLevel.SILENT))
        ws.push(msg("somethingFromTheFuture"))
        ws.serverClose(1006)
        advance(1_000)
        room.disconnect()
        assertTrue(logs.isEmpty())
    }
}
