package com.ritesh.cashiro.fork

import android.util.Log
import androidx.room.withTransaction
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import com.ritesh.cashiro.fork.data.AccountProfileEntity
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ForkSettingEntity
import com.ritesh.cashiro.fork.data.IpoApplicationEntity
import com.ritesh.cashiro.fork.data.MerchantAliasEntity
import com.ritesh.cashiro.fork.data.NeverMatchEntity
import com.ritesh.cashiro.fork.data.ReconciliationLogEntity
import com.ritesh.cashiro.fork.data.ReviewItemEntity
import com.ritesh.cashiro.fork.data.SipPlanEntity
import com.ritesh.cashiro.fork.data.StatementRecordEntity
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fork data inside upstream's backup zip (entry `fork/fork_ledger.json`). Rows reference transactions by hash,
 * so after upstream restores transactions (possibly with new ids) the fork re-binds them.
 */
@Singleton
class ForkBackup @Inject constructor(
    private val forkDb: ForkDatabase,
    private val ingest: ForkIngest,
) {
    data class Snapshot(
        val version: Int = 1,
        val meta: List<TxnMetaEntity> = emptyList(),
        val links: List<TxnLinkEntity> = emptyList(),
        val neverMatch: List<NeverMatchEntity> = emptyList(),
        val profiles: List<AccountProfileEntity> = emptyList(),
        val reconciliations: List<ReconciliationLogEntity> = emptyList(),
        val ipos: List<IpoApplicationEntity> = emptyList(),
        val sips: List<SipPlanEntity> = emptyList(),
        val aliases: List<MerchantAliasEntity> = emptyList(),
        val reviews: List<ReviewItemEntity> = emptyList(),
        val settings: List<ForkSettingEntity> = emptyList(),
        val statements: List<StatementRecordEntity>? = emptyList(),
        val smsRules: List<com.ritesh.cashiro.fork.data.SmsRuleEntity>? = emptyList(),
    )

    @Volatile private var pending: Snapshot? = null

    private val gson = GsonBuilder()
        .registerTypeAdapter(LocalDateTime::class.java, stringAdapter(LocalDateTime::toString, LocalDateTime::parse))
        .registerTypeAdapter(LocalDate::class.java, stringAdapter(LocalDate::toString, LocalDate::parse))
        .create()

    suspend fun write(zip: ZipOutputStream) {
        val l = forkDb.ledgerDao(); val a = forkDb.accountDao(); val t = forkDb.trackerDao(); val r = forkDb.reviewDao()
        val snap = Snapshot(
            meta = l.allMeta(), links = l.allLinks(), neverMatch = l.allNeverMatch(), profiles = a.allProfiles(),
            reconciliations = a.allReconciliations(), ipos = t.allIpos(), sips = t.allSips(), aliases = t.allAliases(),
            reviews = r.all(), settings = r.allSettings(), statements = forkDb.statementDao().all(),
            smsRules = forkDb.smsDao().rules(),
        )
        zip.putNextEntry(ZipEntry(ENTRY))
        zip.write(gson.toJson(snap).toByteArray())
        zip.closeEntry()
    }

    fun read(name: String, bytes: ByteArray) {
        if (name != ENTRY) return
        pending = runCatching { gson.fromJson(String(bytes, Charsets.UTF_8), Snapshot::class.java) }
            .onFailure { Log.e(TAG, "Unreadable fork backup entry", it) }.getOrNull()
    }

    /** Applies the snapshot read by [read] after upstream finished importing. [replace] = REPLACE_ALL strategy. */
    suspend fun restore(replace: Boolean) {
        val snap = pending ?: return
        pending = null
        forkDb.withTransaction {
            if (replace) forkDb.clearAllTables()
            val l = forkDb.ledgerDao(); val a = forkDb.accountDao(); val t = forkDb.trackerDao(); val r = forkDb.reviewDao()
            val manualHashes = l.allMeta().filter { it.source == "MANUAL" }.map { it.txnHash }.toSet()
            // Ids are re-bound by hash afterwards; MANUAL rows already on this device win over AUTO rows from the backup.
            snap.meta.filter { replace || it.source == "MANUAL" || it.txnHash !in manualHashes }.forEach { m ->
                l.metaByHash(m.txnHash)?.let { existing -> l.deleteMeta(existing.txnId) }
                l.upsertMeta(m)
            }
            snap.links.forEach { l.insertLink(it.copy(id = 0)) }
            snap.neverMatch.forEach { l.insertNeverMatch(it) }
            snap.profiles.forEach { a.upsertProfile(it) }
            val logged = a.allReconciliations().map { it.accountKey to it.asOf }.toSet()
            snap.reconciliations.filter { (it.accountKey to it.asOf) !in logged }.forEach { a.insertReconciliation(it.copy(id = 0)) }
            val ipoKeys = t.allIpos().map { it.blockTxnHash }.toSet()
            snap.ipos.filter { replace || it.blockTxnHash == null || it.blockTxnHash !in ipoKeys }.forEach { t.upsertIpo(if (replace) it else it.copy(id = 0)) }
            val sipKeys = t.allSips().map { it.groupKey }.toSet()
            snap.sips.filter { replace || it.groupKey !in sipKeys }.forEach { t.upsertSip(if (replace) it else it.copy(id = 0)) }
            snap.aliases.forEach { t.upsertAlias(it) }
            snap.reviews.filter { !it.resolved }.forEach { r.insert(it.copy(id = 0)) }
            snap.settings.forEach { r.putSetting(it) }
            val seen = forkDb.statementDao().all().map { it.source to it.importedAt }.toSet()
            forkDb.statementDao().insertAll(snap.statements.orEmpty().filter { replace || (it.source to it.importedAt) !in seen }.map { it.copy(id = 0) })
            val rules = forkDb.smsDao().rules().map { it.senderKey to it.pattern }.toSet()
            snap.smsRules.orEmpty().filter { replace || (it.senderKey to it.pattern) !in rules }.forEach { forkDb.smsDao().insertRule(it.copy(id = 0)) }
        }
        ingest.onScanCompleted() // re-bind ids by hash, drop orphans, re-run matching
    }

    companion object {
        private const val TAG = "ForkBackup"
        const val ENTRY = "fork/fork_ledger.json"

        private fun <T> stringAdapter(write: (T) -> String, read: (String) -> T) = object : TypeAdapter<T>() {
            override fun write(out: JsonWriter, value: T?) { if (value == null) out.nullValue() else out.value(write(value)) }
            override fun read(input: JsonReader): T? =
                if (input.peek() == com.google.gson.stream.JsonToken.NULL) { input.nextNull(); null } else read(input.nextString())
        }
    }
}
