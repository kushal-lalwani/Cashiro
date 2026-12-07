package com.ritesh.cashiro.fork

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.entity.AccountBalanceEntity
import com.ritesh.cashiro.data.database.entity.LendBorrowPersonEntity
import com.ritesh.cashiro.data.database.entity.LendBorrowTransactionEntity
import com.ritesh.cashiro.data.database.entity.LendBorrowType
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.LocalDateTime

/** Full Resync must only remove rows a rescan re-creates; everything the user did survives. */
@RunWith(AndroidJUnit4::class)
class ForkResyncTest {
    private lateinit var db: CashiroDatabase
    private lateinit var forkDb: ForkDatabase

    private val smsTime = LocalDateTime.of(2026, 11, 1, 10, 0)
    private val ingestTime = LocalDateTime.of(2026, 11, 2, 9, 0)

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, CashiroDatabase::class.java).build()
        forkDb = Room.inMemoryDatabaseBuilder(ctx, ForkDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        db.close()
        forkDb.close()
    }

    private fun txn(hash: String, sms: Boolean = true, edited: Boolean = false, deleted: Boolean = false,
                    attachments: String = "", sample: Boolean = false) = TransactionEntity(
        amount = BigDecimal("100"),
        merchantName = "Shop",
        category = "Shopping",
        transactionType = TransactionType.EXPENSE,
        dateTime = smsTime,
        smsBody = if (sms) "Rs 100 debited" else null,
        smsSender = if (sms) "AX-TESTBK" else null,
        bankName = "Bank",
        accountNumber = "1111",
        transactionHash = hash,
        isDeleted = deleted,
        createdAt = ingestTime,
        updatedAt = if (edited) ingestTime.plusDays(1) else smsTime,
        attachments = attachments,
        isSample = sample,
    )

    @Test
    fun resyncKeepsUserStateAndRemovesOnlyReparseableRows() = runBlocking {
        val dao = db.transactionDao()
        val plainSms = dao.insertTransaction(txn("plain"))
        dao.insertTransaction(txn("manual", sms = false))
        dao.insertTransaction(txn("edited", edited = true))
        dao.insertTransaction(txn("tombstone", deleted = true))
        dao.insertTransaction(txn("attached", attachments = "receipt.jpg"))
        dao.insertTransaction(txn("sample", sample = true))
        val lentId = dao.insertTransaction(txn("lent"))
        val forkManualId = dao.insertTransaction(txn("fork-manual"))
        // Statement imports are not in the SMS inbox, so a resync could never bring them back.
        dao.insertTransaction(txn("statement").copy(smsSender = "STATEMENT-TABLE", smsBody = "Statement import (table)"))

        val person = db.lendBorrowDao().insertPerson(LendBorrowPersonEntity(name = "Friend"))
        db.lendBorrowDao().insertTransaction(
            LendBorrowTransactionEntity(personId = person, transactionId = lentId, type = LendBorrowType.LENT,
                amount = BigDecimal("100"), title = "loan")
        )
        forkDb.ledgerDao().upsertMeta(TxnMetaEntity(forkManualId, "fork-manual", kind = "TRANSFER", source = "MANUAL"))

        val balances = db.accountBalanceDao()
        balances.insertBalance(AccountBalanceEntity(bankName = "Bank", accountLast4 = "1111", balance = BigDecimal("900"),
            timestamp = smsTime, transactionId = plainSms, sourceType = "TRANSACTION"))
        balances.insertBalance(AccountBalanceEntity(bankName = "Bank", accountLast4 = "1111", balance = BigDecimal("1000"),
            timestamp = smsTime.minusDays(1), sourceType = "MANUAL"))
        balances.insertBalance(AccountBalanceEntity(bankName = "Bank", accountLast4 = "1111", balance = BigDecimal("950"),
            timestamp = smsTime.minusHours(1), sourceType = "SMS_BALANCE"))

        ForkResync(db, forkDb).prepare()

        val left = db.openHelper.readableDatabase.query("SELECT transaction_hash FROM transactions ORDER BY transaction_hash")
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        assertEquals(listOf("attached", "edited", "fork-manual", "lent", "manual", "sample", "statement", "tombstone"), left)

        val sources = db.openHelper.readableDatabase.query("SELECT source_type FROM account_balances ORDER BY source_type")
            .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        assertEquals(listOf("MANUAL"), sources)
    }
}
