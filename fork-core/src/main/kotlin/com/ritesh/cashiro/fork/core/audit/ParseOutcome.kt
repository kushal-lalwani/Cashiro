package com.ritesh.cashiro.fork.core.audit

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParserFactory

/** What the app's parsing path produces for one SMS (same order as `SmsTransactionProcessor`). */
data class ParseOutcome(
    val parsed: ParsedTransaction?,
    val kind: TxnKind?,
    val parserName: String?,
) {
    /** Flattened values in the same keys the fixture `expect:` line uses. */
    fun actual(): Map<String, String> {
        val p = parsed ?: return mapOf("parsed" to "false")
        return buildMap {
            put("parsed", "true")
            put("kind", kind?.name ?: "")
            put("tag", KindHint.decode(p.kindHint)?.tag?.name ?: "")
            put("type", p.type.name)
            put("amount", p.amount.stripTrailingZeros().toPlainString())
            put("account", p.accountLast4 ?: "")
            put("merchant", p.merchant ?: "")
            put("balance", p.balance?.stripTrailingZeros()?.toPlainString() ?: "")
            put("ref", p.reference ?: "")
            put("card", p.isFromCard.toString())
            put("bank", p.bankName)
        }
    }

    companion object {
        fun of(sender: String, body: String, timestamp: Long = 0L): ParseOutcome {
            for (parser in BankParserFactory.getParsers(sender)) {
                val p = runCatching { parser.parse(body, sender, timestamp) }.getOrNull() ?: continue
                // Mirrors the app: an IGNORE hint is dropped before insert.
                if (KindHint.isIgnore(p.kindHint)) return ParseOutcome(null, null, parser::class.simpleName)
                return ParseOutcome(p, kindOf(p), parser::class.simpleName)
            }
            return ParseOutcome(null, null, null)
        }

        /** Kind derived from an upstream type when no pre-parser hint is present. */
        fun kindOf(p: ParsedTransaction): TxnKind =
            KindHint.decode(p.kindHint)?.kind ?: when (p.type) {
                TransactionType.INCOME -> TxnKind.INCOME
                TransactionType.EXPENSE, TransactionType.CREDIT -> TxnKind.EXPENSE
                TransactionType.TRANSFER -> TxnKind.TRANSFER
                TransactionType.INVESTMENT -> TxnKind.INVESTMENT
                TransactionType.BALANCE_UPDATE -> TxnKind.ADJUSTMENT
            }

        /** Compares only the keys the fixture asserts. Amounts compare numerically; `_` in an expected value stands for a space. */
        fun mismatches(expect: Map<String, String>, actual: Map<String, String>): List<String> =
            expect.mapNotNull { (k, raw) ->
                val v = if (k == "merchant" || k == "bank") raw.replace('_', ' ') else raw
                val a = actual[k] ?: ""
                val equal = if (k == "amount" || k == "balance") {
                    v.toBigDecimalOrNull()?.compareTo(a.toBigDecimalOrNull() ?: return@mapNotNull "$k: expected $v, got '$a'") == 0
                } else v.equals(a, ignoreCase = k == "merchant")
                if (equal) null else "$k: expected '$v', got '$a'"
            }
    }
}
