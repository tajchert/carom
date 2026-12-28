package com.mtajchert.carom.app.feature.notifications.impl

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keys whose latest state the listener saw and did not forward (paused, an app turned off, unlocked
 * with "only when locked"). Kept across process restarts, so the catch-up after a reconnect does
 * not send what the user chose not to forward. Only keys and post times are stored, never content.
 * Apps reuse keys, so the post time tells a skipped notification from a later one under its key.
 */
interface FilteredKeys {
    suspend fun add(key: String, postedAt: Long)

    suspend fun remove(key: String)

    /** Forgets every key not in [active]: what is gone from the shade cannot be caught up. */
    suspend fun retain(active: Set<String>)

    /** Post time of the skipped notification, by key. */
    suspend fun all(): Map<String, Long>

    suspend fun clear()
}

internal val filteredKeysCorruption = ReplaceFileCorruptionHandler { emptyPreferences() }

private val Context.filteredKeysDataStore by preferencesDataStore(
    name = "carom_filtered_keys",
    corruptionHandler = filteredKeysCorruption,
)

/**
 * Newest [MAX] keys, oldest first, as one JSON object of key to post time. It sits on the forwarding path, so a storage
 * failure is logged and reads as empty instead of stopping what would be sent.
 */
@Singleton
class DataStoreFilteredKeys internal constructor(
    private val store: DataStore<Preferences>,
    private val log: (String) -> Unit = { Log.i("Carom", it) },
) : FilteredKeys {
    @Inject constructor(@ApplicationContext context: Context) : this(context.filteredKeysDataStore)

    override suspend fun add(key: String, postedAt: Long) = update {
        if (it[key] == postedAt) it else (it - key + (key to postedAt)).entries.toList().takeLast(MAX).associate { e -> e.toPair() }
    }

    override suspend fun remove(key: String) = update { it - key }

    override suspend fun retain(active: Set<String>) = update { keys -> keys.filterKeys { it in active } }

    override suspend fun all(): Map<String, Long> = try {
        decode(store.data.first())
    } catch (e: IOException) {
        failed(e)
        emptyMap()
    }

    override suspend fun clear() = update { emptyMap() }

    /** An unchanged map writes nothing. */
    private suspend fun update(change: (Map<String, Long>) -> Map<String, Long>) {
        try {
            store.edit { prefs ->
                val old = decode(prefs)
                val new = change(old)
                if (new != old) prefs[KEYS] = Json.encodeToString(SERIALIZER, new)
            }
        } catch (e: IOException) {
            failed(e)
        }
    }

    private fun failed(e: IOException) = log("filtered_keys_failed ${e.javaClass.simpleName}")

    private fun decode(prefs: Preferences): Map<String, Long> = try {
        prefs[KEYS]?.let { Json.decodeFromString(SERIALIZER, it) }.orEmpty()
    } catch (_: SerializationException) {
        emptyMap()
    }

    private companion object {
        const val MAX = 500
        val KEYS = stringPreferencesKey("keys")
        val SERIALIZER = MapSerializer(String.serializer(), Long.serializer())
    }
}
