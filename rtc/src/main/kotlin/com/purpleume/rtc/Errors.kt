package com.purpleume.rtc

import org.json.JSONObject

/**
 * Stable, machine-readable error codes. `value` is the same string the Web SDK uses.
 *
 * Client-side codes:
 * - `INVALID_TOKEN`: the token is malformed or carries no region.
 * - `UNSUPPORTED_BROWSER`: the device lacks something required (name kept for parity with the Web SDK).
 * - `CONNECTION_FAILED`: the server could not be reached or media could not be established.
 * - `TIMEOUT`: an operation did not complete in time.
 * - `NOT_CONNECTED`: the call needs a connected room.
 * - `NOT_FOUND`: nobody a message was addressed to is in the room ([Room.sendMessage]).
 * - `DEVICE_PERMISSION_DENIED` / `DEVICE_NOT_FOUND` / `DEVICE_IN_USE`: capture failed. The SDK never
 *   shows a permission dialog; request `CAMERA` / `RECORD_AUDIO` / the screen-capture consent yourself.
 * - `ABORTED`: cancelled by `disconnect()` or superseded.
 */
enum class PurpleumeErrorCode(val value: String) {
    INVALID_REQUEST("invalid_request"),
    INVALID_TOKEN("invalid_token"),
    UNAUTHORIZED("unauthorized"),
    FORBIDDEN("forbidden"),
    ACCOUNT_SUSPENDED("account_suspended"),
    RATE_LIMITED("rate_limited"),
    LIMIT_EXCEEDED("limit_exceeded"),
    REGION_UNKNOWN("region_unknown"),
    REGION_AT_CAPACITY("region_at_capacity"),
    UNSUPPORTED_BROWSER("unsupported_browser"),
    CONNECTION_FAILED("connection_failed"),
    TIMEOUT("timeout"),
    NOT_CONNECTED("not_connected"),
    NOT_FOUND("not_found"),
    DEVICE_PERMISSION_DENIED("device_permission_denied"),
    DEVICE_NOT_FOUND("device_not_found"),
    DEVICE_IN_USE("device_in_use"),
    ABORTED("aborted"),
    INTERNAL("internal"),
    UNKNOWN("unknown"),
}

private val RETRYABLE = setOf(
    PurpleumeErrorCode.RATE_LIMITED,
    PurpleumeErrorCode.REGION_AT_CAPACITY,
    PurpleumeErrorCode.CONNECTION_FAILED,
    PurpleumeErrorCode.TIMEOUT,
    PurpleumeErrorCode.DEVICE_IN_USE,
    PurpleumeErrorCode.INTERNAL,
)

/**
 * The only exception type the SDK throws (besides `CancellationException` when your own
 * coroutine is cancelled). Branch on [code]; `message` is for humans and may change.
 */
class PurpleumeException internal constructor(
    val code: PurpleumeErrorCode,
    message: String,
    /** True when trying the same call again later can succeed. */
    val retryable: Boolean = code in RETRYABLE,
    /** Suggested wait before retrying. Set with `RATE_LIMITED` when the server gave one. */
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
    /**
     * The server's finer reason, when it gave one (the Web SDK's `PurpleumeError.reason`). Passed
     * on as the server wrote it; treat unknown values as opaque. Today:
     * - with `FORBIDDEN` on a refused [Room.connect]: `"moderation_unavailable_in_region"` (the
     *   project requires moderated video and this region cannot analyse it),
     *   `"plan_resolution_limit"` (the token's `maxResolution` is above the project's plan),
     *   `"room_resolution_mismatch"` (the room is open with another `maxResolution`);
     * - with `REGION_AT_CAPACITY` on a refused [Room.connect]: `"home_unreachable"` (this node
     *   cannot reach the core that holds the room), `"draining"` (the node is draining),
     *   `"token_in_use"` (the token's session is still connected through another endpoint);
     * - on the error of [RoomEvent.Disconnected] after the server removed you: the `kicked`
     *   reason (`"kicked"`, `"banned"`, `"moderation"` with `KICKED`; `"room_closed"` with
     *   `ROOM_CLOSED`; `"replaced"` with `REPLACED`; `"account_suspended"`,
     *   `"free_allowance_exhausted"` with `FORBIDDEN`). Since `0.1.0-beta.2`.
     */
    val reason: String? = null,
    /**
     * Which limit was hit, when the server named it (the Web SDK's `PurpleumeError.limit`):
     * `"publish_tracks"` / `"subscribe_tracks"` (a refused publish or subscribe, code
     * `LIMIT_EXCEEDED`), `"room_participants"` / `"project_participants"` (a refused
     * [Room.connect], code `LIMIT_EXCEEDED`), `"free_allowance"` (the Free plan's allowance for the
     * billing period is used up) / `"spending_limit"` (the monthly spending limit is reached) on a
     * refused [Room.connect] with code `LIMIT_EXCEEDED`, `"region_capacity"` (code
     * `REGION_AT_CAPACITY`). `"video_resolution"` / `"video_bitrate"` come only in
     * [RoomEvent.LimitExceeded] (a published video is above the room's class). `null` when the
     * server did not say. Treat unknown values as opaque.
     */
    val limit: String? = null,
    /**
     * The error code the server sent, unchanged (`"limit_exceeded"`, `"token_expired"`, ...), when
     * the failure came from a server error message. [code] maps it to this SDK's vocabulary; a
     * code this SDK version does not know becomes `UNKNOWN` there and is kept here, so a
     * `else` branch can still tell it apart. `null` when the failure did not come from the
     * server or it sent no code. Since `0.1.0-beta.2`.
     */
    val serverCode: String? = null,
) : Exception(message, cause)

