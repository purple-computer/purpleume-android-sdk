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

/** One endpoint that answered: its median round-trip time and the load it reported. */
internal data class EdgeMeasurement(val endpoint: ConnectionInfo, val rttMs: Double, val loadPct: Double?)

/** RTT plus 0.5 ms per percent of load. */
internal fun edgeScore(m: EdgeMeasurement): Double = m.rttMs + LOAD_WEIGHT_MS * loadOf(m)

private fun loadOf(m: EdgeMeasurement): Double = m.loadPct?.takeIf { it.isFinite() } ?: 0.0

/**
 * Order the endpoints that answered, best first:
 * 1. the edges, by score (edges at 90 % load or more only when no other edge answered);
 * 2. the cores, by RTT alone: a cover, first only when no edge answered;
 * 3. [home] (the region's URL), always, as the last resort.
 * Measurements of the home itself are ignored: it is never preferred to an edge or a core.
 */
internal fun rankEndpoints(home: ConnectionInfo, measured: List<EdgeMeasurement>): List<ConnectionInfo> {
    val edges = measured.filter { it.endpoint.via == ConnectionVia.EDGE }
    val fine = edges.filter { loadOf(it) < OVERLOADED_PCT }
    // Stable: equal scores keep the order they were measured in.
    val usableEdges = (fine.ifEmpty { edges }).sortedBy { edgeScore(it) }
    val cores = measured.filter { it.endpoint.via == ConnectionVia.CORE }.sortedBy { it.rttMs }
    val endpoints = (usableEdges + cores).map { it.endpoint.copy(rttMs = it.rttMs) }.toMutableList()
    endpoints.add(home)
    return endpoints
}

/** A listed core that can take users. */
internal fun coreUsable(status: String): Boolean = status == "available" || status == "degraded"

/** A listed signaling URL in the form the SDK connects to (`wss://.../rtc?v=1`), or `null` when unusable. */
internal fun wsUrlOrNull(u: String?): String? {
    if (u.isNullOrEmpty()) return null
    return try {
        overrideUrl(u)
    } catch (e: Exception) {
        null
    }
}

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
    private class Candidate(val endpoint: ConnectionInfo, val pingUrl: String?)

    private val lock = Any()
    private val regionsCache = HashMap<String, Pair<Long, List<RegionInfo>>>()
    private val decisions = HashMap<String, Pair<Long, List<ConnectionInfo>>>()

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
     */
    suspend fun choose(
        region: String,
        homeUrl: String,
        apiUrl: String,
        exclude: List<String> = emptyList(),
        budgetMs: Long = EDGE_BUDGET_MS,
    ): List<ConnectionInfo> {
        val api = apiUrl.trimEnd('/')
        val key = "$api $region"
        val fallback = listOf(ConnectionInfo(homeUrl, ConnectionVia.HOME))
        if (exclude.isEmpty()) {
            synchronized(lock) {
                val hit = decisions[key]
                if (hit != null && now() - hit.first < DECISION_TTL_MS) return hit.second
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
            val h = ConnectionInfo(wsUrlOrNull(info.rtcUrl) ?: homeUrl, ConnectionVia.HOME)
            home = h
            val seen = mutableListOf(h.url)
            fun fresh(url: String): Boolean {
                if (excluded(url) || seen.any { sameUrl(it, url) }) return false
                seen.add(url)
                return true
            }
            val cores = info.cores.mapNotNull { c ->
                val url = wsUrlOrNull(c.rtcUrl) ?: return@mapNotNull null
                if (!coreUsable(c.status) || !fresh(url)) null else Candidate(ConnectionInfo(url, ConnectionVia.CORE, coreId = c.id), c.pingUrl)
            }
            val edges = info.edges.mapNotNull { e ->
                val url = wsUrlOrNull(e.rtcUrl) ?: return@mapNotNull null
                if (!fresh(url)) null else Candidate(ConnectionInfo(url, ConnectionVia.EDGE, e.id), e.pingUrl)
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
                            slots.set(i, EdgeMeasurement(c.endpoint, rtt, load))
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
        val endpoints = rankEndpoints(h, ok)
        // Only a choice of an edge is remembered: a fall-back to a core or to the region's URL is
        // looked at again on the next connect, so that users go back to an edge once one answers.
        if (endpoints[0].via == ConnectionVia.EDGE) synchronized(lock) { decisions[key] = now() to endpoints }
        return endpoints
    }
}
