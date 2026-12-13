package com.ritesh.cashiro.fork

import kotlinx.coroutines.launch

import android.content.Context
import android.util.Log
import com.ritesh.cashiro.fork.core.parsing.ForkParsers
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent

/** One-line fork start-up, called from `CashiroApplication.onCreate`. */
object ForkBootstrap {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ForkEntryPoint {
        fun ledger(): ForkLedger
        fun ingest(): ForkIngest
        fun resync(): ForkResync
        fun backup(): ForkBackup
        fun signals(): ForkSignals
        fun learning(): ForkSmsLearning
    }

    @Volatile private var started = false

    fun init(context: Context) {
        ForkCrashLog.install(context)
        if (started) return
        runCatching { ForkCrashLog.notifyIfAny(context) }
        synchronized(this) {
            if (started) return
            try {
                ForkParsers.install()
                val ep = EntryPointAccessors.fromApplication(context.applicationContext, ForkEntryPoint::class.java)
                ForkHooks.ledger = ep.ledger().also { it.start() }
                ForkHooks.ingest = ep.ingest()
                ForkHooks.resync = ep.resync()
                ForkHooks.backup = ep.backup()
                ForkHooks.signals = ep.signals()
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    runCatching { ep.learning().loadRules() }
                    runCatching { ForkHooks.walletNotificationsEnabled = ep.signals().walletNotificationsSetting() }
                }
                ForkDailyWorker.schedule(context.applicationContext)
                started = true
            } catch (e: Exception) {
                // The app must keep working as plain upstream Cashiro if fork start-up fails.
                Log.e("ForkBootstrap", "Fork start-up failed; running without fork features", e)
            }
        }
    }
}
