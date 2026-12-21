package com.v2ray.ang.ui.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.MmkvManager.rememberMmkvBool
import com.v2ray.ang.handler.MmkvManager.rememberMmkvString
import com.v2ray.ang.ui.apppicker.AppPickerActivity
import com.v2ray.ang.ui.compose.SettingsEditItem
import com.v2ray.ang.ui.compose.SettingsGroupCard
import com.v2ray.ang.ui.compose.SettingsMenuItem
import com.v2ray.ang.ui.compose.SettingsSwitchItem
import com.v2ray.ang.util.Utils
import com.v2ray.ang.xposed.PrivilegePortsManager
import com.v2ray.ang.xposed.PrivilegeSettingsClient

/** Boot behaviour, update-related toggles and network test tuning. */
@Composable
internal fun AdvancedSettingsPage(
    viewModel: SettingsViewModel,
    onSystemVpnSettingsClicked: () -> Unit,
) {
    val systemVpnSettingsAvailable by viewModel.systemVpnSettingsAvailable.collectAsStateWithLifecycle()
    var isBooted by rememberMmkvBool(AppConfig.PREF_IS_BOOTED, false)
    var speedEnabled by rememberMmkvBool(AppConfig.PREF_SPEED_ENABLED, false)
    var confirmRemove by rememberMmkvBool(AppConfig.PREF_CONFIRM_REMOVE, false)
    var delayTestUrl by rememberMmkvString(AppConfig.PREF_DELAY_TEST_URL, "")
    var realPingConcurrency by rememberMmkvString(AppConfig.PREF_REAL_PING_CONCURRENCY, "16")
    var ipApiUrl by rememberMmkvString(AppConfig.PREF_IP_API_URL, "")

    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_is_booted),
            summary = stringResource(R.string.summary_pref_is_booted),
            checked = isBooted,
            onCheckedChange = { isBooted = it }
        )
        if (systemVpnSettingsAvailable) {
            SettingsMenuItem(
                title = stringResource(R.string.title_system_vpn_settings),
                subtitle = stringResource(R.string.summary_system_vpn_settings),
                onClick = onSystemVpnSettingsClicked
            )
        }
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_speed_enabled),
            summary = stringResource(R.string.summary_pref_speed_enabled),
            checked = speedEnabled,
            onCheckedChange = { speedEnabled = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_confirm_remove),
            summary = stringResource(R.string.summary_pref_confirm_remove),
            checked = confirmRemove,
            onCheckedChange = { confirmRemove = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_delay_test_url),
            value = delayTestUrl,
            onValueChanged = { delayTestUrl = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_real_ping_concurrency),
            value = realPingConcurrency,
            keyboardNumber = true,
            onValueChanged = { realPingConcurrency = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_ip_api_url),
            value = ipApiUrl,
            onValueChanged = { ipApiUrl = it }
        )
    }
}

/**
 * LSPosed hide controls. Preferences are persisted synchronously before any bridge
 * call, and bridge/root work is serialized so rapid toggles cannot race or let an
 * older result overwrite the latest UI feedback.
 */
