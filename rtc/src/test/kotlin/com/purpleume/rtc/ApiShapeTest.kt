package com.purpleume.rtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** O3 review MB20: the public option and value types can grow without breaking binary compatibility. */
class ApiShapeTest {

    @Test
    fun `option classes keep their defaults, compare by value and change through a builder`() {
        val a = CameraOptions(width = 640, height = 360)
        assertEquals(CameraOptions(width = 640, height = 360), a)
        assertEquals(a.hashCode(), CameraOptions(width = 640, height = 360).hashCode())
        val b = a.newBuilder().frameRate(15).simulcast(false).build()
        assertEquals(15, b.frameRate)
        assertFalse(b.simulcast)
        assertEquals(640, b.width)
        assertNotEquals(a, b)
        assertEquals(CameraOptions(), CameraOptions.Builder().build())
        assertEquals(PublishTrackOptions(TrackSource.SCREEN, maxBitrate = 1), PublishTrackOptions.Builder(TrackSource.SCREEN).maxBitrate(1).build())
        assertEquals(ReconnectPolicy(maxAttempts = 3), ReconnectPolicy.Builder().maxAttempts(3).build())
        assertEquals(AdaptiveStreamOptions(debounceMs = 50), AdaptiveStreamOptions().newBuilder().debounceMs(50).build())
        assertEquals(ModerationOptions(autoBlur = false), ModerationOptions.Builder().autoBlur(false).build())
        assertEquals(AudioOptions(manageAudio = false), AudioOptions.Builder().manageAudio(false).build())
        assertEquals(MicrophoneOptions(echoCancellation = false), MicrophoneOptions.Builder().echoCancellation(false).build())
        assertEquals(ScreenOptions(frameRate = 5), ScreenOptions.Builder().frameRate(5).build())
        assertTrue(a.toString().startsWith("CameraOptions(") && a.toString().contains("width=640"))
    }

    @Test
    fun `value types the SDK hands out compare by value`() {
        assertEquals(TrackLayer("q", 320, 180), TrackLayer("q", 320, 180))
        assertEquals(ConnectionInfo("wss://x", ConnectionVia.EDGE, "e1").copy(rttMs = 3.0), ConnectionInfo("wss://x", ConnectionVia.EDGE, "e1", 3.0))
        assertEquals(RoomEvent.Reconnected(true), RoomEvent.Reconnected(true))
        assertEquals(MessageSender("pa_1", "bob").toString(), "MessageSender(sid=pa_1, identity=bob)")
    }

    @Test
    fun `no public type in the recorded API is a data class`() {
        // The recorded API is checked against the build by `apiCheck`; here: it has no copy or componentN.
        val api = File("api/rtc.api").takeIf { it.exists() } ?: File("rtc/api/rtc.api")
        val text = api.readText()
        assertTrue(text.contains("com/purpleume/rtc/CameraOptions\$Builder"))
        assertFalse("a public copy() came back", Regex("""public (final )?fun copy """).containsMatchIn(text))
        assertFalse("a public componentN() came back", Regex("""fun component\d+ """).containsMatchIn(text))
    }
}