internal fun err(
    code: PurpleumeErrorCode,
    message: String,
    cause: Throwable? = null,
    retryable: Boolean? = null,
    retryAfterMs: Long? = null,
    limit: String? = null,
    reason: String? = null,
): PurpleumeException = PurpleumeException(code, message, retryable ?: (code in RETRYABLE), retryAfterMs, cause, reason = reason, limit = limit)

/**
 * The limit identifier the server sent (`error.limit`, `rejected[].limit`), unchanged: unknown
 * values are passed on. `null` when it sent none.
 */
internal fun limitName(raw: Any?): String? = (raw as? String)?.ifEmpty { null }

internal fun toError(e: Throwable, fallback: PurpleumeErrorCode = PurpleumeErrorCode.UNKNOWN, message: String? = null): PurpleumeException =
    e as? PurpleumeException ?: PurpleumeException(fallback, message ?: e.message ?: "unexpected error", cause = e)

/** Map a signaling error code (protocol section 5.3) to the public code. */
internal fun publicCode(wire: String?): PurpleumeErrorCode = when (wire) {
    "invalid_request" -> PurpleumeErrorCode.INVALID_REQUEST
    "unauthorized", "token_expired", "region_mismatch" -> PurpleumeErrorCode.UNAUTHORIZED
    "forbidden", "banned" -> PurpleumeErrorCode.FORBIDDEN
    "account_suspended" -> PurpleumeErrorCode.ACCOUNT_SUSPENDED
    "rate_limited" -> PurpleumeErrorCode.RATE_LIMITED
    "limit_exceeded" -> PurpleumeErrorCode.LIMIT_EXCEEDED
    "region_at_capacity" -> PurpleumeErrorCode.REGION_AT_CAPACITY
    "internal" -> PurpleumeErrorCode.INTERNAL
    // The thing addressed is gone; the contract documents that as `not_connected`.
    "not_found" -> PurpleumeErrorCode.NOT_CONNECTED
    "negotiation_failed" -> PurpleumeErrorCode.CONNECTION_FAILED
    else -> PurpleumeErrorCode.UNKNOWN
}

/** Build the exception for a signaling `error` message. */
internal fun fromWireError(e: JSONObject): PurpleumeException {
    val wire = e.optString("code", "").ifEmpty { null }
    val code = publicCode(wire)
    val message = e.optString("message", "").ifEmpty { "server error: ${wire ?: "unknown"}" }
    val after = e.optDouble("retryAfter", 0.0)
    return PurpleumeException(
        code,
        message,
        // A rejected token never becomes valid by itself; a new one is needed.
        retryable = if (code == PurpleumeErrorCode.UNAUTHORIZED) false else code in RETRYABLE,
        retryAfterMs = if (after > 0) (after * 1000).toLong() else null,
        // Passed on as the server wrote it: new reasons appear without a new SDK.
        reason = (e.opt("reason") as? String)?.ifEmpty { null },
        limit = limitName(e.opt("limit")),
        // The code as sent: one this SDK does not know is UNKNOWN in `code`, but not lost.
        serverCode = wire,
    )
}

/** Public code implied by a WebSocket close code when no `error` message was seen. */
internal fun codeForClose(closeCode: Int): PurpleumeErrorCode = when (closeCode) {
    4400 -> PurpleumeErrorCode.INVALID_REQUEST
    4401 -> PurpleumeErrorCode.UNAUTHORIZED
    4000, 4403 -> PurpleumeErrorCode.FORBIDDEN
    4429 -> PurpleumeErrorCode.RATE_LIMITED
    4503 -> PurpleumeErrorCode.REGION_AT_CAPACITY
    else -> PurpleumeErrorCode.CONNECTION_FAILED
}

/** Close code implied by a fatal wire error when the close frame itself was not seen. */
internal fun closeCodeForWire(code: String?): Int = when (code) {
    "invalid_request" -> 4400
    "unauthorized", "token_expired", "region_mismatch" -> 4401
    // Only fatal errors come here; a fatal `forbidden` is a refused join.
    "forbidden", "account_suspended", "banned", "limit_exceeded" -> 4403
    "rate_limited" -> 4429
    "region_at_capacity" -> 4503
    else -> 1011
}
