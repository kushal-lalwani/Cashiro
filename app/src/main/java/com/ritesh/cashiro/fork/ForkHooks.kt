package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.parser.core.ParsedTransaction
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow

/**
 * Static bridge between upstream code and the fork. Upstream files call only these functions (one line per
 * hook), so upstream merges stay trivial. Before [ForkBootstrap.init] runs (e.g. in upstream unit tests)
 * every hook is a no-op that returns its input unchanged.
 */
object ForkHooks {
    @Volatile internal var ledger: ForkLedger? = null
    @Volatile internal var ingest: ForkIngest? = null
    @Volatile internal var resync: ForkResync? = null
    @Volatile internal var backup: ForkBackup? = null
    @Volatile internal var signals: ForkSignals? = null

    /** Effective (fork-corrected) rows for TOTALS ONLY. Never write the result back to the database. */
    fun effective(transactions: List<TransactionEntity>): List<TransactionEntity> =
        ledger?.effective(transactions) ?: transactions

    /** [effective] as a flow that also re-emits when fork classifications change. */
    fun effectiveFlow(source: Flow<List<TransactionEntity>>): Flow<List<TransactionEntity>> =
        ledger?.effectiveFlow(source) ?: source

    /** True when a fork pre-parser marked the SMS as not-a-transaction (e.g. a future-debit reminder). */
    fun isIgnored(parsed: ParsedTransaction): Boolean = KindHint.isIgnore(parsed.kindHint)

    /** Called right after upstream inserted a parsed SMS transaction. */
    suspend fun onInserted(rowId: Long, entity: TransactionEntity, parsed: ParsedTransaction?) {
        ingest?.onInserted(rowId, entity, parsed)
    }

    /**
     * Called for an SMS from a known sender that produced no transaction (no parser result, or a fork rule said
     * "not a transaction"): card statement / due notices feed the card cycle; unread money SMS are listed for review.
     */
    suspend fun onUnparsed(sender: String, body: String, timestamp: Long, ignoredByRule: Boolean = false) {
        signals?.onUnparsed(sender, body, timestamp, ignoredByRule)
    }

    /** Wallet-app notifications (Amazon Pay, Paytm, CRED, PhonePe, GPay): off until the user turns them on. */
    @Volatile var walletNotificationsEnabled: Boolean = false

    /** Sender alias for a wallet app's notifications when enabled, else null (upstream ignores the package). */
    fun walletAlias(packageName: String): String? =
        if (walletNotificationsEnabled) com.ritesh.cashiro.fork.core.parsing.WalletApps.PACKAGES[packageName] else null

    /** Title and text of a wallet-app notification (the amount is often in the title), or null for other apps. */
    fun walletNotificationText(packageName: String, notification: android.app.Notification): String? {
        if (walletAlias(packageName) == null) return null
        val e = notification.extras ?: return null
        val title = e.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (e.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(android.app.Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()
        return listOf(title, text).filter { it.isNotBlank() }.joinToString(". ").ifBlank { null }
    }

    /**
     * Threads for the inbox scan at background priority, so a large scan never makes the phone lag (the UI and
     * other apps always win). Cached per size.
     */
    fun backgroundDispatcher(threads: Int): kotlinx.coroutines.CoroutineDispatcher =
        dispatchers.getOrPut(threads) {
            val n = java.util.concurrent.atomic.AtomicInteger()
            java.util.concurrent.Executors.newFixedThreadPool(threads) { r ->
                Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    r.run()
                }, "cashiro-scan-${n.incrementAndGet()}").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        }

    private val dispatchers = java.util.concurrent.ConcurrentHashMap<Int, kotlinx.coroutines.CoroutineDispatcher>()

    /** Called after an inbox scan finished saving (re-binds fork rows, runs batch matching). */
    suspend fun onScanCompleted() {
        ingest?.onScanCompleted()
    }

    /**
     * Full Resync without data loss. Returns false when the fork is not initialised, in which case the
     * caller falls back to upstream's destructive behaviour.
     */
    suspend fun nonDestructiveResync(): Boolean = resync?.prepare() ?: false

    /** Adds fork data to upstream's backup zip. */
    suspend fun writeBackup(zip: java.util.zip.ZipOutputStream) { backup?.write(zip) }

    /** Collects the fork entry while upstream reads a backup zip. */
    fun readBackupEntry(name: String, bytes: ByteArray) { backup?.read(name, bytes) }

    /** Applies collected fork data after upstream finished importing. */
    suspend fun restoreBackup(replaceAll: Boolean) { backup?.restore(replaceAll) }
}

/** Totals-only effective rows; see [ForkHooks.effectiveFlow]. */
fun Flow<List<TransactionEntity>>.forkEffective(): Flow<List<TransactionEntity>> = ForkHooks.effectiveFlow(this)

/** Totals-only effective rows; see [ForkHooks.effective]. */
fun List<TransactionEntity>.forkEffective(): List<TransactionEntity> = ForkHooks.effective(this)
