package com.v2ray.ang.enums

import com.v2ray.ang.AppConfig

/**
 * Single source of truth for how the core reaches the network.
 *
 * [storageValue] is also the value persisted in [AppConfig.PREF_MODE]. The legacy
 * [AppConfig.PREF_ROOT_MODE_ENABLE] switch is migrated into [ROOT] at startup.
 */
enum class RunMode(val storageValue: String) {
    ROOT(AppConfig.MODE_ROOT),
    VPN(AppConfig.VPN),
    PROXY_ONLY(AppConfig.MODE_PROXY_ONLY);

    /**
     * Prerequisite the UI must satisfy before this mode can be selected.
     * ROOT needs a fresh `su` probe, VPN needs VpnService consent.
     */
    val prerequisite: RunModePrerequisite
        get() = when (this) {
            ROOT -> RunModePrerequisite.ROOT_ACCESS
            VPN -> RunModePrerequisite.VPN_CONSENT
            PROXY_ONLY -> RunModePrerequisite.NONE
        }

    val needsVpnService: Boolean
        get() = this == VPN

    val canShareToLan: Boolean
        get() = this == ROOT || this == VPN

    companion object {
        fun fromStorage(value: String?): RunMode? =
            entries.firstOrNull { it.storageValue == value }

        /**
         * Resolves old preferences. An enabled legacy root switch always wins over the
         * old VPN/proxy dropdown so an upgrading root user lands in ROOT, not VPN.
         */
        fun resolveLegacy(storedMode: String?, legacyRootEnabled: Boolean): RunMode {
            if (legacyRootEnabled) return ROOT
            return fromStorage(storedMode) ?: VPN
        }
    }
}

enum class RunModePrerequisite {
    NONE,
    ROOT_ACCESS,
    VPN_CONSENT,
}
