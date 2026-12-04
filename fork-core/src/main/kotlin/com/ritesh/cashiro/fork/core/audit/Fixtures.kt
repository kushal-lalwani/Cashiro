package com.ritesh.cashiro.fork.core.audit

import java.io.File

/**
 * Plain-text SMS fixture format (no JSON dependency; easy to hand-edit and diff):
 *
 * ```
 * ## hdfc-upi-debit
 * sender: AX-HDFCBK-S
 * body: Sent Rs.250.00 From HDFC Bank A/C *1234 ...
 * expect: parsed=true kind=EXPENSE type=EXPENSE amount=250.00 account=1234
 * ```
 *
 * `body:` may continue on following lines indented by two spaces. Keys in `expect:` are optional; only the
 * keys present are asserted. `parsed=false` asserts that no parser produced a transaction.
 */
data class SmsFixture(
    val id: String,
    val sender: String,
    val body: String,
    val expect: Map<String, String>,
    val source: String,
)

object Fixtures {
    fun parse(text: String, source: String): List<SmsFixture> {
        val out = mutableListOf<SmsFixture>()
        var id: String? = null
        var sender = ""
        val body = StringBuilder()
        var expect = emptyMap<String, String>()
        var inBody = false

        fun flush() {
            val currentId = id ?: return
            require(sender.isNotBlank()) { "$source: fixture '$currentId' has no sender" }
            require(body.isNotBlank()) { "$source: fixture '$currentId' has no body" }
            out += SmsFixture(currentId, sender, body.toString(), expect, source)
            id = null; sender = ""; body.clear(); expect = emptyMap(); inBody = false
        }

        for (raw in text.lines()) {
            when {
                raw.startsWith("## ") -> { flush(); id = raw.removePrefix("## ").trim() }
                raw.startsWith("sender:") -> { sender = raw.substringAfter(':').trim(); inBody = false }
                raw.startsWith("body:") -> { body.append(raw.substringAfter(':').trim()); inBody = true }
                raw.startsWith("expect:") -> { expect = parseExpect(raw.substringAfter(':')); inBody = false }
                inBody && raw.startsWith("  ") -> body.append('\n').append(raw.substring(2))
                raw.isBlank() || raw.startsWith("#") -> inBody = false
                else -> error("$source: unexpected line in fixture '$id': $raw")
            }
        }
        flush()
        val dupes = out.groupBy { it.id }.filterValues { it.size > 1 }.keys
        require(dupes.isEmpty()) { "$source: duplicate fixture ids $dupes" }
        return out
    }

    fun parseExpect(raw: String): Map<String, String> =
        raw.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.associate {
            val k = it.substringBefore('=')
            require(it.contains('=')) { "bad expect token '$it'" }
            k to it.substringAfter('=')
        }

    fun loadDir(dir: File): List<SmsFixture> =
        dir.walkTopDown().filter { it.isFile && it.extension == "fixtures" }.sortedBy { it.path }
            .flatMap { parse(it.readText(), it.name) }.toList()

    fun render(f: SmsFixture): String = buildString {
        appendLine("## ${f.id}")
        appendLine("sender: ${f.sender}")
        val lines = f.body.lines()
        appendLine("body: ${lines.first()}")
        lines.drop(1).forEach { appendLine("  $it") }
        appendLine("expect: " + f.expect.entries.joinToString(" ") { "${it.key}=${it.value}" })
    }
}
