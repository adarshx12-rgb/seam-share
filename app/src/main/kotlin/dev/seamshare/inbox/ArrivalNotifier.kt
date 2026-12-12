package dev.seamshare.inbox

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.webkit.MimeTypeMap
import dev.seamshare.R
import dev.seamshare.core.Kind
import dev.seamshare.data.Direction
import dev.seamshare.data.ShelfItem
import dev.seamshare.data.ShelfState
import dev.seamshare.overlay.NOT_COPIED
import dev.seamshare.overlay.arrivalCaption
import dev.seamshare.stage.StageActivity
import dev.seamshare.ui.displayName
import dev.seamshare.ui.displayText
import java.util.Locale

/**
 * Notifies about received items while nobody is looking at the phone: one notification per item,
 * on the `seamshare_arrivals` channel. Safe to call from any thread.
 */
class ArrivalNotifier(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(NotificationManager::class.java)

    /** True when the screen is off or the keyguard is up: then nobody sees an on-screen hint. */
    fun phoneIsAway(): Boolean = phoneIsAway(context)

    /**
     * Posts a notification for [item]; does nothing without the notification permission. Never
     * throws. A text or link the clipboard did not take ([copied] false) says [NOT_COPIED].
     */
    fun show(item: ShelfItem, copied: Boolean = true) {
        if (!canNotify()) return
        try {
            post(item, copied)
        } catch (e: RuntimeException) { // e.g. SecurityException: the permission was revoked a moment ago
            Log.w(TAG, "cannot notify", e)
        }
    }

    private fun post(item: ShelfItem, copied: Boolean) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Received items", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val id = notificationId(item.rowId)
        // Links and files open; plain text (and anything else) opens the Stage's Shelf.
        val tap = openIntentFor(item) ?: StageActivity.intent(context, openShelf = true)
        val pending = PendingIntent.getActivity(
            context, id, tap, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = "From ${displayName(item.peerName)}"
        // On a locked screen only the sender shows: never the received text or the file name.
        val public = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seam)
            .setContentTitle(title)
            .setWhen(item.atMs)
            .setShowWhen(true)
            .build()
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seam)
            .setContentTitle(title)
            .setContentText(summary(item))
            .apply { if (!copied && (item.kind == Kind.TEXT || item.kind == Kind.LINK)) setSubText(arrivalCaption(false)) }
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setWhen(item.atMs)
            .setShowWhen(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .build()
        manager.notify(id, notification)
    }

    private fun canNotify(): Boolean =
        manager.areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private companion object {
        const val CHANNEL_ID = "seamshare_arrivals"
        const val TAG = "SeamArrival"

        /** Above the service's own notification id; distinct per Shelf row. */
        const val FIRST_ID = 1000

        /** Longest notification text taken from a received text, in chars. */
        const val MAX_SUMMARY = 200

        fun notificationId(rowId: Long): Int = FIRST_ID + (rowId % (Int.MAX_VALUE - FIRST_ID)).toInt()

        /** The text's first line, the link, or the file name: peer-supplied, so made safe to show ([displayText]). */
        fun summary(item: ShelfItem): String = when (item.kind) {
            Kind.TEXT -> displayText(item.text.orEmpty().take(MAX_SUMMARY + 1).lineSequence().first()).cut(MAX_SUMMARY)
            Kind.LINK -> displayText(item.text.orEmpty().trim().take(MAX_SUMMARY + 1)).cut(MAX_SUMMARY)
            else -> displayText(item.name)
        }

        /** At most [max] chars, never splitting a surrogate pair. */
        fun String.cut(max: Int): String {
            if (length <= max) return this
            val end = if (Character.isHighSurrogate(this[max - 1])) max - 1 else max
            return substring(0, end) + "…"
        }
    }
}

/** True when the screen is off or the keyguard is up: then nobody sees an on-screen window. */
fun phoneIsAway(context: Context): Boolean =
    !context.getSystemService(PowerManager::class.java).isInteractive ||
        context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

/**
 * What opening [item] does: links (http and https only) open in a browser, saved files open in
 * a viewer for their type with a read grant, and anything else (plain text, a failed item) gives null.
 * The type of a received file is never the sender's word for it: see [openType].
 */
fun openIntentFor(item: ShelfItem): Intent? {
    if (item.state != ShelfState.OK) return null
    return when (item.kind) {
        Kind.TEXT -> null
        Kind.LINK -> {
            val uri = webUriOf(item.text) ?: return null
            Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        Kind.IMAGE, Kind.VIDEO, Kind.FILE -> {
            val uri = item.uri?.let(Uri::parse)?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: return null
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, openType(item))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}

/**
 * [text] (trimmed) as a web address: an `http` or `https` URI with a host, else null. Received
 * links are peer-supplied, so this is the only shape ever opened or attached to a clip as a URI.
 */
fun webUriOf(text: String?): Uri? {
    val uri = text?.trim()?.takeIf { it.isNotEmpty() }?.let(Uri::parse) ?: return null
    val web = uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty()
    return uri.takeIf { web }
}

/**
 * The type a file is opened as. A received file's stored type came from the sender, who could
 * label anything as anything to pick the app that opens it; so it is the type of the name
 * MediaStore saved it under (MediaStore keeps a saved file's extension in line with its type),
 * or `application/octet-stream` when that says nothing. A sent file keeps the type its own
 * provider gave.
 */
internal fun openType(item: ShelfItem, guess: (String) -> String? = ::typeFromExtension): String {
    if (item.direction == Direction.SENT) return item.mime
    val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return ext.takeIf { it.isNotEmpty() }?.let(guess) ?: "application/octet-stream"
}

private fun typeFromExtension(ext: String): String? = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
