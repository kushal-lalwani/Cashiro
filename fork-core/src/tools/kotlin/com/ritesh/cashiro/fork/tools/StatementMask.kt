package com.ritesh.cashiro.fork.tools

import com.ritesh.cashiro.fork.core.statement.StatementImporter
import com.ritesh.cashiro.fork.core.statement.StatementInput
import com.ritesh.cashiro.fork.core.statement.StatementText
import com.ritesh.cashiro.fork.core.statement.TableReader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import java.io.File
import java.security.MessageDigest

/**
 * Runs on your own computer. Reads a statement (PDF, also password-protected, or CSV/XLSX) exactly the way the app
 * does, removes personal details and writes masked text that is safe to share for tuning the parsers.
 *
 *   read -rs PDF_PASSWORD; export PDF_PASSWORD
 *   ./gradlew :fork-core:statementMask -Pin=statement.pdf -Pout=statement-masked.txt
 *
 * Kept: dates, amounts, merchant names, bank names, last 4 digits of numbers, statement labels.
 * Removed: holder name, address and other header lines, other people's names in transfers, emails, phone numbers,
 * PAN, full card/account/customer numbers (replaced by consistent fake digits that keep the last 4).
 */
fun main(args: Array<String>) {
    require(args.size >= 2) { "usage: statementMask <statement file> <masked output .txt> [extra names to hide, comma-separated]" }
    val input = File(args[0])
    val out = File(args[1])
    val extraNames = args.getOrNull(2).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val bytes = input.readBytes()
    val text = when (TableReader.sniff(bytes, input.name)) {
        TableReader.Format.PDF -> pdfText(bytes, System.getenv("PDF_PASSWORD").orEmpty())
        TableReader.Format.UNKNOWN -> error("Unsupported file type")
        TableReader.Format.CSV -> bytes.toString(Charsets.UTF_8)
        else -> TableReader.read(bytes, TableReader.sniff(bytes, input.name)).joinToString("\n") { row ->
            row.joinToString(",") { c -> if (c.contains(',') || c.contains('"')) "\"" + c.replace("\"", "\"\"") + "\"" else c }
        }
    }
    val masked = StatementMasker(extraNames).mask(text)
    out.writeText(masked.text)

    // Only counts go to the console.
    val parsed = runCatching {
        if (TableReader.sniff(bytes, input.name) == TableReader.Format.PDF) StatementImporter.parse(StatementInput.Text(masked.text))
        else StatementImporter.parse(StatementInput.Table(TableReader.csv(masked.text)))
    }
    println("Wrote ${out.path}: ${masked.text.lines().size} lines; masked ${masked.counts}")
    parsed.onSuccess { s -> println("Parses as ${s.source} (${s.kind}), ${s.lines.size} transactions, account …${s.accountLast4 ?: "?"}") }
        .onFailure { println("Doesn't parse yet (${it.message}) — that's what the masked file is for") }
    println("\nLines kept outside the transaction table — check nothing personal is left:")
    masked.reviewLines.take(80).forEach { println("  | $it") }
}

private fun pdfText(bytes: ByteArray, password: String): String {
    for (pw in listOf("", password).distinct()) {
        val doc = try { PDDocument.load(bytes, pw) } catch (e: InvalidPasswordException) { continue }
        val text = doc.use { d ->
            d.isAllSecurityToBeRemoved = true
            PDFTextStripper().apply { sortByPosition = true }.getText(d)
        }
        if (com.ritesh.cashiro.fork.core.statement.StatementText.looksLikePicture(text)) {
            error(com.ritesh.cashiro.fork.core.statement.StatementText.PICTURE_PDF)
        }
        return text
    }
    error(if (password.isEmpty()) "PDF is password-protected: set PDF_PASSWORD (read -rs PDF_PASSWORD; export PDF_PASSWORD)" else "Wrong PDF_PASSWORD")
}

class StatementMasker(private val extraNames: List<String> = emptyList()) {

    data class Result(val text: String, val counts: Map<String, Int>, val reviewLines: List<String>)

    private val counts = linkedMapOf<String, Int>()
    private fun hit(k: String) { counts[k] = (counts[k] ?: 0) + 1 }

    private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val PAN = Regex("""\b[A-Z]{5}[0-9]{4}[A-Z]\b""")
    private val PHONE = Regex("""(?<![0-9])(?:\+91[\s-]?|91[\s-])?[6-9][0-9]{9}(?![0-9])""")
    private val IFSC = Regex("""\b([A-Z]{4})0[A-Z0-9]{6}\b""")
    private val CARD_FULL = Regex("""\b\d{4}([ -]?)\d{4}\1\d{4}\1(\d{4})\b""")
    private val LONG_DIGITS = Regex("""(?<![0-9.,])[0-9]{8,20}(?![0-9])""")
    private val P2A_NAME = Regex("""(?i)\b((?:UPI|IMPS|NEFT|RTGS)/P2A/[0-9X]+/)([^/]+)(/)""")
    private val RAIL_NAME = Regex("""(?i)\b((?:NEFT|IMPS|RTGS)/[A-Z0-9]{8,22}/)([A-Za-z][A-Za-z .]{2,40})(/)""")
    private val TXN_LINE = Regex("""^\s*(?:\d{1,2}[-/. ](?:\d{1,2}|[A-Za-z]{3})[-/. ,']*\d{2,4}|\d{4}-\d{2}-\d{2})""")
    private val MONEY = Regex("""\d[\d,]*\.\d{2}""")
    private val KEEP_WORDS = Regex(
        """(?i)statement|card|due|limit|period|total|payment|date|balance|credit|debit|summary|reward|point|amount|""" +
            """cashback|minimum|available|previous|purchase|cash|account\s*(?:no|number)|transaction|particulars|narration|""" +
            """details|withdrawal|deposit|opening|closing|page\s+\d|currency|ifsc|branch|bank|paytm|google\s*pay|gpay|upi|""" +
            """from|to\b|period|cr\b|dr\b|inr|rs\.?|₹|tran\s*date|chq|sol|bal\b"""
    )
    private val PRIVATE_LABEL = Regex("""(?i)^\s*(?:name|customer\s*name|address|s/o|d/o|w/o|c/o|nominee|joint\s*holder|registered|email|mobile|phone|pan|ckyc|customer\s*id|cif|crn|micr|dob|date\s*of\s*birth)\b""")

