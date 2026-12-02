package com.gosu.cloudtune.core

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

/**
 * Shared OkHttp client & epoch-tagged active Call registry for CloudTune Android.
 *
 * - Provides HTTP/2 + HTTP/1.1 connection pooling, clean TLS/SNI on Android 12–16,
 *   and zero-reflection native [Call.cancel] abort semantics.
 * - Supports cancelling all in-flight calls belonging to an older network epoch
 *   on Wi-Fi <-> cellular transitions so stale connections release transfer permits immediately.
 */
object CloudTuneHttp {
    private val networkEpochCounter = AtomicLong(1L)
    private val activeCalls = ConcurrentHashMap<Call, Long>()

    val sharedConnectionPool: ConnectionPool = ConnectionPool(12, 25L, TimeUnit.SECONDS)

    private val sharedDispatcher: Dispatcher = Dispatcher().apply {
        maxRequests = 96
        maxRequestsPerHost = 36
    }

    val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedConnectionPool)
        .dispatcher(sharedDispatcher)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(20L, TimeUnit.SECONDS)
        .readTimeout(30L, TimeUnit.SECONDS)
        .writeTimeout(30L, TimeUnit.SECONDS)
        .build()

    val apiClient: OkHttpClient = baseClient

    val retryableGetClient: OkHttpClient = baseClient.newBuilder()
        .retryOnConnectionFailure(true)
        .build()

    val mediaClient: OkHttpClient = baseClient.newBuilder()
        .retryOnConnectionFailure(true)
        .connectTimeout(20L, TimeUnit.SECONDS)
        .readTimeout(25L, TimeUnit.SECONDS)
        .writeTimeout(25L, TimeUnit.SECONDS)
        .build()

    val updateCheckClient: OkHttpClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .connectTimeout(10L, TimeUnit.SECONDS)
        .readTimeout(15L, TimeUnit.SECONDS)
        .writeTimeout(15L, TimeUnit.SECONDS)
        .build()

    val currentNetworkEpoch: Long
        get() = networkEpochCounter.get()

    internal fun registerActiveCall(call: Call, epoch: Long = currentNetworkEpoch) {
        activeCalls[call] = epoch
        // Re-check after map insertion so a concurrent onNetworkEpochAdvanced() never leaves a stale Call uncancelled.
        if (epoch < networkEpochCounter.get()) {
            if (activeCalls.remove(call) != null) {
                runCatching { call.cancel() }
            }
        }
    }

    internal fun unregisterActiveCall(call: Call) {
        activeCalls.remove(call)
    }

    /**
     * Atomically increments the global monotonic network epoch, cancels all active calls started
     * on older epochs, and evicts idle pooled connections bound to the previous interface.
     */
    fun advanceNetworkEpoch(): Long {
        val nextEpoch = networkEpochCounter.incrementAndGet()
        cancelCallsOlderThan(nextEpoch)
        return nextEpoch
    }

    /**
     * Advances network epoch and immediately cancels all in-flight calls started on older epochs,
     * then evicts idle pooled connections bound to the previous interface.
     */
    fun onNetworkEpochAdvanced(newEpoch: Long): Int {
        var prev = networkEpochCounter.get()
        while (newEpoch > prev) {
            if (networkEpochCounter.compareAndSet(prev, newEpoch)) break
            prev = networkEpochCounter.get()
        }
        return cancelCallsOlderThan(newEpoch)
    }

    fun cancelCallsOlderThan(epochThreshold: Long): Int {
        var cancelled = 0
        val iter = activeCalls.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value < epochThreshold) {
                iter.remove()
                runCatching { entry.key.cancel() }
                cancelled += 1
            }
        }
        runCatching { sharedConnectionPool.evictAll() }
        return cancelled
    }

    fun evictIdleConnections() {
        runCatching { sharedConnectionPool.evictAll() }
    }

    internal fun activeCallCountForTest(): Int = activeCalls.size
}

internal fun dispatchNetworkAbort(action: () -> Unit) {
    runCatching {
        Dispatchers.IO.dispatch(EmptyCoroutineContext) {
            runCatching { action() }
        }
    }.onFailure {
        runCatching { action() }
    }
}

@OptIn(InternalCoroutinesApi::class)
internal suspend fun <T> runWithImmediateCancelAbort(
    onCancelAbort: () -> Unit,
    block: suspend (AtomicBoolean) -> T
): T {
    val ctx = currentCoroutineContext()
    ctx.ensureActive()
    val finishedNormally = AtomicBoolean(false)
    val aborted = AtomicBoolean(false)
    val handle = ctx[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null && !finishedNormally.get() && aborted.compareAndSet(false, true)) {
            dispatchNetworkAbort(onCancelAbort)
        }
    }
    return try {
        val result = block(aborted)
        if (!ctx.isActive || aborted.get()) {
            if (aborted.compareAndSet(false, true)) {
                dispatchNetworkAbort(onCancelAbort)
            }
            ctx.ensureActive()
        }
        finishedNormally.set(true)
        result
    } catch (t: Throwable) {
        val cancelled = t is CancellationException || !ctx.isActive || aborted.get()
        finishedNormally.set(true)
        if (cancelled) {
            if (aborted.compareAndSet(false, true)) {
                dispatchNetworkAbort(onCancelAbort)
            }
            ctx.ensureActive()
        }
        throw t
    } finally {
        handle?.dispose()
    }
}
