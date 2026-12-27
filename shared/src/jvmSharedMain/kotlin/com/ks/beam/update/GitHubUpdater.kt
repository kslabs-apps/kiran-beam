package com.ks.beam.update

import com.ks.beam.ui.SettingsStore
import com.ks.utility.appupdate.AppUpdate
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.Release
import com.ks.utility.appupdate.ReleaseAsset
import com.ks.utility.appupdate.Sha256
import com.ks.utility.appupdate.UpdateOutcome
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateSignature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** A release's `SHA256SUMS` as downloaded and the text of `SHA256SUMS.sig`; null when the release has none. */
class SignedSums(val sums: ByteArray, val signature: String?)

/** The update was not proven to be a newer Kiran Beam of ours. Nothing was opened or changed. */
class UpdateRefused(reason: String) : SecurityException(reason)

/** The platform's part: where downloads go and how the verified file reaches the installer. */
interface UpdateInstaller {
    /** A folder of KS Beam's own, emptied before each download. */
    fun downloadDir(): File

    /** True when the system lets KS Beam install the file (Android's "install unknown apps"). */
    fun canInstall(): Boolean = true

    /**
     * Android: hands the file to the system installer, which refuses an app signed by someone else.
     * Returns where, for the sentence shown. macOS and Windows use [install] instead.
     */
    fun open(file: File): OpenedOn

    /**
     * macOS and Windows: checks [file] against the release's signature ([signed]) before anything is
     * opened. Throws [UpdateRefused], also on a platform that has no such check.
     */
    fun install(file: File, signed: SignedSums): OpenedOn = throw UpdateRefused("no signature check")

    fun openPermissionSettings() {}
}

/**
 * Checks KS Beam's GitHub releases and installs a newer version (ks-utility's
 * `specs/app-update.md`): one unauthenticated GET of the release list (platform tags), at most
 * once a day by itself (10 s after start, then hourly if due), never by itself for a build from
 * source; the download's SHA-256 must match the one GitHub lists, or nothing is opened. On macOS
 * and Windows the release's `SHA256SUMS` must also be signed by the suite's update key and list the
 * file (BM-012): an update without that is refused before it is downloaded or opened. Each platform asks for its own file ([platform]): the phone app never installs the TV build.
 */
