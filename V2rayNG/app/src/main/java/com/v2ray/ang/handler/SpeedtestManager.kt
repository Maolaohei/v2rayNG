package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Per-probe resource registry. Cancellation and the probe's own cleanup race to
 * unregister a resource, so each registered resource is closed exactly once.
 */
internal class RealPingProbeHandle {
    private val lock = Any()
    private var cancelled = false
    private val resources = IdentityHashMap<Closeable, Boolean>()

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun throwIfCancelled() {
        if (isCancelled) throw CancellationException("Real ping cancelled")
    }

    /**
     * Returns false when the handle was already cancelled. In that case the
     * handle closes [resource] itself before returning.
     */
    fun register(resource: Closeable): Boolean {
        val accepted = synchronized(lock) {
            if (cancelled) {
                false
            } else {
                resources[resource] = true
                true
            }
        }
        if (!accepted) closeQuietly(resource)
        return accepted
    }

    /**
     * Returns true only when this call removed the still-open resource. A false
     * result means cancellation already removed and closed it.
     */
    fun unregister(resource: Closeable): Boolean = synchronized(lock) {
        resources.remove(resource) != null
    }

    fun cancel() {
        val snapshot = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            resources.keys.toList().also { resources.clear() }
        }
        snapshot.forEach(::closeQuietly)
    }
}

private fun closeQuietly(resource: Closeable) {
    try {
        resource.close()
    } catch (_: Exception) {
        // Closing is best-effort cleanup; it must not replace the probe result
        // or prevent the remaining resources from being released.
    }
}

internal fun interface MonotonicNanoClock {
    fun nanoTime(): Long
}

internal interface ProbeSocket : Closeable {
    @Throws(IOException::class)
    fun connect(endpoint: InetSocketAddress, timeoutMs: Int)
}

internal fun interface ProbeSocketFactory {
    fun create(): ProbeSocket
}

/**
 * Resolves a host within [timeoutNanos]. Implementations must not wait longer
 * than the supplied budget and must honour [cancellation] when it is present.
 */
internal interface ProbeHostResolver {
    @Throws(IOException::class)
    fun resolve(host: String, timeoutNanos: Long, cancellation: RealPingProbeHandle?): InetAddress
}

internal data class SocketProbeRuntime(
    val clock: MonotonicNanoClock,
    val resolver: ProbeHostResolver,
    val socketFactory: ProbeSocketFactory,
) {
    companion object {
        internal val Default = SocketProbeRuntime(
            clock = SystemNanoClock,
            resolver = DnsProbeHostResolver,
            socketFactory = JavaProbeSocketFactory,
        )
    }
}

private object SystemNanoClock : MonotonicNanoClock {
    override fun nanoTime(): Long = System.nanoTime()
}

private class JavaProbeSocket : ProbeSocket {
    private val socket = Socket()

    override fun connect(endpoint: InetSocketAddress, timeoutMs: Int) {
        socket.connect(endpoint, timeoutMs)
    }

    override fun close() {
        socket.close()
    }
}

private object JavaProbeSocketFactory : ProbeSocketFactory {
    override fun create(): ProbeSocket = JavaProbeSocket()
}

/**
 * Platform DNS lookups cannot be forcibly stopped. Keep their damage bounded:
 * at most eight daemon workers, no unbounded queue, and idle threads expire.
 */
private object DnsLookupExecutor {
    private const val MAX_DNS_WORKERS = 8
    private const val KEEP_ALIVE_SECONDS = 30L
    private val threadNumber = AtomicInteger(1)

    private val executor = ThreadPoolExecutor(
        MAX_DNS_WORKERS,
        MAX_DNS_WORKERS,
        KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "RealPing-DNS-${threadNumber.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun submit(host: String): Future<Array<InetAddress>> {
        return executor.submit(Callable { InetAddress.getAllByName(host) })
    }
}

