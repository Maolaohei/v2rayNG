package com.v2ray.ang.ui.main

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.lifecycle.lifecycleScope
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.enums.PermissionType
import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.extension.toastSuccess
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionInfoParser
import com.v2ray.ang.root.RootManager
import com.v2ray.ang.ui.AboutActivity
import com.v2ray.ang.ui.backup.BackupActivity
import com.v2ray.ang.ui.base.HelperBaseComponentActivity
import com.v2ray.ang.ui.checkupdate.CheckUpdateActivity
import com.v2ray.ang.ui.logcat.LogcatActivity
import com.v2ray.ang.ui.perappproxy.PerAppProxyActivity
import com.v2ray.ang.ui.routing.RoutingSettingActivity
import com.v2ray.ang.ui.server.ProfileEditorResult
import com.v2ray.ang.ui.server.ServerCustomConfigActivity
import com.v2ray.ang.ui.server.ServerGroupActivity
import com.v2ray.ang.ui.server.ServerHttpActivity
import com.v2ray.ang.ui.server.ServerHysteria2Activity
import com.v2ray.ang.ui.server.ServerMasqueActivity
import com.v2ray.ang.ui.server.ServerProxyChainActivity
import com.v2ray.ang.ui.server.ServerShadowsocksActivity
import com.v2ray.ang.ui.server.ServerSocksActivity
import com.v2ray.ang.ui.server.ServerTrojanActivity
import com.v2ray.ang.ui.server.ServerVlessActivity
import com.v2ray.ang.ui.server.ServerVmessActivity
import com.v2ray.ang.ui.server.ServerWireguardActivity
import com.v2ray.ang.ui.settings.SettingsActivity
import com.v2ray.ang.ui.subscription.SubSettingActivity
import com.v2ray.ang.ui.userasset.UserAssetActivity
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : HelperBaseComponentActivity() {

    private val mainViewModel: MainViewModel by viewModels {
        MainViewModel.Factory(application, MainRepository(application as AngApplication))
    }

    private val requestVpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val pending = pendingVpnConsent
            pendingVpnConsent = null
            val granted = it.resultCode == RESULT_OK
            when (pending) {
                PendingVpnConsent.StartService -> if (granted) startV2Ray()
                is PendingVpnConsent.SwitchMode -> {
                    if (granted) {
                        applyRunMode(pending.target)
                    } else {
                        mainViewModel.completeModeSwitch(SettingsManager.getRunMode())
                    }
                }
                null -> Unit
            }
        }

    private var pendingVpnConsent: PendingVpnConsent? = null
    private var modeSwitchJob: Job? = null
    private var startServiceJob: Job? = null

    private val profileEditorLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            val action = data.getStringExtra(ProfileEditorResult.EXTRA_ACTION)
                ?: return@registerForActivityResult
            if (action != ProfileEditorResult.ACTION_SAVED &&
                action != ProfileEditorResult.ACTION_DELETED
            ) return@registerForActivityResult
            val restartService = data.getBooleanExtra(
                ProfileEditorResult.EXTRA_RESTART_SERVICE, false
            )
            val selectedProfileSaved = action == ProfileEditorResult.ACTION_SAVED &&
                data.getStringExtra(ProfileEditorResult.EXTRA_GUID) == mainViewModel.uiState.value.selectedGuid
            mainViewModel.onAction(MainAction.RefreshGroups)
            if (restartService || selectedProfileSaved) LauncherManager.restartService(this)
        }

    private val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            applyPendingUiSettings()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingVpnConsent = PendingVpnConsent.restore(
            savedInstanceState?.getString(KEY_VPN_PURPOSE),
            savedInstanceState?.getString(KEY_VPN_TARGET_MODE)
        )
        mainViewModel.onAction(MainAction.Initialize)
        val storedMode = SettingsManager.getRunMode()
        val pending = pendingVpnConsent
        if (pending is PendingVpnConsent.SwitchMode) {
            // Restore UI intent only; Android delivers the existing consent result, never relaunch it.
            mainViewModel.restorePendingModeSwitch(pending.target, storedMode)
        } else {
            mainViewModel.reconcileModeWithStorage(storedMode)
        }

        checkAndRequestPermission(PermissionType.POST_NOTIFICATIONS) {}
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingVpnConsent?.let { pending ->
            outState.putString(KEY_VPN_PURPOSE, pending.purposeName())
            pending.targetName()?.let { outState.putString(KEY_VPN_TARGET_MODE, it) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isChangingConfigurations) {
            // Secondary screens such as Per-App Proxy change settings while this Activity
            // is stopped; consume their pending restart when returning to the foreground.
            applyPendingUiSettings()
        }
        val storedMode = SettingsManager.getRunMode()
        mainViewModel.reconcileModeWithStorage(storedMode)
        // A service can stop or be reclaimed while we are in the background. Re-read its
        // state instead of trusting the last event; this message alone starts nothing.
        mainViewModel.requestServiceStateRefresh()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            // Embedded settings live inside the More tab and have no Activity result.
            // Flush their pending restart/group refresh when the UI leaves the foreground.
            applyPendingUiSettings()
        }
    }

    override fun onDestroy() {
        modeSwitchJob?.cancel()
        startServiceJob?.cancel()
        if (pendingVpnConsent !is PendingVpnConsent.SwitchMode) {
            mainViewModel.completeModeSwitch(SettingsManager.getRunMode())
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(AppConfig.EXTRA_REFRESH_AFTER_IMPORT, false)) {
            mainViewModel.onAction(MainAction.RefreshGroups)
        }
    }

    @Composable
    override fun ScreenContent() {
        BackHandler { moveTaskToBack(false) }
        MainScreen(
            mainViewModel = mainViewModel,
            onAction = { action ->
                when (action) {
                    MainAction.ToggleService -> handleFabAction()
                    MainAction.TestCurrentServer -> handleLayoutTestClick()
                    MainAction.ImportQRcode -> importQRcode()
                    MainAction.ImportClipboard -> importClipboard()
                    MainAction.ImportConfigLocal -> importConfigLocal()
                    is MainAction.ImportManually -> importManually(action.type)
                    MainAction.RestartService -> LauncherManager.restartServiceOrStart(this, ::requestServiceStart)
                    MainAction.RetryServiceStart -> {
                        mainViewModel.clearStartError()
                        requestServiceStart()
                    }
                    MainAction.DismissStartError -> mainViewModel.clearStartError()
                    is MainAction.ClearCertPin,
                    is MainAction.UpdateCertPin -> {
                        mainViewModel.onAction(action)
                        LauncherManager.restartServiceOrStart(this, ::requestServiceStart)
                    }
                    is MainAction.SelectRunMode -> requestRunMode(action.mode)
                    MainAction.LocateSelectedServer -> mainViewModel.triggerLocateSelectedServer()
                    is MainAction.SelectServer -> setSelectServer(action.guid)
                    is MainAction.EditServer -> editServer(action.guid, action.profile)
                    is MainAction.ShareClipboard -> shareToClipboard(action.guid)
                    is MainAction.ShareFullContent -> shareFullContentAsync(action.guid)
                    is MainAction.OpenSubscriptionLink -> openSubscriptionLink(action.url)
                    else -> mainViewModel.onAction(action)
                }
            },
            onMoreSettingsClosed = {
                // Let rememberMmkv collectors persist a just-tapped control before consuming.
                lifecycleScope.launch {
                    kotlinx.coroutines.yield()
                    applyPendingUiSettings()
                }
            },
        )
    }

    private fun applyPendingUiSettings() {
        val restartService = SettingsChangeManager.consumeRestartService()
        val refreshGroups = SettingsChangeManager.consumeSetupGroupTab()
        mainViewModel.refreshUiSettings()
        if (refreshGroups) mainViewModel.onAction(MainAction.RefreshGroups)
        if (restartService) LauncherManager.restartService(this)
    }

    private fun shareToClipboard(guid: String): Boolean =
        AngConfigManager.share2Clipboard(this, guid) == 0

    private fun shareFullContentAsync(guid: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val result = AngConfigManager.shareFullContent2Clipboard(this@MainActivity, guid)
            withContext(Dispatchers.Main) {
                if (result == 0) toastSuccess(R.string.toast_success)
                else toastError(R.string.toast_failure)
            }
        }
    }

    private fun openSubscriptionLink(url: String) {
        // Links come from a remote panel, so only http(s) and tg:// are ever handed to ACTION_VIEW.
        val safeUrl = SubscriptionInfoParser.sanitizeLink(url) ?: return
        Utils.openUri(this, safeUrl)
    }

    private fun handleFabAction() {
        if (mainViewModel.uiState.value.isRunning) {
            LauncherManager.stopService(this)
        } else {
            requestServiceStart()
        }
    }

    private fun requestServiceStart() {
        if (mainViewModel.uiState.value.isSwitchingMode || pendingVpnConsent != null) return
        when (mainViewModel.uiState.value.runMode.prerequisite) {
            com.v2ray.ang.enums.RunModePrerequisite.NONE -> startV2Ray()
            com.v2ray.ang.enums.RunModePrerequisite.VPN_CONSENT -> {
                val intent = VpnService.prepare(this)
                if (intent == null) {
                    startV2Ray()
                } else {
                    pendingVpnConsent = PendingVpnConsent.StartService
                    try {
                        requestVpnPermission.launch(intent)
                    } catch (e: Exception) {
                        pendingVpnConsent = null
                        LogUtil.e(AppConfig.TAG, "Failed to request VPN consent", e)
                        toastError(R.string.toast_failure)
                    }
                }
            }
            com.v2ray.ang.enums.RunModePrerequisite.ROOT_ACCESS -> {
                if (startServiceJob?.isActive == true) return
                startServiceJob = lifecycleScope.launch {
                    val granted = withContext(Dispatchers.IO) { RootManager.refresh() }
                    if (granted) {
                        startV2Ray()
                    } else {
                        toastError(R.string.toast_root_mode_unavailable)
                    }
                }
            }
        }
    }

    private fun requestRunMode(target: RunMode) {
        val state = mainViewModel.uiState.value
        if (state.isSwitchingMode || pendingVpnConsent != null ||
            target == SettingsManager.getRunMode()
        ) return
        when (target.prerequisite) {
            com.v2ray.ang.enums.RunModePrerequisite.NONE -> applyRunMode(target)
            com.v2ray.ang.enums.RunModePrerequisite.ROOT_ACCESS -> {
                modeSwitchJob?.cancel()
                mainViewModel.beginModeSwitch(target)
                modeSwitchJob = lifecycleScope.launch {
                    val granted = withContext(Dispatchers.IO) { RootManager.refresh() }
                    if (granted) {
                        applyRunMode(target)
                    } else {
                        mainViewModel.completeModeSwitch(SettingsManager.getRunMode())
                        toastError(R.string.toast_root_mode_unavailable)
                    }
                }
            }
            com.v2ray.ang.enums.RunModePrerequisite.VPN_CONSENT -> {
                val intent = try {
                    VpnService.prepare(this)
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to prepare VPN consent", e)
                    toastError(R.string.toast_failure)
                    return
                }
                if (intent == null) {
                    applyRunMode(target)
                } else {
                    mainViewModel.beginModeSwitch(target)
                    pendingVpnConsent = PendingVpnConsent.SwitchMode(target)
                    try {
                        requestVpnPermission.launch(intent)
                    } catch (e: Exception) {
                        pendingVpnConsent = null
                        mainViewModel.completeModeSwitch(SettingsManager.getRunMode())
                        LogUtil.e(AppConfig.TAG, "Failed to request VPN consent", e)
                        toastError(R.string.toast_failure)
                    }
                }
            }
        }
    }

    /** Commits an already-authorized mode exactly once and restarts a live core if needed. */
    private fun applyRunMode(target: RunMode) {
        val previous = SettingsManager.getRunMode()
        if (previous == target) {
            mainViewModel.completeModeSwitch(previous)
            return
        }
        SettingsManager.setRunMode(target)
        // Close the transition only after the new mode is durable, so a resume mid-switch
        // can never mistake the old persisted value for the final result.
        mainViewModel.completeModeSwitch(target)
        mainViewModel.clearStartError()
        if (mainViewModel.uiState.value.isRunning) {
            toast(R.string.home_mode_switch_restart)
            LauncherManager.restartService(this)
        }
    }

    private fun handleLayoutTestClick() {
        if (mainViewModel.uiState.value.isRunning) {
            mainViewModel.testCurrentServerRealPing()
        }
    }

    private fun startV2Ray() {
        if (mainViewModel.uiState.value.selectedGuid.isNullOrEmpty()) {
            toast(R.string.title_file_chooser)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        ) {
            checkAndRequestPermission(PermissionType.ACCESS_LOCAL_NETWORK) {}
        }
        LauncherManager.startService(this)
    }

    companion object {
        private const val KEY_VPN_PURPOSE = "main_vpn_consent_purpose"
        private const val KEY_VPN_TARGET_MODE = "main_vpn_consent_target_mode"
    }

    private fun importManually(createConfigType: Int) {
        val intent = when (createConfigType) {
            EConfigType.POLICYGROUP.value -> Intent(this, ServerGroupActivity::class.java)
            EConfigType.PROXYCHAIN.value -> Intent(this, ServerProxyChainActivity::class.java)
            EConfigType.VMESS.value -> Intent(this, ServerVmessActivity::class.java)
            EConfigType.VLESS.value -> Intent(this, ServerVlessActivity::class.java)
            EConfigType.SHADOWSOCKS.value -> Intent(this, ServerShadowsocksActivity::class.java)
            EConfigType.SOCKS.value -> Intent(this, ServerSocksActivity::class.java)
            EConfigType.HTTP.value -> Intent(this, ServerHttpActivity::class.java)
            EConfigType.TROJAN.value -> Intent(this, ServerTrojanActivity::class.java)
            EConfigType.WIREGUARD.value -> Intent(this, ServerWireguardActivity::class.java)
            EConfigType.HYSTERIA2.value -> Intent(this, ServerHysteria2Activity::class.java)
            EConfigType.MASQUE.value -> Intent(this, ServerMasqueActivity::class.java)
            else -> Intent(this, ServerHttpActivity::class.java).apply {
                putExtra("createConfigType", createConfigType)
            }
        }.apply {
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun importQRcode() {
        launchQRCodeScanner { scanResult ->
            if (scanResult != null) {
                mainViewModel.onAction(MainAction.ImportBatchConfig(scanResult))
            }
        }
    }

    private fun importClipboard() {
        try {
            val text = Utils.getClipboard(this)
            mainViewModel.onAction(MainAction.ImportBatchConfig(text))
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to import config from clipboard", e)
        }
    }

    private fun importConfigLocal() {
        launchFileChooser { uri ->
            if (uri == null) return@launchFileChooser
            try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                    mainViewModel.onAction(MainAction.ImportBatchConfig(reader.readText()))
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to read content from URI", e)
            }
        }
    }

    private fun editServer(guid: String, profile: ProfileItem) {
        val activityClass = when (profile.configType) {
            EConfigType.CUSTOM, EConfigType.CUSTOM_OUTBOUND -> ServerCustomConfigActivity::class.java
            EConfigType.POLICYGROUP -> ServerGroupActivity::class.java
            EConfigType.PROXYCHAIN -> ServerProxyChainActivity::class.java
            EConfigType.VMESS -> ServerVmessActivity::class.java
            EConfigType.VLESS -> ServerVlessActivity::class.java
            EConfigType.SHADOWSOCKS -> ServerShadowsocksActivity::class.java
            EConfigType.SOCKS -> ServerSocksActivity::class.java
            EConfigType.HTTP -> ServerHttpActivity::class.java
            EConfigType.TROJAN -> ServerTrojanActivity::class.java
            EConfigType.WIREGUARD -> ServerWireguardActivity::class.java
            EConfigType.HYSTERIA2 -> ServerHysteria2Activity::class.java
            EConfigType.MASQUE -> ServerMasqueActivity::class.java
            else -> ServerHttpActivity::class.java
        }
        val intent = Intent(this, activityClass).apply {
            putExtra("guid", guid)
            putExtra("isRunning", mainViewModel.uiState.value.isRunning)
            putExtra("createConfigType", profile.configType.value)
            putExtra("subscriptionId", mainViewModel.uiState.value.selectedGroupId)
        }
        profileEditorLauncher.launch(intent)
    }

    private fun setSelectServer(guid: String) {
        val selected = mainViewModel.uiState.value.selectedGuid
        if (guid != selected) {
            mainViewModel.updateSelectedGuid(guid)
            LauncherManager.restartService(this)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BUTTON_B) {
            moveTaskToBack(false)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
