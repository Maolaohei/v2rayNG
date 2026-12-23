package com.v2ray.ang.handler

import android.content.Context
import android.graphics.Bitmap
import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.dto.entities.SubscriptionUsageInfo
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isNotNullEmpty
import com.v2ray.ang.fmt.CustomFmt
import com.v2ray.ang.fmt.CustomOutboundFmt
import com.v2ray.ang.fmt.Hysteria2Fmt
import com.v2ray.ang.fmt.MasqueFmt
import com.v2ray.ang.fmt.ShadowsocksFmt
import com.v2ray.ang.fmt.SocksFmt
import com.v2ray.ang.fmt.TrojanFmt
import com.v2ray.ang.fmt.V2rayNFmt
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.fmt.VmessFmt
import com.v2ray.ang.fmt.WireguardFmt
import com.v2ray.ang.util.Base64Util
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.QRCodeDecoder
import com.v2ray.ang.util.Utils
import okhttp3.Headers
import java.net.URI
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException

internal data class ParsedProfile(
    val profile: ProfileItem,
    val rawConfig: String? = null,
)

/**
 * Computes a stable fingerprint for one parsed subscription entry and plans the minimal
 * refresh when a subscription is fetched again.
 *
 * The comparison deliberately ignores fields that are regenerated on every parse
 * (addedTime, configVersion, subscriptionId) while keeping every connection-relevant field
 * and the raw custom-config payload. Entries whose content did not change keep their GUID,
 * which preserves test results, selection and group membership; entries that changed or
 * expired are replaced exactly like a full refresh.
 */
internal object SubscriptionRefreshPlanner {

    internal data class Plan(
        val profiles: LinkedHashMap<String, ProfileItem>,
        val rawConfigs: LinkedHashMap<String, String>,
        val finalIndex: List<String>,
        val createdGuids: List<String>,
        val expiredGuids: List<String>,
        val needsProfileWrite: Boolean,
        val needsIndexWrite: Boolean,
    ) {
        val needsWrite: Boolean get() = needsProfileWrite || needsIndexWrite
    }

    fun fingerprint(profile: ProfileItem, rawConfig: String?): String {
        val normalized = profile.copy(
            configVersion = 0,
            subscriptionId = "",
            addedTime = 0L,
        )
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(JsonUtil.toJson(normalized).toByteArray(Charsets.UTF_8))
        // Length-prefix the raw payload so an empty raw config is distinct from a missing one.
        if (rawConfig != null) {
            digest.update(1.toByte())
            digest.update(rawConfig.toByteArray(Charsets.UTF_8))
        } else {
            digest.update(0.toByte())
        }
        return digest.digest().joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }

