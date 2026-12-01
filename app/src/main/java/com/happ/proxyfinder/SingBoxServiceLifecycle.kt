package com.happ.proxyfinder

import java.io.Closeable

/**
 * Owns one native CommandServer for the lifetime of the probe engine.
 * A new proxy configuration is loaded with startOrReloadService; the native
 * service is stopped only when the owning engine is closed.
 */
internal class SingBoxServiceLifecycle(
    private val startOrReload: (String, Any) -> Unit,
    private val closeService: () -> Unit,
    private val closeServer: () -> Unit
) : Closeable {
    private var closed = false

    @Synchronized
    fun startOrReload(config: String, options: Any) {
        check(!closed) { "sing-box command server is already closed" }
        startOrReload.invoke(config, options)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            closeService.invoke()
        } finally {
            closeServer.invoke()
        }
    }
}
