package com.ritesh.cashiro.fork

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritesh.cashiro.fork.debug.ForkDebugReceiver
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** A password-protected card statement PDF: asks for the password, rejects a wrong one, reads with the right one. */
@RunWith(AndroidJUnit4::class)
class StatementPasswordPdfTest {

    private val lines = listOf(
        "AXIS BANK", "Test Credit Card Statement", "Card No: 5xxx xxxx xxxx 7788",
        "Total Payment Due Minimum Payment Due Statement Period Payment Due Date Statement Generation Date",
        "14,845.67 Dr 742.00 Dr 13/10/2026 - 12/11/2026 02/12/2026 12/11/2026",
        "DATE TRANSACTION DETAILS MERCHANT CATEGORY AMOUNT (Rs.)",
        "15/10/2026 SWIGGY BANGALORE IN FOOD 450.00 Dr",
        "03/11/2026 BBPS PAYMENT RECEIVED - THANK YOU 12,345.67 Cr",
    )

    private fun lockedPdf(password: String): ByteArray {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(ctx)
        PDDocument().use { doc ->
            val page = PDPage().also(doc::addPage)
            PDPageContentStream(doc, page).use { cs ->
                var y = 740f
                for (l in lines) {
                    cs.beginText(); cs.setFont(PDType1Font.HELVETICA, 9f); cs.newLineAtOffset(30f, y); cs.showText(l); cs.endText()
                    y -= 14f
                }
            }
            doc.protect(StandardProtectionPolicy("owner-$password", password, AccessPermission()).apply { encryptionKeyLength = 128 })
            return ByteArrayOutputStream().also(doc::save).toByteArray()
        }
    }

    @Test
    fun passwordFlow() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val svc = EntryPointAccessors.fromApplication(ctx.applicationContext, ForkDebugReceiver.Deps::class.java).statementImport()
        val pdf = lockedPdf("TEST1234")

        val first = svc.read(pdf, "card.pdf", null)
        assertTrue("no saved password matches → ask: $first", first is ForkStatementImport.ReadResult.NeedsPassword)
        assertEquals(ForkStatementImport.ReadResult.WrongPassword, svc.read(pdf, "card.pdf", "nope"))

        val ok = svc.read(pdf, "card.pdf", "TEST1234")
        assertTrue("right password reads: $ok", ok is ForkStatementImport.ReadResult.Ok)
        val st = (ok as ForkStatementImport.ReadResult.Ok).statement
        assertEquals("card-pdf", st.source)
        assertEquals("7788", st.accountLast4)
        assertEquals(2, st.lines.size)
    }
}
