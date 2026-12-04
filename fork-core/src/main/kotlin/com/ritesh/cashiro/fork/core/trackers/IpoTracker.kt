package com.ritesh.cashiro.fork.core.trackers

import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime

enum class IpoStatus { BLOCKED, UNBLOCKED, ALLOTTED, PARTIALLY_ALLOTTED }

/** One IPO application, independent of storage. */
data class Ipo(
    val id: Long,
    val name: String?,
    val accountKey: String,
    val amountBlocked: BigDecimal,
    val blockDate: LocalDateTime,
    val status: IpoStatus,
    val allotted: BigDecimal? = null,
    val mandateRef: String? = null,
    val blockHash: String? = null,
    val unblockHash: String? = null,
    val allotHash: String? = null,
    /** AUTO (from SMS) or MANUAL (user action). */
    val source: String = "AUTO",
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: "Unnamed IPO"
    /** Money that has gone back to the account (blocked − allotted) once the application is settled. */
    val released: BigDecimal get() = when (status) {
        IpoStatus.BLOCKED -> BigDecimal.ZERO
        IpoStatus.UNBLOCKED -> amountBlocked
        IpoStatus.ALLOTTED, IpoStatus.PARTIALLY_ALLOTTED -> amountBlocked - (allotted ?: BigDecimal.ZERO)
    }
}

/**
 * IPO state machine (spec table):
 *  —        + block SMS / "Add IPO"           → BLOCKED   (BLOCK txn; available balance − amount)
 *  BLOCKED  + unblock SMS / "Mark unblocked"  → UNBLOCKED (UNBLOCK txn; balance restored)
 *  BLOCKED  + allotment debit / "Mark allotted" → ALLOTTED, or PARTIALLY_ALLOTTED when allotted < blocked
 *
 * Balance rule: the BLOCK row lowered the (available) balance by the blocked amount. Settling always releases the
 * full blocked amount (an UNBLOCK row, synthesised when the bank sends no release SMS) and books the allotted part
 * as an INVESTMENT (the bank's debit SMS, or a synthesised row). Net effect on the balance: − allotted.
 */
class IpoTracker(
    private val reminderAfter: Duration = Duration.ofDays(7),
    private val allotmentWindow: Duration = Duration.ofDays(45),
) {
    sealed class Decision {
        data class Create(val ipo: Ipo) : Decision()
        data class Update(val ipo: Ipo, val needsSyntheticUnblock: Boolean) : Decision()
        data class Ambiguous(val txnId: Long, val candidates: List<Ipo>) : Decision()
        data object None : Decision()
    }

    fun onBlock(txn: LedgerTxn, name: String?, existing: List<Ipo>): Decision {
        if (existing.any { it.blockHash == txn.hash }) return Decision.None
        return Decision.Create(
            Ipo(0, name, txn.accountKey, txn.amount, txn.dateTime, IpoStatus.BLOCKED, mandateRef = txn.reference, blockHash = txn.hash)
        )
    }

    fun onUnblock(txn: LedgerTxn, existing: List<Ipo>): Decision {
        if (existing.any { it.unblockHash == txn.hash }) return Decision.None
        val active = existing.filter { it.status == IpoStatus.BLOCKED && it.accountKey == txn.accountKey && !it.blockDate.isAfter(txn.dateTime) }
        val byRef = active.filter { !it.mandateRef.isNullOrBlank() && it.mandateRef == txn.reference }
        val byAmount = active.filter { it.amountBlocked.compareTo(txn.amount) == 0 }
        val pick = byRef.singleOrNull() ?: byAmount.singleOrNull()
        return when {
            pick != null -> Decision.Update(pick.copy(status = IpoStatus.UNBLOCKED, unblockHash = txn.hash), needsSyntheticUnblock = false)
            byAmount.size > 1 -> Decision.Ambiguous(txn.id, byAmount)
            else -> Decision.None
        }
    }

    /** A debit that pays for an allotment (bank SMS mentioning the IPO / allotment). */
    fun onAllotmentDebit(txn: LedgerTxn, existing: List<Ipo>): Decision {
        if (existing.any { it.allotHash == txn.hash }) return Decision.None
        val active = existing.filter {
            it.status == IpoStatus.BLOCKED && it.accountKey == txn.accountKey &&
                !it.blockDate.isAfter(txn.dateTime) && Duration.between(it.blockDate, txn.dateTime) <= allotmentWindow &&
                txn.amount <= it.amountBlocked
        }
        val byRef = active.filter { !it.mandateRef.isNullOrBlank() && it.mandateRef == txn.reference }
        val pick = byRef.singleOrNull() ?: active.singleOrNull()
        return when {
            pick != null -> Decision.Update(allot(pick, txn.amount).copy(allotHash = txn.hash), needsSyntheticUnblock = pick.unblockHash == null)
            active.size > 1 -> Decision.Ambiguous(txn.id, active)
            else -> Decision.None
        }
    }

    fun allot(ipo: Ipo, amount: BigDecimal): Ipo = ipo.copy(
        status = if (amount < ipo.amountBlocked) IpoStatus.PARTIALLY_ALLOTTED else IpoStatus.ALLOTTED,
        allotted = amount,
    )

    /** Applications still blocked after [reminderAfter]: the user should update their status. */
    fun overdue(existing: List<Ipo>, now: LocalDateTime): List<Ipo> =
        existing.filter { it.status == IpoStatus.BLOCKED && Duration.between(it.blockDate, now) >= reminderAfter }

    companion object {
        private val ALLOTMENT_RX = Regex("(?i)\\b(ipo|asba|allot(?:ment|ted)?|public issue)\\b")
        fun looksLikeAllotment(smsBody: String?): Boolean = smsBody != null && ALLOTMENT_RX.containsMatchIn(smsBody)
    }
}
