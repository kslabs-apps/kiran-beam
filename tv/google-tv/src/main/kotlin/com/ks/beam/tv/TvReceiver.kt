package com.ks.beam.tv

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.ks.beam.core.SsdpDiscovery
import com.ks.beam.core.receiver.PlaybackTarget
import com.ks.beam.core.receiver.Receiver
import java.util.UUID

/** The name senders show for this TV: its device name from Settings, else the model. A DEV app says so, beside the released one. */
fun tvName(context: Context): String = deviceName(context) + if (context.packageName.endsWith(".dev")) " (DEV)" else ""

private fun deviceName(context: Context): String =
    runCatching { Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: Build.MODEL

/**
 * Starts the receiver on the TV's network address with a Wi-Fi multicast lock (specs/receiver.md).
 * Returns null when the TV has no network address. Blocking: call it off the main thread.
 */
fun startReceiver(
    context: Context, name: String, target: PlaybackTarget, livePort: Int? = null, pairPort: () -> Int? = { null },
    onFault: (com.ks.utility.journal.EventCode) -> Unit = {},
): AutoCloseable? {
    val address = SsdpDiscovery.lanAddresses().firstOrNull() ?: return null
    val prefs = context.getSharedPreferences("receiver", Context.MODE_PRIVATE)
    // A stable UDN, so senders see the same device after a restart.
    val id = prefs.getString("udn", null) ?: "uuid:${UUID.randomUUID()}".also { prefs.edit().putString("udn", it).apply() }
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val lock = wifi.createMulticastLock("ks-beam-receiver").apply { setReferenceCounted(false); acquire() }
    val receiver = try {
        Receiver(name, id, target, address, livePort = livePort, pairPort = pairPort, onFault = onFault)
    } catch (e: Exception) {
        lock.release()
        Log.w("KSBeam", "receiver did not start", e)
        runCatching { onFault(com.ks.utility.journal.EventCode.ShellHelperCrashed) }
        return null
    }
    Log.i("KSBeam", "receiver ready at ${receiver.server.location}${livePort?.let { ", live port $it" }.orEmpty()}")
    return AutoCloseable {
        receiver.close()
        if (lock.isHeld) lock.release()
    }
}
