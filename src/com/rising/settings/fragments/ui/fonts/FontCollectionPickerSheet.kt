/*
 * Copyright (C) 2026 The RisingOS Revived Android Project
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

import android.content.DialogInterface
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.android.settings.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.ChipGroup

/**
 * Shared ViewModel scoped to [FontPickerPreview] holding the current pending decoded font import
 * across configuration changes while [FontCollectionPickerSheet] is displayed.
 */
class FontImportViewModel : ViewModel() {
    var pendingImport: FontInspector.PreparedFontImport? = null
    var onConfirmSelection: ((FontInspector.PreparedFontImport, List<FontInspector.FontFaceOption>) -> Unit)? = null
    var onCancelImport: (() -> Unit)? = null
}

/**
 * Interactive Material 3 bottom sheet displaying all detected font weights/variants inside a TTC,
 * OTC, Variable Font, or multi-file font bundle with live per-weight previews and selection.
 */
class FontCollectionPickerSheet : BottomSheetDialogFragment() {

    companion object {
        const val TAG = "FontCollectionPickerSheet"
        private val WEIGHT_SLOTS = intArrayOf(100, 200, 300, 400, 500, 600, 700, 800, 900)
    }

    private enum class SampleMode { BILINGUAL, ARABIC, LATIN }

    private lateinit var viewModel: FontImportViewModel
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var selectAllButton: MaterialButton
    private lateinit var selectedCountText: TextView
    private lateinit var modeChips: ChipGroup
    private lateinit var livePreviewRegular: TextView
    private lateinit var livePreviewMedium: TextView
    private lateinit var livePreviewBold: TextView
    private lateinit var conflictBanner: View
    private lateinit var facesRecycler: RecyclerView
    private lateinit var cancelButton: MaterialButton
    private lateinit var applyButton: MaterialButton
    private lateinit var adapter: FaceAdapter

    private var sampleMode: SampleMode = SampleMode.BILINGUAL
    private var confirmed = false

    override fun getTheme(): Int = R.style.FontCollectionPickerSheetTheme

    override fun onCreateDialog(savedInstanceState: Bundle?): BottomSheetDialog {
        val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
        dialog.context.theme.applyStyle(
            com.google.android.material.R.style.ThemeOverlay_Material3_DynamicColors_DayNight,
            true
        )
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        dialog.setOnShowListener {
            val bottomSheet =
                dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            if (bottomSheet != null) {
                val behavior = BottomSheetBehavior.from(bottomSheet)
                val bounds = requireContext().getSystemService(WindowManager::class.java)
                    .currentWindowMetrics.bounds
                val targetHeight = (bounds.height() * 0.90).toInt()
                bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
                    height = targetHeight
                }
                behavior.peekHeight = targetHeight
                behavior.maxHeight = targetHeight
                behavior.skipCollapsed = true
                behavior.isFitToContents = true
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        return dialog
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.sheet_font_collection_picker, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewModel = ViewModelProvider(requireParentFragment())[FontImportViewModel::class.java]
        val prepared = viewModel.pendingImport
        if (prepared == null) {
            dismissAllowingStateLoss()
            return
        }

        titleView = view.findViewById(R.id.sheet_font_family_title)
        subtitleView = view.findViewById(R.id.sheet_format_subtitle)
        selectAllButton = view.findViewById(R.id.sheet_select_all_button)
        selectedCountText = view.findViewById(R.id.sheet_selected_count_text)
        modeChips = view.findViewById(R.id.sheet_preview_mode_chips)
        livePreviewRegular = view.findViewById(R.id.sheet_live_preview_regular)
        livePreviewMedium = view.findViewById(R.id.sheet_live_preview_medium)
        livePreviewBold = view.findViewById(R.id.sheet_live_preview_bold)
        conflictBanner = view.findViewById(R.id.sheet_conflict_banner)
        facesRecycler = view.findViewById(R.id.sheet_faces_recycler)
        cancelButton = view.findViewById(R.id.sheet_cancel_button)
        applyButton = view.findViewById(R.id.sheet_apply_button)

        titleView.text = prepared.displayTitle
        subtitleView.text = getString(
            R.string.font_collection_subtitle,
            formatKindLabel(prepared),
            prepared.faces.size
        )

        adapter = FaceAdapter(prepared.faces)
        facesRecycler.layoutManager = LinearLayoutManager(requireContext())
        facesRecycler.adapter = adapter

        selectAllButton.setOnClickListener {
            toggleSelectAll(prepared.faces)
        }

        modeChips.setOnCheckedStateChangeListener { _, checkedIds ->
            sampleMode = when (checkedIds.firstOrNull()) {
                R.id.chip_mode_arabic -> SampleMode.ARABIC
                R.id.chip_mode_latin -> SampleMode.LATIN
                else -> SampleMode.BILINGUAL
            }
            adapter.notifyDataSetChanged()
        }

        cancelButton.setOnClickListener {
            dismiss()
        }

        applyButton.setOnClickListener {
            val selected = prepared.faces.filter { it.isSelected }
            if (selected.isNotEmpty() && !hasConflicts(selected)) {
                confirmed = true
                viewModel.onConfirmSelection?.invoke(prepared, selected)
                dismiss()
            }
        }

        refreshSelectionUi(prepared.faces)
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!confirmed && ::viewModel.isInitialized) {
            viewModel.onCancelImport?.invoke()
            viewModel.pendingImport = null
        }
    }

