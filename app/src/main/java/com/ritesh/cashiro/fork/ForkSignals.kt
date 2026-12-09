package com.ritesh.cashiro.fork

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/** SMS that did not become a transaction but still carry information the fork uses. */
@Singleton
class ForkSignals @Inject constructor(
    private val cards: ForkCards,
    private val learning: ForkSmsLearning,
    private val forkDb: com.ritesh.cashiro.fork.data.ForkDatabase,
) {
    suspend fun walletNotificationsSetting(): Boolean =
        forkDb.reviewDao().allSettings().firstOrNull { it.key == KEY_WALLET_NOTIFICATIONS }?.value?.toBooleanStrictOrNull() ?: false

    companion object {
        const val KEY_WALLET_NOTIFICATIONS = "wallet_notifications"
    }

    /** [ignoredByRule]: a fork rule decided it is not a transaction, so it is not listed under "Couldn't read". */
    suspend fun onUnparsed(sender: String, body: String, timestamp: Long, ignoredByRule: Boolean = false) {
        try {
            cards.onUnparsed(sender, body, timestamp)
            if (!ignoredByRule) learning.onUnparsed(sender, body, timestamp)
        } catch (e: Exception) {
            Log.e("ForkSignals", "unparsed SMS handling failed", e)
        }
    }
}
