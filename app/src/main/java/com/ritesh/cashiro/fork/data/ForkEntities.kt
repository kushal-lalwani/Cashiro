package com.ritesh.cashiro.fork.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

/*
 * Fork tables live in their own database file (fork_ledger.db) so upstream schema migrations never collide
 * with fork migrations. Rows reference upstream transactions by id AND transaction_hash; the hash re-binds
 * ids after a resync or backup restore (see ForkReconciler).
 */

/** Fork kind/status for one upstream transaction (sparse: only rows the fork classified or touched). */
@Entity(tableName = "txn_meta", indices = [Index(value = ["txn_hash"], unique = true)])
data class TxnMetaEntity(
    @PrimaryKey @ColumnInfo(name = "txn_id") val txnId: Long,
    @ColumnInfo(name = "txn_hash") val txnHash: String,
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "tag") val tag: String? = null,
    /** AUTO or MANUAL. MANUAL is never overwritten by matching or re-parsing. */
    @ColumnInfo(name = "source") val source: String = "AUTO",
    @ColumnInfo(name = "status") val status: String = "NONE",
    @ColumnInfo(name = "pending_amount") val pendingAmount: BigDecimal? = null,
    @ColumnInfo(name = "status_since") val statusSince: LocalDateTime? = null,
    /** Other account of a one-sided transfer / card payment (account key "bank|last4"). */
    @ColumnInfo(name = "counter_account") val counterAccount: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: LocalDateTime = LocalDateTime.now(),
)

/** Relationship between two upstream transactions (transfer legs, refund/reversal → original, IPO legs). */
@Entity(
    tableName = "txn_link",
    indices = [Index(value = ["from_id", "to_id", "type"], unique = true), Index("to_id")],
)
data class TxnLinkEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "from_id") val fromId: Long,
    @ColumnInfo(name = "to_id") val toId: Long,
    @ColumnInfo(name = "from_hash") val fromHash: String,
    @ColumnInfo(name = "to_hash") val toHash: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "amount") val amount: BigDecimal,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "confidence") val confidence: Int = 100,
    @ColumnInfo(name = "reason") val reason: String = "",
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)

/** A pair the user unlinked: the matcher must never link it again. */
@Entity(tableName = "never_match", primaryKeys = ["hash_a", "hash_b", "type"])
data class NeverMatchEntity(
    @ColumnInfo(name = "hash_a") val hashA: String,
    @ColumnInfo(name = "hash_b") val hashB: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)

/** Own-account registry: role and matching hints per upstream account (bank name + last 4). */
@Entity(tableName = "account_profile")
data class AccountProfileEntity(
    @PrimaryKey @ColumnInfo(name = "account_key") val accountKey: String,
    /** BANK, CREDIT_CARD, WALLET, UPI_LITE, BROKER, DEPOSIT, EXTERNAL */
    @ColumnInfo(name = "role") val role: String,
    @ColumnInfo(name = "is_own") val isOwn: Boolean = true,
    @ColumnInfo(name = "display_name") val displayName: String? = null,
    /** Comma-separated own UPI IDs / names that identify self-transfers in SMS text. */
    @ColumnInfo(name = "own_identifiers") val ownIdentifiers: String = "",
    @ColumnInfo(name = "statement_day") val statementDay: Int? = null,
    @ColumnInfo(name = "reconciled_until") val reconciledUntil: LocalDateTime? = null,
)

@Entity(tableName = "reconciliation_log", indices = [Index("account_key")])
data class ReconciliationLogEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "as_of") val asOf: LocalDateTime,
    @ColumnInfo(name = "entered_balance") val enteredBalance: BigDecimal,
    @ColumnInfo(name = "computed_balance") val computedBalance: BigDecimal,
    @ColumnInfo(name = "difference") val difference: BigDecimal,
    @ColumnInfo(name = "adjustment_amount") val adjustmentAmount: BigDecimal? = null,
    @ColumnInfo(name = "adjustment_txn_id") val adjustmentTxnId: Long? = null,
    @ColumnInfo(name = "locked") val locked: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)

@Entity(tableName = "ipo_application", indices = [Index("status")])
data class IpoApplicationEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "name") val name: String?,
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "amount_blocked") val amountBlocked: BigDecimal,
    @ColumnInfo(name = "block_date") val blockDate: LocalDateTime,
    /** BLOCKED, UNBLOCKED, ALLOTTED, PARTIALLY_ALLOTTED */
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "allotted_amount") val allottedAmount: BigDecimal? = null,
    @ColumnInfo(name = "mandate_ref") val mandateRef: String? = null,
    @ColumnInfo(name = "block_txn_hash") val blockTxnHash: String? = null,
    @ColumnInfo(name = "unblock_txn_hash") val unblockTxnHash: String? = null,
    @ColumnInfo(name = "allot_txn_hash") val allotTxnHash: String? = null,
    @ColumnInfo(name = "source") val source: String = "AUTO",
    @ColumnInfo(name = "updated_at") val updatedAt: LocalDateTime = LocalDateTime.now(),
)

