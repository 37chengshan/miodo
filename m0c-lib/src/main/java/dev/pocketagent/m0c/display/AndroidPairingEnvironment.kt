package dev.pocketagent.m0c.display

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * The real signals behind auto-rearm: wireless debugging switched on, and a Wi-Fi network appearing.
 *
 * Both are forwarded to [PairingWirelessDebugging] and never act on their own — the decision about whether a
 * re-arm is worth trying (a key on disk, a link that is currently down) belongs in the state machine, where it
 * is testable. This class only answers "did the environment change".
 *
 * Two details that matter:
 *  - the ContentObserver registers on the main looper, because it must not be signalled on a thread the shell
 *    build would then block;
 *  - the NetworkCallback asks only for transport Wi-Fi: a mobile network coming up does not make the loopback
 *    adbd reachable, and waking the arm for it would be a retry every time the phone changes cell.
 *
 * The pair is returned as one [AutoCloseable] so a caller cannot unregister one and leak the other.
 */
class AndroidPairingEnvironment(private val context: Context) : PairingEnvironment {

    override fun watch(
        onDebuggingEnabled: () -> Unit,
        onWifiAvailable: () -> Unit,
        onDebuggingDisabled: () -> Unit,
        onWifiLost: () -> Unit,
    ): AutoCloseable {
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())

        // (a) Settings.Global "adb_wifi_enabled": 1 when the owner turned wireless debugging on.
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                when (runCatching { Settings.Global.getInt(app.contentResolver, WIFI_DEBUGGING, 0) }.getOrDefault(0)) {
                    1 -> onDebuggingEnabled()
                    0 -> onDebuggingDisabled()
                }
            }
        }
        runCatching {
            app.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(WIFI_DEBUGGING),
                false,
                observer,
            )
        }.onFailure { Log.w(TAG, "adb_wifi_enabled observer refused: ${it.javaClass.simpleName}") }

        // (b) A Wi-Fi network becoming available: the first build after a boot or a toggle can happen before
        // the network is up, and this is the event that says it now is.
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onWifiAvailable()
            override fun onLost(network: Network) {
                if (WifiLossGuard.shouldNotifyLost(hasOtherActiveWifi(connectivity, network))) {
                    onWifiLost()
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { connectivity?.registerNetworkCallback(request, callback) }
            .onFailure { Log.w(TAG, "wifi callback refused: ${it.javaClass.simpleName}") }

        return AutoCloseable {
            runCatching { app.contentResolver.unregisterContentObserver(observer) }
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
        }
    }

    override fun debuggingEnabled(): Boolean =
        runCatching { Settings.Global.getInt(context.applicationContext.contentResolver, WIFI_DEBUGGING, 0) == 1 }
            .getOrDefault(true)

    private fun hasOtherActiveWifi(connectivity: ConnectivityManager?, lost: Network): Boolean {
        if (connectivity == null) return false
        return runCatching {
            @Suppress("DEPRECATION")
            connectivity.allNetworks.any { net ->
                net != lost &&
                    connectivity.getNetworkCapabilities(net)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "M0C-VD-LINK"
        /** The setting Android's own wireless-debugging switch writes. */
        const val WIFI_DEBUGGING = "adb_wifi_enabled"
    }
}

/** Pure JVM guard that ignores transient `onLost` callbacks when another Wi-Fi network remains active (e.g. roaming). */
object WifiLossGuard {
    fun shouldNotifyLost(otherActiveWifiPresent: Boolean): Boolean = !otherActiveWifiPresent
}
