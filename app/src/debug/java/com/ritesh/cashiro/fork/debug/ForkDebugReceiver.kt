package com.ritesh.cashiro.fork.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.fork.ForkHooks
import com.ritesh.cashiro.fork.ForkLedger
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.toLedger
import com.ritesh.cashiro.worker.OptimizedSmsReaderWorker
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime

/**
 * Debug-only hooks for end-to-end tests (tools/e2e-sms.sh):
 *   adb shell am broadcast -n <pkg>/com.ritesh.cashiro.fork.debug.ForkDebugReceiver -a com.ritesh.cashiro.fork.DEBUG_SCAN [--ez force true]
 *   adb shell am broadcast -n <pkg>/com.ritesh.cashiro.fork.debug.ForkDebugReceiver -a com.ritesh.cashiro.fork.DEBUG_DUMP
 * DUMP writes files/fork-dump.json (rows, effective types, fork meta/links, totals).
 */
class ForkDebugReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun transactionDao(): TransactionDao
        fun forkDb(): ForkDatabase
        fun ledger(): ForkLedger
        fun actions(): com.ritesh.cashiro.fork.ForkActions
        fun accounts(): com.ritesh.cashiro.fork.ForkAccounts
        fun smsProcessor(): com.ritesh.cashiro.data.manager.SmsTransactionProcessor
        fun statementImport(): com.ritesh.cashiro.fork.ForkStatementImport
        fun learning(): com.ritesh.cashiro.fork.ForkSmsLearning
    }

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    ACTION_SCAN -> scan(context, intent.getBooleanExtra("force", false))
                    ACTION_DUMP -> dump(context)
                    ACTION_OPEN -> open(intent.getStringExtra("route").orEmpty())
                    // Same parse + save path as the real-time SMS receiver (for devices where test SMS cannot be
                    // injected into the inbox, e.g. Android 17 hides provider-inserted messages from other apps).
                    ACTION_INGEST -> EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java).smsProcessor()
                        .processAndSaveTransaction(intent.getStringExtra("sender")!!, intent.getStringExtra("body")!!, intent.getLongExtra("ts", System.currentTimeMillis()))
                        .also { Log.d(TAG, "ingest: ${it.success} ${it.reason ?: ""}") }
                    ACTION_SCAN_DONE -> ForkHooks.onScanCompleted()
                    ACTION_IMPORT -> importStatement(context, intent.getStringExtra("path")!!, intent.getStringExtra("password"))
                    ACTION_KIND -> EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java).actions()
                        .setKind(intent.getLongExtra("id", -1), com.ritesh.cashiro.fork.core.TxnKind.valueOf(intent.getStringExtra("kind")!!))
                }
            } catch (e: Exception) {
                Log.e(TAG, "debug action failed", e)
                File(context.filesDir, "fork-dump.json").writeText(JSONObject().put("error", e.toString()).toString())
            } finally {
                pending.finish()
            }
        }
    }

    /** Imports a statement file (path readable by the app) with default choices; result in files/fork-import.json. */
    private suspend fun importStatement(context: Context, path: String, password: String?) {
        val svc = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java).statementImport()
        val out = JSONObject()
        when (val r = svc.read(File(path).readBytes(), File(path).name, password)) {
            is com.ritesh.cashiro.fork.ForkStatementImport.ReadResult.Ok -> {
                val p = svc.preview(r.statement, File(path).name)
                val include = p.plan.filter { it.match is com.ritesh.cashiro.fork.core.statement.StatementImporter.Match.New && it.target != null }.map { it.index }.toSet()
                out.put("source", r.statement.source).put("lines", r.statement.lines.size)
                    .put("new", p.summary.new).put("duplicates", p.summary.duplicates).put("ambiguous", p.summary.ambiguous)
                    .put("targets", JSONObject(p.targets.mapValues { (_, t) -> t?.let { "${it.bankName}|${it.last4}" } ?: JSONObject.NULL }))
                val c = svc.commit(p, include)
                out.put("imported", c.imported).put("enriched", c.enriched).put("failed", c.failed).put("skipped", c.skipped)
                c.reconcile?.let { (k, a, b) -> out.put("reconcile", JSONObject().put("account", k).put("statement", a.toPlainString()).put("app", b?.toPlainString() ?: JSONObject.NULL)) }
            }
            else -> out.put("error", r.toString())
        }
        File(context.filesDir, "fork-import.json").writeText(out.toString(2))
        Log.d(TAG, "import: $out")
    }

    private fun scan(context: Context, force: Boolean) {
        val request = OneTimeWorkRequestBuilder<OptimizedSmsReaderWorker>()
            .setInputData(workDataOf(OptimizedSmsReaderWorker.INPUT_FORCE_RESYNC to force))
            .addTag(OptimizedSmsReaderWorker.WORK_NAME)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(OptimizedSmsReaderWorker.WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        Log.d(TAG, "scan enqueued force=$force")
    }

    private fun open(route: String) {
        val target: Any = when {
            route == "review" -> com.ritesh.cashiro.fork.ui.ForkReview
            route.startsWith("txn:") -> com.ritesh.cashiro.fork.ui.ForkTransaction(route.removePrefix("txn:").toLong())
            route == "accounts" -> com.ritesh.cashiro.fork.ui.ForkAccounts
            route == "ipos" -> com.ritesh.cashiro.fork.ui.ForkIpos
            route == "cards" -> com.ritesh.cashiro.fork.ui.ForkCardCycles
            route == "unread" -> com.ritesh.cashiro.fork.ui.ForkUnreadSms
            route == "sips" -> com.ritesh.cashiro.fork.ui.ForkSips
            route == "settings" -> com.ritesh.cashiro.fork.ui.ForkSettings
            route == "import" -> com.ritesh.cashiro.fork.ui.ForkImport
            else -> com.ritesh.cashiro.fork.ui.ForkHub
        }
        com.ritesh.cashiro.fork.ui.ForkNavigator.open(target)
    }

    private suspend fun dump(context: Context) {
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
        val rows = deps.transactionDao().getAllTransactions().first().filter { !it.isDeleted }
        val effective = ForkHooks.effective(rows).associateBy { it.id }
        val snap = deps.ledger().snapshot.value
        val totals = snap.policy.totals(rows.map { it.toLedger() }, snap.state)
        val cards = deps.accounts().cardAccounts().map { it.key }.toSet()
        val owed = snap.policy.cardOwed(rows.map { it.toLedger() }, snap.state, cards)
        val out = JSONObject()
            .put("dumpedAt", LocalDateTime.now().toString())
            .put("totals", JSONObject()
                .put("spend", totals.spend.toPlainString())
                .put("income", totals.income.toPlainString())
                .put("investment", totals.investment.toPlainString()))
            .put("cardsOwed", JSONObject(owed.mapValues { it.value.toPlainString() }))
            .put("rows", JSONArray(rows.map { r ->
                val e = effective.getValue(r.id)
                JSONObject().put("id", r.id).put("hash", r.transactionHash).put("type", r.transactionType.name)
                    .put("amount", r.amount.toPlainString()).put("bank", r.bankName).put("account", r.accountNumber)
                    .put("merchant", r.merchantName).put("category", r.category)
                    .put("effType", e.transactionType.name).put("effAmount", e.amount.toPlainString())
                    .put("manual", r.smsBody == null)
            }))
            .put("meta", JSONArray(deps.forkDb().ledgerDao().allMeta().map { m ->
                JSONObject().put("txnId", m.txnId).put("kind", m.kind).put("tag", m.tag).put("source", m.source).put("status", m.status)
            }))
            .put("links", JSONArray(deps.forkDb().ledgerDao().allLinks().map { l ->
                JSONObject().put("from", l.fromId).put("to", l.toId).put("type", l.type).put("amount", l.amount.toPlainString()).put("source", l.source)
            }))
            .put("accounts", JSONArray(deps.accounts().all().map { a ->
                JSONObject().put("bank", a.bankName).put("last4", a.last4).put("role", a.role).put("balance", a.latestBalance?.toPlainString())
            }))
            .put("ipos", JSONArray(deps.forkDb().trackerDao().allIpos().map { i ->
                JSONObject().put("name", i.name).put("status", i.status).put("blocked", i.amountBlocked.toPlainString())
                    .put("source", i.source).put("blockDate", i.blockDate.toString()).put("account", i.accountKey)
                    .put("allotted", i.allottedAmount?.toPlainString()).put("unblockHash", i.unblockTxnHash)
            }))
            .put("reviews", JSONArray(deps.forkDb().reviewDao().all().filter { !it.resolved }.map { r ->
                JSONObject().put("type", r.type).put("txnId", r.txnId).put("candidates", r.candidates)
            }))
        File(context.filesDir, "fork-dump.json").writeText(out.toString(2))
        Log.d(TAG, "dump written: ${rows.size} rows")
    }

    companion object {
        private const val TAG = "ForkDebug"
        const val ACTION_SCAN = "com.ritesh.cashiro.fork.DEBUG_SCAN"
        const val ACTION_DUMP = "com.ritesh.cashiro.fork.DEBUG_DUMP"
        const val ACTION_OPEN = "com.ritesh.cashiro.fork.DEBUG_OPEN"
        const val ACTION_KIND = "com.ritesh.cashiro.fork.DEBUG_KIND"
        const val ACTION_INGEST = "com.ritesh.cashiro.fork.DEBUG_INGEST"
        const val ACTION_SCAN_DONE = "com.ritesh.cashiro.fork.DEBUG_SCAN_DONE"
        const val ACTION_IMPORT = "com.ritesh.cashiro.fork.DEBUG_IMPORT"
    }
}
