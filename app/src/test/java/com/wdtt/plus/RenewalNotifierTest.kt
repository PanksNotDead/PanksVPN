package com.wdtt.plus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RenewalNotifierTest {
    @Test
    fun parsesMarkerFromGoClient() {
        assertEquals(1_800_000_000L to 3, RenewalNotifier.parseMarker("RENEWAL_NOTICE|1800000000|3"))
        assertEquals(0L to 0, RenewalNotifier.parseMarker("RENEWAL_NOTICE|0|0"))
        assertNull(RenewalNotifier.parseMarker("RENEWAL_NOTICE|x|3"))
        assertNull(RenewalNotifier.parseMarker("PEER_DNS_READY|a|b"))
    }

    @Test
    fun notifiesFromThreeDaysBeforeUntilRenewalDayEnds() {
        val renewal = 1_800_000_000L
        val day = 86_400L
        assertEquals(renewal - 3 * day, RenewalNotifier.notifyAtSeconds(renewal, 3))
        assertNull(RenewalNotifier.notifyAtSeconds(0, 3))
        assertFalse(RenewalNotifier.isDue(renewal, 3, renewal - 3 * day - 1))
        assertTrue(RenewalNotifier.isDue(renewal, 3, renewal - 3 * day))
        assertTrue(RenewalNotifier.isDue(renewal, 3, renewal))
        assertFalse(RenewalNotifier.isDue(renewal, 3, renewal + day))
    }
}
