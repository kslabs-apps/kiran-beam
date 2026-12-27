package com.ks.beam.core.live

import com.ks.utility.sync.KsSyncNative
import java.io.File

/**
 * Loads `libks_sync` (`libks_sync.dylib` / `ks_sync.dll` / `libks_sync.so`) once from tests,
 * Compose Desktop's packaged resources folder, or Android's `jniLibs`.
 */
object LiveSyncNative {
    @Volatile private var attempted = false
    @Volatile private var ready = false

    fun isAvailable(): Boolean = ensureLoaded()

    fun ensureLoaded(): Boolean {
        if (ready) return true
        synchronized(this) {
            if (ready) return true
            if (attempted) return false
            attempted = true
            val candidates = buildList {
                System.getProperty("ks.sync.lib")?.takeIf { it.isNotBlank() }?.let(::add)
                val resDir = System.getProperty("compose.application.resources.dir")?.takeIf { it.isNotBlank() }
                if (resDir != null) {
                    val fileName = when {
                        System.getProperty("os.name").orEmpty().startsWith("Windows") -> "ks_sync.dll"
                        System.getProperty("os.name").orEmpty().startsWith("Mac") -> "libks_sync.dylib"
                        else -> "libks_sync.so"
                    }
                    add(File(resDir, fileName).path)
                }
            }
            for (path in candidates) {
                val f = File(path)
                if (f.isFile) {
                    val ok = runCatching { KsSyncNative.load(f.absolutePath) }.isSuccess
                    if (ok) {
                        ready = true
                        return true
                    }
                }
            }
            val ok = runCatching { KsSyncNative.loadDefault() }.isSuccess
            ready = ok
            return ok
        }
    }
}
