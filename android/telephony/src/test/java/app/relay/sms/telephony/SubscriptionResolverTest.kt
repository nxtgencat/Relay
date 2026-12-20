package app.relay.sms.telephony

import android.telephony.SubscriptionManager
import app.relay.sms.core.SubscriptionRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionResolverTest {
    // Slot order deliberately non-positional: slot 1 is first in the list.
    private val active = listOf(
        ActiveSubscription(subscriptionId = 9, slotIndex = 1),
        ActiveSubscription(subscriptionId = 7, slotIndex = 0),
    )

    private fun resolver(
        defaultId: Int = 7,
        subs: List<ActiveSubscription> = active,
    ): SubscriptionResolver = SubscriptionResolver(
        defaultSmsSubscriptionIdProvider = { defaultId },
        activeSubscriptionsProvider = { subs },
    )

    @Test
    fun defaultResolvesToDefaultSmsSubscriptionIdPresentInActiveList() {
        assertEquals(7, resolver().resolve(SubscriptionRef.Default))
        assertEquals(9, resolver(defaultId = 9).resolve(SubscriptionRef.Default))
    }

    @Test
    fun defaultInvalidSentinelResolvesNull() {
        assertNull(resolver(defaultId = SubscriptionManager.INVALID_SUBSCRIPTION_ID).resolve(SubscriptionRef.Default))
        assertNull(resolver(defaultId = SubscriptionManager.DEFAULT_SUBSCRIPTION_ID).resolve(SubscriptionRef.Default))
        assertNull(resolver(defaultId = -1).resolve(SubscriptionRef.Default))
    }

    @Test
    fun defaultNotInActiveListResolvesNull() {
        // Stale default id: not present in the active list -> no usable SIM.
        assertNull(resolver(defaultId = 42).resolve(SubscriptionRef.Default))
        assertNull(resolver(subs = emptyList()).resolve(SubscriptionRef.Default))
    }

    @Test
    fun slotMatchesBySlotIndexPropertyNotListPosition() {
        // List position 0 is slot 1 (sub 9); positional lookup would return wrong sub.
        assertEquals(9, resolver().resolve(SubscriptionRef.Slot(1)))
        assertEquals(7, resolver().resolve(SubscriptionRef.Slot(0)))
    }

    @Test
    fun slotMissResolvesNullWithNoFallbackToDefault() {
        assertNull(resolver().resolve(SubscriptionRef.Slot(2)))
        assertNull(resolver().resolve(SubscriptionRef.Slot(3)))
        assertNull(resolver(subs = emptyList()).resolve(SubscriptionRef.Slot(0)))
    }

    @Test
    fun subMatchesBySubscriptionId() {
        assertEquals(9, resolver().resolve(SubscriptionRef.Sub(9)))
        assertEquals(7, resolver().resolve(SubscriptionRef.Sub(7)))
    }

    @Test
    fun subMissResolvesNullWithNoFallbackToDefault() {
        assertNull(resolver().resolve(SubscriptionRef.Sub(1234)))
    }
}
