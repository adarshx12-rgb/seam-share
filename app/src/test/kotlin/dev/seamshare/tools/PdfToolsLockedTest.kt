package dev.seamshare.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.Tool
import dev.seamshare.stage.OutItem
import dev.seamshare.stage.OutgoingCache
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A password-locked PDF is told apart (`PDF is locked`) by PdfBox's standard security handler,
 * which needs no Bouncy Castle (left out of the app; only certificate-locked PDFs would need it).
 */
@RunWith(RobolectricTestRunner::class)
class PdfToolsLockedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val runner = testRunner(context)

    @Before
    fun plentyOfRoom() {
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 }
    }

    @After
    fun restore() {
        OutgoingCache.freeSpace = File::getUsableSpace
    }

    /** A one-page PDF, locked with a user password when [password] is set (AES-128, PdfBox's default for 128 bits). */
    private fun pdf(password: String?): ByteArray = PDDocument().use { doc ->
        doc.addPage(PDPage())
        if (password != null) {
            doc.protect(StandardProtectionPolicy("owner-$password", password, AccessPermission()).apply { encryptionKeyLength = 128 })
        }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    private fun item(name: String, bytes: ByteArray) =
        OutItem(ItemMeta(Kind.FILE, name, bytes.size.toLong(), "application/pdf"), ItemBody.Stream { bytes.inputStream() }, null, null)

    @Test
    fun aPasswordLockedPdfSaysPdfIsLocked() {
        val e = assertThrows(ToolFailed::class.java) {
            runBlocking { runner.run(Tool.MERGE_PDF, listOf(item("open.pdf", pdf(null)), item("locked.pdf", pdf("secret"))), {}) }
        }
        assertEquals("PDF is locked", e.message)
    }

    @Test
    fun anRc4LockedPdfSaysPdfIsLockedToo() {
        val rc4 = PDDocument().use { doc ->
            doc.addPage(PDPage())
            doc.protect(StandardProtectionPolicy("owner", "secret", AccessPermission()).apply { encryptionKeyLength = 40 })
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val e = assertThrows(ToolFailed::class.java) {
            runBlocking { runner.run(Tool.MERGE_PDF, listOf(item("locked.pdf", rc4), item("open.pdf", pdf(null))), {}) }
        }
        assertEquals("PDF is locked", e.message)
    }
}
