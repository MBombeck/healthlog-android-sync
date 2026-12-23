package dev.healthlog.sync.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The phone's network as WorkManager's constraints see it, so it says what a
 * queued run is held back by: [online] is the default network with internet,
 * checked by the system; [metered] is what "Only on Wi-Fi" waits out.
 */
data class Net(val online: Boolean = true, val metered: Boolean = false)

object Connectivity {
    fun watch(context: Context): Flow<Net> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(net(caps))
            }

            override fun onLost(network: Network) {
                trySend(net(null))
            }
        }
        trySend(now(context))
        cm.registerDefaultNetworkCallback(callback)
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    fun now(context: Context): Net {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return net(cm.getNetworkCapabilities(cm.activeNetwork))
    }

    private fun net(caps: NetworkCapabilities?): Net = Net(
        online = caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        metered = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    )
}
