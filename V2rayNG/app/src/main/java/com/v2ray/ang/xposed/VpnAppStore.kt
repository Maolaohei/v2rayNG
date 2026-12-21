package com.v2ray.ang.xposed

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import com.v2ray.ang.BuildConfig
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.CountDownLatch

/**
 * Pure per-key single-flight TTL cache.
 *
 * - Fresh entries are returned without locking callers for long.
 * - Expired entries are refreshed by exactly one loader per key; concurrent
 *   callers wait for that flight and share its result.
 * - A loader returns null (or throws) on failure. Failure never replaces a
 *   previous successful entry and is never cached itself. Callers of the failed
 *   flight receive the last successful value as a degraded fallback (or null if
 *   none exists); the next call retries immediately.
 * - [invalidateAll] advances a generation. A load started for an older
 *   generation is discarded and its waiters retry in the new generation.
 */
internal class SingleFlightExpiryCache<K : Any, V : Any>(
    private val ttlMs: Long,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private class Entry<V : Any>(val loadedAt: Long, val value: V)

    private class Flight<V : Any>(val generation: Long) {
        val latch = CountDownLatch(1)

        @Volatile
        var result: V? = null
    }

    private class Outcome<V : Any>(val matchesGeneration: Boolean, val value: V?)

    private val lock = Any()
    private val entries = HashMap<K, Entry<V>>()
    private val flights = HashMap<K, Flight<V>>()
    private var generation = 0L

    fun get(key: K, loader: () -> V?): V? {
        while (true) {
            var leader: Flight<V>? = null
            var waiter: Flight<V>? = null
            synchronized(lock) {
                val now = clockMs()
                val cached = entries[key]
                if (cached != null && isFresh(cached.loadedAt, now)) {
                    return cached.value
                }
                val active = flights[key]
                if (active != null) {
                    waiter = active
                } else {
                    val started = Flight<V>(generation)
                    flights[key] = started
                    leader = started
                }
            }

            val leaderFlight = leader
            if (leaderFlight != null) {
                val loaded = try {
                    loader()
                } catch (_: Throwable) {
                    null
                }
                val outcome = synchronized(lock) {
                    val matches = generation == leaderFlight.generation
                    var value: V? = null
                    if (matches) {
                        if (loaded != null) {
                            entries[key] = Entry(clockMs(), loaded)
                            value = loaded
                        } else {
                            // Preserve the old successful entry for fallback/retry.
                            value = entries[key]?.value
                        }
                        leaderFlight.result = value
                    }
                    if (flights[key] === leaderFlight) {
                        flights.remove(key)
                    }
                    leaderFlight.latch.countDown()
                    Outcome(matches, value)
                }
                if (outcome.matchesGeneration) {
                    return outcome.value
                }
                continue
            }

            val waiting = waiter!!
            try {
                waiting.latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return synchronized(lock) {
                    if (generation == waiting.generation) waiting.result else null
                }
            }
            val outcome = synchronized(lock) {
                if (generation == waiting.generation) {
                    Outcome(true, waiting.result)
                } else {
                    Outcome(false, null)
                }
            }
            if (outcome.matchesGeneration) {
                return outcome.value
            }
        }
    }

    fun invalidateAll() {
        synchronized(lock) {
            generation++
            entries.clear()
        }
    }

    private fun isFresh(loadedAt: Long, now: Long): Boolean =
        ttlMs > 0L && now >= loadedAt && now - loadedAt < ttlMs
}

object VpnAppStore {
    private const val PER_USER_RANGE = 100000
    private const val REFRESH_INTERVAL_MS = 60_000L
    private const val UID_CACHE_MS = 5_000L

    private val vpnPackagesCache = SingleFlightExpiryCache<Int, Set<String>>(REFRESH_INTERVAL_MS)
    private val uidVpnCache = SingleFlightExpiryCache<Int, Boolean>(UID_CACHE_MS)
    private val uidPackagesCache = SingleFlightExpiryCache<Int, List<String>>(UID_CACHE_MS)

    private val appGlobalsClass by lazy { Class.forName("android.app.AppGlobals") }
    private val getPackageManagerMethod by lazy { appGlobalsClass.getMethod("getPackageManager") }

    @Volatile
    private var getPackagesForUidMethod: Method? = null
    @Volatile
    private var getInstalledPackagesMethodLong: Method? = null
    @Volatile
    private var getInstalledPackagesMethodInt: Method? = null
    @Volatile
    private var getListMethod: Method? = null

    fun isVpnUid(uid: Int): Boolean {
        val cached = uidVpnCache.get(uid) {
            val callerPackages = getPackagesForUidChecked(uid) ?: return@get null
            val userId = uid / PER_USER_RANGE
            val vpnSet = getVpnPackages(userId) ?: return@get null
            callerPackages.any { vpnSet.contains(it) }
        }
        return cached ?: false
    }

    fun isVpnPackage(packageName: String, userId: Int): Boolean =
        getVpnPackages(userId)?.contains(packageName) ?: false

