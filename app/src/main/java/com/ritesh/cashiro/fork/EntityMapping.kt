package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.MatchSource
import com.ritesh.cashiro.fork.core.ledger.TxnLink
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.ledger.TxnStatus
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity

fun TransactionEntity.toLedger(): LedgerTxn = LedgerTxn(
    id = id,
    hash = transactionHash,
    amount = amount,
    upstreamType = transactionType.name,
    dateTime = dateTime,
    bankName = bankName,
    accountLast4 = accountNumber,
    merchant = merchantName,
    category = category,
    reference = reference,
    isManual = smsBody == null,
    fromAccount = fromAccount,
    toAccount = toAccount,
    smsBody = smsBody,
)

fun TxnMetaEntity.toCore(): TxnMeta = TxnMeta(
    txnId = txnId,
    hash = txnHash,
    kind = TxnKind.valueOf(kind),
    tag = tag?.let { runCatching { KindTag.valueOf(it) }.getOrNull() },
    source = MatchSource.valueOf(source),
    status = runCatching { TxnStatus.valueOf(status) }.getOrDefault(TxnStatus.NONE),
    pendingAmount = pendingAmount,
    statusSince = statusSince,
    counterAccount = counterAccount,
)

fun TxnLinkEntity.toCore(): TxnLink = TxnLink(
    fromId = fromId,
    toId = toId,
    type = LinkType.valueOf(type),
    amount = amount,
    source = MatchSource.valueOf(source),
    confidence = confidence,
    reason = reason,
)

internal fun upstreamType(name: String): TransactionType = TransactionType.valueOf(name)
