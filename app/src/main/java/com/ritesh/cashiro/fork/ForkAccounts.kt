package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.data.AccountProfileEntity
import com.ritesh.cashiro.fork.data.ForkDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import javax.inject.Inject
import javax.inject.Singleton

/** Accounts as upstream knows them (bank name + last 4) joined with the fork's own-account registry. */
@Singleton
class ForkAccounts @Inject constructor(
    private val cashiroDb: CashiroDatabase,
    private val forkDb: ForkDatabase,
) {
    data class Account(
        val bankName: String,
        val last4: String,
        val isCreditCard: Boolean,
        val isWallet: Boolean,
        val latestBalance: BigDecimal?,
        val profile: AccountProfileEntity?,
    ) {
        val key: String get() = LedgerTxn.accountKey(bankName, last4)
        val role: String get() = profile?.role ?: when {
            isCreditCard -> "CREDIT_CARD"
            isWallet -> "WALLET"
            else -> "BANK"
        }
        val label: String get() = profile?.displayName ?: "$bankName ••$last4"
    }

    suspend fun all(): List<Account> = withContext(Dispatchers.IO) {
        val profiles = forkDb.accountDao().allProfiles().associateBy { it.accountKey }
        val sql = """
            SELECT b.bank_name, b.account_last4, MAX(b.is_credit_card), MAX(b.is_wallet),
                   (SELECT balance FROM account_balances x WHERE x.bank_name = b.bank_name AND x.account_last4 = b.account_last4
                    ORDER BY x.timestamp DESC, x.id DESC LIMIT 1)
            FROM account_balances b WHERE b.is_sample = 0
            GROUP BY b.bank_name, b.account_last4
            UNION
            SELECT t.bank_name, t.account_number, MAX(CASE WHEN t.transaction_type = 'CREDIT' THEN 1 ELSE 0 END), 0, NULL
            FROM transactions t
            WHERE t.is_deleted = 0 AND t.is_sample = 0 AND t.bank_name IS NOT NULL AND t.account_number IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM account_balances b2 WHERE b2.bank_name = t.bank_name AND b2.account_last4 = t.account_number)
            GROUP BY t.bank_name, t.account_number
        """.trimIndent()
        cashiroDb.openHelper.readableDatabase.query(sql).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val bank = c.getString(0) ?: continue
                    val last4 = c.getString(1) ?: continue
                    val balance = if (c.isNull(4)) null else c.getString(4).toBigDecimalOrNull()
                    add(Account(bank, last4, c.getInt(2) == 1, c.getInt(3) == 1, balance, profiles[LedgerTxn.accountKey(bank, last4)]))
                }
            }
        }.distinctBy { it.key }.sortedWith(compareBy({ it.role }, { it.bankName }))
    }

    suspend fun cardAccounts(): List<Account> = all().filter { it.role == "CREDIT_CARD" }

    suspend fun saveProfile(profile: AccountProfileEntity) = forkDb.accountDao().upsertProfile(profile)
}
