package com.purpleume.rtc

import com.purpleume.rtc.internal.SCREEN_MAX_PIXELS
import com.purpleume.rtc.internal.screenEncodings
import com.purpleume.rtc.internal.screenShareSize
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * O3 KU7: the server (internal/sfu/roomclass.go, screenPixels times classSlack 1.5) does not
 * forward a screen share larger than the room's class allows for screens, so the SDK sends it
 * scaled down. These values must stay the same as the server's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScreenScaleTest {

    private fun LocalParticipant.hostOf(): PublishHost {
        val f = LocalParticipant::class.java.getDeclaredField("host")
        f.isAccessible = true
        return f.get(this) as PublishHost
    }

    @Test
    fun `the rule is the server's - one class step above the room, times 1_5`() {
        assertEquals(
            mapOf("720p" to 5_529_600L, "1080p" to 12_441_600L, "2160p" to 49_766_400L),
            SCREEN_MAX_PIXELS,
        )
    }

    @Test
    fun `a screen that is too large is scaled keeping its proportions`() {
        // A 4K screen in a 720p room, and on its side.
        assertEquals(3134 to 1762, screenShareSize(3840, 2160, "720p"))
        assertEquals(1762 to 3134, screenShareSize(2160, 3840, "720p"))
        val big = screenShareSize(7680, 4320, "1080p")!!
        assertTrue(big.first.toLong() * big.second <= SCREEN_MAX_PIXELS.getValue("1080p"))
        assertEquals(0, big.first % 2)
        assertEquals(0, big.second % 2)
        // The encoder's factor sends at most that size.
        val scale = screenEncodings(3840, 2160, null, "720p").single().scaleDownBy
        assertTrue((3840 / scale).toInt() <= 3134 && (2160 / scale).toInt() <= 1762)
    }

    @Test
    fun `what fits, an unknown size and an unknown class are left alone`() {
        assertNull(screenShareSize(2880, 1800, "720p"))
        assertNull(screenShareSize(3840, 2160, "1080p"))
        assertNull(screenShareSize(7680, 4320, "2160p"))
        assertNull(screenShareSize(0, 0, "720p"))
        assertNull(screenShareSize(3840, 2160, null))
        assertNull(screenShareSize(3840, 2160, "4320p"))
        assertNull(screenShareSize(3840, 2160, "audio"))
        assertEquals(1.0, screenEncodings(2880, 1800, 2_000_000, "720p").single().scaleDownBy, 0.0)
    }

    @Test
    fun `a 4K screen track is sent scaled down in a 720p room, as it is in a 1080p room`() = roomTest {
        net.maxResolution = "720p"
        val room = connect()
        val host = room.localParticipant.hostOf()
        host.publishTrack(FakeMedia(TrackKind.VIDEO, 3840, 2160), TrackKind.VIDEO, PublishTrackOptions(TrackSource.SCREEN))
        val e = pc.transceivers.last().encodings.single()
        assertEquals(2160.0 / 1762, e.scaleDownBy, 1e-12)
        // The SDK's own capture (long side at most 1920) fits every class.
        room.localParticipant.unpublish(TrackSource.SCREEN)
        host.publishScreen(Any(), ScreenOptions())
        assertEquals(1.0, pc.transceivers.last().bitrates.single().scaleDownBy, 0.0)
        // A camera track is never scaled for the screen rule.
        host.publishTrack(FakeMedia(TrackKind.VIDEO, 3840, 2160), TrackKind.VIDEO, PublishTrackOptions(TrackSource.CAMERA))
        assertEquals(1.0, pc.transceivers.last().bitrates.single().scaleDownBy, 0.0)
    }

    @Test
    fun `a 1080p room and a server without maxResolution send a 4K screen as it is`() = roomTest {
        net.maxResolution = "1080p"
        var room = connect()
        room.localParticipant.hostOf().publishTrack(FakeMedia(TrackKind.VIDEO, 3840, 2160), TrackKind.VIDEO, PublishTrackOptions(TrackSource.SCREEN))
        assertEquals(1.0, pc.transceivers.last().encodings.single().scaleDownBy, 0.0)
        room.disconnect()

        net.maxResolution = null
        room = connect()
        room.localParticipant.hostOf().publishTrack(FakeMedia(TrackKind.VIDEO, 3840, 2160), TrackKind.VIDEO, PublishTrackOptions(TrackSource.SCREEN))
        assertEquals(1.0, pc.transceivers.last().encodings.single().scaleDownBy, 0.0)
    }
}
