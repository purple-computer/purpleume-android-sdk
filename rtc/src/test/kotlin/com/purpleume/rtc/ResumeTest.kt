package com.purpleume.rtc

import com.purpleume.rtc.internal.Cover
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Web SDK's sdk/js/test/resume.test.ts, ported: what a resumed `joined` says about our own
 * tracks (protocol sections 3.3 and 4.6), limit identifiers (section 5.3), the availability
 * rule over a fail-over (section 4.8), and pauses over two resumes in a row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResumeTest {

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun own(sid: String, source: String, muted: Boolean = false, moderation: String? = null): JSONObject =
        wireTrack(sid, if (source == "camera") "video" else "audio", source, muted, moderation ?: if (source == "camera") "clear" else "off")

    private fun tracks(vararg t: JSONObject) = JSONArray().apply { t.forEach { put(it) } }

    /** Drop the socket and let the SDK resume (first attempt: 150 ms with the fixed jitter). */
    private fun Harness.dropAndResume() {
        ws.serverClose(1006)
        advance(150)
        settle()
    }

    private fun trackStatus(trackSid: String, participantSid: String, failMode: String = "closed"): JSONObject =
        msg("trackModerationStatus").put("trackSid", trackSid).put("participantSid", participantSid)
            .put("moderation", "unavailable").put("reason", "remote_not_allowed").put("failMode", failMode)

    // --- own tracks ----------------------------------------------------------

    @Test
    fun `follows a mute and an unmute the server made during the gap`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]

        net.ownTracks = tracks(own(mic.sid, "microphone", muted = true).put("mutedBy", "server"))
        dropAndResume()
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertTrue(eventsOf<RoomEvent.Reconnected>().single().resumed)
        assertTrue(mic.muted)
        assertFalse(media.enabled)
        // Stated by the server: nothing to send back.
        assertTrue(ws.sentOf("mute").isEmpty())
        val muted = eventsOf<RoomEvent.TrackMuted>().single()
        assertSame(room.localParticipant, muted.participant)
        assertSame(mic, muted.publication)
        assertTrue(muted.muted)
        // The same events a live change makes, before `Reconnected`.
        assertTrue(events.indexOf(muted) < events.indexOfFirst { it is RoomEvent.Reconnected })

        // Still muted by the server: confirmation, not news.
        dropAndResume()
        assertEquals(1, eventsOf<RoomEvent.TrackMuted>().size)

        // The server unmuted the track while we were away again.
        net.ownTracks = tracks(own(mic.sid, "microphone"))
        dropAndResume()
        assertFalse(mic.muted)
        assertTrue(media.enabled)
        assertTrue(ws.sentOf("mute").isEmpty())
        assertEquals(listOf(true, false), eventsOf<RoomEvent.TrackMuted>().map { it.muted })
    }

    @Test
    fun `never unmutes the user - a mute the server did not get is sent again`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val media = capture.captured[0]
        room.localParticipant.setMuted(mic, true)
        events.clear()

        // The `mute` was lost with the socket: the server lists the track unmuted.
        net.ownTracks = tracks(own(mic.sid, "microphone"))
        dropAndResume()
        assertTrue(mic.muted)
        assertFalse(media.enabled)
        ws.sentOf("mute").single().let {
            assertEquals(mic.sid, it.getString("trackSid"))
            assertTrue(it.getBoolean("muted"))
        }
        assertTrue(eventsOf<RoomEvent.TrackMuted>().isEmpty())

        // The other way round: the user unmuted, the server still has the old mute. An unknown `mutedBy` is the publisher.
        room.localParticipant.setMuted(mic, false)
        net.ownTracks = tracks(own(mic.sid, "microphone", muted = true).put("mutedBy", "somebody_new"))
        dropAndResume()
        assertFalse(mic.muted)
        assertTrue(media.enabled)
        assertFalse(ws.sentOf("mute").single().getBoolean("muted"))

        // Both agree: nothing is sent.
        net.ownTracks = tracks(own(mic.sid, "microphone"))
        dropAndResume()
        assertTrue(ws.sentOf("mute").isEmpty())
    }

    @Test
    fun `keeps a server mute apart from a mute of the user that the server also holds`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        ws.push(msg("trackMuted").put("participantSid", "pa_local_1").put("trackSid", mic.sid).put("muted", true).put("by", "server"))
        settle()
        // The user muted too while the server muted the track.
        room.localParticipant.setMuted(mic, true)
        events.clear()
        // The server lifted its own mute during the gap; the publisher's is still in force there.
        net.ownTracks = tracks(own(mic.sid, "microphone", muted = true).put("mutedBy", "publisher"))
        dropAndResume()
        assertTrue(mic.muted)
        assertFalse(mic.mutedByServer)
        assertTrue(mic.mutedByPublisher)
        assertFalse(capture.captured[0].enabled)
        assertTrue(ws.sentOf("mute").isEmpty())
        // Who holds the mute changed; `muted` did not.
        assertEquals(listOf(true), eventsOf<RoomEvent.TrackMuted>().map { it.muted })
    }

    @Test
    fun `takes moderation state, action and the per-track fail mode from the entry and covers the local preview`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "open").put("processedIn", "sjc")
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val mic = room.localParticipant.publishMicrophone()
        val self = Any()
        cam.track.attachView(self)
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        events.clear()
        fun statuses() = eventsOf<RoomEvent.TrackModerationStatus>()

        // Not analysed for a reason of its own, under fail mode closed.
        net.ownTracks = tracks(
            own(cam.sid, "camera", moderation = "unavailable").put("moderationReason", "project_concurrency").put("moderationFailMode", "closed"),
            own(mic.sid, "microphone"),
            own("tr_never_heard_of", "camera", muted = true, moderation = "flagged").put("mutedBy", "server").put("moderationAction", "block"),
        )
        dropAndResume()
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(Cover.PLACEHOLDER, binder.bound[self])
        assertEquals(2, room.localParticipant.publications.size)
        assertEquals(
            listOf(RoomEvent.TrackModerationStatus(room.localParticipant, cam, TrackModerationState.UNAVAILABLE, "project_concurrency", ModerationFailMode.CLOSED)),
            statuses(),
        )
        assertTrue(eventsOf<RoomEvent.TrackMuted>().isEmpty())
        assertTrue(eventsOf<RoomEvent.ModerationStatus>().isEmpty())

        // Unchanged on the next resume: no second event. An unknown fail mode is `open`: no placeholder.
        dropAndResume()
        assertEquals(1, statuses().size)
        net.ownTracks = tracks(own(cam.sid, "camera", moderation = "unavailable").put("moderationFailMode", "ajar"))
        dropAndResume()
        assertEquals(Cover.NONE, binder.bound[self])
        assertEquals(RoomEvent.TrackModerationStatus(room.localParticipant, cam, TrackModerationState.UNAVAILABLE, null, ModerationFailMode.OPEN), statuses()[1])

        // Flagged with `block` during the gap: placeholder. With `blur`: blur.
        net.ownTracks = tracks(own(cam.sid, "camera", moderation = "flagged").put("moderationAction", "block"))
        dropAndResume()
        assertEquals(TrackModerationState.FLAGGED, cam.moderation)
        assertEquals(Cover.PLACEHOLDER, binder.bound[self])
        net.ownTracks = tracks(own(cam.sid, "camera", moderation = "flagged").put("moderationAction", "blur"))
        dropAndResume()
        assertEquals(Cover.BLUR, binder.bound[self])
        assertEquals(2, statuses().size)

        // Analysed again.
        net.ownTracks = tracks(own(cam.sid, "camera", moderation = "unavailable").put("moderationFailMode", "closed"))
        dropAndResume()
        net.ownTracks = tracks(own(cam.sid, "camera"))
        dropAndResume()
        assertEquals(TrackModerationState.CLEAR, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[self])
        assertEquals(
            listOf(
                RoomEvent.TrackModerationStatus(room.localParticipant, cam, TrackModerationState.UNAVAILABLE, null, ModerationFailMode.CLOSED),
                RoomEvent.TrackModerationStatus(room.localParticipant, cam, TrackModerationState.CLEAR, null, ModerationFailMode.OPEN),
            ),
            statuses().drop(2),
        )
    }

    @Test
    fun `forgets a per-track fail mode the entry no longer carries - the fail mode of the room applies`() = roomTest {
        val room = connect()
        val cam = room.localParticipant.publishCamera()
        val self = Any()
        cam.track.attachView(self)
        ws.push(trackStatus(cam.sid, "pa_local_1"))
        settle()
        assertEquals(Cover.PLACEHOLDER, binder.bound[self])
        events.clear()

        // The whole service went down meanwhile: unavailable without a fail mode of its own.
        net.moderation = JSONObject().put("enabled", true).put("available", false).put("failMode", "open")
        net.ownTracks = tracks(own(cam.sid, "camera", moderation = "unavailable"))
        dropAndResume()
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertEquals(Cover.NONE, binder.bound[self])
        assertTrue(eventsOf<RoomEvent.TrackModerationStatus>().isEmpty())
        assertEquals(listOf(RoomEvent.ModerationStatus(false, ModerationFailMode.OPEN, null)), eventsOf<RoomEvent.ModerationStatus>())
    }

    @Test
    fun `keeps the local state when the server predates participant tracks`() = roomTest {
        val room = connect()
        val mic = room.localParticipant.publishMicrophone()
        val cam = room.localParticipant.publishCamera()
        ws.push(msg("trackMuted").put("participantSid", "pa_local_1").put("trackSid", mic.sid).put("muted", true).put("by", "server"))
        ws.push(trackStatus(cam.sid, "pa_local_1"))
        settle()
        events.clear()
        net.ownTracks = null
        dropAndResume()
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertTrue(mic.muted)
        assertEquals(TrackModerationState.UNAVAILABLE, cam.moderation)
        assertTrue(ws.sentOf("mute").isEmpty())
        assertTrue(eventsOf<RoomEvent.TrackMuted>().isEmpty())
        assertTrue(eventsOf<RoomEvent.TrackModerationStatus>().isEmpty())
    }

    // --- limit identifiers ---------------------------------------------------

    @Test
    fun `passes the limit of a rejected entry on, known or not, and falls back for an older server`() = roomTest {
        net.participants = JSONArray().put(wireParticipant("pa_ben", "user-7", wireTrack("tr_cam")))
        val room = connect(options = ConnectOptions(autoSubscribe = false))
        net.reject["0"] = "limit_exceeded"
        net.rejectLimit["0"] = "a_limit_from_the_future"
        var e = failure { room.localParticipant.publishMicrophone() }
        assertEquals(PurpleumeErrorCode.LIMIT_EXCEEDED, e.code)
        assertEquals("a_limit_from_the_future", e.limit)

        net.reject.clear()
        net.rejectLimit.clear()
        for (mid in 0..8) net.reject["$mid"] = "limit_exceeded"
        e = failure { room.localParticipant.publishMicrophone() }
        assertEquals("publish_tracks", e.limit)

        val pub = room.remoteParticipants.getValue("user-7").publications.getValue("tr_cam")
        e = failure { pub.subscribe() }
        assertEquals("subscribe_tracks", e.limit)
        for (mid in 0..8) net.rejectLimit["$mid"] = "subscribe_tracks"
        e = failure { pub.subscribe() }
        assertEquals("subscribe_tracks", e.limit)

        assertEquals(
            listOf("a_limit_from_the_future", "publish_tracks", "subscribe_tracks", "subscribe_tracks"),
            eventsOf<RoomEvent.LimitExceeded>().map { it.limit },
        )

        // An entry refused for another reason names no limit, whatever the server sent.
        for (mid in 0..8) net.reject["$mid"] = "forbidden"
        e = failure { room.localParticipant.publishMicrophone() }
        assertEquals(PurpleumeErrorCode.FORBIDDEN, e.code)
        assertNull(e.limit)
        assertEquals(4, eventsOf<RoomEvent.LimitExceeded>().size)
    }

    @Test
    fun `a refused join carries the limit the server named`() = roomTest {
        fun refuse(code: String, close: Int, limit: String?) {
            net.joinError = JSONObject().put("code", code).put("message", "no").apply { limit?.let { put("limit", it) } } to close
        }
        refuse("limit_exceeded", 4403, "room_participants")
        var e = failure { connect() }
        assertEquals(PurpleumeErrorCode.LIMIT_EXCEEDED, e.code)
        assertEquals("room_participants", e.limit)
        refuse("limit_exceeded", 4403, "project_participants")
        assertEquals("project_participants", failure { connect() }.limit)
        refuse("limit_exceeded", 4403, "something_new")
        assertEquals("something_new", failure { connect() }.limit)
        refuse("limit_exceeded", 4403, null)
        assertNull(failure { connect() }.limit)
        refuse("region_at_capacity", 4503, "region_capacity")
        e = failure { connect(options = ConnectOptions(reconnect = ReconnectPolicy(maxAttempts = 1))) }
        assertEquals(PurpleumeErrorCode.REGION_AT_CAPACITY, e.code)
        assertEquals("region_capacity", e.limit)
        refuse("region_at_capacity", 4503, null)
        assertNull(failure { connect(options = ConnectOptions(reconnect = ReconnectPolicy(maxAttempts = 1))) }.limit)
    }

    // --- availability rule ---------------------------------------------------

    @Test
    fun `available true clears every unavailable track on a fail-over too, and the ones named again stay unavailable`() = roomTest {
        net.moderation = JSONObject().put("enabled", true).put("available", true).put("failMode", "closed").put("processedIn", "sjc")
        net.participants = JSONArray()
            .put(wireParticipant("pa_ben", "user-7", wireTrack("tr_a")))
            .put(wireParticipant("pa_cy", "user-8", wireTrack("tr_b")))
        val room = connect()
        settle()
        val a = room.remoteParticipants.getValue("user-7").publications.getValue("tr_a")
        val b = room.remoteParticipants.getValue("user-8").publications.getValue("tr_b")
        val cam = room.localParticipant.publishCamera()
        val (viewA, viewB, self) = listOf(Any(), Any(), Any())
        a.track!!.attachView(viewA)
        b.track!!.attachView(viewB)
        cam.track.attachView(self)
        ws.push(trackStatus("tr_a", "pa_ben"))
        ws.push(trackStatus("tr_b", "pa_cy"))
        ws.push(trackStatus(cam.sid, "pa_local_1"))
        settle()
        assertEquals(List(3) { TrackModerationState.UNAVAILABLE }, listOf(a.moderation, b.moderation, cam.moderation))
        assertEquals(List(3) { Cover.PLACEHOLDER }, listOf(binder.bound[viewA], binder.bound[viewB], binder.bound[self]))
        events.clear()

        // Fail-over: the service never went away, only the place of analysis moved.
        ws.push(msg("moderationStatus").put("available", true).put("failMode", "closed").put("processedIn", "ams"))
        settle()
        assertEquals(List(3) { TrackModerationState.CLEAR }, listOf(a.moderation, b.moderation, cam.moderation))
        assertEquals(List(3) { Cover.NONE }, listOf(binder.bound[viewA], binder.bound[viewB], binder.bound[self]))
        assertEquals(ModerationStatus(true, ModerationFailMode.CLOSED, "ams"), room.moderationStatus)

        // The server names what is still not analysed, right behind it.
        ws.push(trackStatus("tr_b", "pa_cy"))
        settle()
        assertEquals(
            listOf(TrackModerationState.CLEAR, TrackModerationState.UNAVAILABLE, TrackModerationState.CLEAR),
            listOf(a.moderation, b.moderation, cam.moderation),
        )
        assertEquals(listOf(Cover.NONE, Cover.PLACEHOLDER, Cover.NONE), listOf(binder.bound[viewA], binder.bound[viewB], binder.bound[self]))
        assertEquals(1, eventsOf<RoomEvent.ModerationStatus>().size)
        assertEquals(1, eventsOf<RoomEvent.TrackModerationStatus>().size)
    }

    // --- pauses over two resumes ---------------------------------------------

    @Test
    fun `still reports a pause that ended during the gap when the first resume offer was never answered`() = roomTest {
        net.participants = JSONArray().put(
            wireParticipant("pa_ben", "user-7", wireTrack("tr_a"), wireTrack("tr_b", source = "screen")),
        ).put(wireParticipant("pa_cy", "user-8", wireTrack("tr_c")))
        val room = connect()
        settle()
        val ben = room.remoteParticipants.getValue("user-7")
        val a = ben.publications.getValue("tr_a")
        val b = ben.publications.getValue("tr_b")
        val c = room.remoteParticipants.getValue("user-8").publications.getValue("tr_c")
        fun paused(mid: String, sid: String) = msg("subscriptionPaused").put("mid", mid).put("trackSid", sid).put("reason", "bandwidth")
        ws.push(paused("0", "tr_a"))
        ws.push(paused("1", "tr_b"))
        settle()
        events.clear()

        // First resume: `a` is named again, `b` is not (it resumed during the gap), `c` is news.
        // The ICE-restart offer is never answered: the socket drops again first.
        net.holdOffers = true
        dropAndResume()
        assertEquals(RoomState.CONNECTED, room.state.value)
        ws.push(paused("0", "tr_a"))
        ws.push(paused("2", "tr_c"))
        settle()
        assertEquals(1, ws.offers.size)
        assertEquals(listOf(true, false, true), listOf(a.paused, b.paused, c.paused))
        assertEquals(listOf<TrackPublication>(c), eventsOf<RoomEvent.TrackPaused>().map { it.publication })
        assertTrue("nothing is settled before an answer", eventsOf<RoomEvent.TrackResumed>().isEmpty())

        // Second resume: `a` resumed meanwhile as well; only `c` is named. This offer is answered.
        net.heldOffers.clear()
        dropAndResume()
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals(2, eventsOf<RoomEvent.Reconnected>().size)
        ws.push(paused("2", "tr_c"))
        settle()
        assertTrue(eventsOf<RoomEvent.TrackResumed>().isEmpty())
        net.answer()
        settle()
        assertEquals(listOf(false, false, true), listOf(a.paused, b.paused, c.paused))
        // `b` comes from the first resume, `a` from the second; `c` was confirmed, not announced again.
        assertEquals(setOf<TrackPublication>(a, b), eventsOf<RoomEvent.TrackResumed>().map { it.publication }.toSet())
        assertEquals(2, eventsOf<RoomEvent.TrackResumed>().size)
        assertEquals(1, eventsOf<RoomEvent.TrackPaused>().size)

        // Settled once: a later answer reports nothing again.
        net.holdOffers = false
        room.localParticipant.publishMicrophone()
        assertEquals(2, eventsOf<RoomEvent.TrackResumed>().size)
    }
}
