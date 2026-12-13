package com.ritesh.cashiro.fork.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountBalance
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Badge
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.fork.ForkAccounts
import com.ritesh.cashiro.fork.ForkLedger
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.toLedger
import com.ritesh.cashiro.presentation.ui.components.ListItem
import com.ritesh.cashiro.presentation.ui.components.ListItemPosition
import com.ritesh.cashiro.presentation.ui.components.toShape
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import javax.inject.Inject

@HiltViewModel
class ForkHubViewModel @Inject constructor(
    private val forkDb: ForkDatabase,
    private val ledger: ForkLedger,
    private val accounts: ForkAccounts,
    private val transactionDao: TransactionDao,
) : ViewModel() {
    data class Summary(
        val spend: BigDecimal = BigDecimal.ZERO,
        val income: BigDecimal = BigDecimal.ZERO,
        val investment: BigDecimal = BigDecimal.ZERO,
        val cardsOwed: List<Pair<String, BigDecimal>> = emptyList(),
        val activeIpoBlocked: BigDecimal = BigDecimal.ZERO,
        val activeIpoCount: Int = 0,
    )

    val openReviews: StateFlow<Int> = forkDb.reviewDao().observeOpenCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val unreadSms: StateFlow<Int> = forkDb.smsDao().observeNewCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    private val _summary = MutableStateFlow(Summary())
    val summary: StateFlow<Summary> = _summary

    fun refresh() = viewModelScope.launch {
        val now = LocalDate.now()
        val month = transactionDao.getTransactionsBetweenDatesList(now.withDayOfMonth(1).atStartOfDay(), now.atTime(23, 59, 59))
            .filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
        val snap = ledger.snapshot.value
        val totals = snap.policy.totals(month, snap.state)
        val cards = accounts.cardAccounts()
        val cardKeys = cards.map { it.key }.toSet()
        // Card owed needs the full history of each card (spends minus payments since the beginning).
        val cardRows = if (cardKeys.isEmpty()) emptyList() else transactionDao
            .getTransactionsBetweenDatesList(LocalDate.of(2000, 1, 1).atStartOfDay(), now.plusDays(1).atStartOfDay())
            .filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
        val owed = snap.policy.cardOwed(cardRows, snap.state, cardKeys)
        val ipos = forkDb.trackerDao().allIpos().filter { it.status == "BLOCKED" }
        _summary.value = Summary(
            spend = totals.spend, income = totals.income, investment = totals.investment,
            cardsOwed = cards.map { it.label to (owed[it.key] ?: BigDecimal.ZERO) },
            activeIpoBlocked = ipos.fold(BigDecimal.ZERO) { a, i -> a + i.amountBlocked },
            activeIpoCount = ipos.size,
        )
    }
}

@Composable
fun ForkHubScreen(onBack: () -> Unit, open: (Any) -> Unit, vm: ForkHubViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.refresh() }
    val reviews by vm.openReviews.collectAsState()
    val unread by vm.unreadSms.collectAsState()
    val s by vm.summary.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var crash by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(com.ritesh.cashiro.fork.ForkCrashLog.read(ctx)) }
    ForkScaffold(title = "Money flow", onBack = onBack) {
        crash?.let { text ->
            SectionCard("Cashiro K crashed last time") {
                Text(text.lineSequence().take(2).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                androidx.compose.foundation.layout.Row {
                    androidx.compose.material3.TextButton(onClick = {
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("Cashiro K crash", text))
                        android.widget.Toast.makeText(ctx, "Crash details copied", android.widget.Toast.LENGTH_SHORT).show()
                    }) { Text("Copy details") }
                    androidx.compose.material3.TextButton(onClick = { com.ritesh.cashiro.fork.ForkCrashLog.clear(ctx); crash = null }) { Text("Dismiss") }
                }
            }
        }
        SectionCard("This month") {
            LabelValue("Spent (net of refunds)", money(s.spend), emphasize = true)
            LabelValue("Income", money(s.income))
            LabelValue("Invested", money(s.investment))
            Text(
                "Transfers between your accounts, card bill payments, IPO blocks and reversed payments are not counted as spending.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (s.cardsOwed.isNotEmpty()) SectionCard("Credit cards — amount owed") {
            s.cardsOwed.forEach { (label, owed) -> LabelValue(label, money(owed), emphasize = true) }
        }
        val items = listOf(
            HubItem("Needs attention", if (reviews == 0) "Nothing to review" else "$reviews item(s) to confirm", Icons.Rounded.NotificationsActive, ForkReview, reviews),
            HubItem("Couldn't read", if (unread == 0) "Every money SMS was read" else "$unread message(s) · teach Cashiro K once", Icons.Rounded.Sms, ForkUnreadSms, unread),
            HubItem("Credit cards", "Bill, due date, paid and unbilled per card", Icons.Rounded.CreditCard, ForkCardCycles),
            HubItem("Import statement", "Bank, credit card, Paytm or GPay: PDF, CSV or Excel", Icons.Rounded.UploadFile, ForkImport),
            HubItem("IPO applications", if (s.activeIpoCount == 0) "No money blocked" else "${s.activeIpoCount} active · ${money(s.activeIpoBlocked)} blocked", Icons.Rounded.ShowChart, ForkIpos),
            HubItem("SIPs", "Debits vs expected, missed SIPs", Icons.Rounded.Savings, ForkSips),
            HubItem("Accounts & reconciliation", "Own accounts, card owed, match balances", Icons.Rounded.AccountBalance, ForkAccounts),
            HubItem("Money-flow settings", "UPI Lite, wallets, merchant names", Icons.Rounded.Settings, ForkSettings),
        )
        items.forEachIndexed { i, item ->
            ListItem(
                headline = { Text(item.title, style = MaterialTheme.typography.bodyLarge) },
                supporting = { Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                leading = { Icon(item.icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                trailing = { if (item.badge > 0) Badge { Text(item.badge.toString()) } },
                onClick = { open(item.route) },
                shape = ListItemPosition.from(i, items.size).toShape(),
                padding = androidx.compose.foundation.layout.PaddingValues(0.dp),
            )
        }
    }
}

private data class HubItem(val title: String, val subtitle: String, val icon: ImageVector, val route: Any, val badge: Int = 0)
