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

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * Decodes and normalizes external font files (TTF, OTF, TTC, OTC, WOFF 1.0, WOFF 2.0, and ZIP
 * font bundles) into OpenType/TrueType SFNT or Collection files consumable by Android Minikin
 * and FontManagerService.
 */
object FontFormatDecoder {

    private const val TAG = "FontFormatDecoder"
    private const val MAX_INPUT_BYTES = 64L * 1024L * 1024L
    private const val MAX_BUNDLE_TOTAL_BYTES = 96L * 1024L * 1024L
    private const val MAX_ZIP_ENTRIES = 64

    private const val MAGIC_SFNT_1 = 0x00010000
    private const val MAGIC_SFNT_TRUE = 0x74727565 // 'true'
    private const val MAGIC_SFNT_OTTO = 0x4F54544F // 'OTTO'
    private const val MAGIC_TTC = 0x74746366       // 'ttcf'
    private const val MAGIC_WOFF1 = 0x774F4646     // 'wOFF'
    private const val MAGIC_WOFF2 = 0x774F4632     // 'wOF2'
    private const val MAGIC_ZIP = 0x504B0304       // 'PK\x03\x04'

    private const val TAG_HEAD = 0x68656164 // 'head'
    private const val TAG_HHEA = 0x68686561 // 'hhea'
    private const val TAG_MAXP = 0x6D617870 // 'maxp'
    private const val TAG_GLYF = 0x676C7966 // 'glyf'
    private const val TAG_LOCA = 0x6C6F6361 // 'loca'
    private const val TAG_HMTX = 0x686D7478 // 'hmtx'

    private const val HEAD_CHECKSUM_MAGIC = 0xB1B0AFBAL

    enum class SourceFormat {
        TTF,
        OTF,
        TTC,
        OTC,
        WOFF,
        WOFF2,
        ZIP,
        MULTI_FILE
    }

    data class DecodedFontFile(
        val file: File,
        val originalName: String,
        val sourceFormat: SourceFormat
    )

    data class DecodedImport(
        val files: List<DecodedFontFile>,
        val primaryFormat: SourceFormat,
        val displayTitle: String
    )

    fun decodeUrisToDirectory(context: Context, uris: List<Uri>, workDir: File): DecodedImport? {
        if (uris.isEmpty()) return null
        if (workDir.exists()) {
            workDir.deleteRecursively()
        }
        if (!workDir.mkdirs()) {
            Log.e(TAG, "Failed to create work dir: $workDir")
            return null
        }

        val decodedFiles = mutableListOf<DecodedFontFile>()
        val sourceFormats = mutableListOf<SourceFormat>()
        var totalBytes = 0L

        for ((uriIdx, uri) in uris.withIndex()) {
            val rawName = resolveDisplayName(context, uri) ?: "font_$uriIdx"
            val bytes = readUriBytesLimited(context, uri, MAX_INPUT_BYTES) ?: continue
            totalBytes += bytes.size
            if (totalBytes > MAX_BUNDLE_TOTAL_BYTES) {
                Log.w(TAG, "Decoded import exceeded maximum size")
                return null
            }
            val extracted = decodeBytes(bytes, rawName, workDir, uriIdx)
            if (extracted.isNotEmpty()) {
                decodedFiles.addAll(extracted)
                sourceFormats.add(detectFormat(bytes, rawName) ?: extracted.first().sourceFormat)
            }
        }

        if (decodedFiles.isEmpty()) {
            return null
        }

        val primaryFormat = when {
            uris.size > 1 -> SourceFormat.MULTI_FILE
            sourceFormats.contains(SourceFormat.ZIP) -> SourceFormat.ZIP
            else -> sourceFormats.first()
        }
        val title = if (uris.size == 1) {
            stripExtension(resolveDisplayName(context, uris.first()) ?: decodedFiles.first().originalName)
        } else {
            stripExtension(decodedFiles.first().originalName)
        }
        return DecodedImport(decodedFiles, primaryFormat, title)
    }

    /** Exposed for JVM/host testing without Android Uri dependencies. */
    fun decodeBytes(
        bytes: ByteArray,
        nameHint: String,
        workDir: File,
        indexPrefix: Int = 0
    ): List<DecodedFontFile> {
        if (bytes.size < 4) return emptyList()
        val magic = readIntBE(bytes, 0)
        return when (magic) {
            MAGIC_SFNT_1, MAGIC_SFNT_TRUE, MAGIC_SFNT_OTTO, MAGIC_TTC -> {
                val fmt = detectSfntOrCollectionFormat(bytes) ?: return emptyList()
                val ext = extensionForFormat(fmt)
                val outFile = writeUniqueFile(workDir, "${indexPrefix}_${sanitizeFileName(stripExtension(nameHint))}$ext", bytes)
                listOf(DecodedFontFile(outFile, nameHint, fmt))
            }
            MAGIC_WOFF1 -> {
                val sfnt = runCatching { decodeWoff1ToSfnt(bytes) }
                    .onFailure { Log.w(TAG, "Failed to decode WOFF1: $nameHint", it) }
                    .getOrNull() ?: return emptyList()
                val sfntFmt = detectSfntOrCollectionFormat(sfnt) ?: SourceFormat.TTF
                val ext = extensionForFormat(sfntFmt)
                val outFile = writeUniqueFile(workDir, "${indexPrefix}_${sanitizeFileName(stripExtension(nameHint))}$ext", sfnt)
                listOf(DecodedFontFile(outFile, nameHint, SourceFormat.WOFF))
            }
            MAGIC_WOFF2 -> {
                val sfnt = runCatching { decodeWoff2ToSfnt(bytes) }
                    .onFailure { Log.w(TAG, "Failed to decode WOFF2: $nameHint", it) }
                    .getOrNull() ?: return emptyList()
                val sfntFmt = detectSfntOrCollectionFormat(sfnt) ?: SourceFormat.TTF
                val ext = extensionForFormat(sfntFmt)
                val outFile = writeUniqueFile(workDir, "${indexPrefix}_${sanitizeFileName(stripExtension(nameHint))}$ext", sfnt)
                listOf(DecodedFontFile(outFile, nameHint, SourceFormat.WOFF2))
            }
            MAGIC_ZIP -> {
                extractFontsFromZip(bytes, workDir, indexPrefix)
            }
            else -> emptyList()
        }
    }