class GitHubUpdater(
    override val currentVersion: String,
    private val platform: UpdatePlatform,
    private val settings: SettingsStore,
    private val installer: UpdateInstaller,
    repo: String = REPO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val fetch: (String) -> String = ::get,
    /** Downloads a release file of at most the given size; tests give their own. */
    private val fetchFile: (url: String, to: File, maxBytes: Long) -> Unit = ::download,
) : UpdateService {
    private val repo = requireNotNull(GitHubRepo.parse(repo)) { "Not owner/name: $repo" }
    override val isDevBuild = AppUpdate.parseVersion(currentVersion) == null || AppUpdate.isDevVersion(currentVersion)

    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    override val status: StateFlow<UpdateStatus> = _status
    private val _auto = MutableStateFlow(settings.getString(AUTO_KEY) != "false")
    override val autoCheck: StateFlow<Boolean> = _auto
    private val _later = MutableStateFlow(settings.getString(LATER_KEY))
    override val laterVersion: StateFlow<String?> = _later

    /** The update on offer, with the release it belongs to: the checksums and their signature are read from it. */
    private class Found(val version: String, val asset: ReleaseAsset, val release: Release?)

    private var found: Found? = null

    /** Decided by the platform, not by the installer, so no desktop build can leave the check out. */
    private val needsSignature = platform != UpdatePlatform.ANDROID && platform != UpdatePlatform.GOOGLE_TV
    private var job: Job? = null

    /** Starts the automatic schedule. */
    fun start() {
        scope.launch {
            delay(STARTUP_DELAY_MS)
            while (isActive) {
                checkIfDue()
                delay(RECHECK_EVERY_MS)
            }
        }
    }

    /** Ends the schedule and any download (the activity or window is gone). */
    fun close() = scope.cancel()

    private fun checkIfDue() {
        val last = settings.getString(LAST_CHECK_KEY)?.toLongOrNull()
        if (job?.isActive != true && AppUpdate.isCheckDue(_auto.value, currentVersion, last, System.currentTimeMillis())) check(silent = true)
    }

    override fun setAutoCheck(enabled: Boolean) {
        settings.putString(AUTO_KEY, enabled.toString())
        _auto.value = enabled
    }

    override fun later() {
        val version = (status.value as? UpdateStatus.Available)?.version ?: return
        settings.putString(LATER_KEY, version)
        _later.value = version
    }

    override fun checkNow() {
        if (job?.isActive == true) return
        job = scope.launch { check(silent = false) }
    }

    /** One check; [silent] for the automatic one, which shows only an update found. */
    internal fun check(silent: Boolean) {
        if (!silent) _status.value = UpdateStatus.Checking
        val body = try {
            fetch(repo.releasesApiUrl)
        } catch (e: IOException) {
            if (!silent) _status.value = UpdateStatus.Failed(UpdateFailure.Check, e.message ?: e.javaClass.simpleName)
            return
        }
        settings.putString(LAST_CHECK_KEY, System.currentTimeMillis().toString())
        when (val outcome = AppUpdate.evaluateReleases(body, repo, currentVersion, platform)) {
            null -> if (!silent) _status.value = UpdateStatus.Failed(UpdateFailure.Unreadable)
            is UpdateOutcome.UpToDate -> if (!silent) _status.value = UpdateStatus.UpToDate(outcome.version)
            is UpdateOutcome.NoInstaller -> if (!silent) _status.value = UpdateStatus.NoInstaller(outcome.version)
            is UpdateOutcome.Available -> {
                val release = AppUpdate.parseReleases(body, repo, platform)?.takeIf { it.version == outcome.version }
                found = Found(outcome.version, outcome.asset, release)
                _status.value = UpdateStatus.Available(outcome.version, outcome.asset.size)
            }
        }
    }

    override fun install() {
        val update = found ?: return
        val version = update.version
        val asset = update.asset
        if (job?.isActive == true) return
        if (!installer.canInstall()) {
            _status.value = UpdateStatus.NeedsPermission(asset.size)
            return
        }
        job = scope.launch {
            _status.value = UpdateStatus.Downloading(version)
            val dir = installer.downloadDir().apply { deleteRecursively(); mkdirs() }
            val file = File(dir, asset.name)
            val signed = try {
                // First, so an update that cannot be proven to be ours is not even downloaded.
                val sums = if (needsSignature) signedSums(update.release, dir) else null
                if (needsSignature && sums?.signature == null) {
                    _status.value = UpdateStatus.Failed(UpdateFailure.Refused)
                    return@launch
                }
                fetchFile(asset.url, file, asset.size)
                sums
            } catch (e: IOException) {
                file.delete()
                _status.value = UpdateStatus.Failed(UpdateFailure.Download, e.message ?: e.javaClass.simpleName)
                return@launch
            }
            if (!Sha256.matches(Sha256.hex(file), asset.sha256)) {
                file.delete()
                _status.value = UpdateStatus.Failed(UpdateFailure.Damaged)
                return@launch
            }
            _status.value = try {
                UpdateStatus.Opened(if (needsSignature) installer.install(file, signed!!) else installer.open(file))
            } catch (e: UpdateRefused) {
                file.delete()
                UpdateStatus.Failed(UpdateFailure.Refused)
            } catch (e: Exception) {
                UpdateStatus.Failed(UpdateFailure.Open, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** The release's checksums and their signature, downloaded into [dir]; null for a release without checksums. */
    private fun signedSums(release: Release?, dir: File): SignedSums? {
        fun read(name: String): ByteArray? {
            val asset = release?.find { it == name } ?: return null
            if (asset.size > AppUpdate.MAX_RESPONSE_BYTES) throw IOException("$name is larger than expected")
            val to = File(dir, name)
            fetchFile(asset.url, to, asset.size)
            if (!Sha256.matches(Sha256.hex(to), asset.sha256)) throw IOException("$name is damaged")
            return to.readBytes()
        }
        val sums = read(UpdateSignature.SUMS_NAME) ?: return null
        return SignedSums(sums, read(UpdateSignature.SIGNATURE_NAME)?.decodeToString())
    }

    override fun openInstallPermissionSettings() = installer.openPermissionSettings()

    companion object {
        private const val STARTUP_DELAY_MS = 10L * 1000
        private const val RECHECK_EVERY_MS = 60L * 60 * 1000
        const val REPO = "kslabs-apps/kiran-beam"
        private const val AUTO_KEY = "update.auto"
        private const val LAST_CHECK_KEY = "update.lastCheck"
        private const val LATER_KEY = "update.later"

        /** The release list, with ks-utility's headers and its 1 MiB limit. */
        private fun get(url: String): String {
            val connection = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                GitHubRepo.parse(REPO)!!.requestHeaders.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                val code = connection.responseCode
                if (code != 200) throw IOException("HTTP $code")
                return connection.inputStream.use { input -> readAtMost(input, AppUpdate.MAX_RESPONSE_BYTES).decodeToString() }
            } finally {
                connection.disconnect()
            }
        }

        private fun download(url: String, to: File, maxBytes: Long) {
            var current = URI(url).toURL()
            // GitHub redirects release downloads to its file host; follow a few redirects over HTTPS only.
            repeat(5) {
                val c = current.openConnection() as HttpURLConnection
                try {
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 15_000
                    c.readTimeout = 60_000
                    c.setRequestProperty("User-Agent", "ks-beam")
                    when (val code = c.responseCode) {
                        200 -> {
                            c.inputStream.use { input -> to.outputStream().use { copyAtMost(input, it, maxBytes) } }
                            return
                        }
                        301, 302, 303, 307, 308 -> {
                            val next = URI(current.toString()).resolve(c.getHeaderField("Location") ?: throw IOException("HTTP $code"))
                            if (next.scheme != "https") throw IOException("Refused redirect to ${next.scheme}")
                            current = next.toURL()
                        }
                        else -> throw IOException("HTTP $code")
                    }
                } finally {
                    c.disconnect()
                }
            }
            throw IOException("Too many redirects")
        }
    }
}

/** Copies [input] to [out]; fails once it is longer than [max], the size GitHub announced. */
internal fun copyAtMost(input: java.io.InputStream, out: java.io.OutputStream, max: Long) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return
        total += n
        if (total > max) throw IOException("larger than announced")
        out.write(buffer, 0, n)
    }
}

/** Up to [max] bytes of [input] (`readNBytes` is Android 13+ only; KS Beam runs from Android 8). */
internal fun readAtMost(input: java.io.InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    while (out.size() < max) {
        val n = input.read(buffer, 0, minOf(buffer.size, max - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
