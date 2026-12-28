package com.mtajchert.carom.app.feature.notifications.impl

/** In-memory [FilteredKeys]; share one instance between forwarders to model a listener reconnect. */
class FakeFilteredKeys : FilteredKeys {
    private val keys = linkedMapOf<String, Long>()

    override suspend fun add(key: String, postedAt: Long) {
        keys[key] = postedAt
    }

    override suspend fun remove(key: String) {
        keys -= key
    }

    override suspend fun retain(active: Set<String>) {
        keys.keys.retainAll(active)
    }

    override suspend fun all(): Map<String, Long> = keys.toMap()

    override suspend fun clear() = keys.clear()
}
