package com.purpleume.rtc.internal

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Callback-style calls into a native object that may be disposed while they are pending.
 * libwebrtc does not promise to call back once its PeerConnection is disposed, so [close]
 * fails every pending call itself instead of leaving its coroutine suspended forever.
 */
internal class PendingCalls(private val closedError: () -> Throwable) {
    private val waiters = LinkedHashSet<(Throwable) -> Unit>()
    private var closed = false

    val isClosed: Boolean get() = synchronized(waiters) { closed }

    /**
     * Start a call with [start], which gets the functions to call on success and on failure.
     * Throws [closedError] at once after [close]. Whichever comes first wins: the callback,
     * [close], or the caller's cancellation.
     */
    suspend fun <T> await(start: (resume: (T) -> Unit, fail: (Throwable) -> Unit) -> Unit): T =
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            lateinit var waiter: (Throwable) -> Unit
            fun finish(block: () -> Unit) {
                if (!done.compareAndSet(false, true)) return
                synchronized(waiters) { waiters.remove(waiter) }
                block()
            }
            waiter = { e -> finish { cont.resumeWithException(e) } }
            val refused = synchronized(waiters) {
                if (closed) true else {
                    waiters.add(waiter)
                    false
                }
            }
            if (refused) {
                done.set(true)
                cont.resumeWithException(closedError())
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { finish {} }
            try {
                start({ value -> finish { cont.resume(value) } }, waiter)
            } catch (e: Throwable) {
                waiter(e)
            }
        }

    /** Refuse new calls and fail the pending ones. Idempotent. */
    fun close() {
        val pending = synchronized(waiters) {
            if (closed) return
            closed = true
            waiters.toList().also { waiters.clear() }
        }
        for (w in pending) w(closedError())
    }
}
