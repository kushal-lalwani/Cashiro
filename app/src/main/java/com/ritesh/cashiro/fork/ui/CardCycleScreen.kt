package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.fork.ForkCards
import com.ritesh.cashiro.fork.core.ledger.CardCycleView
import com.ritesh.cashiro.fork.core.ledger.DueStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class CardCycleViewModel @Inject constructor(private val cards: ForkCards) : ViewModel() {
    private val _cycles = MutableStateFlow<List<ForkCards.Cycle>?>(null)
    val cycles: StateFlow<List<ForkCards.Cycle>?> = _cycles
    fun refresh() = viewModelScope.launch { _cycles.value = cards.cycles() }
}

private val cycleDay = DateTimeFormatter.ofPattern("d MMM yyyy")

@Composable
fun CardCycleScreen(onBack: () -> Unit, openImport: () -> Unit, openReconcile: (String) -> Unit, vm: CardCycleViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.refresh() }
    val cycles by vm.cycles.collectAsState()
    ForkScaffold(title = "Credit cards", onBack = onBack) {
        val list = cycles
        when {
            list == null -> {}
            list.isEmpty() -> EmptyState("No credit cards yet. They appear once a card SMS or a card statement is read.")
            else -> list.forEach { c -> CycleCard(c.label, c.view, openImport, openReconcile) }
        }
        Text(
            "The bill comes from your last card statement (import the PDF, or the bank's \"statement generated\" SMS). " +
                "Payments count once even when the bank, CRED and the card all send an SMS.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun CycleCard(label: String, v: CardCycleView, openImport: () -> Unit, openReconcile: (String) -> Unit) {
    SectionCard(label) {
        LabelValue("Status", statusText(v), emphasize = true)
        if (v.billed != null) {
            LabelValue("Bill (statement ${v.lastStatement?.statementDate?.format(cycleDay)})", money(v.billed))
            v.minDue?.let { LabelValue("Minimum due", money(it)) }
            v.dueDate?.let { LabelValue("Due date", it.format(cycleDay) + dueSuffix(v.daysToDue)) }
            LabelValue("Paid since statement", money(v.paidSinceStatement))
            LabelValue("Still to pay", money(v.remainingDue), emphasize = v.status == DueStatus.DUE || v.status == DueStatus.OVERDUE)
        }
        LabelValue("Unbilled (next bill so far)", money(v.unbilled))
        v.nextStatementDate?.let { LabelValue("Next statement", it.format(cycleDay)) }
        v.creditLimit?.let { LabelValue("Credit limit", money(it)) }
        v.availableEstimate?.let { LabelValue("Available (estimated)", money(it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (v.status == DueStatus.NO_STATEMENT) FilledTonalButton(onClick = openImport) { Text("Import statement") }
            TextButton(onClick = { openReconcile(v.accountKey) }) { Text("Reconcile") }
        }
    }
}

private fun statusText(v: CardCycleView): String = when (v.status) {
    DueStatus.NO_STATEMENT -> v.lastStatement?.let { "No statement since ${it.statementDate.format(cycleDay)}" } ?: "No statement yet"
    DueStatus.NOTHING_DUE -> "Nothing to pay this cycle"
    DueStatus.PAID -> "Bill paid"
    DueStatus.MIN_PAID -> "Minimum paid · ${money(v.remainingDue)} left"
    DueStatus.DUE -> "${money(v.remainingDue)} due" + dueSuffix(v.daysToDue)
    DueStatus.OVERDUE -> "Overdue · ${money(v.remainingDue)}"
}

private fun dueSuffix(days: Long?): String = when {
    days == null -> ""
    days < 0 -> " (${-days} days ago)"
    days == 0L -> " (today)"
    days == 1L -> " (tomorrow)"
    else -> " (in $days days)"
}
