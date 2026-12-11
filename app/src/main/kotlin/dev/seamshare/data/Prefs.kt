package dev.seamshare.data

import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.seamshare.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.UUID

/**
 * Where the orb rests: on the right or left edge. [yFraction] is the orb window's top edge as a
 * fraction of its vertical travel range: 0 with the window just below the status bar, 1 with its
 * bottom just above the navigation bar (see `orbY` in the overlay package).
 */
data class OrbPosition(val onRight: Boolean, val yFraction: Float)

/**
 * One DataStore per process, as DataStore requires. A corrupt file is replaced with empty
 * preferences (a new device id and default settings) rather than failing every read.
 */
private val Context.seamPrefs: DataStore<Preferences> by preferencesDataStore(
    name = "seamshare",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** App settings, stored with DataStore. */
class Prefs(context: Context) {
    private val store = context.applicationContext.seamPrefs

    /**
     * This phone's random id, created on first read and never changed. The first read in a
     * process does disk I/O: do it off the main thread (debug builds fail fast if it is not).
     */
    val deviceId: String by lazy {
        check(!BuildConfig.DEBUG || !Looper.getMainLooper().isCurrentThread) { "deviceId read on the main thread" }
        runBlocking {
            store.data.first()[KEY_ID] ?: store.edit { p -> if (p[KEY_ID] == null) p[KEY_ID] = UUID.randomUUID().toString() }[KEY_ID]!!
        }
    }

    /** Shown to other phones; defaults to the phone model. Always a valid wire name (see [cleanDeviceName]). */
    val deviceName: Flow<String> = values { cleanDeviceName(it[KEY_NAME] ?: "") }

    /** The master switch; false until the user turns SeamShare on in onboarding. */
    val enabled: Flow<Boolean> = values { it[KEY_ENABLED] ?: false }

    val visibleToNew: Flow<Boolean> = values { it[KEY_VISIBLE] ?: true }

    val orbPosition: Flow<OrbPosition> = values { OrbPosition(it[KEY_ORB_RIGHT] ?: true, it[KEY_ORB_Y] ?: 0.5f) }

    /** Stores [s] cleaned up by [cleanDeviceName]; a blank name goes back to the phone model. */
    suspend fun setDeviceName(s: String) {
        val clean = cleanDeviceName(s)
        store.edit { if (clean == defaultDeviceName()) it.remove(KEY_NAME) else it[KEY_NAME] = clean }
    }

    suspend fun setEnabled(b: Boolean) {
        store.edit { it[KEY_ENABLED] = b }
    }

    suspend fun setVisibleToNew(b: Boolean) {
        store.edit { it[KEY_VISIBLE] = b }
    }

    suspend fun setOrbPosition(p: OrbPosition) {
        store.edit {
            it[KEY_ORB_RIGHT] = p.onRight
            it[KEY_ORB_Y] = p.yFraction.coerceIn(0f, 1f)
        }
    }

    /** A read error (other than corruption, handled above) shows the defaults instead of failing the flow. */
    private fun <T> values(read: (Preferences) -> T): Flow<T> =
        store.data
            .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
            .map(read)
            .distinctUntilChanged()

    private companion object {
        val KEY_ID = stringPreferencesKey("device_id")
        val KEY_NAME = stringPreferencesKey("device_name")
        val KEY_ENABLED = booleanPreferencesKey("enabled")
        val KEY_VISIBLE = booleanPreferencesKey("visible_to_new")
        val KEY_ORB_RIGHT = booleanPreferencesKey("orb_on_right")
        val KEY_ORB_Y = floatPreferencesKey("orb_y_fraction")
    }
}

/** Longest device name, in chars; other phones refuse longer names. */
const val MAX_DEVICE_NAME = 64

/**
 * A name other phones accept: line breaks and other control characters become spaces, the result
 * is trimmed and cut to [MAX_DEVICE_NAME] chars (never inside a surrogate pair); blank gives the
 * phone model.
 */
fun cleanDeviceName(raw: String): String {
    val spaced = raw.map { if (Character.isISOControl(it)) ' ' else it }.joinToString("").trim()
    val cut = if (spaced.length <= MAX_DEVICE_NAME) spaced else {
        val end = if (Character.isHighSurrogate(spaced[MAX_DEVICE_NAME - 1])) MAX_DEVICE_NAME - 1 else MAX_DEVICE_NAME
        spaced.substring(0, end).trimEnd()
    }
    return cut.ifBlank { defaultDeviceName() }
}

private fun defaultDeviceName(): String {
    val model = (Build.MODEL ?: "").map { if (Character.isISOControl(it)) ' ' else it }.joinToString("").trim()
    return model.take(MAX_DEVICE_NAME).ifBlank { "Android phone" }
}
