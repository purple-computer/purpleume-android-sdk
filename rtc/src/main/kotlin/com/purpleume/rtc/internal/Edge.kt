package com.purpleume.rtc.internal

import com.purpleume.rtc.ConnectionInfo
import com.purpleume.rtc.ConnectionVia
import com.purpleume.rtc.RegionInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReferenceArray

// Choosing where to connect inside a region: one of its edge media nodes normally, one of its
// cores (Fremont, Amsterdam) only as a cover when no edge can be used, and the region's own URL as
// the last resort. Edges and cores accept the same token and speak the same protocol, so the
// choice is only about the network path and how busy each node is.
//
// Nothing here may hold up a connect for long or make it fail: whatever goes wrong (the region
// list, a measurement) ends at the region's URL. Same rules as the Web SDK (sdk/js/src/edge.ts).

/** Total time for the lookup and the measurements. */
internal const val EDGE_BUDGET_MS = 1500L
internal const val EDGE_SAMPLES = 3

/** Score penalty per percent of load. */
internal const val LOAD_WEIGHT_MS = 0.5

/** An edge at or above this load is avoided unless no other edge answers. */
internal const val OVERLOADED_PCT = 90.0
private const val REGIONS_TTL_MS = 30_000L
private const val DECISION_TTL_MS = 60_000L

/**
 * One endpoint that answered: its median round-trip time and the load it reported, and for an
 * edge its location ([com.purpleume.rtc.EdgeInfo.pop]).
 */
internal data class EdgeMeasurement(val endpoint: ConnectionInfo, val rttMs: Double, val loadPct: Double?, val pop: String? = null)

/** RTT plus 0.5 ms per percent of load. */
internal fun edgeScore(m: EdgeMeasurement): Double = m.rttMs + LOAD_WEIGHT_MS * loadOf(m)

private fun loadOf(m: EdgeMeasurement): Double = m.loadPct?.takeIf { it.isFinite() } ?: 0.0

// Room placement inside a location. A location (pop) may hold
// several edges with the same round-trip time. Left to RTT and load, the participants of one room
// would spread over them and the edges would have to relay the room to each other. Instead every
// client orders the edges of one location by the same rendezvous weight of the room name, so the
// participants of a room meet on one edge, and the rooms of a location spread over its edges.
// Every SDK computes the same weight: sdk/go/testdata/edge_placement_vectors.json holds the
// vectors (src/test/resources keeps a copy).

/**
 * The rendezvous weight of an edge for a room, as an unsigned 32-bit value: FNV-1a (32 bits) over
 * the UTF-8 bytes of [room], a line feed and [edgeId], then the MurmurHash3 finaliser.
 */
internal fun placementWeight(room: String, edgeId: String): Long {
    var h = 0x811c9dc5.toInt()
    fun add(b: Byte) {
        h = (h xor (b.toInt() and 0xFF)) * 0x01000193
    }
    room.toByteArray(Charsets.UTF_8).forEach(::add)
    add('\n'.code.toByte())
    edgeId.toByteArray(Charsets.UTF_8).forEach(::add)
    h = h xor (h ushr 16)
    h *= 0x85ebca6b.toInt()
    h = h xor (h ushr 13)
    h *= 0xc2b2ae35.toInt()
    h = h xor (h ushr 16)
    return h.toLong() and 0xFFFFFFFFL
}

/** An edge that answered, as [rankEdges] needs it. */
internal class PlacedEdge(val id: String, val pop: String?, val score: Double)

/**
 * Order edges that answered: locations by their best (lowest) score, and inside a location the
 * edges by their weight for [room] (highest first, then by id), or by score when [room] is empty.
 * An edge without a pop is a location of its own. Returns indexes into [edges].
 */
internal fun rankEdges(edges: List<PlacedEdge>, room: String): List<Int> {
    class Group(var best: Double, val members: MutableList<Int>)
    val groups = ArrayList<Group>()
    val byPop = HashMap<String, Group>()
    edges.forEachIndexed { i, e ->
        // A NUL cannot appear in a pop: an edge without one gets a group of its own.
        val pop = e.pop?.ifEmpty { null } ?: "\u0000${e.id}"
        val g = byPop.getOrPut(pop) { Group(e.score, ArrayList()).also { groups.add(it) } }
        g.best = minOf(g.best, e.score)
        g.members.add(i)
    }
    // Stable sorts: ties keep the order the edges came in.
    val inside: Comparator<Int> = if (room.isEmpty()) {
        compareBy { edges[it].score }
    } else {
        Comparator { a, b ->
            val wa = placementWeight(room, edges[a].id)
            val wb = placementWeight(room, edges[b].id)
            if (wa != wb) wb.compareTo(wa) else edges[a].id.compareTo(edges[b].id)
        }
    }
    return groups.sortedBy { it.best }.flatMap { it.members.sortedWith(inside) }
}

