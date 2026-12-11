package dev.seamshare.data

import android.content.Context
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.Transaction
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.seamshare.core.Kind
import dev.seamshare.core.PeerStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

/** A trusted or blocked device; [secret] is null when blocked. */
@Entity(tableName = "peer")
data class PeerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val status: PeerStatus,
    val secret: ByteArray?,
)

/** One Shelf row. */
@Entity(tableName = "shelf")
data class ShelfEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long,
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

@Dao
interface PeerDao {
    @Query("SELECT * FROM peer WHERE id = :id")
    suspend fun get(id: String): PeerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(peer: PeerEntity)

    @Query("UPDATE peer SET name = :name WHERE id = :id")
    suspend fun rename(id: String, name: String)

    @Query("DELETE FROM peer WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT * FROM peer ORDER BY name, id")
    suspend fun all(): List<PeerEntity>

    @Query("SELECT * FROM peer ORDER BY name, id")
    fun observe(): Flow<List<PeerEntity>>
}

@Dao
interface ShelfDao {
    @Insert
    suspend fun insert(item: ShelfEntity): Long

    @Query("DELETE FROM shelf WHERE rowId NOT IN (SELECT rowId FROM shelf ORDER BY atMs DESC, rowId DESC LIMIT :keep)")
    suspend fun trimTo(keep: Int)

    /** Inserts [item] and drops everything beyond the newest [keep], atomically. */
    @Transaction
    suspend fun insertKeepingNewest(item: ShelfEntity, keep: Int): Long {
        val id = insert(item)
        trimTo(keep)
        return id
    }

    @Query("DELETE FROM shelf WHERE rowId = :rowId")
    suspend fun delete(rowId: Long)

    /**
     * The rows, newest first, each text cut to its first [SHELF_LIST_TEXT_CHARS] characters: a
     * text may be a megabyte, and the list needs only its first line. See [fullText].
     */
    @Query(
        "SELECT rowId, direction, peerId, peerName, kind, name, size, mime, substr(text, 1, $SHELF_LIST_TEXT_CHARS) AS text, " +
            "uri, state, atMs FROM shelf ORDER BY atMs DESC, rowId DESC",
    )
    fun observe(): Flow<List<ShelfEntity>>

    /** Row [rowId]'s whole text; null if it has none or the row is gone. */
    @Query("SELECT text FROM shelf WHERE rowId = :rowId")
    suspend fun fullText(rowId: Long): String?
}

/** How much of a text the Shelf list loads, in characters. */
const val SHELF_LIST_TEXT_CHARS = 4_096

@Database(entities = [PeerEntity::class, ShelfEntity::class], version = 1)
abstract class SeamDb : RoomDatabase() {
    abstract fun peers(): PeerDao
    abstract fun shelf(): ShelfDao
}

/**
 * The app's database. Cheap: nothing touches the disk until the first query, which runs on
 * [Dispatchers.IO] (Room resolves the name with `Context.getDatabasePath` when it opens the file).
 */
fun openSeamDb(context: Context): SeamDb =
    Room.databaseBuilder<SeamDb>(context.applicationContext, "seamshare.db")
        // The platform's SQLite: no native library to ship, and the one Robolectric runs in unit tests.
        .setDriver(AndroidSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
