package com.purpleume.rtc.internal

/**
 * One process-wide session shared by several holders (the audio session of several rooms).
 * [open] runs when the first holder joins and [close] when the last one leaves, whatever the
 * order: rooms closed in the order they were opened must not hand the device back while
 * another room still uses it. The most recent holder still present is the one in charge.
 */
internal class SharedSession<T : Any>(private val open: () -> Unit, private val close: () -> Unit) {
    private val holders = ArrayList<T>()

    /** Join. Returns `false` when [holder] was already in. */
    @Synchronized
    fun acquire(holder: T): Boolean {
        if (holders.any { it === holder }) return false
        holders.add(holder)
        if (holders.size == 1) open()
        return true
    }

    /**
     * Leave. Returns the holder now in charge, or `null` when [holder] was the last (then the
     * session is closed) or was not in.
     */
    @Synchronized
    fun release(holder: T): T? {
        if (!holders.removeAll { it === holder }) return null
        if (holders.isEmpty()) {
            close()
            return null
        }
        return holders.last()
    }

    @Synchronized
    fun isCurrent(holder: T): Boolean = holders.lastOrNull() === holder

    val count: Int @Synchronized get() = holders.size
}
