package com.purpleume.rtc

import com.purpleume.rtc.internal.AdaptiveSettings
import com.purpleume.rtc.internal.AdaptiveState
import com.purpleume.rtc.internal.ViewSight
import com.purpleume.rtc.internal.adaptiveState
import com.purpleume.rtc.internal.lowerQuality
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Adaptive stream, the Web SDK's scenarios (sdk/js/test/simulcast.test.ts, "adaptive stream") ported. */
@OptIn(ExperimentalCoroutinesApi::class)
class AdaptiveTest {

    private fun Harness.withThree() {
        net.participants = JSONArray()
            .put(wireParticipant("pa_7", "user-7", wireTrack("tr_a")))
            .put(wireParticipant("pa_8", "user-8", wireTrack("tr_b")))
            .put(wireParticipant("pa_9", "user-9", wireTrack("tr_c")))
    }

    private fun Room.camera(n: Int): RemoteTrackPublication = remoteParticipants.getValue("user-$n").publications.values.first()

    private fun Harness.qualities(from: Int = 0): List<Pair<String, String>> =
        ws.sentOf("subscriptionQuality").drop(from).map { it.getString("mid") to it.getString("quality") }

    private fun JSONObject.subscriptions(): List<Pair<String, String?>> {
        val subs = getJSONArray("subscriptions")
        return (0 until subs.length()).map { subs.getJSONObject(it).let { s -> s.getString("trackSid") to s.optString("quality").ifEmpty { null } } }
    }

    private fun view(name: String) = object : Any() {
        override fun toString() = name
    }

    @Test
    fun `is off by default`() = roomTest {
        withThree()
        val room = connect()
        settle()
        room.camera(7).track!!.attachView(view("e7"))
        advance(1_000)
        assertTrue(watcher.watched.isEmpty())
        assertTrue(qualities().isEmpty())
        assertEquals(1, ws.offers.size)
    }

    @Test
    fun `puts visible tracks first and asks for low quality for hidden and small views`() = roomTest {
        withThree()
        val room = connect()
        settle()
        assertEquals(listOf("tr_a" to "auto", "tr_b" to "auto", "tr_c" to "auto"), ws.offers.single().subscriptions())
        val (e7, e8, e9) = listOf(view("e7"), view("e8"), view("e9"))
        room.camera(7).track!!.attachView(e7)
        room.camera(8).track!!.attachView(e8)
        room.autoPrioritizeVisible(AdaptiveStreamOptions(debounceMs = 100))
        settle()
        // Views attached before and after are both watched.
        room.camera(9).track!!.attachView(e9)
        settle()
        assertEquals(listOf(e7, e8, e9), watcher.watched)
        assertEquals(listOf(0.1, 0.1, 0.1), watcher.ratios)
        // Nothing is assumed before the platform has reported.
        advance(1_000)
        assertTrue(qualities().isEmpty())
        assertEquals(1, ws.offers.size)

        watcher.report(e7, true, 600)
        watcher.report(e8, false, 300)
        watcher.report(e9, true, 150)
        // Debounced: nothing yet.
        advance(99)
        assertTrue(qualities().isEmpty())
        advance(1)
        assertEquals(listOf("1" to "low", "2" to "low"), qualities())
        // One offer for the new order: visible first, hidden last; the qualities are restated.
        assertEquals(2, ws.offers.size)
        assertEquals(listOf("tr_a" to "auto", "tr_c" to "low", "tr_b" to "low"), ws.offers.last().subscriptions())
        // The application's own request is untouched.
        assertEquals(VideoQuality.AUTO, room.camera(9).quality)

        // Grown to medium size: a message, no offer (the order is the same).
        watcher.report(e9, true, 400)
        advance(100)
        assertEquals(listOf("2" to "medium"), qualities(2))
        assertEquals(2, ws.offers.size)

        // On screen again, large: no cap, and back in subscription order.
        watcher.report(e8, true, 700)
        advance(100)
        assertEquals(listOf("1" to "auto"), qualities(3))
        assertEquals(listOf("tr_a", "tr_b", "tr_c"), ws.offers.last().subscriptions().map { it.first })
    }

    @Test
    fun `requests the lower of the application quality and the adaptive one, and lets priority win over visibility`() = roomTest {
        withThree()
        val room = connect()
        settle()
        val (e7, e8) = listOf(view("e7"), view("e8"))
        room.camera(7).track!!.attachView(e7)
        room.camera(8).track!!.attachView(e8)
        room.autoPrioritizeVisible(AdaptiveStreamOptions(debounceMs = 0, lowMaxHeight = 200, mediumMaxHeight = 500))
        settle()
        watcher.report(e7, true, 300)
        watcher.report(e8, false, 300)
        settle()
        assertEquals(listOf("0" to "medium", "1" to "low"), qualities())
        room.camera(7).setQuality(VideoQuality.LOW)
        assertEquals(listOf("0" to "low"), qualities(2))
        // Raising the application's cap does not go above what the size calls for.
        room.camera(7).setQuality(VideoQuality.HIGH)
        assertEquals(listOf("0" to "medium"), qualities(3))

        // A hidden track the application marked important still goes first.
        room.camera(8).setPriority(1)
        settle()
        assertEquals(listOf("tr_b", "tr_a", "tr_c"), ws.offers.last().subscriptions().map { it.first })
    }

