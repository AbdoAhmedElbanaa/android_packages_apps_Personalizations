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

import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.graphics.fonts.FontVariationAxis
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Inspects decoded SFNT/TTC/OTC font files to enumerate every embedded face, variable-font
 * weight/style instance, OpenType metadata (family, subfamily, PostScript name, weight, slant),
 * and live per-face preview Typefaces.
 */
object FontInspector {

    private const val TAG = "FontInspector"

    private const val MAGIC_SFNT_1 = 0x00010000
    private const val MAGIC_SFNT_TRUE = 0x74727565
    private const val MAGIC_SFNT_OTTO = 0x4F54544F
    private const val MAGIC_TTC = 0x74746366

    private const val TAG_NAME = 0x6E616D65 // 'name'
    private const val TAG_OS2 = 0x4F532F32  // 'OS/2'
    private const val TAG_FVAR = 0x66766172 // 'fvar'

    private const val AXIS_WGHT = 0x77676874 // 'wght'
    private const val AXIS_ITAL = 0x6974616C // 'ital'
    private const val AXIS_SLNT = 0x736C6E74 // 'slnt'

    enum class FontContainerKind {
        SINGLE,
        TTC_COLLECTION,
        OTC_COLLECTION,
        VARIABLE,
        MULTI_BUNDLE
    }

    data class FontFaceOption(
        val id: String,
        val sourceFile: File,
        val fdIndex: Int,
        val ttcIndex: Int,
        val variationSettings: String,
        val familyName: String,
        val subfamilyName: String,
        val fullName: String,
        val postScriptName: String,
        val detectedWeight: Int,
        val detectedItalic: Boolean,
        var targetWeight: Int = detectedWeight,
        var targetItalic: Boolean = detectedItalic,
        var isSelected: Boolean = true,
        val previewTypeface: Typeface? = null,
        val isVariableInstance: Boolean = false
    ) {
        fun styleKey(): Long = ((if (targetItalic) 1L else 0L) shl 32) or (targetWeight.toLong() and 0xFFFFFFFFL)
    }

    data class PreparedFontImport(
        val displayTitle: String,
        val containerKind: FontContainerKind,
        val sourceFormat: FontFormatDecoder.SourceFormat,
        val sourceFiles: List<File>,
        val faces: List<FontFaceOption>
    ) {
        val isMultiChoice: Boolean
            get() = faces.size > 1 || containerKind != FontContainerKind.SINGLE
    }

    fun inspectDecodedImport(
        decoded: FontFormatDecoder.DecodedImport,
        buildTypefaces: Boolean = true
    ): PreparedFontImport? {
        val sourceFiles = decoded.files.map { it.file }
        val allFaces = mutableListOf<FontFaceOption>()
        var sawVariable = false
        var sawTtc = false
        var sawOtc = false

        for ((fdIndex, decodedFile) in decoded.files.withIndex()) {
            val file = decodedFile.file
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            if (buf.capacity() < 12) continue

            val magic = buf.getInt(0)
            val faceOffsets: IntArray = when (magic) {
                MAGIC_TTC -> {
                    val count = buf.getInt(8)
                    if (count <= 0 || 12 + count * 4 > buf.capacity()) continue
                    if (decodedFile.sourceFormat == FontFormatDecoder.SourceFormat.OTC) {
                        sawOtc = true
                    } else {
                        sawTtc = true
                    }
                    IntArray(count) { i -> buf.getInt(12 + i * 4) }
                }
                MAGIC_SFNT_1, MAGIC_SFNT_TRUE, MAGIC_SFNT_OTTO -> intArrayOf(0)
                else -> continue
            }

            for ((ttcIndex, faceOffset) in faceOffsets.withIndex()) {
                val parsed = parseFace(
                    buf = buf,
                    faceOffset = faceOffset,
                    sourceFile = file,
                    fdIndex = fdIndex,
                    ttcIndex = ttcIndex,
                    fallbackTitle = decoded.displayTitle,
                    buildTypefaces = buildTypefaces
                )
                if (parsed.any { it.isVariableInstance }) {
                    sawVariable = true
                }
                allFaces.addAll(parsed)
            }
        }

        if (allFaces.isEmpty()) return null

        disambiguateSuggestedWeights(allFaces)
        markInitialSelectionConflicts(allFaces)

        val kind = when {
            sourceFiles.size > 1 -> FontContainerKind.MULTI_BUNDLE
            sawOtc -> FontContainerKind.OTC_COLLECTION
            sawTtc -> FontContainerKind.TTC_COLLECTION
            sawVariable -> FontContainerKind.VARIABLE
            else -> FontContainerKind.SINGLE
        }

        val familyTitle = allFaces.firstOrNull()?.familyName?.takeIf { it.isNotBlank() }
            ?: decoded.displayTitle
        return PreparedFontImport(
            displayTitle = familyTitle,
            containerKind = kind,
            sourceFormat = decoded.primaryFormat,
            sourceFiles = sourceFiles,
            faces = allFaces
        )
    }

