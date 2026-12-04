package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.ForkAccounts
import com.ritesh.cashiro.fork.ForkActions
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class ForkTransactionViewModel @Inject constructor(
    private val actions: ForkActions,
    private val accounts: ForkAccounts,
) : ViewModel() {
    data class State(
        val view: ForkActions.TxnView? = null,
        val accounts: List<ForkAccounts.Account> = emptyList(),
        val candidates: List<TransactionEntity> = emptyList(),
        val message: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var txnId = 0L

    fun load(id: Long) {
        txnId = id
        viewModelScope.launch { _state.value = _state.value.copy(view = actions.view(id), accounts = accounts.all()) }
    }

    private fun run(message: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            block()
            _state.value = _state.value.copy(view = actions.view(txnId), message = message)
        }
    }

    fun messageShown() { _state.value = _state.value.copy(message = null) }
    fun setKind(kind: TxnKind, tag: KindTag? = null) = run("Marked as ${kind.label()}") { actions.setKind(txnId, kind, tag) }
    fun resetKind() = run("Back to automatic") { actions.resetKind(txnId) }
    fun unlink(link: TxnLinkEntity) = run("Unlinked; this pair will not be matched again") { actions.unlink(link) }
    fun markSelfTransfer(account: ForkAccounts.Account, createLeg: Boolean) = run("Marked as self-transfer") {
        actions.markSelfTransfer(txnId, account.bankName, account.last4, createLeg)
    }
    fun markCardPayment(card: ForkAccounts.Account?) = run("Marked as card bill payment") { actions.markCardPayment(txnId, card?.key) }
    fun loadCandidates(type: LinkType) = viewModelScope.launch {
        _state.value = _state.value.copy(candidates = actions.returnCandidates(txnId, type))
    }
    fun markReturned(type: LinkType, amount: BigDecimal?, creditId: Long?) =
        run(if (creditId == null) "Marked pending; it links automatically when the credit arrives" else "Linked") {
            actions.markReturned(txnId, type, amount, creditId)
        }
    fun clearPending() = run("Pending cleared") { actions.clearPending(txnId) }
}

private fun TxnKind.label() = name.lowercase().replaceFirstChar { it.uppercase() }
private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm")

private enum class Dialog { NONE, SELF_TRANSFER, CARD, REVERSED, REFUNDED }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ForkTransactionScreen(
    transactionId: Long,
    onBack: () -> Unit,
    openTransaction: (Long) -> Unit,
    vm: ForkTransactionViewModel = hiltViewModel(),
) {
    LaunchedEffect(transactionId) { vm.load(transactionId) }
    val state by vm.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { state.message?.let { snackbar.showSnackbar(it); vm.messageShown() } }
    var dialog by remember { mutableStateOf(Dialog.NONE) }

    ForkScaffold(title = "Money flow", onBack = onBack, snackbar = snackbar) {
        val view = state.view ?: run { EmptyState("Loading…"); return@ForkScaffold }
        val txn = view.txn
        SectionCard {
            Text(txn.merchantName, style = MaterialTheme.typography.titleMedium)
            LabelValue("Amount", money(txn.amount), emphasize = true)
            LabelValue("When", txn.dateTime.format(dateFmt))
            LabelValue("Account", listOfNotNull(txn.bankName, txn.accountNumber?.let { "••$it" }).joinToString(" "))
            LabelValue("Recorded as", txn.transactionType.name.lowercase())
            LabelValue("Counts as", (view.kind?.label() ?: "upstream default") +
                (view.meta?.tag?.let { " · ${it.lowercase().replace('_', ' ')}" } ?: ""), emphasize = true)
            LabelValue("Decided by", if (view.meta?.source == "MANUAL") "you (never changed automatically)" else "automatic rules")
            view.meta?.status?.takeIf { it != "NONE" }?.let { status ->
                LabelValue("Status", status.lowercase().replace('_', ' ') + (view.meta.pendingAmount?.let { " · ${money(it)}" } ?: ""))
                TextButton(onClick = vm::clearPending) { Text("Clear pending") }
            }
        }

        SectionCard("Counts as") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(TxnKind.EXPENSE, TxnKind.INCOME, TxnKind.TRANSFER, TxnKind.INVESTMENT, TxnKind.REFUND, TxnKind.REVERSAL)
                    .forEach { k -> FilterChip(selected = view.kind == k, onClick = { vm.setKind(k) }, label = { Text(k.label()) }) }
            }
            if (view.meta?.source == "MANUAL") TextButton(onClick = vm::resetKind) { Text("Reset to automatic") }
        }

        SectionCard("Actions") {
            val isDebit = txn.transactionType.name !in setOf("INCOME", "BORROWED")
            FilledTonalButton(onClick = { dialog = Dialog.SELF_TRANSFER }, modifier = Modifier.fillMaxWidth()) { Text("Mark as self-transfer") }
            if (isDebit) {
                FilledTonalButton(onClick = { dialog = Dialog.CARD }, modifier = Modifier.fillMaxWidth()) { Text("Mark as card bill payment") }
                FilledTonalButton(onClick = { vm.loadCandidates(LinkType.REVERSAL); dialog = Dialog.REVERSED }, modifier = Modifier.fillMaxWidth()) { Text("Mark reversed") }
                FilledTonalButton(onClick = { vm.loadCandidates(LinkType.REFUND); dialog = Dialog.REFUNDED }, modifier = Modifier.fillMaxWidth()) { Text("Mark refunded") }
                OutlinedButton(onClick = { vm.setKind(TxnKind.INVESTMENT, KindTag.SIP) }, modifier = Modifier.fillMaxWidth()) { Text("Mark as SIP") }
            }
        }

        SectionCard("Linked transactions") {
            if (view.links.isEmpty()) Text("None", color = MaterialTheme.colorScheme.onSurfaceVariant)
            view.links.forEachIndexed { i, (link, other) ->
                if (i > 0) HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable(enabled = other != null) { other?.let { openTransaction(it.id) } }) {
                        Text("${link.type.lowercase().replace('_', ' ')} · ${money(link.amount)}", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            other?.let { "${it.merchantName} · ${it.bankName ?: ""} ••${it.accountNumber ?: ""} · ${it.dateTime.format(dateFmt)}" } ?: "deleted transaction",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(if (link.source == "MANUAL") "linked by you" else "auto: ${link.reason}", style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(onClick = { vm.unlink(link) }) { Text("Unlink") }
                }
            }
        }
    }

    when (dialog) {
        Dialog.SELF_TRANSFER -> AccountPickerDialog(
            title = "Transfer to/from which own account?",
            accounts = state.accounts.filter { it.key != state.view?.txn?.let { t -> "${t.bankName}|${t.accountNumber}" } && it.role != "CREDIT_CARD" },
            showCreateLeg = true,
            onDismiss = { dialog = Dialog.NONE },
            onPick = { acct, create -> acct?.let { vm.markSelfTransfer(it, create) }; dialog = Dialog.NONE },
        )
        Dialog.CARD -> AccountPickerDialog(
            title = "Which card was paid?",
            accounts = state.accounts.filter { it.role == "CREDIT_CARD" },
            allowNone = true,
            onDismiss = { dialog = Dialog.NONE },
            onPick = { acct, _ -> vm.markCardPayment(acct); dialog = Dialog.NONE },
        )
        Dialog.REVERSED, Dialog.REFUNDED -> ReturnDialog(
            type = if (dialog == Dialog.REVERSED) LinkType.REVERSAL else LinkType.REFUND,
            original = state.view?.txn,
            candidates = state.candidates,
            onDismiss = { dialog = Dialog.NONE },
            onConfirm = { type, amount, creditId -> vm.markReturned(type, amount, creditId); dialog = Dialog.NONE },
        )
        Dialog.NONE -> {}
    }
}

