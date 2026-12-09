package com.ritesh.cashiro.fork.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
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
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.fork.ForkAccounts
import com.ritesh.cashiro.fork.ForkLedger
import com.ritesh.cashiro.fork.ForkReconcileService
import com.ritesh.cashiro.fork.ForkSettingsService
import com.ritesh.cashiro.fork.core.reconcile.Reconciler
import com.ritesh.cashiro.fork.data.AccountProfileEntity
import com.ritesh.cashiro.fork.data.MerchantAliasEntity
import com.ritesh.cashiro.fork.data.ReconciliationLogEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject

private val dFmt = DateTimeFormatter.ofPattern("d MMM yyyy")
private val ROLES = listOf("BANK", "CREDIT_CARD", "WALLET", "UPI_LITE", "BROKER", "DEPOSIT", "EXTERNAL")

// ---------------------------------------------------------------- accounts

@HiltViewModel
class ForkAccountsViewModel @Inject constructor(
    private val accounts: ForkAccounts,
    private val reconcile: ForkReconcileService,
) : ViewModel() {
    data class Row(val account: ForkAccounts.Account, val figure: BigDecimal)
    private val _rows = MutableStateFlow<List<Row>>(emptyList())
    val rows: StateFlow<List<Row>> = _rows

    fun load() = viewModelScope.launch {
        val now = LocalDateTime.now()
        _rows.value = accounts.all().map { Row(it, reconcile.computed(it, now)) }
    }

    fun save(account: ForkAccounts.Account, role: String, own: String, name: String) = viewModelScope.launch {
        val p = account.profile ?: AccountProfileEntity(account.key, role)
        accounts.saveProfile(p.copy(role = role, ownIdentifiers = own.trim(), displayName = name.trim().ifBlank { null }, isOwn = role != "EXTERNAL"))
        load()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ForkAccountsScreen(onBack: () -> Unit, openReconcile: (String) -> Unit, vm: ForkAccountsViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.load() }
    val rows by vm.rows.collectAsState()
    ForkScaffold(title = "Accounts", onBack = onBack) {
        Text("Tell the app what each account is. Own accounts are used to detect self-transfers; " +
            "own names or UPI IDs in SMS text make that detection more confident.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (rows.isEmpty()) EmptyState("No accounts yet — they appear after the first SMS scan.")
        rows.forEach { r ->
            var role by remember(r.account.key) { mutableStateOf(r.account.role) }
            var own by remember(r.account.key) { mutableStateOf(r.account.profile?.ownIdentifiers.orEmpty()) }
            var name by remember(r.account.key) { mutableStateOf(r.account.profile?.displayName.orEmpty()) }
            SectionCard(r.account.label) {
                LabelValue(if (r.account.role == "CREDIT_CARD") "Amount owed" else "Balance (app)", money(r.figure), emphasize = true)
                r.account.profile?.reconciledUntil?.let { LabelValue("Reconciled up to", it.format(dFmt)) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp())) {
                    ROLES.forEach { x -> FilterChip(selected = role == x, onClick = { role = x }, label = { Text(x.lowercase().replace('_', ' ')) }) }
                }
                OutlinedTextField(name, { name = it }, label = { Text("Display name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(own, { own = it }, label = { Text("Own names / UPI IDs (comma separated)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp())) {
                    OutlinedButton(onClick = { vm.save(r.account, role, own, name) }) { Text("Save") }
                    FilledTonalButton(onClick = { openReconcile(r.account.key) }) { Text("Reconcile") }
                }
            }
        }
    }
}

private fun Int.dp() = androidx.compose.ui.unit.Dp(this.toFloat())

// ---------------------------------------------------------------- reconcile

@HiltViewModel
class ReconcileViewModel @Inject constructor(
    private val accounts: ForkAccounts,
    private val service: ForkReconcileService,
) : ViewModel() {
    data class State(
        val account: ForkAccounts.Account? = null,
        val result: Reconciler.Result? = null,
        val asOf: LocalDateTime = LocalDate.now().atTime(23, 59, 59),
        val message: String? = null,
    )
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    var history: Flow<List<ReconciliationLogEntity>> = emptyFlow(); private set

    fun load(key: String) = viewModelScope.launch {
        val acct = accounts.all().firstOrNull { it.key == key }
        _state.value = State(account = acct)
        history = service.history(key)
    }
    fun setDate(daysAgo: Long) { _state.value = _state.value.copy(asOf = LocalDate.now().minusDays(daysAgo).atTime(23, 59, 59), result = null) }
    fun check(entered: BigDecimal) = viewModelScope.launch {
        val a = _state.value.account ?: return@launch
        _state.value = _state.value.copy(result = service.check(a, entered, _state.value.asOf))
    }
    fun adjust() = viewModelScope.launch {
        val s = _state.value; val a = s.account ?: return@launch; val r = s.result ?: return@launch
        service.adjust(a, r, s.asOf)
        _state.value = s.copy(result = service.check(a, r.entered, s.asOf), message = "Adjustment added (not counted as spend or income)")
    }
    fun lock() = viewModelScope.launch {
        val s = _state.value; val a = s.account ?: return@launch; val r = s.result ?: return@launch
        service.lock(a, r, s.asOf)
        _state.value = s.copy(message = "Locked up to ${s.asOf.format(dFmt)}")
        load(a.key)
    }
    fun unlock() = viewModelScope.launch { _state.value.account?.let { service.unlock(it); load(it.key) } }
    fun messageShown() { _state.value = _state.value.copy(message = null) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReconcileScreen(accountKey: String, onBack: () -> Unit, prefill: String? = null, vm: ReconcileViewModel = hiltViewModel()) {
    LaunchedEffect(accountKey) { vm.load(accountKey) }
    val state by vm.state.collectAsState()
    val history by vm.history.collectAsState(initial = emptyList())
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { state.message?.let { snackbar.showSnackbar(it); vm.messageShown() } }
    var entered by remember { mutableStateOf(prefill.orEmpty()) }
    val isCard = state.account?.role == "CREDIT_CARD"

    ForkScaffold(title = "Reconcile", onBack = onBack, snackbar = snackbar) {
        val acct = state.account ?: run { EmptyState("Account not found"); return@ForkScaffold }
        SectionCard(acct.label) {
            Text(if (isCard) "Enter the statement's total amount due." else "Enter the balance shown in your bank app.",
                style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp())) {
                listOf(0L to "Today", 1L to "Yesterday", 7L to "A week ago").forEach { (d, label) ->
                    FilterChip(selected = state.asOf.toLocalDate() == LocalDate.now().minusDays(d), onClick = { vm.setDate(d) }, label = { Text(label) })
                }
            }
            OutlinedTextField(entered, { entered = it.filter { c -> c.isDigit() || c == '.' || c == '-' } },
                label = { Text(if (isCard) "Total due" else "Actual balance") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
            FilledTonalButton(enabled = entered.toBigDecimalOrNull() != null, onClick = { vm.check(entered.toBigDecimal()) }) { Text("Compare") }
            acct.profile?.reconciledUntil?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Locked up to ${it.format(dFmt)}", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = vm::unlock) { Text("Unlock") }
                }
            }
        }
        state.result?.let { r ->
            SectionCard("Result") {
                LabelValue("You entered", money(r.entered))
                LabelValue("App figure", money(r.computed))
                LabelValue("Difference", money(r.difference), emphasize = true)
                if (r.balanced) {
                    Text("Balanced. Lock to protect transactions up to this date.", style = MaterialTheme.typography.bodySmall)
                    FilledTonalButton(onClick = vm::lock) { Text("Lock") }
                } else {
                    if (r.suspects.isEmpty()) Text("No obvious suspects. Check for missing SMS (cash, wallet spends) or accept an adjustment.",
                        style = MaterialTheme.typography.bodySmall)
                    r.suspects.forEach { s ->
                        HorizontalDivider()
                        Column {
                            Text("${money(s.txn.amount)} · ${s.txn.merchant} · ${s.txn.dateTime.format(dFmt)}", style = MaterialTheme.typography.bodyMedium)
                            Text(s.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    OutlinedButton(onClick = vm::adjust) { Text("Accept adjustment of ${money(r.difference.abs())}") }
                }
            }
        }
        if (history.isNotEmpty()) SectionCard("History") {
            history.forEach { h ->
                LabelValue(h.asOf.format(dFmt), "entered ${money(h.enteredBalance)} · diff ${money(h.difference)}" + if (h.locked) " · locked" else "")
            }
        }
    }
}

// ---------------------------------------------------------------- settings

@HiltViewModel
class ForkSettingsViewModel @Inject constructor(private val service: ForkSettingsService) : ViewModel() {
    val settings: StateFlow<Map<String, String>> = service.observeSettings().map { l -> l.associate { it.key to it.value } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
    val aliases: StateFlow<List<MerchantAliasEntity>> = service.observeAliases().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    fun toggle(key: String, value: Boolean) = viewModelScope.launch { service.put(key, value.toString()) }
    fun addAlias(key: String, name: String, category: String) = viewModelScope.launch {
        val n = service.saveAlias(key, name, category)
        _message.value = "Saved; updated $n existing transaction(s)"
    }
    fun deleteAlias(key: String) = viewModelScope.launch { service.deleteAlias(key) }
    fun messageShown() { _message.value = null }
}

@Composable
fun ForkSettingsScreen(onBack: () -> Unit, vm: ForkSettingsViewModel = hiltViewModel()) {
    val settings by vm.settings.collectAsState()
    val aliases by vm.aliases.collectAsState()
    val message by vm.message.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snackbar.showSnackbar(it); vm.messageShown() } }
    var key by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("") }

    ForkScaffold(title = "Money-flow settings", onBack = onBack, snackbar = snackbar) {
        SectionCard("Wallets & UPI Lite") {
            Toggle(
                "Count UPI Lite top-ups as spending",
                "Bank SMS only shows the top-up, not each UPI Lite payment. On: the top-up is spending (category UPI Lite).",
                settings[ForkLedger.KEY_UPI_LITE_IS_SPEND]?.toBooleanStrictOrNull() ?: true,
            ) { vm.toggle(ForkLedger.KEY_UPI_LITE_IS_SPEND, it) }
            HorizontalDivider()
            Toggle(
                "Count Amazon Pay balance top-ups as spending",
                "Off (default): a top-up is a transfer to your wallet; log wallet spends manually against the wallet account.",
                settings[ForkLedger.KEY_WALLET_TOPUP_IS_SPEND]?.toBooleanStrictOrNull() ?: false,
            ) { vm.toggle(ForkLedger.KEY_WALLET_TOPUP_IS_SPEND, it) }
        }
        SectionCard("Cash") {
            Toggle(
                "Track cash from ATM withdrawals",
                "On: an ATM withdrawal moves money into your Cash wallet (not spending) and a cash deposit moves it back. " +
                    "Add cash spends against the Cash wallet.",
                settings[com.ritesh.cashiro.fork.ForkCash.KEY_CASH_FROM_ATM]?.toBooleanStrictOrNull() ?: true,
            ) { vm.toggle(com.ritesh.cashiro.fork.ForkCash.KEY_CASH_FROM_ATM, it) }
        }
        SectionCard("Payment app notifications") {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Toggle(
                "Read Amazon Pay, Paytm, CRED, PhonePe and GPay notifications",
                "Off by default. Catches wallet spends and payments from accounts that send no SMS. A notification for a " +
                    "payment the bank also sends an SMS for is dropped as a duplicate. Needs notification access.",
                settings[com.ritesh.cashiro.fork.ForkSignals.KEY_WALLET_NOTIFICATIONS]?.toBooleanStrictOrNull() ?: false,
            ) {
                vm.toggle(com.ritesh.cashiro.fork.ForkSignals.KEY_WALLET_NOTIFICATIONS, it)
                com.ritesh.cashiro.fork.ForkHooks.walletNotificationsEnabled = it
            }
            TextButton(onClick = {
                runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text("Open notification access") }
        }
        SectionCard("Merchant names") {
            Text("Rename a UPI ID once (e.g. xyz@ybl → Tea stall, Food). Applies to past and future transactions.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(key, { key = it }, label = { Text("UPI ID or merchant text") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(name, { name = it }, label = { Text("Display name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(category, { category = it }, label = { Text("Category (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            FilledTonalButton(enabled = key.isNotBlank() && name.isNotBlank(), onClick = {
                vm.addAlias(key, name, category); key = ""; name = ""; category = ""
            }) { Text("Save & apply") }
            aliases.forEach { a ->
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(a.displayName, style = MaterialTheme.typography.bodyMedium)
                        Text(a.matchKey + (a.category?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { vm.deleteAlias(a.matchKey) }) { Text("Remove") }
                }
            }
        }
    }
}

@Composable
private fun Toggle(title: String, help: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(help, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
