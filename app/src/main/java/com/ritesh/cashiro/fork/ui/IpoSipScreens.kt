package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.fork.ForkAccounts
import com.ritesh.cashiro.fork.ForkTrackers
import com.ritesh.cashiro.fork.core.trackers.Ipo
import com.ritesh.cashiro.fork.core.trackers.IpoStatus
import com.ritesh.cashiro.fork.core.trackers.SipMonthStatus
import com.ritesh.cashiro.fork.core.trackers.SipPlan
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import javax.inject.Inject

private val dayFmt = DateTimeFormatter.ofPattern("d MMM yyyy")

// ---------------------------------------------------------------- IPO

@HiltViewModel
class IpoViewModel @Inject constructor(private val trackers: ForkTrackers, private val accounts: ForkAccounts) : ViewModel() {
    data class State(val ipos: List<Ipo> = emptyList(), val accounts: List<ForkAccounts.Account> = emptyList())
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    fun load() = viewModelScope.launch {
        _state.value = State(trackers.ipos().sortedByDescending { it.blockDate }, accounts.all().filter { it.role != "CREDIT_CARD" })
    }
    private fun act(block: suspend () -> Unit) = viewModelScope.launch { block(); load() }
    fun add(name: String?, account: ForkAccounts.Account, amount: BigDecimal) =
        act { trackers.addIpo(name, account.bankName, account.last4, amount, LocalDateTime.now()) }
    fun unblock(ipo: Ipo) = act { trackers.markUnblocked(ipo) }
    fun allot(ipo: Ipo, amount: BigDecimal) = act { trackers.markAllotted(ipo, amount) }
    fun rename(ipo: Ipo, name: String) = act { trackers.rename(ipo, name) }
    fun delete(ipo: Ipo) = act { trackers.delete(ipo) }
}

@Composable
fun IpoTrackerScreen(onBack: () -> Unit, vm: IpoViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.load() }
    val state by vm.state.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var allotting by remember { mutableStateOf<Ipo?>(null) }
    var renaming by remember { mutableStateOf<Ipo?>(null) }
    val active = state.ipos.filter { it.status == IpoStatus.BLOCKED }
    val history = state.ipos - active.toSet()

    ForkScaffold(
        title = "IPO applications", onBack = onBack,
        actions = { IconButton(onClick = { adding = true }) { Icon(Icons.Rounded.Add, contentDescription = "Add IPO") } },
    ) {
        SectionCard("Active") {
            LabelValue("Money blocked", money(active.fold(BigDecimal.ZERO) { a, i -> a + i.amountBlocked }), emphasize = true)
            Text("Blocked money lowers your available balance but is never counted as spending.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.ipos.isEmpty()) EmptyState("No IPO applications yet. They appear automatically from ASBA / UPI mandate block SMS, or tap + to add one.")
        active.forEach { ipo ->
            SectionCard(ipo.displayName) {
                IpoDetails(ipo)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { vm.unblock(ipo) }) { Text("Mark unblocked") }
                    FilledTonalButton(onClick = { allotting = ipo }) { Text("Mark allotted") }
                    TextButton(onClick = { renaming = ipo }) { Text("Edit") }
                    TextButton(onClick = { vm.delete(ipo) }) { Text("Delete") }
                }
            }
        }
        if (history.isNotEmpty()) Text("History", style = MaterialTheme.typography.titleSmall)
        history.forEach { ipo ->
            SectionCard(ipo.displayName) {
                IpoDetails(ipo)
                Row {
                    if (ipo.source == "ASSUMED") TextButton(onClick = { allotting = ipo }) { Text("I got shares") }
                    TextButton(onClick = { renaming = ipo }) { Text("Edit") }; TextButton(onClick = { vm.delete(ipo) }) { Text("Delete") }
                }
            }
        }
    }

    if (adding) AddIpoDialog(state.accounts, onDismiss = { adding = false }) { name, acct, amount -> vm.add(name, acct, amount); adding = false }
    allotting?.let { ipo ->
        AmountDialog("Allotted amount", "Blocked ${money(ipo.amountBlocked)}. The rest is released back to your account.", ipo.amountBlocked,
            onDismiss = { allotting = null }) { amt -> vm.allot(ipo, amt); allotting = null }
    }
    renaming?.let { ipo ->
        TextDialog("IPO name", ipo.name.orEmpty(), onDismiss = { renaming = null }) { vm.rename(ipo, it); renaming = null }
    }
}

