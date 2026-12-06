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
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class DroppingFlow<T>(capacity: Int, private val onDrop: (lost: Long) -> Unit) : SharedFlow<T> {
    private val inner = MutableSharedFlow<Numbered<T>>(extraBufferCapacity = capacity, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var next = 0L
    private val warned = AtomicBoolean(false)

    fun tryEmit(value: T) {
        synchronized(this) { inner.tryEmit(Numbered(next++, value)) }
    }

    override val replayCache: List<T> get() = emptyList()

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // The first item this collector should see: read once it is subscribed, so that an item
        // dropped before it ever ran still shows up as a gap.
        var expected = 0L
        inner.onSubscription { expected = synchronized(this@DroppingFlow) { next } }.collect { item ->
            if (item.seq > expected && warned.compareAndSet(false, true)) {
                runCatching { onDrop(item.seq - expected) }
            }
            expected = maxOf(expected, item.seq + 1)
            collector.emit(item.value)
        }
    }
}