    private fun parseFace(
        buf: ByteBuffer,
        faceOffset: Int,
        sourceFile: File,
        fdIndex: Int,
        ttcIndex: Int,
        fallbackTitle: String,
        buildTypefaces: Boolean
    ): List<FontFaceOption> {
        if (faceOffset < 0 || faceOffset + 12 > buf.capacity()) return emptyList()
        val sfnt = buf.getInt(faceOffset)
        if (sfnt != MAGIC_SFNT_1 && sfnt != MAGIC_SFNT_TRUE && sfnt != MAGIC_SFNT_OTTO) {
            return emptyList()
        }
        val numTables = buf.getShort(faceOffset + 4).toInt() and 0xFFFF
        if (faceOffset + 12 + numTables * 16 > buf.capacity()) return emptyList()

        val tables = HashMap<Int, Pair<Int, Int>>(numTables)
        for (i in 0 until numTables) {
            val rec = faceOffset + 12 + i * 16
            val tag = buf.getInt(rec)
            val tOff = buf.getInt(rec + 8)
            val tLen = buf.getInt(rec + 12)
            if (tOff >= 0 && tLen >= 0 && tOff.toLong() + tLen.toLong() <= buf.capacity()) {
                tables[tag] = tOff to tLen
            }
        }

        val nameMap = tables[TAG_NAME]?.let { (off, len) -> parseNameTable(buf, off, len) }
            ?: emptyMap()
        val psName = sanitizePsName(nameMap[6]) ?: return emptyList()

        val familyName = nameMap[16]?.takeIf { it.isNotBlank() }
            ?: nameMap[1]?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
        val subfamilyName = nameMap[17]?.takeIf { it.isNotBlank() }
            ?: nameMap[2]?.takeIf { it.isNotBlank() }
            ?: "Regular"
        val fullName = nameMap[4]?.takeIf { it.isNotBlank() }
            ?: "$familyName $subfamilyName"

        val (os2Weight, os2Italic) = tables[TAG_OS2]?.let { (off, len) ->
            parseOs2Style(buf, off, len)
        } ?: (400 to false)

        val fvarEntry = tables[TAG_FVAR]
        if (fvarEntry != null) {
            val varOptions = parseFvarOptions(
                buf = buf,
                fvarOff = fvarEntry.first,
                fvarLen = fvarEntry.second,
                nameMap = nameMap,
                sourceFile = sourceFile,
                fdIndex = fdIndex,
                ttcIndex = ttcIndex,
                familyName = familyName,
                baseSubfamily = subfamilyName,
                psName = psName,
                baseWeight = os2Weight,
                baseItalic = os2Italic,
                buildTypefaces = buildTypefaces
            )
            if (varOptions.isNotEmpty()) {
                return varOptions
            }
        }

        val clampedWeight = os2Weight.coerceIn(100, 900)
        val preview = if (buildTypefaces) {
            buildPreviewTypeface(sourceFile, ttcIndex, clampedWeight, os2Italic, "")
        } else null

        return listOf(
            FontFaceOption(
                id = "${fdIndex}_${ttcIndex}_static",
                sourceFile = sourceFile,
                fdIndex = fdIndex,
                ttcIndex = ttcIndex,
                variationSettings = "",
                familyName = familyName,
                subfamilyName = subfamilyName,
                fullName = fullName,
                postScriptName = psName,
                detectedWeight = clampedWeight,
                detectedItalic = os2Italic,
                previewTypeface = preview,
                isVariableInstance = false
            )
        )
    }

    private data class FvarAxis(
        val tag: Int,
        val tagStr: String,
        val min: Float,
        val defaultVal: Float,
        val max: Float
    )

