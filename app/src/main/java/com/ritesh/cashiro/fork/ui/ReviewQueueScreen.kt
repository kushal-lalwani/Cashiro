package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.ForkActions
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ReviewItemEntity
import com.ritesh.cashiro.fork.toLedger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class ReviewQueueViewModel @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val actions: ForkActions,
) : ViewModel() {
    data class Item(val review: ReviewItemEntity, val txn: TransactionEntity?, val candidates: List<TransactionEntity>)

    val items: StateFlow<List<Item>> = forkDb.reviewDao().observeOpen().map { list ->
        list.map { r ->
            Item(
                r,
                r.txnId?.let { transactionDao.getTransactionById(it) },
                r.candidates.split(',').mapNotNull { it.trim().toLongOrNull() }.mapNotNull { transactionDao.getTransactionById(it) },
            )
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun dismiss(item: Item) = viewModelScope.launch { forkDb.reviewDao().resolve(item.review.id) }

    /** Accept [candidate] for the review's transaction. */
    fun accept(item: Item, candidate: TransactionEntity) = viewModelScope.launch {
        val txn = item.txn ?: return@launch
        val txnDebit = txn.toLedger().direction == Direction.DEBIT
        when (item.review.type) {
            "POSSIBLE_TRANSFER" -> if (txnDebit) actions.link(txn.id, candidate.id, LinkType.TRANSFER) else actions.link(candidate.id, txn.id, LinkType.TRANSFER)
            "LINK_REFUND" -> actions.link(candidate.id, txn.id, LinkType.REFUND, txn.amount)
            "LINK_REVERSAL" -> actions.link(candidate.id, txn.id, LinkType.REVERSAL, txn.amount)
            "CONFIRM_CARD_PAYMENT" -> if (txnDebit) actions.link(txn.id, candidate.id, LinkType.CARD_PAYMENT) else actions.link(candidate.id, txn.id, LinkType.CARD_PAYMENT)
        }
        forkDb.reviewDao().resolve(item.review.id)
    }
}

private val fmt = DateTimeFormatter.ofPattern("d MMM, HH:mm")

private fun title(type: String) = when (type) {
    "POSSIBLE_TRANSFER" -> "Possible transfer between your accounts"
    "LINK_REFUND" -> "Which purchase was refunded?"
    "LINK_REVERSAL" -> "Which payment was reversed?"
    "CONFIRM_CARD_PAYMENT" -> "Confirm card bill payment"
    "REVERSAL_OVERDUE" -> "Reversal not received yet"
    "REFUND_OVERDUE" -> "Refund not received yet"
    "IPO_STATUS" -> "Update IPO status"
    "SIP_MISSED" -> "SIP not debited"
    else -> type.lowercase().replace('_', ' ')
}

@Composable
fun ReviewQueueScreen(onBack: () -> Unit, openTransaction: (Long) -> Unit, vm: ReviewQueueViewModel = hiltViewModel()) {
    val items by vm.items.collectAsState()
    ForkScaffold(title = "Needs attention", onBack = onBack) {
        if (items.isEmpty()) EmptyState("All caught up — nothing needs confirming.")
        items.forEach { item ->
            SectionCard(title(item.review.type)) {
                item.txn?.let { t ->
                    Column(Modifier.fillMaxWidth().clickable { openTransaction(t.id) }) {
                        Text("${money(t.amount)} · ${t.merchantName}", style = MaterialTheme.typography.bodyLarge)
                        Text("${t.bankName ?: ""} ••${t.accountNumber ?: ""} · ${t.dateTime.format(fmt)}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(item.review.message, style = MaterialTheme.typography.bodySmall)
                item.candidates.forEach { c ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("${money(c.amount)} · ${c.merchantName}", style = MaterialTheme.typography.bodyMedium)
                            Text("${c.bankName ?: ""} ••${c.accountNumber ?: ""} · ${c.dateTime.format(fmt)}",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(onClick = { vm.accept(item, c) }) { Text("This one") }
                    }
                }
                Row {
                    item.txn?.let { t -> TextButton(onClick = { openTransaction(t.id) }) { Text("Open") } }
                    TextButton(onClick = { vm.dismiss(item) }) { Text("Dismiss") }
                }
            }
        }
    }
}
