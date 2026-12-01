package com.gosu.cloudtune.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Observes Android default network connectivity & active network handle switches (Wi-Fi <-> 5G).
 * Advances a monotonic [networkEpoch] on interface switches or offline -> online recovery so
 * stale OkHttp calls can be cancelled immediately and recovery loops wake with zero polling.
 */
class CloudTuneNetworkMonitor(
    context: Context?
) {
    data class Snapshot(
        val isOnline: Boolean,
        val networkEpoch: Long,
        val transportKey: String
    )

    private val appContext = context?.applicationContext
    private val lock = Any()
    private val started = AtomicBoolean(false)
    private val epochCounter = AtomicLong(1L)

    @Volatile
    private var currentOnline: Boolean = true

    @Volatile
    private var currentTransportKey: String = "initial"

    private var currentNetworkHandle: Long? = null
    private var hasReceivedInitialCallback: Boolean = false
    private var connectivityManager: ConnectivityManager? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null
    private val listeners = CopyOnWriteArrayList<Pair<UUID, (Snapshot, Boolean) -> Unit>>()

    val isOnline: Boolean
        get() = currentOnline

    val networkEpoch: Long
        get() = epochCounter.get()

    val snapshot: Snapshot
        get() = Snapshot(
            isOnline = currentOnline,
            networkEpoch = epochCounter.get(),
            transportKey = currentTransportKey
        )

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val ctx = appContext ?: return
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: return

        // Seed initial online state synchronously so early recovery checks never assume wrong state,
        // and mark initial state seeded so a cold-boot offline -> online onAvailable() advances networkEpoch.
        runCatching {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            val online = active != null && isNetworkValidatedOrUsable(caps)
            synchronized(lock) {
                currentOnline = online
                currentNetworkHandle = active?.networkHandle
                currentTransportKey = transportKeyFor(caps, online)
                hasReceivedInitialCallback = true
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                val usable = caps == null || isNetworkValidatedOrUsable(caps)
                applyTransition(
                    online = usable,
                    networkHandle = if (usable) network.networkHandle else null,
                    transportKey = transportKeyFor(caps, usable)
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val usable = isNetworkValidatedOrUsable(networkCapabilities)
                applyTransition(
                    online = usable,
                    networkHandle = if (usable) network.networkHandle else null,
                    transportKey = transportKeyFor(networkCapabilities, usable)
                )
            }

            override fun onLost(network: Network) {
                val active = runCatching { cm.activeNetwork }.getOrNull()
                if (active != null && active.networkHandle != network.networkHandle) {
                    val caps = runCatching { cm.getNetworkCapabilities(active) }.getOrNull()
                    val usable = isNetworkValidatedOrUsable(caps)
                    applyTransition(
                        online = usable,
                        networkHandle = if (usable) active.networkHandle else null,
                        transportKey = transportKeyFor(caps, usable)
                    )
                } else {
                    applyTransition(
                        online = false,
                        networkHandle = null,
                        transportKey = "offline"
                    )
                }
            }

            override fun onUnavailable() {
                applyTransition(online = false, networkHandle = null, transportKey = "offline")
            }
        }

        val registered = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.getOrDefault(false)
        if (registered) {
            synchronized(lock) {
                connectivityManager = cm
                registeredCallback = callback
            }
        } else {
            started.set(false)
        }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        val cm: ConnectivityManager?
        val cb: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            cm = connectivityManager
            cb = registeredCallback
            connectivityManager = null
            registeredCallback = null
        }
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    fun addListener(listener: (Snapshot, Boolean) -> Unit): UUID {
        val id = UUID.randomUUID()
        listeners.add(id to listener)
        return id
    }

    fun removeListener(id: UUID) {
        listeners.removeAll { it.first == id }
    }

    /** Deterministic hook for unit testing offline -> online recovery and Wi-Fi <-> Cellular handoff. */
    fun simulateNetworkTransitionForTest(
        online: Boolean,
        transportKey: String = if (online) "wifi" else "offline",
        networkHandle: Long? = if (online) transportKey.hashCode().toLong() else null
    ) {
        applyTransition(online = online, networkHandle = networkHandle, transportKey = transportKey)
    }

    private fun applyTransition(online: Boolean, networkHandle: Long?, transportKey: String) {
        var didEpochAdvance = false
        var shouldNotify = false
        val nextSnap: Snapshot
        synchronized(lock) {
            val prevOnline = currentOnline
            val prevHandle = currentNetworkHandle
            val prevTransport = currentTransportKey
            val first = !hasReceivedInitialCallback
            hasReceivedInitialCallback = true

            if (!first) {
                val reconnected = !prevOnline && online
                val handleSwitched = online && prevOnline &&
                    ((networkHandle != null && prevHandle != null && networkHandle != prevHandle) ||
                        (transportKey != prevTransport && prevTransport != "initial"))
                if (reconnected || handleSwitched) {
                    epochCounter.incrementAndGet()
                    didEpochAdvance = true
                }
            }

            currentOnline = online
            currentNetworkHandle = networkHandle
            currentTransportKey = transportKey
            shouldNotify = first || prevOnline != online || prevHandle != networkHandle || prevTransport != transportKey || didEpochAdvance
            nextSnap = Snapshot(
                isOnline = currentOnline,
                networkEpoch = epochCounter.get(),
                transportKey = currentTransportKey
            )
        }

        if (didEpochAdvance) {
            CloudTuneHttp.onNetworkEpochAdvanced(nextSnap.networkEpoch)
        }
        if (shouldNotify) {
            for ((_, cb) in listeners) {
                runCatching { cb(nextSnap, didEpochAdvance) }
            }
        }
    }

    companion object {
        private fun isNetworkValidatedOrUsable(caps: NetworkCapabilities?): Boolean {
            if (caps == null) return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        private fun transportKeyFor(caps: NetworkCapabilities?, online: Boolean): String {
            if (!online) return "offline"
            if (caps == null) return "initial"
            return when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wired"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
        }
    }
}
