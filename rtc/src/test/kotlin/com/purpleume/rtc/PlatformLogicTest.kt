package com.purpleume.rtc

import com.purpleume.rtc.internal.ForegroundTracker
import com.purpleume.rtc.internal.PendingCalls
import com.purpleume.rtc.internal.SharedSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** O3 review MB12 (calls pending on a disposed PeerConnection), MB15 (foreground tracking), MB17 (one audio session). */
@OptIn(ExperimentalCoroutinesApi::class)
class PlatformLogicTest {

    // --- MB12 ----------------------------------------------------------------

    @Test
    fun `close fails a call whose callback never comes`() = runTest {
        val calls = PendingCalls { IllegalStateException("closed") }
        val pending = async { runCatching { calls.await<String> { _, _ -> /* dispose() swallows the callback */ } } }
        runCurrent()
        assertFalse(pending.isCompleted)
        calls.close()
        runCurrent()
        assertEquals("closed", pending.await().exceptionOrNull()?.message)
    }

    @Test
    fun `a call after close fails at once, and a callback after close is ignored`() = runTest {
        val calls = PendingCalls { IllegalStateException("closed") }
        var resume: ((String) -> Unit)? = null
        val first = async { runCatching { calls.await<String> { r, _ -> resume = r } } }
        runCurrent()
        calls.close()
        resume!!("late") // Must not throw "already resumed".
        runCurrent()
        assertTrue(first.await().isFailure)
        assertTrue(runCatching { calls.await<String> { r, _ -> r("never started") } }.isFailure)
        assertTrue(calls.isClosed)
    }

    @Test
    fun `a call resumes with its callback, fails with its error, and is forgotten on cancel`() = runTest {
        val calls = PendingCalls { IllegalStateException("closed") }
        assertEquals("ok", calls.await<String> { r, _ -> r("ok") })
        assertEquals("bad", runCatching { calls.await<String> { _, f -> f(IllegalStateException("bad")) } }.exceptionOrNull()?.message)
        assertEquals("thrown", runCatching { calls.await<String> { _, _ -> throw IllegalStateException("thrown") } }.exceptionOrNull()?.message)
        val cancelled = async { calls.await<String> { _, _ -> } }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        calls.close() // Nothing left to fail.
    }

    // --- MB15 ----------------------------------------------------------------

    private class Clock {
        val tasks = ArrayList<Pair<Long, () -> Unit>>()
        var now = 0L
        fun schedule(delay: Long, block: () -> Unit): () -> Unit {
            val t = (now + delay) to block
            tasks.add(t)
            return { tasks.remove(t) }
        }
        fun advance(ms: Long) {
            now += ms
            while (true) {
                val due = tasks.filter { it.first <= now }.minByOrNull { it.first } ?: break
                tasks.remove(due)
                due.second()
            }
        }
    }

    @Test
    fun `a rotation is not a trip to the background`() {
        val clock = Clock()
        val changes = ArrayList<Boolean>()
        val t = ForegroundTracker({ false }, clock::schedule) { changes.add(it) }
        t.begin()
        val a = Any()
        t.activityStarted(a)
        t.activityStopped(a)
        clock.advance(100)
        t.activityStarted(Any())
        clock.advance(1_000)
        assertTrue(t.foreground)
        assertEquals(listOf(true), changes)
    }

    @Test
    fun `registered late with two activities started, the first stop is not background`() {
        val clock = Clock()
        var visible = true
        val changes = ArrayList<Boolean>()
        val t = ForegroundTracker({ visible }, clock::schedule) { changes.add(it) }
        // Two activities were started before the first room connected; neither was seen starting.
        t.begin()
        assertTrue(t.foreground)
        val seen = Any()
        t.activityStarted(seen)
        t.activityStopped(seen)
        clock.advance(1_000)
        assertTrue("an activity we never saw start is still visible", t.foreground)
        assertTrue(changes.isEmpty())
        // The unseen ones stop too.
        visible = false
        t.activityStopped(Any())
        clock.advance(1_000)
        assertFalse(t.foreground)
        assertEquals(listOf(false), changes)
        t.activityStarted(Any())
        assertEquals(listOf(false, true), changes)
    }

    @Test
    fun `registered while in the background starts in the background`() {
        val clock = Clock()
        val changes = ArrayList<Boolean>()
        val t = ForegroundTracker({ false }, clock::schedule) { changes.add(it) }
        t.begin()
        assertFalse(t.foreground)
        val a = Any()
        t.activityStarted(a)
        assertEquals(listOf(true), changes)
        t.activityStopped(a)
        clock.advance(ForegroundTracker.BACKGROUND_DELAY_MS)
        assertEquals("tracked activities alone decide once nothing unseen is left", listOf(true, false), changes)
    }

    // --- MB17 ----------------------------------------------------------------

    @Test
    fun `the shared session closes when the last holder leaves, in whatever order`() {
        val log = ArrayList<String>()
        val session = SharedSession<String>({ log.add("open") }, { log.add("close") })
        assertTrue(session.acquire("a"))
        assertTrue(session.acquire("b"))
        assertFalse("twice is once", session.acquire("b"))
        assertEquals(listOf("open"), log)
        assertTrue(session.isCurrent("b"))
        // Closed in the order they were opened: "a" first must not hand the device back.
        assertEquals("b", session.release("a"))
        assertEquals(listOf("open"), log)
        assertEquals(null, session.release("a"))
        assertEquals(null, session.release("b"))
        assertEquals(listOf("open", "close"), log)
        assertEquals(0, session.count)
    }

    @Test
    fun `the holder started before takes over when the newest leaves`() {
        val log = ArrayList<String>()
        val session = SharedSession<String>({ log.add("open") }, { log.add("close") })
        session.acquire("a")
        session.acquire("b")
        assertEquals("a", session.release("b"))
        assertTrue(session.isCurrent("a"))
        session.acquire("b")
        session.release("a")
        session.release("b")
        assertEquals(listOf("open", "close"), log)
    }
}
