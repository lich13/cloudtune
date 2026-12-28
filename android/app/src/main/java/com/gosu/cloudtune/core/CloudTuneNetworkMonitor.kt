package com.gosu.cloudtune.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred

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

    internal val registeredCallbackForTest: ConnectivityManager.NetworkCallback?
        get() = synchronized(lock) { registeredCallback }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        val ctx = appContext ?: return
        val cm = runCatching {
            ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        }.getOrNull() ?: run {
            started.set(false)
            return
        }

        // Seed initial state synchronously so early recovery checks know offline vs online.
        // If active != null && caps == null, keep hasReceivedInitialCallback = false so the
        // first cold-start onAvailable/onCapabilitiesChanged does not cause a false epoch bump.
        runCatching {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            synchronized(lock) {
                if (active != null && caps == null) {
                    currentOnline = true
                    currentNetworkHandle = active.networkHandle
                    currentTransportKey = "initial"
                    hasReceivedInitialCallback = false
                } else {
                    val online = active != null && isNetworkValidatedOrUsable(caps)
                    currentOnline = online
                    currentNetworkHandle = if (online) active.networkHandle else null
                    currentTransportKey = transportKeyFor(caps, online)
                    hasReceivedInitialCallback = true
                }
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Do not synchronously query cm.getNetworkCapabilities() inside onAvailable();
                // update online/handle cleanly and let onCapabilitiesChanged() classify transport.
                applyTransition(
                    online = true,
                    networkHandle = network.networkHandle,
                    transportKey = null,
                    expectedCallback = this
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val usable = isNetworkValidatedOrUsable(networkCapabilities)
                applyTransition(
                    online = usable,
                    networkHandle = if (usable) network.networkHandle else null,
                    transportKey = transportKeyFor(networkCapabilities, usable),
                    expectedCallback = this,
                    staleOfflineGuardHandle = if (!usable) network.networkHandle else null
                )
            }

            override fun onLost(network: Network) {
                // Only mark offline if the lost network matches the currently tracked default handle,
                // ignoring stale onLost() notifications for an old interface after a Wi-Fi <-> 5G switch.
                applyTransition(
                    online = false,
                    networkHandle = null,
                    transportKey = "offline",
                    expectedCallback = this,
                    staleOfflineGuardHandle = network.networkHandle
                )
            }

            override fun onUnavailable() {
                applyTransition(
                    online = false,
                    networkHandle = null,
                    transportKey = "offline",
                    expectedCallback = this
                )
            }
        }

        synchronized(lock) {
            connectivityManager = cm
            registeredCallback = callback
        }
        val registered = runCatching {
            cm.registerDefaultNetworkCallback(callback)
            true
        }.getOrDefault(false)
        if (!registered) {
            synchronized(lock) {
                if (registeredCallback === callback) {
                    connectivityManager = null
                    registeredCallback = null
                }
            }
            started.set(false)
        } else {
            val stoppedDuringRegister = synchronized(lock) { registeredCallback !== callback }
            if (stoppedDuringRegister) {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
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
        // Waiters leave on several threads at once; Kotlin's removeAll would edit this list index by index.
        listeners.removeIf { it.first == id }
    }

    /** Returns at once while online; otherwise suspends until the network is back. */
    suspend fun awaitOnline() {
        val online = CompletableDeferred<Unit>()
        val id = addListener { snap, _ -> if (snap.isOnline) online.complete(Unit) }
        try {
            if (!isOnline) online.await()
        } finally {
            removeListener(id)
        }
    }

    /** Deterministic hook for unit testing offline -> online recovery and Wi-Fi <-> Cellular handoff. */
    fun simulateNetworkTransitionForTest(
        online: Boolean,
        transportKey: String = if (online) "wifi" else "offline",
        networkHandle: Long? = if (online) transportKey.hashCode().toLong() else null
    ) {
        applyTransition(online = online, networkHandle = networkHandle, transportKey = transportKey)
    }

    private fun applyTransition(
        online: Boolean,
        networkHandle: Long?,
        transportKey: String?,
        expectedCallback: ConnectivityManager.NetworkCallback? = null,
        staleOfflineGuardHandle: Long? = null
    ) {
        var didEpochAdvance = false
        var shouldNotify = false
        var diagReason: String? = null
        val nextSnap: Snapshot
        synchronized(lock) {
            if (expectedCallback != null && registeredCallback !== expectedCallback) {
                return
            }
            if (!online && staleOfflineGuardHandle != null) {
                val trackedHandle = currentNetworkHandle
                if (trackedHandle != null && staleOfflineGuardHandle != trackedHandle) {
                    return
                }
            }

            val prevOnline = currentOnline
            val prevHandle = currentNetworkHandle
            val prevTransport = currentTransportKey
            val resolvedTransport = when {
                !online -> "offline"
                transportKey != null -> transportKey
                prevOnline && prevHandle == networkHandle && prevTransport != "offline" -> prevTransport
                else -> "initial"
            }

            val first = !hasReceivedInitialCallback
            hasReceivedInitialCallback = true

            var reconnected = false
            var handleSwitched = false
            if (!first) {
                reconnected = !prevOnline && online
                handleSwitched = if (online && prevOnline) {
                    if (networkHandle != null && prevHandle != null) {
                        networkHandle != prevHandle
                    } else {
                        resolvedTransport != prevTransport &&
                            prevTransport != "initial" && prevTransport != "offline" &&
                            resolvedTransport != "initial" && resolvedTransport != "offline"
                    }
                } else {
                    false
                }
                if (reconnected || handleSwitched) {
                    epochCounter.incrementAndGet()
                    didEpochAdvance = true
                }
            }

            currentOnline = online
            currentNetworkHandle = if (online) networkHandle else null
            currentTransportKey = resolvedTransport
            shouldNotify = first || prevOnline != online || prevHandle != currentNetworkHandle || prevTransport != resolvedTransport || didEpochAdvance
            diagReason = when {
                !online && prevOnline -> "OFFLINE"
                reconnected -> "RECONNECTED"
                handleSwitched -> "HANDOFF"
                else -> null
            }
            nextSnap = Snapshot(
                isOnline = currentOnline,
                networkEpoch = epochCounter.get(),
                transportKey = currentTransportKey
            )
        }

        if (didEpochAdvance) {
            CloudTuneHttp.advanceNetworkEpoch()
        }
        diagReason?.let { reason ->
            CloudTuneDiagLog.record(
                level = if (nextSnap.isOnline) CloudTuneDiagLog.Level.INFO else CloudTuneDiagLog.Level.WARN,
                stage = "network",
                reasonCode = reason,
                networkEpoch = nextSnap.networkEpoch,
                transport = nextSnap.transportKey
            )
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
