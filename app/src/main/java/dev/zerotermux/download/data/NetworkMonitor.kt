package dev.zerotermux.download.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.zerotermux.download.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Feeds [NetworkState] to the downloader from `ConnectivityManager`: unavailable while the
 * device has no default network, and a fresh [NetworkState.networkId] whenever the network
 * itself changes so in-flight connections get rebuilt. The callback lives as long as the
 * process that created the monitor; downloads only run while the app is in use anyway.
 */
internal class NetworkMonitor(context: Context) {

    private val manager = context.applicationContext
        .getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(currentState())
    val state: StateFlow<NetworkState> = _state

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = publish()
        override fun onLost(network: Network) = publish()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = publish()
    }

    init {
        manager.registerDefaultNetworkCallback(callback)
    }

    private fun publish() {
        _state.value = currentState()
    }

    private fun currentState(): NetworkState {
        val network = manager.activeNetwork
        val capabilities = network?.let { manager.getNetworkCapabilities(it) }
        val available = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        return NetworkState(
            available = available,
            // Network.hashCode() derives from the stable netId; ConnectivityManager may
            // hand out a fresh Network wrapper per callback, so identityHashCode would
            // report a network change on every capabilities update and needlessly
            // rebuild every download connection.
            networkId = if (available && network != null) network.hashCode().toString() else "",
        )
    }
}
