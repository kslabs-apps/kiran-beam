package com.ks.beam.update

import com.ks.beam.ui.SettingsStore
import com.ks.utility.appupdate.GitHubRepo
import com.ks.utility.appupdate.UpdateEngine
import com.ks.utility.appupdate.UpdatePlatform
import com.ks.utility.appupdate.UpdateStore
import com.ks.utility.appupdate.ui.HttpsUpdates
import com.ks.utility.appupdate.ui.SharedAppUpdates
import com.ks.utility.appupdate.ui.UpdateInstall

/** The app's repository and manifest key on `kslabs-apps.github.io/updates.json`. */
object BeamUpdateConfig {
    const val REPO = "kslabs-apps/kiran-beam"
    const val APP_KEY = "kiran-beam"
    const val PART = "app"
}

/** Adapts Kiran Beam's [SettingsStore] to KS Core's [UpdateStore]. */
fun SettingsStore.asUpdateStore(): UpdateStore = object : UpdateStore {
    override fun get(key: String): String? = this@asUpdateStore.getString(key)
    override fun put(key: String, value: String?) {
        if (value == null) this@asUpdateStore.remove(key)
        else this@asUpdateStore.putString(key, value)
    }
}

/** Creates the shared KS Core `0.39.0` updater for one Kiran Beam platform. */
fun createBeamUpdates(
    platform: UpdatePlatform,
    currentVersion: String,
    settings: SettingsStore,
    install: UpdateInstall,
    isBusy: () -> Boolean = { false },
): SharedAppUpdates {
    val engine = UpdateEngine(
        repo = requireNotNull(GitHubRepo.parse(BeamUpdateConfig.REPO)),
        app = BeamUpdateConfig.APP_KEY,
        part = BeamUpdateConfig.PART,
        platform = platform,
        currentVersion = currentVersion,
        store = settings.asUpdateStore(),
        http = HttpsUpdates(),
    )
    return SharedAppUpdates(engine = engine, system = install, isBusy = isBusy)
}
