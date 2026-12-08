package com.purpleume.rtc

import com.purpleume.rtc.internal.EdgeChooser
import com.purpleume.rtc.internal.PlacedEdge
import com.purpleume.rtc.internal.placementWeight
import com.purpleume.rtc.internal.rankEdges
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Room placement inside a location: the same rendezvous weight and
 * order as every other SDK, checked against the shared vectors.
 */
class PlacementTest {
    private fun vectorBytes(): ByteArray =
        requireNotNull(javaClass.classLoader?.getResourceAsStream(VECTORS)) { "test resource $VECTORS is missing" }.use { it.readBytes() }

    private fun vectors() = JSONObject(String(vectorBytes(), Charsets.UTF_8))

    @Test
    fun `weights match the vectors`() {
        val weights = vectors().getJSONArray("weights")
        assertTrue(weights.length() > 0)
        for (i in 0 until weights.length()) {
            val v = weights.getJSONObject(i)
            val room = v.getString("room")
            val edge = v.getString("edge")
            assertEquals("weight($room, $edge)", v.getLong("weight"), placementWeight(room, edge))
        }
    }

    @Test
    fun `orders match the vectors`() {
        val orders = vectors().getJSONArray("orders")
        assertTrue(orders.length() > 0)
        for (i in 0 until orders.length()) {
            val v = orders.getJSONObject(i)
            val room = v.getString("room")
            val raw = v.getJSONArray("edges")
            val edges = (0 until raw.length()).map {
                val e = raw.getJSONObject(it)
                PlacedEdge(e.getString("id"), e.optString("pop", ""), e.getDouble("score"))
            }
            val want = v.getJSONArray("order").let { o -> (0 until o.length()).map { o.getString(it) } }
            assertEquals("order #$i (room \"$room\")", want, rankEdges(edges, room).map { edges[it].id })
        }
    }

    @Test
    fun `the vectors equal their source`() {
        // The resource is a copy. When the main repository is around, it must not have drifted.
        val source = File(System.getProperty("user.dir"), "../../go/testdata/$VECTORS").canonicalFile
        assumeTrue("$source not found", source.isFile)
        assertArrayEquals("src/test/resources/$VECTORS differs from $source: copy it again", source.readBytes(), vectorBytes())
    }

    @Test
    fun `the region list carries the location of each edge`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setBody(
                    """{"data":[{"id":"global","status":"available","pingUrl":"https://sjc.rtc.purpleume.com/ping","moderation":{"mode":"local"},"edges":[
                    {"id":"nrt1","pop":"nrt","rtcUrl":"wss://nrt1.rtc.purpleume.com/rtc","pingUrl":"https://nrt1.rtc.purpleume.com/ping"},
                    {"id":"nrt2","pop":"","rtcUrl":"wss://nrt2.rtc.purpleume.com/rtc","pingUrl":"https://nrt2.rtc.purpleume.com/ping"},
                    {"id":"sin1","rtcUrl":"wss://sin1.rtc.purpleume.com/rtc","pingUrl":"https://sin1.rtc.purpleume.com/ping"}]}]}""",
                ),
            )
            val edges = listRegionsWith(OkHttpClient(), server.url("/").toString()).single().edges
            assertEquals("nrt", edges[0].pop)
            // Empty or missing (an older server): no location, the edge is a location of its own.
            assertNull(edges[1].pop)
            assertNull(edges[2].pop)
            assertEquals(EdgeInfo("sin1", "sin1", "wss://sin1.rtc.purpleume.com/rtc", "https://sin1.rtc.purpleume.com/ping"), edges[2])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the chooser keeps the measurements and orders them for each room`() = runTest {
        fun url(id: String) = "wss://$id.rtc.purpleume.com/rtc?v=1"
        fun ping(id: String) = "https://$id.rtc.purpleume.com/ping"
        val rtt = mapOf("nrt1" to 12.0, "nrt2" to 11.0, "nrt3" to 30.0, "sin1" to 70.0)
        val pops = mapOf("nrt1" to "nrt", "nrt2" to "nrt", "nrt3" to "nrt", "sin1" to "sin")
        val region = RegionInfo(
            id = "jpn",
            name = "Japan",
            status = "available",
            pingUrl = ping("jpn"),
            moderationMode = "local",
            moderationProcessedIn = null,
            rtcUrl = "wss://jpn.rtc.purpleume.com/rtc",
            edges = rtt.keys.map { EdgeInfo(it, it, url(it).removeSuffix("?v=1"), ping(it), pops.getValue(it)) },
        )
        var measured = 0
        val chooser = EdgeChooser(
            listRegions = { listOf(region) },
            measure = { p, _, _ ->
                measured++
                rtt.getValue(p.removePrefix("https://").substringBefore('.')) to null
            },
            now = { 0L },
        )
        fun expected(room: String): List<String> {
            val placed = rtt.keys.map { PlacedEdge(it, pops.getValue(it), rtt.getValue(it)) }
            return rankEdges(placed, room).map { url(placed[it].id) } + "wss://jpn.rtc.purpleume.com/rtc?v=1"
        }
        suspend fun choose(room: String) = chooser.choose("jpn", "wss://jpn.rtc.purpleume.com/rtc?v=1", DEFAULT_API_URL, room = room).map { it.url }

        // No room: the best score first, inside the location as well.
        assertEquals(listOf("nrt2", "nrt1", "nrt3", "sin1").map(::url) + "wss://jpn.rtc.purpleume.com/rtc?v=1", choose(""))
        assertEquals(4, measured)
        // Rooms reuse the cached measurements, each in its own order; sin1 stays after the nrt location.
        for (room in listOf("standup", "lobby", "a", "会議室")) {
            val got = choose(room)
            assertEquals(expected(room), got)
            assertEquals(url("sin1"), got[3])
        }
        assertEquals(4, measured)
        // Every participant of a room gets the same edge.
        assertEquals(choose("standup"), choose("standup"))
    }

    private fun assertTrue(b: Boolean) = org.junit.Assert.assertTrue(b)

    private companion object {
        const val VECTORS = "edge_placement_vectors.json"
    }
}