@Entity(tableName = "sip_plan")
data class SipPlanEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "name") val name: String,
    /** Grouping key: mandate reference or normalised fund name. */
    @ColumnInfo(name = "group_key") val groupKey: String,
    @ColumnInfo(name = "amount") val amount: BigDecimal,
    @ColumnInfo(name = "debit_day") val debitDay: Int,
    @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "active") val active: Boolean = true,
    @ColumnInfo(name = "start_date") val startDate: LocalDate,
    @ColumnInfo(name = "source") val source: String = "AUTO",
)

/** UPI ID (or raw merchant string) → display name and category, applied to past and future rows. */
@Entity(tableName = "merchant_alias")
data class MerchantAliasEntity(
    @PrimaryKey @ColumnInfo(name = "match_key") val matchKey: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "category") val category: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)

/** One item in the "Needs attention" queue. */
@Entity(tableName = "review_item", indices = [Index(value = ["dedupe_key"], unique = true), Index("resolved")])
data class ReviewItemEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    /** POSSIBLE_TRANSFER, LINK_REFUND, LINK_REVERSAL, CONFIRM_CARD_PAYMENT, IPO_STATUS, SIP_MISSED, REVERSAL_OVERDUE */
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "txn_id") val txnId: Long?,
    @ColumnInfo(name = "txn_hash") val txnHash: String?,
    /** Comma-separated candidate transaction ids. */
    @ColumnInfo(name = "candidates") val candidates: String = "",
    @ColumnInfo(name = "message") val message: String,
    @ColumnInfo(name = "dedupe_key") val dedupeKey: String,
    @ColumnInfo(name = "resolved") val resolved: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)

@Entity(tableName = "fork_setting")
data class ForkSettingEntity(
    @PrimaryKey @ColumnInfo(name = "key") val key: String,
    @ColumnInfo(name = "value") val value: String,
)

/** One imported statement: period and summary figures (card cycle view, reconciliation, re-import detection). */
@Entity(tableName = "statement_record", indices = [Index("account_key")])
data class StatementRecordEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    /** "bank|last4" of the statement's own account; empty for payments-app statements spanning several accounts. */
    @ColumnInfo(name = "account_key") val accountKey: String,
    /** Parser id: bank-pdf, card-pdf, paytm, gpay, table. */
    @ColumnInfo(name = "source") val source: String,
    /** BANK, CARD, UPI_APP */
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "file_name") val fileName: String?,
    @ColumnInfo(name = "period_from") val periodFrom: LocalDate?,
    @ColumnInfo(name = "period_to") val periodTo: LocalDate?,
    @ColumnInfo(name = "statement_date") val statementDate: LocalDate?,
    @ColumnInfo(name = "due_date") val dueDate: LocalDate?,
    @ColumnInfo(name = "total_due") val totalDue: BigDecimal?,
    @ColumnInfo(name = "min_due") val minDue: BigDecimal?,
    @ColumnInfo(name = "credit_limit") val creditLimit: BigDecimal?,
    @ColumnInfo(name = "opening_balance") val openingBalance: BigDecimal?,
    @ColumnInfo(name = "closing_balance") val closingBalance: BigDecimal?,
    @ColumnInfo(name = "line_count") val lineCount: Int,
    @ColumnInfo(name = "imported_count") val importedCount: Int,
    @ColumnInfo(name = "duplicate_count") val duplicateCount: Int,
    @ColumnInfo(name = "imported_at") val importedAt: LocalDateTime,
)

/** An SMS from a money sender that no parser could read ("Couldn't read" list). */
@Entity(tableName = "unread_sms", indices = [Index(value = ["body_hash"], unique = true), Index("sender_key")])
data class UnreadSmsEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "sender") val sender: String,
    @ColumnInfo(name = "sender_key") val senderKey: String,
    @ColumnInfo(name = "body") val body: String,
    @ColumnInfo(name = "body_hash") val bodyHash: String,
    @ColumnInfo(name = "received_at") val receivedAt: LocalDateTime,
    /** NEW, IGNORED (not a transaction), TAUGHT (a rule now reads it). */
    @ColumnInfo(name = "status") val status: String = "NEW",
)

/** A rule the user taught from an example SMS (see TaughtRule in fork-core). */
@Entity(tableName = "sms_rule")
data class SmsRuleEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "sender_key") val senderKey: String,
    @ColumnInfo(name = "pattern") val pattern: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "bank_name") val bankName: String,
    @ColumnInfo(name = "ignore") val ignore: Boolean = false,
    @ColumnInfo(name = "example") val example: String,
    @ColumnInfo(name = "created_at") val createdAt: LocalDateTime = LocalDateTime.now(),
)