    private fun extractFontsFromZip(
        zipBytes: ByteArray,
        workDir: File,
        indexPrefix: Int
    ): List<DecodedFontFile> {
        val result = mutableListOf<DecodedFontFile>()
        var totalUnpacked = 0L
        var entryCount = 0
        runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) break
                    if (entry.isDirectory) continue
                    val entryName = entry.name
                    val baseName = File(entryName).name
                    if (entryName.contains("__MACOSX") || baseName.startsWith(".")) {
                        continue
                    }
                    val entryBytes = readStreamLimited(zis, MAX_INPUT_BYTES) ?: continue
                    totalUnpacked += entryBytes.size
                    if (totalUnpacked > MAX_BUNDLE_TOTAL_BYTES) {
                        Log.w(TAG, "ZIP archive exceeds total size limit")
                        break
                    }
                    if (entryBytes.size >= 4 && readIntBE(entryBytes, 0) == MAGIC_ZIP) {
                        continue // Avoid recursive nested zip bombs
                    }
                    val decoded = decodeBytes(
                        entryBytes,
                        baseName,
                        workDir,
                        indexPrefix * 100 + entryCount
                    )
                    result.addAll(decoded)
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to extract ZIP font bundle", it)
        }
        return result
    }

    fun decodeWoff1ToSfnt(woff: ByteArray): ByteArray {
        if (woff.size < 44 || readIntBE(woff, 0) != MAGIC_WOFF1) {
            throw IOException("Not a valid WOFF1 stream")
        }
        val buf = ByteBuffer.wrap(woff).order(ByteOrder.BIG_ENDIAN)
        val flavor = buf.getInt(4)
        if (flavor != MAGIC_SFNT_1 && flavor != MAGIC_SFNT_TRUE && flavor != MAGIC_SFNT_OTTO) {
            throw IOException("Unsupported WOFF1 flavor: 0x${flavor.toString(16)}")
        }
        val numTables = buf.getShort(12).toInt() and 0xFFFF
        if (numTables == 0 || 44 + numTables * 20 > woff.size) {
            throw IOException("Invalid WOFF1 table directory")
        }

        data class WoffTable(
            val tag: Int,
            val offset: Int,
            val compLength: Int,
            val origLength: Int,
            val origChecksum: Int,
            var data: ByteArray = ByteArray(0)
        )

        val tables = ArrayList<WoffTable>(numTables)
        for (i in 0 until numTables) {
            val pos = 44 + i * 20
            val tag = buf.getInt(pos)
            val offset = buf.getInt(pos + 4)
            val compLength = buf.getInt(pos + 8)
            val origLength = buf.getInt(pos + 12)
            val origChecksum = buf.getInt(pos + 16)
            if (offset < 0 || compLength < 0 || origLength < 0 ||
                offset.toLong() + compLength.toLong() > woff.size ||
                origLength > MAX_INPUT_BYTES
            ) {
                throw IOException("Invalid WOFF1 table bounds")
            }
            val tableData = if (compLength < origLength) {
                inflateZlib(woff, offset, compLength, origLength)
            } else {
                woff.copyOfRange(offset, offset + origLength)
            }
            tables.add(WoffTable(tag, offset, compLength, origLength, origChecksum, tableData))
        }
        tables.sortBy { it.tag.toLong() and 0xFFFFFFFFL }

        val dirSize = 12 + numTables * 16
        var totalSize = dirSize
        for (t in tables) {
            totalSize += align4(t.data.size)
        }
        val out = ByteArray(totalSize)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        writeSfntHeader(outBuf, flavor, numTables)

        var dataOffset = dirSize
        var headOffset = -1
        for (i in tables.indices) {
            val t = tables[i]
            if (t.tag == TAG_HEAD) {
                headOffset = dataOffset
                if (t.data.size >= 12) {
                    // Clear checkSumAdjustment before computing checksum
                    t.data[8] = 0
                    t.data[9] = 0
                    t.data[10] = 0
                    t.data[11] = 0
                }
            }
            val checksum = computeTableChecksum(t.data)
            val recPos = 12 + i * 16
            outBuf.putInt(recPos, t.tag)
            outBuf.putInt(recPos + 4, checksum)
            outBuf.putInt(recPos + 8, dataOffset)
            outBuf.putInt(recPos + 12, t.data.size)

            System.arraycopy(t.data, 0, out, dataOffset, t.data.size)
            dataOffset += align4(t.data.size)
        }
        if (headOffset >= 0 && headOffset + 12 <= out.size) {
            val wholeChecksum = computeTableChecksum(out)
            val adjustment = (HEAD_CHECKSUM_MAGIC - (wholeChecksum.toLong() and 0xFFFFFFFFL)).toInt()
            outBuf.putInt(headOffset + 8, adjustment)
        }
        return out
    }

    private fun inflateZlib(src: ByteArray, offset: Int, compLength: Int, origLength: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(src, offset, compLength)
            val out = ByteArray(origLength)
            var filled = 0
            while (!inflater.finished() && filled < origLength) {
                val n = inflater.inflate(out, filled, origLength - filled)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw IOException("Truncated zlib stream in WOFF1")
                    }
                    break
                }
                filled += n
            }
            if (filled != origLength) {
                throw IOException("WOFF1 inflated size mismatch: $filled != $origLength")
            }
            out
        } finally {
            inflater.end()
        }
    }

    /**
     * Decodes a WOFF 2.0 byte array (single font or collection) to SFNT/TTC per W3C WOFF2 spec.
     */
    fun decodeWoff2ToSfnt(woff2: ByteArray): ByteArray {
        if (woff2.size < 48 || readIntBE(woff2, 0) != MAGIC_WOFF2) {
            throw IOException("Not a valid WOFF2 stream")
        }
        val buf = ByteBuffer.wrap(woff2).order(ByteOrder.BIG_ENDIAN)
        val flavor = buf.getInt(4)
        val numTables = buf.getShort(12).toInt() and 0xFFFF
        val totalCompressedSize = buf.getInt(20).toLong() and 0xFFFFFFFFL
        if (numTables == 0 || totalCompressedSize <= 0 || totalCompressedSize > MAX_INPUT_BYTES) {
            throw IOException("Invalid WOFF2 header")
        }

        val cursor = ByteCursor(woff2, 48)
        val tableEntries = ArrayList<Woff2TableDirEntry>(numTables)
        for (i in 0 until numTables) {
            val flags = cursor.readU8()
            val knownIdx = flags and 0x3F
            val transformVersion = (flags ushr 6) and 0x03
            val tag = if (knownIdx == 63) {
                cursor.readIntBE()
            } else {
                WOFF2_KNOWN_TAGS.getOrElse(knownIdx) {
                    throw IOException("Invalid WOFF2 known tag index: $knownIdx")
                }
            }
            val origLength = cursor.readUIntBase128()
            val isTransformed = when (tag) {
                TAG_GLYF, TAG_LOCA -> transformVersion != 3
                else -> transformVersion != 0
            }
            val transformLength = if (isTransformed) cursor.readUIntBase128() else origLength
            if (origLength < 0 || transformLength < 0 || origLength > MAX_INPUT_BYTES) {
                throw IOException("Invalid WOFF2 table length")
            }
            tableEntries.add(Woff2TableDirEntry(tag, transformVersion, isTransformed, origLength, transformLength))
        }

        val collectionFonts = mutableListOf<Woff2CollectionFont>()
        var collectionVersion = 0x00010000
        if (flavor == MAGIC_TTC) {
            collectionVersion = cursor.readIntBE()
            val numFonts = cursor.read255UInt16()
            for (f in 0 until numFonts) {
                val fNumTables = cursor.read255UInt16()
                val fFlavor = cursor.readIntBE()
                val indices = IntArray(fNumTables) { cursor.read255UInt16() }
                collectionFonts.add(Woff2CollectionFont(fFlavor, indices))
            }
        }

        val compStart = cursor.pos
        if (compStart.toLong() + totalCompressedSize > woff2.size) {
            throw IOException("WOFF2 compressed payload truncated")
        }
        val decompressedStream = BrotliInputStream(
            ByteArrayInputStream(woff2, compStart, totalCompressedSize.toInt())
        ).use { bis ->
            readStreamLimited(bis, MAX_BUNDLE_TOTAL_BYTES)
                ?: throw IOException("WOFF2 Brotli payload exceeds size limit")
        }

        val rawTables = ArrayList<ByteArray>(numTables)
        var streamPos = 0
        for (entry in tableEntries) {
            if (streamPos + entry.transformLength > decompressedStream.size) {
                throw IOException("WOFF2 decompressed stream truncated for table 0x${entry.tag.toString(16)}")
            }
            rawTables.add(decompressedStream.copyOfRange(streamPos, streamPos + entry.transformLength))
            streamPos += entry.transformLength
        }

        val fontGroups: List<Pair<Int, List<Int>>> = if (flavor == MAGIC_TTC) {
            collectionFonts.map { it.flavor to it.tableIndices.toList() }
        } else {
            listOf(flavor to (0 until numTables).toList())
        }

        val reconstructedTables = Array<ByteArray?>(numTables) { null }
        for (i in 0 until numTables) {
            if (!tableEntries[i].isTransformed) {
                reconstructedTables[i] = rawTables[i]
            }
        }

        for ((_, indices) in fontGroups) {
            val tagToIdx = HashMap<Int, Int>(indices.size)
            for (idx in indices) {
                tagToIdx[tableEntries[idx].tag] = idx
            }

            val glyfIdx = tagToIdx[TAG_GLYF]
            val locaIdx = tagToIdx[TAG_LOCA]
            if (glyfIdx != null && locaIdx != null && tableEntries[glyfIdx].isTransformed) {
                val (glyfBytes, locaBytes, indexFormat) = reconstructGlyfAndLoca(rawTables[glyfIdx])
                reconstructedTables[glyfIdx] = glyfBytes
                reconstructedTables[locaIdx] = locaBytes
                val headIdx = tagToIdx[TAG_HEAD]
                if (headIdx != null) {
                    val headData = reconstructedTables[headIdx]?.copyOf()
                    if (headData != null && headData.size >= 52) {
                        ByteBuffer.wrap(headData).order(ByteOrder.BIG_ENDIAN)
                            .putShort(50, indexFormat.toShort())
                        reconstructedTables[headIdx] = headData
                    }
                }
            }

            val hmtxIdx = tagToIdx[TAG_HMTX]
            if (hmtxIdx != null && tableEntries[hmtxIdx].isTransformed) {
                val hheaData = tagToIdx[TAG_HHEA]?.let { reconstructedTables[it] }
                    ?: throw IOException("Missing hhea for transformed hmtx")
                val maxpData = tagToIdx[TAG_MAXP]?.let { reconstructedTables[it] }
                    ?: throw IOException("Missing maxp for transformed hmtx")
                val glyfData = glyfIdx?.let { reconstructedTables[it] }
                    ?: throw IOException("Missing glyf for transformed hmtx")
                val locaData = locaIdx?.let { reconstructedTables[it] }
                    ?: throw IOException("Missing loca for transformed hmtx")
                val headData = tagToIdx[TAG_HEAD]?.let { reconstructedTables[it] }
                val indexFormat = if (headData != null && headData.size >= 52) {
                    ByteBuffer.wrap(headData).order(ByteOrder.BIG_ENDIAN).getShort(50).toInt()
                } else 0
                reconstructedTables[hmtxIdx] = reconstructHmtx(
                    rawTables[hmtxIdx], hheaData, maxpData, glyfData, locaData, indexFormat
                )
            }
        }

        if (flavor != MAGIC_TTC) {
            return buildSingleSfnt(flavor, tableEntries.mapIndexed { idx, e ->
                e.tag to (reconstructedTables[idx] ?: throw IOException("Missing table $idx"))
            })
        }

        // Assemble TTC container sharing deduplicated tables across fonts
        val fontHeaderOffsets = IntArray(fontGroups.size)
        val out = ByteArrayOutputStream()
        val ttcHeaderSize = 12 + 4 * fontGroups.size
        out.write(ByteArray(ttcHeaderSize))

        val sharedTableOffsets = IntArray(numTables) { -1 }
        val sharedTableChecksums = IntArray(numTables)
        val sharedTableLengths = IntArray(numTables)

        val sortedGroups = fontGroups.map { (fFlavor, indices) ->
            val sortedIndices = indices.sortedBy { tableEntries[it].tag.toLong() and 0xFFFFFFFFL }
            fFlavor to sortedIndices
        }

        val fontHeadGlobalIdx = IntArray(sortedGroups.size) { -1 }
        val fontHeadDataOffsets = IntArray(sortedGroups.size) { -1 }

        for ((gIdx, pair) in sortedGroups.withIndex()) {
            val (fFlavor, sortedIndices) = pair
            fontHeaderOffsets[gIdx] = out.size()
            val dirBytes = ByteArray(12 + sortedIndices.size * 16)
            val dirBuf = ByteBuffer.wrap(dirBytes).order(ByteOrder.BIG_ENDIAN)
            writeSfntHeader(dirBuf, fFlavor, sortedIndices.size)
            out.write(dirBytes)
            for (idx in sortedIndices) {
                if (tableEntries[idx].tag == TAG_HEAD) {
                    fontHeadGlobalIdx[gIdx] = idx
                }
            }
        }

        for (i in 0 until numTables) {
            val data = (reconstructedTables[i] ?: throw IOException("Missing table $i")).copyOf()
            if (tableEntries[i].tag == TAG_HEAD && data.size >= 12) {
                data[8] = 0; data[9] = 0; data[10] = 0; data[11] = 0
            }
            sharedTableOffsets[i] = out.size()
            sharedTableLengths[i] = data.size
            sharedTableChecksums[i] = computeTableChecksum(data)
            out.write(data)
            val pad = align4(data.size) - data.size
            if (pad > 0) out.write(ByteArray(pad))
        }

        val finalBytes = out.toByteArray()
        val finalBuf = ByteBuffer.wrap(finalBytes).order(ByteOrder.BIG_ENDIAN)
        finalBuf.putInt(0, MAGIC_TTC)
        finalBuf.putInt(4, collectionVersion)
        finalBuf.putInt(8, fontGroups.size)
        for (gIdx in sortedGroups.indices) {
            finalBuf.putInt(12 + gIdx * 4, fontHeaderOffsets[gIdx])
            val sortedIndices = sortedGroups[gIdx].second
            val base = fontHeaderOffsets[gIdx] + 12
            for ((posIdx, tblIdx) in sortedIndices.withIndex()) {
                val recPos = base + posIdx * 16
                finalBuf.putInt(recPos, tableEntries[tblIdx].tag)
                finalBuf.putInt(recPos + 4, sharedTableChecksums[tblIdx])
                finalBuf.putInt(recPos + 8, sharedTableOffsets[tblIdx])
                finalBuf.putInt(recPos + 12, sharedTableLengths[tblIdx])
                if (tblIdx == fontHeadGlobalIdx[gIdx]) {
                    fontHeadDataOffsets[gIdx] = sharedTableOffsets[tblIdx]
                }
            }
        }
        // Compute head.checkSumAdjustment for first font (standard TTC behavior)
        if (fontHeadDataOffsets.isNotEmpty() && fontHeadDataOffsets[0] >= 0) {
            val wholeChecksum = computeTableChecksum(finalBytes)
            val adj = (HEAD_CHECKSUM_MAGIC - (wholeChecksum.toLong() and 0xFFFFFFFFL)).toInt()
            finalBuf.putInt(fontHeadDataOffsets[0] + 8, adj)
        }
        return finalBytes
    }

    private fun buildSingleSfnt(flavor: Int, tablesIn: List<Pair<Int, ByteArray>>): ByteArray {
        val tables = tablesIn.sortedBy { it.first.toLong() and 0xFFFFFFFFL }
        val dirSize = 12 + tables.size * 16
        var totalSize = dirSize
        for ((_, data) in tables) {
            totalSize += align4(data.size)
        }
        val out = ByteArray(totalSize)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        writeSfntHeader(outBuf, flavor, tables.size)

        var dataOffset = dirSize
        var headOffset = -1
        for (i in tables.indices) {
            val tag = tables[i].first
            val data = tables[i].second.copyOf()
            if (tag == TAG_HEAD) {
                headOffset = dataOffset
                if (data.size >= 12) {
                    data[8] = 0; data[9] = 0; data[10] = 0; data[11] = 0
                }
            }
            val checksum = computeTableChecksum(data)
            val recPos = 12 + i * 16
            outBuf.putInt(recPos, tag)
            outBuf.putInt(recPos + 4, checksum)
            outBuf.putInt(recPos + 8, dataOffset)
            outBuf.putInt(recPos + 12, data.size)
            System.arraycopy(data, 0, out, dataOffset, data.size)
            dataOffset += align4(data.size)
        }
        if (headOffset >= 0 && headOffset + 12 <= out.size) {
            val wholeChecksum = computeTableChecksum(out)
            val adj = (HEAD_CHECKSUM_MAGIC - (wholeChecksum.toLong() and 0xFFFFFFFFL)).toInt()
            outBuf.putInt(headOffset + 8, adj)
        }
        return out
    }

    private data class GlyfLocaResult(val glyf: ByteArray, val loca: ByteArray, val indexFormat: Int)

    private fun reconstructGlyfAndLoca(raw: ByteArray): GlyfLocaResult {
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        if (raw.size < 36) throw IOException("Transformed glyf header too short")
        val optionFlags = buf.getShort(2).toInt() and 0xFFFF
        val numGlyphs = buf.getShort(4).toInt() and 0xFFFF
        val indexFormat = buf.getShort(6).toInt() and 0xFFFF
        val nContourSize = buf.getInt(8)
        val nPointsSize = buf.getInt(12)
        val flagSize = buf.getInt(16)
        val glyphSize = buf.getInt(20)
        val compositeSize = buf.getInt(24)
        val bboxSize = buf.getInt(28)
        val instrSize = buf.getInt(32)

        var off = 36
        val nContourCur = ByteCursor(raw, off, off + nContourSize); off += nContourSize
        val nPointsCur = ByteCursor(raw, off, off + nPointsSize); off += nPointsSize
        val flagCur = ByteCursor(raw, off, off + flagSize); off += flagSize
        val glyphCur = ByteCursor(raw, off, off + glyphSize); off += glyphSize
        val compositeCur = ByteCursor(raw, off, off + compositeSize); off += compositeSize
        val bboxCur = ByteCursor(raw, off, off + bboxSize); off += bboxSize
        val instrCur = ByteCursor(raw, off, off + instrSize); off += instrSize

        val haveOverlapBitmap = (optionFlags and 0x0001) != 0
        val overlapBitmap: ByteArray? = if (haveOverlapBitmap) {
            val overlapLen = (numGlyphs + 7) ushr 3
            if (off + overlapLen > raw.size) throw IOException("Overlap bitmap truncated")
            raw.copyOfRange(off, off + overlapLen)
        } else null

        val bitmapBytes = ((numGlyphs + 31) / 32) * 4
        val bboxBitmap = bboxCur.readBytes(bitmapBytes)

        val glyfOut = ByteArrayOutputStream()
        val offsets = IntArray(numGlyphs + 1)

        for (g in 0 until numGlyphs) {
            offsets[g] = glyfOut.size()
            val nContours = nContourCur.readS16()
            val hasBbox = (bboxBitmap[g ushr 3].toInt() and (0x80 ushr (g and 7))) != 0

            if (nContours == 0) {
                if (hasBbox) {
                    bboxCur.readBytes(8)
                }
                continue
            }

            if (nContours == -1) {
                if (!hasBbox) throw IOException("Composite glyph $g missing bbox")
                val xMin = bboxCur.readS16()
                val yMin = bboxCur.readS16()
                val xMax = bboxCur.readS16()
                val yMax = bboxCur.readS16()

                val compBytes = ByteArrayOutputStream()
                var hasInstructions = false
                while (true) {
                    val flags = compositeCur.readU16()
                    val glyphIndex = compositeCur.readU16()
                    if ((flags and 0x0100) != 0) hasInstructions = true
                    var argSize = if ((flags and 0x0001) != 0) 4 else 2
                    if ((flags and 0x0008) != 0) argSize += 2
                    else if ((flags and 0x0040) != 0) argSize += 4
                    else if ((flags and 0x0080) != 0) argSize += 8
                    val args = compositeCur.readBytes(argSize)
                    writeS16(compBytes, flags)
                    writeS16(compBytes, glyphIndex)
                    compBytes.write(args)
                    if ((flags and 0x0020) == 0) break
                }

                var instrLength = 0
                var instructions = ByteArray(0)
                if (hasInstructions) {
                    instrLength = glyphCur.read255UInt16()
                    instructions = instrCur.readBytes(instrLength)
                }

                writeS16(glyfOut, -1)
                writeS16(glyfOut, xMin)
                writeS16(glyfOut, yMin)
                writeS16(glyfOut, xMax)
                writeS16(glyfOut, yMax)
                glyfOut.write(compBytes.toByteArray())
                if (hasInstructions) {
                    writeU16(glyfOut, instrLength)
                    glyfOut.write(instructions)
                }
                padGlyfTo4(glyfOut)
            } else if (nContours > 0) {
                val endPts = IntArray(nContours)
                var totalPoints = 0
                for (c in 0 until nContours) {
                    val ptsInContour = nPointsCur.read255UInt16()
                    totalPoints += ptsInContour
                    endPts[c] = totalPoints - 1
                }

                val xs = IntArray(totalPoints)
                val ys = IntArray(totalPoints)
                val onCurve = BooleanArray(totalPoints)
                var curX = 0
                var curY = 0
                var minX = Int.MAX_VALUE
                var minY = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var maxY = Int.MIN_VALUE

                for (p in 0 until totalPoints) {
                    val flagByte = flagCur.readU8()
                    onCurve[p] = (flagByte and 0x80) == 0
                    val code = flagByte and 0x7F
                    val (dx, dy) = decodeTriplet(code, glyphCur)
                    curX += dx
                    curY += dy
                    xs[p] = curX
                    ys[p] = curY
                    if (curX < minX) minX = curX
                    if (curY < minY) minY = curY
                    if (curX > maxX) maxX = curX
                    if (curY > maxY) maxY = curY
                }
                if (totalPoints == 0) {
                    minX = 0; minY = 0; maxX = 0; maxY = 0
                }

                val instrLength = glyphCur.read255UInt16()
                val instructions = instrCur.readBytes(instrLength)

                val xMin: Int
                val yMin: Int
                val xMax: Int
                val yMax: Int
                if (hasBbox) {
                    xMin = bboxCur.readS16()
                    yMin = bboxCur.readS16()
                    xMax = bboxCur.readS16()
                    yMax = bboxCur.readS16()
                } else {
                    xMin = minX; yMin = minY; xMax = maxX; yMax = maxY
                }

                writeS16(glyfOut, nContours)
                writeS16(glyfOut, xMin)
                writeS16(glyfOut, yMin)
                writeS16(glyfOut, xMax)
                writeS16(glyfOut, yMax)
                for (endPt in endPts) {
                    writeU16(glyfOut, endPt)
                }
                writeU16(glyfOut, instrLength)
                glyfOut.write(instructions)

                val hasOverlap = overlapBitmap != null &&
                    (overlapBitmap[g ushr 3].toInt() and (0x80 ushr (g and 7))) != 0
                encodeSimpleGlyphCoords(glyfOut, xs, ys, onCurve, hasOverlap)
                padGlyfTo4(glyfOut)
            } else {
                throw IOException("Invalid nContours=$nContours for glyph $g")
            }
        }
        offsets[numGlyphs] = glyfOut.size()

        val actualFormat = if (indexFormat == 0 && (offsets[numGlyphs] ushr 1) <= 0xFFFF) 0 else 1
        val locaBytes = ByteArray(offsets.size * if (actualFormat == 0) 2 else 4)
        val locaBuf = ByteBuffer.wrap(locaBytes).order(ByteOrder.BIG_ENDIAN)
        for (i in offsets.indices) {
            if (actualFormat == 0) {
                locaBuf.putShort(i * 2, (offsets[i] ushr 1).toShort())
            } else {
                locaBuf.putInt(i * 4, offsets[i])
            }
        }
        return GlyfLocaResult(glyfOut.toByteArray(), locaBytes, actualFormat)
    }

    private fun decodeTriplet(code: Int, glyphCur: ByteCursor): Pair<Int, Int> {
        val dx: Int
        val dy: Int
        when {
            code < 10 -> {
                val b0 = glyphCur.readU8()
                val valY = ((code and 14) shl 7) + b0
                dx = 0
                dy = if ((code and 1) != 0) valY else -valY
            }
            code < 20 -> {
                val b0 = glyphCur.readU8()
                val valX = (((code - 10) and 14) shl 7) + b0
                dx = if ((code and 1) != 0) valX else -valX
                dy = 0
            }
            code < 84 -> {
                val b0 = code - 20
                val b1 = glyphCur.readU8()
                val xVal = 1 + (b0 and 0x30) + (b1 ushr 4)
                val yVal = 1 + ((b0 and 0x0C) shl 2) + (b1 and 0x0F)
                dx = if ((code and 1) != 0) xVal else -xVal
                dy = if ((code and 2) != 0) yVal else -yVal
            }
            code < 120 -> {
                val b0 = glyphCur.readU8()
                val b1 = glyphCur.readU8()
                val idx = code - 84
                val xVal = 1 + b0 + ((idx / 12) shl 8)
                val yVal = 1 + b1 + (((idx % 12) ushr 2) shl 8)
                dx = if ((code and 1) != 0) xVal else -xVal
                dy = if ((code and 2) != 0) yVal else -yVal
            }
            code < 124 -> {
                val b0 = glyphCur.readU8()
                val b1 = glyphCur.readU8()
                val b2 = glyphCur.readU8()
                val xVal = (b0 shl 4) or (b1 ushr 4)
                val yVal = ((b1 and 0x0F) shl 8) or b2
                dx = if ((code and 1) != 0) xVal else -xVal
                dy = if ((code and 2) != 0) yVal else -yVal
            }
            else -> {
                val b0 = glyphCur.readU8()
                val b1 = glyphCur.readU8()
                val b2 = glyphCur.readU8()
                val b3 = glyphCur.readU8()
                val xVal = (b0 shl 8) or b1
                val yVal = (b2 shl 8) or b3
                dx = if ((code and 1) != 0) xVal else -xVal
                dy = if ((code and 2) != 0) yVal else -yVal
            }
        }
        return dx to dy
    }

    private fun encodeSimpleGlyphCoords(
        out: ByteArrayOutputStream,
        xs: IntArray,
        ys: IntArray,
        onCurve: BooleanArray,
        hasOverlap: Boolean
    ) {
        val n = xs.size
        if (n == 0) return
        val flags = ByteArray(n)
        val xOut = ByteArrayOutputStream()
        val yOut = ByteArrayOutputStream()
        var prevX = 0
        var prevY = 0
        for (i in 0 until n) {
            var f = if (onCurve[i]) 0x01 else 0x00
            if (i == 0 && hasOverlap) f = f or 0x40
            val dx = xs[i] - prevX
            val dy = ys[i] - prevY
            prevX = xs[i]
            prevY = ys[i]

            when {
                dx == 0 -> f = f or 0x10
                dx in -255..255 -> {
                    f = f or 0x02
                    if (dx > 0) f = f or 0x10
                    xOut.write(kotlin.math.abs(dx))
                }
                else -> writeS16(xOut, dx)
            }

            when {
                dy == 0 -> f = f or 0x20
                dy in -255..255 -> {
                    f = f or 0x04
                    if (dy > 0) f = f or 0x20
                    yOut.write(kotlin.math.abs(dy))
                }
                else -> writeS16(yOut, dy)
            }
            flags[i] = f.toByte()
        }
        out.write(flags)
        out.write(xOut.toByteArray())
        out.write(yOut.toByteArray())
    }

    private fun reconstructHmtx(
        rawHmtx: ByteArray,
        hhea: ByteArray,
        maxp: ByteArray,
        glyf: ByteArray,
        loca: ByteArray,
        indexFormat: Int
    ): ByteArray {
        if (hhea.size < 36 || maxp.size < 6) throw IOException("Invalid hhea/maxp for hmtx")
        val numHMetrics = ByteBuffer.wrap(hhea).order(ByteOrder.BIG_ENDIAN).getShort(34).toInt() and 0xFFFF
        val numGlyphs = ByteBuffer.wrap(maxp).order(ByteOrder.BIG_ENDIAN).getShort(4).toInt() and 0xFFFF
        val cur = ByteCursor(rawHmtx, 0, rawHmtx.size)
        val flags = cur.readU8()
        val omitProportionalLsb = (flags and 0x01) != 0
        val omitMonospaceLsb = (flags and 0x02) != 0

        val advances = IntArray(numHMetrics) { cur.readU16() }
        val lsbs = IntArray(numGlyphs)
        if (omitProportionalLsb) {
            for (g in 0 until numHMetrics) {
                lsbs[g] = readGlyphXMin(glyf, loca, indexFormat, g)
            }
        } else {
            for (g in 0 until numHMetrics) {
                lsbs[g] = cur.readS16()
            }
        }
        if (omitMonospaceLsb) {
            for (g in numHMetrics until numGlyphs) {
                lsbs[g] = readGlyphXMin(glyf, loca, indexFormat, g)
            }
        } else {
            for (g in numHMetrics until numGlyphs) {
                lsbs[g] = cur.readS16()
            }
        }

        val out = ByteArray(numHMetrics * 4 + (numGlyphs - numHMetrics).coerceAtLeast(0) * 2)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        for (g in 0 until numHMetrics) {
            outBuf.putShort(g * 4, advances[g].toShort())
            outBuf.putShort(g * 4 + 2, lsbs[g].toShort())
        }
        val tailBase = numHMetrics * 4
        for (g in numHMetrics until numGlyphs) {
            outBuf.putShort(tailBase + (g - numHMetrics) * 2, lsbs[g].toShort())
        }
        return out
    }

    private fun readGlyphXMin(glyf: ByteArray, loca: ByteArray, indexFormat: Int, glyphId: Int): Int {
        val locaBuf = ByteBuffer.wrap(loca).order(ByteOrder.BIG_ENDIAN)
        val start: Int
        val end: Int
        if (indexFormat == 0) {
            start = (locaBuf.getShort(glyphId * 2).toInt() and 0xFFFF) shl 1
            end = (locaBuf.getShort((glyphId + 1) * 2).toInt() and 0xFFFF) shl 1
        } else {
            start = locaBuf.getInt(glyphId * 4)
            end = locaBuf.getInt((glyphId + 1) * 4)
        }
        if (start >= end || start + 4 > glyf.size) return 0
        return ByteBuffer.wrap(glyf).order(ByteOrder.BIG_ENDIAN).getShort(start + 2).toInt()
    }

    private fun detectFormat(bytes: ByteArray, nameHint: String): SourceFormat? {
        if (bytes.size < 4) return null
        return when (readIntBE(bytes, 0)) {
            MAGIC_ZIP -> SourceFormat.ZIP
            MAGIC_WOFF1 -> SourceFormat.WOFF
            MAGIC_WOFF2 -> SourceFormat.WOFF2
            MAGIC_TTC -> {
                if (nameHint.lowercase(Locale.ROOT).endsWith(".otc")) SourceFormat.OTC
                else detectSfntOrCollectionFormat(bytes)
            }
            MAGIC_SFNT_1, MAGIC_SFNT_TRUE -> SourceFormat.TTF
            MAGIC_SFNT_OTTO -> SourceFormat.OTF
            else -> null
        }
    }

    private fun detectSfntOrCollectionFormat(bytes: ByteArray): SourceFormat? {
        if (bytes.size < 12) return null
        val magic = readIntBE(bytes, 0)
        return when (magic) {
            MAGIC_SFNT_1, MAGIC_SFNT_TRUE -> SourceFormat.TTF
            MAGIC_SFNT_OTTO -> SourceFormat.OTF
            MAGIC_TTC -> {
                if (bytes.size < 16) return null
                val firstFaceOffset = readIntBE(bytes, 12)
                if (firstFaceOffset in 0..(bytes.size - 4)) {
                    if (readIntBE(bytes, firstFaceOffset) == MAGIC_SFNT_OTTO) SourceFormat.OTC
                    else SourceFormat.TTC
                } else SourceFormat.TTC
            }
            else -> null
        }
    }

    private fun extensionForFormat(fmt: SourceFormat): String = when (fmt) {
        SourceFormat.OTF -> ".otf"
        SourceFormat.TTC -> ".ttc"
        SourceFormat.OTC -> ".otc"
        else -> ".ttf"
    }

    private fun writeSfntHeader(buf: ByteBuffer, flavor: Int, numTables: Int) {
        var entrySelector = 0
        var maxPow2 = 1
        while (maxPow2 * 2 <= numTables) {
            maxPow2 *= 2
            entrySelector++
        }
        val searchRange = maxPow2 * 16
        val rangeShift = numTables * 16 - searchRange
        buf.putInt(0, flavor)
        buf.putShort(4, numTables.toShort())
        buf.putShort(6, searchRange.toShort())
        buf.putShort(8, entrySelector.toShort())
        buf.putShort(10, rangeShift.toShort())
    }

    private fun computeTableChecksum(data: ByteArray): Int {
        var sum = 0L
        var i = 0
        while (i + 3 < data.size) {
            val word = ((data[i].toLong() and 0xFF) shl 24) or
                ((data[i + 1].toLong() and 0xFF) shl 16) or
                ((data[i + 2].toLong() and 0xFF) shl 8) or
                (data[i + 3].toLong() and 0xFF)
            sum = (sum + word) and 0xFFFFFFFFL
            i += 4
        }
        if (i < data.size) {
            var tail = 0L
            for (b in 0 until (data.size - i)) {
                tail = tail or ((data[i + b].toLong() and 0xFF) shl (24 - b * 8))
            }
            sum = (sum + tail) and 0xFFFFFFFFL
        }
        return sum.toInt()
    }

    private fun align4(size: Int): Int = (size + 3) and 3.inv()

    private fun padGlyfTo4(out: ByteArrayOutputStream) {
        val rem = out.size() and 3
        if (rem != 0) {
            out.write(ByteArray(4 - rem))
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeS16(out: ByteArrayOutputStream, value: Int) {
        out.write((value shr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readIntBE(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx)
                    }
                }
        }
        return uri.lastPathSegment
    }

    private fun readUriBytesLimited(context: Context, uri: Uri, limit: Long): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                readStreamLimited(input, limit)
            }
        }.onFailure {
            Log.e(TAG, "Failed to read font URI: $uri", it)
        }.getOrNull()
    }

    private fun readStreamLimited(input: InputStream, limit: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buf, 0, read)
        }
        return if (total > 0) out.toByteArray() else null
    }

    private fun writeUniqueFile(dir: File, desiredName: String, bytes: ByteArray): File {
        var target = File(dir, desiredName)
        var counter = 1
        while (target.exists()) {
            val dot = desiredName.lastIndexOf('.')
            val nextName = if (dot > 0) {
                "${desiredName.substring(0, dot)}_$counter${desiredName.substring(dot)}"
            } else {
                "${desiredName}_$counter"
            }
            target = File(dir, nextName)
            counter++
        }
        target.writeBytes(bytes)
        return target
    }

    private fun stripExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return cleaned.ifEmpty { "custom_font" }
    }

    private data class Woff2TableDirEntry(
        val tag: Int,
        val transformVersion: Int,
        val isTransformed: Boolean,
        val origLength: Int,
        val transformLength: Int
    )

    private data class Woff2CollectionFont(
        val flavor: Int,
        val tableIndices: IntArray
    )

    private class ByteCursor(
        private val data: ByteArray,
        var pos: Int = 0,
        private val end: Int = data.size
    ) {
        fun readU8(): Int {
            if (pos >= end) throw IOException("Unexpected EOF at $pos")
            return data[pos++].toInt() and 0xFF
        }

        fun readU16(): Int {
            val b0 = readU8()
            val b1 = readU8()
            return (b0 shl 8) or b1
        }

        fun readS16(): Int = readU16().toShort().toInt()

        fun readIntBE(): Int {
            val b0 = readU8(); val b1 = readU8(); val b2 = readU8(); val b3 = readU8()
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        fun readBytes(len: Int): ByteArray {
            if (len < 0 || pos + len > end) throw IOException("Unexpected EOF reading $len bytes")
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun read255UInt16(): Int {
            val code = readU8()
            return when (code) {
                253 -> readU16()
                254 -> 253 + readU8() * 2
                255 -> 253 + readU8()
                else -> code
            }
        }

        fun readUIntBase128(): Int {
            var accum = 0L
            for (i in 0 until 5) {
                val b = readU8()
                if (i == 0 && b == 0x80) throw IOException("Invalid UIntBase128 leading zero")
                if ((accum and 0xFE000000L) != 0L) throw IOException("UIntBase128 overflow")
                accum = (accum shl 7) or (b.toLong() and 0x7FL)
                if ((b and 0x80) == 0) return accum.toInt()
            }
            throw IOException("UIntBase128 exceeds 5 bytes")
        }
    }

    private val WOFF2_KNOWN_TAGS = intArrayOf(
        0x636D6170, 0x68656164, 0x68686561, 0x686D7478, 0x6D617870, 0x6E616D65, 0x4F532F32, 0x706F7374,
        0x63767420, 0x6670676D, 0x676C7966, 0x6C6F6361, 0x70726570, 0x43464620, 0x564F5247, 0x45424454,
        0x45424C43, 0x67617370, 0x68646D78, 0x6B65726E, 0x4C545348, 0x50434C54, 0x56444D58, 0x76686561,
        0x766D7478, 0x42415345, 0x47444546, 0x47504F53, 0x47535542, 0x45425343, 0x4A535446, 0x4D415448,
        0x43424454, 0x43424C43, 0x434F4C52, 0x4350414C, 0x53564720, 0x73626978, 0x61636E74, 0x61766172,
        0x62646174, 0x626C6F63, 0x62736C6E, 0x63766172, 0x66647363, 0x66656174, 0x666D7478, 0x66766172,
        0x67766172, 0x68737479, 0x6A757374, 0x6C636172, 0x6D6F7274, 0x6D6F7278, 0x6F706264, 0x70726F70,
        0x7472616B, 0x5A617066, 0x53696C66, 0x476C6174, 0x476C6F63, 0x46656174, 0x53696C6C
    )
}
