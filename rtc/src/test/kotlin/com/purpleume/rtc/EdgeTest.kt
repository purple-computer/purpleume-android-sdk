package com.purpleume.rtc

import com.purpleume.rtc.internal.EdgeChooser
import com.purpleume.rtc.internal.EdgeMeasurement
import com.purpleume.rtc.internal.SocketFactory
import com.purpleume.rtc.internal.edgeScore
import com.purpleume.rtc.internal.parseServerLoad
import com.purpleume.rtc.internal.parseServerTiming
import com.purpleume.rtc.internal.rankEndpoints
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Choosing among a region's edge media nodes, its cores (a cover) and its own URL
 * ([ConnectOptions.edge]), and what the room does with the choice. Mirrors sdk/js/test/edge.test.ts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EdgeTest {
    private companion object {
        const val HOME = "wss://sjc.rtc.purpleume.com/rtc?v=1"
        const val E1 = "wss://sjc-e1.rtc.purpleume.com/rtc?v=1"
        const val E2 = "wss://sjc-e2.rtc.purpleume.com/rtc?v=1"

        /** The cores of global: Fremont (the same node as HOME) and Amsterdam. */
        const val C1 = HOME
        const val C2 = "wss://ams.rtc.purpleume.com/rtc?v=1"
        const val GHOME = "wss://global.rtc.purpleume.com/rtc?v=1"
        val PING = mapOf(
            HOME to "https://sjc.rtc.purpleume.com/ping",
            E1 to "https://sjc-e1.rtc.purpleume.com/ping",
            E2 to "https://sjc-e2.rtc.purpleume.com/ping",
            C2 to "https://ams.rtc.purpleume.com/ping",
        )

        fun region(edges: List<String> = listOf(E1, E2)) = RegionInfo(
            id = "sjc",
            name = "San Jose, US",
            status = "available",
            pingUrl = PING.getValue(HOME),
            moderationMode = "local",
            moderationProcessedIn = null,
            // As the server lists them: without the protocol version.
            rtcUrl = HOME.removeSuffix("?v=1"),
            edges = edges.mapIndexed { i, url -> EdgeInfo("sjc-e${i + 1}", "Edge ${i + 1}", url.removeSuffix("?v=1"), PING.getValue(url)) },
        )

        /** The global entry as described in the plan (6.1): its own URL, its cores and its edges. */
        fun globalWithCores(edges: List<String> = listOf(E1, E2), sjc: String = "available", ams: String = "available") =
            region(edges).copy(
                id = "global",
                name = "Global",
                rtcUrl = GHOME.removeSuffix("?v=1"),
                cores = listOf(
                    RegionCore("sjc", "Fremont", sjc, C1.removeSuffix("?v=1"), PING.getValue(C1)),
                    RegionCore("ams", "Amsterdam", ams, C2.removeSuffix("?v=1"), PING.getValue(C2)),
                ),
            )
    }

    /** How a node answers a measurement. */
    private sealed class Probe {
        data class Ok(val rttMs: Double, val load: Double? = null) : Probe()
        data object Fail : Probe()
        data object Hang : Probe()
    }

    private class Network(var probes: Map<String, Probe>, var regions: List<RegionInfo>? = listOf(region())) {
        var clock = 0L
        val measured = ArrayList<String>()
        var listed = 0
        val chooser = EdgeChooser(
            listRegions = {
                listed++
                regions ?: throw err(PurpleumeErrorCode.CONNECTION_FAILED, "offline")
            },
            measure = { pingUrl, _, _ ->
                measured.add(pingUrl)
                val url = PING.entries.first { it.value == pingUrl }.key
                when (val p = probes[url] ?: Probe.Fail) {
                    is Probe.Ok -> p.rttMs to p.load
                    Probe.Fail -> throw err(PurpleumeErrorCode.CONNECTION_FAILED, "unreachable")
                    Probe.Hang -> awaitCancellation()
                }
            },
            now = { clock },
        )

        suspend fun choose(exclude: List<String> = emptyList()) = chooser.choose("sjc", HOME, DEFAULT_API_URL, exclude)
        suspend fun chooseGlobal(exclude: List<String> = emptyList()) = chooser.choose("global", GHOME, DEFAULT_API_URL, exclude)
    }

    private fun urls(list: List<ConnectionInfo>) = list.map { it.url }

    private fun m(url: String, via: ConnectionVia, rtt: Double, load: Double? = null) = EdgeMeasurement(ConnectionInfo(url, via), rtt, load)

    // --- Server-Timing ---------------------------------------------------------

    @Test
    fun `server timing load is read as a percentage and never counted as server time`() {
        assertEquals(37.0, parseServerLoad("app;dur=0.4, load;dur=37")!!, 0.0)
        assertEquals(100.0, parseServerLoad("load;dur=140")!!, 0.0)
        assertEquals(12.5, parseServerLoad("LOAD;desc=\"cpu\";dur=\"12.5\"")!!, 0.0)
        assertNull(parseServerLoad("app;dur=0.4"))
        assertNull(parseServerLoad(null))
        assertEquals(0.4, parseServerTiming("app;dur=0.4, load;dur=37"), 1e-9)
        assertEquals(0.0, parseServerTiming("load;dur=37"), 0.0)
        assertEquals(1.4, parseServerTiming("app;dur=0.4, db;dur=1"), 1e-9)
    }

    // --- ranking ------------------------------------------------------------------

    @Test
    fun `the score is the median RTT plus half a millisecond per percent of load`() {
        assertEquals(60.0, edgeScore(m(E1, ConnectionVia.EDGE, 20.0, 80.0)), 0.0)
        assertEquals(40.0, edgeScore(m(E2, ConnectionVia.EDGE, 40.0)), 0.0)
        val home = ConnectionInfo(HOME, ConnectionVia.HOME)
        val list = rankEndpoints(
            home,
            listOf(m(HOME, ConnectionVia.HOME, 120.0), m(E1, ConnectionVia.EDGE, 20.0, 80.0), m(E2, ConnectionVia.EDGE, 40.0, 0.0)),
        )
        assertEquals(listOf(E2, E1, HOME), urls(list))
        assertEquals(40.0, list[0].rttMs!!, 0.0)
    }

    @Test
    fun `ranking puts edges first, then cores by RTT, avoids 90 percent load and always ends with the home`() {
        val home = ConnectionInfo(GHOME, ConnectionVia.HOME)
        // A closer core never goes before an edge that answered.
        assertEquals(
            listOf(E1, C1, C2, GHOME),
            urls(rankEndpoints(home, listOf(m(C2, ConnectionVia.CORE, 50.0), m(C1, ConnectionVia.CORE, 5.0, 99.0), m(E1, ConnectionVia.EDGE, 80.0)))),
        )
        // A loaded edge is left out when another edge answered, and kept (before the cores) when none did.
        assertEquals(listOf(E2, GHOME), urls(rankEndpoints(home, listOf(m(E1, ConnectionVia.EDGE, 5.0, 90.0), m(E2, ConnectionVia.EDGE, 60.0)))))
        assertEquals(listOf(E1, C2, GHOME), urls(rankEndpoints(home, listOf(m(E1, ConnectionVia.EDGE, 5.0, 95.0), m(C2, ConnectionVia.CORE, 1.0)))))
        assertEquals(listOf(C2, GHOME), urls(rankEndpoints(home, listOf(m(C2, ConnectionVia.CORE, 30.0)))))
        assertEquals(listOf(GHOME), urls(rankEndpoints(home, emptyList())))
    }

    // --- EdgeChooser ----------------------------------------------------------------

    @Test
    fun `picks the best score`() = runTest {
        val net = Network(mapOf(HOME to Probe.Ok(120.0), E1 to Probe.Ok(20.0, 80.0), E2 to Probe.Ok(40.0, 0.0)))
        val list = net.choose()
        assertEquals(listOf(E2, E1, HOME), urls(list))
        assertEquals(ConnectionInfo(E2, ConnectionVia.EDGE, "sjc-e2", 40.0), list[0])
    }

    @Test
    fun `prefers any answering edge to the home, which it does not even measure`() = runTest {
        val net = Network(mapOf(HOME to Probe.Ok(5.0), E1 to Probe.Ok(80.0), E2 to Probe.Ok(50.0)))
        assertEquals(listOf(E2, E1, HOME), urls(net.choose()))
        assertTrue(PING.getValue(HOME) !in net.measured)
    }

    @Test
    fun `avoids an edge at 90 percent load or more unless no other edge answers`() = runTest {
        assertEquals(listOf(E2, HOME), urls(Network(mapOf(E1 to Probe.Ok(5.0, 95.0), E2 to Probe.Ok(60.0))).choose()))
        assertEquals(listOf(E1, HOME), urls(Network(mapOf(E1 to Probe.Ok(5.0, 95.0), E2 to Probe.Fail)).choose()))
    }

    @Test
    fun `falls back to the home when every measurement or the region list fails`() = runTest {
        assertEquals(listOf(ConnectionInfo(HOME, ConnectionVia.HOME)), Network(emptyMap()).choose())
        assertEquals(listOf(ConnectionInfo(HOME, ConnectionVia.HOME)), Network(mapOf(E1 to Probe.Ok(1.0)), regions = null).choose())
        // A region the list does not know.
        assertEquals(listOf(ConnectionInfo(HOME, ConnectionVia.HOME)), Network(mapOf(E1 to Probe.Ok(1.0)), regions = emptyList()).choose())
    }

    @Test
    fun `does not measure when the region has no edges`() = runTest {
        val net = Network(mapOf(HOME to Probe.Ok(10.0)), listOf(region(emptyList())))
        assertEquals(listOf(HOME), urls(net.choose()))
        assertTrue(net.measured.isEmpty())
    }

    @Test
    fun `never takes longer than its budget`() = runTest {
        val net = Network(mapOf(HOME to Probe.Hang, E1 to Probe.Ok(10.0), E2 to Probe.Hang))
        val result = async { net.choose() }
        advanceTimeBy(1499)
        runCurrent()
        assertTrue(result.isActive)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf(E1, HOME), urls(result.await()))
    }

    @Test
    fun `remembers the decision for a minute per region`() = runTest {
        val net = Network(mapOf(HOME to Probe.Ok(100.0), E1 to Probe.Ok(10.0), E2 to Probe.Ok(50.0)))
        net.choose()
        net.choose()
        assertEquals(2, net.measured.size)
        assertEquals(1, net.listed)
        net.clock += 61_000
        net.choose()
        assertEquals(4, net.measured.size)
        assertEquals(2, net.listed)
    }

    @Test
    fun `leaves out an excluded endpoint, and a draining home goes last`() = runTest {
        val net = Network(mapOf(HOME to Probe.Ok(10.0), E1 to Probe.Ok(5.0), E2 to Probe.Ok(30.0)))
        assertEquals(listOf(E2, HOME), urls(net.choose(listOf(E1))))
        assertEquals(listOf(E1, E2, HOME), urls(net.choose(listOf(HOME))))
    }

    // --- cores (global) ---------------------------------------------------------------

    @Test
    fun `with edges and cores - the edges first even when a core is closer, then the cores by RTT, then the URL`() = runTest {
        val net = Network(
            mapOf(C1 to Probe.Ok(5.0), C2 to Probe.Ok(90.0), E1 to Probe.Ok(40.0, 50.0), E2 to Probe.Ok(50.0)),
            listOf(globalWithCores()),
        )
        val list = net.chooseGlobal()
        // E1 scores 65, E2 50.
        assertEquals(listOf(E2, E1, C1, C2, GHOME), urls(list))
        assertEquals(ConnectionInfo(C1, ConnectionVia.CORE, rttMs = 5.0, coreId = "sjc"), list[2])
        assertEquals(ConnectionInfo(GHOME, ConnectionVia.HOME), list[4])
        // Edges and cores are measured in the same round.
        assertEquals(4, net.measured.size)
    }

    @Test
    fun `connects to a core only when no edge answers, and does not remember that choice`() = runTest {
        val net = Network(mapOf(C1 to Probe.Ok(150.0), C2 to Probe.Ok(20.0)), listOf(globalWithCores()))
        val list = net.chooseGlobal()
        assertEquals(listOf(C2, C1, GHOME), urls(list))
        assertEquals(ConnectionInfo(C2, ConnectionVia.CORE, rttMs = 20.0, coreId = "ams"), list[0])
        net.chooseGlobal()
        assertEquals(8, net.measured.size)
    }

    @Test
    fun `chooses a core when the entry has no edges, and leaves out unavailable or planned cores`() = runTest {
        assertEquals(listOf(C2, C1, GHOME), urls(Network(mapOf(C1 to Probe.Ok(20.0), C2 to Probe.Ok(10.0)), listOf(globalWithCores(emptyList()))).chooseGlobal()))
        val net = Network(mapOf(C1 to Probe.Ok(20.0), C2 to Probe.Ok(10.0)), listOf(globalWithCores(emptyList(), sjc = "degraded", ams = "unavailable")))
        assertEquals(listOf(C1, GHOME), urls(net.chooseGlobal()))
        assertTrue(PING.getValue(C2) !in net.measured)
        assertEquals(
            listOf(ConnectionInfo(GHOME, ConnectionVia.HOME)),
            Network(mapOf(C1 to Probe.Ok(20.0)), listOf(globalWithCores(emptyList(), sjc = "planned", ams = "unavailable"))).chooseGlobal(),
        )
    }

    @Test
    fun `falls back to the URL of the entry when neither edges nor cores answer, or without cores`() = runTest {
        assertEquals(listOf(ConnectionInfo(GHOME, ConnectionVia.HOME)), Network(emptyMap(), listOf(globalWithCores())).chooseGlobal())
        // An older server: no cores, and no edge answers.
        val old = region().copy(id = "global")
        assertEquals(listOf(ConnectionInfo(HOME, ConnectionVia.HOME)), Network(mapOf(HOME to Probe.Ok(1.0)), listOf(old)).chooseGlobal())
    }

    @Test
    fun `leaves out an excluded core`() = runTest {
        val net = Network(mapOf(C1 to Probe.Ok(10.0), C2 to Probe.Ok(50.0)), listOf(globalWithCores(emptyList())))
        assertEquals(listOf(C2, GHOME), urls(net.chooseGlobal(listOf(C1))))
    }

    // --- the room -----------------------------------------------------------------------

    private fun Harness.depsWith(
        sockets: SocketFactory = net,
        choose: (suspend (String, String, String, List<String>, String) -> List<ConnectionInfo>)?,
    ) = RoomDeps(
        scope = roomScope,
        sockets = sockets,
        peers = peers,
        capture = capture,
        binder = binder,
        now = { scope.testScheduler.currentTime },
        random = { random },
        logSink = deps.logSink,
        platform = "android/test",
        chooseEndpoints = choose,
    )

    @Test
    fun `connects to the chosen edge and reports it in connectionInfo`() = roomTest {
        val asked = ArrayList<List<Any>>()
        val deps = depsWith { region, home, api, exclude, room ->
            asked.add(listOf(region, home, api, exclude, room))
            listOf(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1", 20.0), ConnectionInfo(HOME, ConnectionVia.HOME))
        }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        assertEquals(listOf(E1), net.sockets.map { it.url })
        assertEquals(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1", 20.0), room.connectionInfo)
        assertEquals("sjc", room.region)
        assertEquals(listOf(listOf<Any>("sjc", HOME, DEFAULT_API_URL, emptyList<String>(), "standup")), asked)
        room.disconnect()
    }

    @Test
    fun `an unreachable edge is passed over for the next endpoint`() = roomTest {
        val sockets = SocketFactory { url, listener ->
            if (url == E1) throw IllegalStateException("unreachable") else net.open(url, listener)
        }
        val deps = depsWith(sockets) { _, _, _, _, _ ->
            listOf(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1", 5.0), ConnectionInfo(HOME, ConnectionVia.HOME, rttMs = 30.0))
        }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        assertEquals(listOf(HOME), net.sockets.map { it.url })
        assertEquals(ConnectionVia.HOME, room.connectionInfo.via)
        room.disconnect()
    }

    @Test
    fun `edge OFF and an explicit rtcUrl connect without choosing`() = roomTest {
        var calls = 0
        val deps = depsWith { _, _, _, _, _ ->
            calls++
            listOf(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1"))
        }
        val off = Room.connectWith(makeToken(), ConnectOptions(edge = EdgeMode.OFF), deps)
        assertEquals(ConnectionInfo(HOME, ConnectionVia.HOME), off.connectionInfo)
        off.disconnect()
        val local = Room.connectWith(makeToken(), ConnectOptions(rtcUrl = "https://localhost:8443"), deps)
        assertEquals(ConnectionInfo("wss://localhost:8443/rtc?v=1", ConnectionVia.HOME), local.connectionInfo)
        local.disconnect()
        assertEquals(0, calls)
    }

    @Test
    fun `a drained node is left for another endpoint of the region`() = roomTest {
        val asked = ArrayList<List<String>>()
        val deps = depsWith { _, _, _, exclude, _ ->
            asked.add(exclude)
            if (exclude.isEmpty()) {
                listOf(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1", 5.0), ConnectionInfo(HOME, ConnectionVia.HOME, rttMs = 30.0))
            } else {
                listOf(ConnectionInfo(HOME, ConnectionVia.HOME, rttMs = 30.0))
            }
        }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        room.eventTap = { events.add(it) }
        assertEquals(E1, ws.url)
        ws.serverClose(4002)
        settle()
        advance(250)
        assertEquals(listOf(E1, HOME), net.sockets.map { it.url })
        assertEquals(listOf(emptyList(), listOf(E1)), asked)
        assertEquals(ConnectionInfo(HOME, ConnectionVia.HOME, rttMs = 30.0), room.connectionInfo)
        assertEquals(RoomState.CONNECTED, room.state.value)
        room.disconnect()
    }

    @Test
    fun `on an edge, a dropped connection is resumed on the same edge - nothing is chosen again`() = roomTest {
        var calls = 0
        val deps = depsWith { _, _, _, _, _ ->
            calls++
            listOf(ConnectionInfo(E1, ConnectionVia.EDGE, "sjc-e1", 20.0), ConnectionInfo(C2, ConnectionVia.CORE, rttMs = 30.0, coreId = "ams"))
        }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        ws.serverClose(1006)
        advance(150)
        settle()
        assertEquals(listOf(E1, E1), net.sockets.map { it.url })
        assertTrue(ws.sentOf("join").single().has("resume"))
        assertEquals(1, calls)
        assertEquals(RoomState.CONNECTED, room.state.value)
        room.disconnect()
    }

    @Test
    fun `on a core, a dropped connection chooses again without it and joins as a new session`() = roomTest {
        val asked = ArrayList<List<String>>()
        val deps = depsWith { _, _, _, exclude, _ ->
            asked.add(exclude)
            if (exclude.isEmpty()) {
                listOf(ConnectionInfo(C2, ConnectionVia.CORE, rttMs = 20.0, coreId = "ams"), ConnectionInfo(GHOME, ConnectionVia.HOME))
            } else {
                // The edges answer again.
                listOf(ConnectionInfo(E2, ConnectionVia.EDGE, "sjc-e2", 30.0), ConnectionInfo(GHOME, ConnectionVia.HOME))
            }
        }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        assertEquals(ConnectionVia.CORE, room.connectionInfo.via)
        ws.serverClose(1006)
        settle()
        advance(250)
        settle()
        assertEquals(listOf(C2, E2), net.sockets.map { it.url })
        assertEquals(listOf(emptyList(), listOf(C2)), asked)
        assertTrue(!ws.sentOf("join").single().has("resume"))
        assertEquals(ConnectionInfo(E2, ConnectionVia.EDGE, "sjc-e2", 30.0), room.connectionInfo)
        assertEquals(RoomState.CONNECTED, room.state.value)
        room.disconnect()
    }

    @Test
    fun `a failing chooser means the home`() = roomTest {
        val deps = depsWith { _, _, _, _, _ -> throw IllegalStateException("boom") }
        val room = Room.connectWith(makeToken(), ConnectOptions(), deps)
        assertEquals(ConnectionInfo(HOME, ConnectionVia.HOME), room.connectionInfo)
        room.disconnect()
    }

    // --- the join carries the token --------------------------------------

    @Test
    fun `a plain ws node in the region list is not used unless the list came over plain http`() = runTest {
        val plain = "ws://sjc-e3.rtc.purpleume.com/rtc?v=1"
        val listed = region().let {
            it.copy(
                rtcUrl = "http://sjc.rtc.purpleume.com/rtc",
                edges = it.edges + EdgeInfo("sjc-e3", "Edge 3", plain.removeSuffix("?v=1"), "https://sjc-e3.rtc.purpleume.com/ping"),
            )
        }
        fun chooser() = EdgeChooser(listRegions = { listOf(listed) }, measure = { _, _, _ -> 10.0 to null }, now = { 0L })

        val secure = urls(chooser().choose("sjc", HOME, DEFAULT_API_URL))
        assertTrue("no plain node: $secure", secure.none { it.startsWith("ws://") })
        assertEquals("the plain home falls back to the token's region", HOME, secure.last())
        assertTrue(secure.containsAll(listOf(E1, E2)))

        // A region list from a local development server over plain HTTP may name plain nodes.
        val dev = urls(chooser().choose("sjc", HOME, "http://localhost:8080"))
        assertTrue(dev.contains(plain))
        assertEquals("ws://sjc.rtc.purpleume.com/rtc?v=1", dev.last())
    }
}
