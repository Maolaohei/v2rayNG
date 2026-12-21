package com.v2ray.ang.ui.settings

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.ui.AboutActivity
import com.v2ray.ang.ui.backup.BackupActivity
import com.v2ray.ang.ui.checkupdate.CheckUpdateActivity
import com.v2ray.ang.ui.compose.AppDivider
import com.v2ray.ang.ui.compose.AppSectionLabel
import com.v2ray.ang.ui.compose.SettingsGroupCard
import com.v2ray.ang.ui.compose.SettingsMenuItem
import com.v2ray.ang.ui.compose.appPageBackground
import com.v2ray.ang.ui.logcat.LogcatActivity
import com.v2ray.ang.ui.perappproxy.PerAppProxyActivity
import com.v2ray.ang.ui.userasset.UserAssetActivity

/**
 * Nested destinations inside the More tab. Hubs group closely related pages and
 * [parent] defines the back-stack contract shared by the top bar and system Back.
 */
enum class MorePage(@StringRes val titleRes: Int) {
    NETWORK_HUB(R.string.more_network_tunnel),
    VPN_TUNNEL(R.string.more_page_vpn_tunnel),
    CORE_DNS_PROXY(R.string.more_page_core_dns),
    PROXY_PROTOCOL(R.string.more_page_proxy_protocol),
    ROOT_OPTIONS(R.string.more_page_root),
    APPEARANCE(R.string.more_appearance),
    PRIVILEGE_HIDE(R.string.more_hide),
    ADVANCED(R.string.more_advanced_settings),
    MAINTENANCE_HUB(R.string.more_maintenance),
    ;

    fun parent(): MorePage? = when (this) {
        VPN_TUNNEL, CORE_DNS_PROXY, PROXY_PROTOCOL, ROOT_OPTIONS -> NETWORK_HUB
        else -> null
    }
}

/**
 * The single settings surface used by both the embedded More tab and the
 * standalone SettingsActivity. Navigation state is hoisted so the hosting top
 * bar can show the real title and a back arrow for nested pages.
 */
@Composable
fun MoreContent(
    viewModel: SettingsViewModel,
    mode: RunMode,
    selectedPage: MorePage?,
    onPageSelected: (MorePage?) -> Unit,
    onModeHelpClicked: () -> Unit,
    onSystemVpnSettingsClicked: () -> Unit,
    modifier: Modifier = Modifier,
) {
    key(selectedPage) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .appPageBackground()
                .verticalScroll(rememberScrollState())
        ) {
            when (selectedPage) {
                null -> MoreOverview(onPageSelected)
                MorePage.NETWORK_HUB -> NetworkHub(onPageSelected)
                MorePage.MAINTENANCE_HUB -> MaintenanceHub(onPageSelected)
                MorePage.VPN_TUNNEL -> VpnTunnelPage()
                MorePage.CORE_DNS_PROXY -> CoreDnsProxyPage()
                MorePage.PROXY_PROTOCOL -> ProxyProtocolPage(viewModel)
                MorePage.ROOT_OPTIONS -> RootOptionsPage(
                    mode = mode,
                    onModeHelpClicked = onModeHelpClicked
                )
                MorePage.APPEARANCE -> AppearancePage()
                MorePage.PRIVILEGE_HIDE -> PrivilegeHidePage()
                MorePage.ADVANCED -> AdvancedSettingsPage(
                    viewModel = viewModel,
                    onSystemVpnSettingsClicked = onSystemVpnSettingsClicked
                )
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun MoreOverview(onPageSelected: (MorePage?) -> Unit) {
    val context = LocalContext.current
    val open = { activity: Class<*> ->
        context.startActivity(Intent(context, activity))
    }
    Spacer(Modifier.height(4.dp))
    MoreSectionLabel(R.string.more_section_connection)
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_per_apps_24dp),
            title = stringResource(R.string.more_app_routing),
            subtitle = stringResource(R.string.more_app_routing_desc),
            onClick = { open(PerAppProxyActivity::class.java) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_routing_24dp),
            title = stringResource(R.string.more_network_tunnel),
            subtitle = stringResource(R.string.more_network_tunnel_desc),
            onClick = { onPageSelected(MorePage.NETWORK_HUB) }
        )
    }

    MoreSectionLabel(R.string.more_section_appearance)
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_settings_24dp),
            title = stringResource(R.string.more_appearance),
            subtitle = stringResource(R.string.more_appearance_desc),
            onClick = { onPageSelected(MorePage.APPEARANCE) }
        )
    }

    MoreSectionLabel(R.string.more_section_advanced)
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_privacy_24dp),
            title = stringResource(R.string.more_hide),
            subtitle = stringResource(R.string.more_hide_desc),
            onClick = { onPageSelected(MorePage.PRIVILEGE_HIDE) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_lock_24dp),
            title = stringResource(R.string.more_advanced_settings),
            subtitle = stringResource(R.string.more_advanced_settings_desc),
            onClick = { onPageSelected(MorePage.ADVANCED) }
        )
    }

    MoreSectionLabel(R.string.more_section_data)
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_backup_24dp),
            title = stringResource(R.string.more_backup),
            subtitle = stringResource(R.string.more_backup_desc),
            onClick = { open(BackupActivity::class.java) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_logcat_24dp),
            title = stringResource(R.string.more_maintenance),
            subtitle = stringResource(R.string.more_maintenance_desc),
            onClick = { onPageSelected(MorePage.MAINTENANCE_HUB) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_about_24dp),
            title = stringResource(R.string.more_about),
            subtitle = stringResource(R.string.more_about_desc),
            onClick = { open(AboutActivity::class.java) }
        )
    }
}

