package com.purpleume.rtc

import com.purpleume.rtc.internal.Cover
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The user's mute and the server's are kept apart, as in the Web SDK (sdk/js/test/room.test.ts and
 * resume.test.ts), and a track the project's settings stop moderating reports `OFF`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerMuteTest {

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun Harness.serverMute(room: Room, trackSid: String, muted: Boolean) {
        ws.push(msg("trackMuted").put("participantSid", room.localParticipant.sid).put("trackSid", trackSid).put("muted", muted).put("by", "server"))
        settle()
    }

    private fun Harness.dropAndResume() {
        ws.serverClose(1006)
        advance(150)
        settle()
    }

    private fun own(sid: String, source: String, muted: Boolean = false): JSONObject =
        wireTrack(sid, if (source == "camera") "video" else "audio", source, muted, if (source == "camera") "clear" else "off")

    // --- mute ----------------------------------------------------------------

    @Test
    fun `keeps the user muted when the server lifts its mute, if the user muted meanwhile`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]
        serverMute(room, mic.sid, true)
        events.clear()

        // Muting is the user's to say even while the server mutes the track: the server takes it as the publisher's.
        room.localParticipant.setMuted(mic, true)
        ws.sentOf("mute").single().let {
            assertEquals(mic.sid, it.getString("trackSid"))
            assertTrue(it.getBoolean("muted"))
        }
        assertTrue(mic.muted)
        assertTrue(mic.mutedByPublisher)
        assertTrue(mic.mutedByServer)
        // Same `muted`, but who holds it changed.
        assertEquals(listOf(true), eventsOf<RoomEvent.TrackMuted>().map { it.muted })

        // The server lifts its mute; the publisher's still stands, so it states `muted: true`.
        serverMute(room, mic.sid, true)
        assertFalse(mic.mutedByServer)
        assertTrue(mic.mutedByPublisher)
        assertTrue(mic.muted)
        assertFalse(media.enabled)
        assertEquals(1, ws.sentOf("mute").size)

        // A second server mute is a mute again, not a lift.
        serverMute(room, mic.sid, true)
        assertTrue(mic.mutedByServer)
        serverMute(room, mic.sid, true)
        assertFalse(mic.mutedByServer)

        // Only the user unmutes it.
        room.localParticipant.setMuted(mic, false)
        assertFalse(ws.sentOf("mute").last().getBoolean("muted"))
        assertFalse(mic.muted)
        assertTrue(media.enabled)
    }

    @Test
    fun `keeps the user muted when the lift crosses the user mute on the way`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]
        serverMute(room, mic.sid, true)
        room.localParticipant.setMuted(mic, true)
        // The server lifted its mute before it read our `mute`: it states `muted: false`.
        serverMute(room, mic.sid, false)
        assertFalse(mic.mutedByServer)
        assertTrue(mic.muted)
        assertFalse(media.enabled)
    }

    @Test
    fun `takes the mute back when the server mutes the track while an unmute is on its way`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]
        room.localParticipant.setMuted(mic, true)
        room.localParticipant.setMuted(mic, false)
        val id = ws.sentOf("mute").last().getInt("id")
        // The REST mute came first; the unmute is then refused.
        serverMute(room, mic.sid, true)
        ws.push(msg("error").put("replyTo", id).put("code", "forbidden").put("message", "track was muted by the server").put("fatal", false))
        settle()
        assertTrue(mic.muted)
        assertTrue(mic.mutedByServer)
        // The server still holds the publisher's mute: so does the SDK.
        assertTrue(mic.mutedByPublisher)
        assertFalse(media.enabled)

        // So the lift says `muted: true`, and the track stays muted until the user unmutes it.
        serverMute(room, mic.sid, true)
        assertFalse(mic.mutedByServer)
        assertTrue(mic.muted)
        assertEquals(2, ws.sentOf("mute").size)
    }

    @Test
    fun `applies a server mute of a new publication that arrives before its answer`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val publishing = scope.async { room.localParticipant.publishMicrophone() }
        settle()
        // The server tells the publisher of a muted source right after the answer; the SDK may
        // still be applying the answer then.
        serverMute(room, "tr_s1_m0", true)
        net.answer()
        settle()
        val mic = publishing.await()
        assertEquals("tr_s1_m0", mic.sid)
        assertTrue(mic.muted)
        assertTrue(mic.mutedByServer)
        assertFalse(mic.mutedByPublisher)
        assertFalse(capture.captured[0].enabled)
        // Known before `TrackPublished`: no event of its own.
        assertTrue(eventsOf<RoomEvent.TrackMuted>().isEmpty())
        // Not a lift of anything: it is the first word on this track.
        assertTrue(ws.sentOf("mute").isEmpty())
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.localParticipant.setMuted(mic, false) }.code)
    }

    @Test
    fun `does not turn a server mute into a mute of the user over a fresh rejoin`() = roomTest {
        val room = connect()
        val lp = room.localParticipant
        val cam = lp.publishCamera()
        val mic = lp.publishMicrophone()
        val camMedia = capture.captured[0]
        val micMedia = capture.captured[1]
        // The server muted both; the user muted the camera too.
        serverMute(room, cam.sid, true)
        serverMute(room, mic.sid, true)
        lp.setMuted(cam, true)

        net.acceptResume = false
        dropAndResume()
        assertEquals(RoomState.CONNECTED, room.state.value)
        val cam2 = lp.getPublication(TrackSource.CAMERA)!!
        val mic2 = lp.getPublication(TrackSource.MICROPHONE)!!
        assertNotEquals(cam.sid, cam2.sid)
        // The new session holds no server mute: only the user's own is sent again.
        ws.sentOf("mute").single().let {
            assertEquals(cam2.sid, it.getString("trackSid"))
            assertTrue(it.getBoolean("muted"))
        }
        assertTrue(cam2.muted)
        assertTrue(cam2.mutedByPublisher)
        assertFalse(cam2.mutedByServer)
        assertFalse(camMedia.enabled)
        assertFalse(mic2.muted)
        assertFalse(mic2.mutedByServer)
        assertTrue(micMedia.enabled)

        // A server that carries the mute over tells the new publication: it is the server's again.
        serverMute(room, mic2.sid, true)
        assertTrue(mic2.mutedByServer)
        assertFalse(micMedia.enabled)
        serverMute(room, mic2.sid, false)
        assertTrue(micMedia.enabled)
        assertEquals(1, ws.sentOf("mute").size)
    }

    @Test
    fun `says the mute of the user again when the server still mutes the track after a resume`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]
        serverMute(room, mic.sid, true)
        room.localParticipant.setMuted(mic, true)
        // That `mute` may have been lost with the socket.
        net.ownTracks = JSONArray().put(own(mic.sid, "microphone", muted = true).put("mutedBy", "server"))
        dropAndResume()
        assertTrue(mic.mutedByServer)
        assertTrue(mic.mutedByPublisher)
        // The server takes the publisher's mute while it mutes the track: so the lift leaves it muted.
        ws.sentOf("mute").single().let {
            assertEquals(mic.sid, it.getString("trackSid"))
            assertTrue(it.getBoolean("muted"))
        }
        serverMute(room, mic.sid, true)
        assertFalse(mic.mutedByServer)
        assertTrue(mic.muted)
        assertFalse(media.enabled)
    }

    @Test
    fun `back from the background under a server mute, the camera is unmuted when the server lifts its mute`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val media = capture.captured[0]
        room.onAppBackground()
        settle()
        assertTrue(cam.mutedByPublisher)
        // The server mutes the camera while the app is away; the SDK's background mute is
        // already with the server.
        serverMute(room, cam.sid, true)
        room.onAppForeground()
        settle()
        assertFalse(cam.mutedByPublisher)
        assertTrue(cam.mutedByServer)
        assertTrue(cam.muted)
        assertFalse(media.enabled)
        // An unmute would be refused now: nothing is sent.
        assertEquals(listOf(true), ws.sentOf("mute").map { it.getBoolean("muted") })

        // The lift says `muted: true` (the server still holds the background mute): the SDK takes it back.
        serverMute(room, cam.sid, true)
        assertFalse(cam.muted)
        assertTrue(media.enabled)
        assertEquals(listOf(true, false), ws.sentOf("mute").map { it.getBoolean("muted") })
    }

    // --- moderation "off" ----------------------------------------------------

    private fun trackStatus(trackSid: String, participantSid: String, moderation: String): JSONObject =
        msg("trackModerationStatus").put("trackSid", trackSid).put("participantSid", participantSid)
            .put("moderation", moderation).put("failMode", "closed")

    @Test
    fun `a track the settings no longer moderate is OFF and uncovered`() = roomTest {
        net.participants = JSONArray().put(wireParticipant("pa_ben", "user-7", wireTrack("tr_cam", moderation = "unavailable")))
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])

        ws.push(trackStatus("tr_cam", "pa_ben", "off"))
        settle()
        assertEquals(TrackModerationState.OFF, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
        val e = eventsOf<RoomEvent.TrackModerationStatus>().single()
        assertSame(cam, e.publication)
        assertEquals(TrackModerationState.OFF, e.moderation)

        // An outage and the recovery leave it off.
        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed"))
        settle()
        assertEquals(TrackModerationState.OFF, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
    }

    @Test
    fun `a blurred track whose moderation is turned off shows again`() = roomTest {
        net.participants = JSONArray().put(wireParticipant("pa_ben", "user-7", wireTrack("tr_cam")))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        ws.push(
            msg("moderation").put("trackSid", "tr_cam").put("participantSid", "pa_ben").put("state", "flagged")
                .put("category", "sexual").put("action", "blur").put("incidentId", "inc_1"),
        )
        settle()
        assertEquals(Cover.BLUR, binder.bound[view])
        // The flag is lifted first, then the track is no longer moderated.
        ws.push(msg("moderation").put("trackSid", "tr_cam").put("participantSid", "pa_ben").put("state", "clear"))
        ws.push(trackStatus("tr_cam", "pa_ben", "off"))
        settle()
        assertEquals(TrackModerationState.OFF, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
    }

    @Test
    fun `OFF for a track of our own before the answer names it is applied with the answer`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val publishing = scope.async { room.localParticipant.publishCamera() }
        settle()
        ws.push(trackStatus("tr_s1_m0", room.localParticipant.sid, "off"))
        settle()
        net.answer()
        settle()
        val cam = publishing.await()
        assertEquals(TrackModerationState.OFF, cam.moderation)
        val self = Any()
        cam.track.attachView(self)
        assertEquals(Cover.NONE, binder.bound[self])
    }
}
