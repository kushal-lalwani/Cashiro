package com.ritesh.cashiro.fork.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ritesh.cashiro.fork.ForkStatementImport
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.statement.StatementImporter
import com.ritesh.cashiro.fork.core.statement.StatementImporter.Match
import com.ritesh.cashiro.fork.core.statement.StatementKind
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.StatementRecordEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class StatementImportViewModel @Inject constructor(
    private val importer: ForkStatementImport,
    forkDb: ForkDatabase,
) : ViewModel() {
    data class UiState(
        val busy: Boolean = false,
        val uri: Uri? = null,
        val askPassword: Boolean = false,
        val wrongPassword: Boolean = false,
        val preview: ForkStatementImport.Preview? = null,
        val include: Set<Int> = emptySet(),
        val result: ForkStatementImport.CommitResult? = null,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    val history: StateFlow<List<StatementRecordEntity>> = forkDb.statementDao().observeAll().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun open(uri: Uri, password: String? = null, remember: String? = null) = viewModelScope.launch {
        _state.update { it.copy(busy = true, uri = uri, result = null, preview = null, message = null) }
        when (val r = importer.read(uri, password)) {
            is ForkStatementImport.ReadResult.NeedsPassword -> _state.update { it.copy(busy = false, askPassword = true, wrongPassword = false) }
            is ForkStatementImport.ReadResult.WrongPassword -> _state.update { it.copy(busy = false, askPassword = true, wrongPassword = true) }
            is ForkStatementImport.ReadResult.Error -> _state.update { it.copy(busy = false, askPassword = false, message = r.message) }
            is ForkStatementImport.ReadResult.Ok -> {
                if (password != null && !remember.isNullOrBlank()) importer.passwords.save(remember, password)
                val p = importer.preview(r.statement, null)
                _state.update { it.copy(busy = false, askPassword = false, preview = p, include = defaultInclude(p)) }
            }
        }
    }

    private fun defaultInclude(p: ForkStatementImport.Preview) = p.plan.filter { it.match is Match.New && it.target != null }.map { it.index }.toSet()

    fun cancelPassword() = _state.update { it.copy(askPassword = false) }

    fun toggle(index: Int) = _state.update { s -> s.copy(include = if (index in s.include) s.include - index else s.include + index) }

    fun retarget(sourceKey: String, choice: ForkStatementImport.AccountChoice?) = viewModelScope.launch {
        val p = _state.value.preview ?: return@launch
        val overrides = p.targets + (sourceKey to choice?.let { StatementImporter.Target(it.bankName, it.last4) })
        val np = importer.preview(p.statement, p.fileName, overrides)
        _state.update { it.copy(preview = np, include = defaultInclude(np)) }
    }

    fun commit() = viewModelScope.launch {
        val s = _state.value
        val p = s.preview ?: return@launch
        _state.update { it.copy(busy = true) }
        val r = runCatching { importer.commit(p, s.include) }
        _state.update {
            it.copy(busy = false, preview = if (r.isSuccess) null else p, result = r.getOrNull(),
                message = r.exceptionOrNull()?.let { e -> "Import failed: ${e.message}" })
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }
}

private val dateFmt = DateTimeFormatter.ofPattern("d MMM yyyy")
private val dayFmt = DateTimeFormatter.ofPattern("d MMM")

@Composable
fun StatementImportScreen(onBack: () -> Unit, open: (Any) -> Unit, vm: StatementImportViewModel = hiltViewModel()) {
    val s by vm.state.collectAsState()
    val history by vm.history.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(s.message) { s.message?.let { snackbar.showSnackbar(it); vm.messageShown() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.open(it) } }
    val pick = {
        picker.launch(arrayOf(
            "application/pdf", "text/csv", "text/comma-separated-values", "text/plain", "text/html",
            "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream",
        ))
    }

    if (s.askPassword) PasswordDialog(wrong = s.wrongPassword, onDismiss = vm::cancelPassword) { pw, label -> s.uri?.let { vm.open(it, pw, label) } }

    ForkScaffold(title = "Import statement", onBack = onBack, snackbar = snackbar) {
        val preview = s.preview
        val result = s.result
        when {
            s.busy -> Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() }
            preview != null -> PreviewContent(preview, s.include, vm::toggle, vm::retarget, onImport = vm::commit, onCancel = { pick() })
            else -> {
                if (result != null) ResultCard(result, open)
                SectionCard("Bank, credit card, Paytm or GPay") {
                    Text(
                        "Pick the statement PDF (password-protected is fine), CSV or Excel file. Transactions already captured " +
                            "from SMS are recognised and not added twice. After import, transfers, card bill payments, refunds, " +
                            "SIPs and IPOs are matched the same way as SMS.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = pick, modifier = Modifier.padding(top = 12.dp)) { Text("Choose file") }
                }
                if (history.isNotEmpty()) SectionCard("Imported statements") {
                    history.take(12).forEach { h ->
                        val period = listOfNotNull(h.periodFrom?.format(dayFmt), h.periodTo?.format(dateFmt)).joinToString(" – ")
                        LabelValue("${sourceLabel(h.source)} ${h.accountKey.replace('|', ' ')}".trim(), "$period · ${h.importedCount} new")
                    }
                }
            }
        }
    }
}

private fun sourceLabel(source: String) = when (source) {
    "card-pdf" -> "Card"; "bank-pdf" -> "Bank"; "paytm" -> "Paytm"; "gpay" -> "GPay"; else -> "Statement"
}

@Composable
private fun PasswordDialog(wrong: Boolean, onDismiss: () -> Unit, onSubmit: (String, String?) -> Unit) {
    var pw by remember { mutableStateOf("") }
    var save by remember { mutableStateOf(true) }
    var label by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Statement password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (wrong) "That password didn't open the file. Try again." else "This PDF is password-protected. Banks usually use your date of birth and/or name; check the email the statement came with.")
                OutlinedTextField(pw, { pw = it }, label = { Text("Password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { save = !save }) {
                    Checkbox(save, { save = it }); Text("Remember on this phone (encrypted)")
                }
                if (save) OutlinedTextField(label, { label = it }, label = { Text("Name, e.g. Axis card") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(enabled = pw.isNotEmpty(), onClick = { onSubmit(pw, if (save) label.ifBlank { "Statement ${System.currentTimeMillis() % 10000}" } else null) }) { Text("Open") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PreviewContent(
    p: ForkStatementImport.Preview,
    include: Set<Int>,
    toggle: (Int) -> Unit,
    retarget: (String, ForkStatementImport.AccountChoice?) -> Unit,
    onImport: () -> Unit,
    onCancel: () -> Unit,
) {
    val st = p.statement
    SectionCard(when (st.kind) { StatementKind.CARD -> "Credit card statement"; StatementKind.BANK -> "Bank statement"; StatementKind.UPI_APP -> if (st.source == "gpay") "GPay statement" else "Paytm statement" }) {
        val period = listOfNotNull(st.periodFrom?.format(dateFmt), st.periodTo?.format(dateFmt)).joinToString(" – ")
        if (period.isNotBlank()) LabelValue("Period", period)
        st.totalDue?.let { LabelValue("Total due", money(it), emphasize = true) }
        st.minDue?.let { LabelValue("Minimum due", money(it)) }
        st.dueDate?.let { LabelValue("Due date", it.format(dateFmt)) }
        st.closingBalance?.let { LabelValue("Closing balance", money(it), emphasize = true) }
        LabelValue("New", "${p.summary.new}")
        LabelValue("Already in the app", "${p.summary.duplicates}")
        if (p.summary.ambiguous > 0) LabelValue("Unsure (not imported unless ticked)", "${p.summary.ambiguous}")
        st.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
    SectionCard("Accounts") {
        p.targets.forEach { (key, target) -> AccountRow(key, target, p.choices, retarget) }
    }
    SectionCard("Transactions") {
        p.plan.sortedBy { it.line.dateTime }.forEach { pl -> LineRow(pl, pl.index in include, enabled = pl.target != null && pl.match !is Match.Duplicate) { toggle(pl.index) } }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onCancel) { Text("Other file") }
        Button(onClick = onImport, enabled = include.isNotEmpty() || p.summary.duplicates > 0) { Text("Import ${include.size}") }
    }
}

@Composable
private fun AccountRow(key: String, target: StatementImporter.Target?, choices: List<ForkStatementImport.AccountChoice>, retarget: (String, ForkStatementImport.AccountChoice?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val from = key.replace('|', ' ').trim().ifBlank { "Rows without an account" }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(from, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        AssistChip(
            onClick = { expanded = true },
            label = { Text(target?.let { t -> choices.firstOrNull { it.bankName == t.bankName && it.last4 == t.last4 }?.label ?: "New: ${t.bankName} ••${t.last4}" } ?: "Choose account") },
        )
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { c -> DropdownMenuItem(text = { Text(c.label) }, onClick = { expanded = false; retarget(key, c) }) }
            DropdownMenuItem(text = { Text("Don't import these rows") }, onClick = { expanded = false; retarget(key, null) })
        }
    }
}

@Composable
private fun LineRow(pl: StatementImporter.PlannedLine, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val l = pl.line
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onToggle).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked || pl.match is Match.Duplicate, onCheckedChange = { if (enabled) onToggle() }, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(l.merchant ?: l.description, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            val status = when (pl.match) {
                is Match.Duplicate -> "already in the app"
                is Match.Ambiguous -> "unsure: similar rows exist"
                Match.New -> l.kindHint?.lowercase()?.replace('_', ' ')?.replace(":", " · ") ?: ""
            }
            Text("${l.dateTime.format(dayFmt)} · ${(l.bankName ?: "").ifBlank { "" }} $status".replace("  ", " "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        Text((if (l.direction == Direction.CREDIT) "+" else "−") + money(l.amount), style = MaterialTheme.typography.bodyMedium,
            color = if (l.direction == Direction.CREDIT) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun ResultCard(r: ForkStatementImport.CommitResult, open: (Any) -> Unit) {
    SectionCard("Imported") {
        LabelValue("Added", "${r.imported}", emphasize = true)
        LabelValue("Already in the app", "${r.duplicates}")
        if (r.enriched > 0) LabelValue("Merchant names filled in", "${r.enriched}")
        if (r.failed > 0) LabelValue("Could not be saved", "${r.failed}")
        Text("Transfers, card payments, refunds, SIPs and IPOs were matched. Anything unclear is in Needs attention.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        r.reconcile?.let { (key, stmt, app) ->
            val isCard = app != null
            LabelValue(if (isCard) "Statement total due" else "Statement closing balance", money(stmt), emphasize = true)
            if (isCard) LabelValue("App says owed (same date)", money(app))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { open(ForkReview) }) { Text("Needs attention") }
                Button(onClick = { open(ForkReconcile(key, stmt.toPlainString())) }) { Text("Reconcile") }
            }
        }
    }
}