@Composable
internal fun PrivilegeHidePage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var operationGeneration by remember { mutableLongStateOf(0L) }
    var privilegeHideVpn by remember {
        mutableStateOf(
            MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_HIDE_VPN, false)
        )
    }
    var privilegeHideSelfPackage by remember {
        mutableStateOf(
            MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_HIDE_SELF_PACKAGE, false)
        )
    }
    var privilegePorts by remember {
        mutableStateOf(
            MmkvManager.decodeSettingsBool(AppConfig.PREF_PRIVILEGE_PORTS, false)
        )
    }
    var privilegeTargetsCount by remember {
        mutableIntStateOf(
            MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS)?.size ?: 0
        )
    }
    var privilegeModuleSummary by remember { mutableStateOf("") }
    var privilegeSelfTestUi by remember { mutableStateOf<PrivilegeSelfTestUi?>(null) }
    var privilegeSelfTestError by remember { mutableStateOf<String?>(null) }
    var privilegeSelfTestRunning by remember { mutableStateOf(false) }

    fun enqueueHideWork(
        onApplied: () -> Unit = {},
        work: suspend () -> String?,
    ) {
        val generation = PrivilegeOperationQueue.nextGeneration()
        operationGeneration = generation
        PrivilegeOperationQueue.submitHideOperation(context, work) { message, summary ->
            // Older queued operations still run in order, but only the newest one may
            // update visible feedback.
            if (generation == operationGeneration) {
                summary?.let { privilegeModuleSummary = it }
                message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
                onApplied()
            }
        }
    }
    LaunchedEffect(Unit) { enqueueHideWork(work = { null }) }

    val privilegePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val selected = AppPickerActivity.getSelectedPackages(result.data)
        MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS, selected.toMutableSet())
        privilegeTargetsCount = selected.size
        enqueueHideWork {
            val syncOk = runCatching { PrivilegeSettingsClient.sync() }.getOrDefault(false)
            val portsOk = PrivilegePortsManager.applyFromPrefs(context.applicationContext)
            when {
                !syncOk -> context.getString(R.string.toast_privilege_sync_fail)
                !portsOk -> context.getString(R.string.toast_privilege_ports_failed)
                else -> null
            }
        }
    }
    fun addSelfToHideTargets() {
        val pkg = context.packageName
        val set = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS)
            ?.toMutableSet() ?: mutableSetOf()
        if (set.add(pkg)) {
            MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS, set)
        }
        privilegeTargetsCount = set.size
        enqueueHideWork {
            val syncOk = runCatching { PrivilegeSettingsClient.sync() }.getOrDefault(false)
            val portsOk = PrivilegePortsManager.applyFromPrefs(context.applicationContext)
            when {
                !syncOk -> context.getString(R.string.toast_privilege_sync_fail)
                !portsOk -> context.getString(R.string.toast_privilege_ports_failed)
                else -> null
            }
        }
        Toast.makeText(context, R.string.toast_privilege_add_self_ok, Toast.LENGTH_SHORT).show()
    }

    Spacer(Modifier.height(4.dp))
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_privilege_hide_vpn),
            summary = stringResource(R.string.summary_pref_privilege_hide_vpn),
            checked = privilegeHideVpn,
            onCheckedChange = { newValue ->
                privilegeHideVpn = newValue
                // Persist before dispatching: the bridge reads MMKV from another thread.
                MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_HIDE_VPN, newValue)
                val targets = MmkvManager.decodeSettingsStringSet(
                    AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS
                )?.size ?: 0
                if (newValue && targets == 0) {
                    Toast.makeText(
                        context,
                        R.string.privilege_empty_target_warning,
                        Toast.LENGTH_LONG
                    ).show()
                }
                enqueueHideWork {
                    val syncOk = runCatching { PrivilegeSettingsClient.sync() }.getOrDefault(false)
                    // The port-block chains only apply while the master hide switch is on.
                    // Reconcile in both directions so disabling hide also removes old rules.
                    val portsOk = PrivilegePortsManager.applyFromPrefs(context.applicationContext)
                    when {
                        !syncOk -> context.getString(R.string.toast_privilege_sync_fail)
                        !portsOk -> context.getString(R.string.toast_privilege_ports_failed)
                        else -> context.getString(R.string.toast_privilege_sync_ok)
                    }
                }
            }
        )
        SettingsMenuItem(
            title = stringResource(R.string.title_pref_privilege_manage_apps),
            subtitle = if (privilegeTargetsCount > 0) {
                context.getString(
                    R.string.summary_pref_privilege_manage_apps_count,
                    privilegeTargetsCount
                )
            } else {
                context.getString(R.string.summary_pref_privilege_manage_apps)
            },
            onClick = {
                val selected = MmkvManager.decodeSettingsStringSet(
                    AppConfig.PREF_PRIVILEGE_HIDE_VPN_APPS
                ).orEmpty()
                privilegePickerLauncher.launch(
                    AppPickerActivity.createIntent(
                        context,
                        selected,
                        context.getString(R.string.title_privilege_hide_vpn_apps)
                    )
                )
            }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_privilege_hide_self_package),
            summary = stringResource(R.string.summary_pref_privilege_hide_self_package),
            checked = privilegeHideSelfPackage,
            onCheckedChange = { newValue ->
                privilegeHideSelfPackage = newValue
                MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_HIDE_SELF_PACKAGE, newValue)
                enqueueHideWork {
                    runCatching { PrivilegeSettingsClient.sync() }.getOrDefault(false)
                    null
                }
            }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_privilege_ports),
            summary = stringResource(R.string.summary_pref_privilege_ports),
            checked = privilegePorts,
            onCheckedChange = { newValue ->
                privilegePorts = newValue
                MmkvManager.encodeSettings(AppConfig.PREF_PRIVILEGE_PORTS, newValue)
                enqueueHideWork {
                    val ok = PrivilegePortsManager.applyFromPrefs(context.applicationContext)
                    context.getString(
                        when {
                            !newValue && ok -> R.string.toast_privilege_ports_cleared
                            newValue && ok -> R.string.toast_privilege_ports_applied
                            else -> R.string.toast_privilege_ports_failed
                        }
                    )
                }
            }
        )
        SettingsMenuItem(
            title = stringResource(R.string.title_pref_privilege_module_status),
            subtitle = privilegeModuleSummary,
            onClick = {
                enqueueHideWork {
                    val probe = runCatching { PrivilegeSettingsClient.refresh() }.getOrElse {
                        PrivilegeSettingsClient.Probe(
                            PrivilegeSettingsClient.ProbeResult.ERROR,
                            detail = it.message,
                        )
                    }
                    val toastText = when (probe.result) {
                        PrivilegeSettingsClient.ProbeResult.ACTIVE ->
                            context.getString(R.string.toast_privilege_module_active)
                        PrivilegeSettingsClient.ProbeResult.HOOK_LOADED_INACTIVE ->
                            context.getString(R.string.toast_privilege_module_loaded_inactive)
                        PrivilegeSettingsClient.ProbeResult.TRANSACTION_UNHANDLED ->
                            context.getString(R.string.toast_privilege_module_unhandled)
                        PrivilegeSettingsClient.ProbeResult.UNAUTHORIZED ->
                            context.getString(R.string.toast_privilege_module_unauthorized)
                        PrivilegeSettingsClient.ProbeResult.BINDER_UNAVAILABLE ->
                            context.getString(R.string.toast_privilege_module_binder)
                        PrivilegeSettingsClient.ProbeResult.ERROR ->
                            context.getString(
                                R.string.toast_privilege_module_error,
                                probe.detail ?: "unknown"
                            )
                    }
                    runCatching { PrivilegeSettingsClient.sync() }
                    toastText
                }
            }
        )
        SettingsMenuItem(
            title = stringResource(R.string.title_pref_privilege_self_test),
            subtitle = if (privilegeSelfTestRunning) {
                stringResource(R.string.summary_pref_privilege_self_test_running)
            } else {
                stringResource(R.string.summary_pref_privilege_self_test)
            },
            onClick = {
                if (privilegeSelfTestRunning) return@SettingsMenuItem
                privilegeSelfTestRunning = true
                runPrivilegeSelfTest(context, scope) { ui, errorMessage ->
                    privilegeSelfTestRunning = false
                    if (ui != null) {
                        privilegeSelfTestUi = ui
                    } else {
                        privilegeSelfTestError = errorMessage ?: "unknown"
                    }
                }
            }
        )
    }

    privilegeSelfTestUi?.let { ui ->
        PrivilegeSelfTestDialog(
            ui = ui,
            onCopy = {
                Utils.setClipboard(context, ui.copyText)
                Toast.makeText(
                    context,
                    R.string.toast_privilege_self_test_copied,
                    Toast.LENGTH_SHORT
                ).show()
            },
            onAddSelf = if (ui.selfMissing) {
                {
                    addSelfToHideTargets()
                    privilegeSelfTestUi = null
                }
            } else null,
            onDismiss = { privilegeSelfTestUi = null }
        )
    }
    privilegeSelfTestError?.let { errorMessage ->
        AlertDialog(
            onDismissRequest = { privilegeSelfTestError = null },
            title = { Text(stringResource(R.string.title_privilege_self_test_result)) },
            text = {
                Text(
                    context.getString(
                        R.string.summary_pref_privilege_self_test_error,
                        errorMessage
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = { privilegeSelfTestError = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}
