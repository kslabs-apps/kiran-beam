package com.ks.beam.desktop

import com.ks.beam.core.live.LiveBuild
import com.ks.beam.core.live.LivePairingStore
import com.ks.beam.core.live.SecretBox
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop [SecretBox] matching KS-Suite's `OsSecretStore` + `DeviceMasterKey` + `MasterKeyWrapper`:
 * - macOS: 32-byte master key in the login Keychain via `/usr/bin/security -i` (pipes only).
 * - Windows: 32-byte master key protected by DPAPI (`CurrentUser`) via Windows PowerShell (pipes only).
 * Only the Keychain account UUID or DPAPI-protected blob is saved to `master.ref`.
 */
object DesktopSecretBox {
    private const val FORMAT: Byte = 1
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BYTES = 32
    private const val TIMEOUT_SECONDS = 20L
    private val AAD = "KSWRAP1ks-beam:live-pairing".toByteArray(Charsets.US_ASCII)
    private val RANDOM = SecureRandom()

    fun openStore(dev: Boolean = LiveBuild.DEV): LivePairingStore? {
        val os = System.getProperty("os.name").orEmpty()
        val dir = storeDirectory(os, dev) ?: return null
        val pairingFile = File(dir, "live-pairing.enc")
        val box = create(
            service = if (dev) "com.ks.beam.dev.live" else "com.ks.beam.live",
            refFile = File(dir, "live-master.ref").toPath(),
            os = os,
            pairingFile = pairingFile,
        ) ?: return null
        return LivePairingStore(pairingFile, box)
    }

    /** Pairing files stay outside the Windows install folder so MSI upgrades never remove them. */
    internal fun storeDirectory(
        os: String = System.getProperty("os.name").orEmpty(),
        dev: Boolean = LiveBuild.DEV,
        userHome: String = System.getProperty("user.home"),
        appData: String? = System.getenv("APPDATA"),
    ): File? = when {
        os.startsWith("Mac") -> {
            val folderName = if (dev) "Kiran Beam DEV" else "Kiran Beam"
            File(userHome, "Library/Application Support/$folderName")
        }
        os.startsWith("Windows") -> {
            val root = appData?.takeIf { it.isNotBlank() } ?: File(userHome, "AppData/Roaming").path
            File(root, if (dev) "com.ks.beam.dev" else "com.ks.beam")
        }
        else -> null
    }