    fun plan(
        existingGuids: List<String>,
        existingProfiles: Map<String, ProfileItem?>,
        existingRawConfigs: Map<String, String?>,
        parsed: List<ParsedProfile>,
        newGuid: () -> String,
    ): Plan {
        val oldIndex = existingGuids.distinct()
        val reusable = HashMap<String, ArrayDeque<String>>()
        // saveServerProfiles stores parsed order reversed at the front of the group index.
        // Traversing the old index bottom-up recovers parse order, which keeps FIFO matching
        // for duplicate identical entries stable across refreshes (and therefore a no-op).
        for (guid in oldIndex.asReversed()) {
            val oldProfile = existingProfiles[guid] ?: continue
            val fingerprint = fingerprint(oldProfile, existingRawConfigs[guid])
            reusable.getOrPut(fingerprint) { ArrayDeque() }.addLast(guid)
        }

        val profiles = LinkedHashMap<String, ProfileItem>()
        val rawConfigs = LinkedHashMap<String, String>()
        val created = ArrayList<String>()
        for (item in parsed) {
            val fingerprint = fingerprint(item.profile, item.rawConfig)
            val queue = reusable[fingerprint]
            val guid = if (queue != null && queue.isNotEmpty()) {
                queue.removeFirst()
            } else {
                newGuid().also { created.add(it) }
            }
            profiles[guid] = item.profile
            item.rawConfig?.let { rawConfigs[guid] = it }
        }

        val keptGroups = ProfileReplacement.findKeptGroups(
            replacedProfiles = oldIndex.associateWith { existingProfiles[it] },
            profiles = profiles.values,
        )
        val finalIndex = ArrayList<String>(keptGroups.size + profiles.size)
        val indexed = HashSet<String>()
        keptGroups.forEach { guid ->
            if (indexed.add(guid)) finalIndex.add(guid)
        }
        // MmkvManager.saveServerProfiles inserts every new GUID at the head of the list.
        profiles.keys.forEach { guid ->
            if (indexed.add(guid)) finalIndex.add(0, guid)
        }

        val expired = oldIndex.filter { it !in indexed }
        val needsProfileWrite = created.isNotEmpty() || expired.isNotEmpty()
        val needsIndexWrite = finalIndex != existingGuids
        return Plan(
            profiles = profiles,
            rawConfigs = rawConfigs,
            finalIndex = finalIndex,
            createdGuids = created,
            expiredGuids = expired,
            needsProfileWrite = needsProfileWrite,
            needsIndexWrite = needsIndexWrite,
        )
    }
}

object AngConfigManager {

    // Parser mapping for different config types (lazy initialized)
    private val configFmtParsers: Map<String, (String) -> ProfileItem?> by lazy {
        mapOf(
            EConfigType.VMESS.protocolScheme to VmessFmt::parse,
            EConfigType.SHADOWSOCKS.protocolScheme to ShadowsocksFmt::parse,
            EConfigType.SOCKS.protocolScheme to SocksFmt::parse,
            AppConfig.SOCKS4 to SocksFmt::parse,
            AppConfig.SOCKS5 to SocksFmt::parse,
            EConfigType.TROJAN.protocolScheme to TrojanFmt::parse,
            EConfigType.VLESS.protocolScheme to VlessFmt::parse,
            EConfigType.WIREGUARD.protocolScheme to WireguardFmt::parse,
            EConfigType.HYSTERIA2.protocolScheme to Hysteria2Fmt::parse,
            EConfigType.MASQUE.protocolScheme to MasqueFmt::parse,
            AppConfig.HY2 to Hysteria2Fmt::parse,
        )
    }

    /**
     * Shares the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun share2Clipboard(context: Context, guid: String): Int {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return -1
            }

            Utils.setClipboard(context, conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares non-custom configurations to the clipboard.
     *
     * @param context The context.
     * @param serverList The list of server GUIDs.
     * @return The number of configurations shared.
     */
    fun shareNonCustomConfigsToClipboard(context: Context, serverList: List<String>): Int {
        try {
            val sb = StringBuilder()
            for (guid in serverList) {
                val url = shareConfig(guid)
                if (TextUtils.isEmpty(url)) {
                    continue
                }
                sb.append(url)
                sb.appendLine()
            }
            if (sb.count() > 0) {
                Utils.setClipboard(context, sb.toString())
            }
            return sb.lines().count() - 1
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share non-custom configs to clipboard", e)
            return -1
        }
    }

    /**
     * Shares the configuration as a QR code.
     *
     * @param guid The GUID of the configuration.
     * @return The QR code bitmap.
     */
    fun share2QRCode(guid: String): Bitmap? {
        try {
            val conf = shareConfig(guid)
            if (TextUtils.isEmpty(conf)) {
                return null
            }
            return QRCodeDecoder.createQRCode(conf)

        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config as QR code", e)
            return null
        }
    }

