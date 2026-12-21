package com.v2ray.ang.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.enums.RunMode
import com.v2ray.ang.handler.MmkvManager.rememberMmkvBool
import com.v2ray.ang.handler.MmkvManager.rememberMmkvString
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.compose.SettingsEditItem
import com.v2ray.ang.ui.compose.SettingsGroupCard
import com.v2ray.ang.ui.compose.SettingsListItem
import com.v2ray.ang.ui.compose.SettingsSwitchItem

/** VPN interface, DNS family choices and the hev-socks5-tunnel engine. */
@Composable
internal fun VpnTunnelPage() {
    var ipv6Enabled by rememberMmkvBool(AppConfig.PREF_IPV6_ENABLED, false)
    var preferIpv6 by rememberMmkvBool(AppConfig.PREF_PREFER_IPV6, false)
    var vpnBypassLan by rememberMmkvString(
        AppConfig.PREF_VPN_BYPASS_LAN,
        AppConfig.DEFAULT_VPN_BYPASS_LAN
    )
    var vpnInterfaceAddress by rememberMmkvString(
        AppConfig.PREF_VPN_INTERFACE_ADDRESS_CONFIG_INDEX,
        "0"
    )
    var vpnMtu by rememberMmkvString(AppConfig.PREF_VPN_MTU, "")
    var useHevTun by rememberMmkvBool(AppConfig.PREF_USE_HEV_TUNNEL, true)
    var enableLocalProxy by rememberMmkvBool(AppConfig.PREF_ENABLE_LOCAL_PROXY, true)
    var hevTunLogLevel by rememberMmkvString(
        AppConfig.PREF_HEV_TUNNEL_LOGLEVEL,
        AppConfig.DEFAULT_HEV_TUNNEL_LOGLEVEL
    )
    var hevTunRwTimeout by rememberMmkvString(AppConfig.PREF_HEV_TUNNEL_RW_TIMEOUT, "")

    val isVpn = SettingsManager.getRunMode() == RunMode.VPN
    val hevTunEnabled = isVpn && useHevTun
    val bypassLanEntries = stringArrayResource(R.array.vpn_bypass_lan).toList()
    val bypassLanValues = stringArrayResource(R.array.vpn_bypass_lan_value).toList()
    val interfaceAddrEntries = stringArrayResource(R.array.vpn_interface_address).toList()
    val interfaceAddrValues = stringArrayResource(R.array.vpn_interface_address_value).toList()
    val hevLogEntries = stringArrayResource(R.array.hev_tunnel_loglevel).toList()
    val hevLogValues = stringArrayResource(R.array.hev_tunnel_loglevel).toList()

    MoreSectionLabel(R.string.more_section_vpn_dns)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_ipv6_enabled),
            summary = stringResource(R.string.summary_pref_ipv6_enabled),
            checked = ipv6Enabled,
            onCheckedChange = { ipv6Enabled = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_prefer_ipv6),
            summary = stringResource(R.string.summary_pref_prefer_ipv6),
            checked = preferIpv6,
            onCheckedChange = { preferIpv6 = it }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_vpn_bypass_lan),
            entries = bypassLanEntries,
            values = bypassLanValues,
            selectedValue = vpnBypassLan,
            enabled = isVpn,
            onSelected = { vpnBypassLan = it }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_vpn_interface_address),
            entries = interfaceAddrEntries,
            values = interfaceAddrValues,
            selectedValue = vpnInterfaceAddress,
            enabled = isVpn,
            onSelected = { vpnInterfaceAddress = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_vpn_mtu),
            value = vpnMtu,
            enabled = isVpn,
            keyboardNumber = true,
            onValueChanged = { vpnMtu = it }
        )
    }

    MoreSectionLabel(R.string.more_section_tun_engine)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_use_hev_tunnel),
            summary = stringResource(R.string.summary_pref_use_hev_tunnel),
            checked = useHevTun,
            enabled = isVpn,
            onCheckedChange = {
                useHevTun = it
                if (it && !enableLocalProxy) enableLocalProxy = true
            }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_hev_tunnel_loglevel),
            entries = hevLogEntries,
            values = hevLogValues,
            selectedValue = hevTunLogLevel,
            enabled = hevTunEnabled,
            onSelected = { hevTunLogLevel = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_hev_tunnel_rw_timeout),
            value = hevTunRwTimeout,
            enabled = hevTunEnabled,
            keyboardNumber = true,
            onValueChanged = { hevTunRwTimeout = it }
        )
    }
}

