package com.mtajchert.carom.app.feature.notifications.impl

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keys whose latest state the listener saw and did not forward (paused, an app turned off, unlocked
 * with "only when locked"). Outlives one listener connection, so the catch-up after a reconnect does
 * not send what the user chose not to forward. In memory only, newest [MAX] kept.
 */
@Singleton
class FilteredKeys @Inject constructor() {
    private val keys = LinkedHashSet<String>()

    @Synchronized
    fun add(key: String) {
        keys.remove(key)
        keys.add(key)
        if (keys.size > MAX) keys.remove(keys.first())
    }

    @Synchronized
    fun remove(key: String) {
        keys.remove(key)
    }

    @Synchronized
    fun all(): Set<String> = keys.toSet()

    private companion object {
        const val MAX = 500
    }
}
