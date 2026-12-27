package com.ks.beam.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.ks.beam.core.live.LivePairingStore
import com.ks.beam.core.live.SecretBox
import java.io.File
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android [SecretBox] matching KS-Suite's `AndroidKeystoreKeyWrapper`: seals live pairing secrets
 * with an export-proof AES-256-GCM key held inside `AndroidKeyStore`.
 */
object AndroidSecretBox {
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ALIAS = "ks_beam_live_pairing"
    private const val FORMAT: Byte = 1
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val AAD = "KSWRAP1ks-beam:live-pairing".toByteArray(Charsets.US_ASCII)

    fun openStore(context: Context): LivePairingStore =
        LivePairingStore(File(context.applicationContext.filesDir, "live-pairing.enc"), KeystoreBox())

    private class KeystoreBox : SecretBox {
        override fun wrap(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, deviceKey())
            cipher.updateAAD(AAD)
            val sealed = cipher.doFinal(plain)
            val iv = cipher.iv
            if (iv == null || iv.size != IV_BYTES) throw GeneralSecurityException("Unexpected Keystore IV")
            return ByteBuffer.allocate(1 + IV_BYTES + sealed.size).put(FORMAT).put(iv).put(sealed).array()
        }

        override fun unwrap(sealed: ByteArray): ByteArray {
            if (sealed.size < 1 + IV_BYTES + TAG_BITS / 8 || sealed[0] != FORMAT) {
                throw GeneralSecurityException("Not a wrapped secret")
            }
            val key = existingKey() ?: throw GeneralSecurityException("Device key is missing")
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, sealed, 1, IV_BYTES))
            cipher.updateAAD(AAD)
            return cipher.doFinal(sealed, 1 + IV_BYTES, sealed.size - 1 - IV_BYTES)
        }

        private fun existingKey(): SecretKey? {
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            return (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }

        @Synchronized
        private fun deviceKey(): SecretKey = existingKey() ?: run {
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(spec)
                generateKey()
            }
        }
    }
}
