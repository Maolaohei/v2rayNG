package com.v2ray.ang.ui.userasset

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.AssetUrlCache
import com.v2ray.ang.dto.entities.AssetUrlItem
import com.v2ray.ang.extension.concatUrl
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

internal data class AssetFileMetadata(val length: Long, val lastModified: Long)

internal data class UserAssetUiState(
    val assets: List<AssetUrlCache> = emptyList(),
    val fileMetadata: Map<String, AssetFileMetadata> = emptyMap()
)

/**
 * Synchronous, keyed single-flight helper for blocking APIs.
 *
 * The first caller executes [block]; concurrent callers for the same key wait for and receive
 * the same result or failure. The slot is always removed when the leader completes, so a later
 * call starts a fresh execution. Waiters that are interrupted stop waiting without cancelling
 * the leader and without leaving the slot occupied.
 */
internal class BlockingSingleFlight<K : Any, V : Any> {
    private class Flight<V : Any> {
        val result = CompletableFuture<V>()
    }

    private val lock = Any()
    private val flights = HashMap<K, Flight<V>>()

    fun execute(key: K, block: () -> V): V {
        val flight: Flight<V>
        val isLeader: Boolean
        synchronized(lock) {
            val existing = flights[key]
            if (existing != null) {
                flight = existing
                isLeader = false
            } else {
                flight = Flight()
                flights[key] = flight
                isLeader = true
            }
        }
        if (!isLeader) {
            return await(flight.result)
        }

        val value: V
        try {
            value = block()
        } catch (t: Throwable) {
            flight.result.completeExceptionally(t)
            synchronized(lock) {
                if (flights[key] === flight) flights.remove(key)
            }
            throw t
        }
        flight.result.complete(value)
        synchronized(lock) {
            if (flights[key] === flight) flights.remove(key)
        }
        return value
    }

    private fun await(result: CompletableFuture<V>): V {
        return try {
            result.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Interrupted while waiting for in-flight asset download")
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Error) throw cause
            if (cause is CancellationException) throw cause
            throw IllegalStateException("In-flight asset download failed", cause)
        }
    }
}

/**
 * Runs [download] for all [assets] with at most [maxConcurrency] downloads in flight.
 * Results preserve input order, one asset failure does not cancel its siblings, and
 * cancellation always propagates to the caller.
 */
internal suspend fun runAssetDownloadBatch(
    assets: List<AssetUrlCache>,
    maxConcurrency: Int,
    download: suspend (AssetUrlCache) -> Boolean
): UserAssetViewModel.GeoDownloadResult {
    if (assets.isEmpty()) {
        return UserAssetViewModel.GeoDownloadResult(0, 0, emptyList())
    }
    require(maxConcurrency > 0) { "maxConcurrency must be positive" }
    val permits = Semaphore(maxConcurrency)
    val results = coroutineScope {
        assets.map { asset ->
            async(Dispatchers.IO) {
                permits.withPermit {
                    try {
                        download(asset)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogUtil.e(
                            AppConfig.TAG,
                            "Failed to download asset: ${asset.assetUrl.remarks}",
                            e
                        )
                        false
                    }
                }
            }
        }.awaitAll()
    }
    val failedAssets = assets.filterIndexed { index, _ -> !results[index] }
        .map { it.assetUrl.remarks }
    return UserAssetViewModel.GeoDownloadResult(
        successCount = results.count { it },
        failureCount = failedAssets.size,
        failedAssets = failedAssets
    )
}

class UserAssetViewModel(application: Application) : BaseViewModel(application) {
    companion object {
        internal const val MAX_CONCURRENT_ASSET_DOWNLOADS = 3

        /** Process-wide so repeated taps from recreated ViewModels also share one download. */
        private val assetDownloads = BlockingSingleFlight<String, GeoDownloadResult>()
    }

    private val builtInGeoFiles = listOf(AppConfig.GEOSITE_DAT, AppConfig.GEOIP_DAT, AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT)

    private val _uiState = MutableStateFlow(UserAssetUiState())
    internal val uiState: StateFlow<UserAssetUiState> = _uiState.asStateFlow()
    private var reloadJob: Job? = null
    private val reloadLock = Any()
    private var reloadGeneration = 0L