/**
 * Order the endpoints that answered, best first:
 * 1. the edges, by location and the room's place in it ([rankEdges]; edges at 90 % load or more
 *    only when no other edge answered);
 * 2. the cores, by RTT alone: a cover, first only when no edge answered;
 * 3. [home] (the region's URL), always, as the last resort.
 * Measurements of the home itself are ignored: it is never preferred to an edge or a core.
 */
internal fun rankEndpoints(home: ConnectionInfo, measured: List<EdgeMeasurement>, room: String = ""): List<ConnectionInfo> {
    val edges = measured.filter { it.endpoint.via == ConnectionVia.EDGE }
    val fine = edges.filter { loadOf(it) < OVERLOADED_PCT }.ifEmpty { edges }
    // Stable: equal scores keep the order they were measured in.
    val placed = fine.map { PlacedEdge(it.endpoint.edgeId ?: it.endpoint.url, it.pop, edgeScore(it)) }
    val usableEdges = rankEdges(placed, room).map { fine[it] }
    val cores = measured.filter { it.endpoint.via == ConnectionVia.CORE }.sortedBy { it.rttMs }
    val endpoints = (usableEdges + cores).map { it.endpoint.copy(rttMs = it.rttMs) }.toMutableList()
    endpoints.add(home)
    return endpoints
}

/** A listed core that can take users. */
internal fun coreUsable(status: String): Boolean = status == "available" || status == "degraded"

/**
 * A listed signaling URL in the form the SDK connects to (`wss://.../rtc?v=1`), or `null` when
 * unusable. With [secureOnly], a plain `ws://` / `http://` one is unusable too: the join carries
 * the token.
 */
internal fun wsUrlOrNull(u: String?, secureOnly: Boolean = false): String? {
    if (u.isNullOrEmpty()) return null
    return try {
        overrideUrl(u).takeIf { !secureOnly || it.startsWith("wss://") }
    } catch (e: Exception) {
        null
    }
}

/**
 * Whether the region list fetched from [apiUrl] may only send the SDK to `wss://` nodes: always,
 * unless the list itself came over plain HTTP (a local development server).
 */
internal fun listWantsSecure(apiUrl: String): Boolean = !apiUrl.trim().lowercase().startsWith("http://")

internal fun sameUrl(a: String, b: String): Boolean = (wsUrlOrNull(a) ?: a) == (wsUrlOrNull(b) ?: b)

/**
 * Picks where to connect in a region, with the region list and the decisions cached. One
 * instance serves the whole process ([com.purpleume.rtc.defaultEdgeChooser]); tests make their own.
 */
