package com.v2ray.ang.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.handler.MmkvManager.rememberMmkvBool
import com.v2ray.ang.root.RootManager
import com.v2ray.ang.ui.compose.SettingsGroupCard
import com.v2ray.ang.ui.compose.SettingsMenuItem
import com.v2ray.ang.ui.compose.SettingsSwitchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ROOT is selected on Home, not through a second independent switch here.
 * This page only reports status and configures options that depend on ROOT.
 */
@Composable
internal fun RootOptionsPage(
    mode: RunMode,
    onModeHelpClicked: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var lanSharing by rememberMmkvBool(AppConfig.PREF_ROOT_LAN_SHARING, false)
    var rootGranted by remember { mutableStateOf(RootManager.cachedRootOrNull()) }

    LaunchedEffect(mode) {
        if (mode.canShareToLan && rootGranted == null) {
            rootGranted = withContext(Dispatchers.IO) { RootManager.refresh() }
        }
    }

    val modeLabel = stringResource(
        when (mode) {
            RunMode.ROOT -> R.string.home_mode_root
            RunMode.VPN -> R.string.home_mode_vpn
            RunMode.PROXY_ONLY -> R.string.home_mode_proxy
        }
    )
    val rootStatus = when {
        mode == RunMode.PROXY_ONLY -> stringResource(R.string.root_status_not_required)
        rootGranted == true -> stringResource(R.string.root_status_verified)
        rootGranted == false -> stringResource(R.string.root_status_denied)
        else -> stringResource(R.string.root_status_not_verified)
    }

    MoreSectionLabel(R.string.more_section_root_status)
    SettingsGroupCard {
        RootInfoRow(
            title = stringResource(R.string.title_mode),
            value = modeLabel,
            summary = stringResource(R.string.root_page_current_mode_summary, modeLabel)
        )
        RootInfoRow(
            title = stringResource(R.string.root_status_label),
            value = rootStatus
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_root_lan_sharing),
            summary = if (mode.canShareToLan) {
                stringResource(R.string.root_page_lan_sharing_summary)
            } else {
                stringResource(R.string.root_lan_proxy_only_unavailable)
            },
            checked = lanSharing && mode.canShareToLan,
            enabled = mode.canShareToLan,
            onCheckedChange = { newValue ->
                if (!newValue) {
                    lanSharing = false
                } else {
                    scope.launch {
                        val granted = rootGranted ?: withContext(Dispatchers.IO) {
                            RootManager.refresh()
                        }
                        rootGranted = granted
                        if (granted) {
                            lanSharing = true
                        } else {
                            context.toastError(R.string.toast_root_mode_unavailable)
                        }
                    }
                }
            }
        )
        SettingsMenuItem(
            title = stringResource(R.string.title_mode_help),
            onClick = onModeHelpClicked
        )
    }
}

@Composable
private fun RootInfoRow(
    title: String,
    value: String,
    summary: String? = null,
) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary
        )
        if (!summary.isNullOrBlank()) {
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
