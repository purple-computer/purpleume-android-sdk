package com.purpleume.rtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cancelled publishes, the background camera, dropped events, a getToken that never returns. */
@OptIn(ExperimentalCoroutinesApi::class)
class PublishLifecycleTest {

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun LocalParticipant.hostOf(): PublishHost {
        val f = LocalParticipant::class.java.getDeclaredField("host")
        f.isAccessible = true
        return f.get(this) as PublishHost
    }

    // --- MB3 -----------------------------------------------------------------

    @Test
    fun `a publish cancelled by its caller gives the slot back`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val job = scope.launch { room.localParticipant.publishCamera() }
        settle()
        assertEquals(1, net.heldOffers.size)
        job.cancel()
        settle()
        val camera = capture.captured.single()
        assertTrue("the capture is released", camera.released)
        // The late answer does not announce the released track.
        while (net.heldOffers.isNotEmpty()) net.answer()
        settle()
        assertTrue(eventsOf<RoomEvent.TrackPublished>().isEmpty())
        assertTrue(room.localParticipant.publications.isEmpty())
        // A new camera can be published: nothing says "already published".
        net.holdOffers = false
        val pub = room.localParticipant.publishCamera()
        assertEquals(TrackSource.CAMERA, pub.source)
        assertFalse(capture.captured.last().released)
    }

    @Test
    fun `the publish timeout says where the publish stood`() = roomTest {
        val room = connect()
        net.holdOffers = true
        var failure: PurpleumeException? = null
        scope.launch {
            try {
                room.localParticipant.publishCamera()
            } catch (e: PurpleumeException) {
                failure = e
            }
        }
        settle()
        advance(OPERATION_TIMEOUT_MS)
        val e = failure!!
        assertEquals(PurpleumeErrorCode.TIMEOUT, e.code)
        assertTrue(e.message, Regex("^publish timed out after 15000 ms \\(camera in an offer sent 15\\.0 s ago; .+\\)$").matches(e.message ?: ""))
        assertTrue("the capture is released", capture.captured.single().released)
    }

    @Test
    fun `a publishTrack cancelled by its caller gives the slot back but leaves the track alone`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val track = FakeMedia(TrackKind.AUDIO)
        val job = scope.launch { room.localParticipant.hostOf().publishTrack(track, TrackKind.AUDIO, PublishTrackOptions(TrackSource.MICROPHONE)) }
        settle()
        job.cancel()
        settle()
        assertFalse("the application owns the track", track.released)
        net.holdOffers = false
        while (net.heldOffers.isNotEmpty()) net.answer()
        settle()
        room.localParticipant.publishMicrophone()
        assertEquals(1, eventsOf<RoomEvent.TrackPublished>().size)
    }

    // --- MB6 -----------------------------------------------------------------

    @Test
    fun `mutes the camera in the background and unmutes it on return`() = roomTest {
        val room = connect()
        val pub = room.localParticipant.publishCamera()
        val camera = capture.captured[0]
        room.onAppBackground()
        settle()
        assertTrue(camera.paused)
        assertTrue(pub.muted)
        assertFalse(camera.enabled)
        val mute = ws.sentOf("mute").single()
        assertEquals(pub.sid, mute.getString("trackSid"))
        assertTrue(mute.getBoolean("muted"))
        assertEquals(listOf(true), eventsOf<RoomEvent.TrackMuted>().map { it.muted })

        room.onAppForeground()
        settle()
        assertFalse(camera.paused)
        assertFalse(pub.muted)
        assertTrue(camera.enabled)
        assertEquals(listOf(true, false), ws.sentOf("mute").map { it.getBoolean("muted") })
        assertEquals(listOf(true, false), eventsOf<RoomEvent.TrackMuted>().map { it.muted })
    }

    @Test
    fun `does not unmute on return a camera the user or the server muted`() = roomTest {
        val room = connect()
        val pub = room.localParticipant.publishCamera()
        room.localParticipant.setMuted(TrackSource.CAMERA, true)
        room.onAppBackground()
        settle()
        room.onAppForeground()
        settle()
        assertTrue("the user's mute stands", pub.muted)
        assertEquals(1, ws.sentOf("mute").size)

        room.localParticipant.setMuted(TrackSource.CAMERA, false)
        room.onAppBackground()
        settle()
        // The server mutes the camera while the app is away.
        ws.push(msg("trackMuted").put("participantSid", room.localParticipant.sid).put("trackSid", pub.sid).put("muted", true).put("by", "server"))
        settle()
        room.onAppForeground()
        settle()
        assertTrue("only the server lifts its mute", pub.muted)
    }

    @Test
    fun `a camera published while in the background starts muted`() = roomTest {
        val room = connect()
        room.onAppBackground()
        settle()
        val pub = room.localParticipant.publishCamera()
        assertTrue(capture.captured[0].paused)
        assertTrue(pub.muted)
        assertTrue(ws.sentOf("mute").single().getBoolean("muted"))
        room.onAppForeground()
        settle()
        assertFalse(pub.muted)
    }

    @Test
    fun `leaves the camera alone in the background while a foreground service runs`() = roomTest {
        foregroundService = true
        val room = connect()
        val pub = room.localParticipant.publishCamera()
        room.onAppBackground()
        settle()
        assertFalse(capture.captured[0].paused)
        assertFalse(pub.muted)
        assertTrue(ws.sentOf("mute").isEmpty())
    }

    // --- MB9 -----------------------------------------------------------------

    @Test
    fun `drops the oldest events for a slow collector and warns once`() = roomTest {
        val room = connect()
        val seen = ArrayList<RoomEvent.ParticipantJoined>()
        val collector = scope.launch { room.events.collect { if (it is RoomEvent.ParticipantJoined) seen.add(it) } }
        settle()
        // All frames are handled before the collector runs again: it falls behind by 300.
        repeat(300) { ws.push(msg("participantJoined").put("participant", wireParticipant("pa_$it", "user-$it"))) }
        settle()
        assertTrue("some were dropped", seen.size < 300)
        assertEquals("the newest are kept", "user-299", seen.last().participant.identity)
        assertEquals(1, logs.count { it.contains("room.events dropped") })

        repeat(300) { ws.push(msg("participantJoined").put("participant", wireParticipant("pb_$it", "other-$it"))) }
        settle()
        assertEquals("told once, not once per drop", 1, logs.count { it.contains("room.events dropped") })
        collector.cancel()
    }

    @Test
    fun `does not warn when the collector keeps up`() = roomTest {
        val room = connect()
        val collector = scope.launch { room.events.collect { } }
        settle()
        repeat(300) {
            ws.push(msg("participantJoined").put("participant", wireParticipant("pa_$it", "user-$it")))
            settle()
        }
        assertTrue(logs.none { it.contains("dropped") })
        collector.cancel()
    }

    // --- MB14 ----------------------------------------------------------------

    @Test
    fun `a getToken that never returns ends the room after 4401 instead of hanging`() = roomTest {
        var asked = 0
        val room = connect(options = ConnectOptions(getToken = { asked++; awaitCancellation() }))
        ws.serverClose(4401)
        advance(1_000)
        assertEquals(1, asked)
        assertEquals(RoomState.RECONNECTING, room.state.value)
        advance(TOKEN_TIMEOUT_MS)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        val d = eventsOf<RoomEvent.Disconnected>().single()
        assertEquals(DisconnectReason.UNAUTHORIZED, d.reason)
        assertEquals(PurpleumeErrorCode.TIMEOUT, d.error!!.code)
    }

    @Test
    fun `a getToken that never returns does not stop the reconnection loop`() = roomTest {
        var asked = 0
        val fresh = makeToken()
        // The original token has expired: every attempt asks for a new one. The first call hangs.
        val room = connect(makeToken(exp = 100), ConnectOptions(getToken = { if (asked++ == 0) awaitCancellation() else fresh }))
        // Virtual time 0 is before exp=100s; move past it.
        advance(200_000)
        ws.serverClose(1006)
        advance(TOKEN_TIMEOUT_MS + 30_000)
        assertTrue("asked again after the first call timed out", asked >= 2)
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals(fresh, ws.sent[0].getString("token"))
    }
}
