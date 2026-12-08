package com.purpleume.rtc

import com.purpleume.rtc.internal.EdgeChooser
import com.purpleume.rtc.internal.isRegionId
import com.purpleume.rtc.internal.parseServerLoad
import com.purpleume.rtc.internal.parseServerTiming
import com.purpleume.rtc.internal.round2
import com.purpleume.rtc.internal.summarizeRtt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** REST API base URL used by [listRegions] and [measureRtt]. */
const val DEFAULT_API_URL = "https://api.purpleume.com"

private const val LIST_TIMEOUT_MS = 10_000L

/** Times the request/response exchange itself, without DNS, TCP and TLS setup. */
private class ExchangeTimer : EventListener() {
    @Volatile
    var requestStart = 0L

    @Volatile
    var responseStart = 0L

    override fun requestHeadersStart(call: Call) {
        requestStart = System.nanoTime()
    }

    override fun responseHeadersStart(call: Call) {
        responseStart = System.nanoTime()
    }
}

private val baseClient: OkHttpClient by lazy { OkHttpClient.Builder().cache(null).build() }

private suspend fun timedGet(client: OkHttpClient, url: String, timeoutMs: Long, timer: ExchangeTimer? = null): Response {
    val c = client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).apply { if (timer != null) eventListener(timer) }.build()
    val request = try {
        Request.Builder().url(url).header("Cache-Control", "no-store").get().build()
    } catch (e: IllegalArgumentException) {
        throw err(PurpleumeErrorCode.INVALID_REQUEST, "not a valid URL", e)
    }
    return suspendCancellableCoroutine { cont ->
        val call = c.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(
                    if (e is InterruptedIOException) err(PurpleumeErrorCode.TIMEOUT, "no response within $timeoutMs ms", e)
                    else err(PurpleumeErrorCode.CONNECTION_FAILED, "the request failed", e),
                )
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isCancelled) response.close() else cont.resume(response)
            }
        })
    }
}

internal suspend fun listRegionsWith(client: OkHttpClient, apiUrl: String): List<RegionInfo> = withContext(Dispatchers.IO) {
    val res = timedGet(client, apiUrl.trimEnd('/') + "/v1/regions", LIST_TIMEOUT_MS)
    res.use {
        if (it.code == 429) {
            val after = it.header("Retry-After")?.toDoubleOrNull()
            throw err(PurpleumeErrorCode.RATE_LIMITED, "too many requests", retryAfterMs = after?.takeIf { a -> a > 0 }?.let { a -> (a * 1000).toLong() })
        }
        if (!it.isSuccessful) throw err(PurpleumeErrorCode.CONNECTION_FAILED, "the region list could not be loaded (HTTP ${it.code})")
        val data = try {
            JSONObject(it.body?.string() ?: "").optJSONArray("data")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw err(PurpleumeErrorCode.CONNECTION_FAILED, "the region list is not valid JSON", e)
        } ?: throw err(PurpleumeErrorCode.CONNECTION_FAILED, "the region list has an unexpected shape")
        (0 until data.length()).mapNotNull { i ->
            val r = data.optJSONObject(i) ?: return@mapNotNull null
            val id = r.opt("id") as? String ?: return@mapNotNull null
            val pingUrl = r.opt("pingUrl") as? String ?: return@mapNotNull null
            val mod = r.optJSONObject("moderation")
            val status = r.opt("status") as? String
            RegionInfo(
                id = id,
                name = r.opt("name") as? String ?: id,
                // An unknown status is safest read as "cannot be used".
                status = status?.takeIf { s -> s == "available" || s == "degraded" || s == "planned" } ?: "unavailable",
                pingUrl = pingUrl,
                moderationMode = (mod?.opt("mode") as? String)?.takeIf { m -> m == "local" || m == "remote" } ?: "none",
                moderationProcessedIn = mod?.opt("processedIn") as? String,
                rtcUrl = (r.opt("rtcUrl") as? String)?.ifEmpty { null },
                edges = parseEdges(r.optJSONArray("edges")),
                // Older servers list no cores.
                cores = parseCores(r.optJSONArray("cores")),
            )
        }
    }
}

