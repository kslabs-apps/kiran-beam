package com.ks.beam.core.live

import com.ks.beam.core.Renderer
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The pairing file is there, but its key is gone (a new phone with restored data, a deleted Keychain entry). */
class Review2Test {
    private class LostKey : SecretBox {
        override fun wrap(plain: ByteArray) = byteArrayOf(1) + plain
        override fun unwrap(sealed: ByteArray): ByteArray = throw GeneralSecurityException("key is gone")
    }

    private fun lost(): Pair<File, LivePairingStore> {
        val f = File.createTempFile("ks-review", ".enc")
        f.writeBytes(ByteArray(64) { 7 })
        f.deleteOnExit()
        File(f.parentFile, "${f.name}.old").deleteOnExit()
        return f to LivePairingStore(f, LostKey())
    }

    @Test fun pairingAgainIsPossibleWhenTheKeyIsGone() {
        val (f, store) = lost()
        assertTrue(store.ownPkcs8 { ByteArray(48) { 3 } }.isNotEmpty())
        assertTrue(File(f.parentFile, "${f.name}.old").isFile, "dead file should be moved aside once")
        assertTrue(f.isFile, "fresh file should be created")
    }

    /** The button "Start" calls this inside a coroutine without a catch: an exception here ends the app. */
    @Test fun startNeverThrowsWhenTheKeyIsGone() {
        val (_, store) = lost()
        val tv = Renderer(id = "uuid:x", name = "TV", location = "http://127.0.0.1:9/d.xml", manufacturer = "", model = "", avTransportUrl = "http://127.0.0.1:9/c", avTransportType = "x", pairPort = 9)
        val got = runCatching { KsSyncPairer(store).pair(tv, "123456", "Phone") }
        assertTrue(got.isSuccess, "pair threw ${got.exceptionOrNull()}")
    }

    /** A transient I/O error must still keep the original file and never move it to .old. */
    @Test fun transientIoErrorKeepsOriginalFileUntouched() {
        val f = File.createTempFile("ks-review-io", ".enc")
        val orig = ByteArray(64) { 9 }
        f.writeBytes(orig)
        f.deleteOnExit()
        val backup = File(f.parentFile, "${f.name}.old").also { it.delete() }
        val store = LivePairingStore(f, object : SecretBox {
            override fun wrap(plain: ByteArray) = plain
            override fun unwrap(sealed: ByteArray): ByteArray = throw IOException("store busy")
        })
        assertTrue(runCatching { store.ownPkcs8 { ByteArray(48) } }.isFailure)
        assertFalse(backup.exists(), "transient I/O error must not move file aside")
        assertEquals(orig.toList(), f.readBytes().toList())
    }
}
