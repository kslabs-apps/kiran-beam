package com.ks.beam.core.live

import com.ks.beam.core.DeviceDescription
import com.ks.beam.core.Renderer
import com.ks.utility.sync.KsSyncNative
import com.ks.utility.sync.PairingGuard
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
        loaded = true
        if (!file.isFile) return
        val plain = try {
            box.unwrap(file.readBytes())
        } catch (_: Exception) {
            return
        }
        try {
            decode(plain)
        } catch (_: Exception) {
            devices.clear()
            ownKey = null
        } finally {
            plain.fill(0)
        }
    }

    /** Returns this device's Ed25519 PKCS#8 key, generating and saving one on first use. */
    fun ownPkcs8(generate: () -> ByteArray = KsSyncNative::generateKey): ByteArray = synchronized(lock) {
        ensureLoaded()
        ownKey?.let { return it.copyOf() }
        val made = generate()
        ownKey = made.copyOf()
        save()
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
        devices[device.id] = PairedDevice(device.id, device.name, device.peerKey.copyOf(), device.secret.copyOf())
        save()
    }

    fun forget(id: String): Boolean = synchronized(lock) {
        ensureLoaded()
        val removed = devices.remove(id) ?: return false
        removed.secret.fill(0)
        save()
        return true
    }

    fun clear() = synchronized(lock) {
        ensureLoaded()
        devices.values.forEach { it.secret.fill(0) }
        devices.clear()
        save()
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
        } catch (_: IOException) {
            // Keep in memory for this session if disk is momentarily unavailable.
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
                val idBytes = d.id.toByteArray(StandardCharsets.UTF_8)
                val nameBytes = d.name.toByteArray(StandardCharsets.UTF_8)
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
            if (inp.readInt() != MAGIC) return
            if (inp.readByte().toInt() != VERSION) return
            val keyLen = inp.readInt()
            if (keyLen !in 0..MAX_KEY_BYTES) return
            ownKey = if (keyLen > 0) ByteArray(keyLen).also(inp::readFully) else null
            val count = inp.readInt()
            if (count !in 0..MAX_DEVICES) return
            devices.clear()
            repeat(count) {
                val idLen = inp.readInt()
                if (idLen !in 1..MAX_STRING_BYTES) return
                val id = ByteArray(idLen).also(inp::readFully).toString(StandardCharsets.UTF_8)
                val nameLen = inp.readInt()
                if (nameLen !in 0..MAX_STRING_BYTES) return
                val name = ByteArray(nameLen).also(inp::readFully).toString(StandardCharsets.UTF_8)
                val peerKey = ByteArray(32).also(inp::readFully)
                val secret = ByteArray(32).also(inp::readFully)
                devices[id] = PairedDevice(id, name, peerKey, secret)
            }
        }
    }

    companion object {
        private const val MAGIC = 0x4B534C50 // "KSLP"
        private const val VERSION = 1
        private const val MAX_KEY_BYTES = 512
        private const val MAX_STRING_BYTES = 512
        private const val MAX_DEVICES = 128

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
    data object NoConnection : PairAttempt
}

/** Sender-side pairing manager used by [com.ks.beam.ui.LiveState]. */
interface LivePairer {
    val available: Boolean get() = true
    fun isPaired(tvId: String): Boolean
    fun pairingFor(tvId: String): LivePairing?
    fun pair(tv: Renderer, pin: String, deviceName: String): PairAttempt
    fun forget(tvId: String)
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
        if (!LiveSyncNative.ensureLoaded()) return PairAttempt.NoConnection
        if (pin.length != 6 || !pin.all { it in '0'..'9' }) return PairAttempt.WrongCode
        if (!guard.mayJoin()) return PairAttempt.WrongCode
        val pairPort = tv.pairPort ?: tv.location.takeIf { it.isNotBlank() }?.let { fetchDescription(it)?.pairPort }
            ?: return PairAttempt.WrongCode
        val ownKey = store.ownPkcs8()
        val pinBytes = pin.toByteArray(StandardCharsets.US_ASCII)
        val safeName = sanitizeDeviceName(deviceName)
        return try {
            val joined = KsSyncNative.pairJoin(
                host = tv.host,
                port = pairPort,
                ownPkcs8 = ownKey,
                ownName = safeName,
                pinUtf8 = pinBytes,
                pinnedFingerprint32 = null,
                timeoutMs = 15_000,
            )
            try {
                val secret = KsSyncNative.tokenHash(joined.token)
                store.put(PairedDevice(id = tv.id, name = tv.name, peerKey = joined.peerKey, secret = secret))
                PairAttempt.Paired(PairedLivePairing(secret))
            } finally {
                joined.wipeToken()
            }
        } catch (e: IllegalStateException) {
            val code = e.message.orEmpty().substringBefore(':')
            when (code) {
                "NotReached", "NOT_REACHED", "TimeOver" -> PairAttempt.NoConnection
                else -> PairAttempt.WrongCode
            }
        } catch (_: Exception) {
            PairAttempt.NoConnection
        } finally {
            ownKey.fill(0)
            pinBytes.fill(0)
        }
    }

    override fun forget(tvId: String) {
        store.forget(tvId)
    }

    companion object {
        fun sanitizeDeviceName(raw: String): String {
            val cleaned = raw.filterNot(Char::isISOControl).trim().take(64)
            return cleaned.ifEmpty { "Device" }
        }
    }
}