private fun parseEdges(raw: JSONArray?): List<EdgeInfo> {
    raw ?: return emptyList()
    return (0 until raw.length()).mapNotNull { i ->
        val e = raw.optJSONObject(i) ?: return@mapNotNull null
        val id = (e.opt("id") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        val rtcUrl = (e.opt("rtcUrl") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        val pingUrl = (e.opt("pingUrl") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        // The server lists available edges only; anything else it may add later is not usable.
        val status = e.opt("status")
        if (status != null && status != JSONObject.NULL && status != "available") return@mapNotNull null
        // Older servers list no location: the edge is then a location of its own.
        EdgeInfo(id, e.opt("name") as? String ?: id, rtcUrl, pingUrl, (e.opt("pop") as? String)?.ifEmpty { null })
    }
}

private fun parseCores(raw: JSONArray?): List<RegionCore> {
    raw ?: return emptyList()
    return (0 until raw.length()).mapNotNull { i ->
        val c = raw.optJSONObject(i) ?: return@mapNotNull null
        val id = (c.opt("id") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        val rtcUrl = (c.opt("rtcUrl") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        val pingUrl = (c.opt("pingUrl") as? String)?.ifEmpty { null } ?: return@mapNotNull null
        // As for edges, no status means available; as for regions, an unknown one means "cannot be used".
        val status = when (val s = c.opt("status")) {
            null, JSONObject.NULL, "available" -> "available"
            "degraded", "planned" -> s as String
            else -> "unavailable"
        }
        RegionCore(id, c.opt("name") as? String ?: id, status, rtcUrl, pingUrl)
    }
}

/**
 * List purpleUMe regions. Needs no token or API key.
 *
 * @throws PurpleumeException `CONNECTION_FAILED`, `RATE_LIMITED`, `TIMEOUT`.
 */
suspend fun listRegions(apiUrl: String = DEFAULT_API_URL): List<RegionInfo> = listRegionsWith(baseClient, apiUrl)

/** One timed round trip: ms with the server's own processing time removed, and the load it reported. */
private class Ping(val ms: Double, val loadPct: Double?)

private suspend fun pingOnce(client: OkHttpClient, pingUrl: String, n: Int, timeoutMs: Long): Ping {
    // A unique URL per request defeats caches.
    val nonce = java.lang.Long.toString(System.nanoTime(), 36) + n
    val url = pingUrl + (if (pingUrl.contains('?')) "&" else "?") + "_=" + nonce
    val timer = ExchangeTimer()
    val t0 = System.nanoTime()
    val res = timedGet(client, url, timeoutMs, timer)
    val wall = (System.nanoTime() - t0) / 1e6
    val header = res.use {
        if (!it.isSuccessful) throw err(PurpleumeErrorCode.CONNECTION_FAILED, "ping failed (HTTP ${it.code})")
        // Drain the body so the connection goes back to the keep-alive pool.
        runCatching { it.body?.bytes() }
        it.header("Server-Timing")
    }
    // Only time the server spent on the request is subtracted; `load` is a percentage.
    val serverMs = parseServerTiming(header)
    val exchange = if (timer.requestStart > 0 && timer.responseStart >= timer.requestStart) (timer.responseStart - timer.requestStart) / 1e6 else wall
    return Ping(maxOf(0.0, exchange - serverMs), parseServerLoad(header))
}

internal suspend fun measureRttWith(
    client: OkHttpClient,
    region: String?,
    pingUrl: String?,
    samples: Int,
    timeoutMs: Long,
    apiUrl: String,
): RttResult = measureWithLoad(client, region, pingUrl, samples, timeoutMs, apiUrl).first

/**
 * [measureRttWith] plus the load the node last reported (`Server-Timing: load;dur=<percent>`),
 * for choosing among a region's edges and cores.
 */
internal suspend fun measureWithLoad(
    client: OkHttpClient,
    region: String?,
    pingUrl: String?,
    samples: Int,
    timeoutMs: Long,
    apiUrl: String,
): Pair<RttResult, Double?> = withContext(Dispatchers.IO) {
    val wanted = samples.coerceIn(1, 50)
    val timeout = if (timeoutMs > 0) timeoutMs else 3000
    val target: String
    var found: String? = null
    if (region != null) {
        if (!isRegionId(region)) throw err(PurpleumeErrorCode.REGION_UNKNOWN, "\"$region\" is not a region id")
        val info = listRegionsWith(client, apiUrl).firstOrNull { it.id == region }
            ?: throw err(PurpleumeErrorCode.REGION_UNKNOWN, "region \"$region\" does not exist")
        target = info.pingUrl
        found = info.id
    } else if (!pingUrl.isNullOrEmpty()) {
        target = pingUrl
    } else {
        throw err(PurpleumeErrorCode.INVALID_REQUEST, "measureRtt needs a region id or a pingUrl")
    }

    var failure: PurpleumeException? = null
    var allTimeouts = true

    // One warm-up request pays for DNS, TCP and TLS; the samples reuse the connection.
    var warm = true
    var load: Double? = null
    try {
        load = pingOnce(client, target, 0, timeout).loadPct
    } catch (e: PurpleumeException) {
        if (e.code != PurpleumeErrorCode.TIMEOUT) allTimeouts = false
        failure = e
        warm = false
    }
    val out = ArrayList<Double>()
    for (i in 1..wanted) {
        try {
            val p = pingOnce(client, target, i, timeout)
            if (p.loadPct != null) load = p.loadPct
            out.add(round2(p.ms))
        } catch (e: PurpleumeException) {
            if (e.code != PurpleumeErrorCode.TIMEOUT) allTimeouts = false
            failure = e
            // Unreachable from the start: do not make the caller sit through every timeout.
            if (!warm && out.isEmpty()) break
        }
    }
    if (out.isEmpty()) {
        if (failure != null && allTimeouts) throw err(PurpleumeErrorCode.TIMEOUT, "no ping was answered in time", failure)
        throw err(PurpleumeErrorCode.CONNECTION_FAILED, "no ping succeeded", failure)
    }
    val s = summarizeRtt(out)
    RttResult(found, s.rttMs, s.minMs, s.jitterMs, out) to load
}

/** Edge selection over the real network, shared by every room of the process (it caches). */
internal val defaultEdgeChooser: EdgeChooser by lazy {
    EdgeChooser(
        listRegions = { apiUrl -> listRegionsWith(baseClient, apiUrl) },
        measure = { pingUrl, samples, timeoutMs ->
            val (r, load) = measureWithLoad(baseClient, null, pingUrl, samples, timeoutMs, DEFAULT_API_URL)
            r.rttMs to load
        },
        now = System::currentTimeMillis,
    )
}

/**
 * Measure round-trip time from this device to a region over HTTP. Needs no token and is not
 * billed. Cancel the calling coroutine to abort.
 *
 * @param region a region id such as `"global"`; resolved through [listRegions].
 * @throws PurpleumeException `REGION_UNKNOWN`, `CONNECTION_FAILED` (no sample succeeded), `TIMEOUT`.
 */
suspend fun measureRtt(region: String, samples: Int = 5, timeoutMs: Long = 3000, apiUrl: String = DEFAULT_API_URL): RttResult =
    measureRttWith(baseClient, region, null, samples, timeoutMs, apiUrl)

/** Same as [measureRtt] for a [RegionInfo] from [listRegions]; skips the lookup. */
suspend fun measureRtt(region: RegionInfo, samples: Int = 5, timeoutMs: Long = 3000): RttResult =
    measureRttWith(baseClient, null, region.pingUrl, samples, timeoutMs, DEFAULT_API_URL).copy(region = region.id)
