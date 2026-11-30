/*
 * Copyright (C) 2025 AxionOS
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

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontFamilyUpdateRequest
import android.graphics.fonts.FontManager
import android.graphics.fonts.FontStyle
import android.graphics.fonts.FontVariationAxis
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ServiceManager
import android.os.UserHandle
import android.provider.Settings
import android.text.FontConfig
import android.util.Log
import android.widget.Toast
import com.android.internal.statusbar.IStatusBarService
import com.android.internal.util.android.FontController
import com.android.internal.util.android.ThemeUtils
import com.android.settings.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class ExternalFontInstaller(private val context: Context) {

    companion object {
        private const val TAG = "ExternalFontInstaller"
        private const val IMPORT_WORK_DIR = "font_import_preview"
        private const val OVERLAY_CATEGORY_FONT = "android.theme.customization.font"
        const val CUSTOM_FONT_MARKER_FAMILY = FontController.CUSTOM_FONT_MARKER_FAMILY
        const val SETTING_CUSTOM_FONT_NAME = "custom_font_name"
        const val SETTING_CUSTOM_FONT_WEIGHTS = "custom_font_weights"

        fun rebootDevice() {
            runCatching {
                val binder = ServiceManager.getService("statusbar")
                val statusBarService = IStatusBarService.Stub.asInterface(binder)
                statusBarService.reboot(false, "system_font_change")
            }.onFailure {
                Log.e(TAG, "Failed to reboot device via statusbar service", it)
            }
        }
    }

    data class InstallOutcome(
        val success: Boolean,
        val displayName: String = "",
        val weightsSummary: String = "",
        val previewTypeface: Typeface? = null
    )

    private val fontManager: FontManager = context.getSystemService(FontManager::class.java)

    private fun importWorkDir(): File = File(context.cacheDir, IMPORT_WORK_DIR)

    suspend fun prepareFontsFromUris(uris: List<Uri>): FontInspector.PreparedFontImport? =
        withContext(Dispatchers.IO) {
            val decoded = FontFormatDecoder.decodeUrisToDirectory(context, uris, importWorkDir())
                ?: return@withContext null
            val inspected = FontInspector.inspectDecodedImport(decoded, buildTypefaces = true)
            if (inspected == null) {
                cleanupPreviewFont()
            }
            inspected
        }

    suspend fun installPreparedFont(
        prepared: FontInspector.PreparedFontImport,
        selectedFaces: List<FontInspector.FontFaceOption>
    ): InstallOutcome = withContext(Dispatchers.IO) {
        if (selectedFaces.isEmpty()) {
            showToastOnMain(R.string.toast_failed_apply_font)
            return@withContext InstallOutcome(false)
        }

        val uniqueFiles = ArrayList<File>()
        val fileToCompactIndex = HashMap<File, Int>()
        val fdIndices = IntArray(selectedFaces.size)
        val requestFonts = ArrayList<FontFamilyUpdateRequest.Font>(selectedFaces.size)

        for ((i, face) in selectedFaces.withIndex()) {
            val compactIdx = fileToCompactIndex.getOrPut(face.sourceFile) {
                uniqueFiles.add(face.sourceFile)
                uniqueFiles.size - 1
            }
            fdIndices[i] = compactIdx

            val slant = if (face.targetItalic) {
                FontStyle.FONT_SLANT_ITALIC
            } else {
                FontStyle.FONT_SLANT_UPRIGHT
            }
            val builder = FontFamilyUpdateRequest.Font.Builder(
                face.postScriptName,
                FontStyle(face.targetWeight.coerceIn(1, 1000), slant)
            ).setIndex(face.ttcIndex)
            if (face.variationSettings.isNotEmpty()) {
                val axes = FontVariationAxis.fromFontVariationSettings(face.variationSettings)
                if (axes != null) {
                    builder.setAxes(axes.toList())
                }
            }
            requestFonts.add(builder.build())
        }

        val fds = ArrayList<ParcelFileDescriptor>(uniqueFiles.size)
        val installResult = try {
            for (file in uniqueFiles) {
                fds.add(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            }
            fontManager.installCustomFontFamily(fds, fdIndices, requestFonts)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install custom font family", e)
            FontManager.RESULT_ERROR_FAILED_TO_WRITE_FONT_FILE
        } finally {
            for (pfd in fds) {
                runCatching { pfd.close() }
            }
        }

        if (installResult != FontManager.RESULT_SUCCESS) {
            Log.e(TAG, "installCustomFontFamily failed with result $installResult")
            val toastRes = if (installResult == FontManager.RESULT_ERROR_INVALID_FONT_FILE ||
                installResult == FontManager.RESULT_ERROR_INVALID_FONT_NAME
            ) {
                R.string.toast_invalid_font_file
            } else {
                R.string.toast_failed_apply_font
            }
            showToastOnMain(toastRes)
            return@withContext InstallOutcome(false)
        }

        resetThemeFontOverlayToDefault()

        val weightsSummary = formatWeightsSummary(selectedFaces)
        val resolver = context.contentResolver
        Settings.Secure.putStringForUser(
            resolver,
            SETTING_CUSTOM_FONT_NAME,
            prepared.displayTitle,
            UserHandle.USER_CURRENT
        )
        Settings.Secure.putStringForUser(
            resolver,
            SETTING_CUSTOM_FONT_WEIGHTS,
            weightsSummary,
            UserHandle.USER_CURRENT
        )

        val previewTypeface = FontInspector.buildCombinedPreviewTypeface(selectedFaces)
            ?: loadInstalledCustomPreviewTypeface()
        cleanupPreviewFont()

        InstallOutcome(
            success = true,
            displayName = prepared.displayTitle,
            weightsSummary = weightsSummary,
            previewTypeface = previewTypeface
        )
    }

    fun loadInstalledCustomPreviewTypeface(): Typeface? {
        val customFonts = getInstalledCustomFontEntries()
        if (!customFonts.isNullOrEmpty()) {
            val built = buildTypefaceFromFontConfigList(customFonts)
            if (built != null) return built
        }
        return runCatching {
            Typeface.create(CUSTOM_FONT_MARKER_FAMILY, Typeface.NORMAL)
        }.getOrNull()
    }

    fun getInstalledWeightsSummary(): String {
        val customFonts = getInstalledCustomFontEntries()
        if (!customFonts.isNullOrEmpty()) {
            return customFonts
                .sortedWith(compareBy<FontConfig.Font> { it.style.slant }.thenBy { it.style.weight })
                .joinToString(" · ") { font ->
                    val w = font.style.weight
                    if (font.style.slant == FontStyle.FONT_SLANT_ITALIC) "${w}i" else w.toString()
                }
        }
        return Settings.Secure.getStringForUser(
            context.contentResolver,
            SETTING_CUSTOM_FONT_WEIGHTS,
            UserHandle.USER_CURRENT
        ).orEmpty()
    }

    private fun getInstalledCustomFontEntries(): List<FontConfig.Font>? = runCatching {
        fontManager.fontConfig.namedFamilyLists
            .lastOrNull { it.name == CUSTOM_FONT_MARKER_FAMILY }
            ?.families
            ?.firstOrNull()
            ?.fontList
    }.onFailure {
        Log.w(TAG, "Unable to read installed custom font config", it)
    }.getOrNull()

    private fun buildTypefaceFromFontConfigList(fonts: List<FontConfig.Font>): Typeface? = runCatching {
        var builder: FontFamily.Builder? = null
        val seen = HashSet<Long>()
        for (cfg in fonts) {
            val file = cfg.file
            if (!file.isFile) continue
            val styleKey = ((cfg.style.slant.toLong()) shl 32) or (cfg.style.weight.toLong() and 0xFFFFFFFFL)
            if (!seen.add(styleKey)) continue
            val fontBuilder = Font.Builder(file)
                .setTtcIndex(cfg.ttcIndex)
                .setWeight(cfg.style.weight.coerceIn(1, 1000))
                .setSlant(cfg.style.slant)
            if (cfg.fontVariationSettings.isNotEmpty()) {
                fontBuilder.setFontVariationSettings(
                    FontVariationAxis.fromFontVariationSettings(cfg.fontVariationSettings)
                )
            }
            val builtFont = fontBuilder.build()
            if (builder == null) {
                builder = FontFamily.Builder(builtFont)
            } else {
                builder.addFont(builtFont)
            }
        }
        val family = builder?.build() ?: return@runCatching null
        Typeface.CustomFallbackBuilder(family).build()
    }.onFailure {
        Log.w(TAG, "Unable to construct live preview typeface from installed files", it)
    }.getOrNull()

    private fun formatWeightsSummary(faces: List<FontInspector.FontFaceOption>): String {
        return faces
            .sortedWith(compareBy<FontInspector.FontFaceOption> { it.targetItalic }.thenBy { it.targetWeight })
            .joinToString(" · ") { face ->
                if (face.targetItalic) "${face.targetWeight}i" else face.targetWeight.toString()
            }
    }

    private fun resetThemeFontOverlayToDefault() {
        runCatching {
            ThemeUtils.getInstance(context).setOverlayEnabled(
                OVERLAY_CATEGORY_FONT,
                "android",
                "android"
            )
        }.onFailure {
            Log.w(TAG, "ThemeUtils reset overlay fallback to direct setting write", it)
            val resolver = context.contentResolver
            val userId = UserHandle.myUserId()
            val json = runCatching {
                val current = Settings.Secure.getStringForUser(
                    resolver,
                    Settings.Secure.THEME_CUSTOMIZATION_OVERLAY_PACKAGES,
                    userId
                )
                if (current.isNullOrEmpty()) JSONObject() else JSONObject(current)
            }.getOrElse { JSONObject() }
            if (json.has(OVERLAY_CATEGORY_FONT)) {
                json.remove(OVERLAY_CATEGORY_FONT)
                Settings.Secure.putStringForUser(
                    resolver,
                    Settings.Secure.THEME_CUSTOMIZATION_OVERLAY_PACKAGES,
                    json.toString(),
                    userId
                )
            }
        }
    }

    private suspend fun showToastOnMain(resId: Int) = withContext(Dispatchers.Main) {
        Toast.makeText(context, resId, Toast.LENGTH_SHORT).show()
    }

    /** Removes the custom text font. The custom emoji font is separate and stays. Blocking. */
    fun resetFontUpdates() {
        Settings.Secure.putStringForUser(
            context.contentResolver,
            SETTING_CUSTOM_FONT_NAME,
            "",
            UserHandle.USER_CURRENT
        )
        Settings.Secure.putStringForUser(
            context.contentResolver,
            SETTING_CUSTOM_FONT_WEIGHTS,
            "",
            UserHandle.USER_CURRENT
        )
        val result = fontManager.clearCustomFont()
        if (result != FontManager.RESULT_SUCCESS) {
            Log.e(TAG, "clearCustomFont failed with result $result")
        }
        cleanupPreviewFont()
    }

    fun cleanupPreviewFont() {
        runCatching {
            val workDir = importWorkDir()
            if (workDir.exists()) workDir.deleteRecursively()
            // Also clean legacy single preview files if leftover
            File(context.cacheDir, "preview_font.ttf").delete()
            File(context.cacheDir, "cust_font.ttf").delete()
        }.onFailure {
            Log.e(TAG, "Failed to cleanup preview font cache", it)
        }
    }
}
