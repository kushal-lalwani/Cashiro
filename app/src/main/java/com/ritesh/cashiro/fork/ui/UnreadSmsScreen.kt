package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.fork.ForkSmsLearning
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.parsing.RuleLearner
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.UnreadSmsEntity
import com.ritesh.parser.core.TransactionType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class UnreadSmsViewModel @Inject constructor(
    forkDb: ForkDatabase,
    private val learning: ForkSmsLearning,
) : ViewModel() {
    val unread: StateFlow<List<UnreadSmsEntity>> = forkDb.smsDao().observeNew().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val rules = forkDb.smsDao().observeRules().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun bankName(sender: String) = learning.defaultBankName(sender)
    fun teach(id: Long, amount: RuleLearner.Span, merchant: RuleLearner.Span?, account: RuleLearner.Span?, type: TransactionType, kind: TxnKind, bank: String) =
        viewModelScope.launch {
            val n = learning.teach(id, amount, merchant, account, type, kind, bank)
            _message.value = if (n > 0) "Rule saved: read $n message(s)" else "Rule saved; it didn't read any waiting message"
        }
    fun ignore(id: Long, similar: Boolean) = viewModelScope.launch { learning.ignore(id, similar); _message.value = "Hidden" }
    fun deleteRule(id: Long) = viewModelScope.launch { learning.deleteRule(id); _message.value = "Rule deleted" }
    fun shown() { _message.value = null }
}

private val when_ = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm")

@Composable
fun UnreadSmsScreen(onBack: () -> Unit, vm: UnreadSmsViewModel = hiltViewModel()) {
    val unread by vm.unread.collectAsState()
    val rules by vm.rules.collectAsState()
    val message by vm.message.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snackbar.showSnackbar(it); vm.shown() } }
    var teaching by remember { mutableStateOf<UnreadSmsEntity?>(null) }

    ForkScaffold(title = "Couldn't read", onBack = onBack, snackbar = snackbar) {
        Text(
            "Money messages no parser understood. Open one and mark the amount (and merchant): Cashiro K learns that wording " +
                "and reads it, and every message like it, from now on.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (unread.isEmpty()) EmptyState("Nothing waiting. Every money SMS was read.")
        // Group by sender so one rule can clear many messages.
        unread.groupBy { it.senderKey }.forEach { (sender, list) ->
            SectionCard("$sender · ${list.size}") {
                list.take(5).forEachIndexed { i, sms ->
                    if (i > 0) HorizontalDivider()
                    Column(Modifier.fillMaxWidth().clickable { teaching = sms }.padding(vertical = 6.dp)) {
                        Text(sms.body, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                        Text(sms.receivedAt.format(when_), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (list.size > 5) Text("+ ${list.size - 5} more", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (rules.isNotEmpty()) SectionCard("Your rules") {
            rules.forEachIndexed { i, r ->
                if (i > 0) HorizontalDivider()
                Text("${r.senderKey} · ${if (r.ignore) "not a transaction" else "${r.kind.lowercase()} · ${r.bankName}"}", style = MaterialTheme.typography.bodyMedium)
                Text(r.example, style = MaterialTheme.typography.bodySmall, maxLines = 2, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { vm.deleteRule(r.id) }) { Text("Delete rule") }
            }
        }
    }

    teaching?.let { sms ->
        TeachDialog(sms, vm.bankName(sms.sender), onDismiss = { teaching = null },
            onIgnore = { similar -> vm.ignore(sms.id, similar); teaching = null },
            onTeach = { a, m, acc, type, kind, bank -> vm.teach(sms.id, a, m, acc, type, kind, bank); teaching = null })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TeachDialog(
    sms: UnreadSmsEntity, defaultBank: String, onDismiss: () -> Unit, onIgnore: (Boolean) -> Unit,
    onTeach: (RuleLearner.Span, RuleLearner.Span?, RuleLearner.Span?, TransactionType, TxnKind, String) -> Unit,
) {
    val body = sms.body.trim()
    val amounts = remember(body) { RuleLearner.amountSpans(body) }
    val accounts = remember(body) { RuleLearner.accountSpans(body) }
    var amount by remember { mutableStateOf(amounts.firstOrNull()) }
    var account by remember { mutableStateOf(accounts.firstOrNull()) }
    var merchantText by remember { mutableStateOf("") }
    var moneyIn by remember { mutableStateOf(Regex("(?i)credited|received|refund").containsMatchIn(body) && !Regex("(?i)debited|spent|paid").containsMatchIn(body)) }
    var kind by remember { mutableStateOf<TxnKind?>(null) }
    var bank by remember { mutableStateOf(defaultBank) }
    val merchantSpan = merchantText.trim().takeIf { it.length >= 2 }?.let { t -> body.indexOf(t).takeIf { it >= 0 }?.let { RuleLearner.Span(it, it + t.length) } }
    fun part(s: RuleLearner.Span) = body.substring(s.start, s.end)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Teach this message") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body, style = MaterialTheme.typography.bodySmall)
                Text("Amount", style = MaterialTheme.typography.labelLarge)
                if (amounts.isEmpty()) Text("No amount found: this can only be hidden.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    amounts.forEach { s -> FilterChip(selected = amount == s, onClick = { amount = s }, label = { Text(part(s)) }) }
                }
                Text("Money", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = !moneyIn, onClick = { moneyIn = false }, label = { Text("Went out") })
                    FilterChip(selected = moneyIn, onClick = { moneyIn = true }, label = { Text("Came in") })
                }
                Text("Counts as", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val options = if (moneyIn) listOf(TxnKind.INCOME, TxnKind.REFUND, TxnKind.TRANSFER) else listOf(TxnKind.EXPENSE, TxnKind.TRANSFER, TxnKind.INVESTMENT)
                    options.forEach { k ->
                        FilterChip(selected = (kind ?: options.first()) == k, onClick = { kind = k }, label = { Text(k.name.lowercase().replaceFirstChar { it.uppercase() }) })
                    }
                }
                OutlinedTextField(merchantText, { merchantText = it }, label = { Text("Merchant (copy the words from the message, optional)") },
                    isError = merchantText.isNotBlank() && merchantSpan == null, singleLine = true)
                if (accounts.isNotEmpty()) {
                    Text("Account", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        accounts.forEach { s -> FilterChip(selected = account == s, onClick = { account = s }, label = { Text("••" + part(s)) }) }
                        FilterChip(selected = account == null, onClick = { account = null }, label = { Text("None") })
                    }
                }
                OutlinedTextField(bank, { bank = it }, label = { Text("Bank / wallet name") }, singleLine = true)
                Column {
                    TextButton(onClick = { onIgnore(false) }) { Text("Not a transaction") }
                    TextButton(onClick = { onIgnore(true) }) { Text("Not a transaction — hide all like it") }
                }
            }
        },
        confirmButton = {
            val ok = amount != null && (merchantText.isBlank() || merchantSpan != null) &&
                listOfNotNull(amount, merchantSpan, account).sortedBy { it.start }.zipWithNext().all { (a, b) -> a.end <= b.start }
            TextButton(enabled = ok, onClick = {
                val k = kind ?: if (moneyIn) TxnKind.INCOME else TxnKind.EXPENSE
                onTeach(amount!!, merchantSpan, account, if (moneyIn) TransactionType.INCOME else TransactionType.EXPENSE, k, bank)
            }) { Text("Save rule") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
