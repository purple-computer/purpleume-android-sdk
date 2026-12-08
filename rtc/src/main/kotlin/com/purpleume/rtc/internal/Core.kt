package com.purpleume.rtc.internal

import com.purpleume.rtc.DEFAULT_MAX_ATTEMPTS
import com.purpleume.rtc.PAST_WINDOW_MS
import com.purpleume.rtc.DisconnectReason
import com.purpleume.rtc.LogLevel
import com.purpleume.rtc.PurpleumeErrorCode
import com.purpleume.rtc.PurpleumeException
import com.purpleume.rtc.ReconnectPolicy
import com.purpleume.rtc.err
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

// ---------------------------------------------------------------------------
// Logger with redaction: tokens, resume tokens, SDP and TURN credentials never reach the sink.
// ---------------------------------------------------------------------------

/** Where log lines go. The default sink is Logcat. */
internal fun interface LogSink {
    fun log(level: LogLevel, line: String)
}

internal const val REDACTED = "[redacted]"

private val SECRET_KEYS = Regex("^(token|resumeToken|sdp|credential|password|secret|authorization)$", RegexOption.IGNORE_CASE)
private val JWT = Regex("eyJ[A-Za-z0-9_-]{5,}\\.eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*")
private val RESUME_TOKEN = Regex("\\brt_[A-Za-z0-9_-]{8,}")
private const val MAX_DEPTH = 6

internal fun redactString(s: String): String {
    // An SDP blob anywhere in a string: drop the whole string, it has no safe part.
    if (s.startsWith("v=0") || s.contains("a=ice-pwd:") || s.contains("a=fingerprint:") || s.contains("a=ice-ufrag:")) return REDACTED
    return s.replace(JWT, REDACTED).replace(RESUME_TOKEN, REDACTED)
}

/** Return a printable copy of [value] that carries no token, SDP or TURN credential. */
internal fun redact(value: Any?, depth: Int = 0): Any? = when {
    value == null || value == JSONObject.NULL -> null
    value is String -> redactString(value)
    value is Number || value is Boolean -> value
    depth >= MAX_DEPTH -> "[object]"
    value is Throwable -> buildMap {
        put("name", value.javaClass.simpleName)
        put("message", redactString(value.message ?: ""))
        if (value is PurpleumeException) put("code", value.code.value)
    }
    value is JSONObject -> buildMap {
        for (k in value.keys()) put(k, redactEntry(k, value.opt(k), depth))
    }
    value is JSONArray -> (0 until value.length()).map { redact(value.opt(it), depth + 1) }
    value is Map<*, *> -> buildMap {
        for ((k, v) in value) put(k.toString(), redactEntry(k.toString(), v, depth))
    }
    value is Iterable<*> -> value.map { redact(it, depth + 1) }
    else -> redactString(value.toString())
}

private fun redactEntry(key: String, v: Any?, depth: Int): Any? =
    if (SECRET_KEYS.matches(key) && v != null && v != JSONObject.NULL) REDACTED else redact(v, depth + 1)

/** Levelled logger. Message and arguments are redacted before they reach the sink. */
internal class Logger(private val level: LogLevel, private val sink: LogSink) {
    fun debug(message: String, vararg args: Any?) = at(LogLevel.DEBUG, message, args)
    fun info(message: String, vararg args: Any?) = at(LogLevel.INFO, message, args)
    fun warn(message: String, vararg args: Any?) = at(LogLevel.WARN, message, args)
    fun error(message: String, vararg args: Any?) = at(LogLevel.ERROR, message, args)

    private fun at(l: LogLevel, message: String, args: Array<out Any?>) {
        if (l.ordinal < level.ordinal) return
        try {
            val tail = if (args.isEmpty()) "" else args.joinToString(" ", prefix = " ") { redact(it).toString() }
            sink.log(l, "[purpleume] ${redactString(message)}$tail")
        } catch (_: Throwable) {
            // Logging must never break the room.
        }
    }
}

// ---------------------------------------------------------------------------
// Token: only the region (and expiry) is read; nothing can be verified on the client.
// ---------------------------------------------------------------------------

