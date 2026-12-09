package com.ritesh.cashiro.fork

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ritesh.cashiro.R
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ReviewItemEntity
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.time.Duration
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.concurrent.TimeUnit

/**
 * Once a day: overdue reversals/refunds (5 days), IPOs still blocked after 7 days, SIPs not debited by their
 * day + 3. New items go to "Needs attention" and one summary notification is posted.
 * A periodic job (not exact alarms) so Android 16's job quotas and standby buckets just delay it a little.
 */
@HiltWorker
class ForkDailyWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val trackers: ForkTrackers,
    private val cards: ForkCards,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val reviews = forkDb.reviewDao()
        val now = LocalDateTime.now()
        var created = 0

        for (m in forkDb.ledgerDao().allMeta()) {
            val since = m.statusSince ?: continue
            if (m.status !in setOf("REVERSAL_PENDING", "REFUND_PENDING") || Duration.between(since, now) < Duration.ofDays(5)) continue
            val type = if (m.status == "REVERSAL_PENDING") "REVERSAL_OVERDUE" else "REFUND_OVERDUE"
            val txn = transactionDao.getTransactionById(m.txnId) ?: continue
            created += insert(reviews, ReviewItemEntity(type = type, txnId = txn.id, txnHash = txn.transactionHash,
                message = "Marked ${if (type == "REVERSAL_OVERDUE") "reversed" else "refunded"} ${Duration.between(since, now).toDays()} days ago — no credit yet.",
                dedupeKey = "$type:${txn.id}"))
        }

        trackers.releaseStale(now)
        val ipos = trackers.ipos()
        for (ipo in trackers.overdue(ipos, now)) {
            created += insert(reviews, ReviewItemEntity(type = "IPO_STATUS", txnId = null, txnHash = ipo.blockHash,
                message = "${ipo.displayName}: ${money(ipo)} still blocked after 7 days. Mark unblocked or allotted.",
                dedupeKey = "IPO_OVERDUE:${ipo.id}"))
        }

        for (c in cards.cycles()) {
            if (!com.ritesh.cashiro.fork.core.ledger.CardCycle.shouldRemind(c.view)) continue
            val v = c.view
            val whenText = when (v.daysToDue) { 0L -> "today"; 1L -> "tomorrow"; else -> "in ${v.daysToDue} days" }
            created += insert(reviews, ReviewItemEntity(type = "CARD_DUE", txnId = null, txnHash = null,
                message = "${c.label}: ${com.ritesh.cashiro.fork.ui.money(v.remainingDue)} due $whenText" +
                    (v.minDue?.let { " (minimum ${com.ritesh.cashiro.fork.ui.money(it)})" } ?: "") + ".",
                dedupeKey = "CARD_DUE:${v.accountKey}:${v.dueDate}:${v.daysToDue}"))
        }

        val month = YearMonth.now()
        for (plan in trackers.sipPlans()) {
            val status = trackers.sipStatus(plan, month)
            if (status.missed) created += insert(reviews, ReviewItemEntity(type = "SIP_MISSED", txnId = plan.debits.lastOrNull()?.id, txnHash = null,
                message = "${plan.name}: no debit around day ${plan.debitDay} this month (missed or bounced?).",
                dedupeKey = "SIP_MISSED:${plan.groupKey}:$month"))
        }

        if (created > 0) notify(created)
        return Result.success()
    }

    private fun money(ipo: com.ritesh.cashiro.fork.core.trackers.Ipo) = com.ritesh.cashiro.fork.ui.money(ipo.amountBlocked)

    private suspend fun insert(dao: com.ritesh.cashiro.fork.data.ForkReviewDao, item: ReviewItemEntity) = if (dao.insert(item) != -1L) 1 else 0

    private fun notify(count: Int) {
        val ctx = applicationContext
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Money-flow reminders", NotificationManager.IMPORTANCE_DEFAULT))
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val pi = launch?.let { PendingIntent.getActivity(ctx, 7001, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("$count item(s) need attention")
            .setContentText("Pending refunds, IPO blocks or missed SIPs — open Money flow › Needs attention")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        NotificationManagerCompat.from(ctx).notify(7001, n)
    }

    companion object {
        private const val CHANNEL = "fork_reminders"
        private const val NAME = "fork_daily"

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ForkDailyWorker>(1, TimeUnit.DAYS).build(),
            )
        }
    }
}
