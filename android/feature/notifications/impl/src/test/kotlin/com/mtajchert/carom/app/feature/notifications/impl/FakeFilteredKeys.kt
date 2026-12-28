package com.mtajchert.carom.app.feature.notifications.impl

/** In-memory [FilteredKeys]; share one instance between forwarders to model a listener reconnect. */
class FakeFilteredKeys : FilteredKeys {
    private val keys = linkedSetOf<String>()

    override suspend fun add(key: String) {
        keys += key
    }

    override suspend fun remove(key: String) {
        keys -= key
    }

    override suspend fun retain(active: Set<String>) {
        keys.retainAll(active)
    }

    override suspend fun all(): Set<String> = keys.toSet()

    override suspend fun clear() = keys.clear()
}
