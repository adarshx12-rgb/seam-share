package dev.seamshare.core

import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class InMemoryTrustStore : TrustStore {
    private val peers = LinkedHashMap<String, Peer>()

    @Synchronized override fun get(id: String): Peer? = peers[id]

    @Synchronized override fun trust(id: String, name: String, secret: ByteArray) {
        peers[id] = Peer(id, name, PeerStatus.TRUSTED, secret)
    }

    @Synchronized override fun block(id: String, name: String) {
        peers[id] = Peer(id, name, PeerStatus.BLOCKED, null)
    }

    @Synchronized override fun rename(id: String, name: String) {
        peers[id]?.let { peers[id] = it.copy(name = name) }
    }

    @Synchronized override fun forget(id: String) {
        peers.remove(id)
    }

    @Synchronized override fun all(): List<Peer> = peers.values.toList()
}

class FakeClock(@Volatile var now: Long = 0L) : Clock {
    override fun nowMs(): Long = now
}

/** Answers every prompt with [answer] (null = timed out) and counts the prompts. */
class ScriptedPrompter(@Volatile var answer: PairDecision?) : PairPrompter {
    private val asks = AtomicInteger()
    val askCount: Int get() = asks.get()

    override suspend fun ask(from: PeerInfo): PairDecision? {
        asks.incrementAndGet()
        return answer
    }
}

/**
 * Records what it receives. Files are written into [dir]. [senders] and [metas] hold one entry per
 * [text] or [openFile] call, in call order. Set [failWrites] to make sink writes throw [IOException].
 */
class RecordingInbox(private val dir: File) : Inbox {
    val texts: MutableList<String> = CopyOnWriteArrayList()
    val senders: MutableList<PeerInfo> = CopyOnWriteArrayList()
    val metas: MutableList<ItemMeta> = CopyOnWriteArrayList()
    val committed: MutableList<File> = CopyOnWriteArrayList()
    private val abortCount = AtomicInteger()
    private val failCount = AtomicInteger()
    val aborted: Int get() = abortCount.get()
    val failedCount: Int get() = failCount.get()

    @Volatile var failWrites = false

    override suspend fun text(from: PeerInfo, meta: ItemMeta, text: String) {
        senders += from
        metas += meta
        texts += text
    }

    override fun openFile(from: PeerInfo, meta: ItemMeta): FileSink {
        senders += from
        metas += meta
        val file = File.createTempFile("recv-", ".bin", dir)
        val stream = FileOutputStream(file)
        return object : FileSink {
            override val out: OutputStream = object : FilterOutputStream(stream) {
                override fun write(b: Int) {
                    check(); out.write(b)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    check(); out.write(b, off, len)
                }

                private fun check() {
                    if (failWrites) throw IOException("No space left on device")
                }
            }

            override fun commit(): String {
                stream.close()
                committed += file
                return file.toURI().toString()
            }

            override fun abort() {
                stream.close()
                file.delete()
                abortCount.incrementAndGet()
            }
        }
    }

    override fun failed(from: PeerInfo, meta: ItemMeta) {
        failCount.incrementAndGet()
    }
}
