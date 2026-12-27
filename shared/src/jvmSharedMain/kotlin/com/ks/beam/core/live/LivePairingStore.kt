package com.ks.beam.core.live

import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.Renderer
import com.ks.utility.sync.KsSyncNative
import com.ks.utility.sync.PairingGuard
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException

/** Thrown when a pairing file or its master key is permanently missing, wrong, or damaged. */
class UnopenableStoreException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Classifies Android Keystore unwrap failures so only permanently unopenable files are moved aside
 * to `.old`; every other Keystore/provider error stays a transient [IOException].
 */
fun classifyKeystoreUnwrapError(
    error: Throwable,
    isInvalidatedKey: Boolean = error::class.java.name == "android.security.keystore.KeyPermanentlyInvalidatedException",
): IOException = when {
    error is UnopenableStoreException -> error
    error is AEADBadTagException || isInvalidatedKey ->
        UnopenableStoreException(error.message ?: "Pairing store cannot be opened", error)
    else -> IOException("Pairing store temporarily unavailable", error)
}

/** OS-backed encryption envelope (Keychain, DPAPI, Android Keystore) for live pairing secrets. */
interface SecretBox {
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(sealed: ByteArray): ByteArray
}

/** Public view of a paired device for UI display (never holds a secret). */
data class PairedPeer(val id: String, val name: String)

/** Stored pairing record: [secret] is the 32-byte `tokenHash(token)` shared with the peer. */
class PairedDevice(
    val id: String,
    val name: String,
    val peerKey: ByteArray,
    val secret: ByteArray,
) {
    init {
        require(peerKey.size == 32) { "peerKey must be 32 bytes" }
        require(secret.size == 32) { "secret must be 32 bytes" }
    }

    fun toPeer(): PairedPeer = PairedPeer(id, name)
}

/**
 * Stores this device's Ed25519 PKCS#8 private key and paired devices in a single file encrypted
 * through [box] (macOS Keychain master key, Windows DPAPI master key, or Android Keystore key).
 * No secret is ever written to plain settings or logged.
 */
