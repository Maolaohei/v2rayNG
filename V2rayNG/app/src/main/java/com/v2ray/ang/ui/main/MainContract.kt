package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.CertPinMismatch
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.RunMode

/** Locale-neutral state formatted only when it reaches the main UI. */
sealed interface MainStatus {
    data object Disconnected : MainStatus
    data object Connected : MainStatus
    data object Testing : MainStatus
    data class TestProgress(val progress: String) : MainStatus
    data class ConnectionTest(val result: ConnectionTestResult) : MainStatus
}

/**
 * Main UI state
 */
data class MainUiState(
    val groups: List<GroupMapItem> = emptyList(),
    val selectedGroupId: String = "",
    val selectedGuid: String? = null,
    val isRunning: Boolean = false,
    val isTesting: Boolean = false,
    val status: MainStatus = MainStatus.Disconnected,
    val locateTarget: LocateTarget? = null,
    val confirmRemove: Boolean = false,
    val doubleColumnDisplay: Boolean = false,
    val runMode: RunMode = RunMode.VPN,
    val isSwitchingMode: Boolean = false,
    val pendingRunMode: RunMode? = null,
    val lastStartError: String? = null,
    val certPinMismatch: CertPinMismatch? = null,
    val shareQRCodeBitmap: android.graphics.Bitmap? = null
)

/**
 * In-flight VPN authorization. Kept separate from [MainUiState] because it survives
 * Activity recreation but is owned by the Activity result launcher. Only the target
 * mode is persisted for a switch; the actual mode is still read from SettingsManager.
 */
internal sealed interface PendingVpnConsent {
    data object StartService : PendingVpnConsent
    data class SwitchMode(val target: RunMode) : PendingVpnConsent

    fun purposeName(): String = when (this) {
        StartService -> PURPOSE_START_SERVICE
        is SwitchMode -> PURPOSE_SWITCH_MODE
    }

    fun targetName(): String? = (this as? SwitchMode)?.target?.name

    companion object {
        const val PURPOSE_START_SERVICE = "START_SERVICE"
        const val PURPOSE_SWITCH_MODE = "SWITCH_MODE"

        fun restore(purpose: String?, targetName: String?): PendingVpnConsent? = when (purpose) {
            PURPOSE_START_SERVICE -> StartService
            // Older saved state only recorded SWITCH_MODE, which always meant VPN.
            PURPOSE_SWITCH_MODE -> SwitchMode(
                RunMode.entries.firstOrNull { it.name == targetName } ?: RunMode.VPN
            )
            else -> null
        }
    }
}

/**
 * Aligns transient mode-switch UI state with the persisted mode without starting,
 * stopping, or restarting anything. A pending switch survives while its target is
 * still different from storage; once storage catches up it is acknowledged and closed.
 */
internal fun MainUiState.reconcileModeState(storedMode: RunMode): MainUiState {
    if (!isSwitchingMode) {
        return if (runMode == storedMode && pendingRunMode == null) {
            this
        } else {
            copy(runMode = storedMode, pendingRunMode = null)
        }
    }
    val target = pendingRunMode
    if (target == null || target == storedMode) {
        return copy(runMode = storedMode, isSwitchingMode = false, pendingRunMode = null)
    }
    return if (runMode == storedMode) this else copy(runMode = storedMode)
}

internal fun MainUiState.restoreModeSwitchState(target: RunMode, storedMode: RunMode): MainUiState =
    copy(runMode = storedMode, isSwitchingMode = true, pendingRunMode = target)

internal fun MainUiState.beginModeSwitchState(target: RunMode): MainUiState =
    copy(isSwitchingMode = true, pendingRunMode = target)

internal fun MainUiState.completeModeSwitchState(appliedMode: RunMode): MainUiState =
    copy(runMode = appliedMode, isSwitchingMode = false, pendingRunMode = null)

/**
 * Bounded LRU cache for decoded profiles. A decoded value is copied for every caller
 * so group caches and consumers cannot mutate the cached instance or its mutable list.
 * Synchronizing load and invalidation also prevents an in-flight load from repopulating
 * the cache after a business refresh cleared it.
 */
internal class DecodedProfileCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val entries = object : LinkedHashMap<String, ProfileItem>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProfileItem>?): Boolean =
            size > maxEntries
    }

    @get:Synchronized
    val size: Int get() = entries.size

    @Synchronized
    fun getOrDecode(guid: String, decode: () -> ProfileItem?): ProfileItem? {
        entries[guid]?.let { return it.freshCopy() }
        val decoded = decode() ?: return null
        entries[guid] = decoded.freshCopy()
        return decoded.freshCopy()
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    private fun ProfileItem.freshCopy(): ProfileItem =
        copy(proxyChainProfileList = proxyChainProfileList?.toList())

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512
    }
}

/**
 * All possible user interaction intents
 */
sealed interface MainAction {
    data object Initialize : MainAction
    data object RefreshGroups : MainAction
    data object ToggleService : MainAction
    data object TestCurrentServer : MainAction
    data object TestAllServers : MainAction
    data object TestRealAllServers : MainAction
    data object CancelTesting : MainAction
    data object RemoveAllServers : MainAction
    data object RemoveDuplicateServers : MainAction
    data object RemoveInvalidServers : MainAction
    data object SortByTestResults : MainAction
    data object UpdateSubscriptions : MainAction
    data class UpdateGroupSubscription(val groupId: String) : MainAction
    data object ExportAll : MainAction

    data object ImportQRcode : MainAction
    data object ImportClipboard : MainAction
    data object ImportConfigLocal : MainAction
    data class ImportManually(val type: Int) : MainAction
    data object RestartService : MainAction
    data class SelectRunMode(val mode: RunMode) : MainAction
    data object RetryServiceStart : MainAction
    data object DismissStartError : MainAction
    data object DismissCertPinMismatch : MainAction
    data class ClearCertPin(val guid: String) : MainAction
    data class UpdateCertPin(val guid: String, val sha256: String) : MainAction
    data object LocateSelectedServer : MainAction

    data class SelectGroup(val groupId: String) : MainAction
    data class SelectServer(val guid: String) : MainAction
    data class RemoveServer(val guid: String) : MainAction
    data class EditServer(val guid: String, val profile: com.v2ray.ang.dto.entities.ProfileItem) : MainAction
    data class Search(val query: String) : MainAction
    data class ShareQRCode(val guid: String) : MainAction
    data class ShareClipboard(val guid: String) : MainAction
    data class ShareFullContent(val guid: String) : MainAction
    data object DismissQRCodeDialog : MainAction
    data class OpenSubscriptionLink(val url: String) : MainAction

    data class ImportBatchConfig(val configText: String) : MainAction

    data object LocateHandled : MainAction
}
