/*
 * Copyright (C) 2023 The risingOS Android Project
 * Copyright (C) 2025-2026 The RisingOS Revived Android Project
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
package com.rising.settings.fragments.ui.fonts

import android.content.Context
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.android.internal.logging.nano.MetricsProto
import com.android.settings.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.rising.settings.fragments.OptimizedSettingsFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FontPickerPreview : OptimizedSettingsFragment() {

    private lateinit var fontSelector: TextView
    private lateinit var importCustomFontButton: MaterialButton
    private lateinit var importProgress: ProgressBar
    private lateinit var previewText: TextView
    private lateinit var previewRegularText: TextView
    private lateinit var previewMediumText: TextView
    private lateinit var previewBoldText: TextView
    private lateinit var fontManager: FontManager
    private lateinit var externalFontInstaller: ExternalFontInstaller
    private lateinit var applyFab: ExtendedFloatingActionButton
    private lateinit var customFontInfoCard: LinearLayout
    private lateinit var customFontDivider: View
    private lateinit var customFontNameText: TextView
    private lateinit var customFontWeightsText: TextView
    private lateinit var resetCustomFontButton: Button
    private lateinit var importViewModel: FontImportViewModel

    private var currentFontPosition = -1
    private var hasCustomFont = false
    private var customFontName = ""
    private var customFontWeightsSummary = ""
    private var customPreviewTypeface: Typeface? = null
    private var needsReboot = false

    private val fontPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            handleSelectedFontUris(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fontManager = FontManager(requireActivity(), false)
        externalFontInstaller = ExternalFontInstaller(requireActivity())
        importViewModel = ViewModelProvider(this)[FontImportViewModel::class.java]
        setupCollectionSheetCallbacks()
        activity?.title = activity?.getString(R.string.font_styles_title)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val rootView = inflater.inflate(R.layout.font_picker_preview, container, false)

        fontSelector = rootView.findViewById(R.id.font_selector)
        importCustomFontButton = rootView.findViewById(R.id.import_custom_font_button)
        importProgress = rootView.findViewById(R.id.font_import_progress)
        previewText = rootView.findViewById(R.id.font_preview_text)
        previewRegularText = rootView.findViewById(R.id.font_weight_preview_regular)
        previewMediumText = rootView.findViewById(R.id.font_weight_preview_medium)
        previewBoldText = rootView.findViewById(R.id.font_weight_preview_bold)
        customFontInfoCard = rootView.findViewById(R.id.custom_font_info_card)
        customFontDivider = rootView.findViewById(R.id.custom_font_divider)
        customFontNameText = rootView.findViewById(R.id.custom_font_name_text)
        customFontWeightsText = rootView.findViewById(R.id.custom_font_weights_text)
        resetCustomFontButton = rootView.findViewById(R.id.reset_custom_font_button)

        setupPreviewText()
        setupFontSelector()
        setupCustomFontCard()

        importCustomFontButton.setOnClickListener {
            launchFontDocumentPicker()
        }

        applyFab = rootView.findViewById(R.id.apply_extended_fab)
        applyFab.setOnClickListener {
            if (needsReboot) {
                ExternalFontInstaller.rebootDevice()
            } else if (currentFontPosition != -1) {
                if (hasCustomFont && currentFontPosition == 0) {
                    needsReboot = true
                    updateApplyButton()
                } else {
                    applySystemFontSelection(currentFontPosition)
                }
            }
        }

        loadCurrentFont()
        return rootView
    }

    private fun setupCollectionSheetCallbacks() {
        importViewModel.onConfirmSelection = { prepared, selected ->
            installPreparedFontFaces(prepared, selected)
        }
        importViewModel.onCancelImport = {
            externalFontInstaller.cleanupPreviewFont()
        }
    }

    private fun launchFontDocumentPicker() {
        // Use wildcard MIME so file managers never hide .ttc, .otc, .woff, .woff2, or .zip files;
        // FontFormatDecoder validates true format using magic bytes.
        fontPickerLauncher.launch(arrayOf("*/*"))
    }

    private fun handleSelectedFontUris(uris: List<Uri>) {
        lifecycleScope.launch {
            setImportingState(true)
            val prepared = externalFontInstaller.prepareFontsFromUris(uris)
            setImportingState(false)

            if (prepared == null) {
                Toast.makeText(
                    requireContext(),
                    R.string.toast_invalid_font_file,
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }

            if (prepared.isMultiChoice) {
                importViewModel.pendingImport = prepared
                if (childFragmentManager.findFragmentByTag(FontCollectionPickerSheet.TAG) == null) {
                    FontCollectionPickerSheet().show(
                        childFragmentManager,
                        FontCollectionPickerSheet.TAG
                    )
                }
            } else {
                showSingleFontPreviewDialog(prepared)
            }
        }
    }

    private fun setImportingState(importing: Boolean) {
        if (!::importProgress.isInitialized) return
        importProgress.visibility = if (importing) View.VISIBLE else View.GONE
        importCustomFontButton.isEnabled = !importing
    }

    private fun applySystemFontSelection(position: Int) {
        if (hasCustomFont) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    externalFontInstaller.resetFontUpdates()
                }
                customFontName = ""
                customFontWeightsSummary = ""
                customPreviewTypeface = null
                hasCustomFont = false
                needsReboot = true
                fontManager.enableFontPackage(position)
                updateCustomFontCardVisibility()
                updateApplyButton()
            }
        } else {
            fontManager.enableFontPackage(position)
        }
    }

    private fun setupPreviewText() {
        val text = previewText.text.toString()
        val spannableString = SpannableString(text)
        val typedValue = TypedValue()
        activity?.theme?.resolveAttribute(android.R.attr.colorAccent, typedValue, true)
        val colorAccent = typedValue.data
        val startIndex = text.indexOf("A").coerceAtLeast(0)
        val endIndex = text.length
        spannableString.setSpan(
            ForegroundColorSpan(colorAccent),
            startIndex,
            endIndex,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        previewText.text = spannableString
    }

    private fun setupFontSelector() {
        val backgroundColor = ContextCompat.getColor(
            requireContext(),
            if (isNightMode()) R.color.font_drop_down_bg_dark else R.color.font_drop_down_bg_light
        )
        fontSelector.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (isNightMode()) R.color.font_drop_down_bg_light else R.color.font_drop_down_bg_dark
            )
        )
        fontSelector.backgroundTintList = ColorStateList.valueOf(backgroundColor)

        fontSelector.setOnClickListener { v ->
            showFontSelectorPopup(v, backgroundColor)
        }
    }

    private fun setupCustomFontCard() {
        resetCustomFontButton.setOnClickListener {
            showResetCustomFontDialog()
        }
    }

    private fun updateApplyButton() {
        if (needsReboot) {
            applyFab.text = getString(R.string.reboot_now)
            applyFab.icon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_restart)
        } else {
            applyFab.text = getString(R.string.apply_button_text)
            applyFab.icon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_check_24dp)
        }
    }

    private fun showResetCustomFontDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.reset_default_title)
            .setMessage(R.string.reset_default_message)
            .setPositiveButton(android.R.string.ok) { dialog: DialogInterface, _: Int ->
                dialog.dismiss()
                resetCustomFont()
            }
            .setNegativeButton(android.R.string.cancel) { dialog: DialogInterface, _: Int ->
                dialog.dismiss()
            }
            .show()
    }

    private fun resetCustomFont() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                externalFontInstaller.resetFontUpdates()
            }

            withContext(Dispatchers.Main) {
                customFontName = ""
                customFontWeightsSummary = ""
                customPreviewTypeface = null
                hasCustomFont = false
                needsReboot = true

                updateCustomFontCardVisibility()
                updateApplyButton()

                val currentFontPackage = fontManager.currentFontPackage
                val fontPackageNames = fontManager.allFontPackages
                currentFontPosition = fontPackageNames.indexOf(currentFontPackage)
                if (currentFontPosition != -1) {
                    fontSelector.text = fontManager.getLabel(
                        requireContext(),
                        fontPackageNames[currentFontPosition]
                    )
                    applyFontToPreview(fontPackageNames[currentFontPosition])
                }

                Toast.makeText(
                    requireContext(),
                    R.string.reset,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun updateCustomFontCardVisibility() {
        if (hasCustomFont) {
            customFontInfoCard.visibility = View.VISIBLE
            customFontDivider.visibility = View.VISIBLE
            customFontNameText.text = customFontName
            if (customFontWeightsSummary.isNotEmpty()) {
                customFontWeightsText.visibility = View.VISIBLE
                customFontWeightsText.text = getString(
                    R.string.font_custom_weights_summary,
                    customFontWeightsSummary
                )
            } else {
                customFontWeightsText.visibility = View.GONE
            }
        } else {
            customFontInfoCard.visibility = View.GONE
            customFontDivider.visibility = View.GONE
        }
    }

    private fun showFontSelectorPopup(anchor: View, backgroundColor: Int) {
        val popupView = LayoutInflater.from(activity).inflate(R.layout.popup_font_selector, null)
        val popupWindow = PopupWindow(
            popupView,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        )

        val fontListView = popupView.findViewById<ListView>(R.id.font_list_view)
        val fontPackageNames = fontManager.allFontPackages.toMutableList()
        val displayItems = mutableListOf<FontDisplayItem>()

        if (hasCustomFont) {
            displayItems.add(FontDisplayItem.CustomFont(customFontName))
        }
        fontPackageNames.forEach { pkg ->
            displayItems.add(FontDisplayItem.SystemFont(pkg))
        }
        displayItems.add(FontDisplayItem.AddCustomFont)

        val fontAdapter = EnhancedFontArrayAdapter(
            requireActivity(),
            displayItems,
            fontManager,
            customPreviewTypeface,
            isNightMode()
        )
        fontListView.adapter = fontAdapter

        fontListView.setOnItemClickListener { _, _, position, _ ->
            when (val selectedItem = displayItems[position]) {
                is FontDisplayItem.AddCustomFont -> {
                    popupWindow.dismiss()
                    launchFontDocumentPicker()
                }
                is FontDisplayItem.CustomFont -> {
                    currentFontPosition = 0
                    applyCustomFontToPreview()
                    fontSelector.text = customFontName
                    popupWindow.dismiss()
                }
                is FontDisplayItem.SystemFont -> {
                    val fontPackages = fontManager.allFontPackages
                    val actualPosition = fontPackages.indexOf(selectedItem.packageName)
                    if (actualPosition >= 0) {
                        currentFontPosition = actualPosition
                        applyFontToPreview(selectedItem.packageName)
                        fontSelector.text = fontManager.getLabel(
                            requireContext(),
                            selectedItem.packageName
                        )
                    }
                    popupWindow.dismiss()
                }
            }
        }

        popupView.setBackgroundResource(R.drawable.custom_background)
        val backgroundDrawable = popupView.background
        backgroundDrawable?.setColorFilter(backgroundColor, PorterDuff.Mode.SRC_ATOP)
        popupWindow.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        popupWindow.isOutsideTouchable = true
        popupWindow.isFocusable = true
        popupWindow.showAsDropDown(anchor, 0, 10)
    }

    private fun showSingleFontPreviewDialog(prepared: FontInspector.PreparedFontImport) {
        val face = prepared.faces.first()
        val dialogView = LayoutInflater.from(requireContext()).inflate(
            R.layout.dialog_font_preview, null
        )
        val previewTextView = dialogView.findViewById<TextView>(R.id.preview_text)
        previewTextView.text = "${getString(R.string.font_preview_sample_bilingual)}\n\n${getString(R.string.font_preview_quote)}"
        previewTextView.typeface = face.previewTypeface ?: Typeface.DEFAULT

        AlertDialog.Builder(requireContext())
            .setTitle("${prepared.displayTitle} (${face.targetWeight})")
            .setView(dialogView)
            .setPositiveButton(R.string.add_font) { dialog: DialogInterface, _: Int ->
                dialog.dismiss()
                installPreparedFontFaces(prepared, listOf(face))
            }
            .setNegativeButton(R.string.cancel) { dialog: DialogInterface, _: Int ->
                dialog.dismiss()
                externalFontInstaller.cleanupPreviewFont()
            }
            .setOnCancelListener {
                externalFontInstaller.cleanupPreviewFont()
            }
            .show()
    }

    private fun installPreparedFontFaces(
        prepared: FontInspector.PreparedFontImport,
        selectedFaces: List<FontInspector.FontFaceOption>
    ) {
        lifecycleScope.launch {
            setImportingState(true)
            val outcome = externalFontInstaller.installPreparedFont(prepared, selectedFaces)
            setImportingState(false)
            if (outcome.success) {
                customFontName = outcome.displayName
                customFontWeightsSummary = outcome.weightsSummary
                customPreviewTypeface = outcome.previewTypeface
                hasCustomFont = true
                needsReboot = true

                applyCustomFontToPreview()
                fontSelector.text = customFontName
                currentFontPosition = 0

                updateCustomFontCardVisibility()
                updateApplyButton()

                Toast.makeText(
                    requireContext(),
                    R.string.font_custom_applied_success,
                    Toast.LENGTH_LONG
                ).show()
            }
            importViewModel.pendingImport = null
        }
    }

    private fun loadCurrentFont() {
        val resolver = requireContext().contentResolver
        customFontName = Settings.Secure.getStringForUser(
            resolver,
            ExternalFontInstaller.SETTING_CUSTOM_FONT_NAME,
            UserHandle.USER_CURRENT
        ).orEmpty()
        hasCustomFont = customFontName.isNotEmpty()

        if (hasCustomFont) {
            customFontWeightsSummary = externalFontInstaller.getInstalledWeightsSummary()
            customPreviewTypeface = externalFontInstaller.loadInstalledCustomPreviewTypeface()
        } else {
            customFontWeightsSummary = ""
            customPreviewTypeface = null
        }

        updateCustomFontCardVisibility()

        if (hasCustomFont) {
            applyCustomFontToPreview()
            fontSelector.text = customFontName
            currentFontPosition = 0
        } else {
            val currentFontPackage = fontManager.currentFontPackage
            val fontPackageNames = fontManager.allFontPackages
            currentFontPosition = fontPackageNames.indexOf(currentFontPackage)
            if (currentFontPosition != -1) {
                fontSelector.text = fontManager.getLabel(
                    requireContext(),
                    fontPackageNames[currentFontPosition]
                )
                applyFontToPreview(fontPackageNames[currentFontPosition])
            }
        }
    }

    private fun isNightMode(): Boolean {
        val nightModeFlags =
            requireContext().resources?.configuration?.uiMode?.and(Configuration.UI_MODE_NIGHT_MASK)
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    private fun applyFontToPreview(fontPackage: String) {
        val typeface = fontManager.getTypeface(requireContext(), fontPackage)
            ?: Typeface.create("googlesans", Typeface.NORMAL)
        applyTypefaceWithWeights(typeface)
    }

    private fun applyCustomFontToPreview() {
        val base = customPreviewTypeface
            ?: externalFontInstaller.loadInstalledCustomPreviewTypeface()
            ?: Typeface.DEFAULT
        applyTypefaceWithWeights(base)
    }

    private fun applyTypefaceWithWeights(base: Typeface) {
        previewText.typeface = Typeface.create(base, 400, false)
        previewRegularText.typeface = Typeface.create(base, 400, false)
        previewMediumText.typeface = Typeface.create(base, 500, false)
        previewBoldText.typeface = Typeface.create(base, 700, false)
    }

    override fun getMetricsCategory(): Int = MetricsProto.MetricsEvent.VIEW_UNKNOWN
}

sealed class FontDisplayItem {
    data class SystemFont(val packageName: String) : FontDisplayItem()
    data class CustomFont(val name: String) : FontDisplayItem()
    object AddCustomFont : FontDisplayItem()
}

class EnhancedFontArrayAdapter(
    context: Context,
    private val items: List<FontDisplayItem>,
    private val fontManager: FontManager,
    private val customPreviewTypeface: Typeface?,
    private val isNightMode: Boolean
) : android.widget.BaseAdapter() {

    private val mContext = context
    private val inflater = LayoutInflater.from(context)

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): Any = items[position]

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: inflater.inflate(android.R.layout.simple_list_item_1, parent, false)
        val textView = view.findViewById<TextView>(android.R.id.text1)

        when (val item = items[position]) {
            is FontDisplayItem.AddCustomFont -> {
                textView.text = mContext.getString(R.string.add_custom_font)
                textView.typeface = Typeface.DEFAULT_BOLD
            }
            is FontDisplayItem.CustomFont -> {
                textView.text = item.name.ifEmpty { mContext.getString(R.string.custom_font) }
                textView.typeface = customPreviewTypeface ?: runCatching {
                    Typeface.create(ExternalFontInstaller.CUSTOM_FONT_MARKER_FAMILY, Typeface.NORMAL)
                }.getOrDefault(Typeface.DEFAULT)
            }
            is FontDisplayItem.SystemFont -> {
                val typeface = fontManager.getTypeface(mContext, item.packageName)
                if (typeface != null) {
                    textView.typeface = typeface
                }
                textView.text = fontManager.getLabel(mContext, item.packageName)
            }
        }

        textView.setTextColor(
            ContextCompat.getColor(
                mContext,
                if (isNightMode) R.color.font_drop_down_bg_light else R.color.font_drop_down_bg_dark
            )
        )
        return view
    }
}
