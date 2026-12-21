package com.v2ray.ang.ui.settings

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.MmkvManager.rememberMmkvBool
import com.v2ray.ang.handler.MmkvManager.rememberMmkvString
import com.v2ray.ang.handler.SettingsChangeManager
import com.v2ray.ang.ui.compose.SettingsGroupCard
import com.v2ray.ang.ui.compose.SettingsListItem
import com.v2ray.ang.ui.compose.SettingsSwitchItem
import com.v2ray.ang.ui.compose.ThemeManager

/** Display density, list behaviour and visual theme. */
@Composable
internal fun AppearancePage() {
    var doubleColumnDisplay by rememberMmkvBool(AppConfig.PREF_DOUBLE_COLUMN_DISPLAY, false)
    var groupAllDisplay by rememberMmkvBool(AppConfig.PREF_GROUP_ALL_DISPLAY, false)
    var language by remember {
        mutableStateOf(
            MmkvManager.decodeSettingsString(AppConfig.PREF_LANGUAGE, "auto") ?: "auto"
        )
    }
    var uiModeNight by rememberMmkvString(AppConfig.PREF_UI_MODE_NIGHT, "0")
    var dynamicColor by rememberMmkvBool(AppConfig.PREF_DYNAMIC_COLOR, true)

    val dynamicColorSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    LaunchedEffect(dynamicColorSupported) {
        if (!dynamicColorSupported && dynamicColor) {
            dynamicColor = false
            ThemeManager.setDynamicColorEnabled(false)
        }
    }
    val languageEntries = stringArrayResource(R.array.language_select).toList()
    val languageValues = stringArrayResource(R.array.language_select_value).toList()
    val uiModeNightEntries = stringArrayResource(R.array.ui_mode_night).toList()
    val uiModeNightValues = stringArrayResource(R.array.ui_mode_night_value).toList()

    MoreSectionLabel(R.string.more_section_display)
    SettingsGroupCard {
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_double_column_display),
            summary = stringResource(R.string.summary_pref_double_column_display),
            checked = doubleColumnDisplay,
            onCheckedChange = {
                doubleColumnDisplay = it
                SettingsChangeManager.makeSetupGroupTab()
            }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_group_all_display),
            summary = stringResource(R.string.summary_pref_group_all_display),
            checked = groupAllDisplay,
            onCheckedChange = {
                groupAllDisplay = it
                SettingsChangeManager.makeSetupGroupTab()
            }
        )
    }

    MoreSectionLabel(R.string.more_section_language_theme)
    SettingsGroupCard {
        SettingsListItem(
            title = stringResource(R.string.title_language),
            entries = languageEntries,
            values = languageValues,
            selectedValue = language,
            onSelected = {
                language = it
                AppLocaleManager.setApplicationLanguage(it)
            }
        )
        SettingsListItem(
            title = stringResource(R.string.title_pref_ui_mode_night),
            entries = uiModeNightEntries,
            values = uiModeNightValues,
            selectedValue = uiModeNight,
            onSelected = {
                uiModeNight = it
                ThemeManager.setThemeMode(it)
            }
        )
        SettingsSwitchItem(
            title = stringResource(R.string.title_pref_dynamic_color),
            summary = stringResource(R.string.summary_pref_dynamic_color),
            checked = dynamicColor,
            enabled = dynamicColorSupported,
            onCheckedChange = {
                dynamicColor = it
                ThemeManager.setDynamicColorEnabled(it)
            }
        )
    }
}
