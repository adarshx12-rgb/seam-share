package dev.seamshare.data

import dev.seamshare.core.Clock
import dev.seamshare.core.Kind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class Direction { SENT, RECEIVED }

enum class ShelfState { OK, FAILED }

/** One item on the Shelf. [rowId] is assigned by [ShelfRepository.add]; pass 0 when adding. */
data class ShelfItem(
    val rowId: Long,
    val direction: Direction,
    val peerId: String,
    val peerName: String,
    val kind: Kind,
    val name: String,
    val size: Long,
    val mime: String,
    val text: String?,
    val uri: String?,
    val state: ShelfState,
    val atMs: Long,
)

/** The Shelf: the newest [MAX_ITEMS] items sent and received. */
class ShelfRepository(db: SeamDb, @Suppress("unused") private val clock: Clock) {
    private val dao = db.shelf()

    /** Stores [item] (its [ShelfItem.rowId] is ignored), then drops everything beyond the newest [MAX_ITEMS]. Returns the new row id. */
    suspend fun add(item: ShelfItem): Long = dao.insertKeepingNewest(item.toEntity(), MAX_ITEMS)

    /** Removes the row only; a saved file at its uri is left alone. */
    suspend fun delete(rowId: Long) = dao.delete(rowId)

    /**
     * Newest first, for the list: each [ShelfItem.text] is only its first [SHELF_LIST_TEXT_CHARS]
     * characters. Copying or sending one again takes the whole text from [fullText].
     */
    fun observe(): Flow<List<ShelfItem>> = dao.observe().map { list -> list.map { it.toItem() } }

    /** Row [rowId]'s whole text; null if it has none or the row is gone. */
    suspend fun fullText(rowId: Long): String? = dao.fullText(rowId)

    private fun ShelfItem.toEntity() =
        ShelfEntity(0, direction, peerId, peerName, kind, name, size, mime, text, uri, state, atMs)

    private fun ShelfEntity.toItem() =
        ShelfItem(rowId, direction, peerId, peerName, kind, name, size, mime, text, uri, state, atMs)

    companion object {
        const val MAX_ITEMS = 50
    }
}