@Composable
private fun IpoDetails(ipo: Ipo) {
    LabelValue("Status", ipo.status.name.lowercase().replace('_', ' '), emphasize = true)
    LabelValue("Blocked", "${money(ipo.amountBlocked)} on ${ipo.blockDate.format(dayFmt)}")
    LabelValue("Account", ipo.accountKey.replace("|", " ••"))
    ipo.allotted?.let { LabelValue("Allotted (invested)", money(it)) }
    if (ipo.status != IpoStatus.BLOCKED) LabelValue("Released", money(ipo.released))
    when (ipo.source) {
        "MANUAL" -> Text("Updated by you", style = MaterialTheme.typography.labelSmall)
        "ASSUMED" -> Text("No allotment debit within 10 days, so treated as not allotted. Got shares? Tap \"I got shares\".",
            style = MaterialTheme.typography.labelSmall)
        "REPLACED" -> Text("Replaced by a newer mandate for the same IPO.", style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun AddIpoDialog(accounts: List<ForkAccounts.Account>, onDismiss: () -> Unit, onAdd: (String?, ForkAccounts.Account, BigDecimal) -> Unit) {
    var name by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var acct by remember { mutableStateOf(accounts.firstOrNull()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add IPO application") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("IPO name (optional)") }, singleLine = true)
                OutlinedTextField(amount, { amount = it.filter { c -> c.isDigit() || c == '.' } }, label = { Text("Amount blocked") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                Text("Blocked in", style = MaterialTheme.typography.bodySmall)
                accounts.forEach { a ->
                    Row(Modifier.fillMaxWidth().clickable { acct = a }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = acct == a, onClick = { acct = a }); Text(a.label)
                    }
                }
            }
        },
        confirmButton = {
            val amt = amount.toBigDecimalOrNull()
            TextButton(enabled = amt != null && acct != null, onClick = { onAdd(name.ifBlank { null }, acct!!, amt!!) }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun AmountDialog(title: String, help: String, initial: BigDecimal?, onDismiss: () -> Unit, onConfirm: (BigDecimal) -> Unit) {
    var text by remember { mutableStateOf(initial?.stripTrailingZeros()?.toPlainString().orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(help, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(text, { text = it.filter { c -> c.isDigit() || c == '.' || c == '-' } }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
        },
        confirmButton = { TextButton(enabled = text.toBigDecimalOrNull() != null, onClick = { onConfirm(text.toBigDecimal()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun TextDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true) },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- SIP

@HiltViewModel
class SipViewModel @Inject constructor(private val trackers: ForkTrackers) : ViewModel() {
    data class Row(val plan: SipPlan, val thisMonth: SipMonthStatus, val lastMonth: SipMonthStatus)
    private val _rows = MutableStateFlow<List<Row>>(emptyList())
    val rows: StateFlow<List<Row>> = _rows

    fun load() = viewModelScope.launch {
        val now = YearMonth.now()
        _rows.value = trackers.sipPlans().map { Row(it, trackers.sipStatus(it, now), trackers.sipStatus(it, now.minusMonths(1))) }
    }
    fun rename(plan: SipPlan, name: String) = viewModelScope.launch { trackers.renameSip(plan, name); load() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SipScreen(onBack: () -> Unit, vm: SipViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.load() }
    val rows by vm.rows.collectAsState()
    var renaming by remember { mutableStateOf<SipPlan?>(null) }
    ForkScaffold(title = "SIPs", onBack = onBack) {
        SectionCard("Overview") {
            LabelValue("Active SIPs", rows.size.toString())
            LabelValue("Monthly commitment", money(rows.fold(BigDecimal.ZERO) { a, r -> a + r.plan.amount }), emphasize = true)
            LabelValue("Invested to date", money(rows.fold(BigDecimal.ZERO) { a, r -> a + r.plan.totalInvested }))
            Text("SIP debits are investments: they are kept out of monthly spending.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rows.isEmpty()) EmptyState("No SIPs detected yet. Use \"Mark as SIP\" on a debit to add one.")
        rows.forEach { r ->
            SectionCard(r.plan.name) {
                LabelValue("Amount", "${money(r.plan.amount)} around day ${r.plan.debitDay}")
                LabelValue("Account", r.plan.accountKey.replace("|", " ••"))
                LabelValue("Invested to date", "${money(r.plan.totalInvested)} (${r.plan.debits.size} debits)")
                MonthLine(r.thisMonth)
                MonthLine(r.lastMonth)
                OutlinedButton(onClick = { renaming = r.plan }) { Text("Rename") }
            }
        }
    }
    renaming?.let { p -> TextDialog("SIP name", p.name, onDismiss = { renaming = null }) { vm.rename(p, it); renaming = null } }
}

@Composable
private fun MonthLine(s: SipMonthStatus) {
    val label = s.month.format(DateTimeFormatter.ofPattern("MMM yyyy"))
    val debit = s.debited
    val (text, color) = when {
        debit != null -> "debited ${money(debit.amount)} on ${debit.dateTime.format(dayFmt)}" to MaterialTheme.colorScheme.onSurface
        s.missed -> "MISSED — no debit by day ${s.plan.debitDay + 3}" to MaterialTheme.colorScheme.error
        else -> "expected around day ${s.plan.debitDay}" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = if (color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else color)
    }
}