    private fun parseFvarOptions(
        buf: ByteBuffer,
        fvarOff: Int,
        fvarLen: Int,
        nameMap: Map<Int, String>,
        sourceFile: File,
        fdIndex: Int,
        ttcIndex: Int,
        familyName: String,
        baseSubfamily: String,
        psName: String,
        baseWeight: Int,
        baseItalic: Boolean,
        buildTypefaces: Boolean
    ): List<FontFaceOption> {
        if (fvarLen < 16) return emptyList()
        val major = buf.getShort(fvarOff).toInt() and 0xFFFF
        val minor = buf.getShort(fvarOff + 2).toInt() and 0xFFFF
        if (major != 1 || minor != 0) return emptyList()

        val axesArrayOffset = buf.getShort(fvarOff + 4).toInt() and 0xFFFF
        val axisCount = buf.getShort(fvarOff + 8).toInt() and 0xFFFF
        val axisSize = buf.getShort(fvarOff + 10).toInt() and 0xFFFF
        val instanceCount = buf.getShort(fvarOff + 12).toInt() and 0xFFFF
        val instanceSize = buf.getShort(fvarOff + 14).toInt() and 0xFFFF
        if (axisCount == 0 || axisSize < 20) return emptyList()
        if (axesArrayOffset + axisCount * axisSize > fvarLen) return emptyList()

        val axes = ArrayList<FvarAxis>(axisCount)
        for (i in 0 until axisCount) {
            val aOff = fvarOff + axesArrayOffset + i * axisSize
            val tag = buf.getInt(aOff)
            val min = buf.getInt(aOff + 4) / 65536f
            val defVal = buf.getInt(aOff + 8) / 65536f
            val max = buf.getInt(aOff + 12) / 65536f
            axes.add(FvarAxis(tag, tagToString(tag), min, defVal, max))
        }

        val wghtAxis = axes.firstOrNull { it.tag == AXIS_WGHT } ?: return emptyList()
        val results = mutableListOf<FontFaceOption>()
        val instBase = fvarOff + axesArrayOffset + axisCount * axisSize

        if (instanceCount > 0 && instanceSize >= 4 + axisCount * 4 &&
            instBase + instanceCount * instanceSize <= fvarOff + fvarLen
        ) {
            for (idx in 0 until instanceCount) {
                val iOff = instBase + idx * instanceSize
                val subfamilyNameId = buf.getShort(iOff).toInt() and 0xFFFF
                var w = baseWeight
                var italic = baseItalic
                val varParts = mutableListOf<String>()
                for (aIdx in 0 until axisCount) {
                    val coord = buf.getInt(iOff + 4 + aIdx * 4) / 65536f
                    val axis = axes[aIdx]
                    if (axis.tag == AXIS_WGHT) {
                        w = coord.roundToInt().coerceIn(1, 1000)
                    } else if (axis.tag == AXIS_ITAL) {
                        italic = coord >= 0.5f
                    } else if (axis.tag == AXIS_SLNT && kotlin.math.abs(coord) >= 1f) {
                        italic = true
                    }
                    varParts.add("'${axis.tagStr}' ${formatAxisValue(coord)}")
                }
                val varSettings = varParts.joinToString(", ")
                val subName = nameMap[subfamilyNameId]?.takeIf { it.isNotBlank() }
                    ?: weightLabel(w)
                val preview = if (buildTypefaces) {
                    buildPreviewTypeface(sourceFile, ttcIndex, w, italic, varSettings)
                } else null
                results.add(
                    FontFaceOption(
                        id = "${fdIndex}_${ttcIndex}_var_$idx",
                        sourceFile = sourceFile,
                        fdIndex = fdIndex,
                        ttcIndex = ttcIndex,
                        variationSettings = varSettings,
                        familyName = familyName,
                        subfamilyName = subName,
                        fullName = "$familyName $subName",
                        postScriptName = psName,
                        detectedWeight = w,
                        detectedItalic = italic,
                        previewTypeface = preview,
                        isVariableInstance = true
                    )
                )
            }
        }

        if (results.isEmpty()) {
            val standardWeights = listOf(100, 200, 300, 400, 500, 600, 700, 800, 900)
                .filter { it >= wghtAxis.min.roundToInt() && it <= wghtAxis.max.roundToInt() }
                .ifEmpty { listOf(wghtAxis.defaultVal.roundToInt().coerceIn(100, 900)) }
            val italAxis = axes.firstOrNull { it.tag == AXIS_ITAL }
            val slntAxis = axes.firstOrNull { it.tag == AXIS_SLNT }
            val slants = if (italAxis != null || slntAxis != null) listOf(false, true) else listOf(baseItalic)

            for (slant in slants) {
                for (w in standardWeights) {
                    val varParts = mutableListOf("'wght' $w")
                    if (slant && italAxis != null) {
                        varParts.add("'ital' ${formatAxisValue(italAxis.max)}")
                    } else if (slant && slntAxis != null) {
                        val slantVal = if (slntAxis.min < 0f) slntAxis.min else slntAxis.max
                        varParts.add("'slnt' ${formatAxisValue(slantVal)}")
                    }
                    val varSettings = varParts.joinToString(", ")
                    val subName = buildString {
                        append(weightLabel(w))
                        if (slant) append(" Italic")
                    }
                    val preview = if (buildTypefaces) {
                        buildPreviewTypeface(sourceFile, ttcIndex, w, slant, varSettings)
                    } else null
                    results.add(
                        FontFaceOption(
                            id = "${fdIndex}_${ttcIndex}_gen_${w}_$slant",
                            sourceFile = sourceFile,
                            fdIndex = fdIndex,
                            ttcIndex = ttcIndex,
                            variationSettings = varSettings,
                            familyName = familyName,
                            subfamilyName = subName,
                            fullName = "$familyName $subName",
                            postScriptName = psName,
                            detectedWeight = w,
                            detectedItalic = slant,
                            previewTypeface = preview,
                            isVariableInstance = true
                        )
                    )
                }
            }
        }
        return results
    }