class LivePairingStore(
    private val file: File,
    private val box: SecretBox,
) {
    private val lock = Any()
    private var loaded = false
    private var ownKey: ByteArray? = null
    private val devices = LinkedHashMap<String, PairedDevice>()

    private fun ensureLoaded() {
        if (loaded) return
        if (!file.isFile) {
            loaded = true
            return
        }
        val sealed = file.readBytes()
        val plain = try {
            box.unwrap(sealed)
        } catch (e: UnopenableStoreException) {
            resetUnopenable()
            return
        } catch (e: GeneralSecurityException) {
            resetUnopenable()
            return
        }
        try {
            decode(plain)
            loaded = true
        } catch (_: UnopenableStoreException) {
            resetUnopenable()
        } catch (_: EOFException) {
            resetUnopenable()
        } catch (e: Exception) {
            devices.clear()
            ownKey = null
            if (e is IOException) throw e
            throw IOException("Pairing store is unreadable", e)
        } finally {
            plain.fill(0)
        }
    }

    /** Moves an unopenable pairing file aside to one `.old` backup and starts fresh so pairing works again. */
    private fun resetUnopenable() {
        moveAside(file)
        ownKey = null
        devices.clear()
        loaded = true
    }

    /** Returns this device's Ed25519 PKCS#8 key, generating and saving one on first use. */
    fun ownPkcs8(generate: () -> ByteArray = KsSyncNative::generateKey): ByteArray = synchronized(lock) {
        ensureLoaded()
        ownKey?.let { return it.copyOf() }
        val made = generate()
        ownKey = made.copyOf()
        try {
            save()
        } catch (e: Exception) {
            ownKey?.fill(0)
            ownKey = null
            made.fill(0)
            throw e
        }
        return made
    }

    fun get(id: String): PairedDevice? = synchronized(lock) {
        ensureLoaded()
        devices[id]?.let { PairedDevice(it.id, it.name, it.peerKey.copyOf(), it.secret.copyOf()) }
    }

    fun all(): List<PairedDevice> = synchronized(lock) {
        ensureLoaded()
        devices.values.map { PairedDevice(it.id, it.name, it.peerKey.copyOf(), it.secret.copyOf()) }
    }

    fun peers(): List<PairedPeer> = synchronized(lock) {
        ensureLoaded()
        devices.values.map(PairedDevice::toPeer)
    }

    fun put(device: PairedDevice) = synchronized(lock) {
        ensureLoaded()
        val cappedName = capUtf8(device.name, MAX_STRING_BYTES)
        val cappedId = capUtf8(device.id, MAX_STRING_BYTES)
        require(cappedId.isNotEmpty()) { "device id must not be empty" }
        val previous = devices.put(
            cappedId,
            PairedDevice(cappedId, cappedName, device.peerKey.copyOf(), device.secret.copyOf()),
        )
        try {
            save()
        } catch (e: Exception) {
            if (previous != null) devices[cappedId] = previous else devices.remove(cappedId)
            throw e
        }
        previous?.secret?.fill(0)
    }

    fun forget(id: String): Boolean = synchronized(lock) {
        ensureLoaded()
        val removed = devices.remove(id) ?: return false
        try {
            save()
        } catch (e: Exception) {
            devices[id] = removed
            throw e
        }
        removed.secret.fill(0)
        return true
    }

    fun clear() = synchronized(lock) {
        ensureLoaded()
        val backup = LinkedHashMap(devices)
        devices.clear()
        try {
            save()
        } catch (e: Exception) {
            devices.putAll(backup)
            throw e
        }
        backup.values.forEach { it.secret.fill(0) }
    }

    private fun save() {
        val plain = encode()
        try {
            val sealed = box.wrap(plain)
            val parent = file.toPath().toAbsolutePath().parent
            if (parent != null) Files.createDirectories(parent)
            val tmp = Files.createTempFile(parent, ".live-pairing-", ".tmp")
            try {
                Files.write(tmp, sealed)
                try {
                    Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun encode(): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { out ->
            out.writeInt(MAGIC)
            out.writeByte(VERSION)
            val key = ownKey ?: ByteArray(0)
            out.writeInt(key.size)
            out.write(key)
            out.writeInt(devices.size)
            for (d in devices.values) {
                val idBytes = capUtf8(d.id, MAX_STRING_BYTES).toByteArray(StandardCharsets.UTF_8)
                val nameBytes = capUtf8(d.name, MAX_STRING_BYTES).toByteArray(StandardCharsets.UTF_8)
                out.writeInt(idBytes.size)
                out.write(idBytes)
                out.writeInt(nameBytes.size)
                out.write(nameBytes)
                out.write(d.peerKey)
                out.write(d.secret)
            }
        }
        return bos.toByteArray()
    }

    private fun decode(plain: ByteArray) {
        DataInputStream(ByteArrayInputStream(plain)).use { inp ->
            if (inp.readInt() != MAGIC) throw UnopenableStoreException("Bad pairing store magic")
            if (inp.readByte().toInt() != VERSION) throw UnopenableStoreException("Unsupported pairing store version")
            val keyLen = inp.readInt()
            if (keyLen !in 0..MAX_KEY_BYTES) throw UnopenableStoreException("Invalid pairing store key length")
            val loadedKey = if (keyLen > 0) ByteArray(keyLen).also(inp::readFully) else null
            val count = inp.readInt()
            if (count !in 0..MAX_DEVICES) throw UnopenableStoreException("Invalid pairing store device count")
            val loadedDevices = LinkedHashMap<String, PairedDevice>(count)
            repeat(count) {
                val idLen = inp.readInt()
                if (idLen !in 1..MAX_STRING_BYTES) throw UnopenableStoreException("Invalid device id length")
                val id = ByteArray(idLen).also(inp::readFully).toString(StandardCharsets.UTF_8)
                val nameLen = inp.readInt()
                if (nameLen !in 0..MAX_STRING_BYTES) throw UnopenableStoreException("Invalid device name length")
                val name = ByteArray(nameLen).also(inp::readFully).toString(StandardCharsets.UTF_8)
                val peerKey = ByteArray(32).also(inp::readFully)
                val secret = ByteArray(32).also(inp::readFully)
                loadedDevices[id] = PairedDevice(id, name, peerKey, secret)
            }
            ownKey = loadedKey
            devices.clear()
            devices.putAll(loadedDevices)
        }
    }

    companion object {
        private const val MAGIC = 0x4B534C50 // "KSLP"
        private const val VERSION = 1
        private const val MAX_KEY_BYTES = 512
        const val MAX_STRING_BYTES = 512
        private const val MAX_DEVICES = 128

        /** Moves [target] aside to `<name>.old`, keeping at most one backup. */
        internal fun moveAside(target: File) {
            if (!target.exists()) return
            val path = target.toPath().toAbsolutePath()
            val backup = path.parent.resolve("${path.fileName}.old")
            try {
                Files.move(path, backup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(path, backup, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** Truncates [raw] on whole Unicode code-point boundaries to fit within [maxBytes] UTF-8 bytes. */
        fun capUtf8(raw: String, maxBytes: Int = MAX_STRING_BYTES): String {
            var end = raw.length
            while (end > 0 && raw.substring(0, end).toByteArray(StandardCharsets.UTF_8).size > maxBytes) {
                end = raw.offsetByCodePoints(end, -1)
            }
            return if (end == raw.length) raw else raw.substring(0, end)
        }

        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
    }
}

/** Result of a sender-side one-time pairing attempt. */
sealed interface PairAttempt {
    data class Paired(val pairing: LivePairing) : PairAttempt
    data object WrongCode : PairAttempt
    data object NotPairing : PairAttempt
    data object TooManyTries : PairAttempt
    data object NoConnection : PairAttempt
    data object Failed : PairAttempt
}

/** Sender-side pairing manager used by [com.ks.beam.ui.LiveState]. */
interface LivePairer {
    val available: Boolean get() = true
    fun isPaired(tvId: String): Boolean
    fun pairingFor(tvId: String): LivePairing?
    fun pair(tv: Renderer, pin: String, deviceName: String): PairAttempt
    fun forget(tvId: String)
}

/** Availability of the OS-backed pairing store so transient failures can be retried cleanly. */
sealed interface PairerStatus {
    data class Ready(val pairer: LivePairer) : PairerStatus
    data class UnavailableNow(val reason: String? = null) : PairerStatus
    data object Never : PairerStatus
}

/** Safe sender-side pairing using `ks-sync` J-PAKE once per TV and storing `tokenHash(token)` securely. */
class KsSyncPairer(
    private val store: LivePairingStore,
    private val guard: PairingGuard = PairingGuard(),
    private val fetchDescription: (String) -> Renderer? = { loc -> DeviceDescription.fetch(loc, timeoutMs = 2500) },
) : LivePairer {
    override val available: Boolean get() = LiveSyncNative.isAvailable()

    override fun isPaired(tvId: String): Boolean = store.get(tvId) != null

    override fun pairingFor(tvId: String): LivePairing? = store.get(tvId)?.let { PairedLivePairing(it.secret) }

    override fun pair(tv: Renderer, pin: String, deviceName: String): PairAttempt {
        var ownKey: ByteArray? = null
        var pinBytes: ByteArray? = null
        return try {
            if (!LiveSyncNative.ensureLoaded()) return PairAttempt.NoConnection
            if (pin.length != 6 || !pin.all { it in '0'..'9' }) return PairAttempt.WrongCode
            if (!guard.mayJoin()) return PairAttempt.TooManyTries
            val fresh = tv.location.takeIf { it.isNotBlank() }?.let { loc -> runCatching { fetchDescription(loc) }.getOrNull() }
            val pairPort = when {
                fresh != null -> {
                    if (tv.id.isNotBlank() && fresh.id != tv.id) return PairAttempt.NoConnection
                    fresh.pairPort ?: return PairAttempt.NotPairing
                }
                tv.pairPort != null -> tv.pairPort
                else -> return if (tv.location.isBlank()) PairAttempt.NotPairing else PairAttempt.NoConnection
            }
            val targetHost = fresh?.host?.ifBlank { tv.host } ?: tv.host
            val key = store.ownPkcs8().also { ownKey = it }
            val pinArr = pin.toByteArray(StandardCharsets.US_ASCII).also { pinBytes = it }
            val safeName = sanitizeDeviceName(deviceName)
            val joined = KsSyncNative.pairJoin(
                host = targetHost,
                port = pairPort,
                ownPkcs8 = key,
                ownName = safeName,
                pinUtf8 = pinArr,
                pinnedFingerprint32 = null,
                timeoutMs = 15_000,
            )
            try {
                val secret = KsSyncNative.tokenHash(joined.token)
                store.put(PairedDevice(id = tv.id, name = LivePairingStore.capUtf8(tv.name), peerKey = joined.peerKey, secret = secret))
                PairAttempt.Paired(PairedLivePairing(secret))
            } finally {
                joined.wipeToken()
            }
        } catch (e: IllegalStateException) {
            val code = e.message.orEmpty().substringBefore(':')
            when (code) {
                "NotReached", "NOT_REACHED", "TimeOver" -> PairAttempt.NoConnection
                "NotOpen" -> PairAttempt.NotPairing
                "ClosedForAnHour", "TooManyTries" -> PairAttempt.TooManyTries
                else -> PairAttempt.WrongCode
            }
        } catch (_: Exception) {
            PairAttempt.Failed
        } finally {
            ownKey?.fill(0)
            pinBytes?.fill(0)
        }
    }

    override fun forget(tvId: String) {
        store.forget(tvId)
    }

    companion object {
        fun sanitizeDeviceName(raw: String): String {
            val cleaned = raw.filterNot(Char::isISOControl).trim().take(64)
            return LivePairingStore.capUtf8(cleaned, LivePairingStore.MAX_STRING_BYTES).ifEmpty { "Device" }
        }
    }
}
