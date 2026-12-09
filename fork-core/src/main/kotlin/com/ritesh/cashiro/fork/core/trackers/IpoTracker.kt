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
    /** Allotment and refunds finish within about a week of the issue closing; after this a block is assumed released. */
    private val assumeReleasedAfter: Duration = Duration.ofDays(10),
    /** A second mandate for the same IPO on the same account within this window replaces the first. */
    private val replaceWindow: Duration = Duration.ofDays(15),
) {
    sealed class Decision {
        data class Create(val ipo: Ipo) : Decision()
        /**
         * [adoptAccount]: the source row named no account (registrar SMS, "Your A/c has been debited towards …"),
         * so it should be booked on the IPO's account.
         */
        data class Update(val ipo: Ipo, val needsSyntheticUnblock: Boolean, val adoptAccount: String? = null) : Decision()
        /** A re-created mandate: [released] is settled (its block released) and [created] is the live application. */
        data class Replace(val released: Ipo, val created: Ipo) : Decision()
        data class Ambiguous(val txnId: Long, val candidates: List<Ipo>) : Decision()
        data object None : Decision()
    }

    fun onBlock(txn: LedgerTxn, name: String?, existing: List<Ipo>): Decision {
        if (existing.any { it.blockHash == txn.hash }) return Decision.None
        val created = Ipo(0, name, txn.accountKey, txn.amount, txn.dateTime, IpoStatus.BLOCKED, mandateRef = txn.reference, blockHash = txn.hash)
        val replaced = existing.filter {
            it.status == IpoStatus.BLOCKED && it.accountKey == txn.accountKey && !it.blockDate.isAfter(txn.dateTime) &&
                Duration.between(it.blockDate, txn.dateTime) <= replaceWindow && IpoNames.matches(it.name, name)
        }.maxByOrNull { it.blockDate }
        return if (replaced != null) Decision.Replace(replaced.copy(status = IpoStatus.UNBLOCKED, source = "REPLACED"), created)
        else Decision.Create(created)
    }

    fun onUnblock(txn: LedgerTxn, existing: List<Ipo>, name: String? = txn.merchant): Decision {
        if (existing.any { it.unblockHash == txn.hash }) return Decision.None
        val noAccount = !txn.hasAccount
        val active = existing.filter {
            it.status == IpoStatus.BLOCKED && (noAccount || it.accountKey == txn.accountKey) && !it.blockDate.isAfter(txn.dateTime)
        }
        val byRef = active.filter { !it.mandateRef.isNullOrBlank() && it.mandateRef == txn.reference }
        val byAmount = active.filter { it.amountBlocked.compareTo(txn.amount) == 0 }
        val byAmountAndName = byAmount.filter { IpoNames.matches(it.name, name) }
        val pick = byRef.singleOrNull() ?: byAmount.singleOrNull() ?: byAmountAndName.singleOrNull()
        return when {
            pick != null -> Decision.Update(
                pick.copy(status = IpoStatus.UNBLOCKED, unblockHash = txn.hash), needsSyntheticUnblock = false,
                adoptAccount = if (noAccount) pick.accountKey else null,
            )
            byAmount.size > 1 && !noAccount -> Decision.Ambiguous(txn.id, byAmount)
            else -> Decision.None
        }
    }

    /**
     * A debit that names an open application ("Your A/c has been debited towards <company> for INR …"): the
     * allotment. The name must match; the amount must fit inside the block.
     */
    fun onNamedDebit(txn: LedgerTxn, existing: List<Ipo>, name: String? = txn.merchant): Decision {
        if (existing.any { it.allotHash == txn.hash }) return Decision.None
        val noAccount = !txn.hasAccount
        val active = existing.filter {
            it.status == IpoStatus.BLOCKED && (noAccount || it.accountKey == txn.accountKey) &&
                !it.blockDate.isAfter(txn.dateTime) && Duration.between(it.blockDate, txn.dateTime) <= allotmentWindow &&
                txn.amount <= it.amountBlocked && IpoNames.matches(it.name, name)
        }
        val pick = active.maxByOrNull { it.blockDate } ?: return Decision.None
        return Decision.Update(
            allot(pick, txn.amount).copy(allotHash = txn.hash), needsSyntheticUnblock = pick.unblockHash == null,
            adoptAccount = if (noAccount) pick.accountKey else null,
        )
    }

    /** Blocks with no allotment debit or release message after [assumeReleasedAfter]: treated as not allotted. */
    fun assumeReleased(existing: List<Ipo>, now: LocalDateTime): List<Ipo> =
        existing.filter { it.status == IpoStatus.BLOCKED && it.source != "MANUAL" && Duration.between(it.blockDate, now) >= assumeReleasedAfter }
            .map { it.copy(status = IpoStatus.UNBLOCKED, source = "ASSUMED") }

    /** When an assumed release is booked: [assumeReleasedAfter] after the block, never in the future. */
    fun assumedReleaseDate(ipo: Ipo, now: LocalDateTime): LocalDateTime = minOf(ipo.blockDate.plus(assumeReleasedAfter), now)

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

/** Matches the ways one IPO is named across SMS: full name, truncated name, registrar code (initials or squashed words). */
object IpoNames {
    private val NOISE = setOf("LIMITED", "LIMITE", "LIMIT", "LTD", "L", "LI", "PVT", "PRIVATE", "INDIA", "THE", "AND", "CO", "COMPANY", "IPO")

    fun tokens(name: String?): List<String> =
        name.orEmpty().uppercase().replace(Regex("[^A-Z0-9 ]"), " ").split(Regex("\\s+")).filter { it.isNotBlank() && it !in NOISE }

    fun matches(a: String?, b: String?): Boolean {
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return false
        val ja = ta.joinToString("")
        val jb = tb.joinToString("")
        if (ja == jb) return true
        val (short, long) = if (ja.length <= jb.length) ja to jb else jb to ja
        if (short.length >= 5 && long.startsWith(short)) return true
        val (wordy, code) = if (ta.size >= tb.size) ta to jb else tb to ja
        val initials = wordy.joinToString("") { it.take(1) }
        return code.length >= 3 && (code == initials || code == initials + "L")
    }
}
