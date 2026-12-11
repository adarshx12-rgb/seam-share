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
import kotlinx.coroutines.async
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
