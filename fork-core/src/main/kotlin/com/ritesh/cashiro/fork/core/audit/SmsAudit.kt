package com.ritesh.cashiro.fork.core.audit

import com.ritesh.cashiro.fork.core.parsing.ForkParsers
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * SMS audit: runs a masked SMS backup through the app's parsing path (fork pre-parsers + upstream parsers)
 * and writes, into the output directory:
 *  - `audit-report.md`  sender · template · count · result (kind/type/amount/account/merchant) · status
 *  - `audit.csv`        one row per message with the same columns
 *  - `draft.fixtures`   one fixture per distinct template, pre-filled with the CURRENT result; correct the
 *                       `expect:` lines by hand and move them into the fixtures repo as regression tests.
 *
 * Usage: `./gradlew :fork-core:audit -Pin=masked.xml [-Pout=dir]`
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "usage: audit <masked.xml> [outDir]" }
    val input = File(args[0])
    val outDir = File(args.getOrElse(1) { input.absoluteFile.parentFile.resolve("audit").path })
    ForkParsers.install()
    val messages = readSmsBackup(input)
    val rows = messages.map { (sender, body, ts) ->
        val outcome = ParseOutcome.of(sender, body, ts)
        AuditRow(sender, body, template(body), outcome)
    }
    outDir.mkdirs()
    File(outDir, "audit-report.md").writeText(report(input.name, rows))
    File(outDir, "audit.csv").writeText(csv(rows))
    File(outDir, "draft.fixtures").writeText(draftFixtures(rows))
    val parsed = rows.count { it.outcome.parsed != null }
    println("audited ${rows.size} messages: $parsed parsed, ${rows.size - parsed} not parsed -> ${outDir.absolutePath}")
}

data class AuditRow(val sender: String, val body: String, val template: String, val outcome: ParseOutcome)

/** Sender with its 2-letter operator prefix and -S/-T suffix removed: "AX-HDFCBK-S" -> "HDFCBK". */
fun senderKey(sender: String): String {
    val parts = sender.uppercase().split('-')
    return when (parts.size) {
        1 -> parts[0]
        2 -> if (parts[0].length == 2) parts[1] else parts[0]
        else -> parts[1]
    }
}

/** Message shape with variable parts collapsed, used to group identical SMS formats. */
fun template(body: String): String = body
    .replace(Regex("""(?i)(rs\.?|inr|₹)\s*[0-9][0-9,]*(\.[0-9]+)?"""), "$1 <AMT>")
    .replace(Regex("""PERSON[0-9a-f]{6}"""), "<NAME>")
    .replace(Regex("""vpa[0-9a-f]{6}@\w+"""), "<VPA>")
    .replace(Regex("""[Xx*]*[0-9]{4,}"""), "<NUM>")
    .replace(Regex("""\b[0-9]{1,2}[-/ ](?:[0-9]{1,2}|[A-Za-z]{3})[-/ ][0-9]{2,4}\b"""), "<DATE>")
    .replace(Regex("""\b[0-9]{1,2}:[0-9]{2}(:[0-9]{2})?\b"""), "<TIME>")
    .replace(Regex("""[0-9]+"""), "#")
    .replace(Regex("""\s+"""), " ")
    .trim()

private fun status(o: ParseOutcome): String = when {
    o.parsed == null && o.parserName != null -> "ignored/rejected"
    o.parsed == null -> "no parser"
    o.parsed.kindHint != null -> "fork rule"
    else -> "upstream"
}

private fun report(source: String, rows: List<AuditRow>): String = buildString {
    appendLine("# SMS audit — $source")
    appendLine()
    appendLine("${rows.size} messages, ${rows.map { senderKey(it.sender) }.distinct().size} senders, " +
        "${rows.map { senderKey(it.sender) to it.template }.distinct().size} distinct templates.")
    appendLine()
    appendLine("Status: `upstream` = parsed by Cashiro's parser, `fork rule` = classified by a fork pre-parser, " +
        "`ignored/rejected` = a parser saw it but produced nothing, `no parser` = sender unknown.")
    appendLine("Correctness (correct / wrong field / misclassified) is decided when the draft fixtures are labelled.")
    appendLine()
    rows.groupBy { senderKey(it.sender) }.toSortedMap().forEach { (sender, senderRows) ->
        appendLine("## $sender (${senderRows.size})")
        appendLine()
        appendLine("| # | Template | Count | Status | Kind | Type | Amount | Acct | Merchant |")
        appendLine("|---|---|---|---|---|---|---|---|---|")
        senderRows.groupBy { it.template }.entries.sortedByDescending { it.value.size }
            .forEachIndexed { i, (tpl, group) ->
                val a = group.first().outcome.actual()
                appendLine("| ${i + 1} | ${md(tpl.take(140))} | ${group.size} | ${status(group.first().outcome)} | " +
                    "${a["kind"] ?: ""} ${a["tag"]?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: ""} | ${a["type"] ?: ""} | " +
                    "${a["amount"] ?: ""} | ${a["account"] ?: ""} | ${md(a["merchant"] ?: "")} |")
            }
        appendLine()
    }
}

private fun md(s: String) = s.replace("|", "\\|").replace("\n", " ")

private fun csv(rows: List<AuditRow>): String = buildString {
    val cols = listOf("parsed", "kind", "tag", "type", "amount", "account", "merchant", "balance", "ref", "card", "bank")
    appendLine((listOf("sender", "status", "parser") + cols + listOf("body")).joinToString(","))
    rows.forEach { r ->
        val a = r.outcome.actual()
        val cells = listOf(r.sender, status(r.outcome), r.outcome.parserName ?: "") + cols.map { a[it] ?: "" } + listOf(r.body)
        appendLine(cells.joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" })
    }
}

private fun draftFixtures(rows: List<AuditRow>): String = buildString {
    appendLine("# Draft fixtures: one per distinct template, expect = CURRENT parser output.")
    appendLine("# Correct each expect: line to the TRUE values, then move into the fixtures repo.")
    appendLine()
    rows.groupBy { senderKey(it.sender) to it.template }.entries.forEachIndexed { i, (key, group) ->
        val r = group.first()
        val a = r.outcome.actual()
        val keys = if (a["parsed"] == "true") listOf("parsed", "kind", "tag", "type", "amount", "account") else listOf("parsed")
        val expect = keys.associateWith { a[it] ?: "" }.filterValues { it.isNotBlank() }
        val id = "${key.first.lowercase()}-${"%03d".format(i + 1)}"
        appendLine(Fixtures.render(SmsFixture(id, r.sender, r.body, expect, "draft")))
    }
}

/** Reads an "SMS Backup & Restore" XML (as written by tools/sms-mask). */
fun readSmsBackup(file: File): List<Triple<String, String, Long>> {
    val doc = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    }.newDocumentBuilder().parse(file)
    val nodes = doc.getElementsByTagName("sms")
    return (0 until nodes.length).map { i ->
        val e = nodes.item(i) as Element
        Triple(e.getAttribute("address"), e.getAttribute("body"), e.getAttribute("date").toLongOrNull() ?: 0L)
    }
}