internal data class TokenClaims(val region: String, val room: String?, val expiresAtMs: Long?)

private val REGION = Regex("^([a-z]{3}[0-9]?|global)$")

internal fun isRegionId(s: String): Boolean = REGION.matches(s)

/** Strict base64url decoder (java.util.Base64 needs API 26; android.util.Base64 is absent on the JVM). */
internal fun base64UrlDecode(segment: String): ByteArray {
    val s = segment.trimEnd('=')
    val out = java.io.ByteArrayOutputStream(s.length * 3 / 4)
    var buffer = 0
    var bits = 0
    for (ch in s) {
        val v = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '-', '+' -> 62
            '_', '/' -> 63
            else -> throw IllegalArgumentException("not base64url")
        }
        buffer = (buffer shl 6) or v
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out.write((buffer shr bits) and 0xFF)
        }
    }
    return out.toByteArray()
}

/** Read the claims of a connection token. Throws `invalid_token` when it is not a JWT or carries no valid region. */
internal fun decodeToken(token: String?): TokenClaims {
    if (token.isNullOrEmpty()) throw err(PurpleumeErrorCode.INVALID_TOKEN, "the connection token must be a non-empty string")
    val parts = token.split('.')
    if (parts.size != 3 || parts[1].isEmpty()) throw err(PurpleumeErrorCode.INVALID_TOKEN, "the connection token is not a JWT")
    val claims = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        JSONObject(decoder.decode(java.nio.ByteBuffer.wrap(base64UrlDecode(parts[1]))).toString())
    } catch (e: Exception) {
        // The message never includes the token; the cause is a parse error about the payload only.
        throw err(PurpleumeErrorCode.INVALID_TOKEN, "the connection token payload cannot be decoded")
    }
    val region = claims.opt("region") as? String
    if (region == null || !REGION.matches(region)) throw err(PurpleumeErrorCode.INVALID_TOKEN, "the connection token carries no region")
    val exp = (claims.opt("exp") as? Number)?.toDouble()
    return TokenClaims(region, claims.opt("room") as? String, exp?.takeIf { it.isFinite() }?.let { (it * 1000).toLong() })
}

/** Server URL for a region (protocol section 1). */
internal fun regionUrl(region: String): String = "wss://$region.rtc.purpleume.com/rtc?v=1"

/** Normalise a `rtcUrl` override: http(s) becomes ws(s), a bare origin gets `/rtc`, the version is always `v=1`. */
internal fun overrideUrl(rtcUrl: String): String {
    val uri = try {
        URI(rtcUrl)
    } catch (e: Exception) {
        throw err(PurpleumeErrorCode.INVALID_REQUEST, "rtcUrl is not a valid URL", e)
    }
    val scheme = when (uri.scheme?.lowercase()) {
        "http", "ws" -> "ws"
        "https", "wss" -> "wss"
        else -> throw err(PurpleumeErrorCode.INVALID_REQUEST, "rtcUrl must be a ws(s) or http(s) URL")
    }
    val authority = uri.rawAuthority ?: throw err(PurpleumeErrorCode.INVALID_REQUEST, "rtcUrl has no host")
    val path = uri.rawPath.let { if (it.isNullOrEmpty() || it == "/") "/rtc" else it }
    val query = (uri.rawQuery ?: "").split('&').filter { it.isNotEmpty() && !it.startsWith("v=") && it != "v" } + "v=1"
    return "$scheme://$authority$path?${query.joinToString("&")}"
}

internal fun resolveUrl(claims: TokenClaims, rtcUrl: String?): String =
    if (!rtcUrl.isNullOrEmpty()) overrideUrl(rtcUrl) else regionUrl(claims.region)

/** True when the token is past its expiry by the local clock. */
internal fun isExpired(claims: TokenClaims, nowMs: Long): Boolean = claims.expiresAtMs != null && nowMs >= claims.expiresAtMs

// ---------------------------------------------------------------------------
// Backoff and close-code policy (protocol section 6)
// ---------------------------------------------------------------------------

