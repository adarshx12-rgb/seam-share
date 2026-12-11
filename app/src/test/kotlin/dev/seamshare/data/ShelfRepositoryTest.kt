package dev.seamshare.data

import dev.seamshare.core.Clock
import dev.seamshare.core.Kind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ShelfRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val db = inMemoryDb()
    private val repo = ShelfRepository(db, Clock { 1_000L })

    @After
    fun close() {
        db.close()
    }

    private fun item(atMs: Long = 0L, uri: String? = null) = ShelfItem(
        rowId = 0, direction = Direction.RECEIVED, peerId = "p1", peerName = "Pixel", kind = Kind.FILE,
        name = "a.bin", size = 3, mime = "application/octet-stream", text = null, uri = uri,
        state = ShelfState.OK, atMs = atMs,
    )

    private fun tempFile(): File = tmp.newFile("kept.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun keepsOnlyNewest50() = runBlocking {
        repeat(55) { repo.add(item(atMs = it.toLong())) }
        val all = repo.observe().first()
        assertEquals(50, all.size)
        assertEquals(54L, all.first().atMs)
        assertEquals(5L, all.last().atMs)
    }

    @Test
    fun deleteRemovesRowOnly() = runBlocking {
        val f = tempFile()
        val id = repo.add(item(uri = f.toURI().toString()))
        repo.delete(id)
        assertTrue(f.exists())
        assertTrue(repo.observe().first().isEmpty())
    }

    @Test
    fun addReturnsRowIdAndRoundTripsEveryField() = runBlocking {
        val sent = ShelfItem(
            rowId = 0, direction = Direction.SENT, peerId = "p2", peerName = "Galaxy", kind = Kind.LINK,
            name = "link", size = 19, mime = "text/plain", text = "https://example.com", uri = null,
            state = ShelfState.FAILED, atMs = 42L,
        )
        val id = repo.add(sent)
        assertEquals(listOf(sent.copy(rowId = id)), repo.observe().first())
    }

    @Test
    fun theListLoadsOnlyTheStartOfATextAndTheWholeTextComesByRowId() = runBlocking {
        val long = "\u00e9".repeat(SHELF_LIST_TEXT_CHARS) + "tail" // non-ASCII: the cut counts characters
        val id = repo.add(item().copy(kind = Kind.TEXT, name = "Text", mime = "text/plain", text = long))
        val listed = repo.observe().first().single()
        assertEquals(long.take(SHELF_LIST_TEXT_CHARS), listed.text)
        assertEquals(long, repo.fullText(id))
        assertEquals(null, repo.fullText(id + 1))
    }

    @Test
    fun deletingOneRowLeavesTheOthers() = runBlocking {
        val gone = repo.add(item(atMs = 1))
        val kept = repo.add(item(atMs = 2))
        repo.delete(gone)
        assertEquals(listOf(kept), repo.observe().first().map { it.rowId })
    }
}
