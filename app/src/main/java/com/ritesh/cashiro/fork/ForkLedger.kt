@file:OptIn(kotlinx.coroutines.FlowPreview::class)

package com.ritesh.cashiro.fork

import android.util.Log
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ForkSettingEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * In-memory snapshot of fork classifications plus the [SpendPolicy] that turns upstream rows into effective
 * rows for totals. Kept hot so upstream's synchronous totals code can use it without suspending.
 */
@Singleton
class ForkLedger @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class Snapshot(
        val state: SpendPolicy.State,
        val policy: SpendPolicy,
        /** Linked rows that may fall outside a totals query's date range (e.g. a refund's original). */
        val linked: Map<Long, LedgerTxn>,
        val version: Long,
    )

    private val _snapshot = MutableStateFlow(Snapshot(SpendPolicy.State.EMPTY, SpendPolicy(), emptyMap(), 0))
    val snapshot: StateFlow<Snapshot> = _snapshot

    fun start() {
        val dao = forkDb.ledgerDao()
        scope.launch {
            combine(dao.observeMeta(), dao.observeLinks(), forkDb.reviewDao().observeSettings()) { metas, links, settings ->
                Triple(metas, links, settings)
            }
                // An inbox scan writes hundreds of rows: rebuild (and make every screen recompute) at most once a second.
                .debounce(SNAPSHOT_DEBOUNCE_MS)
                .distinctUntilChanged().collect { (metas, links, settings) ->
                try {
                    val coreLinks = links.map { it.toCore() }
                    val linkedIds = coreLinks.flatMap { listOf(it.fromId, it.toId) }.toSet()
                    // Linked rows rarely change: reuse the previous lookup, fetch only new ids.
                    val previous = _snapshot.value.let { if (it.version % 20 == 0L) emptyMap() else it.linked } // full refresh now and then
                    val linked = linkedIds.mapNotNull { id -> previous[id] ?: transactionDao.getTransactionById(id)?.toLedger() }
                        .associateBy { it.id }
                    _snapshot.value = Snapshot(
                        state = SpendPolicy.State(metas.map { it.toCore() }, coreLinks),
                        policy = SpendPolicy(settingsOf(settings)),
                        linked = linked,
                        version = _snapshot.value.version + 1,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to refresh fork snapshot", e)
                }
            }
        }
    }

    /** Totals-only effective rows. Never persist the returned copies. */
    fun effective(rows: List<TransactionEntity>): List<TransactionEntity> {
        val snap = _snapshot.value
        if (snap.state.metaById.isEmpty()) return rows
        val inList = HashMap<Long, LedgerTxn>(rows.size * 2)
        rows.forEach { inList[it.id] = it.toLedger() }
        val lookup: (Long) -> LedgerTxn? = { id -> inList[id] ?: snap.linked[id] }
        return rows.map { row ->
            if (row.id !in snap.state.metaById) return@map row
            val e = snap.policy.effective(inList.getValue(row.id), snap.state, lookup) ?: return@map row
            row.copy(
                transactionType = upstreamType(e.type),
                amount = e.amount,
                category = e.category,
            )
        }
    }

    fun effectiveFlow(source: Flow<List<TransactionEntity>>): Flow<List<TransactionEntity>> =
        combine(source, _snapshot) { rows, _ -> effective(rows) }

    companion object {
        private const val TAG = "ForkLedger"
        private const val SNAPSHOT_DEBOUNCE_MS = 1000L

        const val KEY_UPI_LITE_IS_SPEND = "upi_lite_topup_is_spend"
        const val KEY_WALLET_TOPUP_IS_SPEND = "wallet_topup_is_spend"

        fun settingsOf(rows: List<ForkSettingEntity>): SpendPolicy.Settings {
            val map = rows.associate { it.key to it.value }
            val d = SpendPolicy.Settings()
            return SpendPolicy.Settings(
                upiLiteTopUpIsSpend = map[KEY_UPI_LITE_IS_SPEND]?.toBooleanStrictOrNull() ?: d.upiLiteTopUpIsSpend,
                walletTopUpIsSpend = map[KEY_WALLET_TOPUP_IS_SPEND]?.toBooleanStrictOrNull() ?: d.walletTopUpIsSpend,
            )
        }
    }
}