private object DnsProbeHostResolver : ProbeHostResolver {
    override fun resolve(
        host: String,
        timeoutNanos: Long,
        cancellation: RealPingProbeHandle?,
    ): InetAddress {
        cancellation?.throwIfCancelled()
        if (timeoutNanos <= 0L) {
            throw SocketTimeoutException("DNS lookup timed out for $host")
        }
        val future = try {
            DnsLookupExecutor.submit(host)
        } catch (e: RejectedExecutionException) {
            throw IOException("DNS lookup capacity exhausted", e)
        }
        val cancelFuture: Closeable? = if (cancellation == null) null else Closeable {
            future.cancel(true)
        }
        val registered = if (cancellation != null && cancelFuture != null) {
            if (!cancellation.register(cancelFuture)) {
                throw CancellationException("Real ping cancelled")
            }
            true
        } else {
            false
        }
        try {
            val addresses = try {
                future.get(timeoutNanos, TimeUnit.NANOSECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                throw SocketTimeoutException("DNS lookup timed out for $host").apply { initCause(e) }
            } catch (e: ExecutionException) {
                val cause = e.cause
                when (cause) {
                    is IOException -> throw cause
                    is RuntimeException -> throw cause
                    is Error -> throw cause
                    else -> throw IOException("DNS lookup failed for $host", cause)
                }
            } catch (e: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw InterruptedIOException("DNS lookup interrupted for $host").apply { initCause(e) }
            }
            return addresses.firstOrNull() ?: throw UnknownHostException(host)
        } finally {
            if (registered && cancelFuture != null && cancellation != null) {
                if (cancellation.unregister(cancelFuture)) closeQuietly(cancelFuture)
            }
        }
    }
}

private fun elapsedNanosSince(startNanos: Long, clock: MonotonicNanoClock): Long {
    return (clock.nanoTime() - startNanos).coerceAtLeast(0L)
}

private fun remainingTimeoutNanos(startNanos: Long, timeoutNanos: Long, clock: MonotonicNanoClock): Long {
    return timeoutNanos - elapsedNanosSince(startNanos, clock)
}

/**
 * Executes one TCP connection probe with one monotonic budget covering both
 * hostname resolution and connect. Socket creation happens after resolution, so
 * no socket exists on DNS failure. Every created socket is closed by either
 * this function or [RealPingProbeHandle], exactly once.
 *
 * A cancelled probe throws [CancellationException], including when socket
 * closure surfaces as an IOException. Ordinary failures return -1.
 */
internal fun measureSocketConnectTime(
    host: String,
    port: Int,
    timeoutMs: Int,
    cancellation: RealPingProbeHandle?,
    runtime: SocketProbeRuntime = SocketProbeRuntime.Default,
    onFailure: (Throwable) -> Unit = {},
): Long {
    if (host.isBlank() || port !in 1..65535 || timeoutMs <= 0) return -1L

    val start = runtime.clock.nanoTime()
    val totalTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    var socket: ProbeSocket? = null
    var registered = false

    try {
        cancellation?.throwIfCancelled()
        val lookupBudget = remainingTimeoutNanos(start, totalTimeoutNanos, runtime.clock)
        if (lookupBudget <= 0L) return -1L

        val address = runtime.resolver.resolve(host, lookupBudget, cancellation)
        cancellation?.throwIfCancelled()

        val connectBudgetNanos = remainingTimeoutNanos(start, totalTimeoutNanos, runtime.clock)
        val connectTimeoutMs = TimeUnit.NANOSECONDS.toMillis(connectBudgetNanos)
        if (connectTimeoutMs <= 0L) return -1L
        cancellation?.throwIfCancelled()

        val probeSocket = runtime.socketFactory.create()
        socket = probeSocket
        if (cancellation != null) {
            registered = cancellation.register(probeSocket)
            if (!registered) throw CancellationException("Real ping cancelled")
        }
        cancellation?.throwIfCancelled()

        probeSocket.connect(
            InetSocketAddress(address, port),
            connectTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        cancellation?.throwIfCancelled()

        val elapsedNanos = elapsedNanosSince(start, runtime.clock)
        if (elapsedNanos > totalTimeoutNanos) return -1L
        return TimeUnit.NANOSECONDS.toMillis(elapsedNanos)
    } catch (e: CancellationException) {
        throw e
    } catch (e: InterruptedException) {
        if (cancellation?.isCancelled == true) {
            throw CancellationException("Real ping cancelled").apply { initCause(e) }
        }
        Thread.currentThread().interrupt()
        onFailure(e)
        return -1L
    } catch (e: Exception) {
        if (cancellation?.isCancelled == true) {
            throw CancellationException("Real ping cancelled").apply { initCause(e) }
        }
        onFailure(e)
        return -1L
    } finally {
        val ownedSocket = socket
        if (ownedSocket != null) {
            val closeHere = when {
                cancellation == null -> true
                registered -> cancellation.unregister(ownedSocket)
                else -> false // Registration was refused and the handle closed it.
            }
            if (closeHere) closeQuietly(ownedSocket)
        }
    }
}

object SpeedtestManager {
    private const val REMOTE_INFO_TIMEOUT_MS = 5000L

    data class RemoteEndpointInfo(
        val country: String?,
        val ipAddress: String?,
    )

    /**
     * Measures the time taken to establish a TCP connection to a given URL and port.
     *
     * @param url The URL to connect to.
     * @param port The port to connect to.
     * @return The connection time in milliseconds, or -1 if the connection failed.
     */
    fun socketConnectTime(url: String, port: Int, timeoutMs: Int = 1500): Long {
        return measureSocketConnectTime(
            host = url,
            port = port,
            timeoutMs = timeoutMs,
            cancellation = null,
            onFailure = { e ->
                when (e) {
                    is UnknownHostException -> LogUtil.e(AppConfig.TAG, "Unknown host: $url", e)
                    is IOException -> LogUtil.e(AppConfig.TAG, "socketConnectTime IOException: ${e.message}")
                    else -> LogUtil.e(AppConfig.TAG, "Failed to establish socket connection to $url:$port", e)
                }
            }
        )
    }

    internal fun socketConnectTime(
        url: String,
        port: Int,
        timeoutMs: Int,
        cancellation: RealPingProbeHandle,
    ): Long {
        return measureSocketConnectTime(
            host = url,
            port = port,
            timeoutMs = timeoutMs,
            cancellation = cancellation,
            onFailure = { e ->
                if (!cancellation.isCancelled) {
                    LogUtil.e(AppConfig.TAG, "socketConnectTime failed for $url:$port: ${e.message}")
                }
            }
        )
    }

    fun getRemoteIPInfo(): RemoteEndpointInfo? {
        val url = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)
            .takeIf { !it.isNullOrBlank() } ?: AppConfig.IP_API_URL

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()
        val httpPort = SettingsManager.getHttpPort()
        if (httpPort == 0) return null
        val content = fetchRemoteInfo(url, httpPort, proxyUsername, proxyPassword) ?: return null
        return parseRemoteEndpointInfo(content)
    }

    internal fun parseRemoteEndpointInfo(content: String): RemoteEndpointInfo? {
        val ipInfo = JsonUtil.fromJsonSafe(content, IPAPIInfo::class.java) ?: return null

        val ip = listOf(
            ipInfo.ip,
            ipInfo.clientIp,
            ipInfo.ip_addr,
            ipInfo.query
        ).firstOrNull { !it.isNullOrBlank() }

        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code
        ).firstOrNull { !it.isNullOrBlank() }

        return RemoteEndpointInfo(
            country = country,
            ipAddress = ip,
        )
    }

