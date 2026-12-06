package com.purpleume.rtc.internal

import com.purpleume.rtc.PurpleumeErrorCode
import com.purpleume.rtc.PurpleumeException
import com.purpleume.rtc.err
import com.purpleume.rtc.toError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Timers of protocol section 5.1 that the client owns. */
internal const val OPEN_TIMEOUT_MS = 10_000L
internal const val JOIN_TIMEOUT_MS = 10_000L
internal const val OFFER_TIMEOUT_MS = 10_000L

/** A WebSocket, reduced to what the protocol needs (text frames only). */
internal interface SignalSocket {
    fun send(text: String): Boolean
    fun close(code: Int)
}

/** Callbacks of a [SignalSocket]. May be invoked on any thread. `onClosed` covers failures (code 1006). */
internal interface SocketListener {
    fun onOpen()
    fun onText(text: String)
    fun onClosed(code: Int, reason: String)
}

internal fun interface SocketFactory {
    fun open(url: String, listener: SocketListener): SignalSocket
}

/** How a signaling connection ended. */
internal class CloseInfo(
    /** WebSocket close code; `1006` when the socket never opened or was dropped locally. */
    val code: Int,
    val reason: String,
    /** The fatal `error` message that preceded the close, if one arrived. */
    val fatalError: JSONObject? = null,
    /** The advisory `kicked.message` that preceded the close, if one arrived. */
    val kickedMessage: String? = null,
    /** True when the client gave up on the socket itself (liveness timeout, offer timeout). */
    val local: Boolean = false,
    /** The `kicked.reason` that preceded the close, if one arrived (`kicked`, `banned`, `room_closed`, ...). */
    val kickedReason: String? = null,
)

/** Failure of anything pending on a connection that closed. */
internal class SignalClosedException(val info: CloseInfo) : Exception("signaling connection closed (${info.code})")

/**
 * One WebSocket to a media node: frames JSON, numbers requests, matches `replyTo`, and keeps
 * the connection alive with `ping`. Confined to the room's dispatcher ([scope]).
 *
 * The token is only ever sent inside `join`; the URL carries nothing secret.
 */
