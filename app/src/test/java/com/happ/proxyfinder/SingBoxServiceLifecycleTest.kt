package com.happ.proxyfinder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SingBoxServiceLifecycleTest {
    @Test
    fun keepsNativeServiceAliveAcrossProbeReloads() {
        val events = mutableListOf<String>()
        val lifecycle = SingBoxServiceLifecycle(
            startOrReload = { config, _ -> events += "reload:$config" },
            closeService = { events += "close-service" },
            closeServer = { events += "close-server" }
        )

        lifecycle.startOrReload("proxy-one", Any())
        lifecycle.startOrReload("proxy-two", Any())

        assertEquals(listOf("reload:proxy-one", "reload:proxy-two"), events)
    }

    @Test
    fun closesNativeServiceAndCommandServerOnlyWhenEngineCloses() {
        val events = mutableListOf<String>()
        val lifecycle = SingBoxServiceLifecycle(
            startOrReload = { _, _ -> events += "reload" },
            closeService = { events += "close-service" },
            closeServer = { events += "close-server" }
        )

        lifecycle.startOrReload("proxy-one", Any())
        lifecycle.close()
        lifecycle.close()

        assertEquals(listOf("reload", "close-service", "close-server"), events)
    }

    @Test
    fun rejectsReloadAfterNativeServerHasBeenClosed() {
        val lifecycle = SingBoxServiceLifecycle({ _, _ -> }, {}, {})
        lifecycle.close()

        assertThrows(IllegalStateException::class.java) {
            lifecycle.startOrReload("proxy-after-close", Any())
        }
    }
}