@Composable
private fun NetworkHub(onPageSelected: (MorePage?) -> Unit) {
    Spacer(Modifier.height(8.dp))
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_lock_24dp),
            title = stringResource(R.string.more_page_vpn_tunnel),
            subtitle = stringResource(R.string.more_page_vpn_tunnel_desc),
            onClick = { onPageSelected(MorePage.VPN_TUNNEL) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_routing_24dp),
            title = stringResource(R.string.more_page_core_dns),
            subtitle = stringResource(R.string.more_page_core_dns_desc),
            onClick = { onPageSelected(MorePage.CORE_DNS_PROXY) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_translate_24dp),
            title = stringResource(R.string.more_page_proxy_protocol),
            subtitle = stringResource(R.string.more_page_proxy_protocol_desc),
            onClick = { onPageSelected(MorePage.PROXY_PROTOCOL) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_privacy_24dp),
            title = stringResource(R.string.more_page_root),
            subtitle = stringResource(R.string.more_page_root_desc),
            onClick = { onPageSelected(MorePage.ROOT_OPTIONS) }
        )
    }
}

@Composable
private fun MaintenanceHub(onPageSelected: (MorePage?) -> Unit) {
    val context = LocalContext.current
    Spacer(Modifier.height(8.dp))
    SettingsGroupCard {
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_logcat_24dp),
            title = stringResource(R.string.title_logcat),
            onClick = { context.startActivity(Intent(context, LogcatActivity::class.java)) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_restore_24dp),
            title = stringResource(R.string.title_user_asset_setting),
            onClick = { context.startActivity(Intent(context, UserAssetActivity::class.java)) }
        )
        AppDivider()
        SettingsMenuItem(
            icon = painterResource(R.drawable.ic_check_update_24dp),
            title = stringResource(R.string.update_check_for_update),
            onClick = { context.startActivity(Intent(context, CheckUpdateActivity::class.java)) }
        )
    }
}

@Composable
internal fun MoreSectionLabel(@StringRes titleRes: Int) {
    MoreSectionLabel(stringResource(titleRes))
}

@Composable
internal fun MoreSectionLabel(title: String) {
    AppSectionLabel(title)
}