    fun isVpnUidExcludeSelf(uid: Int): Boolean {
        val packages = getPackagesForUidChecked(uid) ?: return false
        if (packages.contains(BuildConfig.APPLICATION_ID)) {
            return false
        }
        val userId = uid / PER_USER_RANGE
        val vpnSet = getVpnPackages(userId) ?: return false
        return packages.any { vpnSet.contains(it) }
    }

    fun getPackagesForUid(uid: Int): List<String> {
        return uidPackagesCache.get(uid) { loadPackagesForUid(uid) } ?: emptyList()
    }

    /** Drop all successful cache entries and prevent in-flight old-generation results from publishing. */
    fun invalidateAll() {
        vpnPackagesCache.invalidateAll()
        uidVpnCache.invalidateAll()
        uidPackagesCache.invalidateAll()
    }

    private fun getPackagesForUidChecked(uid: Int): List<String>? =
        uidPackagesCache.get(uid) { loadPackagesForUid(uid) }

    private fun getVpnPackages(userId: Int): Set<String>? {
        return vpnPackagesCache.get(userId) {
            val refreshed = scanVpnPackages(userId) ?: return@get null
            // VPN state changed: don't let 5-second per-UID decisions linger.
            uidVpnCache.invalidateAll()
            refreshed
        }
    }

    /** @return VPN packages, or null when scanning failed. Empty is a valid successful result. */
    private fun scanVpnPackages(userId: Int): Set<String>? {
        return binderLocalScope {
            val pm = getPackageManager() ?: return@binderLocalScope null
            val flags = PackageManager.MATCH_DISABLED_COMPONENTS or
                PackageManager.MATCH_DIRECT_BOOT_AWARE or
                PackageManager.MATCH_DIRECT_BOOT_UNAWARE or
                PackageManager.GET_SERVICES
            val packages = getInstalledPackagesCompat(pm, flags.toLong(), userId)
                ?: return@binderLocalScope null
            val result = HashSet<String>()
            for (pkg in packages) {
                val appInfo = pkg.applicationInfo ?: continue
                if (isSystemApp(appInfo)) continue
                val services = pkg.services ?: continue
                if (services.any { it.permission == Manifest.permission.BIND_VPN_SERVICE }) {
                    result.add(pkg.packageName)
                }
            }
            HookErrorStore.d("VpnAppStore", "VPN apps refreshed user=$userId count=${result.size}")
            result
        }
    }

    /** @return installed packages, or null when either reflection/list-unwrapping path failed. */
    private fun getInstalledPackagesCompat(pm: Any, flags: Long, userId: Int): List<PackageInfo>? {
        val result = try {
            val method = getInstalledPackagesMethodLong ?: run {
                pm.javaClass.getMethod(
                    "getInstalledPackages",
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).also { getInstalledPackagesMethodLong = it }
            }
            method.invoke(pm, flags, userId)
        } catch (_: Throwable) {
            try {
                val method = getInstalledPackagesMethodInt ?: run {
                    pm.javaClass.getMethod(
                        "getInstalledPackages",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).also { getInstalledPackagesMethodInt = it }
                }
                method.invoke(pm, flags.toInt(), userId)
            } catch (e: Throwable) {
                HookErrorStore.e("VpnAppStore", "getInstalledPackages failed", e)
                return null
            }
        }
        return unwrapParceledListSlice(result)
    }

    private fun loadPackagesForUid(uid: Int): List<String>? = binderLocalScope {
        val pm = getPackageManager() ?: return@binderLocalScope null
        try {
            val method = getPackagesForUidMethod ?: run {
                pm.javaClass.getMethod("getPackagesForUid", Int::class.javaPrimitiveType).also {
                    getPackagesForUidMethod = it
                }
            }
            when (val raw = method.invoke(pm, uid)) {
                is Array<*> -> Collections.unmodifiableList(raw.filterIsInstance<String>())
                is List<*> -> Collections.unmodifiableList(raw.filterIsInstance<String>())
                else -> emptyList()
            }
        } catch (e: Throwable) {
            HookErrorStore.e("VpnAppStore", "getPackagesForUid failed for uid=$uid", e)
            null
        }
    }

    private fun isSystemApp(info: ApplicationInfo): Boolean = info.flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
        info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0

    private fun getPackageManager(): Any? = try {
        getPackageManagerMethod.invoke(null)
    } catch (e: Throwable) {
        HookErrorStore.e("VpnAppStore", "getPackageManager failed", e)
        null
    }

    private inline fun <T> binderLocalScope(block: () -> T): T {
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun unwrapParceledListSlice(raw: Any?): List<PackageInfo>? {
        if (raw == null) return null
        if (raw is List<*>) {
            return raw.filterIsInstance<PackageInfo>()
        }
        return try {
            val method = getListMethod ?: run {
                raw.javaClass.getMethod("getList").also { getListMethod = it }
            }
            val list = method.invoke(raw)
            if (list is List<*>) {
                list.filterIsInstance<PackageInfo>()
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
