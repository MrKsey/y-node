package com.yggnode.app.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper

/**
 * Watches the underlying (non-VPN) networks and reports when one appears or goes
 * away.
 *
 * A Yggdrasil link is a TCP/QUIC connection bound to whatever network was up when
 * it was dialled. Switching from Wi-Fi to mobile data therefore breaks every
 * link, and without this the tunnel would stay "connected" while carrying
 * nothing. Knowing about the change lets the service ask the node to dial again
 * on the new network.
 *
 * Only Wi-Fi, cellular and ethernet are watched, so the callbacks never fire for
 * our own VPN interface.
 */
class NetworkMonitor(
    context: Context,
    private val onChanged: (String) -> Unit,
) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val known = mutableSetOf<Network>()

    /** The last "this network reaches the internet" answer per network. A
     *  network can stay up while its uplink dies, and every link bound to it is
     *  then dead without a single socket error. The callback below is the only
     *  place that reports the difference. */
    private val validated = mutableMapOf<Network, Boolean>()

    @Volatile
    private var primed = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val isNew = synchronized(known) { known.add(network) }
            if (isNew) notify("available ${describe(network)}")
        }

        override fun onLost(network: Network) {
            val removed = synchronized(known) { known.remove(network) }
            synchronized(validated) { validated.remove(network) }
            if (removed) notify("lost ${describe(network)}")
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (synchronized(known) { network !in known }) return
            val reachesInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val previous = synchronized(validated) { validated.put(network, reachesInternet) }
            if (previous == reachesInternet) return
            // The first "no internet" answer is the baseline of a fresh network:
            // only a change is worth a wake. The first "validated" answer is a
            // change from the unknown state: the service may have parked its
            // work on the "available" callback, which runs before the network
            // has reported that it really carries traffic.
            if (previous == null && !reachesInternet) return
            notify(
                if (reachesInternet) {
                    "internet is back on ${describe(network)}"
                } else {
                    "no internet on ${describe(network)}"
                },
            )
        }
    }

    private fun describe(network: Network): String {
        val caps = try {
            manager?.getNetworkCapabilities(network)
        } catch (_: Exception) {
            null
        } ?: return "network"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "network"
        }
    }

    private fun notify(reason: String) {
        if (!primed) return
        onChanged(reason)
    }

    fun start() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            manager?.registerNetworkCallback(request, callback)
        } catch (_: Exception) {
            // A missing ConnectivityManager must never crash the service.
        }
        handler.postDelayed({ primed = true }, PRIME_DELAY_MS)
    }

    fun stop() {
        try {
            manager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        synchronized(known) { known.clear() }
        synchronized(validated) { validated.clear() }
    }

    /** True when at least one underlying network is currently available. */
    fun hasNetwork(): Boolean = synchronized(known) { known.isNotEmpty() }

    /**
     * True when at least one underlying network reaches the internet.
     *
     * A network that is up but not validated (no DHCP answer, a captive portal,
     * a mobile link that lost its uplink) carries nothing: every dial on it
     * waits for its timeout and fails. The service treats such a network as
     * absent, so a dead uplink costs no retries at all.
     */
    fun hasInternet(): Boolean = synchronized(validated) { validated.containsValue(true) }

    /**
     * One line for a log: which networks are up and whether they carry traffic.
     * A link that dies while the network still reports "connected" but has lost
     * validation points at the uplink, not at the peer.
     */
    fun describeActive(): String {
        val networks = synchronized(known) { known.toList() }
        if (networks.isEmpty()) return "no network"
        return networks.joinToString(", ") { network ->
            val caps = try {
                manager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            } ?: return@joinToString "network"
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "network"
            }
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            "$transport ${if (validated) "validated" else "not validated"}"
        }
    }

    private companion object {
        const val PRIME_DELAY_MS = 1_000L
    }
}