    private fun disambiguateSuggestedWeights(faces: MutableList<FontFaceOption>) {
        val grouped = faces.groupBy { it.styleKey() }
        if (grouped.values.none { it.size > 1 }) return
        for (face in faces) {
            val key = face.styleKey()
            if ((grouped[key]?.size ?: 0) <= 1) continue
            val hint = inferStyleFromName("${face.subfamilyName} ${face.postScriptName}")
            if (hint != null) {
                face.targetWeight = hint.first
                face.targetItalic = hint.second || face.detectedItalic
            }
        }
    }

    private fun markInitialSelectionConflicts(faces: List<FontFaceOption>) {
        // Keep faces sorted lightly by italic then weight for clean UI presentation
        val seen = HashSet<Long>()
        for (face in faces) {
            if (!seen.add(face.styleKey())) {
                face.isSelected = false
            }
        }
    }

    private fun inferStyleFromName(name: String): Pair<Int, Boolean>? {
        val lower = name.lowercase(Locale.ROOT).replace("-", "").replace("_", "").replace(" ", "")
        val italic = lower.contains("italic") || lower.contains("oblique")
        val weight = when {
            lower.contains("thin") || lower.contains("hairline") -> 100
            lower.contains("extralight") || lower.contains("ultralight") -> 200
            lower.contains("light") -> 300
            lower.contains("semibold") || lower.contains("demibold") -> 600
            lower.contains("extrabold") || lower.contains("ultrabold") -> 800
            lower.contains("bold") -> 700
            lower.contains("medium") -> 500
            lower.contains("black") || lower.contains("heavy") -> 900
            lower.contains("book") || lower.contains("regular") || lower.contains("normal") -> 400
            else -> return null
        }
        return weight to italic
    }

    private fun parseOs2Style(buf: ByteBuffer, off: Int, len: Int): Pair<Int, Boolean> {
        if (len < 64) return 400 to false
        val weight = (buf.getShort(off + 4).toInt() and 0xFFFF).let { w ->
            if (w in 1..1000) w else 400
        }
        val fsSelection = buf.getShort(off + 62).toInt() and 0xFFFF
        val italic = (fsSelection and 0x0001) != 0
        return weight to italic
    }

