package com.v2ray.ang.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.base.BaseComponentActivity
import com.v2ray.ang.ui.compose.AppTopBar
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.launch

/**
 * Standalone host kept for backward compatibility (shortcuts and old intents).
 * The More tab embeds the same [MoreContent] directly.
 */
class SettingsActivity : BaseComponentActivity() {
    private val viewModel: SettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.refreshSystemVpnSettingsAvailability()
            }
        }
    }

    private fun openSystemVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (error: ActivityNotFoundException) {
            reportSystemVpnSettingsFailure(error)
        } catch (error: SecurityException) {
            reportSystemVpnSettingsFailure(error)
        }
    }

    private fun reportSystemVpnSettingsFailure(error: RuntimeException) {
        LogUtil.e(AppConfig.TAG, "Cannot open system VPN settings", error)
        toastError(R.string.toast_system_vpn_settings_unavailable)
    }

    @Composable
    override fun ScreenContent() {
        var selectedPageName by rememberSaveable { mutableStateOf<String?>(null) }
        val selectedPage = MorePage.entries.firstOrNull { it.name == selectedPageName }
        val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
        fun back() {
            if (selectedPage != null) {
                selectedPageName = selectedPage.parent()?.name
            } else {
                finish()
            }
        }
        BackHandler(enabled = selectedPage != null) { back() }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentWindowInsets = ScaffoldDefaults.contentWindowInsets,
            topBar = {
                AppTopBar(
                    title = selectedPage?.let { stringResource(it.titleRes) }
                        ?: stringResource(R.string.home_nav_more),
                    onBackClick = ::back,
                    isLoading = isLoading
                )
            }
        ) { innerPadding ->
            MoreContent(
                viewModel = viewModel,
                mode = SettingsManager.getRunMode(),
                selectedPage = selectedPage,
                onPageSelected = { selectedPageName = it?.name },
                onModeHelpClicked = { Utils.openUri(this, AppConfig.APP_WIKI_MODE) },
                onSystemVpnSettingsClicked = ::openSystemVpnSettings,
                modifier = Modifier.padding(innerPadding)
            )
        }
    }
}
