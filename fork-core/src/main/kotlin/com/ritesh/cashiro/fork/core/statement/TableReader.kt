package com.ritesh.cashiro.fork.core.statement

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Reads CSV, .xlsx (first sheet) and HTML-table ".xls" into rows of strings. No third-party libraries. */
object TableReader {

    enum class Format { CSV, XLSX, HTML, XLS_BINARY, PDF, UNKNOWN }

    fun sniff(bytes: ByteArray, fileName: String?): Format {
        val head = String(bytes.copyOfRange(0, minOf(bytes.size, 512)), Charsets.ISO_8859_1)
        return when {
            head.startsWith("%PDF") -> Format.PDF
            head.startsWith("PK") -> Format.XLSX
            bytes.size > 8 && bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() -> Format.XLS_BINARY
            Regex("""(?i)<(?:html|table|tr)\b""").containsMatchIn(head) -> Format.HTML
            fileName?.endsWith(".csv", true) == true || head.contains(',') || head.contains('\t') -> Format.CSV
            else -> Format.UNKNOWN
        }
    }

    fun read(bytes: ByteArray, format: Format): List<List<String>> = when (format) {
        Format.CSV -> csv(String(bytes, Charsets.UTF_8).removePrefix("﻿"))
        Format.XLSX -> xlsx(bytes)
        Format.HTML -> html(String(bytes, Charsets.UTF_8))
        Format.XLS_BINARY -> throw StatementParseException("Old .xls format: open it and save as .xlsx or .csv, then import again")
        else -> throw StatementParseException("Unsupported file")
    }

    fun csv(text: String): List<List<String>> {
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val sep = listOf(',', '\t', ';', '|').maxByOrNull { c -> text.lineSequence().take(30).sumOf { l -> l.count { it == c } } } ?: ','
        if (firstLine.isEmpty()) return emptyList()
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                quoted && ch == '"' && i + 1 < text.length && text[i + 1] == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                !quoted && ch == sep -> { row += cell.toString(); cell.clear() }
                !quoted && (ch == '\n' || ch == '\r') -> {
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                    row += cell.toString(); cell.clear()
                    if (row.any { it.isNotBlank() }) rows += row
                    row = mutableListOf()
                }
                else -> cell.append(ch)
            }
            i++
        }
        row += cell.toString()
        if (row.any { it.isNotBlank() }) rows += row
        return rows.map { r -> r.map { it.trim() } }
    }

    fun html(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        Regex("""(?is)<tr\b[^>]*>(.*?)</tr>""").findAll(text).forEach { tr ->
            val cells = Regex("""(?is)<t[dh]\b[^>]*>(.*?)</t[dh]>""").findAll(tr.groupValues[1]).map { td ->
                td.groupValues[1].replace(Regex("""(?is)<br\s*/?>"""), " ").replace(Regex("""(?s)<[^>]+>"""), "")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&quot;", "\"")
                    .replace(Regex("""\s+"""), " ").trim()
            }.toList()
            if (cells.any { it.isNotBlank() }) rows += cells
        }
        return rows
    }

    fun xlsx(bytes: ByteArray): List<List<String>> {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name == "xl/sharedStrings.xml" || e.name.startsWith("xl/worksheets/sheet") || e.name == "xl/workbook.xml") {
                    entries[e.name] = z.readBytes()
                }
            }
        }
        val shared = entries["xl/sharedStrings.xml"]?.let { xml ->
            val doc = parse(xml)
            val si = doc.getElementsByTagName("si")
            (0 until si.length).map { i ->
                val t = (si.item(i) as Element).getElementsByTagName("t")
                (0 until t.length).joinToString("") { t.item(it).textContent }
            }
        } ?: emptyList()
        val sheetName = entries.keys.filter { it.startsWith("xl/worksheets/sheet") }.minByOrNull { it.filter(Char::isDigit).toIntOrNull() ?: 999 }
            ?: throw StatementParseException("No worksheet in file")
        val doc = parse(entries.getValue(sheetName))
        val rowsXml = doc.getElementsByTagName("row")
        val out = mutableListOf<List<String>>()
        for (i in 0 until rowsXml.length) {
            val r = rowsXml.item(i) as Element
            val cells = r.getElementsByTagName("c")
            val row = mutableListOf<String>()
            for (j in 0 until cells.length) {
                val c = cells.item(j) as Element
                val col = colIndex(c.getAttribute("r"))
                while (row.size < col) row += ""
                val v = c.getElementsByTagName("v").item(0)?.textContent
                val value = when (c.getAttribute("t")) {
                    "s" -> v?.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                    "inlineStr" -> c.getElementsByTagName("t").item(0)?.textContent.orEmpty()
                    else -> v.orEmpty()
                }
                row += value
            }
            if (row.any { it.isNotBlank() }) out += row.map { it.trim() }
        }
        return out
    }

    private fun colIndex(ref: String): Int {
        val letters = ref.takeWhile { it.isLetter() }
        if (letters.isEmpty()) return 0
        return letters.fold(0) { acc, ch -> acc * 26 + (ch.uppercaseChar() - 'A' + 1) } - 1
    }

    private fun parse(xml: ByteArray) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        isExpandEntityReferences = false
    }.newDocumentBuilder().parse(ByteArrayInputStream(xml))
}
