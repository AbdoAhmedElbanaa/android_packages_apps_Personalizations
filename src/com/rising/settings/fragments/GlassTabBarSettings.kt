/*
 * Copyright (C) 2026 The PenguinOS Project & RisingOS Revived
 * SPDX-License-Identifier: Apache-2.0
 */
package com.rising.settings.fragments

import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.preference.Preference
import com.android.internal.logging.nano.MetricsProto
import com.android.settings.R
import com.android.settings.preferences.SecureSettingSeekBarPreference
import com.android.settings.search.BaseSearchIndexProvider
import com.android.settingslib.search.SearchIndexable

@SearchIndexable
class GlassTabBarSettings : OptimizedSettingsFragment() {

    companion object {
        const val TAG = "GlassTabBarSettings"

        private const val KEY_BLUR = "penguin_liquid_glass_blur"
        private const val KEY_TINT = "penguin_liquid_glass_tint"
        private const val KEY_FROST = "penguin_liquid_glass_frost"
        private const val KEY_HIGHLIGHT = "penguin_liquid_glass_highlight"
        private const val KEY_REFRACTION = "penguin_liquid_glass_refraction"
        private const val KEY_RESET = "glass_tab_bars_reset"

        private val SLIDER_DEFAULTS = listOf(
            KEY_BLUR to 100,
            KEY_TINT to 0,
            KEY_FROST to 100,
            KEY_HIGHLIGHT to 100,
            KEY_REFRACTION to 60,
        )

        @JvmField
        val SEARCH_INDEX_DATA_PROVIDER =
            object : BaseSearchIndexProvider(R.xml.glass_tab_bar_settings) {
                override fun getNonIndexableKeys(context: Context): List<String> {
                    return super.getNonIndexableKeys(context).toMutableList()
                }
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        addPreferencesFromResource(R.xml.glass_tab_bar_settings)

        findPreference<Preference>(KEY_RESET)?.setOnPreferenceClickListener {
            val resolver = requireContext().contentResolver
            for ((key, def) in SLIDER_DEFAULTS) {
                findPreference<SecureSettingSeekBarPreference>(key)?.setValue(def, true)
                Settings.Secure.putString(resolver, key, null)
            }
            Toast.makeText(requireContext(), R.string.glass_tab_bars_reset_done, Toast.LENGTH_SHORT)
                .show()
            true
        }
    }

    override fun getMetricsCategory(): Int = MetricsProto.MetricsEvent.VIEW_UNKNOWN
}
