package com.purpleume.rtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Concurrent publishes, the events before the first collector, a `kicked`
 * whose close arrives as a network drop. Each one is the behaviour of the iOS SDK too
 * (EngineTests / GuardsTests on that side).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class O4MobileTest {

    private fun msg(type: String) = JSONObject().put("type", type)

    // --- M2 ------------------------------------------------------------------

    @Test
    fun `a second publishCamera while the first is still opening the camera is refused before it captures`() = roomTest {
        val room = connect()
        val gate = CompletableDeferred<Unit>()
        capture.cameraGate = gate
        val first = scope.async { room.localParticipant.publishCamera() }
        settle()
        assertEquals(1, capture.cameraOpens)

        val second = failure { room.localParticipant.publishCamera() }
        assertEquals(PurpleumeErrorCode.INVALID_REQUEST, second.code)
        assertTrue(second.message!!.contains("already being published"))
        assertEquals("the second call never opened the camera", 1, capture.cameraOpens)

        gate.complete(Unit)
        settle()
        val pub = first.await()
        assertEquals(TrackSource.CAMERA, pub.source)
        assertFalse(capture.captured.single().released)

        // Once published, a further call fails as before, and once unpublished a new one works.
        assertTrue(failure { room.localParticipant.publishCamera() }.message!!.contains("already published"))
        room.localParticipant.unpublish(TrackSource.CAMERA)
        capture.cameraGate = null
        room.localParticipant.publishCamera()
        assertEquals(2, capture.cameraOpens)
    }

    @Test
    fun `a publish whose capture fails gives the claim back`() = roomTest {
        val room = connect()
        capture.failure = PurpleumeException(PurpleumeErrorCode.DEVICE_IN_USE, "busy")
        assertEquals(PurpleumeErrorCode.DEVICE_IN_USE, failure { room.localParticipant.publishCamera() }.code)
        capture.failure = null
        assertEquals(TrackSource.CAMERA, room.localParticipant.publishCamera().source)
    }

    @Test
    fun `a claim is per source - the microphone publishes while the camera is opening`() = roomTest {
        val room = connect()
        val gate = CompletableDeferred<Unit>()
        capture.cameraGate = gate
        val camera = scope.async { room.localParticipant.publishCamera() }
        settle()
        assertEquals(TrackSource.MICROPHONE, room.localParticipant.publishMicrophone().source)
        gate.complete(Unit)
        settle()
        assertEquals(TrackSource.CAMERA, camera.await().source)
    }

    // --- M3 ------------------------------------------------------------------

    @Test
    fun `the first collector also gets the events since connect returned`() = roomTest {
        val room = connect()
        ws.push(msg("participantJoined").put("participant", wireParticipant("pa_x", "user-x")))
        settle()
        val seen = ArrayList<RoomEvent>()
        val first = scope.launch { room.events.collect { seen.add(it) } }
        settle()
        assertEquals(listOf("user-x"), seen.filterIsInstance<RoomEvent.ParticipantJoined>().map { it.participant.identity })

        // Later collectors see events from when they start, and the first keeps getting new ones.
        val late = ArrayList<RoomEvent>()
        val second = scope.launch { room.events.collect { late.add(it) } }
        settle()
        assertTrue(late.isEmpty())
        ws.push(msg("participantJoined").put("participant", wireParticipant("pa_y", "user-y")))
        settle()
        assertEquals(listOf("user-x", "user-y"), seen.filterIsInstance<RoomEvent.ParticipantJoined>().map { it.participant.identity })
        assertEquals(listOf("user-y"), late.filterIsInstance<RoomEvent.ParticipantJoined>().map { it.participant.identity })
        assertTrue(logs.none { it.contains("dropped") })
        first.cancel()
        second.cancel()
    }

    @Test
    fun `events held for the first collector are bounded and the loss is reported once`() = roomTest {
        val room = connect()
        for (i in 0 until 300) {
            ws.push(msg("participantJoined").put("participant", wireParticipant("pa_$i", "user-$i")))
        }
        settle()
        val seen = ArrayList<RoomEvent>()
        val job = scope.launch { room.events.collect { seen.add(it) } }
        settle()
        val joined = seen.filterIsInstance<RoomEvent.ParticipantJoined>()
        assertEquals(256, joined.size)
        assertEquals("the newest are kept", "user-299", joined.last().participant.identity)
        assertEquals(1, logs.count { it.contains("room.events dropped 44 events") })
        job.cancel()
    }

    // --- M8 ------------------------------------------------------------------

    @Test
    fun `a kicked followed by a dropped socket ends the room instead of rejoining`() = roomTest {
        val room = connect()
        ws.push(msg("kicked").put("reason", "kicked").put("message", "Removed by the host"))
        ws.serverClose(1006)
        advance(60_000)
        val d = eventsOf<RoomEvent.Disconnected>().single()
        assertEquals(DisconnectReason.KICKED, d.reason)
        assertEquals("kicked", d.error?.reason)
        assertEquals(RoomState.DISCONNECTED, room.state.value)
        assertEquals("no rejoin", 1, net.sockets.size)
    }

    @Test
    fun `the reason of a kicked picks the end of the room when the close is a drop`() = roomTest {
        val cases = listOf(
            "room_closed" to DisconnectReason.ROOM_CLOSED,
            "replaced" to DisconnectReason.REPLACED,
            "account_suspended" to DisconnectReason.FORBIDDEN,
            "moderation" to DisconnectReason.KICKED,
            "something_new" to DisconnectReason.KICKED,
        )
        for ((reason, expected) in cases) {
            val h = Harness(scope)
            val room = h.connect()
            h.ws.push(msg("kicked").put("reason", reason))
            h.ws.serverClose(1006)
            h.advance(60_000)
            assertEquals(reason, expected, h.eventsOf<RoomEvent.Disconnected>().single().reason)
            assertEquals(reason, 1, h.net.sockets.size)
            assertEquals(RoomState.DISCONNECTED, room.state.value)
        }
    }

    @Test
    fun `a drop without a kicked still resumes`() = roomTest {
        val room = connect()
        ws.serverClose(1006)
        advance(10_000)
        assertTrue(eventsOf<RoomEvent.Disconnected>().isEmpty())
        assertTrue(net.sockets.size > 1)
        assertNull(room.state.value.takeIf { it == RoomState.DISCONNECTED })
    }

    // --- M6 ------------------------------------------------------------------

    @Test
    fun `going to the background with a microphone and no foreground service is logged once`() = roomTest {
        val room = connect()
        room.localParticipant.publishMicrophone()
        repeat(2) {
            room.onAppBackground()
            settle()
            room.onAppForeground()
            settle()
        }
        assertEquals(1, logs.count { it.contains("Android may silence the microphone") })
    }

    @Test
    fun `no microphone warning while the foreground service runs`() = roomTest {
        foregroundService = true
        val room = connect()
        room.localParticipant.publishMicrophone()
        room.onAppBackground()
        settle()
        assertTrue(logs.none { it.contains("Android may silence the microphone") })
    }
}
