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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keys whose latest state the listener saw and did not forward (paused, an app turned off, unlocked
 * with "only when locked"). Kept across process restarts, so the catch-up after a reconnect does
 * not send what the user chose not to forward. Only keys are stored, never content.
 */
interface FilteredKeys {
    suspend fun add(key: String)

    suspend fun remove(key: String)

    /** Forgets every key not in [active]: what is gone from the shade cannot be caught up. */
    suspend fun retain(active: Set<String>)

    suspend fun all(): Set<String>

    suspend fun clear()
}

internal val filteredKeysCorruption = ReplaceFileCorruptionHandler { emptyPreferences() }

private val Context.filteredKeysDataStore by preferencesDataStore(
    name = "carom_filtered_keys",
    corruptionHandler = filteredKeysCorruption,
)

/**
 * Newest [MAX] keys, oldest first, as one JSON list. It sits on the forwarding path, so a storage
 * failure is logged and reads as empty instead of stopping what would be sent.
 */
@Singleton
class DataStoreFilteredKeys internal constructor(
    private val store: DataStore<Preferences>,
    private val log: (String) -> Unit = { Log.i("Carom", it) },
) : FilteredKeys {
    @Inject constructor(@ApplicationContext context: Context) : this(context.filteredKeysDataStore)

    override suspend fun add(key: String) = update { if (key in it) it else (it + key).takeLast(MAX) }

    override suspend fun remove(key: String) = update { it - key }

    override suspend fun retain(active: Set<String>) = update { keys -> keys.filter { it in active } }

    override suspend fun all(): Set<String> = try {
        decode(store.data.first()).toSet()
    } catch (e: IOException) {
        failed(e)
        emptySet()
    }

    override suspend fun clear() = update { emptyList() }

    /** An unchanged list writes nothing. */
    private suspend fun update(change: (List<String>) -> List<String>) {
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

    private fun decode(prefs: Preferences): List<String> =
        prefs[KEYS]?.let { Json.decodeFromString(SERIALIZER, it) }.orEmpty()

    private companion object {
        const val MAX = 500
        val KEYS = stringPreferencesKey("keys")
        val SERIALIZER = ListSerializer(String.serializer())
    }
}