    internal fun create(service: String, refFile: Path, os: String, pairingFile: File? = null): SecretBox? {
        val store: (ByteArray) -> String
        val reveal: (String) -> ByteArray
        val forget: (String) -> Unit
        when {
            os.startsWith("Mac") -> {
                val kc = KeychainStore(service)
                store = kc::protect; reveal = kc::reveal; forget = kc::forget
            }
            os.startsWith("Windows") -> {
                val dp = DpapiStore()
                store = dp::protect; reveal = dp::reveal; forget = dp::forget
            }
            else -> return null
        }
        val master = loadOrCreate(refFile, store, reveal, forget, pairingFile)
        return object : SecretBox {
            override fun wrap(plain: ByteArray): ByteArray {
                val nonce = ByteArray(NONCE_BYTES).also(RANDOM::nextBytes)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, master, GCMParameterSpec(TAG_BITS, nonce))
                cipher.updateAAD(AAD)
                val sealed = cipher.doFinal(plain)
                return ByteBuffer.allocate(1 + NONCE_BYTES + sealed.size).put(FORMAT).put(nonce).put(sealed).array()
            }

            override fun unwrap(sealed: ByteArray): ByteArray {
                if (sealed.size < 1 + NONCE_BYTES + TAG_BITS / 8 || sealed[0] != FORMAT) {
                    throw GeneralSecurityException("Not a wrapped secret")
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(TAG_BITS, sealed, 1, NONCE_BYTES))
                cipher.updateAAD(AAD)
                return cipher.doFinal(sealed, 1 + NONCE_BYTES, sealed.size - 1 - NONCE_BYTES)
            }
        }
    }

    /** Raised only when the OS secure store explicitly reports the key entry is gone or invalid. */
    private class KeyMissingException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private fun loadOrCreate(
        refFile: Path,
        protect: (ByteArray) -> String,
        reveal: (String) -> ByteArray,
        forget: (String) -> Unit,
        pairingFile: File?,
    ): SecretKey {
        if (Files.exists(refFile)) {
            val reference = Files.readString(refFile).trim()
            val raw = try {
                if (reference.isEmpty()) throw KeyMissingException("Empty live key reference")
                reveal(reference)
            } catch (_: KeyMissingException) {
                LivePairingStore.moveAside(refFile.toFile())
                pairingFile?.let(LivePairingStore::moveAside)
                null
            }
            if (raw != null) {
                if (raw.size == KEY_BYTES) {
                    return try {
                        SecretKeySpec(raw, "AES")
                    } finally {
                        raw.fill(0)
                    }
                }
                raw.fill(0)
                LivePairingStore.moveAside(refFile.toFile())
                pairingFile?.let(LivePairingStore::moveAside)
            }
        }
        val raw = ByteArray(KEY_BYTES).also(RANDOM::nextBytes)
        return try {
            val reference = protect(raw)
            try {
                writeAtomically(refFile, reference)
            } catch (e: IOException) {
                runCatching { forget(reference) }
                throw e
            }
            SecretKeySpec(raw, "AES")
        } finally {
            raw.fill(0)
        }
    }

    private fun writeAtomically(target: Path, text: String) {
        val parent = target.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".ks-live-key-", ".tmp")
        try {
            Files.writeString(tmp, text)
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private fun runTool(command: List<String>, input: String?, missingExitCode: Int? = null): String {
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = CompletableFuture<String>()
        Thread { output.complete(runCatching { process.inputStream.readBytes().decodeToString() }.getOrDefault("")) }
            .apply { isDaemon = true }.start()
        try {
            runCatching { process.outputStream.use { stream -> input?.let { stream.write(it.toByteArray()) } } }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) throw IOException("The secure store did not answer")
            val code = process.exitValue()
            if (missingExitCode != null && code == missingExitCode) {
                throw KeyMissingException("The secure store key entry is missing ($code)")
            }
            if (code != 0) throw IOException("The secure store refused ($code)")
            return output.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private class KeychainStore(private val service: String) {
        init {
            require(service.matches(Regex("[A-Za-z0-9._-]+")))
        }

        fun protect(value: ByteArray): String {
            val account = UUID.randomUUID().toString()
            val encoded = Base64.getEncoder().encodeToString(value)
            runTool(listOf("/usr/bin/security", "-i"), "add-generic-password -a $account -s $service -l $service -w \"$encoded\"\n")
            return account
        }

        fun reveal(reference: String): ByteArray {
            val account = try {
                UUID.fromString(reference).toString()
            } catch (e: IllegalArgumentException) {
                throw KeyMissingException("Invalid Keychain reference", e)
            }
            // Exit 44 = errSecItemNotFound; locked/denied/canceled/timeout stay transient IOException.
            val encoded = runTool(
                listOf("/usr/bin/security", "find-generic-password", "-a", account, "-s", service, "-w"),
                null,
                missingExitCode = 44,
            ).trim()
            return Base64.getDecoder().decode(encoded)
        }

        fun forget(reference: String) {
            val account = UUID.fromString(reference).toString()
            runTool(listOf("/usr/bin/security", "delete-generic-password", "-a", account, "-s", service), null)
        }
    }

    private class DpapiStore {
        fun protect(value: ByteArray): String = call("Protect", Base64.getEncoder().encodeToString(value), missingExitCode = null)
        fun reveal(reference: String): ByteArray = Base64.getDecoder().decode(call("Unprotect", reference, missingExitCode = 44))
        fun forget(reference: String) = Unit

        private fun call(operation: String, input: String, missingExitCode: Int?): String {
            val script = dpapiScript(operation, missingExitCode)
            val root = System.getenv("SystemRoot") ?: "C:\\Windows"
            val tool = "$root\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"
            return runTool(listOf(tool, "-NoProfile", "-NonInteractive", "-Command", script), input, missingExitCode).trim()
                .ifEmpty { throw IOException("Windows DPAPI returned empty value") }
        }
    }

    /** PowerShell 5.1 rejects a bare `try{...}` without `catch`/`finally`; only wrap when catching missing keys. */
    internal fun dpapiScript(operation: String, missingExitCode: Int?): String {
        val body = "[void][Reflection.Assembly]::LoadWithPartialName('System.Security');" +
            "\$given=[Convert]::FromBase64String([Console]::In.ReadToEnd().Trim());" +
            "\$made=[Security.Cryptography.ProtectedData]::$operation(\$given,\$null,'CurrentUser');" +
            "[Console]::Out.Write([Convert]::ToBase64String(\$made))"
        return if (missingExitCode != null) {
            "\$ErrorActionPreference='Stop';" +
                "try{$body}" +
                "catch [System.Security.Cryptography.CryptographicException]{exit $missingExitCode}" +
                "catch [System.FormatException]{exit $missingExitCode}"
        } else {
            "\$ErrorActionPreference='Stop';$body"
        }
    }
}