/** Exponential backoff with full jitter: uniform in `[0, min(maxDelayMs, initialDelayMs * 2^(attempt-1))]`. */
internal fun backoffDelay(attempt: Int, initialDelayMs: Long, maxDelayMs: Long, random: () -> Double): Long {
    val exp = min(max(attempt, 1) - 1, 30)
    val ceiling = min(maxDelayMs.toDouble(), initialDelayMs.toDouble() * (1L shl exp))
    return (random() * ceiling).roundToLong()
}

/** What a WebSocket close code asks the client to do. */
internal sealed class CloseAction {
    /** The session is over; do not come back. */
    data class Final(val reason: DisconnectReason) : CloseAction()

    /** Reconnect with `resume` and backoff. */
    data object Resume : CloseAction()

    /** The node drained: join afresh, no `resume`. */
    data object Fresh : CloseAction()

    /** The token was rejected: fetch a new one and join once. */
    data object Token : CloseAction()

    /** Wait `retryAfter`, then reconnect with backoff. */
    data object RateLimited : CloseAction()

    /** The region is full: slower backoff. */
    data object Capacity : CloseAction()
}

/** Classify a close code. Unknown 4xxx codes mean "do not retry"; anything else unknown is a network fault. */
internal fun classifyClose(code: Int): CloseAction = when (code) {
    // A normal close the client did not ask for: the server is done with us.
    1000 -> CloseAction.Final(DisconnectReason.UNKNOWN)
    4000 -> CloseAction.Final(DisconnectReason.KICKED)
    4001 -> CloseAction.Final(DisconnectReason.ROOM_CLOSED)
    4002 -> CloseAction.Fresh
    4003 -> CloseAction.Final(DisconnectReason.REPLACED)
    4400 -> CloseAction.Final(DisconnectReason.PROTOCOL_ERROR)
    4401 -> CloseAction.Token
    4403 -> CloseAction.Final(DisconnectReason.FORBIDDEN)
    4408 -> CloseAction.Resume
    4429 -> CloseAction.RateLimited
    4503 -> CloseAction.Capacity
    else -> if (code in 4000..4999) CloseAction.Final(DisconnectReason.UNKNOWN) else CloseAction.Resume
}

/**
 * The close code a `kicked` message announces by its reason (protocol, `kicked`): the server is
 * done with the participant, so a close that then arrives with another code (a 1006 when the
 * socket drops before the close frame) ends the room all the same instead of rejoining.
 * An unknown reason counts as `kicked` (4000).
 */
internal fun closeCodeForKicked(reason: String?): Int = when (reason) {
    "room_closed" -> 4001
    "replaced" -> 4003
    "account_suspended", "free_allowance_exhausted" -> 4403
    else -> 4000
}

/** The reason to report when the close is retryable but reconnection is disabled or impossible. */
internal fun reasonWithoutRetry(action: CloseAction, code: Int): DisconnectReason = when (action) {
    is CloseAction.Final -> action.reason
    CloseAction.Fresh -> DisconnectReason.SERVER_RESTART
    CloseAction.Token -> DisconnectReason.UNAUTHORIZED
    CloseAction.RateLimited -> DisconnectReason.RATE_LIMITED
    CloseAction.Capacity -> DisconnectReason.REGION_AT_CAPACITY
    CloseAction.Resume -> if (code == 4408) DisconnectReason.IDLE_TIMEOUT else DisconnectReason.RECONNECT_FAILED
}

/** Sanitised [ReconnectPolicy]. */
internal fun resolvePolicy(policy: ReconnectPolicy?): ReconnectPolicy? {
    if (policy == null) return null
    val initial = if (policy.initialDelayMs >= 0) policy.initialDelayMs else 300
    return ReconnectPolicy(
        maxAttempts = if (policy.maxAttempts >= 0) policy.maxAttempts else 10,
        initialDelayMs = initial,
        maxDelayMs = max(if (policy.maxDelayMs >= 0) policy.maxDelayMs else 5000, initial),
    )
}

/**
 * Whether attempt [attempt] (1-based) is past the policy: beyond `maxAttempts`, and, at the default
 * `maxAttempts`, also a minute past the resume window since the drop ([elapsedMs]).
 */