    private fun parseNameTable(buf: ByteBuffer, off: Int, len: Int): Map<Int, String> {
        if (len < 6) return emptyMap()
        val count = buf.getShort(off + 2).toInt() and 0xFFFF
        val strOff = buf.getShort(off + 4).toInt() and 0xFFFF
        if (6 + count * 12 > len) return emptyMap()

        val result = HashMap<Int, String>()
        val priorities = HashMap<Int, Int>()

        for (i in 0 until count) {
            val rec = off + 6 + i * 12
            val pid = buf.getShort(rec).toInt() and 0xFFFF
            val eid = buf.getShort(rec + 2).toInt() and 0xFFFF
            val lid = buf.getShort(rec + 4).toInt() and 0xFFFF
            val nid = buf.getShort(rec + 6).toInt() and 0xFFFF
            val nLen = buf.getShort(rec + 8).toInt() and 0xFFFF
            val nOff = buf.getShort(rec + 10).toInt() and 0xFFFF

            val absStart = off + strOff + nOff
            if (nLen <= 0 || absStart < off || absStart + nLen > off + len) continue

            val priority = when {
                pid == 3 && (eid == 1 || eid == 10) && lid == 0x0409 -> 4
                pid == 3 && (eid == 1 || eid == 10) -> 3
                pid == 0 -> 2
                pid == 1 && eid == 0 -> 1
                else -> 0
            }
            if (priority == 0 || (priorities[nid] ?: -1) >= priority) continue

            val raw = ByteArray(nLen)
            for (b in 0 until nLen) {
                raw[b] = buf.get(absStart + b)
            }
            val decoded = runCatching {
                if (pid == 3 || pid == 0) String(raw, StandardCharsets.UTF_16BE)
                else String(raw, Charsets.ISO_8859_1)
            }.getOrNull()?.trim('\u0000', ' ') ?: continue

            if (decoded.isNotEmpty()) {
                result[nid] = decoded
                priorities[nid] = priority
            }
        }
        return result
    }

    private fun buildPreviewTypeface(
        file: File,
        ttcIndex: Int,
        weight: Int,
        italic: Boolean,
        variationSettings: String
    ): Typeface? {
        return runCatching {
            val builder = Font.Builder(file)
                .setTtcIndex(ttcIndex)
                .setWeight(weight.coerceIn(1, 1000))
                .setSlant(if (italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT)
            if (variationSettings.isNotEmpty()) {
                builder.setFontVariationSettings(FontVariationAxis.fromFontVariationSettings(variationSettings))
            }
            val family = FontFamily.Builder(builder.build()).build()
            Typeface.CustomFallbackBuilder(family).build()
        }.onFailure {
            Log.w(TAG, "Unable to build preview Typeface for ${file.name}#$ttcIndex", it)
        }.getOrNull()
    }

    fun buildCombinedPreviewTypeface(selectedFaces: List<FontFaceOption>): Typeface? {
        if (selectedFaces.isEmpty()) return null
        return runCatching {
            var builder: FontFamily.Builder? = null
            val seen = HashSet<Long>()
            for (face in selectedFaces) {
                if (!seen.add(face.styleKey())) continue
                val fontBuilder = Font.Builder(face.sourceFile)
                    .setTtcIndex(face.ttcIndex)
                    .setWeight(face.targetWeight.coerceIn(1, 1000))
                    .setSlant(if (face.targetItalic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT)
                if (face.variationSettings.isNotEmpty()) {
                    fontBuilder.setFontVariationSettings(
                        FontVariationAxis.fromFontVariationSettings(face.variationSettings)
                    )
                }
                val font = fontBuilder.build()
                if (builder == null) {
                    builder = FontFamily.Builder(font)
                } else {
                    builder.addFont(font)
                }
            }
            val family = builder?.build() ?: return null
            Typeface.CustomFallbackBuilder(family).build()
        }.onFailure {
            Log.w(TAG, "Unable to build combined preview Typeface", it)
        }.getOrNull()
    }

    fun weightLabel(weight: Int): String = when {
        weight <= 150 -> "Thin"
        weight <= 250 -> "ExtraLight"
        weight <= 350 -> "Light"
        weight <= 450 -> "Regular"
        weight <= 550 -> "Medium"
        weight <= 650 -> "SemiBold"
        weight <= 750 -> "Bold"
        weight <= 850 -> "ExtraBold"
        else -> "Black"
    }

    private fun tagToString(tag: Int): String {
        return charArrayOf(
            ((tag ushr 24) and 0xFF).toChar(),
            ((tag ushr 16) and 0xFF).toChar(),
            ((tag ushr 8) and 0xFF).toChar(),
            (tag and 0xFF).toChar()
        ).concatToString()
    }

    private fun formatAxisValue(value: Float): String {
        val rounded = value.roundToInt()
        return if (kotlin.math.abs(value - rounded) < 0.001f) rounded.toString()
        else String.format(Locale.US, "%.2f", value)
    }

    private fun sanitizePsName(ps: String?): String? {
        if (ps.isNullOrEmpty() || ps.length > 63) return null
        for (c in ps) {
            val code = c.code
            if (code !in 33..126) return null
            if (c in "[](){}<>/%") return null
        }
        return ps
    }
}