/** Traffic processing, routing/DNS and the local SOCKS endpoint. */
@Composable
internal fun CoreDnsProxyPage() {
    var sniffingEnabled by rememberMmkvBool(AppConfig.PREF_SNIFFING_ENABLED, true)
    var routeOnlyEnabled by rememberMmkvBool(AppConfig.PREF_ROUTE_ONLY_ENABLED, false)
    var outboundResolveMethod by rememberMmkvString(
        AppConfig.PREF_OUTBOUND_DOMAIN_RESOLVE_METHOD,
        AppConfig.DEFAULT_OUTBOUND_DOMAIN_RESOLVE_METHOD
    )
    var useHevTun by rememberMmkvBool(AppConfig.PREF_USE_HEV_TUNNEL, true)
    var enableLocalProxy by rememberMmkvBool(AppConfig.PREF_ENABLE_LOCAL_PROXY, true)
    var appendHttpProxy by rememberMmkvBool(AppConfig.PREF_APPEND_HTTP_PROXY, false)
    var proxySharing by rememberMmkvBool(AppConfig.PREF_PROXY_SHARING, false)
    var dynamicSocksPort by rememberMmkvBool(AppConfig.PREF_DYNAMIC_SOCKS_PORT, false)
    var socksPort by rememberMmkvString(AppConfig.PREF_SOCKS_PORT, "")
    var socksUsername by rememberMmkvString(AppConfig.PREF_SOCKS_USERNAME, "")
    var socksPassword by rememberMmkvString(AppConfig.PREF_SOCKS_PASSWORD, "")
    var socksEnableUdp by rememberMmkvBool(
        AppConfig.PREF_SOCKS_ENABLE_UDP,
        AppConfig.DEFAULT_SOCKS_ENABLE_UDP
    )
    var remoteDns by rememberMmkvString(AppConfig.PREF_REMOTE_DNS, "")
    var domesticDns by rememberMmkvString(AppConfig.PREF_DOMESTIC_DNS, "")
    var dnsHosts by rememberMmkvString(AppConfig.PREF_DNS_HOSTS, "")
    var coreLogLevel by rememberMmkvString(AppConfig.PREF_LOGLEVEL, "warning")

    val isVpn = SettingsManager.getRunMode() == RunMode.VPN
    val localProxyForced = isVpn && useHevTun
    val effectiveLocalProxy = enableLocalProxy || localProxyForced
    val outboundResolveEntries =
        stringArrayResource(R.array.outbound_domain_resolve_method).toList()
    val outboundResolveValues =
        stringArrayResource(R.array.outbound_domain_resolve_method_value).toList()
    val coreLogLevelEntries = stringArrayResource(R.array.core_loglevel).toList()
    val coreLogLevelValues = stringArrayResource(R.array.core_loglevel).toList()

    MoreSectionLabel(R.string.more_section_traffic)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_sniffing_enabled),
            summary = stringResource(R.string.summary_pref_sniffing_enabled),
            checked = sniffingEnabled,
            onCheckedChange = { sniffingEnabled = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_route_only_enabled),
            summary = stringResource(R.string.summary_pref_route_only_enabled),
            checked = routeOnlyEnabled,
            onCheckedChange = { routeOnlyEnabled = it }
        )
        SettingsListItem(
            title = stringResource(R.string.title_outbound_domain_resolve_method),
            entries = outboundResolveEntries,
            values = outboundResolveValues,
            selectedValue = outboundResolveMethod,
            onSelected = { outboundResolveMethod = it }
        )
    }

    MoreSectionLabel(R.string.more_section_local_proxy)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_enable_local_proxy),
            summary = stringResource(R.string.summary_pref_enable_local_proxy),
            checked = enableLocalProxy,
            enabled = !localProxyForced,
            onCheckedChange = {
                if (!localProxyForced) {
                    enableLocalProxy = it
                    if (!it && appendHttpProxy) appendHttpProxy = false
                }
            }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_append_http_proxy),
            summary = stringResource(R.string.summary_pref_append_http_proxy),
            checked = appendHttpProxy,
            enabled = effectiveLocalProxy,
            onCheckedChange = { appendHttpProxy = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_proxy_sharing_enabled),
            summary = stringResource(R.string.summary_pref_proxy_sharing_enabled),
            checked = proxySharing,
            enabled = effectiveLocalProxy,
            onCheckedChange = { proxySharing = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_dynamic_socks_port),
            summary = stringResource(R.string.summary_pref_dynamic_socks_port),
            checked = dynamicSocksPort,
            enabled = effectiveLocalProxy,
            onCheckedChange = { dynamicSocksPort = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_socks_port),
            value = socksPort,
            enabled = effectiveLocalProxy && !dynamicSocksPort,
            keyboardNumber = true,
            onValueChanged = { socksPort = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_socks_username),
            value = socksUsername,
            enabled = effectiveLocalProxy,
            onValueChanged = { socksUsername = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_socks_password),
            value = socksPassword,
            enabled = effectiveLocalProxy,
            isPassword = true,
            onValueChanged = { socksPassword = it }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_socks_enable_udp),
            summary = stringResource(R.string.summary_pref_socks_enable_udp),
            checked = socksEnableUdp,
            enabled = effectiveLocalProxy,
            onCheckedChange = { socksEnableUdp = it }
        )
    }

    MoreSectionLabel(R.string.more_section_dns)
    SettingsGroupCard {
        SettingsEditItem(
            title = stringResource(R.string.title_pref_remote_dns),
            value = remoteDns,
            onValueChanged = { remoteDns = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_domestic_dns),
            value = domesticDns,
            onValueChanged = { domesticDns = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_dns_hosts),
            value = dnsHosts,
            onValueChanged = { dnsHosts = it }
        )
    }

    MoreSectionLabel(R.string.more_section_logging)
    SettingsGroupCard {
        SettingsListItem(
            title = stringResource(R.string.title_core_loglevel),
            entries = coreLogLevelEntries,
            values = coreLogLevelValues,
            selectedValue = coreLogLevel,
            onSelected = { coreLogLevel = it }
        )
    }
}