    private val fakes = mutableMapOf<String, String>()
    private fun fake(digits: String): String = fakes.getOrPut(digits) {
        val keep = digits.takeLast(4)
        val h = MessageDigest.getInstance("SHA-256").digest(("cashiro-mask|$digits").toByteArray())
        val prefix = (0 until digits.length - 4).map { i -> '0' + ((h[i % h.size].toInt() and 0xff) % 10) }.joinToString("")
        "9" + prefix.drop(1) + keep
    }

    fun mask(raw: String): Result {
        val holder = StatementText.detectHolder(raw)
        val names = (listOfNotNull(holder) + extraNames)
            .flatMap { it.uppercase().split(Regex("""\s+""")) }.filter { it.length >= 3 }.distinct()
        val lines = raw.lines()
        val txnIdx = lines.indices.filter { TXN_LINE.containsMatchIn(lines[it]) && MONEY.containsMatchIn(lines[it]) || isCsvTxn(lines[it]) }
        val first = txnIdx.firstOrNull() ?: Int.MAX_VALUE
        val last = txnIdx.lastOrNull() ?: -1
        val review = mutableListOf<String>()
        val out = lines.mapIndexed { i, line ->
            val inTable = i in first..last
            var l = line
            if (!inTable && line.isNotBlank()) {
                if (Regex("""(?i)branch\s*address|^\s*address\b""").containsMatchIn(line)) { hit("header lines"); return@mapIndexed "[LINE REMOVED]" }
                if (PRIVATE_LABEL.containsMatchIn(line) && !Regex("""(?i)statement\s+of\s+account""").containsMatchIn(line)) {
                    hit("header lines"); return@mapIndexed keepLabel(line)
                }
                if (!KEEP_WORDS.containsMatchIn(line) && !MONEY.containsMatchIn(line) && !Regex("""^[\s\d/.,:\-]+$""").matches(line)) {
                    hit("header lines"); return@mapIndexed "[LINE REMOVED]"
                }
            }
            l = EMAIL.replace(l) { hit("emails"); "[EMAIL]" }
            l = PAN.replace(l) { hit("PAN"); "[PAN]" }
            l = CARD_FULL.replace(l) { m -> hit("card numbers"); "XXXX${m.groupValues[1]}XXXX${m.groupValues[1]}XXXX${m.groupValues[1]}${m.groupValues[2]}" }
            // Phones first (exactly 10 digits, optional +91); longer runs (refs, accounts) get consistent fake digits.
            l = PHONE.replace(l) { hit("phone numbers"); "[PHONE]" }
            l = LONG_DIGITS.replace(l) { m -> hit("long numbers"); fake(m.value) }
            l = IFSC.replace(l) { m -> hit("IFSC branch"); m.groupValues[1] + "0XXXXXX" }
            for (n in names) l = Regex("""(?i)\b${Regex.escape(n)}\b""").replace(l) { hit("holder name"); "[NAME]" }
            l = P2A_NAME.replace(l) { m -> person(m) }
            l = RAIL_NAME.replace(l) { m -> if (Regex("""(?i)PVT|PRIVATE|LTD|LIMITED|LLP|BANK|TECH|SERVICES|INDIA""").containsMatchIn(m.groupValues[2])) m.value else person(m) }
            if (!inTable && l.isNotBlank() && l != "[LINE REMOVED]") review += l
            l
        }
        return Result(out.joinToString("\n"), counts.toMap(), review)
    }

    private fun person(m: MatchResult): String {
        val name = m.groupValues[2]
        val own = name.contains("[NAME]")
        if (!own && Regex("""(?i)^(?:GROWW|ZERODHA|PAYU|RAZORPAY|PAYTM|CRED|AMAZON|FLIPKART)""").containsMatchIn(name.trim())) return m.value
        hit("people in transfers")
        return m.groupValues[1] + (if (own) "[NAME]" else "[PERSON]") + m.groupValues[3]
    }

    private fun keepLabel(line: String): String {
        val label = Regex("""^\s*([A-Za-z /.]+?)\s*[:\-]""").find(line)?.groupValues?.get(1)?.trim()
        return if (label != null) "$label :- [REMOVED]" else "[LINE REMOVED]"
    }

    private fun isCsvTxn(line: String) = line.count { it == ',' } >= 3 && TXN_LINE.containsMatchIn(line)
}
