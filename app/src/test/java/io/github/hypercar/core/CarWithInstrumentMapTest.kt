package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class CarWithInstrumentMapTest {
    @Test fun onlyOppoColdStartUsesShortProbeInterval() {
        assertEquals(1_000L, carWithProbeIntervalMs(false, false, 0))
        assertEquals(400L, carWithProbeIntervalMs(true, false, 5))
        assertEquals(1_000L, carWithProbeIntervalMs(true, false, 6))
        assertEquals(1_000L, carWithProbeIntervalMs(true, true, 0))
    }

    @Test fun invalidateDuringProbeAllowsSameBinderAndLateFinallyCannotClearNewRequest() {
        val slot = CarWithMapProbe<Any>()
        val service = Any()
        val first = slot.begin(service) { true }!!
        slot.invalidate()
        val next = slot.begin(service) { true }!!
        assertFalse(slot.finish(first))
        assertFalse(slot.expire(first))
        assertNull(slot.begin(service) { true })
        assertTrue(slot.finish(next))
        assertNotNull(slot.begin(service) { true })
    }

    @Test fun timeoutDoesNotEnqueueUnboundedWorkAndDeadBinderCanBeReplaced() {
        val slot = CarWithMapProbe<Any>()
        val first = Any()
        val request = slot.begin(first) { true }!!
        assertTrue(slot.expire(request))
        assertNull(slot.begin(first) { true })
        assertFalse(slot.finish(request))
        val stale = slot.begin(first) { true }!!
        val replacement = slot.begin(Any()) { false }!!
        assertFalse(slot.finish(stale))
        assertTrue(slot.finish(replacement))
    }
}
