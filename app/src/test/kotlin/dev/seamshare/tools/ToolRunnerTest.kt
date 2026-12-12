package dev.seamshare.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.seamshare.core.ItemBody
import dev.seamshare.core.ItemMeta
import dev.seamshare.core.Kind
import dev.seamshare.core.Tool
import dev.seamshare.stage.OutItem
import dev.seamshare.stage.OutgoingCache
import dev.seamshare.stage.releaseItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** The real runner for the one tool that needs no codec (Zip): output, provider URI, clean-up. */
@RunWith(RobolectricTestRunner::class)
class ToolRunnerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val runner = testRunner(context)
    private val toolsDir = File(context.cacheDir, "tools")

    @Before
    fun plentyOfRoom() {
        OutgoingCache.freeSpace = { Long.MAX_VALUE / 4 }
    }

    @After
    fun restore() {
        OutgoingCache.freeSpace = File::getUsableSpace
    }

    private fun item(name: String, bytes: ByteArray, open: () -> InputStream = { ByteArrayInputStream(bytes) }) =
        OutItem(ItemMeta(Kind.FILE, name, bytes.size.toLong(), "application/octet-stream"), ItemBody.Stream(open), null, null)

    private fun leftovers(): List<File> = toolsDir.listFiles()?.toList().orEmpty()

    @Test
    fun zipWritesOneArchiveServedByTheFileProvider() = runBlocking {
        val progress = mutableListOf<Float>()
        val out = runner.run(Tool.ZIP, listOf(item("a.txt", "hello".toByteArray()), item("b.txt", ByteArray(70_000))), progress::add).single()
        val file = ((out.body as ItemBody.Stream).open as ToolFile).file
        assertEquals("files.zip", out.meta.name)
        assertEquals("application/zip", out.meta.mime)
        assertEquals(file.length(), out.meta.size)
        assertEquals(File(toolsDir, file.parentFile!!.name), file.parentFile)
        assertTrue(out.uri!!.startsWith("content://dev.seamshare.files/"))
        val names = ZipInputStream(ToolFile(file)()).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        assertEquals(listOf("a.txt", "b.txt"), names)
        assertEquals(1f, progress.last())
        progress.zipWithNext().forEach { (a, b) -> assertTrue(b >= a) }
        releaseItems(listOf(out))
        assertFalse(file.parentFile!!.exists())
    }

    @Test
    fun aFailureLeavesNoOutputAndSaysCouldntZip() = runBlocking {
        val before = leftovers().toSet()
        val e = assertThrows(ToolFailed::class.java) {
            runBlocking { runner.run(Tool.ZIP, listOf(item("a.txt", ByteArray(10)), item("b.txt", ByteArray(10)) { throw IOException("gone") }), {}) }
        }
        assertEquals("Couldn't zip", e.message)
        assertEquals(before, leftovers().toSet())
    }

    @Test
    fun cancellingDeletesTheOutput() = runBlocking {
        val before = leftovers().toSet()
        val reading = CountDownLatch(1)
        val endless = object : InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reading.countDown()
                return len // never ends
            }
        }
        val job = async(Dispatchers.Default) { runner.run(Tool.ZIP, listOf(item("big.bin", ByteArray(1)) { endless }), {}) }
        assertTrue(reading.await(5, TimeUnit.SECONDS))
        job.cancel()
        assertThrows(CancellationException::class.java) { runBlocking { withTimeout(5_000) { job.await() } } }
        assertEquals(before, leftovers().toSet())
    }

    @Test
    fun aCancellationLandingAsTheResultComesBackDeletesIt() = runBlocking {
        val before = leftovers().toSet()
        val liveBefore = ToolOutputs.live()
        // Declared bigger than it is, so the zip's own progress stays below 1: the 1 reported at
        // the very end, after the last cancellation check, is where the run is cancelled.
        val small = OutItem(ItemMeta(Kind.FILE, "a.txt", 1_000, "text/plain"), ItemBody.Stream { ByteArrayInputStream(ByteArray(10)) }, null, null)
        lateinit var outer: Job
        var handedOver = false
        outer = launch(Dispatchers.Default) {
            runner.run(Tool.ZIP, listOf(small)) { p -> if (p >= 1f) outer.cancel() }
            handedOver = true
        }
        outer.join()
        assertTrue(outer.isCancelled)
        assertFalse(handedOver)
        assertEquals(before, leftovers().toSet()) // the finished archive went with its folder
        assertEquals(liveBefore, ToolOutputs.live())
    }

    /** Reads [input] to its end; the number of bytes read. */
    private fun drain(input: InputStream): Long = input.use { s ->
        val buffer = ByteArray(16)
        var total = 0L
        var n = s.read(buffer)
        while (n >= 0) {
            total += n
            n = s.read(buffer)
        }
        total
    }

    @Test
    fun readsAreCappedWhateverSizeWasDeclared() {
        assertThrows(InputTooBigException::class.java) { drain(CappedInputStream(ByteArrayInputStream(ByteArray(100)), 50, null)) }
        val budget = ReadBudget(150)
        assertEquals(100L, drain(CappedInputStream(ByteArrayInputStream(ByteArray(100)), 100, budget))) // up to the cap is fine
        // The run's budget is shared: the second input goes past it.
        assertThrows(InputTooBigException::class.java) { drain(CappedInputStream(ByteArrayInputStream(ByteArray(100)), 100, budget)) }
    }

    @Test
    fun aStackOverflowInPdfBoxIsTheToolsFailure() {
        val e = assertThrows(ToolFailed::class.java) { pdfBox(Tool.MERGE_PDF) { throw StackOverflowError() } }
        assertEquals("Couldn't merge pdf", e.message)
    }

    @Test
    fun aCertificateLockedPdfSaysItIsLocked() {
        val linkage = assertThrows(ToolFailed::class.java) { pdfBox(Tool.SHRINK_PDF) { throw NoClassDefFoundError("org/bouncycastle/cms/CMSException") } }
        assertEquals("PDF is locked", linkage.message)
        val handler = assertThrows(ToolFailed::class.java) {
            pdfBox(Tool.MERGE_PDF) { throw java.io.IOException("No security handler for filter Adobe.PubSec") }
        }
        assertEquals("PDF is locked", handler.message)
        // Any other I/O failure is not called locked.
        assertThrows(java.io.IOException::class.java) { pdfBox(Tool.MERGE_PDF) { throw java.io.IOException("Error: End-of-File") } }
        assertFalse(isLockedPdfFailure(java.io.IOException("Missing root object")))
    }

    @Test
    fun onlyFoldersInTheToolsRootAreRunFolders() {
        testRunner(context) // sets the root
        val elsewhere = File(context.cacheDir, "other/tools/run").apply { mkdirs() }
        val file = File(elsewhere, "a.txt").apply { writeText("x") }
        ToolOutputs.release(file)
        assertFalse(file.exists())
        assertTrue(elsewhere.exists()) // a folder merely named `tools` is not the tools root
        elsewhere.parentFile!!.parentFile!!.deleteRecursively()
    }

    @Test
    fun aResultInUseSurvivesClearOld() = runBlocking {
        val out = runner.run(Tool.ZIP, listOf(item("a.txt", ByteArray(3))), {}).single()
        val dir = ((out.body as ItemBody.Stream).open as ToolFile).file.parentFile!!
        dir.setLastModified(System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000)
        runner.clearOld()
        assertTrue(dir.exists())
        releaseItems(listOf(out))
        assertFalse(dir.exists())
    }
}

/**
 * A runner whose result URIs are made as the FileProvider makes them (`cache-path name="tools"`):
 * unit tests have no merged manifest, so the provider's paths cannot be read here.
 */
internal fun testRunner(context: Context) = ToolRunner(context, System::currentTimeMillis) { _, f ->
    android.net.Uri.parse("content://$FILES_AUTHORITY/tools/${f.parentFile!!.name}/${android.net.Uri.encode(f.name)}")
}