internal fun reconnectExhausted(policy: ReconnectPolicy, attempt: Int, elapsedMs: Long, resumeWindowMs: Long): Boolean {
    if (attempt <= policy.maxAttempts) return false
    if (policy.maxAttempts != DEFAULT_MAX_ATTEMPTS) return true
    return elapsedMs >= resumeWindowMs + PAST_WINDOW_MS
}

/** Jitter for a rejoin after a drained node closed us (`4002`): "immediately, small jitter". */
internal const val FRESH_JITTER_MS = 250L

/** Delay before reconnect attempt [attempt] (1-based). */
internal fun reconnectDelay(action: CloseAction, attempt: Int, policy: ReconnectPolicy, retryAfterMs: Long?, random: () -> Double): Long =
    when (action) {
        CloseAction.Fresh -> (random() * FRESH_JITTER_MS).roundToLong()
        // Section 6: start at 2 s, cap 30 s.
        CloseAction.Capacity -> backoffDelay(attempt, max(policy.initialDelayMs, 2000), max(policy.maxDelayMs, 30_000), random)
        // Never earlier than the server asked (at least 1 s), then the usual backoff on top.
        CloseAction.RateLimited -> max(retryAfterMs ?: 0, 1000) + backoffDelay(attempt, policy.initialDelayMs, policy.maxDelayMs, random)
        else -> backoffDelay(attempt, policy.initialDelayMs, policy.maxDelayMs, random)
    }

// ---------------------------------------------------------------------------
// RTT maths (shared by measureRtt)
// ---------------------------------------------------------------------------

internal fun round2(n: Double): Double = Math.round(n * 100) / 100.0

private fun quantile(sorted: List<Double>, q: Double): Double {
    val pos = (sorted.size - 1) * q
    val lo = kotlin.math.floor(pos).toInt()
    val hi = kotlin.math.ceil(pos).toInt()
    val a = sorted.getOrElse(lo) { 0.0 }
    val b = sorted.getOrElse(hi) { a }
    return a + (b - a) * (pos - lo)
}

internal data class RttSummary(val rttMs: Double, val minMs: Double, val jitterMs: Double)

/** Median, minimum and jitter (interquartile range) of a set of samples. */
internal fun summarizeRtt(samples: List<Double>): RttSummary {
    if (samples.isEmpty()) return RttSummary(0.0, 0.0, 0.0)
    val sorted = samples.sorted()
    return RttSummary(round2(quantile(sorted, 0.5)), round2(sorted[0]), round2(quantile(sorted, 0.75) - quantile(sorted, 0.25)))
}

private val SERVER_TIMING_DUR = Regex(";\\s*dur\\s*=\\s*\"?([0-9]*\\.?[0-9]+)\"?", RegexOption.IGNORE_CASE)

/**
 * Metrics of a `Server-Timing` header that are not time spent on the request.
 * `load` carries the node's load in percent (`load;dur=37`).
 */
private val NOT_TIME = setOf("load")

private fun metricName(metric: String): String = metric.substringBefore(';').trim().lowercase()

/** Sum of the `dur` values of a `Server-Timing` header (`app;dur=0.4, db;dur=1`), without `load`. */
internal fun parseServerTiming(header: String?): Double {
    if (header.isNullOrEmpty()) return 0.0
    var total = 0.0
    for (metric in header.split(',')) {
        if (metricName(metric) in NOT_TIME) continue
        val m = SERVER_TIMING_DUR.find(metric) ?: continue
        total += m.groupValues[1].toDoubleOrNull() ?: 0.0
    }
    return if (total.isFinite()) total else 0.0
}

/** The node load in percent (0-100) from `Server-Timing: load;dur=<n>`, or `null`. */
internal fun parseServerLoad(header: String?): Double? {
    if (header.isNullOrEmpty()) return null
    for (metric in header.split(',')) {
        if (metricName(metric) != "load") continue
        val n = SERVER_TIMING_DUR.find(metric)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
        if (n.isFinite()) return n.coerceIn(0.0, 100.0)
    }
    return null
}