internal class SignalingConnection(
    private val url: String,
    private val log: Logger,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val factory: SocketFactory,
) {
    /**
     * Messages that are not a reply to a pending request. Until [adopted] they are held in
     * arrival order instead (iOS does the same).
     */
    var onMessage: ((JSONObject) -> Unit)? = null

    // Messages that arrived before the room adopted the connection: between `joined` and the
    // end of adopt the room's thread may run the next frame's work first.
    private var adopted = false
    private val backlog = ArrayList<JSONObject>()

    /** The connection ended without the client asking for it. Fires at most once. */
    var onClose: ((CloseInfo) -> Unit)? = null

    /** Latest signaling round trip measured from `ping`/`pong`. */
    var rttMs: Long? = null
        private set

    private var socket: SignalSocket? = null
    private var nextId = 1
    private var opened = false
    private var done = false
    private val pending = HashMap<Int, CompletableDeferred<JSONObject>>()
    private var pingJob: Job? = null
    private var lastReceivedAt = 0L
    private var fatalError: JSONObject? = null
    private var kickedMessage: String? = null
    private var kickedReason: String? = null
    private var openWaiter: CompletableDeferred<Unit>? = null
    private var closeInfo: CloseInfo? = null
    private val closeWaiter = CompletableDeferred<CloseInfo>()

    val isOpen: Boolean get() = opened && !done

    /** Open the socket. Throws [SignalClosedException] or a `timeout` error. */
    suspend fun open(timeoutMs: Long) {
        val waiter = CompletableDeferred<Unit>()
        openWaiter = waiter
        try {
            socket = factory.open(url, object : SocketListener {
                override fun onOpen() {
                    scope.launch {
                        if (done) return@launch
                        opened = true
                        lastReceivedAt = now()
                        openWaiter = null
                        waiter.complete(Unit)
                    }
                }

                override fun onText(text: String) {
                    scope.launch { handleFrame(text) }
                }

                override fun onClosed(code: Int, reason: String) {
                    scope.launch { finish(CloseInfo(if (code == 0) 1006 else code, reason), true) }
                }
            })
        } catch (e: Exception) {
            done = true
            log.debug("the WebSocket could not be created", e)
            throw SignalClosedException(CloseInfo(1006, "cannot open", local = true))
        }
        val ok = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (ok == null) {
            openWaiter = null
            close()
            throw err(PurpleumeErrorCode.TIMEOUT, "the server did not accept the connection within $timeoutMs ms")
        }
    }

    /** Send a message. Returns the id it was given (ids increase per connection). */
    fun send(message: JSONObject): Int {
        val id = nextId++
        val s = socket
        if (s == null || !isOpen) return id
        try {
            message.put("id", id)
            s.send(message.toString())
        } catch (e: Exception) {
            log.debug("could not send ${message.optString("type")}", e)
        }
        return id
    }

    /**
     * Send a message and wait for the server message that carries its id in `replyTo`
     * (`joined`, `answer`, or an `error`). Throws [SignalClosedException] when the connection
     * ends first, or a `timeout` error.
     */
    suspend fun request(message: JSONObject, timeoutMs: Long): JSONObject {
        if (!isOpen) throw SignalClosedException(closeInfo ?: CloseInfo(1006, "not open", local = true))
        val id = send(message)
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        val got = withTimeoutOrNull(timeoutMs) { reply.await() }
        if (got == null) {
            pending.remove(id)
            throw err(PurpleumeErrorCode.TIMEOUT, "no reply to ${message.optString("type")} within $timeoutMs ms")
        }
        return got
    }

    /**
     * Send `ping` every [intervalMs] and give up on the socket when nothing at all arrived
     * for twice that long (protocol section 5.1).
     */
    fun startKeepalive(intervalMs: Long) {
        pingJob?.cancel()
        pingJob = null
        if (intervalMs <= 0) return
        lastReceivedAt = now()
        pingJob = scope.launch {
            while (true) {
                delay(intervalMs)
                if (done) return@launch
                if (now() - lastReceivedAt >= 2 * intervalMs) {
                    log.warn("signaling connection is silent, reconnecting")
                    drop()
                    return@launch
                }
                send(JSONObject().put("type", "ping").put("ts", now()))
            }
        }
    }

    /** The close details once the connection has ended, or `null` after [ms]. */
    suspend fun waitClosed(ms: Long): CloseInfo? = closeInfo ?: withTimeoutOrNull(ms) { closeWaiter.await() }

    /** Close on purpose. `onClose` is not called; pending requests fail. */
    fun close(code: Int = 1000) {
        val s = socket
        finish(CloseInfo(1006, "closed by client", local = true), false)
        try {
            s?.close(code)
        } catch (_: Exception) {
            // Already closing or closed.
        }
    }

    /**
     * Close and give the session up. `leave` goes out even while `joined` is still on its way:
     * the server handles messages in order, and without it would hold the session for the
     * resume window, visible to the others.
     */
    fun leave() {
        // `join` must be the first message; before it there is no session to leave.
        if (nextId > 1) send(JSONObject().put("type", "leave"))
        close()
    }

    /**
     * The room has applied `joined`: hand the messages held since then to [onMessage], in
     * order, and pass later ones on directly.
     */
    fun adopted() {
        if (adopted) return
        adopted = true
        while (backlog.isNotEmpty() && !done) {
            val m = backlog.removeAt(0)
            onMessage?.invoke(m)
        }
        backlog.clear()
    }

    /** Treat the connection as dead (it may still look open) and report it through `onClose`. */
    fun drop() {
        val s = socket
        finish(CloseInfo(1006, "no response", local = true), true)
        try {
            s?.close(1000)
        } catch (_: Exception) {
            // Already closing or closed.
        }
    }

    private fun handleFrame(data: String) {
        if (done) return
        val message = try {
            JSONObject(data)
        } catch (_: Exception) {
            log.debug("ignored a frame that is not a JSON object")
            return
        }
        val type = message.opt("type") as? String ?: return
        lastReceivedAt = now()

        if (type == "pong") {
            (message.opt("ts") as? Number)?.let { rttMs = maxOf(0L, now() - it.toLong()) }
            return
        }
        if (type == "error" && message.opt("fatal") == true) fatalError = message
        if (type == "kicked") {
            kickedMessage = (message.opt("message") as? String)?.ifEmpty { null } ?: kickedMessage
            kickedReason = (message.opt("reason") as? String)?.ifEmpty { null } ?: kickedReason
        }

        val replyTo = (message.opt("replyTo") as? Number)?.toInt()
        if (replyTo != null) {
            val p = pending.remove(replyTo)
            if (p != null) {
                p.complete(message)
                return
            }
        }
        if (adopted) onMessage?.invoke(message) else backlog.add(message)
    }

    private fun finish(base: CloseInfo, notify: Boolean) {
        if (done) return
        done = true
        pingJob?.cancel()
        pingJob = null
        val info = CloseInfo(base.code, base.reason, fatalError, kickedMessage, base.local, kickedReason)
        closeInfo = info
        val closed = SignalClosedException(info)
        openWaiter?.completeExceptionally(closed)
        openWaiter = null
        for (p in pending.values) p.completeExceptionally(closed)
        pending.clear()
        closeWaiter.complete(info)
        if (notify) onClose?.invoke(info)
    }
}

