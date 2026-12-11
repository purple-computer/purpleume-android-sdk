package com.purpleume.rtc

import com.purpleume.rtc.internal.Logger
import com.purpleume.rtc.internal.SignalSocket
import com.purpleume.rtc.internal.SocketFactory
import com.purpleume.rtc.internal.SocketListener
import com.purpleume.rtc.internal.backoffDelay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** State of the messages of a room ([Room.messagesState]). */
enum class MessagesState(val value: String) {
    /** Not asked for ([ConnectOptions.messages]), or the room ended. */
    OFF("off"),

    /** Being connected, for the first time or again. Messages that others send meanwhile do not reach this participant. */
    CONNECTING("connecting"),

    /** Messages are sent and received. */
    OPEN("open"),

    /** The server offers no messages for this session. */
    UNAVAILABLE("unavailable"),
}

/** A message that arrived ([Room.messages]). */
class RoomMessage internal constructor(
    /** The text as it was sent. */
    val payload: String,
    val topic: String?,
    /** Who sent it, as the server knows them. `null`: your server sent it through the REST API. */
    val from: MessageSender?,
    /** When the server accepted it, milliseconds since the Unix epoch. */
    val sentAt: Long,
) {
    /** The sender, when they were in the room as it arrived. */
    var participant: RemoteParticipant? = null
        internal set
}

/** Sender of a [RoomMessage]. */
class MessageSender internal constructor(val sid: String, val identity: String) {
    private fun fields(): List<Any?> = listOf(sid, identity)
    override fun equals(other: Any?): Boolean = other is MessageSender && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "MessageSender(sid=$sid, identity=$identity)"
}

/** Result of [Room.sendMessage]. */
class SentMessage internal constructor(
    /** How many participants the server queued the message for: those with messages open. It does not say that they read it. */
    val recipients: Int,
) {
    private fun fields(): List<Any?> = listOf(recipients)
    override fun equals(other: Any?): Boolean = other is SentMessage && other.fields() == fields()
    override fun hashCode(): Int = fields().hashCode()
    override fun toString(): String = "SentMessage(recipients=$recipients)"
}

private const val HELLO_TIMEOUT_MS = 10_000L
private const val ACK_TIMEOUT_MS = 10_000L

/** How long a send waits for a connection that is being opened (#234). */
private const val OPEN_WAIT_MS = 10_000L
private const val PROBE_TIMEOUT_MS = 5_000L
private const val FIRST_DELAY_MS = 500L
private const val MAX_DELAY_MS = 30_000L

/** A connection that held this long starts the backoff over. */
private const val STABLE_MS = 10_000L
private const val MAX_TO = 16
private val TOPIC = Regex("[A-Za-z0-9_.:-]{1,64}")

/**
 * `/data` next to a signaling URL (docs/data.md 2): its path without a trailing `/rtc`, plus
 * `/data`, so that a path prefix of a URL override (a proxy) is kept. The same as the Go and
 * Python SDKs.
 */
internal fun dataUrl(rtcUrl: String): String {
    val base = rtcUrl.substringBefore('#').substringBefore('?').trimEnd('/')
    return base.removeSuffix("/rtc") + "/data?v=1"
}

/** The server writes `2026-12-04T09:00:00.000Z` (java.time needs Android 8). */
private fun sentAtOf(raw: Any?): Long? {
    val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
    return f.parse(raw as? String ?: return null, ParsePosition(0))?.time
}

/** Whether to connect again by ourselves after this close code; otherwise the next `joined` decides (docs/data.md 6). */
private fun retries(code: Int): Boolean = code in setOf(4002, 4404, 4408, 4413, 4503) || code !in 4000..4999

/**
 * The messages of a room (docs/data.md): a WebSocket of their own next to the call. The Web
 * SDK's `messages.ts` is the model.
 *
 * It knows nothing of the room, and the room only updates, pauses and stops it. Confined to the
 * room's dispatcher ([scope]). Nothing in here throws into the room or makes it reconnect.
 */
