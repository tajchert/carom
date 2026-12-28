package com.mtajchert.carom.app.feature.notifications.impl

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DataStoreFilteredKeysTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** One "process": its DataStore is closed when [block] returns. */
    private fun <T> process(file: File, block: suspend (FilteredKeys) -> T): T = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        try {
            block(DataStoreFilteredKeys(PreferenceDataStoreFactory.create(scope = scope) { file }))
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `keys outlive the process until removed`() {
        val file = File(tmp.root, "filtered.preferences_pb")
        process(file) {
            it.add("a", 1)
            it.add("b|\nc", 2)
            it.add("d", 3)
            it.remove("d")
        }
        assertEquals(mapOf("a" to 1L, "b|\nc" to 2L), process(file) { it.all() })
        process(file) { it.retain(setOf("a")) }
        assertEquals(mapOf("a" to 1L), process(file) { it.all() })
    }

    @Test
    fun `an unreadable store reads as empty and ignores writes`() = runBlocking {
        val broken = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw IOException("read") }

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("write")
        }
        val logged = mutableListOf<String>()
        val keys = DataStoreFilteredKeys(broken) { logged += it }

        keys.add("a", 1)
        keys.remove("a")
        keys.retain(emptySet())
        keys.clear()

        assertEquals(emptyMap<String, Long>(), keys.all())
        assertEquals(5, logged.size)
    }

    @Test
    fun `a corrupt file is replaced`() = runBlocking {
        val file = File(tmp.root, "filtered.preferences_pb").apply { writeText("not a preferences file") }
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(corruptionHandler = filteredKeysCorruption, scope = scope) { file }
            val keys = DataStoreFilteredKeys(store) { throw AssertionError(it) }
            keys.add("a", 1)
            assertEquals(mapOf("a" to 1L), keys.all())
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun `only the newest 500 keys are kept`() {
        val file = File(tmp.root, "filtered.preferences_pb")
        val kept = process(file) { keys ->
            repeat(501) { keys.add("k$it", 1) }
            keys.all().keys
        }
        assertEquals((1..500).map { "k$it" }.toSet(), kept)
    }
}
