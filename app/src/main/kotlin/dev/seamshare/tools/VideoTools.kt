package dev.seamshare.tools

import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import dev.seamshare.core.Tool
import dev.seamshare.core.outputName
import dev.seamshare.core.uniqueFileNames
import dev.seamshare.stage.OutItem
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min

/** `Compress video` brings the short side down to this, never up. */
internal const val VIDEO_SHORT_SIDE = 720

/** The short side to scale a [w]×[h] video to, or null to keep its size (it is already that small). */
internal fun videoShortSideTarget(w: Int, h: Int): Int? = VIDEO_SHORT_SIDE.takeIf { min(w, h) > VIDEO_SHORT_SIDE }

/** How often the transformer's progress (and the free space) is read. */
private const val POLL_MS = 250L

/** How long clean-up waits for a cancelled transformer to stop. */
private const val STOP_WAIT_MS = 5_000L

/**
 * `Compress video`: Media3 [Transformer] to H.264 + AAC in MP4; HDR input is tone-mapped to SDR
 * (OpenGL, API 29+). A video the result is not smaller than stays as it was.
 */
@OptIn(UnstableApi::class)
internal object VideoTools {
    suspend fun compress(work: ToolWork, items: List<OutItem>): List<OutItem> {
        val names = uniqueFileNames(items.map { outputName(Tool.COMPRESS_VIDEO, listOf(it.meta.name)) })
        return items.mapIndexed { i, item ->
            work.job.ensureActive()
            // Only the reserve must be free to start: the output is checked as it grows (and is
            // smaller than its input, or it is not kept), so a big video needs no room for a second copy up front.
            work.ensureRoom()
            work.progress.item(i, items.size)
            val input = work.contentUri(item) ?: Uri.fromFile(work.localFile(item))
            val (w, h) = dimensions(work, input) ?: throw failed(work.tool)
            val out = work.output(names[i])
            transform(work, input, out, videoShortSideTarget(w, h)) { f -> work.progress.item(i, items.size, f) }
            if (keepOutput(out.length(), item.meta.size)) {
                work.result(out, "video/mp4")
            } else {
                out.delete()
                item
            }
        }
    }

    private fun dimensions(work: ToolWork, uri: Uri): Pair<Int, Int>? =
        MediaMetadataRetriever().use { r ->
            r.setDataSource(work.app, uri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) w to h else null
        }

    /**
     * Exports [input] to [out]. The transformer is created, started, polled and cancelled on its
     * own Looper thread, as it requires; cancelling the coroutine cancels it there, and this
     * returns only after that thread has stopped (or [STOP_WAIT_MS] passed).
     */
    private suspend fun transform(work: ToolWork, input: Uri, out: File, shortSide: Int?, onProgress: (Float) -> Unit) {
        val thread = HandlerThread("seam-video").apply { start() }
        val handler = Handler(thread.looper)
        var transformer: Transformer? = null // touched only on [thread]
        try {
            suspendCancellableCoroutine { cont ->
                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        val t = transformer ?: return
                        if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress / 100f)
                        try {
                            work.ensureRoom()
                        } catch (e: IOException) {
                            t.cancel()
                            if (cont.isActive) cont.resumeWithException(e)
                            return
                        }
                        handler.postDelayed(this, POLL_MS)
                    }
                }
                handler.post {
                    try {
                        val t = Transformer.Builder(work.app)
                            .setLooper(thread.looper)
                            .setVideoMimeType(MimeTypes.VIDEO_H264)
                            .setAudioMimeType(MimeTypes.AUDIO_AAC)
                            .addListener(object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    handler.removeCallbacks(poll)
                                    if (cont.isActive) cont.resume(Unit)
                                }

                                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                    handler.removeCallbacks(poll)
                                    if (cont.isActive) cont.resumeWithException(exportException)
                                }
                            })
                            .build()
                        transformer = t
                        val effects = shortSide?.let { Effects(emptyList(), listOf(Presentation.createForShortSide(it))) } ?: Effects.EMPTY
                        val edited = EditedMediaItem.Builder(MediaItem.fromUri(input)).setEffects(effects).build()
                        // The tracks are inferred from the input, as start(EditedMediaItem) does; the newer
                        // factories name the track types, and a video without sound would then fail.
                        @Suppress("DEPRECATION")
                        val sequence = EditedMediaItemSequence.Builder(edited).build()
                        // HDR is tone-mapped to SDR (H.264 output); SDR input is unaffected. If it fails, onError says so.
                        val composition = Composition.Builder(sequence)
                            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                            .build()
                        t.start(composition, out.absolutePath)
                        handler.postDelayed(poll, POLL_MS)
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
                cont.invokeOnCancellation {
                    handler.post {
                        handler.removeCallbacks(poll)
                        transformer?.cancel()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                // Runs what is queued (a cancel) first; then the thread ends and the output is no longer written.
                thread.quitSafely()
                thread.join(STOP_WAIT_MS)
            }
        }
    }
}