@Composable
private fun AccountPickerDialog(
    title: String,
    accounts: List<ForkAccounts.Account>,
    onDismiss: () -> Unit,
    onPick: (ForkAccounts.Account?, Boolean) -> Unit,
    showCreateLeg: Boolean = false,
    allowNone: Boolean = false,
) {
    var selected by remember { mutableStateOf<ForkAccounts.Account?>(null) }
    var createLeg by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (accounts.isEmpty()) Text("No matching accounts yet.")
                accounts.forEach { a ->
                    Row(Modifier.fillMaxWidth().clickable { selected = a }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected == a, onClick = { selected = a })
                        Text(a.label)
                    }
                }
                if (allowNone) {
                    Row(Modifier.fillMaxWidth().clickable { selected = null }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected == null, onClick = { selected = null })
                        Text("Not sure / other card")
                    }
                }
                if (showCreateLeg) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        Checkbox(checked = createLeg, onCheckedChange = { createLeg = it })
                        Text("Create the other leg if no SMS exists", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = allowNone || selected != null, onClick = { onPick(selected, createLeg) }) { Text("Confirm") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReturnDialog(
    type: LinkType,
    original: TransactionEntity?,
    candidates: List<TransactionEntity>,
    onDismiss: () -> Unit,
    onConfirm: (LinkType, BigDecimal?, Long?) -> Unit,
) {
    var partial by remember { mutableStateOf(false) }
    var amountText by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<Long?>(null) }
    val amount = if (partial) amountText.toBigDecimalOrNull() else null
    val word = if (type == LinkType.REVERSAL) "reversal" else "refund"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (type == LinkType.REVERSAL) "Mark reversed" else "Mark refunded") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !partial, onClick = { partial = false }, label = { Text("Full ${money(original?.amount)}") })
                    FilterChip(selected = partial, onClick = { partial = true }, label = { Text("Partial") })
                }
                if (partial) OutlinedTextField(
                    value = amountText, onValueChange = { amountText = it.filter { c -> c.isDigit() || c == '.' } },
                    label = { Text("Amount returned") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
                Text("Pick the $word credit if it already arrived:", style = MaterialTheme.typography.bodySmall)
                if (candidates.isEmpty()) Text("No credits found yet.", style = MaterialTheme.typography.bodySmall)
                candidates.forEach { c ->
                    Row(Modifier.fillMaxWidth().clickable { chosen = c.id }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = chosen == c.id, onClick = { chosen = c.id })
                        Text("${money(c.amount)} · ${c.merchantName} · ${c.dateTime.format(dateFmt)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
                AssistChip(onClick = { chosen = null }, label = { Text("Not arrived yet — mark pending") })
            }
        },
        confirmButton = {
            TextButton(enabled = !partial || amount != null, onClick = { onConfirm(type, amount, chosen) }) {
                Text(if (chosen == null) "Mark pending" else "Link")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