internal class EdgeChooser(
    private val listRegions: suspend (apiUrl: String) -> List<RegionInfo>,
    /** Median RTT in ms and the reported load in percent (or `null`); throws when the node does not answer. */
    private val measure: suspend (pingUrl: String, samples: Int, timeoutMs: Long) -> Pair<Double, Double?>,
    private val now: () -> Long,
) {
    private class Candidate(val endpoint: ConnectionInfo, val pingUrl: String?, val pop: String? = null)

    private val lock = Any()
    private val regionsCache = HashMap<String, Pair<Long, List<RegionInfo>>>()
    /** Measurements per region, not orders: the order depends on the room ([rankEndpoints]). */
    private class Decision(val at: Long, val home: ConnectionInfo, val measured: List<EdgeMeasurement>)
    private val decisions = HashMap<String, Decision>()

    /** Forget cached region lists and decisions. */
    fun reset() = synchronized(lock) {
        regionsCache.clear()
        decisions.clear()
    }

    private suspend fun regionsFor(apiUrl: String): List<RegionInfo> {
        synchronized(lock) {
            val hit = regionsCache[apiUrl]
            if (hit != null && now() - hit.first < REGIONS_TTL_MS) return hit.second
        }
        val regions = listRegions(apiUrl)
        synchronized(lock) { regionsCache[apiUrl] = now() to regions }
        return regions
    }

    /**
     * The endpoints to try in [region], best first ([rankEndpoints]): the edges that answered,
     * then the cores that answered, then the region's URL, always last. Never throws except for
     * cancellation of the caller.
     *
     * @param homeUrl URL of the region derived from the token, used when the region list has none.
     * @param exclude signaling URLs to avoid (a draining node, a lost core).
     * @param room the room of the token: inside a location, all participants of a room are sent
     *   to the same edge ([rankEdges]). Empty: by score.
     */
    suspend fun choose(
        region: String,
        homeUrl: String,
        apiUrl: String,
        exclude: List<String> = emptyList(),
        budgetMs: Long = EDGE_BUDGET_MS,
        room: String = "",
    ): List<ConnectionInfo> {
        val api = apiUrl.trimEnd('/')
        val key = "$api $region"
        val fallback = listOf(ConnectionInfo(homeUrl, ConnectionVia.HOME))
        if (exclude.isEmpty()) {
            synchronized(lock) {
                val hit = decisions[key]
                if (hit != null && now() - hit.at < DECISION_TTL_MS) return rankEndpoints(hit.home, hit.measured, room)
            }
        }
        val budget = if (budgetMs > 0) budgetMs else EDGE_BUDGET_MS
        fun excluded(url: String) = exclude.any { sameUrl(it, url) }

        // Filled in as far as the budget allows.
        var home: ConnectionInfo? = null
        var results = AtomicReferenceArray<EdgeMeasurement?>(0)
        withTimeoutOrNull(budget) {
            val regions = try {
                regionsFor(api)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                return@withTimeoutOrNull
            }
            val info = regions.firstOrNull { it.id == region } ?: return@withTimeoutOrNull
            val secure = listWantsSecure(api)
            val h = ConnectionInfo(wsUrlOrNull(info.rtcUrl, secure) ?: homeUrl, ConnectionVia.HOME)
            home = h
            val seen = mutableListOf(h.url)
            fun fresh(url: String): Boolean {
                if (excluded(url) || seen.any { sameUrl(it, url) }) return false
                seen.add(url)
                return true
            }
            val cores = info.cores.mapNotNull { c ->
                val url = wsUrlOrNull(c.rtcUrl, secure) ?: return@mapNotNull null
                if (!coreUsable(c.status) || !fresh(url)) null else Candidate(ConnectionInfo(url, ConnectionVia.CORE, coreId = c.id), c.pingUrl)
            }
            val edges = info.edges.mapNotNull { e ->
                val url = wsUrlOrNull(e.rtcUrl, secure) ?: return@mapNotNull null
                if (!fresh(url)) null else Candidate(ConnectionInfo(url, ConnectionVia.EDGE, e.id), e.pingUrl, e.pop)
            }
            // Nothing to choose between: no need to measure.
            if (edges.isEmpty() && cores.isEmpty()) return@withTimeoutOrNull
            // Edges and cores are measured together, so that falling back to a core costs no
            // second round of measurements.
            val list = edges + cores
            val slots = AtomicReferenceArray<EdgeMeasurement?>(list.size)
            results = slots
            coroutineScope {
                list.forEachIndexed { i, c ->
                    val ping = c.pingUrl
                    if (ping.isNullOrEmpty()) return@forEachIndexed
                    launch {
                        try {
                            val (rtt, load) = measure(ping, EDGE_SAMPLES, budget)
                            slots.set(i, EdgeMeasurement(c.endpoint, rtt, load, c.pop))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            // A failure excludes the candidate.
                        }
                    }
                }
            }
        }

        val h = home ?: return fallback
        val ok = (0 until results.length()).mapNotNull { results.get(it) }
        val endpoints = rankEndpoints(h, ok, room)
        // Only a choice of an edge is remembered: a fall-back to a core or to the region's URL is
        // looked at again on the next connect, so that users go back to an edge once one answers.
        // The measurements are remembered, not the order: the next connect may be to another room.
        if (endpoints[0].via == ConnectionVia.EDGE) synchronized(lock) { decisions[key] = Decision(now(), h, ok) }
        return endpoints
    }
}
