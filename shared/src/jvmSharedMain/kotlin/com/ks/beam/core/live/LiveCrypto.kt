package com.ks.beam.core.live

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The two AES-128 keys of one connection, one for each direction. */
class LiveKeys(val toTv: ByteArray, val toSender: ByteArray)

/** Turns what the two devices share, and the random bytes both sent, into the keys of one connection. */
interface LivePairing {
    fun keys(senderNonce: ByteArray, tvNonce: ByteArray): LiveKeys

    /** Compares pairing secret bytes in constant time so a paired device can replace its own stale session. */
    fun sameKeyAs(other: LivePairing): Boolean = false
}

/**
 * Safe pairing derived from the shared 32-byte `tokenHash(token)` established once via `ks-sync`
 * J-PAKE pairing (specs/live.md, section 2) and both connection nonces.
 */
class PairedLivePairing(secret: ByteArray) : LivePairing {
    private val secret: ByteArray = secret.copyOf()

    init {
        require(this.secret.size == 32) { "paired secret must be 32 bytes" }
    }

    override fun keys(senderNonce: ByteArray, tvNonce: ByteArray): LiveKeys {
        val seed = hmac(secret, "ks-beam live paired 1".toByteArray() + senderNonce + tvNonce)
        return LiveKeys(
            toTv = hmac(seed, "ks-beam live 1 sender to tv".toByteArray()).copyOf(KEY_BYTES),
            toSender = hmac(seed, "ks-beam live 1 tv to sender".toByteArray()).copyOf(KEY_BYTES),
        )
    }

    override fun sameKeyAs(other: LivePairing): Boolean =
        other is PairedLivePairing && MessageDigest.isEqual(secret, other.secret)

    private companion object {
        const val KEY_BYTES = 16
    }
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

/**
 * DEV ONLY, for the trial of specs/live.md: the keys come from the 6-digit code on the TV and the two
 * nonces alone. Someone who records the connection can try all million codes at leisure, so this is
 * no protection for real use. ks-sync's pairing (J-PAKE) replaces it before any release. [create]
 * gives nothing in a build without `-PksVariant=dev`, and Gradle refuses release tasks with that switch.
 */
class DevOnlyCodePairing internal constructor(private val code: String) : LivePairing {
    override fun keys(senderNonce: ByteArray, tvNonce: ByteArray): LiveKeys {
        val seed = hmac(senderNonce + tvNonce, "ks-beam live dev code $code".toByteArray())
        return LiveKeys(
            toTv = hmac(seed, "ks-beam live 1 sender to tv".toByteArray()).copyOf(KEY_BYTES),
            toSender = hmac(seed, "ks-beam live 1 tv to sender".toByteArray()).copyOf(KEY_BYTES),
        )
    }

    override fun sameKeyAs(other: LivePairing): Boolean =
        other is DevOnlyCodePairing &&
            MessageDigest.isEqual(code.toByteArray(Charsets.UTF_8), other.code.toByteArray(Charsets.UTF_8))

    companion object {
        /** False in every release build. */
        val allowed: Boolean get() = LiveBuild.DEV_ONLY_CODE_PAIRING

        fun create(code: String): LivePairing? = if (allowed) DevOnlyCodePairing(code) else null

        fun newCode(): String = "%06d".format(java.util.Locale.ROOT, SecureRandom().nextInt(1_000_000))

        private const val KEY_BYTES = 16
    }
}

/** A message that was changed, repeated, left out, or sealed with another key; or one that breaks the format. */
internal class LiveBrokenException(message: String) : IOException(message)

/**
 * One direction of a connection: AES-128-GCM with the message number as nonce. The number is never
 * sent: a repeated, missing or moved message no longer fits its place and fails, as a changed one
 * does. The key lives for one connection only, so no nonce is ever used twice with it.
 */
internal class LiveSeal(key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var number = 0L

    /** Advances past message 0 when a trial open already authenticated the START frame. */
    fun skipFirst() {
        check(number == 0L)
        number = 1L
    }

    private fun next(mode: Int) {
        check(number < Long.MAX_VALUE)
        val nonce = ByteArray(12)
        putLong(nonce, 4, number++)
        cipher.init(mode, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
    }

    /** `length (4) | sealed (type (1) | parts) | tag (16)`; the length is authenticated too. */
    fun seal(type: Int, vararg parts: ByteArray): ByteArray {
        val sealed = 1 + parts.sumOf { it.size } + TAG_BYTES
        require(sealed <= LiveWire.MAX_TO_TV) { "message of $sealed bytes" }
        val out = ByteArray(4 + sealed)
        putInt(out, 0, sealed)
        next(Cipher.ENCRYPT_MODE)
        cipher.updateAAD(out, 0, 4)
        var at = 4
        at += cipher.update(byteArrayOf(type.toByte()), 0, 1, out, at)
        for (part in parts) if (part.isNotEmpty()) at += cipher.update(part, 0, part.size, out, at)
        at += cipher.doFinal(out, at)
        check(at == out.size)
        return out
    }

    /** The opened message, its type in the first byte. */
    fun open(length: ByteArray, sealed: ByteArray): ByteArray = try {
        next(Cipher.DECRYPT_MODE)
        cipher.updateAAD(length)
        cipher.doFinal(sealed)
    } catch (e: GeneralSecurityException) {
        throw LiveBrokenException("message ${number - 1} is not authentic")
    }

    companion object { const val TAG_BYTES = 16 }
}

internal fun putInt(b: ByteArray, at: Int, v: Int) { for (i in 0..3) b[at + i] = (v ushr (24 - 8 * i)).toByte() }
internal fun putLong(b: ByteArray, at: Int, v: Long) { for (i in 0..7) b[at + i] = (v ushr (56 - 8 * i)).toByte() }
internal fun getInt(b: ByteArray, at: Int): Int = (0..3).fold(0) { v, i -> (v shl 8) or (b[at + i].toInt() and 0xFF) }
internal fun getLong(b: ByteArray, at: Int): Long = (0..7).fold(0L) { v, i -> (v shl 8) or (b[at + i].toLong() and 0xFF) }
internal fun getShort(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
