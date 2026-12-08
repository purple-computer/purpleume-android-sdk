package com.purpleume.rtc

import com.purpleume.rtc.internal.Cover
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Paused moderation (protocol section 4.8 "Paused moderation"): the account's moderation stops
 * and starts again; a paused track flows unanalysed, without blur or placeholder.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ModerationPauseTest {

    private fun msg(type: String) = JSONObject().put("type", type)

    private val ben = "pa_ben"

    /** 2027-01-07T00:00:00Z */
    private val jan7 = 1_799_280_000_000L

    private fun paused(trackSid: String, participantSid: String, reason: String = "quota", resumesAt: String? = "2027-01-07T00:00:00Z"): JSONObject =
        msg("moderation").put("trackSid", trackSid).put("participantSid", participantSid).put("state", "paused").put("reason", reason)
            .apply { if (resumesAt != null) put("resumesAt", resumesAt) }

    private fun resumed(trackSid: String, participantSid: String): JSONObject =
        msg("moderation").put("trackSid", trackSid).put("participantSid", participantSid).put("state", "resumed")

    private fun pausedTrack(sid: String, reason: String = "quota", resumesAt: String? = "2027-01-07T00:00:00Z"): JSONObject =
        wireTrack(sid, moderation = "paused").put(
            "moderationPause",
            JSONObject().put("reason", reason).apply { if (resumesAt != null) put("resumesAt", resumesAt) },
        )

    @Test
    fun `paused raises the event with reason and resumesAt, and resumed clears it`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", wireTrack("tr_cam")))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)

        ws.push(paused("tr_cam", ben))
        settle()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        // No blur, no placeholder (with fail mode closed the server holds the video back).
        assertEquals(Cover.NONE, binder.bound[view])
        val e = eventsOf<RoomEvent.Moderation>().single()
        assertSame(cam, e.publication)
        assertEquals(ModerationState.PAUSED, e.state)
        assertEquals("quota", e.reason)
        assertEquals(jan7, e.resumesAt)
        assertNull(e.category)
        assertNull(e.action)
        assertNull(e.incidentId)
        events.clear()

        ws.push(resumed("tr_cam", ben))
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertNull(cam.moderationPause)
        assertEquals(Cover.NONE, binder.bound[view])
        val r = eventsOf<RoomEvent.Moderation>().single()
        assertEquals(ModerationState.RESUMED, r.state)
        assertNull(r.reason)
        assertNull(r.resumesAt)
        assertNull(r.category)
        assertNull(r.action)
    }

    @Test
    fun `an unknown reason is passed on and a pause without a date has none`() = roomTest {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", wireTrack("tr_cam")))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        ws.push(paused("tr_cam", ben, reason = "something_new", resumesAt = null))
        settle()
        assertEquals(ModerationPause("something_new", null), cam.moderationPause)
        val e = eventsOf<RoomEvent.Moderation>().single()
        assertEquals("something_new", e.reason)
        assertNull(e.resumesAt)
    }

    @Test
    fun `a paused track lifts the placeholder of its own fail mode`() = roomTest {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", wireTrack("tr_cam")))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        ws.push(
            msg("trackModerationStatus").put("trackSid", "tr_cam").put("participantSid", ben)
                .put("moderation", "unavailable").put("reason", "remote_not_allowed").put("failMode", "closed"),
        )
        settle()
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
        ws.push(paused("tr_cam", ben, reason = "review", resumesAt = null))
        settle()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
        // A `trackModerationStatus` replaces the pause.
        ws.push(
            msg("trackModerationStatus").put("trackSid", "tr_cam").put("participantSid", ben)
                .put("moderation", "unavailable").put("reason", "remote_not_allowed").put("failMode", "closed"),
        )
        settle()
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertNull(cam.moderationPause)
        assertEquals(Cover.PLACEHOLDER, binder.bound[view])
    }

    @Test
    fun `joined and trackPublished carry the pause, with no cover and no event`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", pausedTrack("tr_cam")))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        assertEquals(Cover.NONE, cam.track!!.currentCover)

        ws.push(msg("trackPublished").put("participantSid", ben).put("track", pausedTrack("tr_scr", reason = "review", resumesAt = null).put("source", "screen")))
        settle()
        val scr = p.publications.getValue("tr_scr")
        assertEquals(TrackModerationState.PAUSED, scr.moderation)
        assertEquals(ModerationPause("review", null), scr.moderationPause)
        assertEquals(Cover.NONE, scr.track!!.currentCover)
        assertTrue(eventsOf<RoomEvent.Moderation>().isEmpty())
    }

    @Test
    fun `moderationStatus leaves a paused track paused`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed")
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", pausedTrack("tr_cam"), wireTrack("tr_b", source = "screen")))
        val room = connect()
        settle()
        val p = room.remoteParticipants.getValue("user-7")
        val cam = p.publications.getValue("tr_cam")
        val other = p.publications.getValue("tr_b")
        val view = Any()
        cam.track!!.attachView(view)

        ws.push(msg("moderationStatus").put("available", false).put("failMode", "closed"))
        settle()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        assertEquals(Cover.NONE, binder.bound[view])
        assertEquals(TrackModerationState.UNAVAILABLE, other.moderation)

        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed"))
        settle()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        assertEquals(TrackModerationState.CLEAR, other.moderation)
    }

    @Test
    fun `an unknown state is still ignored and flagged and clear are unchanged`() = roomTest {
        net.participants = JSONArray().put(wireParticipant(ben, "user-7", wireTrack("tr_cam")))
        val room = connect()
        settle()
        val cam = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        val view = Any()
        cam.track!!.attachView(view)
        ws.push(msg("moderation").put("trackSid", "tr_cam").put("participantSid", ben).put("state", "brand_new").put("reason", "quota"))
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertNull(cam.moderationPause)
        assertTrue(eventsOf<RoomEvent.Moderation>().isEmpty())

        // A pause, then a flag after the resume: the flag behaves as always.
        ws.push(paused("tr_cam", ben))
        ws.push(resumed("tr_cam", ben))
        ws.push(
            msg("moderation").put("trackSid", "tr_cam").put("participantSid", ben).put("state", "flagged")
                .put("category", "sexual").put("action", "blur").put("incidentId", "inc_1"),
        )
        settle()
        assertEquals(TrackModerationState.FLAGGED, cam.moderation)
        assertEquals(Cover.BLUR, binder.bound[view])
        val flag = eventsOf<RoomEvent.Moderation>().last()
        assertEquals(ModerationCategory.SEXUAL, flag.category)
        assertEquals(ModerationAction.BLUR, flag.action)
        assertEquals("inc_1", flag.incidentId)
        assertNull(flag.reason)
        assertNull(flag.resumesAt)

        // A flag in force when a `resumed` comes stays.
        ws.push(resumed("tr_cam", ben))
        settle()
        assertEquals(TrackModerationState.FLAGGED, cam.moderation)
        assertEquals(Cover.BLUR, binder.bound[view])

        ws.push(
            msg("moderation").put("trackSid", "tr_cam").put("participantSid", ben).put("state", "clear")
                .put("category", "sexual").put("action", "blur"),
        )
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[view])
        assertEquals(ModerationState.CLEAR, eventsOf<RoomEvent.Moderation>().last().state)
    }

    @Test
    fun `a pause of our own track before the answer names it is applied and told with the answer`() = roomTest {
        val room = connect()
        net.holdOffers = true
        val publishing = scope.async { room.localParticipant.publishCamera() }
        settle()
        ws.push(paused("tr_s1_m0", room.localParticipant.sid))
        settle()
        assertTrue(eventsOf<RoomEvent.Moderation>().isEmpty())
        net.answer()
        settle()
        val cam = publishing.await()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        val e = eventsOf<RoomEvent.Moderation>().single()
        assertSame(room.localParticipant, e.participant)
        assertSame(cam, e.publication)
        assertEquals(ModerationState.PAUSED, e.state)
    }

    @Test
    fun `a pause that began during the gap is told after a resume of our own track`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        events.clear()
        net.ownTracks = JSONArray().put(pausedTrack(cam.sid))
        ws.serverClose(1006)
        advance(150)
        settle()
        assertEquals(TrackModerationState.PAUSED, cam.moderation)
        assertEquals(ModerationPause("quota", jan7), cam.moderationPause)
        assertEquals(ModerationState.PAUSED, eventsOf<RoomEvent.Moderation>().single().state)
        events.clear()

        net.ownTracks = JSONArray().put(wireTrack(cam.sid))
        ws.serverClose(1006)
        advance(150)
        settle()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertNull(cam.moderationPause)
        assertEquals(ModerationState.RESUMED, eventsOf<RoomEvent.Moderation>().single().state)
    }

    @Test
    fun `rfc3339 times with fractions and offsets`() {
        assertEquals(jan7, rfc3339Millis("2027-01-07T00:00:00Z"))
        assertEquals(jan7 + 123, rfc3339Millis("2027-01-07T00:00:00.123456Z"))
        assertEquals(jan7, rfc3339Millis("2027-01-07T09:00:00+09:00"))
        assertEquals(jan7, rfc3339Millis("2027-01-06T19:00:00-05:00"))
        assertNull(rfc3339Millis("2027-13-07T00:00:00Z"))
        assertNull(rfc3339Millis("tomorrow"))
        assertNull(rfc3339Millis(null))
    }
}
