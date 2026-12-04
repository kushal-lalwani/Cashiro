package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.parser.core.bank.BankParserFactory

/** Installs the fork pre-parsers into upstream's parser factory. Idempotent; call once at app start. */
object ForkParsers {
    /** Bank-specific pre-parsers from the SMS audit go before the generic money-flow rules. */
    val all: List<PreParser> by lazy {
        listOf(
            MoneyFlowPreParser(),
        )
    }

    fun install() {
        BankParserFactory.preParsers = all
    }

    fun uninstall() {
        BankParserFactory.preParsers = emptyList()
    }
}
