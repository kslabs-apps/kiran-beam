package com.ks.beam.core.live

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Covers every permanent vs transient classification case used by `AndroidSecretBox.unwrap`. */
class AndroidSecretBoxTest {
    @Test fun permanentErrorsMapToUnopenableStoreException() {
        val cases = listOf(
            classifyKeystoreUnwrapError(UnopenableStoreException("Not a wrapped secret")),
            classifyKeystoreUnwrapError(UnopenableStoreException("Device key is missing")),
            classifyKeystoreUnwrapError(AEADBadTagException("tag mismatch")),
            classifyKeystoreUnwrapError(InvalidKeyException("invalidated"), isInvalidatedKey = true),
        )
        for (mapped in cases) {
            assertTrue(mapped is UnopenableStoreException, "expected permanent UnopenableStoreException, got $mapped")
        }
    }

    @Test fun transientKeystoreAndProviderErrorsStayPlainIoException() {
        val transientErrors = listOf<Throwable>(
            InvalidKeyException("temporarily unavailable"),
            UnrecoverableKeyException("locked"),
            KeyStoreException("keystore daemon busy"),
            GeneralSecurityException("other security error"),
            ProviderException("HAL timeout"),
        )
        for (err in transientErrors) {
            val mapped = classifyKeystoreUnwrapError(err)
            assertFalse(mapped is UnopenableStoreException, "${err::class.simpleName} must be transient, got $mapped")
            assertEquals(IOException::class, mapped::class)
        }
    }

    @Test fun transientClassifiedErrorKeepsPairingFileWhilePermanentMovesItAside() {
        // Transient: file untouched, no .old created.
        val transientFile = File.createTempFile("ks-android-trans", ".enc").apply { writeBytes(ByteArray(40) { 5 }); deleteOnExit() }
        val transientBackup = File(transientFile.parentFile, "${transientFile.name}.old").also { it.delete() }
        val transientStore = LivePairingStore(transientFile, object : SecretBox {
            override fun wrap(plain: ByteArray) = plain
            override fun unwrap(sealed: ByteArray): ByteArray = throw classifyKeystoreUnwrapError(KeyStoreException("busy"))
        })
        assertTrue(runCatching { transientStore.ownPkcs8 { ByteArray(48) } }.isFailure)
        assertFalse(transientBackup.exists())
        assertEquals(40, transientFile.readBytes().size)

        // Permanent: moved aside to .old and fresh store created.
        val permFile = File.createTempFile("ks-android-perm", ".enc").apply { writeBytes(ByteArray(40) { 7 }); deleteOnExit() }
        val permBackup = File(permFile.parentFile, "${permFile.name}.old").also { it.delete(); it.deleteOnExit() }
        val permStore = LivePairingStore(permFile, object : SecretBox {
            override fun wrap(plain: ByteArray) = plain
            override fun unwrap(sealed: ByteArray): ByteArray = throw classifyKeystoreUnwrapError(AEADBadTagException("bad tag"))
        })
        assertTrue(permStore.ownPkcs8 { ByteArray(48) { 3 } }.isNotEmpty())
        assertTrue(permBackup.isFile)
    }
}