    private fun toggleSelectAll(faces: List<FontInspector.FontFaceOption>) {
        val allNonConflictingSelected = allSelectableChecked(faces)
        if (allNonConflictingSelected) {
            faces.forEach { it.isSelected = false }
        } else {
            val seen = HashSet<Long>()
            faces.forEach { face ->
                face.isSelected = seen.add(face.styleKey())
            }
        }
        adapter.notifyDataSetChanged()
        refreshSelectionUi(faces)
    }

    private fun allSelectableChecked(faces: List<FontInspector.FontFaceOption>): Boolean {
        val uniqueSlots = faces.map { it.styleKey() }.toSet().size
        val selected = faces.count { it.isSelected }
        return selected >= uniqueSlots && selected > 0
    }

    private fun hasConflicts(selectedFaces: List<FontInspector.FontFaceOption>): Boolean {
        val seen = HashSet<Long>()
        return selectedFaces.any { !seen.add(it.styleKey()) }
    }

    private fun conflictingStyleKeys(faces: List<FontInspector.FontFaceOption>): Set<Long> {
        val counts = HashMap<Long, Int>()
        faces.filter { it.isSelected }.forEach { face ->
            val key = face.styleKey()
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.filterValues { it > 1 }.keys
    }

    private fun refreshSelectionUi(faces: List<FontInspector.FontFaceOption>) {
        val selected = faces.filter { it.isSelected }
        val conflicts = conflictingStyleKeys(faces)
        val hasConflict = conflicts.isNotEmpty()

        selectedCountText.text = getString(R.string.font_selected_count, selected.size, faces.size)
        selectAllButton.text = getString(
            if (allSelectableChecked(faces)) R.string.font_deselect_all else R.string.font_select_all
        )
        conflictBanner.visibility = if (hasConflict) View.VISIBLE else View.GONE
        applyButton.isEnabled = selected.isNotEmpty() && !hasConflict
        applyButton.text = getString(R.string.font_apply_selected_weights, selected.size)

        val combined = FontInspector.buildCombinedPreviewTypeface(selected)
        if (combined != null) {
            livePreviewRegular.typeface = Typeface.create(combined, 400, false)
            livePreviewMedium.typeface = Typeface.create(combined, 500, false)
            livePreviewBold.typeface = Typeface.create(combined, 700, false)
        } else {
            livePreviewRegular.typeface = Typeface.DEFAULT
            livePreviewMedium.typeface = Typeface.DEFAULT
            livePreviewBold.typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun formatKindLabel(prepared: FontInspector.PreparedFontImport): String {
        val container = when (prepared.containerKind) {
            FontInspector.FontContainerKind.TTC_COLLECTION -> getString(R.string.font_format_ttc)
            FontInspector.FontContainerKind.OTC_COLLECTION -> getString(R.string.font_format_otc)
            FontInspector.FontContainerKind.VARIABLE -> getString(R.string.font_format_variable)
            FontInspector.FontContainerKind.MULTI_BUNDLE -> getString(R.string.font_format_bundle)
            FontInspector.FontContainerKind.SINGLE -> getString(R.string.font_format_single)
        }
        return when (prepared.sourceFormat) {
            FontFormatDecoder.SourceFormat.WOFF -> "$container (${getString(R.string.font_format_woff)})"
            FontFormatDecoder.SourceFormat.WOFF2 -> "$container (${getString(R.string.font_format_woff2)})"
            FontFormatDecoder.SourceFormat.ZIP -> "$container (${getString(R.string.font_format_zip)})"
            else -> container
        }
    }

    private inner class FaceAdapter(
        private val faces: List<FontInspector.FontFaceOption>
    ) : RecyclerView.Adapter<FaceAdapter.FaceViewHolder>() {

        inner class FaceViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val card: MaterialCardView = itemView.findViewById(R.id.face_item_card)
            val checkBox: MaterialCheckBox = itemView.findViewById(R.id.face_checkbox)
            val title: TextView = itemView.findViewById(R.id.face_title)
            val psName: TextView = itemView.findViewById(R.id.face_ps_name)
            val weightPill: MaterialButton = itemView.findViewById(R.id.face_weight_pill)
            val conflictLabel: TextView = itemView.findViewById(R.id.face_conflict_label)
            val previewSample: TextView = itemView.findViewById(R.id.face_preview_sample)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FaceViewHolder {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_font_face_weight, parent, false)
            return FaceViewHolder(v)
        }

        override fun getItemCount(): Int = faces.size

        override fun onBindViewHolder(holder: FaceViewHolder, position: Int) {
            val face = faces[position]
            val conflicts = conflictingStyleKeys(faces)
            val inConflict = face.isSelected && conflicts.contains(face.styleKey())

            holder.title.text = face.fullName
            holder.psName.text = "${face.postScriptName} • ${getString(R.string.font_face_index_label, face.ttcIndex + 1)}"

            val weightText = buildString {
                append("${face.targetWeight} • ${FontInspector.weightLabel(face.targetWeight)}")
                if (face.targetItalic) {
                    append(" • ")
                    append(getString(R.string.font_weight_italic_tag))
                }
            }
            holder.weightPill.text = "$weightText ▾"

            holder.previewSample.text = when (sampleMode) {
                SampleMode.BILINGUAL -> getString(R.string.font_preview_sample_bilingual)
                SampleMode.ARABIC -> getString(R.string.font_preview_sample_arabic)
                SampleMode.LATIN -> getString(R.string.font_preview_sample_latin)
            }
            holder.previewSample.typeface = face.previewTypeface ?: Typeface.DEFAULT

            holder.checkBox.setOnCheckedChangeListener(null)
            holder.checkBox.isChecked = face.isSelected

            val strokeColor = ContextCompat.getColor(
                requireContext(),
                when {
                    inConflict -> com.android.settingslib.widget.theme.R.color.settingslib_materialColorError
                    face.isSelected -> com.android.settingslib.widget.theme.R.color.settingslib_materialColorPrimary
                    else -> com.android.settingslib.widget.theme.R.color.settingslib_materialColorOutlineVariant
                }
            )
            holder.card.strokeColor = strokeColor
            holder.card.strokeWidth = if (face.isSelected || inConflict) 3 else 1
            holder.conflictLabel.visibility = if (inConflict) View.VISIBLE else View.GONE

            val toggleAction = {
                face.isSelected = !face.isSelected
                notifyDataSetChanged()
                refreshSelectionUi(faces)
            }
            holder.card.setOnClickListener { toggleAction() }
            holder.checkBox.setOnClickListener { toggleAction() }

            holder.weightPill.setOnClickListener { anchor ->
                showWeightSlotMenu(anchor, face)
            }
        }

        private fun showWeightSlotMenu(anchor: View, face: FontInspector.FontFaceOption) {
            val menu = PopupMenu(requireContext(), anchor)
            val italicLabel = getString(R.string.font_weight_italic_tag)
            var itemId = 0
            for (italic in listOf(false, true)) {
                for (w in WEIGHT_SLOTS) {
                    val label = if (italic) {
                        "$w • ${FontInspector.weightLabel(w)} ($italicLabel)"
                    } else {
                        "$w • ${FontInspector.weightLabel(w)}"
                    }
                    menu.menu.add(Menu.NONE, itemId, itemId, label)
                    itemId++
                }
            }
            menu.setOnMenuItemClickListener { item ->
                val idx = item.itemId
                val italic = idx >= WEIGHT_SLOTS.size
                val w = WEIGHT_SLOTS[idx % WEIGHT_SLOTS.size]
                face.targetWeight = w
                face.targetItalic = italic
                face.isSelected = true
                notifyDataSetChanged()
                refreshSelectionUi(faces)
                true
            }
            menu.show()
        }
    }
}
