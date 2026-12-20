package app.relay.sms.telephony

import android.content.Context
import android.telephony.SubscriptionManager
import app.relay.sms.core.SubscriptionRef

/**
 * Snapshot of one active subscription, decoupled from the framework
 * `SubscriptionInfo` type so resolution is unit-testable on the JVM.
 * [slotIndex] is the SIM slot (`SubscriptionInfo.simSlotIndex` property),
 * never the position of the entry in the active list.
 */
data class ActiveSubscription(
    val subscriptionId: Int,
    val slotIndex: Int,
)

/**
 * Resolves a wire [SubscriptionRef] to a concrete subscription id.
 *
 * - `Default`: [SubscriptionManager.getDefaultSmsSubscriptionId], validated
 *   against the active list; the invalid sentinels
 *   (`INVALID_SUBSCRIPTION_ID`, `DEFAULT_SUBSCRIPTION_ID`, any negative id)
 *   and a default id absent from the active list resolve to null.
 * - `Slot(n)`: the active subscription whose `slotIndex == n`.
 * - `Sub(id)`: the active subscription whose `subscriptionId == id`.
 *
 * An explicit slot/sub that does not resolve returns null with NO fallback
 * to the default SIM (Round-3 freeze). Callers treat null uniformly as
 * `no_sim` (see SmsSender), including for `Default`.
 */
class SubscriptionResolver(
    private val defaultSmsSubscriptionIdProvider: () -> Int,
    private val activeSubscriptionsProvider: () -> List<ActiveSubscription>,
) {
    constructor(context: Context) : this(
        defaultSmsSubscriptionIdProvider = { SubscriptionManager.getDefaultSmsSubscriptionId() },
        activeSubscriptionsProvider = activeProviderFor(context.applicationContext),
    )

    fun resolve(ref: SubscriptionRef): Int? = when (ref) {
        SubscriptionRef.Default -> {
            val defaultId = defaultSmsSubscriptionIdProvider()
            if (isInvalidDefault(defaultId)) {
                null
            } else {
                activeSubscriptionsProvider()
                    .firstOrNull { it.subscriptionId == defaultId }
                    ?.subscriptionId
            }
        }
        is SubscriptionRef.Slot ->
            activeSubscriptionsProvider()
                .firstOrNull { it.slotIndex == ref.slot }
                ?.subscriptionId
        is SubscriptionRef.Sub ->
            activeSubscriptionsProvider()
                .firstOrNull { it.subscriptionId == ref.id }
                ?.subscriptionId
    }

    private fun isInvalidDefault(id: Int): Boolean =
        id < 0 ||
            id == SubscriptionManager.INVALID_SUBSCRIPTION_ID ||
            id == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID

    private companion object {
        fun activeProviderFor(appContext: Context): () -> List<ActiveSubscription> = {
            try {
                appContext.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList
                    .orEmpty()
                    .map { info ->
                        ActiveSubscription(
                            subscriptionId = info.subscriptionId,
                            slotIndex = info.simSlotIndex,
                        )
                    }
            } catch (e: SecurityException) {
                // READ_PHONE_STATE not granted (yet): no usable SIMs.
                emptyList()
            }
        }
    }
}
