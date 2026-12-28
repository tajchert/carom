package com.mtajchert.carom.app.feature.notifications.impl

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
            it.add("a")
            it.add("b|\nc")
            it.add("d")
            it.remove("d")
        }
        assertEquals(setOf("a", "b|\nc"), process(file) { it.all() })
        process(file) { it.retain(setOf("a")) }
        assertEquals(setOf("a"), process(file) { it.all() })
    }

    @Test
    fun `only the newest 500 keys are kept`() {
        val file = File(tmp.root, "filtered.preferences_pb")
        val kept = process(file) { keys ->
            repeat(501) { keys.add("k$it") }
            keys.all()
        }
        assertEquals((1..500).map { "k$it" }.toSet(), kept)
    }
}
