/*
 * Copyright (C) 2022 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.rising.settings.fragments.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.NonNull
import androidx.annotation.Nullable
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

import com.android.internal.logging.nano.MetricsProto.MetricsEvent
import com.android.settings.R
import com.rising.settings.fragments.OptimizedSettingsFragment

import com.android.internal.util.android.ThemeUtils

class StatusbarIcons : OptimizedSettingsFragment() {

    private var mRecyclerView: RecyclerView? = null
    override var mThemeUtils: ThemeUtils? = null
    private val mCategory = "android.theme.customization.icon_pack.android"

    private var mPkgs: List<String>? = null

    private val overlayMap = mapOf(
        "com.android.settings" to "android.theme.customization.icon_pack.settings",
        "com.android.systemui" to "android.theme.customization.icon_pack.systemui",
        "com.android.launcher3" to "android.theme.customization.icon_pack.launcher",
        "com.android.wallpaper" to "android.theme.customization.icon_pack.themepicker"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activity?.setTitle(R.string.theme_customization_icon_pack_title)

        mThemeUtils = ThemeUtils.getInstance(activity)
        mPkgs = mThemeUtils?.getOverlayPackagesForCategory(mCategory, "android")
    }

    override fun onCreateView(
        @NonNull inflater: LayoutInflater, 
        @Nullable container: ViewGroup?,
        @Nullable savedInstanceState: Bundle?
    ): View {
        val view = inflater.inflate(R.layout.item_view, container, false)

        mRecyclerView = view.findViewById(R.id.recycler_view)
        val gridLayoutManager = GridLayoutManager(activity, 3)
        mRecyclerView?.layoutManager = gridLayoutManager
        val mAdapter = Adapter(activity)
        mRecyclerView?.adapter = mAdapter

        return view
    }

    override fun getMetricsCategory(): Int {
        return MetricsEvent.VIEW_UNKNOWN
    }

    override fun onResume() {
        super.onResume()
    }

    inner class Adapter(private val context: Context?) : RecyclerView.Adapter<Adapter.CustomViewHolder>() {
        private var mSelectedPkg: String? = null
        private var mAppliedPkg: String? = null

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CustomViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.icon_option, parent, false)
            return CustomViewHolder(v)
        }

        override fun onBindViewHolder(holder: CustomViewHolder, position: Int) {
            val iconPkg = mPkgs?.get(position) ?: return

            holder.image1?.background = getDrawable(holder.image1?.context, iconPkg, "ic_wifi_signal_4")
            holder.image2?.background = getDrawable(holder.image2?.context, iconPkg, "ic_signal_cellular_4_4_bar")
            holder.image3?.background = getDrawable(holder.image3?.context, iconPkg, "ic_qs_airplane")
            holder.image4?.background = getDrawable(holder.image4?.context, iconPkg, "ic_qs_flashlight")

            val currentPackageName = mThemeUtils?.getOverlayInfos(mCategory, "android")
                ?.filter { it.isEnabled }
                ?.map { it.packageName }
                ?.firstOrNull() ?: "android"

            holder.name?.text = if ("android" == iconPkg) "Default" else getLabel(holder.name?.context, iconPkg)

            if (currentPackageName == iconPkg) {
                mAppliedPkg = iconPkg
                if (mSelectedPkg == null) {
                    mSelectedPkg = iconPkg
                }
            }

            holder.itemView.isActivated = iconPkg == mSelectedPkg
            holder.itemView.setOnClickListener {
                updateActivatedStatus(mSelectedPkg, false)
                updateActivatedStatus(iconPkg, true)
                mSelectedPkg = iconPkg
                enableOverlays(position)
            }
        }

        override fun getItemCount(): Int {
            return mPkgs?.size ?: 0
        }

        inner class CustomViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val name: TextView? = itemView.findViewById(R.id.option_label)
            val image1: ImageView? = itemView.findViewById(R.id.image1)
            val image2: ImageView? = itemView.findViewById(R.id.image2)
            val image3: ImageView? = itemView.findViewById(R.id.image3)
            val image4: ImageView? = itemView.findViewById(R.id.image4)
        }

        private fun updateActivatedStatus(pkg: String?, isActivated: Boolean) {
            val index = mPkgs?.indexOf(pkg) ?: -1
            if (index < 0) {
                return
            }
            val holder = mRecyclerView?.findViewHolderForAdapterPosition(index)
            holder?.itemView?.isActivated = isActivated
        }
    }

    private fun getDrawable(context: Context?, pkg: String, drawableName: String): Drawable? {
        return try {
            val pm = context?.packageManager
            val res = if (pkg == "android") {
                Resources.getSystem()
            } else {
                pm?.getResourcesForApplication(pkg)
            }
            val resId = res?.getIdentifier(drawableName, "drawable", pkg) ?: 0
            res?.getDrawable(resId)
        } catch (e: PackageManager.NameNotFoundException) {
            e.printStackTrace()
            null
        }
    }

    private fun getLabel(context: Context?, pkg: String): String {
        val pm = context?.packageManager
        return try {
            pm?.getApplicationInfo(pkg, 0)?.loadLabel(pm)?.toString() ?: pkg
        } catch (e: PackageManager.NameNotFoundException) {
            e.printStackTrace()
            pkg
        }
    }

    private fun enableOverlays(position: Int) {
        val selectedPkg = mPkgs?.get(position) ?: return
        mThemeUtils?.setOverlayEnabled(mCategory, selectedPkg, "android")
        
        val pattern = if ("android" == selectedPkg) {
            ""
        } else {
            selectedPkg.split(".").getOrNull(4) ?: ""
        }
        
        overlayMap.forEach { (target, category) ->
            enableOverlay(category, target, pattern)
        }

        context?.let { ctx ->
            val hasCustomSignalOverlay = mThemeUtils?.getOverlayInfos(
                "android.theme.customization.signal_icon",
                "android"
            )?.any { it.isEnabled } == true
            if (!hasCustomSignalOverlay) {
                Settings.System.putInt(
                    ctx.contentResolver,
                    "signal_icon_use_overlays",
                    if (pattern.isEmpty()) 0 else 1
                )
            }
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val intent = Intent("com.android.systemui.RELOAD_MOBILE_ICONS").apply {
                        setPackage("com.android.systemui")
                    }
                    ctx.sendBroadcast(intent)
                } catch (_: Exception) {
                }
            }, 300)
        }
    }

    private fun enableOverlay(category: String, target: String, pattern: String) {
        if (pattern.isEmpty()) {
            mThemeUtils?.setOverlayEnabled(category, "android", "android")
            return
        }
        
        mThemeUtils?.getOverlayPackagesForCategory(category, target)?.forEach { pkg ->
            if (pkg.contains(pattern)) {
                mThemeUtils?.setOverlayEnabled(category, pkg, target)
            }
        }
    }
}