/** Mux, TLS fragmentation and Observatory scheduling. */
@Composable
internal fun ProxyProtocolPage(viewModel: SettingsViewModel) {
    var mux by rememberMmkvBool(AppConfig.PREF_MUX_ENABLED, false)
    var muxConcurrency by rememberMmkvString(AppConfig.PREF_MUX_CONCURRENCY, "8")
    var muxXudpConcurrency by rememberMmkvString(
        AppConfig.PREF_MUX_XUDP_CONCURRENCY,
        AppConfig.DEFAULT_MUX_XUDP_CONCURRENCY
    )
    var muxXudpQuic by rememberMmkvString(AppConfig.PREF_MUX_XUDP_QUIC, "reject")
    var fragment by rememberMmkvBool(AppConfig.PREF_FRAGMENT_ENABLED, false)
    var fragmentPackets by rememberMmkvString(AppConfig.PREF_FRAGMENT_PACKETS, "tlshello")
    var fragmentLength by rememberMmkvString(AppConfig.PREF_FRAGMENT_LENGTH, "50-100")
    var fragmentInterval by rememberMmkvString(AppConfig.PREF_FRAGMENT_INTERVAL, "10-20")
    var fragmentMaxSplit by rememberMmkvString(AppConfig.PREF_FRAGMENT_MAXSPLIT, "10")
    var observatoryLeastPingInterval by rememberMmkvString(
        AppConfig.PREF_OBSERVATORY_LEAST_PING_INTERVAL,
        AppConfig.OBSERVATORY_LEAST_PING_INTERVAL
    )
    var observatoryLeastLoadInterval by rememberMmkvString(
        AppConfig.PREF_OBSERVATORY_LEAST_LOAD_INTERVAL,
        AppConfig.OBSERVATORY_LEAST_LOAD_INTERVAL
    )
    var observatoryLeastLoadMethod by rememberMmkvString(
        AppConfig.PREF_OBSERVATORY_LEAST_LOAD_METHOD,
        AppConfig.OBSERVATORY_LEAST_LOAD_METHOD
    )
    var observatoryLeastLoadSampling by rememberMmkvString(
        AppConfig.PREF_OBSERVATORY_LEAST_LOAD_SAMPLING,
        AppConfig.OBSERVATORY_LEAST_LOAD_SAMPLING
    )
    var observatoryLeastLoadTimeout by rememberMmkvString(
        AppConfig.PREF_OBSERVATORY_LEAST_LOAD_TIMEOUT,
        AppConfig.OBSERVATORY_LEAST_LOAD_TIMEOUT
    )

    val xudpQuicEntries = stringArrayResource(R.array.mux_xudp_quic_entries).toList()
    val xudpQuicValues = stringArrayResource(R.array.mux_xudp_quic_value).toList()
    val fragmentPacketsEntries = stringArrayResource(R.array.fragment_packets).toList()
    val fragmentPacketsValues = stringArrayResource(R.array.fragment_packets).toList()
    val observatoryLeastLoadMethodEntries =
        stringArrayResource(R.array.observatory_least_load_method).toList()
    val observatoryLeastLoadMethodValues =
        stringArrayResource(R.array.observatory_least_load_method).toList()
    val muxXudpConcurrencyInt =
        muxXudpConcurrency.toIntOrNull() ?: AppConfig.DEFAULT_MUX_XUDP_CONCURRENCY.toInt()

    MoreSectionLabel(R.string.title_mux_settings)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_mux_enabled),
            summary = stringResource(R.string.summary_pref_mux_enabled),
            checked = mux,
            onCheckedChange = { mux = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_mux_concurrency),
            value = muxConcurrency,
            enabled = mux,
            keyboardNumber = true,
            onValueChanged = { muxConcurrency = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_mux_xudp_concurrency),
            value = muxXudpConcurrency,
            enabled = mux,
            keyboardNumber = true,
            onValueChanged = { muxXudpConcurrency = it }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_mux_xudp_quic),
            entries = xudpQuicEntries,
            values = xudpQuicValues,
            selectedValue = muxXudpQuic,
            enabled = mux && muxXudpConcurrencyInt >= 0,
            onSelected = { muxXudpQuic = it }
        )
    }

    MoreSectionLabel(R.string.title_fragment_settings)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_fragment_enabled),
            checked = fragment,
            onCheckedChange = { fragment = it }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_fragment_packets),
            entries = fragmentPacketsEntries,
            values = fragmentPacketsValues,
            selectedValue = fragmentPackets,
            enabled = fragment,
            onSelected = { fragmentPackets = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_fragment_length),
            value = fragmentLength,
            enabled = fragment,
            onValueChanged = { fragmentLength = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_fragment_interval),
            value = fragmentInterval,
            enabled = fragment,
            onValueChanged = { fragmentInterval = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_fragment_maxsplit),
            value = fragmentMaxSplit,
            enabled = fragment,
            keyboardNumber = true,
            onValueChanged = { fragmentMaxSplit = it }
        )
    }

    MoreSectionLabel(R.string.title_observatory_settings)
    SettingsGroupCard {
        SettingsEditItem(
            title = stringResource(R.string.title_pref_observatory_least_ping_interval),
            value = observatoryLeastPingInterval,
            onValueChanged = {
                viewModel.validateObservatoryDuration(it)?.let { value ->
                    observatoryLeastPingInterval = value
                }
            }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_observatory_least_load_interval),
            value = observatoryLeastLoadInterval,
            onValueChanged = {
                viewModel.validateObservatoryDuration(it)?.let { value ->
                    observatoryLeastLoadInterval = value
                }
            }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_observatory_least_load_method),
            entries = observatoryLeastLoadMethodEntries,
            values = observatoryLeastLoadMethodValues,
            selectedValue = observatoryLeastLoadMethod,
            onSelected = { observatoryLeastLoadMethod = it }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_observatory_least_load_sampling),
            value = observatoryLeastLoadSampling,
            keyboardNumber = true,
            onValueChanged = {
                viewModel.validateObservatorySampling(it)?.let { value ->
                    observatoryLeastLoadSampling = value
                }
            }
        )
        SettingsEditItem(
            title = stringResource(R.string.title_pref_observatory_least_load_timeout),
            value = observatoryLeastLoadTimeout,
            onValueChanged = {
                viewModel.validateObservatoryDuration(it)?.let { value ->
                    observatoryLeastLoadTimeout = value
                }
            }
        )
    }
}
