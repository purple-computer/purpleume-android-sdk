package com.purpleume.rtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The messages of a room (docs/data.md), and that they leave the call alone: sdk/js/test/messages.test.ts, ported. */
@OptIn(ExperimentalCoroutinesApi::class)
class MessagesTest {

    private val on = ConnectOptions(logLevel = LogLevel.DEBUG, messages = true)
    private fun offer(ticket: String = "ticket-1") = JSONObject().put("ticket", ticket).put("maxPayloadBytes", 4096)
    private val Harness.data: List<FakeSocket> get() = net.sockets.filter { it.url.contains("/data") }
    private val Harness.rtc: List<FakeSocket> get() = net.sockets.filterNot { it.url.contains("/data") }

    private suspend fun Harness.open(): Room {
        net.data = offer()
        val room = connect(options = on)
        settle()
        assertEquals(MessagesState.OPEN, room.messagesState.value)
        return room
    }

    private fun Harness.untouched(room: Room) {
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals(1, rtc.size)
        assertTrue("$events", events.isEmpty())
    }

    @Test
    fun `without the option there is no second socket`() = roomTest {
        net.data = offer()
        val room = connect()
        settle()
        assertEquals(0, data.size)
        assertEquals(MessagesState.OFF, room.messagesState.value)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.sendMessage("x") }.code)
    }

    @Test
    fun `a server without messages`() = roomTest {
        val room = connect(options = on)
        settle()
        assertEquals(0, data.size)
        assertEquals(MessagesState.UNAVAILABLE, room.messagesState.value)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.sendMessage("x") }.code)
        untouched(room)
    }

    @Test
    fun `the URL comes from the signaling URL`() {
        assertEquals("wss://global.rtc.purpleume.com/data?v=1", dataUrl("wss://global.rtc.purpleume.com/rtc?v=1"))
        assertEquals("ws://127.0.0.1:8081/proxy/data?v=1", dataUrl("ws://127.0.0.1:8081/proxy/rtc/?v=1"))
        // A path prefix of a URL override is kept, as in the Go and Python SDKs.
        assertEquals("wss://[::1]:8081/other/path/data?v=1", dataUrl("wss://[::1]:8081/other/path"))
        assertEquals("wss://proxy.example.com/purpleume/data?v=1", dataUrl("wss://proxy.example.com/purpleume/rtc?v=1#x"))
        assertEquals("wss://proxy.example.com/data?v=1", dataUrl("wss://proxy.example.com"))
    }

    @Test
    fun `sends, receives and reports refusals`() = roomTest {
        net.participants = JSONArray().put(wireParticipant("pa_1", "bob"))
        val room = open()
        val ws = data.single()
        assertTrue(ws.url.endsWith("/data?v=1"))
        assertEquals(room.localParticipant.sid, ws.sentOf("hello").single().getString("participantSid"))
        assertEquals("ticket-1", ws.sentOf("hello").single().getString("ticket"))

        val sent = scope.async { room.sendMessage("hi", "chat", listOf("bob")) }
        settle()
        val m = ws.sentOf("message").single()
        assertEquals("hi chat [\"bob\"]", "${m["payload"]} ${m["topic"]} ${m["to"]}")
        ws.push(JSONObject().put("type", "ack").put("replyTo", m.getInt("id")).put("recipients", 1))
        assertEquals(1, sent.await().recipients)

        for ((wire, code) in listOf(
            "not_found" to PurpleumeErrorCode.NOT_FOUND,
            "rate_limited" to PurpleumeErrorCode.RATE_LIMITED,
            "forbidden" to PurpleumeErrorCode.FORBIDDEN,
        )) {
            val refused = scope.async { failure { room.sendMessage("x") } }
            settle()
            val last = ws.sentOf("message").last()
            assertTrue(!last.has("topic") && !last.has("to"))
            ws.push(JSONObject().put("type", "error").put("replyTo", last.getInt("id")).put("code", wire).put("message", "no").put("retryAfter", 2))
            val e = refused.await()
            assertEquals(code, e.code)
            assertEquals(2000L, e.retryAfterMs ?: 2000L)
        }
        for (bad in listOf<suspend () -> Unit>(
            { room.sendMessage("") }, { room.sendMessage("あ".repeat(1366)) }, { room.sendMessage("x", "a b") },
            { room.sendMessage("x", to = emptyList()) }, { room.sendMessage("x", to = List(17) { "u$it" }) },
        )) assertEquals(PurpleumeErrorCode.INVALID_REQUEST, failure(bad).code)

        val got = ArrayList<RoomMessage>()
        val job = roomScope.launch { room.messages.toList(got) }
        settle()
        val from = JSONObject().put("sid", "pa_1").put("identity", "bob")
        ws.push(JSONObject().put("type", "message").put("payload", "日本").put("topic", "chat").put("from", from).put("sentAt", "2026-12-04T09:00:00.250Z"))
        ws.push(JSONObject().put("type", "message").put("payload", "from the server").put("sentAt", "2026-12-04T09:00:01.000Z"))
        ws.pushRaw("{broken")
        ws.push(JSONObject().put("type", "message").put("payload", 5))
        settle()
        assertEquals(listOf("日本", "from the server"), got.map { it.payload })
        assertEquals(1_796_374_800_250, got[0].sentAt)
        assertEquals(MessageSender("pa_1", "bob"), got[0].from)
        assertSame(room.remoteParticipants["bob"], got[0].participant)
        assertNull(got[1].from)
        assertNull(got[1].topic)
        job.cancel()
        untouched(room)
    }

    @Test
    fun `a token that may only receive`() = roomTest {
        net.dataReady = JSONObject().put("type", "ready").put("canSend", false).put("pingIntervalMs", 25_000)
        net.grants.put("message", false)
        val room = open()
        assertEquals(false, room.localParticipant.permissions.canSendMessages)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, failure { room.sendMessage("x") }.code)
        assertEquals(0, data.single().sentOf("message").size)
    }

    @Test
    fun `comes back by itself, and what was on its way fails`() = roomTest {
        val room = open()
        val sent = scope.async { failure { room.sendMessage("x") } }
        settle()
        data.last().serverClose(1006)
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, sent.await().code)
        assertEquals(MessagesState.CONNECTING, room.messagesState.value)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, failure { room.sendMessage("x") }.code)
        advance(250) // half of 500 ms
        settle()
        assertEquals(MessagesState.OPEN, room.messagesState.value)
        assertEquals(2, data.size)
        untouched(room)
    }

    @Test
    fun `no ack and no answer`() = roomTest {
        val room = open()
        val sent = scope.async { failure { room.sendMessage("x") } }
        settle()
        advance(10_001)
        assertEquals(PurpleumeErrorCode.TIMEOUT, sent.await().code)
        assertEquals(MessagesState.OPEN, room.messagesState.value)
        untouched(room)
    }

    @Test
    fun `close codes that must not be retried wait for the next joined`() = roomTest {
        for (code in listOf(4003, 4400, 4401, 4410, 4999)) {
            val h = Harness(scope)
            h.net.data = offer()
            val room = h.connect(options = on)
            h.settle()
            h.data.last().serverClose(code)
            h.advance(60_000)
            assertEquals("$code", MessagesState.UNAVAILABLE, room.messagesState.value)
            assertEquals("$code", 1, h.data.size)
            // Signaling is cut and resumed: a new ticket, a new connection.
            h.net.data = offer("ticket-2")
            h.rtc.last().serverClose(1006)
            h.advance(1_000)
            h.settle()
            assertEquals("$code", MessagesState.OPEN, room.messagesState.value)
            assertEquals("ticket-2", h.data.last().sentOf("hello").single().getString("ticket"))
            room.disconnect()
        }
    }

    @Test
    fun `an open socket outlives a resumed call, if it still answers`() = roomTest {
        val room = open()
        rtc.last().serverClose(1006)
        advance(1_000)
        settle()
        assertEquals(RoomState.CONNECTED, room.state.value)
        assertEquals(2, rtc.size)
        assertEquals(1, data.size)
        advance(6_000)
        assertEquals(MessagesState.OPEN, room.messagesState.value)
        assertEquals(1, data.size)

        // The network changed, and this socket is dead.
        net.answerPings = false
        room.onNetworkChanged()
        advance(5_300)
        net.answerPings = true
        settle()
        assertEquals(2, data.size)
        assertEquals(MessagesState.OPEN, room.messagesState.value)
    }

    @Test
    fun `nothing that happens here reaches the call`() = roomTest {
        net.data = offer()
        net.dataReady = null // never ready
        val room = connect(options = on)
        for (code in listOf(1011, 4404, 4503)) {
            advance(40_000)
            data.last().serverClose(code)
            settle()
        }
        assertTrue(data.size > 3)
        assertEquals(MessagesState.CONNECTING, room.messagesState.value)
        untouched(room)
        room.disconnect()
        val n = data.size
        advance(120_000)
        assertEquals(n, data.size)
        assertEquals(MessagesState.OFF, room.messagesState.value)
    }

    @Test
    fun `leaving closes it, and the payload is in no log line`() = roomTest {
        val room = open()
        val secret = "the-text-nobody-else-sees"
        val sent = scope.async { failure { room.sendMessage(secret) } }
        settle()
        data.last().push(JSONObject().put("type", "message").put("payload", secret))
        data.last().pushRaw("{\"payload\":\"$secret")
        settle()
        room.disconnect()
        settle()
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, sent.await().code)
        assertEquals(1000, data.single().closedByClient)
        assertEquals(MessagesState.OFF, room.messagesState.value)
        assertTrue(logs.isNotEmpty() && logs.none { it.contains(secret) || it.contains("ticket-1") })
    }

    // --- sending while the connection is first opened (#234) -------------------

    /** Connected, with a messages connection that the server has not made ready yet. */
    private suspend fun Harness.opening(): Room {
        net.data = offer()
        net.dataReady = null // the server answers hello later
        val room = connect(options = on)
        settle()
        assertEquals(MessagesState.CONNECTING, room.messagesState.value)
        return room
    }

    private val ready = JSONObject().put("type", "ready").put("canSend", true).put("pingIntervalMs", 25_000)

    @Test
    fun `a send while first connecting waits for ready instead of failing`() = roomTest {
        val room = opening()
        val sent = scope.async { room.sendMessage("hello early") }
        advance(5_000)
        assertEquals(0, data.single().sentOf("message").size)
        data.single().push(ready)
        settle()
        val m = data.single().sentOf("message").single()
        assertEquals("hello early", m.getString("payload"))
        data.single().push(JSONObject().put("type", "ack").put("replyTo", m.getInt("id")).put("recipients", 1))
        assertEquals(1, sent.await().recipients)
        untouched(room)
    }

    @Test
    fun `a send while first connecting gives up after 10 s`() = roomTest {
        val room = opening()
        val waiting = scope.async { failure { room.sendMessage("x") } }
        advance(9_999)
        assertTrue(waiting.isActive)
        advance(1)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, waiting.await().code)
        assertTrue(data.none { it.sentOf("message").isNotEmpty() })
        untouched(room)
    }

    @Test
    fun `a send while first connecting fails when the call ends meanwhile`() = roomTest {
        val room = opening()
        val waiting = scope.async { failure { room.sendMessage("x") } }
        settle()
        room.disconnect()
        settle()
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, waiting.await().code)
        assertEquals(MessagesState.OFF, room.messagesState.value)
    }

    @Test
    fun `a send while first connecting fails when the call is lost meanwhile`() = roomTest {
        val room = opening()
        val waiting = scope.async { failure { room.sendMessage("x") } }
        settle()
        rtc.last().serverClose(1006)
        settle()
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, waiting.await().code)
        assertEquals(0, data.single().sentOf("message").size)
    }

    @Test
    fun `after a break a send still fails at once`() = roomTest {
        val room = open()
        net.dataReady = null
        data.last().serverClose(1006)
        settle()
        assertEquals(MessagesState.CONNECTING, room.messagesState.value)
        val waiting = scope.async { failure { room.sendMessage("x") } }
        settle()
        assertTrue(waiting.isCompleted)
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, waiting.await().code)
        untouched(room)
    }
}
