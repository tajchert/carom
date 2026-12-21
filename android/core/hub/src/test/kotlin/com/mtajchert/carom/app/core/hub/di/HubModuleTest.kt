package com.mtajchert.carom.app.core.hub.di

import org.junit.Assert.assertEquals
import org.junit.Test

class HubModuleTest {
    @Test
    fun `the shared client does not ping, so pooled REST connections stay quiet`() {
        assertEquals(0, HubModule.providesOkHttpClient().pingIntervalMillis)
    }
}
