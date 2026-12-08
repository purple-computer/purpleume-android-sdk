package com.purpleume.rtc.internal

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onSubscription
import java.util.concurrent.atomic.AtomicBoolean

/** Events and messages buffered for a slow collector before the oldest are dropped (same on iOS). */
internal const val EVENT_BUFFER = 256

private class Numbered<T>(val seq: Long, val value: T)

/**
 * A hot flow without replay that buffers up to [capacity] items for a slow collector and then
 * drops the oldest, like `MutableSharedFlow(extraBufferCapacity = capacity, DROP_OLDEST)`, but
 * not silently: items are numbered, and the first time a collector sees a gap [onDrop] is told
 * how many it lost. Told once per flow, not once per drop.
 *
 * After [holdForFirstCollector], items emitted while nobody collects are kept (up to [capacity],
 * then the oldest are dropped and counted as a gap) and given to the first collector before
 * anything newer, as iOS does with its backlog.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class DroppingFlow<T>(private val capacity: Int, private val onDrop: (lost: Long) -> Unit) : SharedFlow<T> {
    private val inner = MutableSharedFlow<Numbered<T>>(extraBufferCapacity = capacity, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var next = 0L
    private val warned = AtomicBoolean(false)

    /** Items kept for the first collector, while there is none yet; `null` otherwise. */
    private var backlog: ArrayDeque<Numbered<T>>? = null

    /** The number of the first item put in [backlog]: a dropped one shows up as a gap. */
    private var backlogFrom = 0L

    /** Keep what is emitted from now on for the first collector. No-op once someone collects. */
    fun holdForFirstCollector() {
        synchronized(this) {
            if (backlog == null && inner.subscriptionCount.value == 0) {
                backlog = ArrayDeque()
                backlogFrom = next
            }
        }
    }

    fun tryEmit(value: T) {
        synchronized(this) {
            val item = Numbered(next++, value)
            val held = backlog
            if (held != null) {
                held.addLast(item)
                if (held.size > capacity) held.removeFirst()
            } else {
                inner.tryEmit(item)
            }
        }
    }

    override val replayCache: List<T> get() = emptyList()

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // The first item this collector should see: read once it is subscribed, so that an item
        // dropped before it ever ran still shows up as a gap.
        var expected = 0L
        inner.onSubscription {
            val held = synchronized(this@DroppingFlow) {
                val b = backlog
                backlog = null
                expected = if (b != null) backlogFrom else next
                b?.toList().orEmpty()
            }
            // Before anything emitted from now on, which waits in this collector's buffer.
            for (item in held) emit(item)
        }.collect { item ->
            if (item.seq > expected && warned.compareAndSet(false, true)) {
                runCatching { onDrop(item.seq - expected) }
            }
            expected = maxOf(expected, item.seq + 1)
            collector.emit(item.value)
        }
    }
}