    @Test
    fun `uses the tallest visible view of a track and follows resizes`() = roomTest {
        withThree()
        val room = connect()
        settle()
        val (thumb, stage) = listOf(view("thumb"), view("stage"))
        val track = room.camera(7).track!!
        track.attachView(thumb)
        track.attachView(stage)
        room.autoPrioritizeVisible(AdaptiveStreamOptions(debounceMs = 0))
        settle()
        assertEquals(listOf(thumb, stage), watcher.watched)
        watcher.report(thumb, true, 100)
        watcher.report(stage, true, 800)
        settle()
        assertTrue(qualities().isEmpty())
        // The stage scrolls away: only the thumbnail is left.
        watcher.report(stage, false, 800)
        settle()
        assertEquals(listOf("0" to "low"), qualities())
        // The thumbnail is enlarged.
        watcher.report(thumb, true, 300)
        settle()
        assertEquals(listOf("0" to "medium"), qualities(1))
        watcher.report(thumb, true, 900)
        settle()
        assertEquals(listOf("0" to "auto"), qualities(2))
        // A visible view whose size is not known asks for everything.
        watcher.report(thumb, true, 100)
        settle()
        watcher.report(stage, true, null)
        settle()
        assertEquals(listOf("0" to "low", "0" to "auto"), qualities(3))
    }

    @Test
    fun `lets go of detached views and undoes everything when stopped`() = roomTest {
        withThree()
        val room = connect()
        settle()
        val (e7, e8) = listOf(view("e7"), view("e8"))
        room.camera(7).track!!.attachView(e7)
        room.camera(8).track!!.attachView(e8)
        val stop = room.autoPrioritizeVisible(AdaptiveStreamOptions(debounceMs = 0))
        settle()
        watcher.report(e7, false, 100)
        watcher.report(e8, false, 100)
        settle()
        assertEquals(listOf("0" to "low", "1" to "low"), qualities())

        // Detached: the track has no view left, so adaptive stream has no say.
        room.camera(7).track!!.detachView(null)
        settle()
        assertEquals(listOf(e8), watcher.watched)
        assertEquals(listOf("0" to "auto"), qualities(2))

        // Unsubscribing detaches, which stops the watching.
        room.camera(8).unsubscribe()
        settle()
        assertTrue(watcher.watched.isEmpty())
        room.camera(8).subscribe()
        settle()
        val e8b = view("e8b")
        room.camera(8).track!!.attachView(e8b)
        settle()
        watcher.report(e8b, false, 100)
        settle()
        assertEquals("low", ws.sentOf("subscriptionQuality").last().getString("quality"))
        val before = ws.sentOf("subscriptionQuality").size

        stop.close()
        settle()
        assertTrue(watcher.watched.isEmpty())
        assertEquals(listOf("auto"), qualities(before).map { it.second })
        assertTrue(ws.offers.last().subscriptions().all { it.second == "auto" })
        // Closing twice, or after it was replaced, does nothing.
        stop.close()
        settle()
        assertEquals(before + 1, ws.sentOf("subscriptionQuality").size)

        // Calling it again replaces the previous run; disconnecting stops the last one.
        room.autoPrioritizeVisible()
        room.autoPrioritizeVisible(AdaptiveStreamOptions(debounceMs = 0))
        settle()
        assertEquals(listOf(e8b), watcher.watched)
        room.disconnect()
        settle()
        assertTrue(watcher.watched.isEmpty())
    }

    @Test
    fun `can be switched on with the adaptiveStream connect option`() = roomTest {
        withThree()
        val room = connect(options = ConnectOptions(logLevel = LogLevel.DEBUG, adaptiveStream = AdaptiveStreamOptions(debounceMs = 0)))
        settle()
        val el = view("el")
        room.camera(7).track!!.attachView(el)
        // Local previews are not watched.
        val cam = room.localParticipant.publishCamera()
        cam.track.attachView(view("self"))
        settle()
        assertEquals(listOf(el), watcher.watched)
        watcher.report(el, true, 120)
        settle()
        assertEquals(listOf("0" to "low"), qualities())
    }

    @Test
    fun `decides like the Web SDK`() {
        val s = AdaptiveSettings(AdaptiveStreamOptions())
        assertNull(adaptiveState(emptyList(), s))
        assertEquals(AdaptiveState(false, VideoQuality.LOW), adaptiveState(listOf(ViewSight(false, 1080)), s))
        assertEquals(AdaptiveState(true, VideoQuality.LOW), adaptiveState(listOf(ViewSight(true, 240), ViewSight(false, 1080)), s))
        assertEquals(AdaptiveState(true, VideoQuality.MEDIUM), adaptiveState(listOf(ViewSight(true, 241)), s))
        assertEquals(AdaptiveState(true, VideoQuality.AUTO), adaptiveState(listOf(ViewSight(true, 481)), s))
        assertEquals(AdaptiveState(true, VideoQuality.AUTO), adaptiveState(listOf(ViewSight(true, 100), ViewSight(true, null)), s))

        // Out-of-range options fall back to the defaults; medium is never below low.
        val odd = AdaptiveSettings(AdaptiveStreamOptions(lowMaxHeight = 0, mediumMaxHeight = 100, visibleRatio = 7.0, debounceMs = -1))
        assertEquals(240, odd.lowMax)
        assertEquals(240, odd.mediumMax)
        assertEquals(1.0, odd.visibleRatio, 0.0)
        assertEquals(200L, odd.debounceMs)
        assertEquals(0.1, AdaptiveSettings(AdaptiveStreamOptions(visibleRatio = Double.NaN)).visibleRatio, 0.0)

        assertEquals(VideoQuality.LOW, lowerQuality(VideoQuality.AUTO, VideoQuality.LOW))
        assertEquals(VideoQuality.HIGH, lowerQuality(VideoQuality.HIGH, VideoQuality.AUTO))
        assertEquals(VideoQuality.MEDIUM, lowerQuality(VideoQuality.MEDIUM, VideoQuality.HIGH))
    }
}
