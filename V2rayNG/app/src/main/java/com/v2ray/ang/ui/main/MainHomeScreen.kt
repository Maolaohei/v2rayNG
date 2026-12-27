package com.v2ray.ang.ui.main

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.v2ray.ang.R
import com.v2ray.ang.dto.CertPinMismatch
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.extension.toTrafficString
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.TrafficStatsManager
import com.v2ray.ang.ui.compose.AppCard
import com.v2ray.ang.ui.compose.AppPageHorizontalPadding
import com.v2ray.ang.ui.compose.AppSectionLabel
import com.v2ray.ang.ui.compose.appPageBackground
import com.v2ray.ang.ui.compose.extendedColors

/**
 * Home connection page. All connection state comes from MainViewModel/MainActivity;
 * this screen only renders it and forwards intents.
 */
@Composable
fun MainHomeScreen(
    isRunning: Boolean,
    isTesting: Boolean,
    statusText: String,
    selectedGuid: String?,
    runMode: RunMode,
    isSwitchingMode: Boolean,
    pendingRunMode: RunMode?,
    startError: String?,
    certPinMismatch: CertPinMismatch?,
    onAction: (MainAction) -> Unit,
    onOpenSubscriptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var nodeRemarks by remember { mutableStateOf("") }
    LaunchedEffect(selectedGuid) {
        nodeRemarks = selectedGuid?.let { MmkvManager.decodeServerConfig(it)?.remarks.orEmpty() } ?: ""
    }

    // Prewarm the root probe off the main thread so the first start never spawns su on UI.
    LaunchedEffect(Unit) {
        LauncherManager.prewarmRootCache()
    }

    // Cached latency and region from the last delay test.
    var latencyMs by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(selectedGuid) {
        latencyMs = selectedGuid?.let {
            MmkvManager.decodeServerAffiliationInfo(it)?.testDelayMillis?.takeIf { d -> d >= 0L }
        }
    }
    val regionText = remember(statusText) { parseRegionFromContent(statusText) }
    val detailText = remember(statusText) { parseStatusDetail(statusText) }

    // 24h traffic (single polling owner in TrafficStatsManager).
    var dayTraffic by remember { mutableLongStateOf(0L) }
    DisposableEffect(Unit) {
        val listener: (Long) -> Unit = { dayTraffic = it }
        TrafficStatsManager.addDayTrafficListener(listener)
        onDispose { TrafficStatsManager.removeDayTrafficListener(listener) }
    }

    val ext = extendedColors()
    val statusColor by animateColorAsState(
        targetValue = if (isRunning) ext.running else MaterialTheme.colorScheme.outline,
        label = "statusColor"
    )
    val statusTitle = stringResource(
        if (isRunning) R.string.home_status_running else R.string.home_status_stopped
    )
    val switchCaption = when {
        isRunning -> statusText.ifBlank { stringResource(R.string.home_status_running) }
        else -> stringResource(R.string.home_status_stopped)
    }
    val modeHint = stringResource(
        when (runMode) {
            RunMode.ROOT -> R.string.home_mode_hint_root
            RunMode.VPN -> R.string.home_mode_hint_vpn
            RunMode.PROXY_ONLY -> R.string.home_mode_hint_proxy
        }
    )
    val modeTitle = stringResource(
        when (runMode) {
            RunMode.ROOT -> R.string.home_mode_root
            RunMode.VPN -> R.string.home_mode_vpn
            RunMode.PROXY_ONLY -> R.string.home_mode_proxy
        }
    )
    val switchingText = when {
        !isSwitchingMode -> null
        pendingRunMode == RunMode.ROOT -> stringResource(R.string.home_mode_checking_root)
        else -> stringResource(R.string.home_mode_waiting_vpn)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .appPageBackground()
            .verticalScroll(rememberScrollState())
    ) {
        AppSectionLabel(R.string.home_connection_status)

        // ---- Connection hero card ----
        AppCard(modifier = Modifier.padding(horizontal = AppPageHorizontalPadding)) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .background(statusColor.copy(alpha = 0.14f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .background(statusColor, CircleShape),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = statusTitle,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = statusColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (detailText.isNotEmpty()) {
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = if (isTesting) {
                        stringResource(R.string.home_status_checking)
                    } else if (isRunning) {
                        stringResource(R.string.home_tap_to_test)
                    } else {
                        stringResource(R.string.home_start_first)
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isRunning || isTesting) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.clickable(
                        enabled = isRunning && !isTesting,
                    ) { onAction(MainAction.TestCurrentServer) },
                )
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = modeTitle,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = switchCaption,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics {
                                contentDescription = switchCaption
                            },
                        )
                    }
                    Switch(
                        checked = isRunning,
                        enabled = selectedGuid != null && !isSwitchingMode,
                        onCheckedChange = { onAction(MainAction.ToggleService) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onSecondary,
                            checkedTrackColor = MaterialTheme.colorScheme.secondary,
                        ),
                    )
                }
            }
        }
        Text(
            text = stringResource(
                if (isRunning) R.string.home_switch_footer_running else R.string.home_switch_footer
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = AppPageHorizontalPadding, vertical = 8.dp),
        )

        if (!startError.isNullOrBlank()) {
            AppCard(
                modifier = Modifier.padding(horizontal = AppPageHorizontalPadding, vertical = 4.dp),
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = stringResource(R.string.home_error_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = startError,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { onAction(MainAction.DismissStartError) }) {
                            Text(stringResource(R.string.home_error_dismiss))
                        }
                        TextButton(onClick = { onAction(MainAction.RetryServiceStart) }) {
                            Text(stringResource(R.string.home_error_retry))
                        }
                    }
                }
            }
        }

        if (certPinMismatch != null) {
            AppCard(
                modifier = Modifier.padding(horizontal = AppPageHorizontalPadding, vertical = 4.dp),
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = stringResource(R.string.home_cert_pin_mismatch_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.home_cert_pin_mismatch_body,
                            shortHash(certPinMismatch.pinned),
                            shortHash(certPinMismatch.actual),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { onAction(MainAction.DismissCertPinMismatch) }) {
                            Text(stringResource(R.string.home_error_dismiss))
                        }
                        TextButton(onClick = {
                            onAction(MainAction.UpdateCertPin(certPinMismatch.guid, certPinMismatch.actual))
                        }) {
                            Text(stringResource(R.string.home_cert_pin_update))
                        }
                        TextButton(onClick = {
                            onAction(MainAction.ClearCertPin(certPinMismatch.guid))
                        }) {
                            Text(stringResource(R.string.home_cert_pin_clear))
                        }
                    }
                }
            }
        }

        // ---- Status metrics ----
        AppSectionLabel(R.string.home_section_status)
        AppCard(modifier = Modifier.padding(horizontal = AppPageHorizontalPadding)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HomeMetric(
                    label = stringResource(R.string.home_metric_region),
                    value = regionText ?: stringResource(R.string.home_metric_region_unknown),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                )
                VerticalDivider(
                    modifier = Modifier.height(40.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
                HomeMetric(
                    label = stringResource(R.string.home_metric_latency),
                    value = latencyMs?.let {
                        stringResource(R.string.home_metric_latency_ms, it.toInt())
                    } ?: stringResource(R.string.home_metric_latency_unknown),
                    valueColor = if (latencyMs != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                VerticalDivider(
                    modifier = Modifier.height(40.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
                HomeMetric(
                    label = stringResource(R.string.home_traffic_24h),
                    value = dayTraffic.toTrafficString(),
                    valueColor = MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        // ---- Run mode ----
        AppSectionLabel(R.string.home_mode_label)
        AppCard(modifier = Modifier.padding(horizontal = AppPageHorizontalPadding)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ModeButton(
                    label = stringResource(R.string.home_mode_root),
                    selected = runMode == RunMode.ROOT,
                    enabled = !isSwitchingMode,
                    onClick = { onAction(MainAction.SelectRunMode(RunMode.ROOT)) },
                    modifier = Modifier.weight(1f),
                )
                ModeButton(
                    label = stringResource(R.string.home_mode_vpn),
                    selected = runMode == RunMode.VPN,
                    enabled = !isSwitchingMode,
                    onClick = { onAction(MainAction.SelectRunMode(RunMode.VPN)) },
                    modifier = Modifier.weight(1f),
                )
                ModeButton(
                    label = stringResource(R.string.home_mode_proxy),
                    selected = runMode == RunMode.PROXY_ONLY,
                    enabled = !isSwitchingMode,
                    onClick = { onAction(MainAction.SelectRunMode(RunMode.PROXY_ONLY)) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = AppPageHorizontalPadding, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (switchingText != null) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(8.dp))
            }
            Text(
                text = switchingText ?: modeHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- Current node ----
        AppSectionLabel(R.string.home_section_node)
        AppCard(
            modifier = Modifier.padding(horizontal = AppPageHorizontalPadding),
            onClick = onOpenSubscriptions,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.home_current_node),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = nodeRemarks.ifBlank { stringResource(R.string.home_select_node_hint) },
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.home_goto_subscription_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.home_change_node),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "›",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun HomeMetric(label: String, value: String, valueColor: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
        )
    }
}

@Composable
private fun ModeButton(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    val background = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val foreground = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val outline = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    }
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.55f)
            .clip(shape)
            .background(background)
            .border(1.dp, outline, shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Extracts "(CC) x.x.x.x" country code from delay-test result content (fork logic). */
private fun parseRegionFromContent(content: String?): String? {
    if (content.isNullOrBlank()) return null
    val regionMatch = Regex("""\(([A-Za-z]{2}|[^)\n]{1,24})\)\s*\S+""")
        .findAll(content)
        .lastOrNull()
    val region = regionMatch?.groupValues?.getOrNull(1)?.trim()
    return region?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }?.uppercase()
}

/** Status detail line: latency + masked IP (e.g. "123ms · (US) 1.2.***.***"). */
private fun parseStatusDetail(content: String?): String {
    if (content.isNullOrBlank()) return ""
    val latency = Regex("""(?i)(?:took|latency|delay|延时|延迟)\s*(\d+)\s*(?:ms|毫秒)?|(\d+)\s*ms\b""")
        .find(content)
        ?.groupValues
        ?.drop(1)
        ?.firstOrNull { it.isNotBlank() }
    val masked = content.replace(Regex("""\b\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")) { m ->
        val p = m.value.split(".")
        "${p[0]}.${p[1]}.***.***"
    }
    val region = parseRegionFromContent(masked)?.let { "($it)" } ?: ""
    return buildString {
        latency?.let { append("${it}ms") }
        if (region.isNotEmpty()) {
            if (isNotEmpty()) append(" · ")
            append(region)
        }
        if (isEmpty()) append(masked.trim())
    }
}

private fun shortHash(value: String): String =
    if (value.length <= 16) value else "${value.take(8)}…${value.takeLast(8)}"