/**
 * Serialises offers: the protocol allows one outstanding offer, and every offer carries the
 * complete desired state, so any number of changes made while an offer is in flight collapse
 * into exactly one follow-up offer. Confined to the room's dispatcher.
 *
 * @param run performs one offer/answer exchange; it reads the desired state itself.
 * @param ready false while there is no usable signaling connection.
 */
internal class Negotiator(
    private val scope: CoroutineScope,
    private val run: suspend (iceRestart: Boolean) -> Unit,
    private val ready: () -> Boolean,
) {
    private var dirty = false
    private var iceRestart = false
    private var running = false
    private var stopped: PurpleumeException? = null
    private var waiters = ArrayList<CompletableDeferred<Unit>>()

    // Requests the running cycle is serving, and whether it restarts ICE.
    private var current = ArrayList<CompletableDeferred<Unit>>()
    private var currentIceRestart = false

    // Bumped whenever the connection under a running cycle goes away; that cycle's outcome is then ignored.
    private var epoch = 0

    /**
     * Ask for an offer that reflects the state as of now. The result completes when such an
     * offer has been answered; a signaling drop in between does not fail it, the request is
     * carried over to the next connection.
     */
    fun request(iceRestart: Boolean = false): CompletableDeferred<Unit> {
        val waiter = CompletableDeferred<Unit>()
        stopped?.let {
            waiter.completeExceptionally(it)
            return waiter
        }
        dirty = true
        if (iceRestart) this.iceRestart = true
        waiters.add(waiter)
        kick()
        return waiter
    }

    /** Start the loop if there is work and nothing is running. */
    fun kick() {
        if (running || !dirty || stopped != null || !ready()) return
        running = true
        val e = epoch
        // A separate task, so changes made in the same turn share one offer.
        scope.launch { loop(e) }
    }

    /** The connection under the current cycle is gone. Abandon the cycle and keep what was asked for. */
    fun reset() {
        epoch++
        running = false
        waiters.addAll(0, current)
        current = ArrayList()
        if (currentIceRestart) iceRestart = true
        currentIceRestart = false
        if (waiters.isNotEmpty()) dirty = true
    }

    /** The room ended: fail everything, now and later. */
    fun stop(reason: PurpleumeException) {
        stopped = reason
        epoch++
        running = false
        for (w in current) w.completeExceptionally(reason)
        for (w in waiters) w.completeExceptionally(reason)
        current = ArrayList()
        waiters = ArrayList()
    }

    private suspend fun loop(e: Int) {
        while (epoch == e && dirty && ready()) {
            dirty = false
            val restart = iceRestart
            iceRestart = false
            current = waiters
            currentIceRestart = restart
            waiters = ArrayList()
            var failure: PurpleumeException? = null
            try {
                run(restart)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                failure = toError(t, PurpleumeErrorCode.CONNECTION_FAILED)
            }
            // reset() or stop() already dealt with the requests of this cycle.
            if (epoch != e) return
            val batch = current
            current = ArrayList()
            currentIceRestart = false
            for (w in batch) if (failure != null) w.completeExceptionally(failure) else w.complete(Unit)
        }
        if (epoch == e) running = false
    }
}