    /**
     * Shares the full content of the configuration to the clipboard.
     *
     * @param context The context.
     * @param guid The GUID of the configuration.
     * @return The result code.
     */
    fun shareFullContent2Clipboard(context: Context, guid: String?): Int {
        try {
            if (guid == null) return -1
            val result = CoreConfigManager.getV2rayConfig(context, guid)
            if (result.status) {
                Utils.setClipboard(context, result.content)
            } else {
                return -1
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share full content to clipboard", e)
            return -1
        }
        return 0
    }

    /**
     * Shares the configuration.
     *
     * @param guid The GUID of the configuration.
     * @return The configuration string.
     */
    private fun shareConfig(guid: String): String {
        try {
            val config = MmkvManager.decodeServerConfig(guid) ?: return ""

            return config.configType.protocolScheme + when (config.configType) {
                EConfigType.VMESS -> VmessFmt.toUri(config)
                EConfigType.SHADOWSOCKS -> ShadowsocksFmt.toUri(config)
                EConfigType.SOCKS -> SocksFmt.toUri(config)
                EConfigType.VLESS -> VlessFmt.toUri(config)
                EConfigType.TROJAN -> TrojanFmt.toUri(config)
                EConfigType.WIREGUARD -> WireguardFmt.toUri(config)
                EConfigType.HYSTERIA2 -> Hysteria2Fmt.toUri(config)
                EConfigType.MASQUE -> MasqueFmt.toUri(config)
                else -> {}
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to share config for GUID: $guid", e)
            return ""
        }
    }

    /**
     * Imports a batch of configurations.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return A pair containing the number of configurations and subscriptions imported.
     */
    fun importBatchConfig(server: String?, subid: String, append: Boolean): Pair<Int, Int> {
        return try {
            var count = parseBatchConfig(Base64Util.decode(server), subid, append)
            if (count <= 0) {
                count = parseBatchConfig(server, subid, append)
            }
            if (count <= 0) {
                count = parseCustomConfigServer(server, subid, append)
            }

            var countSub = parseBatchSubscription(server)
            if (countSub <= 0) {
                countSub = parseBatchSubscription(Base64Util.decode(server))
            }
            if (countSub > 0) {
                updateConfigViaSubAll()
            }

            count to countSub
        } catch (e: ProfileStorageException) {
            LogUtil.e(AppConfig.TAG, "Failed to store imported profiles", e)
            0 to 0
        }
    }

    /**
     * Parses a batch of subscriptions.
     *
     * @param servers The servers string.
     * @return The number of subscriptions parsed.
     */
    private fun parseBatchSubscription(servers: String?): Int {
        try {
            if (servers == null) {
                return 0
            }

            var count = 0
            servers.lines()
                .distinct()
                .forEach { str ->
                    if (Utils.isValidSubUrl(str)) {
                        count += importUrlAsSubscription(str)
                    }
                }
            return count
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch subscription", e)
        }
        return 0
    }

    /**
     * Parses a batch of configurations.
     *
     * @param servers The servers string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseBatchConfig(servers: String?, subid: String, append: Boolean): Int {
        val allConfigs = parseShareProfiles(servers, subid)
        if (allConfigs.isNotEmpty()) {
            commitProfiles(allConfigs, subid, append)
        }
        return allConfigs.size
    }

    /**
     * Parses share-link style configs without writing anything to storage.
     */
    private fun parseShareProfiles(servers: String?, subid: String): List<ParsedProfile> {
        try {
            if (servers == null) {
                return emptyList()
            }
            val subItem = MmkvManager.decodeSubscription(subid)

            // Parse all configs first (no I/O during parsing)
            val configs = mutableListOf<ProfileItem>()
            val v2raynLines = mutableListOf<String>()

            servers.lines()
                .distinct()
                .reversed()
                .forEach {
                    if (it.startsWith(AppConfig.V2RAYNFMTS, ignoreCase = true)) {
                        v2raynLines.add(it)
                    } else {
                        val config = parseConfig(it, subid, subItem)
                        if (config != null) {
                            configs.add(config)
                        }
                    }
                }

            val v2raynConfigs = V2rayNFmt.parse(v2raynLines, subid)
            val allConfigs = v2raynConfigs + configs

            return allConfigs.map(::ParsedProfile)
        } catch (e: ProfileStorageException) {
            throw e
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse batch config", e)
        }
        return emptyList()
    }

    /**
     * Commits parsed profiles before removing the profiles they replace.
     *
     * @param configs The parsed profiles to save.
     * @param subid The subscription ID; blank for an import without a subscription, which replaces nothing.
     * @param append Whether to append to the existing server list.
     */
    private fun commitProfiles(
        configs: List<ParsedProfile>,
        subid: String,
        append: Boolean,
    ) {
        val keyToProfile = linkedMapOf<String, ProfileItem>()
        val rawConfigs = mutableMapOf<String, String>()

        configs.forEach { parsed ->
            val key = Utils.getUuid()
            keyToProfile[key] = parsed.profile
            parsed.rawConfig?.let { raw -> rawConfigs[key] = raw }
        }

        MmkvManager.saveServerProfiles(
            profiles = keyToProfile,
            rawConfigs = rawConfigs,
            subscriptionId = subid,
            // A blank subid stores into the default group, whose profiles no subscription can restore.
            append = append || subid.isBlank(),
        )
    }

    /**
     * Parses a custom configuration server.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseCustomConfigServer(server: String?, subid: String, append: Boolean): Int {
        val configs = parseCustomProfiles(server, subid)
        if (configs.isNotEmpty()) {
            commitProfiles(configs, subid, append)
        }
        return configs.size
    }

    /**
     * Parses custom JSON/outbound/WireGuard configs without writing anything to storage.
     */
    private fun parseCustomProfiles(server: String?, subid: String): List<ParsedProfile> {
        if (server == null) {
            return emptyList()
        }
        if (server.contains("inbounds")
            && server.contains("outbounds")
            && server.contains("routing")
        ) {
            try {
                val serverList: Array<Any> =
                    JsonUtil.fromJson(server, Array<Any>::class.java) ?: arrayOf()

                if (serverList.isNotEmpty()) {
                    val configs = serverList.reversed().map { srv ->
                        val config = CustomFmt.parse(JsonUtil.toJson(srv))
                        config.subscriptionId = subid
                        config.description = generateDescription(config)
                        ParsedProfile(
                            profile = config,
                            rawConfig = JsonUtil.toJsonPretty(srv) ?: "",
                        )
                    }
                    return configs
                }
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server JSON array", e)
            }

            try {
                // For compatibility
                val config = CustomFmt.parse(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                return listOf(ParsedProfile(config, server))
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom config server as single config", e)
            }
            return emptyList()
        } else if (!server.contains("outbounds") && server.contains("protocol")) {
            try {
                val (config, rawOutbound) = CustomOutboundFmt.parse(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                return listOf(ParsedProfile(config, rawOutbound))
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse custom outbound", e)
            }
            return emptyList()
        } else if (server.startsWith("[Interface]") && server.contains("[Peer]")) {
            try {
                val config = WireguardFmt.parseWireguardConfFile(server)
                config.subscriptionId = subid
                config.description = generateDescription(config)
                return listOf(ParsedProfile(config, server))
            } catch (e: ProfileStorageException) {
                throw e
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to parse WireGuard config file", e)
            }
            return emptyList()
        } else {
            return emptyList()
        }
    }

    /**
     * Parses the configuration from a QR code or string.
     * Only parses and returns ProfileItem, does not save.
     *
     * @param str The configuration string.
     * @param subid The subscription ID.
     * @param subItem The subscription item.
     * @return The parsed ProfileItem or null if parsing fails or filtered out.
     */
    private fun parseConfig(
        str: String?,
        subid: String,
        subItem: SubscriptionItem?
    ): ProfileItem? {
        try {
            if (str == null || TextUtils.isEmpty(str)) {
                return null
            }

            val config = configFmtParsers.firstNotNullOfOrNull { (scheme, parser) ->
                if (str.startsWith(scheme)) parser(str) else null
            }

            if (config == null) {
                return null
            }

            // Apply filter
            if (subItem?.filter.isNotNullEmpty() && config.remarks.isNotNullEmpty()) {
                val matched = Regex(pattern = subItem?.filter.orEmpty())
                    .containsMatchIn(input = config.remarks)
                if (!matched) return null
            }

            config.subscriptionId = subid
            config.description = generateDescription(config)

            return config
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to parse config", e)
            return null
        }
    }

    /**
     * Updates the configuration via all subscriptions.
     *
     * @return Detailed result of the subscription update operation.
     */
    fun updateConfigViaSubAll(): SubscriptionUpdateResult {
        return try {
            val subscriptions = MmkvManager.decodeSubscriptions()
            subscriptions.fold(SubscriptionUpdateResult()) { acc, subscription ->
                acc + updateConfigViaSub(subscription)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to update config via all subscriptions", e)
            SubscriptionUpdateResult()
        }
    }

    /**
     * Updates the configuration via a subscription.
     *
     * Concurrent calls for the same subscription ID share one in-flight update, regardless of
     * whether they originate from the update service, the subscription list or the import flow.
     * The first caller performs the network/parse/write work; other callers wait for and receive
     * the same result. A slot is always released once the leader finishes or fails.
     *
     * @param it The subscription item.
     * @return Subscription update result.
     */
    fun updateConfigViaSub(it: SubscriptionCache): SubscriptionUpdateResult {
        val key = it.guid
        if (key.isBlank()) {
            return updateConfigViaSubInternal(it)
        }
        while (true) {
            val existing = subscriptionUpdateFlights[key]
            if (existing != null) {
                return awaitSubscriptionUpdate(existing)
            }
            val flight = CompletableFuture<SubscriptionUpdateResult>()
            if (subscriptionUpdateFlights.putIfAbsent(key, flight) != null) {
                continue
            }
            try {
                val result = updateConfigViaSubInternal(it)
                flight.complete(result)
                return result
            } catch (t: Throwable) {
                flight.completeExceptionally(t)
                throw t
            } finally {
                subscriptionUpdateFlights.remove(key, flight)
            }
        }
    }

    private fun awaitSubscriptionUpdate(
        flight: CompletableFuture<SubscriptionUpdateResult>
    ): SubscriptionUpdateResult {
        return try {
            flight.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            LogUtil.w(AppConfig.TAG, "Interrupted while waiting for in-flight subscription update")
            SubscriptionUpdateResult(failureCount = 1)
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Error) throw cause
            LogUtil.e(AppConfig.TAG, "In-flight subscription update failed", cause ?: e)
            SubscriptionUpdateResult(failureCount = 1)
        }
    }

    private val subscriptionUpdateFlights =
        ConcurrentHashMap<String, CompletableFuture<SubscriptionUpdateResult>>()

    private fun updateConfigViaSubInternal(it: SubscriptionCache): SubscriptionUpdateResult {
        try {
            // Check if disabled
            if (!it.subscription.enabled) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            // Validate subscription info
            if (TextUtils.isEmpty(it.guid)
                || TextUtils.isEmpty(it.subscription.remarks)
                || TextUtils.isEmpty(it.subscription.url)
            ) {
                return SubscriptionUpdateResult(skipCount = 1)
            }

            val url = HttpUtil.toIdnUrl(it.subscription.url)
            if (!Utils.isValidUrl(url)) {
                return SubscriptionUpdateResult(failureCount = 1)
            }
            if (!it.subscription.allowInsecureUrl) {
                if (!Utils.isValidSubUrl(url)) {
                    return SubscriptionUpdateResult(failureCount = 1)
                }
            }
            LogUtil.i(AppConfig.TAG, url)
            val userAgent = it.subscription.userAgent
            val requestHeaders = it.subscription.requestHeaders
            val proxyUsername = SettingsManager.getSocksUsername()
            val proxyPassword = SettingsManager.getSocksPassword()

            // Account info (traffic, expiry, support link) the panel sends in the response headers.
            var usageInfo: SubscriptionUsageInfo? = null
            val captureUsageInfo: (Headers) -> Unit = { headers ->
                usageInfo = SubscriptionInfoParser.parse(
                    userInfo = headers["Subscription-Userinfo"],
                    profileTitle = headers["Profile-Title"],
                    supportUrl = headers["Support-Url"],
                    webPageUrl = headers["Profile-Web-Page-Url"],
                )
            }

            var configText = try {
                val httpPort = SettingsManager.getHttpPort()
                HttpUtil.getUrlContentWithUserAgent(
                    UrlContentRequest(
                        url = url,
                        userAgent = userAgent,
                        requestHeaders = requestHeaders,
                        timeout = 15000,
                        httpPort = httpPort,
                        proxyUsername = proxyUsername,
                        proxyPassword = proxyPassword
                    ),
                    captureUsageInfo
                )
            } catch (e: Exception) {
                LogUtil.e(AppConfig.ANG_PACKAGE, "Update subscription: proxy not ready or other error", e)
                ""
            }
            if (configText.isEmpty()) {
                configText = try {
                    HttpUtil.getUrlContentWithUserAgent(
                        UrlContentRequest(
                            url = url,
                            userAgent = userAgent,
                            requestHeaders = requestHeaders
                        ),
                        captureUsageInfo
                    )
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Update subscription: Failed to get URL content with user agent", e)
                    ""
                }
            }
            if (configText.isEmpty()) {
                return SubscriptionUpdateResult(failureCount = 1)
            }

            val count = parseConfigViaSub(configText, it.guid, false)
            if (count > 0) {
                it.subscription.lastUpdated = System.currentTimeMillis()
                // Replaced on every successful update so the box disappears if the panel stops sending the headers.
                it.subscription.usageInfo = usageInfo
                MmkvManager.encodeSubscription(it.guid, it.subscription)
                LogUtil.i(AppConfig.TAG, "Subscription updated: ${it.subscription.remarks}, $count configs")
                return SubscriptionUpdateResult(
                    configCount = count,
                    successCount = 1
                )
            } else {
                // Got response but no valid configs parsed
                return SubscriptionUpdateResult(failureCount = 1)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to update config via subscription", e)
            return SubscriptionUpdateResult(failureCount = 1)
        }
    }

    /**
     * Removes invalid server configurations for a subscription.
     *
     * @param subId The subscription ID.
     */
    fun removeInvalidServer(subId: String) {
        val serverList = MmkvManager.decodeServerList(subId)
        val invalidServers = serverList.filter {
            val aff = MmkvManager.decodeServerAffiliationInfo(it)
            aff != null && aff.testDelayMillis < 0L
        }
        MmkvManager.removeServers(invalidServers, subId)
    }

    /**
     * Sorts servers by test results for a subscription.
     *
     * @param subId The subscription ID.
     */
    fun sortByTestResultsForSub(subId: String) {
        val serverList = MmkvManager.decodeServerList(subId)
        if (serverList.isEmpty()) return

        val sorted = serverList
            .map { guid ->
                val delay =
                    MmkvManager.decodeServerAffiliationInfo(guid)?.testDelayMillis ?: 0L
                guid to if (delay <= 0L) Long.MAX_VALUE else delay
            }
            .sortedBy { it.second }
            .map { it.first }
            .toMutableList()
        MmkvManager.encodeServerList(sorted, subId)
    }

    /**
     * Parses the configuration via a subscription.
     *
     * @param server The server string.
     * @param subid The subscription ID.
     * @param append Whether to append the configurations.
     * @return The number of configurations parsed.
     */
    private fun parseConfigViaSub(server: String?, subid: String, append: Boolean): Int {
        val parsed = parseSubscriptionProfiles(server, subid)
        if (parsed.isEmpty()) {
            return 0
        }
        if (append) {
            commitProfiles(parsed, subid, append = true)
            return parsed.size
        }
        applySubscriptionRefresh(parsed, subid)
        return parsed.size
    }

    /**
     * Parses all supported subscription response formats without touching storage.
     */
    internal fun parseSubscriptionProfiles(server: String?, subid: String): List<ParsedProfile> {
        val decoded = try {
            Base64Util.decode(server)
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to decode subscription payload", e)
            ""
        }
        var parsed = parseShareProfiles(decoded, subid)
        if (parsed.isEmpty()) {
            parsed = parseShareProfiles(server, subid)
        }
        if (parsed.isEmpty()) {
            parsed = parseCustomProfiles(server, subid)
        }
        return parsed
    }

    /**
     * Refreshes one subscription while preserving unchanged profile GUIDs and doing no profile
     * writes (and no index write) when the rendered content is already identical.
     */
    internal fun applySubscriptionRefresh(parsed: List<ParsedProfile>, subid: String) {
        if (parsed.isEmpty()) return
        val existingGuids = MmkvManager.decodeServerList(subid)
        val existingProfiles = existingGuids.associateWith { guid ->
            MmkvManager.decodeServerConfig(guid)
        }
        val existingRawConfigs = existingGuids.associateWith { guid ->
            MmkvManager.decodeServerRaw(guid)
        }
        val plan = SubscriptionRefreshPlanner.plan(
            existingGuids = existingGuids,
            existingProfiles = existingProfiles,
            existingRawConfigs = existingRawConfigs,
            parsed = parsed,
            newGuid = Utils::getUuid,
        )
        when {
            plan.needsProfileWrite -> {
                MmkvManager.saveServerProfiles(
                    profiles = plan.profiles,
                    rawConfigs = plan.rawConfigs,
                    subscriptionId = subid,
                    append = false,
                )
                LogUtil.i(
                    AppConfig.TAG,
                    "Subscription refresh applied: preserved=${plan.profiles.size - plan.createdGuids.size}, " +
                        "created=${plan.createdGuids.size}, expired=${plan.expiredGuids.size}"
                )
            }

            plan.needsIndexWrite -> {
                MmkvManager.encodeServerList(plan.finalIndex.toMutableList(), subid)
                LogUtil.i(AppConfig.TAG, "Subscription refresh updated index order only")
            }

            else -> LogUtil.i(AppConfig.TAG, "Subscription refresh unchanged; skipped profile writes")
        }
    }

    /**
     * Imports a URL as a subscription.
     *
     * @param url The URL.
     * @return The number of subscriptions imported.
     */
    private fun importUrlAsSubscription(url: String): Int {
        val subscriptions = MmkvManager.decodeSubscriptions()
        subscriptions.forEach {
            if (it.subscription.url == url) {
                return 0
            }
        }
        val uri = URI(Utils.fixIllegalUrl(url))
        val subItem = SubscriptionItem()
        subItem.remarks = uri.fragment ?: "import sub"
        subItem.url = url
        MmkvManager.encodeSubscription("", subItem)
        return 1
    }

    /** Generates a description for the profile.
     *
     * @param profile The profile item.
     * @return The generated description.
     */
    fun generateDescription(profile: ProfileItem): String {
        // Hide xxx:xxx:***/xxx.xxx.xxx.***
        val server = profile.server
        val port = profile.serverPort
        if (server.isNullOrBlank() && port.isNullOrBlank()) return ""

        val addrPart = server?.let {
            if (it.contains(":"))
                it.split(":").take(2).joinToString(":", postfix = ":***")
            else
                it.split('.').dropLast(1).joinToString(".", postfix = ".***")
        } ?: ""

        return "$addrPart : ${port ?: ""}"
    }
}
