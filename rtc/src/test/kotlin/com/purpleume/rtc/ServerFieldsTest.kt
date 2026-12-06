package com.purpleume.rtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the server sends that the SDK passes on (docs/protocol.md): `participantLeft.reason`,
 * `moderation.incidentId`, `kicked`, error codes this SDK does not know, `joined.limits` and
 * audio rooms, and whether messages can be sent without `joined.data`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerFieldsTest {

    private val ben = "pa_ben"

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun Harness.withBen(vararg tracks: JSONObject) {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", *tracks))
    }

    /** `publishScreen` without the Android Intent (the consent result is opaque to the room logic). */
    private suspend fun LocalParticipant.publishScreen0(): LocalTrackPublication = hostOf().publishScreen(Any(), ScreenOptions())

    private fun LocalParticipant.hostOf(): PublishHost {
        val f = LocalParticipant::class.java.getDeclaredField("host")
        f.isAccessible = true
        return f.get(this) as PublishHost
    }

    // --- participantLeft.reason and moderation.incidentId --------------------

    @Test
    fun `participantLeft passes its reason on, known or not`() = roomTest {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7")).put(wireParticipant("pa_cy", "user-9"))
            .put(wireParticipant("pa_di", "user-3"))
        connect()
        ws.push(msg("participantLeft").put("participantSid", ben).put("reason", "moderation"))
        ws.push(msg("participantLeft").put("participantSid", "pa_cy").put("reason", "something_new"))
        ws.push(msg("participantLeft").put("participantSid", "pa_di"))
        settle()
        val left = eventsOf<RoomEvent.ParticipantLeft>()
        assertEquals(listOf("user-7", "user-9", "user-3"), left.map { it.participant.identity })
        assertEquals(listOf("moderation", "something_new", null), left.map { it.reason })
    }

    @Test
    fun `a participant found gone on a rejoin has no reason`() = roomTest {
        withBen()
        val room = connect()
        net.acceptResume = false
        net.participants = JSONArray()
        ws.serverClose(1006)
        advance(150)
        settle()
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertNull(eventsOf<RoomEvent.ParticipantLeft>().single().reason)
    }

    @Test
    fun `moderation passes the incident id on`() = roomTest {
        withBen(wireTrack("tr_cam"))
        connect()
        settle()
        fun moderation(state: String) = msg("moderation").put("trackSid", "tr_cam").put("participantSid", ben)
            .put("state", state).put("category", "violence").put("action", "blur")
        ws.push(moderation("flagged").put("incidentId", "inc_01JCM4TE0G"))
        ws.push(moderation("clear"))
        settle()
        val seen = eventsOf<RoomEvent.Moderation>()
        assertEquals(listOf("inc_01JCM4TE0G", null), seen.map { it.incidentId })
        assertEquals(ModerationCategory.VIOLENCE, seen[0].category)
    }

    // --- kicked ----------------------------------------------------------------

    private suspend fun Harness.closedWith(code: Int, kicked: JSONObject?): RoomEvent.Disconnected {
        connect()
        kicked?.let { ws.push(msg("kicked").apply { for (k in it.keys()) put(k, it.get(k)) }) }
        ws.serverClose(code)
        advance(60_000)
        assertEquals(1, net.sockets.size)
        return eventsOf<RoomEvent.Disconnected>().single()
    }

    @Test
    fun `a kick keeps its reason and message on the disconnect error`() = roomTest {
        val d = closedWith(4000, JSONObject().put("reason", "banned").put("message", "Banned by the host"))
        assertEquals(DisconnectReason.KICKED, d.reason)
        val e = d.error!!
        assertEquals(PurpleumeErrorCode.FORBIDDEN, e.code)
        assertEquals("banned", e.reason)
        assertEquals("Banned by the host", e.message)
        assertFalse(e.retryable)
    }

    @Test
    fun `a kick by moderation without a message still says why`() = roomTest {
        val d = closedWith(4000, JSONObject().put("reason", "moderation"))
        assertEquals(DisconnectReason.KICKED, d.reason)
        assertEquals("moderation", d.error!!.reason)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, d.error!!.code)
    }

    @Test
    fun `a close 4000 without kicked is still an error`() = roomTest {
        val d = closedWith(4000, null)
        assertEquals(DisconnectReason.KICKED, d.reason)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, d.error!!.code)
        assertNull(d.error!!.reason)
    }

    @Test
    fun `a room closed for the free allowance says so on close 4403`() = roomTest {
        val d = closedWith(4403, JSONObject().put("reason", "free_allowance_exhausted").put("message", "The free allowance is used up"))
        assertEquals(DisconnectReason.FORBIDDEN, d.reason)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, d.error!!.code)
        assertEquals("free_allowance_exhausted", d.error!!.reason)
        assertEquals("The free allowance is used up", d.error!!.message)
    }

    @Test
    fun `room_closed and replaced keep the kicked notice`() = roomTest {
        val closed = closedWith(4001, JSONObject().put("reason", "room_closed").put("message", "The meeting ended"))
        assertEquals(DisconnectReason.ROOM_CLOSED, closed.reason)
        assertEquals("room_closed", closed.error!!.reason)
        assertEquals("The meeting ended", closed.error!!.message)

        val h = Harness(scope)
        val replaced = h.closedWith(4003, JSONObject().put("reason", "replaced"))
        assertEquals(DisconnectReason.REPLACED, replaced.reason)
        assertEquals("replaced", replaced.error!!.reason)

        // Without a notice nothing is made up.
        val h2 = Harness(scope)
        assertNull(h2.closedWith(4001, null).error)
    }

    // --- server error codes ----------------------------------------------------

    @Test
    fun `an error code this SDK does not know is kept in serverCode`() = roomTest {
        val unknown = fromWireError(JSONObject().put("code", "quota_frozen").put("message", "x"))
        assertEquals(PurpleumeErrorCode.UNKNOWN, unknown.code)
        assertEquals("quota_frozen", unknown.serverCode)
        val known = fromWireError(JSONObject().put("code", "token_expired").put("message", "x"))
        assertEquals(PurpleumeErrorCode.UNAUTHORIZED, known.code)
        assertEquals("token_expired", known.serverCode)
        assertNull(fromWireError(JSONObject().put("message", "x")).serverCode)
        assertNull(err(PurpleumeErrorCode.TIMEOUT, "client side").serverCode)

        net.joinError = JSONObject().put("code", "quota_frozen").put("message", "frozen") to 4403
        val e = failure { connect() }
        assertEquals(PurpleumeErrorCode.UNKNOWN, e.code)
        assertEquals("quota_frozen", e.serverCode)
        assertEquals("frozen", e.message)
    }

    @Test
    fun `a refused connect keeps the server's reason`() = roomTest {
        net.joinError = JSONObject().put("code", "forbidden").put("message", "x").put("reason", "room_resolution_mismatch") to 4403
        val e = failure { connect() }
        assertEquals(PurpleumeErrorCode.FORBIDDEN, e.code)
        assertEquals("room_resolution_mismatch", e.reason)
        assertEquals("forbidden", e.serverCode)
    }

    // --- joined.limits ---------------------------------------------------------

    @Test
    fun `room limits mirror joined limits and follow a resume and a rejoin`() = roomTest {
        val room = connect()
        assertEquals(RoomLimits(4, 50, 50, 1_500_000, 2_500_000, null, 65536), room.limits)

        net.maxResolution = "1080p"
        net.maxCameraBitrate = 4_000_000
        ws.serverClose(1006)
        advance(150)
        settle()
        assertTrue(eventsOf<RoomEvent.Reconnected>().single().resumed)
        assertEquals("1080p", room.limits.maxResolution)
        assertEquals(4_000_000, room.limits.maxCameraBitrate)

        net.acceptResume = false
        net.maxResolution = "720p"
        ws.serverClose(1006)
        advance(150)
        settle()
        assertFalse(eventsOf<RoomEvent.Reconnected>().last().resumed)
        assertEquals("720p", room.limits.maxResolution)
    }

    @Test
    fun `an audio room refuses video before capturing`() = roomTest {
        net.maxResolution = "audio"
        net.maxCameraBitrate = 0
        val room = connect()
        assertEquals("audio", room.limits.maxResolution)
        assertEquals(0, room.limits.maxCameraBitrate)

        val cam = failure { room.localParticipant.publishCamera() }
        assertEquals(PurpleumeErrorCode.FORBIDDEN, cam.code)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.localParticipant.publishScreen0() }.code)
        val mine = FakeMedia(TrackKind.VIDEO, 640, 360)
        assertEquals(
            PurpleumeErrorCode.FORBIDDEN,
            failure { room.localParticipant.hostOf().publishTrack(mine, TrackKind.VIDEO, PublishTrackOptions(TrackSource.CAMERA)) }.code,
        )
        assertTrue("nothing captured", capture.captured.isEmpty())
        assertTrue(ws.offers.isEmpty())

        // Audio is what the room is for.
        room.localParticipant.publishMicrophone()
        assertEquals(1, room.localParticipant.publications.size)
    }

    // --- canSendMessages -----------------------------------------------------

    @Test
    fun `messages can be sent only when joined offers them`() = roomTest {
        val without = connect()
        assertFalse(without.localParticipant.permissions.canSendMessages)

        val h = Harness(scope)
        h.net.data = JSONObject().put("ticket", "t").put("maxPayloadBytes", 4096)
        assertTrue(h.connect().localParticipant.permissions.canSendMessages)
        // A room left connected keeps its keepalive on the shared clock: release it.
        h.roomScope.cancel()

        val h2 = Harness(scope)
        h2.net.data = JSONObject().put("ticket", "t").put("maxPayloadBytes", 4096)
        h2.net.grants.put("message", false)
        assertFalse(h2.connect().localParticipant.permissions.canSendMessages)
        h2.roomScope.cancel()
    }
}