    /**
     * One-shot OkHttp clients own a dispatcher and a connection pool. Close the
     * response, evict its connections and stop its dispatcher on every path.
     */
    private fun fetchRemoteInfo(
        url: String,
        httpPort: Int,
        proxyUsername: String?,
        proxyPassword: String?,
    ): String? {
        val parsedUrl = url.toHttpUrlOrNull() ?: return null
        val hasProxyCredentials = !proxyUsername.isNullOrBlank() && !proxyPassword.isNullOrBlank()
        val client = OkHttpClient.Builder()
            .connectTimeout(REMOTE_INFO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(REMOTE_INFO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(REMOTE_INFO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(REMOTE_INFO_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(AppConfig.LOOPBACK, httpPort)))
            .apply {
                if (hasProxyCredentials) {
                    proxyAuthenticator { _, response ->
                        if (response.request.header("Proxy-Authorization") != null) {
                            null
                        } else {
                            response.request.newBuilder()
                                .header("Proxy-Authorization", Credentials.basic(proxyUsername.orEmpty(), proxyPassword.orEmpty()))
                                .build()
                        }
                    }
                }
            }
            .build()
        val requestBuilder = Request.Builder()
            .url(parsedUrl)
            .get()
            .header("Connection", "close")
        if (hasProxyCredentials) {
            requestBuilder.header("Proxy-Authorization", Credentials.basic(proxyUsername.orEmpty(), proxyPassword.orEmpty()))
        }

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    LogUtil.w(AppConfig.TAG, "Failed to get URL content, code=${response.code}")
                    return null
                }
                response.body?.string()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to get URL content", e)
            null
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
