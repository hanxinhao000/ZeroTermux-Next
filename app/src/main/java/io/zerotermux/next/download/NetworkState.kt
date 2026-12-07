package io.zerotermux.next.download

/**
 * Snapshot of the connectivity the downloader sees. [available] is false while the device
 * has no network; [networkId] changes whenever the network itself changes (a switch between
 * Wi-Fi and mobile data, or a reconnect to another network) so open connections can be
 * rebuilt at once. Callers feed this from `ConnectivityManager`.
 */
internal data class NetworkState(
    val available: Boolean,
    val networkId: String,
)