internal class MessageConnection(
    private val scope: CoroutineScope,
    private val sockets: SocketFactory,
    private val log: Logger,
    private val now: () -> Long,
    private val random: () -> Double,
    private val state: MutableStateFlow<MessagesState>,
    private val onMessage: (RoomMessage) -> Unit,
) {
    private var url = ""
    private var sid = ""
    private var ticket: String? = null
    private var maxPayload = 4096

    /** The connection in use. Callbacks of an older one compare themselves with it and do nothing. */
    private var link: Link? = null
    private var canSend = true
    private var nextId = 1
    private var attempt = 0
    private var openedAt = 0L
    private var lastReceivedAt = 0L
    private var paused = false
    private var stopped = false
    private val pending = HashMap<Int, CompletableDeferred<JSONObject>>()

    /** Sends that wait for the connection being opened (#234): completed with whether it opened. */
    private var opening: CompletableDeferred<Boolean>? = null

    /** The connection of this session has been open once. */
    private var opened = false
    private var retryJob: Job? = null
    private var helloJob: Job? = null
    private var probeJob: Job? = null
    private var pingJob: Job? = null

    private inner class Link : SocketListener {
        var socket: SignalSocket? = null

        override fun onOpen() = run { transmit(JSONObject().put("type", "hello").put("participantSid", sid).put("ticket", ticket)) }
        override fun onText(text: String) = run { receive(text) }
        override fun onClosed(code: Int, reason: String) = run { lost(if (code == 0) 1006 else code, null) }

        private fun run(block: () -> Unit) {
            guarded { if (link === this@Link) block() }
        }
    }

    /** Run [block] on the room's dispatcher. What it throws ends here: an exception in a coroutine ends the app. */
    private fun guarded(block: suspend () -> Unit): Job = scope.launch {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            log.error("messages failed", e)
        }
    }

    /** The call is (again) connected: `joined` came from [rtcUrl] for the session [participantSid]. */
    fun update(rtcUrl: String, participantSid: String, offer: JSONObject?) {
        if (stopped) return
        paused = false
        val newTicket = (offer?.opt("ticket") as? String)?.ifEmpty { null }
        if (newTicket == null) {
            ticket = null
            drop(true)
            setState(MessagesState.UNAVAILABLE)
            return
        }
        val newUrl = dataUrl(rtcUrl)
        val same = link != null && newUrl == url && participantSid == sid
        url = newUrl
        sid = participantSid
        ticket = newTicket
        maxPayload = offer?.optInt("maxPayloadBytes", 4096) ?: 4096
        if (same) {
            // The session was resumed: the network has probably changed under us.
            probe()
            return
        }
        drop(true)
        attempt = 0
        opened = false
        connect()
    }

    /** The call lost its connection. An open socket is kept: it may outlive that. */
    fun pause() {
        paused = true
        settleOpening(false)
        retryJob?.cancel()
        retryJob = null
    }

    /** The call has ended. */
    fun stop() {
        if (stopped) return
        drop(true)
        stopped = true
        state.value = MessagesState.OFF
        settleOpening(false)
    }

    /** Find out now whether the socket is still there. */
    fun probe() {
        if (link == null || state.value != MessagesState.OPEN || probeJob != null) return
        transmit(JSONObject().put("type", "ping").put("id", nextId++))
        // Whatever arrives stops the timer (receive).
        probeJob = guarded {
            delay(PROBE_TIMEOUT_MS)
            probeJob = null
            lost(1006, "no answer")
        }
    }

    suspend fun send(payload: String, topic: String?, to: List<String>?): SentMessage {
        fun invalid(message: String) = err(PurpleumeErrorCode.INVALID_REQUEST, message, retryable = false)
        if (payload.isEmpty()) throw invalid("the payload must not be empty")
        if (payload.toByteArray().size > maxPayload) throw invalid("the payload is longer than $maxPayload bytes")
        if (topic != null && !TOPIC.matches(topic)) throw invalid("a topic has 1 to 64 letters, digits or _ . : -")
        if (to != null && to.size !in 1..MAX_TO) throw invalid("\"to\" names 1 to $MAX_TO identities")
        if (state.value == MessagesState.CONNECTING && !opened && !stopped && !paused) {
            // Being opened for the first time in this session (right after joined): wait for it
            // a moment rather than fail. After a break the send fails at once, as before
            // (docs/data.md 6). Nothing was sent yet, so this cannot deliver a message twice.
            val wait = opening ?: CompletableDeferred<Boolean>().also { opening = it }
            if (withTimeoutOrNull(OPEN_WAIT_MS) { wait.await() } != true) {
                throw err(PurpleumeErrorCode.NOT_CONNECTED, "messages are not connected")
            }
            return send(payload, topic, to)
        }
        if (link == null || state.value != MessagesState.OPEN) throw err(PurpleumeErrorCode.NOT_CONNECTED, "messages are not connected")
        if (!canSend) throw err(PurpleumeErrorCode.FORBIDDEN, "the token does not allow sending messages", retryable = false)
        val id = nextId++
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        try {
            val m = JSONObject().put("type", "message").put("id", id).put("payload", payload)
            if (topic != null) m.put("topic", topic)
            if (to != null) m.put("to", JSONArray(to))
            transmit(m)
            val answer = withTimeoutOrNull(ACK_TIMEOUT_MS) { reply.await() }
                ?: throw err(PurpleumeErrorCode.TIMEOUT, "the server did not confirm the message; it may have been delivered")
            if (answer.optString("type") == "ack") return SentMessage(answer.optInt("recipients", 0))
            // "Nobody addressed is in the room" has a name of its own here; the signaling
            // `not_found` means something else.
            if (answer.optString("code") == "not_found") {
                throw err(PurpleumeErrorCode.NOT_FOUND, answer.optString("message").ifEmpty { "nobody addressed is in the room" })
            }
            throw fromWireError(answer)
        } finally {
            pending.remove(id)
        }
    }

    private fun connect() {
        if (stopped || paused || ticket == null) return
        retryJob?.cancel()
        retryJob = null
        setState(MessagesState.CONNECTING)
        nextId = 1
        val l = Link()
        link = l
        helloJob = guarded {
            delay(HELLO_TIMEOUT_MS)
            helloJob = null
            lost(1006, "not ready in time")
        }
        try {
            l.socket = sockets.open(url, l)
        } catch (e: Exception) {
            log.debug("messages: the WebSocket could not be created", e)
            lost(1006, null)
        }
    }

    private fun receive(text: String) {
        val m = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        lastReceivedAt = now()
        probeJob?.cancel()
        probeJob = null
        when (m.optString("type")) {
            "ready" -> ready(m)
            "message" -> incoming(m)
            "ack", "error" -> (m.opt("replyTo") as? Number)?.let { pending.remove(it.toInt())?.complete(m) }
            else -> Unit // pong, or something newer than this SDK
        }
    }

    private fun ready(m: JSONObject) {
        if (state.value == MessagesState.OPEN) return
        helloJob?.cancel()
        helloJob = null
        canSend = m.opt("canSend") != false
        openedAt = now()
        keepalive(m.optLong("pingIntervalMs", 0).takeIf { it > 0 } ?: 25_000)
        setState(MessagesState.OPEN)
    }

    private fun incoming(m: JSONObject) {
        val payload = m.opt("payload") as? String ?: return
        val f = m.optJSONObject("from")
        val fromSid = f?.opt("sid") as? String
        val identity = f?.opt("identity") as? String
        onMessage(
            RoomMessage(
                payload,
                m.opt("topic") as? String,
                if (fromSid != null && identity != null) MessageSender(fromSid, identity) else null,
                sentAtOf(m.opt("sentAt")) ?: now(),
            ),
        )
    }

    private fun keepalive(intervalMs: Long) {
        pingJob?.cancel()
        pingJob = guarded {
            // Silence counts only while this timer runs on time: a frozen process hears nothing.
            var lastTick = now()
            var countFrom = lastTick
            while (true) {
                delay(intervalMs)
                val t = now()
                if (t - lastTick > intervalMs * 3 / 2) countFrom = t
                lastTick = t
                if (t - maxOf(lastReceivedAt, countFrom) >= 2 * intervalMs) {
                    lost(1006, "no response")
                    return@guarded
                }
                transmit(JSONObject().put("type", "ping").put("id", nextId++))
            }
        }
    }

    private fun transmit(m: JSONObject) {
        try {
            link?.socket?.send(m.toString())
        } catch (e: Exception) {
            log.debug("messages: could not send", e)
        }
    }

    /** The socket is gone, or (with [givenUp]) given up by us. */
    private fun lost(code: Int, givenUp: String?) {
        if (stopped) return
        val stable = state.value == MessagesState.OPEN && now() - openedAt >= STABLE_MS
        log.info("messages: connection closed ($code)" + (givenUp?.let { ": $it" } ?: ""))
        drop(givenUp != null)
        if (stable) attempt = 0
        if (retries(code)) {
            setState(MessagesState.CONNECTING)
            retry()
        } else {
            // The next `joined` brings a new ticket, or the call is ending.
            ticket = null
            setState(MessagesState.UNAVAILABLE)
        }
    }

    private fun retry() {
        if (stopped || paused || retryJob != null) return
        attempt++
        val wait = backoffDelay(attempt, FIRST_DELAY_MS, MAX_DELAY_MS, random)
        retryJob = guarded {
            delay(wait)
            retryJob = null
            connect()
        }
    }

    private fun setState(s: MessagesState) {
        state.value = s
        if (s == MessagesState.OPEN) opened = true
        if (s != MessagesState.CONNECTING) settleOpening(s == MessagesState.OPEN)
    }

    /** Let the sends that wait for the connection being opened go on ([open]) or fail. */
    private fun settleOpening(open: Boolean) {
        val w = opening ?: return
        opening = null
        w.complete(open)
    }

    /** Let go of the socket and of everything that waits for it. */
    private fun drop(close: Boolean) {
        val jobs = listOf(retryJob, helloJob, probeJob, pingJob)
        retryJob = null
        helloJob = null
        probeJob = null
        pingJob = null
        val l = link
        link = null
        if (close) {
            try {
                l?.socket?.close(1000)
            } catch (_: Exception) {
                // Already closing or closed.
            }
        }
        val waiting = pending.values.toList()
        pending.clear()
        for (p in waiting) {
            p.completeExceptionally(err(PurpleumeErrorCode.CONNECTION_FAILED, "the connection for messages was lost; the message may have been delivered"))
        }
        // Last: one of them may be the job that runs this very code.
        for (j in jobs) j?.cancel()
    }
}
