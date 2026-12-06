package com.purpleume.rtc

import com.purpleume.rtc.internal.BlurMode
import com.purpleume.rtc.internal.CloseAction
import com.purpleume.rtc.internal.Cover
import com.purpleume.rtc.internal.FRESH_JITTER_MS
import com.purpleume.rtc.internal.IceServer
import com.purpleume.rtc.internal.LogSink
import com.purpleume.rtc.internal.Logger
import com.purpleume.rtc.internal.Negotiator
import com.purpleume.rtc.internal.REDACTED
import com.purpleume.rtc.internal.ViewTreatment
import com.purpleume.rtc.internal.backoffDelay
import com.purpleume.rtc.internal.blurModeFor
import com.purpleume.rtc.internal.cameraBitrate
import com.purpleume.rtc.internal.screenBitrate
import com.purpleume.rtc.internal.classifyClose
import com.purpleume.rtc.internal.coverFor
import com.purpleume.rtc.internal.decodeToken
import com.purpleume.rtc.internal.intendedLayers
import com.purpleume.rtc.internal.isExpired
import com.purpleume.rtc.internal.layerCount
import com.purpleume.rtc.internal.normalizeStats
import com.purpleume.rtc.internal.overrideUrl
import com.purpleume.rtc.internal.parseServerTiming
import com.purpleume.rtc.internal.qualityOf
import com.purpleume.rtc.internal.reasonWithoutRetry
import com.purpleume.rtc.internal.reconnectDelay
import com.purpleume.rtc.internal.redact
import com.purpleume.rtc.internal.regionUrl
import com.purpleume.rtc.internal.resolvePolicy
import com.purpleume.rtc.internal.reconnectExhausted
import com.purpleume.rtc.internal.resolveUrl
import com.purpleume.rtc.internal.sendEncodings
import com.purpleume.rtc.internal.splitBitrate
import com.purpleume.rtc.internal.summarizeRtt
import com.purpleume.rtc.internal.treatmentFor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnitsTest {

    // --- logger --------------------------------------------------------------

    private fun logger(level: LogLevel, lines: MutableList<String>) = Logger(level, LogSink { l, line -> lines.add("$l $line") })

    @Test
    fun `logger filters by level`() {
        val lines = ArrayList<String>()
        val log = logger(LogLevel.WARN, lines)
        log.debug("d")
        log.info("i")
        log.warn("w")
        log.error("e")
        assertEquals(listOf("WARN [purpleume] w", "ERROR [purpleume] e"), lines)
        val none = ArrayList<String>()
        logger(LogLevel.SILENT, none).error("e")
        assertTrue(none.isEmpty())
    }

    @Test
    fun `logger redacts secrets by field name`() {
        val message = JSONObject()
            .put("type", "join").put("token", "abc").put("sdp", "anything").put("resumeToken", "x")
            .put("nested", JSONObject().put("credential", "c").put("Authorization", "Bearer x").put("keep", 1))
            .put("list", JSONArray().put(JSONObject().put("password", "p")))
        val text = redact(message).toString()
        for (secret in listOf("abc", "anything", "Bearer")) assertFalse(text, text.contains(secret))
        assertTrue(text.contains("join"))
        assertTrue(text.contains("keep=1"))
        assertEquals(6, Regex(Regex.escape(REDACTED)).findAll(text).count())
        assertEquals(mapOf("secret" to REDACTED, "ok" to "v"), redact(mapOf("secret" to "s", "ok" to "v")))
    }

    @Test
    fun `logger redacts tokens and SDP wherever they appear`() {
        val token = makeToken()
        val lines = ArrayList<String>()
        val log = logger(LogLevel.DEBUG, lines)
        log.debug("joining with $token")
        log.debug("resume", "token is rt_9f3c1e0a7b5d4c2e8a6f0b1d3c5e7a9b ok")
        log.warn("failed", IllegalStateException("bad token $token"))
        log.debug("offer", "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\na=ice-pwd:secretpwd\r\n")
        log.debug("line", "a=fingerprint:sha-256 AA:BB")
        log.debug("list", listOf(token, mapOf("sdp" to "v=0 x")))
        log.debug("server", IceServer(listOf("turn:x"), "user", TURN_CREDENTIAL))
        val text = lines.joinToString("\n")
        assertFalse(text.contains(token))
        assertFalse(text.contains(token.split('.')[1]))
        assertFalse(text.contains("rt_9f3c"))
        assertFalse(text.contains("secretpwd"))
        assertFalse(text.contains("AA:BB"))
        assertFalse(text.contains(TURN_CREDENTIAL))
        assertTrue(text.contains("joining with $REDACTED"))
        assertTrue(text.contains("turn:x"))
    }

    @Test
    fun `logger survives a broken sink`() {
        Logger(LogLevel.DEBUG, LogSink { _, _ -> throw IllegalStateException("sink") }).error("still fine", mapOf("a" to 1))
        assertEquals("plain", redact("plain"))
        assertEquals(42, redact(42))
        assertNull(redact(null))
    }

    // --- token ---------------------------------------------------------------

    @Test
    fun `token decodes the region and derives the URL`() {
        val claims = decodeToken(makeToken(region = "sjc", exp = 1794704400))
        assertEquals("sjc", claims.region)
        assertEquals("standup", claims.room)
        assertEquals(1794704400000L, claims.expiresAtMs)
        assertEquals("wss://sjc.rtc.purpleume.com/rtc?v=1", regionUrl(claims.region))
        assertEquals("wss://ams1.rtc.purpleume.com/rtc?v=1", resolveUrl(decodeToken(makeToken(region = "ams1")), null))
    }

    @Test
    fun `token accepts the region global and derives its URL`() {
        val claims = decodeToken(makeToken(region = "global"))
        assertEquals("global", claims.region)
        assertEquals("wss://global.rtc.purpleume.com/rtc?v=1", regionUrl(claims.region))
        assertEquals("wss://global.rtc.purpleume.com/rtc?v=1", resolveUrl(claims, null))
        for (region in listOf("glob", "globals", "Global", "global\n", " global")) {
            val e = assertThrows(PurpleumeException::class.java) { decodeToken(makeToken(region = region)) }
            assertEquals(PurpleumeErrorCode.INVALID_TOKEN, e.code)
        }
    }

    @Test
    fun `token decodes base64url payloads with non-ASCII claims`() {
        val claims = decodeToken(makeToken(room = "standup", extra = mapOf("name" to "愛子 ü ?>~")))
        assertEquals("sjc", claims.region)
    }

    @Test
    fun `token rejects anything that is not a token with a region`() {
        val bad = listOf(null, "", "abc", "a.b", "a.b.c.d", "a..c", "a.!!!.c", makeToken(region = null), makeToken(region = "SJC"), makeToken(region = "toolong"))
        for (t in bad) {
            val e = assertThrows(PurpleumeException::class.java) { decodeToken(t) }
            assertEquals(PurpleumeErrorCode.INVALID_TOKEN, e.code)
            // The message never echoes the token.
            if (!t.isNullOrEmpty()) assertFalse(e.message!!.contains(t))
        }
    }

    @Test
    fun `token normalises the rtcUrl override`() {
        assertEquals("ws://localhost:7880/rtc?v=1", overrideUrl("http://localhost:7880"))
        assertEquals("wss://example.com/rtc?v=1", overrideUrl("https://example.com/"))
        assertEquals("ws://10.0.2.2:7880/custom?x=1&v=1", overrideUrl("ws://10.0.2.2:7880/custom?x=1&v=9"))
        assertEquals(PurpleumeErrorCode.INVALID_REQUEST, assertThrows(PurpleumeException::class.java) { overrideUrl("ftp://x") }.code)
        assertEquals(PurpleumeErrorCode.INVALID_REQUEST, assertThrows(PurpleumeException::class.java) { overrideUrl("not a url") }.code)
        assertEquals("ws://localhost:1/rtc?v=1", resolveUrl(decodeToken(makeToken()), "ws://localhost:1"))
    }

    @Test
    fun `token knows when it has expired`() {
        val claims = decodeToken(makeToken(exp = 1000))
        assertFalse(isExpired(claims, 999_999))
        assertTrue(isExpired(claims, 1_000_000))
        assertFalse(isExpired(decodeToken(makeToken()), Long.MAX_VALUE))
    }

    // --- backoff and policy --------------------------------------------------

    @Test
    fun `backoff is exponential with full jitter and a cap`() {
        assertEquals(300, backoffDelay(1, 300, 5000) { 1.0 })
        assertEquals(600, backoffDelay(2, 300, 5000) { 1.0 })
        assertEquals(2400, backoffDelay(4, 300, 5000) { 1.0 })
        assertEquals(5000, backoffDelay(6, 300, 5000) { 1.0 })
        assertEquals(5000, backoffDelay(60, 300, 5000) { 1.0 })
        assertEquals(0, backoffDelay(3, 300, 5000) { 0.0 })
        assertEquals(600, backoffDelay(3, 300, 5000) { 0.5 })
    }

    @Test
    fun `close codes are classified per protocol section 6`() {
        assertEquals(CloseAction.Final(DisconnectReason.KICKED), classifyClose(4000))
        assertEquals(CloseAction.Final(DisconnectReason.ROOM_CLOSED), classifyClose(4001))
        assertEquals(CloseAction.Fresh, classifyClose(4002))
        assertEquals(CloseAction.Final(DisconnectReason.REPLACED), classifyClose(4003))
        assertEquals(CloseAction.Final(DisconnectReason.PROTOCOL_ERROR), classifyClose(4400))
        assertEquals(CloseAction.Token, classifyClose(4401))
        assertEquals(CloseAction.Final(DisconnectReason.FORBIDDEN), classifyClose(4403))
        assertEquals(CloseAction.Resume, classifyClose(4408))
        assertEquals(CloseAction.RateLimited, classifyClose(4429))
        assertEquals(CloseAction.Capacity, classifyClose(4503))
        for (code in listOf(1001, 1006, 1011, 1012, 1013, 1005, 3000)) assertEquals(CloseAction.Resume, classifyClose(code))
        // Unknown 4xxx codes mean "do not retry".
        for (code in listOf(4004, 4100, 4999)) assertEquals(CloseAction.Final(DisconnectReason.UNKNOWN), classifyClose(code))
        assertEquals(CloseAction.Final(DisconnectReason.UNKNOWN), classifyClose(1000))
    }

    @Test
    fun `a retryable close that cannot be retried is named`() {
        assertEquals(DisconnectReason.SERVER_RESTART, reasonWithoutRetry(CloseAction.Fresh, 4002))
        assertEquals(DisconnectReason.UNAUTHORIZED, reasonWithoutRetry(CloseAction.Token, 4401))
        assertEquals(DisconnectReason.IDLE_TIMEOUT, reasonWithoutRetry(CloseAction.Resume, 4408))
        assertEquals(DisconnectReason.RECONNECT_FAILED, reasonWithoutRetry(CloseAction.Resume, 1006))
        assertEquals(DisconnectReason.RATE_LIMITED, reasonWithoutRetry(CloseAction.RateLimited, 4429))
        assertEquals(DisconnectReason.REGION_AT_CAPACITY, reasonWithoutRetry(CloseAction.Capacity, 4503))
    }

    @Test
    fun `the default policy goes on until a minute after the resume window`() {
        val d = ReconnectPolicy()
        // Within ten attempts: never exhausted.
        assertFalse(reconnectExhausted(d, 10, 500_000, 60_000))
        // Past ten attempts, at the default: on until resumeWindowMs + 60 s since the drop.
        assertFalse(reconnectExhausted(d, 11, 15_000, 60_000))
        assertFalse(reconnectExhausted(d, 40, 119_999, 60_000))
        assertTrue(reconnectExhausted(d, 40, 120_000, 60_000))
        // Another value stops exactly there.
        assertTrue(reconnectExhausted(ReconnectPolicy(maxAttempts = 3), 4, 1_000, 60_000))
        assertFalse(reconnectExhausted(ReconnectPolicy(maxAttempts = 3), 3, 1_000, 60_000))
        assertTrue(reconnectExhausted(ReconnectPolicy(maxAttempts = 0), 1, 0, 60_000))
    }

    @Test
    fun `reconnect policy defaults and delays`() {
        assertNull(resolvePolicy(null))
        val p = resolvePolicy(ReconnectPolicy())!!
        assertEquals(ReconnectPolicy(10, 300, 5000), p)
        assertEquals(ReconnectPolicy(10, 300, 5000), resolvePolicy(ReconnectPolicy(-1, -5, -1)))
        assertEquals(8000, resolvePolicy(ReconnectPolicy(3, 8000, 100))!!.maxDelayMs)
        assertEquals(300, reconnectDelay(CloseAction.Resume, 1, p, null) { 1.0 })
        assertEquals(FRESH_JITTER_MS, reconnectDelay(CloseAction.Fresh, 5, p, null) { 1.0 })
        assertEquals(2000, reconnectDelay(CloseAction.Capacity, 1, p, null) { 1.0 })
        assertEquals(30_000, reconnectDelay(CloseAction.Capacity, 9, p, null) { 1.0 })
        assertEquals(1000, reconnectDelay(CloseAction.RateLimited, 1, p, null) { 0.0 })
        assertEquals(7300, reconnectDelay(CloseAction.RateLimited, 1, p, 7000) { 1.0 })
    }

    // --- negotiator ----------------------------------------------------------

    @Test
    fun `negotiator runs one cycle at a time and collapses requests made meanwhile`() = runTest {
        val gates = ArrayList<CompletableDeferred<Unit>>()
        val runs = ArrayList<Boolean>()
        val n = Negotiator(this, { restart ->
            runs.add(restart)
            CompletableDeferred<Unit>().also { gates.add(it) }.await()
        }) { true }
        val a = n.request()
        val b = n.request()
        runCurrent()
        assertEquals(1, runs.size)
        val c = n.request(iceRestart = true)
        val d = n.request()
        runCurrent()
        assertEquals("nothing overlaps the offer in flight", 1, runs.size)
        gates[0].complete(Unit)
        runCurrent()
        assertTrue(a.isCompleted && b.isCompleted)
        assertFalse(c.isCompleted)
        assertEquals(listOf(false, true), runs)
        gates[1].complete(Unit)
        runCurrent()
        assertTrue(c.isCompleted && d.isCompleted)
        assertEquals(2, runs.size)
    }

    @Test
    fun `negotiator carries requests over a reset and fails them on stop`() = runTest {
        var ready = true
        val gates = ArrayList<CompletableDeferred<Unit>>()
        val runs = ArrayList<Boolean>()
        val n = Negotiator(this, { restart ->
            runs.add(restart)
            CompletableDeferred<Unit>().also { gates.add(it) }.await()
        }) { ready }
        val a = n.request(iceRestart = true)
        runCurrent()
        ready = false
        n.reset()
        // The abandoned cycle finishing late changes nothing.
        gates[0].complete(Unit)
        runCurrent()
        assertFalse(a.isCompleted)
        n.kick()
        runCurrent()
        assertEquals(1, runs.size)
        ready = true
        n.kick()
        runCurrent()
        assertEquals("the ICE restart is carried over", listOf(true, true), runs)
        gates[1].complete(Unit)
        runCurrent()
        assertTrue(a.isCompleted)

        val b = n.request()
        runCurrent()
        val reason = err(PurpleumeErrorCode.ABORTED, "stopped")
        n.stop(reason)
        assertSame(reason, b.getCompletionExceptionOrNull())
        assertSame(reason, n.request().getCompletionExceptionOrNull())
        gates[2].complete(Unit)
    }

    @Test
    fun `negotiator fails the waiters of a failed cycle and keeps going`() = runTest {
        var fail = true
        val n = Negotiator(this, { if (fail) throw IllegalStateException("boom") }) { true }
        val a = n.request()
        runCurrent()
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, (a.getCompletionExceptionOrNull() as PurpleumeException).code)
        fail = false
        val b = n.request()
        runCurrent()
        assertTrue(b.isCompleted && b.getCompletionExceptionOrNull() == null)
    }

    // --- stats ---------------------------------------------------------------

    private fun report(sent: Int, received: Int, lost: Int, protocol: String = "udp", type: String = "srflx") = listOf(
        mapOf("type" to "transport", "id" to "T", "selectedCandidatePairId" to "P"),
        mapOf("type" to "candidate-pair", "id" to "P", "localCandidateId" to "L", "currentRoundTripTime" to 0.0421),
        mapOf("type" to "local-candidate", "id" to "L", "candidateType" to type, "protocol" to protocol),
        mapOf("type" to "outbound-rtp", "id" to "O", "bytesSent" to sent, "packetsSent" to sent / 100),
        mapOf("type" to "inbound-rtp", "id" to "I", "bytesReceived" to received, "packetsReceived" to received / 100, "packetsLost" to lost),
    )

    @Test
    fun `stats derive rates and the connection type from the selected pair`() {
        val (first, sample) = normalizeStats(report(100_000, 200_000, 0), null, 1000)
        assertEquals(42.1, first.rttMs!!, 0.001)
        assertEquals(0L, first.bitrateUp)
        assertNull(first.packetLoss)
        assertEquals(ConnectionType.UDP, first.connectionType)
        val (second, _) = normalizeStats(report(225_000, 450_000, 0), sample, 2000)
        assertEquals(1_000_000L, second.bitrateUp)
        assertEquals(2_000_000L, second.bitrateDown)
        assertEquals(0.0, second.packetLoss!!, 0.0)
        assertEquals(ConnectionType.TCP, normalizeStats(report(1, 1, 0, protocol = "TCP"), null, 1).first.connectionType)
        assertEquals(ConnectionType.RELAY, normalizeStats(report(1, 1, 0, type = "relay"), null, 1).first.connectionType)
        assertNull(normalizeStats(emptyList(), null, 1).first.connectionType)
        assertNull(normalizeStats(emptyList(), null, 1).first.rttMs)
    }

    @Test
    fun `stats take the worse of send and receive loss and fall back to remote-inbound RTT`() {
        val base = listOf(mapOf<String, Any?>("type" to "inbound-rtp", "id" to "I", "packetsReceived" to 0, "packetsLost" to 0))
        val (_, sample) = normalizeStats(base, null, 0)
        val next = listOf(
            mapOf("type" to "inbound-rtp", "id" to "I", "packetsReceived" to 90, "packetsLost" to 10),
            mapOf("type" to "remote-inbound-rtp", "id" to "R", "fractionLost" to 0.25, "roundTripTime" to 0.2),
        )
        val (stats, _) = normalizeStats(next, sample, 1000)
        assertEquals(0.25, stats.packetLoss!!, 1e-9)
        assertEquals(200.0, stats.rttMs!!, 1e-9)
    }

    @Test
    fun `stats grade quality`() {
        fun s(rtt: Double?, loss: Double?) = RoomStats(rtt, loss, 0, 0, null, 0)
        assertEquals(ConnectionQuality.EXCELLENT, qualityOf(s(40.0, 0.0)))
        assertEquals(ConnectionQuality.EXCELLENT, qualityOf(s(null, null)))
        assertEquals(ConnectionQuality.GOOD, qualityOf(s(200.0, 0.0)))
        assertEquals(ConnectionQuality.GOOD, qualityOf(s(10.0, 0.02)))
        assertEquals(ConnectionQuality.POOR, qualityOf(s(450.0, 0.0)))
        assertEquals(ConnectionQuality.POOR, qualityOf(s(10.0, 0.06)))
    }

    // --- RTT maths -----------------------------------------------------------

    @Test
    fun `rtt summary is median, minimum and interquartile range`() {
        val s = summarizeRtt(listOf(30.0, 10.0, 20.0, 40.0, 100.0))
        assertEquals(30.0, s.rttMs, 0.0)
        assertEquals(10.0, s.minMs, 0.0)
        assertEquals(20.0, s.jitterMs, 0.0)
        assertEquals(15.0, summarizeRtt(listOf(10.0, 20.0)).rttMs, 0.0)
        assertEquals(0.0, summarizeRtt(emptyList()).rttMs, 0.0)
        assertEquals(12.35, summarizeRtt(listOf(12.345678)).rttMs, 0.0)
    }

    @Test
    fun `server timing sums the dur values`() {
        assertEquals(1.4, parseServerTiming("app;dur=0.4, db;dur=1"), 1e-9)
        assertEquals(2.5, parseServerTiming("total;desc=\"x\";dur=\"2.5\""), 1e-9)
        assertEquals(0.0, parseServerTiming("miss"), 0.0)
        assertEquals(0.0, parseServerTiming(null), 0.0)
    }

    // --- errors --------------------------------------------------------------

    @Test
    fun `errors map wire codes and close codes to the public contract`() {
        assertEquals(PurpleumeErrorCode.UNAUTHORIZED, publicCode("token_expired"))
        assertEquals(PurpleumeErrorCode.UNAUTHORIZED, publicCode("region_mismatch"))
        assertEquals(PurpleumeErrorCode.FORBIDDEN, publicCode("banned"))
        assertEquals(PurpleumeErrorCode.NOT_CONNECTED, publicCode("not_found"))
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, publicCode("negotiation_failed"))
        assertEquals(PurpleumeErrorCode.UNKNOWN, publicCode("brand_new_code"))
        val limited = fromWireError(JSONObject().put("code", "rate_limited").put("message", "slow down").put("retryAfter", 7))
        assertEquals(PurpleumeErrorCode.RATE_LIMITED, limited.code)
        assertEquals(7000L, limited.retryAfterMs)
        assertTrue(limited.retryable)
        assertFalse(fromWireError(JSONObject().put("code", "unauthorized")).retryable)
        assertEquals(PurpleumeErrorCode.FORBIDDEN, codeForClose(4403))
        assertEquals(PurpleumeErrorCode.CONNECTION_FAILED, codeForClose(1006))
        assertEquals(4401, closeCodeForWire("token_expired"))
        assertEquals(1011, closeCodeForWire("internal"))
        // The wire strings are the Web SDK's.
        assertEquals("device_permission_denied", PurpleumeErrorCode.DEVICE_PERMISSION_DENIED.value)
        assertEquals("reconnect_failed", DisconnectReason.RECONNECT_FAILED.value)
    }

    // --- simulcast layout and blur policy -----------------------------------

    @Test
    fun `default bitrates follow the capture size up to 4K`() {
        assertEquals(8_000_000, cameraBitrate(3840, 2160))
        assertEquals(2_500_000, cameraBitrate(1920, 1080))
        assertEquals(1_500_000, cameraBitrate(1280, 720))
        assertEquals(800_000, cameraBitrate(640, 360))
        assertEquals(400_000, cameraBitrate(320, 180))
        assertEquals(1_500_000, screenBitrate(1920, 1080))
        assertEquals(2_500_000, screenBitrate(2560, 1440))
        assertEquals(5_000_000, screenBitrate(3840, 2160))
    }

    @Test
    fun `simulcast encodings use the fixed rids, lowest first, and add up to the bitrate cap`() {
        val three = sendEncodings(true, 1280, 720, 1_500_000)
        assertEquals(listOf("q", "h", "f"), three.map { it.rid })
        assertEquals(listOf(4.0, 2.0, 1.0), three.map { it.scaleDownBy })
        // The numbers of the protocol document, and the ones the Web SDK asserts too.
        assertEquals(listOf(100_000, 300_000, 1_100_000), three.map { it.maxBitrate })
        assertEquals(listOf("h", "f"), sendEncodings(true, 640, 360, 800_000).map { it.rid })
        assertEquals(listOf(200_000, 600_000), sendEncodings(true, 640, 360, 800_000).map { it.maxBitrate })
        assertEquals(listOf<String?>(null), sendEncodings(true, 320, 180, 400_000).map { it.rid })
        val single = sendEncodings(false, 1280, 720, 1_500_000)
        assertEquals(1, single.size)
        assertNull(single[0].rid)
        assertEquals(1_500_000, single[0].maxBitrate)
        assertEquals(3, sendEncodings(true, 0, 0, null).size)
        assertEquals(listOf<Int?>(null, null, null), sendEncodings(true, 1280, 720, null).map { it.maxBitrate })
    }

    @Test
    fun `splits any total 1 to 3 to 11 or 1 to 3 into parts that add up to it`() {
        assertEquals(listOf(1, 1, 1), splitBitrate(3, 3))
        assertEquals(listOf(1, 1), splitBitrate(1, 2))
        for (total in listOf(90_000, 150_000, 300_000, 400_000, 480_000, 600_000, 800_000, 999_999, 1_500_000, 2_500_000, 7_777_777)) {
            val three = splitBitrate(total, 3)
            assertEquals(total, three.sum())
            assertEquals(total / 15, three[0])
            assertEquals((total.toLong() * 3 / 15).toInt(), three[1])
            assertEquals(listOf(total / 4, total - total / 4), splitBitrate(total, 2))
            assertEquals(listOf(total), splitBitrate(total, 1))
        }
        assertEquals(listOf(100_000, 300_000, 1_100_000), splitBitrate(1_500_000, 3))
        assertEquals(listOf(60_000, 180_000, 660_000), splitBitrate(900_000, 3))
        assertEquals(listOf(200_000, 600_000), splitBitrate(800_000, 2))
        // No overflow far above any real limit.
        assertEquals(2_000_000_000, splitBitrate(2_000_000_000, 3).sum())
    }

    @Test
    fun `chooses the number of layers from the shorter side of the capture`() {
        assertEquals(listOf(1, 1, 1), listOf(layerCount(320, 180), layerCount(480, 269), layerCount(269, 1000)))
        assertEquals(listOf(2, 2, 2, 2), listOf(layerCount(480, 270), layerCount(640, 360), layerCount(960, 539), layerCount(360, 640)))
        assertEquals(listOf(3, 3, 3, 3), listOf(layerCount(960, 540), layerCount(1280, 720), layerCount(1920, 1080), layerCount(720, 1280)))
        // A size that cannot be read: three layers, announced without sizes.
        assertEquals(3, layerCount(0, 0))
    }

    @Test
    fun `announces intended layer sizes - capture over the scale, rounded down to even`() {
        fun layers(w: Int, h: Int) = intendedLayers(sendEncodings(true, w, h, 1_500_000), w, h)
        assertEquals(listOf(TrackLayer("q", 320, 180), TrackLayer("h", 640, 360), TrackLayer("f", 1280, 720)), layers(1280, 720))
        assertEquals(listOf(TrackLayer("h", 320, 180), TrackLayer("f", 640, 360)), layers(640, 360))
        assertEquals(listOf(TrackLayer("h", 426, 240), TrackLayer("f", 854, 480)), layers(854, 480))
        assertEquals(listOf(TrackLayer("q", 340, 192), TrackLayer("h", 682, 384), TrackLayer("f", 1366, 770)), layers(1366, 770))
        assertEquals(listOf(TrackLayer("q"), TrackLayer("h"), TrackLayer("f")), layers(0, 0))
        // A single encoding announces nothing.
        assertNull(layers(426, 240))
        assertNull(intendedLayers(sendEncodings(false, 1280, 720, 1_500_000), 1280, 720))
    }

    @Test
    fun `follows the reconnect schedule of protocol section 4_6`() {
        // 300 ms initial, factor 2, 5 s cap, full jitter, 10 attempts: the defaults, and the Web SDK's.
        assertEquals(ReconnectPolicy(maxAttempts = 10, initialDelayMs = 300, maxDelayMs = 5000), ReconnectPolicy())
        val p = resolvePolicy(ReconnectPolicy())!!
        val attempts = (1..p.maxAttempts).toList()
        assertEquals(
            listOf<Long>(300, 600, 1200, 2400, 4800, 5000, 5000, 5000, 5000, 5000),
            attempts.map { reconnectDelay(CloseAction.Resume, it, p, null) { 1.0 } },
        )
        assertEquals(List(10) { 0L }, attempts.map { reconnectDelay(CloseAction.Resume, it, p, null) { 0.0 } })
        assertEquals(600L, reconnectDelay(CloseAction.Resume, 3, p, null) { 0.5 })
    }

    @Test
    fun `treats rate limiting the same wherever it shows`() {
        assertEquals(CloseAction.RateLimited, classifyClose(4429))
        val p = resolvePolicy(ReconnectPolicy())!!
        // Never earlier than the server asked, at least one second, plus the usual backoff.
        assertEquals(7600L, reconnectDelay(CloseAction.RateLimited, 2, p, 7000) { 1.0 })
        assertEquals(1300L, reconnectDelay(CloseAction.RateLimited, 1, p, 200) { 1.0 })
        // An HTTP 429 on the upgrade (the per-IP limit, shared with WHIP) is a socket that never
        // opened: code 1006 and the plain backoff, exactly as a browser sees it.
        assertEquals(CloseAction.Resume, classifyClose(1006))
        val wire = fromWireError(JSONObject().put("code", "rate_limited").put("message", "slow down").put("retryAfter", 3))
        assertEquals(PurpleumeErrorCode.RATE_LIMITED, wire.code)
        assertTrue(wire.retryable)
        assertEquals(3000L, wire.retryAfterMs)
        assertNull(wire.reason)
    }

    @Test
    fun `keeps error reason as the server wrote it and closes a refused join for good`() {
        val e = fromWireError(JSONObject().put("code", "forbidden").put("message", "no").put("reason", "moderation_unavailable_in_region"))
        assertEquals(PurpleumeErrorCode.FORBIDDEN, e.code)
        assertEquals("moderation_unavailable_in_region", e.reason)
        assertFalse(e.retryable)
        assertEquals("new_reason", fromWireError(JSONObject().put("code", "forbidden").put("reason", "new_reason")).reason)
        assertNull(fromWireError(JSONObject().put("code", "forbidden").put("reason", 7)).reason)
        assertNull(fromWireError(JSONObject().put("code", "forbidden").put("reason", "")).reason)
        // The close frame may be lost: a fatal `forbidden` alone must still mean "do not retry".
        assertEquals(4403, closeCodeForWire("forbidden"))
        assertEquals(CloseAction.Final(DisconnectReason.FORBIDDEN), classifyClose(closeCodeForWire("forbidden")))
    }

    @Test
    fun `a cover keeps frames flowing only when uncovered or really blurred`() {
        assertEquals(ViewTreatment(rendering = true, effect = false), treatmentFor(Cover.NONE, BlurMode.RENDER_EFFECT))
        assertEquals(ViewTreatment(rendering = true, effect = true), treatmentFor(Cover.BLUR, BlurMode.RENDER_EFFECT))
        // Blur where no effect can reach the pixels is the black placeholder.
        assertEquals(ViewTreatment(rendering = false, effect = false), treatmentFor(Cover.BLUR, BlurMode.PLACEHOLDER))
        // A withheld track is a placeholder everywhere, never a blur.
        assertEquals(ViewTreatment(rendering = false, effect = false), treatmentFor(Cover.PLACEHOLDER, BlurMode.RENDER_EFFECT))
        assertEquals(ViewTreatment(rendering = false, effect = false), treatmentFor(Cover.PLACEHOLDER, BlurMode.PLACEHOLDER))

        fun cover(state: TrackModerationState, action: ModerationAction?, own: ModerationFailMode?, room: ModerationFailMode) =
            coverFor(TrackKind.VIDEO, state, action, own, room)
        assertEquals(Cover.BLUR, cover(TrackModerationState.FLAGGED, ModerationAction.BLUR, null, ModerationFailMode.OPEN))
        assertEquals(Cover.PLACEHOLDER, cover(TrackModerationState.FLAGGED, ModerationAction.BLOCK, null, ModerationFailMode.OPEN))
        assertEquals(Cover.NONE, cover(TrackModerationState.FLAGGED, ModerationAction.NOTIFY, null, ModerationFailMode.CLOSED))
        assertEquals(Cover.PLACEHOLDER, cover(TrackModerationState.UNAVAILABLE, null, null, ModerationFailMode.CLOSED))
        assertEquals(Cover.NONE, cover(TrackModerationState.UNAVAILABLE, null, null, ModerationFailMode.OPEN))
        // The fail mode a trackModerationStatus gave for the track wins over the room's.
        assertEquals(Cover.PLACEHOLDER, cover(TrackModerationState.UNAVAILABLE, null, ModerationFailMode.CLOSED, ModerationFailMode.OPEN))
        assertEquals(Cover.NONE, cover(TrackModerationState.UNAVAILABLE, null, ModerationFailMode.OPEN, ModerationFailMode.CLOSED))
        assertEquals(Cover.NONE, cover(TrackModerationState.CLEAR, null, ModerationFailMode.CLOSED, ModerationFailMode.CLOSED))
        assertEquals(Cover.NONE, coverFor(TrackKind.AUDIO, TrackModerationState.UNAVAILABLE, null, null, ModerationFailMode.CLOSED))
    }

    @Test
    fun `blur uses RenderEffect only where it can reach the pixels`() {
        assertEquals(BlurMode.RENDER_EFFECT, blurModeFor(31, isTextureView = true))
        assertEquals(BlurMode.RENDER_EFFECT, blurModeFor(36, isTextureView = true))
        assertEquals(BlurMode.PLACEHOLDER, blurModeFor(30, isTextureView = true))
        assertEquals(BlurMode.PLACEHOLDER, blurModeFor(24, isTextureView = false))
        // A SurfaceView's surface is composited outside the view tree: an effect would leave it sharp.
        assertEquals(BlurMode.PLACEHOLDER, blurModeFor(34, isTextureView = false))
    }
}
