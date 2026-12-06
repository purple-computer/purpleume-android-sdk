package com.purpleume.rtc

import com.purpleume.rtc.android.OkHttpSockets
import com.purpleume.rtc.internal.LogSink
import com.purpleume.rtc.internal.Logger
import com.purpleume.rtc.internal.SignalClosedException
import com.purpleume.rtc.internal.SignalingConnection
import com.purpleume.rtc.internal.SocketListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class TransportTest {

    private val quiet = Logger(LogLevel.SILENT, LogSink { _, _ -> })

    // --- SignalingConnection over the in-memory socket -----------------------

    @Test
    fun `numbers requests, matches replyTo and routes everything else to onMessage`() = runTest {
        val net = FakeNet()
        net.silent = true
        val conn = SignalingConnection("ws://x/rtc?v=1", quiet, this, { testScheduler.currentTime }, net)
        val others = ArrayList<JSONObject>()
        conn.onMessage = { others.add(it) }
        conn.open(1000)
        assertTrue(conn.isOpen)
        val reply = async { conn.request(JSONObject().put("type", "join").put("token", "t"), 1000) }
        runCurrent()
        assertEquals(1, net.last.sent[0].getInt("id"))
        assertEquals(2, conn.send(JSONObject().put("type", "candidate")))
        net.last.push(JSONObject().put("type", "trackMuted").put("replyTo", 99))
        net.last.push(JSONObject().put("type", "joined").put("replyTo", 1))
        net.last.pushRaw("garbage")
        runCurrent()
        assertEquals("joined", reply.await().getString("type"))
        // Held until the room has adopted the connection, then handed over in order.
        assertEquals(emptyList<String>(), others.map { it.getString("type") })
        net.last.push(JSONObject().put("type", "participantJoined"))
        runCurrent()
        conn.adopted()
        assertEquals(listOf("trackMuted", "participantJoined"), others.map { it.getString("type") })
        net.last.push(JSONObject().put("type", "trackUnmuted"))
        runCurrent()
        assertEquals(listOf("trackMuted", "participantJoined", "trackUnmuted"), others.map { it.getString("type") })
        conn.close()
        assertFalse(conn.isOpen)
        assertEquals(1000, net.last.closedByClient)
    }

    @Test
    fun `fails pending requests with the close details, including the fatal error that preceded it`() = runTest {
        val net = FakeNet()
        net.silent = true
        val conn = SignalingConnection("ws://x", quiet, this, { testScheduler.currentTime }, net)
        var closed = 0
        conn.onClose = { closed++ }
        conn.open(1000)
        val reply = async { runCatching { conn.request(JSONObject().put("type", "offer"), 5000) }.exceptionOrNull() }
        runCurrent()
        net.last.push(JSONObject().put("type", "error").put("code", "rate_limited").put("fatal", true).put("retryAfter", 3))
        net.last.push(JSONObject().put("type", "kicked").put("reason", "kicked").put("message", "bye"))
        net.last.serverClose(4429, "slow down")
        net.last.serverClose(4429, "twice")
        runCurrent()
        val e = reply.await() as SignalClosedException
        assertEquals(4429, e.info.code)
        assertEquals("rate_limited", e.info.fatalError!!.getString("code"))
        assertEquals("bye", e.info.kickedMessage)
        assertFalse(e.info.local)
        assertEquals("onClose fires once", 1, closed)
        assertEquals(4429, conn.waitClosed(10)!!.code)
        // Sending on a closed connection is a quiet no-op.
        conn.send(JSONObject().put("type", "ping"))
        assertEquals(1, net.last.sent.size)
    }

    @Test
    fun `times out requests and measures the ping round trip`() = runTest {
        val net = FakeNet()
        net.silent = true
        val conn = SignalingConnection("ws://x", quiet, this, { testScheduler.currentTime }, net)
        conn.open(1000)
        val e = runCatching { conn.request(JSONObject().put("type", "offer"), 2500) }.exceptionOrNull() as PurpleumeException
        assertEquals(PurpleumeErrorCode.TIMEOUT, e.code)
        assertEquals(2500L, testScheduler.currentTime)

        conn.startKeepalive(10_000)
        advanceTimeBy(10_001)
        val ping = net.last.sentOf("ping").single()
        advanceTimeBy(40)
        net.last.push(JSONObject().put("type", "pong").put("ts", ping.getLong("ts")).put("serverTime", 1))
        runCurrent()
        assertEquals(41L, conn.rttMs)
        assertNull(conn.waitClosed(5))
        conn.close()
    }

    // --- the real OkHttp WebSocket transport against MockWebServer ------------

    private class Recorder : SocketListener {
        val events = LinkedBlockingQueue<String>()
        override fun onOpen() {
            events.add("open")
        }

        override fun onText(text: String) {
            events.add("text:$text")
        }

        override fun onClosed(code: Int, reason: String) {
            events.add("closed:$code")
        }

        fun next(): String = events.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("no event")
    }

    @Test
    fun `OkHttp transport exchanges text frames and reports the server's close code`() {
        val server = MockWebServer()
        val fromClient = LinkedBlockingQueue<String>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("{\"type\":\"hello\"}")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    fromClient.add(text)
                    webSocket.close(4003, "replaced")
                }
            }),
        )
        server.start()
        val client = OkHttpClient()
        try {
            val recorder = Recorder()
            val url = server.url("/rtc?v=1").toString().replace("http://", "ws://")
            val socket = OkHttpSockets(client).open(url, recorder)
            assertEquals("open", recorder.next())
            assertEquals("text:{\"type\":\"hello\"}", recorder.next())
            assertTrue(socket.send("{\"type\":\"join\"}"))
            assertEquals("{\"type\":\"join\"}", fromClient.poll(5, TimeUnit.SECONDS))
            assertEquals("closed:4003", recorder.next())
            // The upgrade request carries no token: not in the path, the query or a header.
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/rtc?v=1", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("Sec-WebSocket-Protocol"))
        } finally {
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `OkHttp transport reports a refused upgrade as an abnormal close`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5"))
        server.start()
        val client = OkHttpClient()
        try {
            val recorder = Recorder()
            OkHttpSockets(client).open(server.url("/rtc?v=1").toString(), recorder)
            assertEquals("closed:1006", recorder.next())
        } finally {
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    // --- listRegions / measureRtt ---------------------------------------------

    private fun regions(pingUrl: String) = """{"data":[
        {"id":"sjc","name":"San Jose, US","status":"available","pingUrl":"$pingUrl","moderation":{"mode":"local"}},
        {"id":"ams1","status":"brand_new","pingUrl":"$pingUrl","moderation":{"mode":"remote","processedIn":"sjc"}},
        {"id":"bad"}
    ]}"""

    @Test
    fun `listRegions returns the contract shape and maps failures`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = OkHttpClient()
        try {
            server.enqueue(MockResponse().setBody(regions("https://sjc.rtc.purpleume.com/ping")))
            val list = listRegionsWith(client, server.url("/").toString())
            assertEquals("/v1/regions", server.takeRequest().path)
            assertEquals(2, list.size)
            assertEquals(RegionInfo("sjc", "San Jose, US", "available", "https://sjc.rtc.purpleume.com/ping", "local", null), list[0])
            // An unknown status is read as unavailable; a missing name falls back to the id.
            assertEquals(RegionInfo("ams1", "ams1", "unavailable", "https://sjc.rtc.purpleume.com/ping", "remote", "sjc"), list[1])

            // The cores of the global entry, with their status; malformed ones are dropped.
            server.enqueue(
                MockResponse().setBody(
                    """{"data":[{"id":"global","name":"Global","status":"available","pingUrl":"https://sjc.rtc.purpleume.com/ping",
                    "rtcUrl":"wss://global.rtc.purpleume.com/rtc","moderation":{"mode":"local"},"cores":[
                    {"id":"sjc","name":"Fremont","status":"available","rtcUrl":"wss://sjc.rtc.purpleume.com/rtc","pingUrl":"https://sjc.rtc.purpleume.com/ping"},
                    {"id":"ams","name":"Amsterdam","status":"degraded","rtcUrl":"wss://ams.rtc.purpleume.com/rtc","pingUrl":"https://ams.rtc.purpleume.com/ping"},
                    {"id":"x1","status":"retired","rtcUrl":"wss://x1.rtc.purpleume.com/rtc","pingUrl":"https://x1.rtc.purpleume.com/ping"},
                    {"id":"bad"}]}]}""",
                ),
            )
            val global = listRegionsWith(client, server.url("/").toString()).single()
            server.takeRequest()
            assertEquals(
                listOf(
                    RegionCore("sjc", "Fremont", "available", "wss://sjc.rtc.purpleume.com/rtc", "https://sjc.rtc.purpleume.com/ping"),
                    RegionCore("ams", "Amsterdam", "degraded", "wss://ams.rtc.purpleume.com/rtc", "https://ams.rtc.purpleume.com/ping"),
                    RegionCore("x1", "x1", "unavailable", "wss://x1.rtc.purpleume.com/rtc", "https://x1.rtc.purpleume.com/ping"),
                ),
                global.cores,
            )

            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
            val limited = failure { listRegionsWith(client, server.url("/").toString()) }
            assertEquals(PurpleumeErrorCode.RATE_LIMITED, limited.code)
            assertEquals(7000L, limited.retryAfterMs)
            server.enqueue(MockResponse().setResponseCode(500))
            assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { listRegionsWith(client, server.url("/").toString()) }.code)
            server.enqueue(MockResponse().setBody("<html>"))
            assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { listRegionsWith(client, server.url("/").toString()) }.code)
        } finally {
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `measureRtt discards the warm-up, resolves region ids and never reports a negative round trip`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = OkHttpClient()
        try {
            val ping = server.url("/ping").toString()
            repeat(4) { server.enqueue(MockResponse().setResponseCode(204).setHeader("Server-Timing", "app;dur=100000")) }
            val direct = measureRttWith(client, null, ping, samples = 3, timeoutMs = 3000, apiUrl = "unused")
            assertNull(direct.region)
            assertEquals(3, direct.samples.size)
            // The server's own time (here absurdly large) is subtracted, floored at zero.
            assertEquals(listOf(0.0, 0.0, 0.0), direct.samples)
            assertEquals(4, server.requestCount)
            val paths = (1..4).map { server.takeRequest().path!! }
            assertEquals("every request has its own URL", 4, paths.toSet().size)

            server.enqueue(MockResponse().setBody(regions(ping)))
            repeat(3) { server.enqueue(MockResponse().setResponseCode(204)) }
            val byId = measureRttWith(client, "sjc", null, samples = 2, timeoutMs = 3000, apiUrl = server.url("/").toString())
            assertEquals("sjc", byId.region)
            assertEquals(2, byId.samples.size)
            assertTrue(byId.minMs <= byId.rttMs)

            server.enqueue(MockResponse().setBody(regions(ping)))
            assertEquals(PurpleumeErrorCode.REGION_UNKNOWN, failure { measureRttWith(client, "hnd", null, 2, 3000, server.url("/").toString()) }.code)
            assertEquals(PurpleumeErrorCode.REGION_UNKNOWN, failure { measureRttWith(client, "NOPE", null, 2, 3000, "unused") }.code)
        } finally {
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    @Test
    fun `measureRtt keeps the samples that succeeded and fails fast when nothing answers`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val client = OkHttpClient()
        try {
            val ping = server.url("/ping").toString()
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(204))
            assertEquals(2, measureRttWith(client, null, ping, 3, 3000, "unused").samples.size)

            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(503))
            val before = server.requestCount
            assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, failure { measureRttWith(client, null, ping, 5, 3000, "unused") }.code)
            assertEquals("warm-up plus one sample, not all five", 2, server.requestCount - before)
        } finally {
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }
}
