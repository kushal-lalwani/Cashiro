package com.ritesh.cashiro.fork

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/** SMS that did not become a transaction but still carry information the fork uses. */
@Singleton
class ForkSignals @Inject constructor(
    private val cards: ForkCards,
    private val learning: ForkSmsLearning,
) {
    suspend fun onUnparsed(sender: String, body: String, timestamp: Long) {
        try {
            cards.onUnparsed(sender, body, timestamp)
            learning.onUnparsed(sender, body, timestamp)
        } catch (e: Exception) {
            Log.e("ForkSignals", "unparsed SMS handling failed", e)
        }
    }
}
