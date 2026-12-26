/*
 * Copyright (C) 2026 The PenguinOS Project & RisingOS Revived
 * SPDX-License-Identifier: Apache-2.0
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.rising.settings.fragments

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.internal.logging.nano.MetricsProto
import com.android.internal.penguin.glass.LiquidTabBars
import com.android.settings.R
import com.android.settings.SettingsPreferenceFragment
import com.android.settings.widget.scrollbar
import com.android.settingslib.spa.framework.theme.SettingsSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class GlassBarMode { FLOAT, ABOVE, OFF }

private data class GlassTabBarAppState(
    val entry: AppListEntry,
    val mode: GlassBarMode,
)

class GlassTabBarAppsSettings : SettingsPreferenceFragment() {

    override fun getMetricsCategory(): Int = MetricsProto.MetricsEvent.VIEW_UNKNOWN

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = ComposeView(requireContext()).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            MaterialTheme {
                GlassTabBarAppsContent(context = requireContext())
            }
        }
    }
}

private fun readPkgSet(context: Context, key: String, defaultCsv: String? = null): MutableSet<String> {
    val raw = Settings.Secure.getString(context.contentResolver, key) ?: defaultCsv ?: ""
    return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
}

private fun writePkgSet(context: Context, key: String, values: Set<String>) {
    Settings.Secure.putString(context.contentResolver, key, values.sorted().joinToString(","))
}

private fun resolveMode(pkg: String, excluded: Set<String>, inline: Set<String>): GlassBarMode =
    when {
        pkg in excluded -> GlassBarMode.OFF
        pkg in inline -> GlassBarMode.ABOVE
        else -> GlassBarMode.FLOAT
    }

@Composable
private fun GlassTabBarAppsContent(context: Context) {
    val scope = rememberCoroutineScope()
    val am = remember { context.getSystemService(ActivityManager::class.java) }

    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }
    val allApps = remember { mutableStateListOf<GlassTabBarAppState>() }

    fun persistMode(pkg: String, mode: GlassBarMode) {
        val excluded = readPkgSet(context, LiquidTabBars.SETTING_EXCLUDED, LiquidTabBars.DEFAULT_EXCLUDED)
        val inline = readPkgSet(context, LiquidTabBars.SETTING_INLINE)
        excluded.remove(pkg)
        inline.remove(pkg)
        if (mode == GlassBarMode.OFF) excluded.add(pkg)
        if (mode == GlassBarMode.ABOVE) inline.add(pkg)
        writePkgSet(context, LiquidTabBars.SETTING_EXCLUDED, excluded)
        writePkgSet(context, LiquidTabBars.SETTING_INLINE, inline)
        runCatching { am?.forceStopPackage(pkg) }
    }

    LaunchedEffect(showSystemApps) {
        isLoading = true
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val excluded = readPkgSet(context, LiquidTabBars.SETTING_EXCLUDED, LiquidTabBars.DEFAULT_EXCLUDED)
            val inline = readPkgSet(context, LiquidTabBars.SETTING_INLINE)
            val customized = excluded + inline
            val installed = filterInstalledApps(
                pm = pm,
                showSystem = showSystemApps,
                targeted = customized,
            )
            val mapped = installed
                .sortedWith(targetedFirstComparator(pm, customized))
                .map { app ->
                    GlassTabBarAppState(
                        entry = AppListEntry(
                            packageName = app.packageName,
                            label = pm.getApplicationLabel(app).toString(),
                            icon = runCatching { pm.getApplicationIcon(app) }.getOrNull(),
                            isSystem = app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                            isSelected = app.packageName in customized,
                        ),
                        mode = resolveMode(app.packageName, excluded, inline),
                    )
                }
            withContext(Dispatchers.Main) {
                allApps.clear()
                allApps.addAll(mapped)
                isLoading = false
            }
        }
    }

    val filtered = remember(searchQuery, allApps.toList()) {
        val q = searchQuery.lowercase()
        allApps.filter { s ->
            q.isEmpty() ||
                s.entry.label.lowercase().contains(q) ||
                s.entry.packageName.lowercase().contains(q)
        }
    }

    val customCount = allApps.count { it.mode != GlassBarMode.FLOAT }
    val listState = rememberLazyListState()

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets.navigationBars,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = SettingsSpace.small1),
        ) {
            Spacer(modifier = Modifier.height(SettingsSpace.extraSmall4))

            ExpressiveHeaderCard(
                title = stringResource(R.string.glass_tab_bars_apps_title),
                subtitle = if (customCount == 0)
                    stringResource(R.string.glass_tab_bars_apps_default_count)
                else
                    stringResource(R.string.glass_tab_bars_apps_custom_count, customCount),
            ) {
                Icon(
                    Icons.Rounded.Layers,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(26.dp),
                )
            }

            Spacer(modifier = Modifier.height(SettingsSpace.extraSmall6))

            AppPickerSearchField(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = SettingsSpace.extraSmall3),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = showSystemApps,
                    onClick = { showSystemApps = !showSystemApps },
                    label = { Text(stringResource(R.string.glass_tab_bars_show_system)) },
                )
                TextButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            Settings.Secure.putString(
                                context.contentResolver, LiquidTabBars.SETTING_EXCLUDED, null
                            )
                            Settings.Secure.putString(
                                context.contentResolver, LiquidTabBars.SETTING_INLINE, null
                            )
                            val defaults = readPkgSet(
                                context,
                                LiquidTabBars.SETTING_EXCLUDED,
                                LiquidTabBars.DEFAULT_EXCLUDED,
                            )
                            withContext(Dispatchers.Main) {
                                allApps.indices.forEach { i ->
                                    val pkg = allApps[i].entry.packageName
                                    val m = if (pkg in defaults) GlassBarMode.OFF else GlassBarMode.FLOAT
                                    allApps[i] = allApps[i].copy(
                                        entry = allApps[i].entry.copy(isSelected = m != GlassBarMode.FLOAT),
                                        mode = m,
                                    )
                                }
                            }
                        }
                    },
                ) {
                    Icon(
                        Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.glass_tab_bars_reset_apps))
                }
            }

            AppListAnimatedContent(
                isLoading = isLoading,
                isEmpty = filtered.isEmpty(),
                hasSearchQuery = searchQuery.isNotEmpty(),
                loadingContent = { },
                emptyContent = {
                    Text(
                        text = stringResource(R.string.glass_tab_bars_apps_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                },
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .scrollbar(listState.scrollIndicatorState, Orientation.Vertical),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(filtered, key = { _, item -> item.entry.packageName }) { index, item ->
                        val shapes = expressiveRowShapes(index = index, count = filtered.size)
                        SegmentedListItem(
                            onClick = { },
                            shapes = shapes,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ListItemDefaults.colors(
                                containerColor = MaterialTheme.colorScheme.surfaceBright
                            ),
                            leadingContent = {
                                AppIconOrPlaceholder(
                                    packageName = item.entry.packageName,
                                    icon = item.entry.icon,
                                    sizeDp = APP_ICON_SIZE_CARD,
                                )
                            },
                            supportingContent = {
                                Column {
                                    Text(
                                        text = item.entry.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(
                                            ButtonGroupDefaults.ConnectedSpaceBetween
                                        ),
                                    ) {
                                        GlassBarMode.entries.forEachIndexed { mi, modeOption ->
                                            val labelRes = when (modeOption) {
                                                GlassBarMode.FLOAT -> R.string.glass_tab_bars_mode_float
                                                GlassBarMode.ABOVE -> R.string.glass_tab_bars_mode_above
                                                GlassBarMode.OFF -> R.string.glass_tab_bars_mode_off
                                            }
                                            val selected = item.mode == modeOption
                                            ToggleButton(
                                                checked = selected,
                                                onCheckedChange = {
                                                    if (!selected) {
                                                        val idx = allApps.indexOfFirst {
                                                            it.entry.packageName == item.entry.packageName
                                                        }
                                                        if (idx >= 0) {
                                                            allApps[idx] = allApps[idx].copy(
                                                                entry = allApps[idx].entry.copy(
                                                                    isSelected = modeOption != GlassBarMode.FLOAT
                                                                ),
                                                                mode = modeOption,
                                                            )
                                                        }
                                                        scope.launch(Dispatchers.IO) {
                                                            persistMode(item.entry.packageName, modeOption)
                                                        }
                                                    }
                                                },
                                                shapes = when (mi) {
                                                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                                    GlassBarMode.entries.lastIndex ->
                                                        ButtonGroupDefaults.connectedTrailingButtonShapes()
                                                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                                },
                                                colors = ToggleButtonDefaults.toggleButtonColors(),
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .semantics { role = Role.RadioButton },
                                            ) {
                                                Text(
                                                    text = stringResource(labelRes),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = item.entry.label,
                                    style = MaterialTheme.typography.bodyLargeEmphasized,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (item.entry.isSystem) {
                                    Spacer(modifier = Modifier.width(SettingsSpace.extraSmall3))
                                    SystemAppBadge()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
