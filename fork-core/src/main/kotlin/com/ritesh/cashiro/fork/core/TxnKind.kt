package com.ritesh.cashiro.fork.core

/**
 * The fork's meaning of a transaction. Only [EXPENSE] and [INCOME] count toward spend/income totals;
 * [REFUND] reduces spend, [REVERSAL] cancels its original, [INVESTMENT] has its own total.
 */
enum class TxnKind {
    EXPENSE,
    INCOME,
    TRANSFER,
    REFUND,
    REVERSAL,
    BLOCK,
    UNBLOCK,
    INVESTMENT,
    ADJUSTMENT,
}

/**
 * Optional sub-classification carried next to a kind (e.g. a TRANSFER that is a card bill payment).
 */
enum class KindTag {
    CARD_PAYMENT,
    WALLET_TOPUP,
    UPI_LITE_TOPUP,
    SIP,
    LOAN_EMI,
    IPO,
    CARD_CHARGES,
    /** ATM / cash withdrawal: money moved to cash, not spent yet. */
    CASH_WITHDRAWAL,
    /** Cash deposited into a bank account (cash machine / branch): money moved out of cash. */
    CASH_DEPOSIT,
}

/**
 * Hint attached by a fork pre-parser to `ParsedTransaction.kindHint`, encoded as `KIND` or `KIND:TAG`
 * so parser-core stays free of fork types.
 */
data class KindHint(val kind: TxnKind, val tag: KindTag? = null) {
    fun encode(): String = if (tag == null) kind.name else "${kind.name}:${tag.name}"

    companion object {
        /** Hint meaning "this SMS is not a transaction" (e.g. a future-debit reminder upstream accepted). */
        const val IGNORE = "IGNORE"

        fun isIgnore(raw: String?): Boolean = raw == IGNORE

        fun decode(raw: String?): KindHint? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(':', limit = 2)
            val kind = runCatching { TxnKind.valueOf(parts[0]) }.getOrNull() ?: return null
            val tag = parts.getOrNull(1)?.let { t -> runCatching { KindTag.valueOf(t) }.getOrNull() }
            return KindHint(kind, tag)
        }
    }
}