    fun reload(geoFilesSource: String, extDir: File): Job {
        synchronized(reloadLock) {
            reloadJob?.cancel()
            val generation = ++reloadGeneration
            val job = viewModelScope.launch(Dispatchers.IO) {
                try {
                    val snapshot = buildAssetList(MmkvManager.decodeAssetUrls(), geoFilesSource)
                    val files = extDir.listFiles().orEmpty().associateBy { it.name }
                    val metadata = snapshot.mapNotNull { asset ->
                        files[asset.assetUrl.remarks]?.let { file ->
                            asset.guid to AssetFileMetadata(file.length(), file.lastModified())
                        }
                    }.toMap()
                    ensureActive()
                    synchronized(reloadLock) {
                        // Only the newest reload may publish; a stale job can never overwrite
                        // fresher state after it was cancelled.
                        if (generation == reloadGeneration) {
                            _uiState.value = UserAssetUiState(snapshot, metadata)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to reload user assets", e)
                }
            }
            reloadJob = job
            return job
        }
    }

    internal fun buildAssetList(
        decodedAssets: List<AssetUrlCache>?,
        geoFilesSource: String
    ): List<AssetUrlCache> {
        val savedAssets = decodedAssets ?: emptyList()
        val builtInItems = builtInGeoFiles
            .filter { geoFile -> savedAssets.none { it.assetUrl.remarks == geoFile } }
            .map {
                AssetUrlCache(
                    // Built-in rows have no persisted GUID; keep their UI identity across reloads.
                    "builtin:$it",
                    AssetUrlItem(
                        it,
                        String.format(AppConfig.GITHUB_DOWNLOAD_URL, geoFilesSource).concatUrl(it),
                        locked = true
                    )
                )
            }
        // Force update URL for geoip-only-cn-private.dat
        return (builtInItems + savedAssets).map { cache ->
            if (cache.assetUrl.remarks == AppConfig.GEOIP_ONLY_CN_PRIVATE_DAT) {
                cache.copy(
                    assetUrl = cache.assetUrl.copy(
                        url = AppConfig.GEOIP_ONLY_CN_PRIVATE_URL
                    )
                )
            } else {
                cache
            }
        }
    }

    /**
     * Downloads all configured geo assets into [extDir].
     *
     * Kept synchronous for API compatibility with existing callers. Repeated/concurrent calls
     * for the same directory join the in-flight batch and receive the same result. Assets are
     * downloaded with bounded concurrency; per-asset failures are reported in the result.
     */
    fun downloadGeoFiles(
        extDir: File,
        httpPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null
    ): GeoDownloadResult {
        val key = extDir.absolutePath
        return assetDownloads.execute(key) {
            runBlocking {
                downloadGeoFilesBounded(extDir, httpPort, proxyUsername, proxyPassword)
            }
        }
    }

    private suspend fun downloadGeoFilesBounded(
        extDir: File,
        httpPort: Int,
        proxyUsername: String?,
        proxyPassword: String?
    ): GeoDownloadResult {
        val snapshot = uiState.value.assets
        return runAssetDownloadBatch(snapshot, MAX_CONCURRENT_ASSET_DOWNLOADS) { cache ->
            val item = cache.assetUrl
            val portsToTry = if (httpPort == 0) listOf(0) else listOf(httpPort, 0)
            var downloaded = false
            for (port in portsToTry) {
                if (tryDownload(item, extDir, port, proxyUsername, proxyPassword)) {
                    downloaded = true
                    break
                }
            }
            downloaded
        }
    }

    private suspend fun tryDownload(
        item: AssetUrlItem,
        extDir: File,
        httpPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null
    ): Boolean {
        val targetTemp = File(extDir, item.remarks + "_temp")
        val target = File(extDir, item.remarks)
        try {
            currentCoroutineContext().ensureActive()
            val downloaded = HttpUtil.downloadToFile(
                UrlContentRequest(
                    url = item.url,
                    timeout = 15000,
                    httpPort = httpPort,
                    proxyUsername = proxyUsername,
                    proxyPassword = proxyPassword
                ),
                targetTemp
            )
            currentCoroutineContext().ensureActive()
            if (!downloaded) {
                targetTemp.delete()
                return false
            }
            if (!replaceAssetFile(targetTemp, target)) {
                LogUtil.e(AppConfig.TAG, "Failed to replace geo file: ${item.remarks}")
                return false
            }
            return true
        } catch (e: CancellationException) {
            // Never publish a partial temp file after cancellation.
            targetTemp.delete()
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to download geo file: ${item.remarks}", e)
            targetTemp.delete()
            return false
        }
    }

    internal fun replaceAssetFile(temp: File, target: File): Boolean {
        if (!temp.renameTo(target)) {
            temp.delete()
            return false
        }
        return true
    }

    data class GeoDownloadResult(
        val successCount: Int,
        val failureCount: Int,
        val failedAssets: List<String>
    )
}
