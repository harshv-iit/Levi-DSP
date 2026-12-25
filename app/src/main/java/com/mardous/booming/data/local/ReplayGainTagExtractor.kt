/*
 * Copyright (c) 2024 Christians Martínez Alvarado
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.mardous.booming.data.local

import android.content.ContentResolver
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import com.mardous.booming.data.model.Song
import com.mardous.booming.data.model.replaygain.ReplayGain
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale

object ReplayGainTagExtractor : KoinComponent {

    private const val TAG = "ReplayGainTagExtractor"

    private val cache = LruCache<String, ReplayGain>(128)

    private const val TAG_TRACK_GAIN = "REPLAYGAIN_TRACK_GAIN"
    private const val TAG_ALBUM_GAIN = "REPLAYGAIN_ALBUM_GAIN"
    private const val TAG_TRACK_PEAK = "REPLAYGAIN_TRACK_PEAK"
    private const val TAG_ALBUM_PEAK = "REPLAYGAIN_ALBUM_PEAK"
    private const val TAG_REF_LOUDNESS = "REPLAYGAIN_REFERENCE_LOUDNESS"

    private const val ITUNES_PREFIX = "----:COM.APPLE.ITUNES:"
    private const val OPUS_TRACK_GAIN = "R128_TRACK_GAIN"
    private const val OPUS_ALBUM_GAIN = "R128_ALBUM_GAIN"

    private const val MAX_ID3_SCAN_BYTES = 16 * 1024 * 1024 // 16 MB safety cap for embedded art headers
    private const val MAX_APE_SCAN_BYTES = 256 * 1024 // 256 KB safety cap for APEv2 tags
    private const val ID3V1_FOOTER_SIZE = 128

    private val NUMBER_PATTERN = Regex("[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)")

    fun getReplayGain(song: Song): ReplayGain {
        if (song == Song.emptySong) {
            return ReplayGain.Empty
        }
        return getReplayGain(song.uri, song.data.takeIf { it.isNotEmpty() })
    }

    fun getReplayGain(uri: Uri, knownPath: String? = null): ReplayGain {
        val key = cacheKey(uri)
        cache.get(key)?.let { return it }

        val metadataReader = MetadataReader(uri)
        val rawTags = metadataReader.all()
        var parsedMap = extractFromTagMap(rawTags)
        var readSucceeded = metadataReader.hasMetadata

        // Fallback binary parser for MP3/ID3v2 (TXXX encodings, RVA2) and APEv2 footers
        // (covers rsgain/loudgain/MP3Gain/foobar2000 tags and Unicode paths on API 27).
        if (!hasAnyGainOrPeak(parsedMap)) {
            val filePath = knownPath ?: resolveFilePath(uri)
            if (!filePath.isNullOrEmpty()) {
                val file = File(filePath)
                if (file.isFile && file.canRead()) {
                    readSucceeded = true
                    val binaryMap = parseId3v2AndApeFallback(file)
                    if (binaryMap.isNotEmpty()) {
                        parsedMap = parsedMap + binaryMap
                    }
                }
            }
        }

        val gainValues = ReplayGain(
            albumGain = parsedMap[TAG_ALBUM_GAIN] ?: 0f,
            trackGain = parsedMap[TAG_TRACK_GAIN] ?: 0f,
            albumPeak = parsedMap[TAG_ALBUM_PEAK] ?: 1f,
            trackPeak = parsedMap[TAG_TRACK_PEAK] ?: 1f
        )

        // Never permanently latch a transient read failure as +0.00 dB.
        if (readSucceeded) {
            cache.put(key, gainValues)
        }
        return gainValues
    }

    /** Cache-only, unlike [getReplayGain]. Safe on the audio thread. */
    fun peek(uri: Uri): ReplayGain? = cache.get(cacheKey(uri))

    fun removeFromCache(uri: Uri) {
        cache.remove(cacheKey(uri))
    }

    fun clearCache() {
        cache.evictAll()
    }

    private fun cacheKey(uri: Uri): String = uri.toString()

    private fun hasAnyGainOrPeak(map: Map<String, Float>): Boolean {
        return map.containsKey(TAG_TRACK_GAIN) ||
            map.containsKey(TAG_ALBUM_GAIN) ||
            map.containsKey(TAG_TRACK_PEAK) ||
            map.containsKey(TAG_ALBUM_PEAK)
    }

    private fun resolveFilePath(uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            return uri.path
        }
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            return runCatching {
                get<ContentResolver>().query(
                    uri,
                    arrayOf(MediaStore.Audio.Media.DATA),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                        if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                    } else null
                }
            }.getOrNull()
        }
        return null
    }

    internal fun extractFromTagMap(tags: Map<String, Array<String>>): Map<String, Float> {
        if (tags.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, Float>()
        // Normalize all keys case-insensitively with null trimming.
        val normalized = HashMap<String, String>(tags.size * 2)
        for ((rawKey, values) in tags) {
            val cleanKey = rawKey.trim().trimEnd('\u0000').uppercase(Locale.ROOT)
            val cleanValue = values.firstOrNull { it.isNotBlank() }?.trim()?.trimEnd('\u0000') ?: continue
            if (cleanKey.isNotEmpty() && cleanValue.isNotEmpty()) {
                normalized.putIfAbsent(cleanKey, cleanValue)
            }
        }

        fun pickGain(vararg keys: String): Float? {
            for (k in keys) {
                normalized[k]?.let { return parseGainDb(it) }
            }
            return null
        }

        fun pickPeak(vararg keys: String): Float? {
            for (k in keys) {
                normalized[k]?.let { return parsePeak(it) }
            }
            return null
        }

        // Standard ReplayGain + iTunes + rsgain/loudgain short variants.
        pickGain(TAG_TRACK_GAIN, "${ITUNES_PREFIX}$TAG_TRACK_GAIN", "TRACK_GAIN", "RG_TRACK_GAIN")
            ?.let { result[TAG_TRACK_GAIN] = it }
        pickGain(TAG_ALBUM_GAIN, "${ITUNES_PREFIX}$TAG_ALBUM_GAIN", "ALBUM_GAIN", "RG_ALBUM_GAIN")
            ?.let { result[TAG_ALBUM_GAIN] = it }
        pickPeak(TAG_TRACK_PEAK, "${ITUNES_PREFIX}$TAG_TRACK_PEAK", "TRACK_PEAK", "RG_TRACK_PEAK")
            ?.let { result[TAG_TRACK_PEAK] = it }
        pickPeak(TAG_ALBUM_PEAK, "${ITUNES_PREFIX}$TAG_ALBUM_PEAK", "ALBUM_PEAK", "RG_ALBUM_PEAK")
            ?.let { result[TAG_ALBUM_PEAK] = it }

        // Opus EBU R128 Q7.8 fixed-point tags (+5 dB shift from -23 LUFS to -18 LUFS ReplayGain target).
        normalized[OPUS_TRACK_GAIN]?.let { convertR128ToDb(it) }?.let { result[TAG_TRACK_GAIN] = it }
        normalized[OPUS_ALBUM_GAIN]?.let { convertR128ToDb(it) }?.let { result[TAG_ALBUM_GAIN] = it }

        // Track reference loudness if present (informational; standard RG2 target is -18 LUFS / 89 dB SPL).
        normalized[TAG_REF_LOUDNESS]?.let { parseGainDb(it) }?.let { result[TAG_REF_LOUDNESS] = it }

        return result
    }

    private fun convertR128ToDb(value: String?): Float? {
        val raw = value?.trim()?.trimEnd('\u0000')?.toIntOrNull() ?: return null
        return (raw / 256f) + 5f
    }

    private fun parseGainDb(raw: String): Float? {
        val cleaned = raw
            .replace("\u0000", "")
            .trim()
            .replace(',', '.')
            .replace("dB", "", ignoreCase = true)
            .trim()
        val match = NUMBER_PATTERN.find(cleaned) ?: return null
        val value = match.value.toFloatOrNull() ?: return null
        return if (value.isFinite()) value else null
    }

    private fun parsePeak(raw: String): Float? {
        val cleaned = raw
            .replace("\u0000", "")
            .trim()
            .replace(',', '.')
        val match = NUMBER_PATTERN.find(cleaned) ?: return null
        val value = match.value.toFloatOrNull() ?: return null
        return if (value.isFinite() && value > 0f) value else null
    }

    private fun parseId3v2AndApeFallback(file: File): Map<String, Float> {
        val result = mutableMapOf<String, Float>()
        try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen >= 10) {
                    val header = ByteArray(10)
                    raf.seek(0L)
                    raf.readFully(header)
                    if (header[0] == 'I'.code.toByte() &&
                        header[1] == 'D'.code.toByte() &&
                        header[2] == '3'.code.toByte()
                    ) {
                        val major = header[3].toInt() and 0xFF
                        val flags = header[5].toInt() and 0xFF
                        val tagSize = readSynchsafeInt(header, 6)
                        if (major in 3..4 && tagSize > 0 && tagSize <= MAX_ID3_SCAN_BYTES && 10L + tagSize <= fileLen) {
                            val tagBytes = ByteArray(tagSize)
                            raf.readFully(tagBytes)
                            val id3Result = parseId3v2Frames(tagBytes, major, flags)
                            result.putAll(id3Result)
                        }
                    }
                }

                // APEv2 footer fallback (MP3Gain / foobar2000) when track/album gain still missing.
                if (!result.containsKey(TAG_TRACK_GAIN) && !result.containsKey(TAG_ALBUM_GAIN)) {
                    val apeResult = parseApeV2Footer(raf, fileLen)
                    for ((k, v) in apeResult) {
                        result.putIfAbsent(k, v)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Binary RG fallback failed for ${file.name}: ${t.message}")
        }
        return result
    }

    private fun parseId3v2Frames(rawData: ByteArray, majorVersion: Int, headerFlags: Int): Map<String, Float> {
        val data = if ((headerFlags and 0x80) != 0 && majorVersion == 3) {
            deunsynchronise(rawData)
        } else {
            rawData
        }

        var pos = 0
        // Skip ID3v2 extended header if present (bit 6).
        if ((headerFlags and 0x40) != 0 && data.size >= 4) {
            val extSize = if (majorVersion == 4) readSynchsafeInt(data, 0) else readBigEndianInt(data, 0) + 4
            if (extSize in 4..data.size) {
                pos = extSize
            }
        }

        val textTags = mutableMapOf<String, Array<String>>()
        val rva2Tags = mutableMapOf<String, Float>()

        while (pos + 10 <= data.size) {
            val id0 = data[pos].toInt() and 0xFF
            if (id0 == 0) break // Padding reached.

            val frameId = String(data, pos, 4, StandardCharsets.ISO_8859_1)
            val rawFrameSize = if (majorVersion == 4) {
                readSynchsafeInt(data, pos + 4)
            } else {
                readBigEndianInt(data, pos + 4)
            }
            val frameFlagsLo = data[pos + 9].toInt() and 0xFF
            pos += 10

            if (rawFrameSize <= 0 || pos + rawFrameSize > data.size) break

            val frameBytes = if (majorVersion == 4 && (frameFlagsLo and 0x02) != 0) {
                deunsynchronise(data.copyOfRange(pos, pos + rawFrameSize))
            } else {
                data.copyOfRange(pos, pos + rawFrameSize)
            }
            pos += rawFrameSize

            when (frameId) {
                "TXXX" -> {
                    val parsed = parseTxxxFrame(frameBytes)
                    if (parsed != null) {
                        val (desc, value) = parsed
                        if (desc.isNotEmpty() && value.isNotEmpty()) {
                            textTags[desc.uppercase(Locale.ROOT)] = arrayOf(value)
                        }
                    }
                }

                "RVA2" -> {
                    val rva2 = parseRva2Frame(frameBytes)
                    if (rva2 != null) {
                        val (ident, gainDb) = rva2
                        when {
                            ident.contains("album", ignoreCase = true) -> rva2Tags.putIfAbsent(TAG_ALBUM_GAIN, gainDb)
                            ident.contains("track", ignoreCase = true) || ident.isEmpty() ->
                                rva2Tags.putIfAbsent(TAG_TRACK_GAIN, gainDb)
                        }
                    }
                }
            }
        }

        val combined = extractFromTagMap(textTags).toMutableMap()
        for ((k, v) in rva2Tags) {
            combined.putIfAbsent(k, v)
        }
        return combined
    }

    private fun parseTxxxFrame(payload: ByteArray): Pair<String, String>? {
        if (payload.size < 2) return null
        val encoding = payload[0].toInt() and 0xFF
        val body = payload.copyOfRange(1, payload.size)

        val (charset, nullWidth) = when (encoding) {
            0 -> StandardCharsets.ISO_8859_1 to 1
            1 -> Charsets.UTF_16 to 2
            2 -> StandardCharsets.UTF_16BE to 2
            3 -> StandardCharsets.UTF_8 to 1
            else -> StandardCharsets.ISO_8859_1 to 1
        }

        val splitIndex = findNullTerminator(body, nullWidth)
        if (splitIndex < 0) return null

        val descBytes = body.copyOfRange(0, splitIndex)
        val valStart = splitIndex + nullWidth
        if (valStart > body.size) return null
        val valBytes = body.copyOfRange(valStart, body.size)

        val desc = decodeId3String(descBytes, encoding, charset).trim().trimEnd('\u0000')
        val value = decodeId3String(valBytes, encoding, charset).trim().trimEnd('\u0000')
        return desc to value
    }

    private fun decodeId3String(bytes: ByteArray, encoding: Int, defaultCharset: Charset): String {
        if (bytes.isEmpty()) return ""
        val raw = if (encoding == 1 && bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            when {
                b0 == 0xFF && b1 == 0xFE -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
                b0 == 0xFE && b1 == 0xFF -> String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
                else -> String(bytes, StandardCharsets.UTF_16LE)
            }
        } else {
            String(bytes, defaultCharset)
        }
        return raw.replace("\uFEFF", "").substringBefore('\u0000')
    }

    private fun findNullTerminator(bytes: ByteArray, width: Int): Int {
        if (width == 1) {
            for (i in bytes.indices) {
                if (bytes[i] == 0.toByte()) return i
            }
            return -1
        }
        var i = 0
        while (i + 1 < bytes.size) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) return i
            i += 2
        }
        return -1
    }

    private fun parseRva2Frame(payload: ByteArray): Pair<String, Float>? {
        val nulIdx = findNullTerminator(payload, 1)
        if (nulIdx < 0) return null
        val ident = String(payload, 0, nulIdx, StandardCharsets.ISO_8859_1).trim()
        var pos = nulIdx + 1
        var masterGain: Float? = null
        var firstGain: Float? = null
        while (pos + 4 <= payload.size) {
            val channelType = payload[pos].toInt() and 0xFF
            val adjSigned16 = ((payload[pos + 1].toInt() shl 8) or (payload[pos + 2].toInt() and 0xFF)).toShort()
            val gainDb = adjSigned16 / 512.0f
            val peakBits = payload[pos + 3].toInt() and 0xFF
            val peakBytes = (peakBits + 7) / 8
            if (firstGain == null) firstGain = gainDb
            if (channelType == 1) { // Master volume
                masterGain = gainDb
                break
            }
            pos += 4 + peakBytes
        }
        val finalGain = masterGain ?: firstGain ?: return null
        return ident to finalGain
    }

    private fun parseApeV2Footer(raf: RandomAccessFile, fileLen: Long): Map<String, Float> {
        if (fileLen < 32) return emptyMap()
        val footerOffsets = listOfNotNull(
            fileLen - 32L,
            if (fileLen >= 32L + ID3V1_FOOTER_SIZE) fileLen - 32L - ID3V1_FOOTER_SIZE else null
        )

        val footer = ByteArray(32)
        for (footerOffset in footerOffsets) {
            raf.seek(footerOffset)
            raf.readFully(footer)
            if (String(footer, 0, 8, StandardCharsets.ISO_8859_1) != "APETAGEX") continue
            val tagSize = readLittleEndianInt(footer, 12) // includes footer (32 bytes), excludes header
            val itemCount = readLittleEndianInt(footer, 16)
            if (tagSize <= 32 || tagSize > MAX_APE_SCAN_BYTES || itemCount <= 0 || itemCount > 512) continue
            val itemsSize = tagSize - 32
            val itemsStart = footerOffset - itemsSize
            if (itemsStart < 0L) continue

            val itemsBytes = ByteArray(itemsSize)
            raf.seek(itemsStart)
            raf.readFully(itemsBytes)

            val tags = mutableMapOf<String, Array<String>>()
            var pos = 0
            for (i in 0 until itemCount) {
                if (pos + 8 > itemsBytes.size) break
                val valueLen = readLittleEndianInt(itemsBytes, pos)
                val flags = readLittleEndianInt(itemsBytes, pos + 4)
                pos += 8
                val keyEnd = findNullFrom(itemsBytes, pos)
                if (keyEnd < 0) break
                val key = String(itemsBytes, pos, keyEnd - pos, StandardCharsets.ISO_8859_1).trim()
                pos = keyEnd + 1
                if (valueLen < 0 || pos + valueLen > itemsBytes.size) break
                val itemType = (flags shr 1) and 0x03
                if (itemType == 0) { // UTF-8 text item
                    val value = String(itemsBytes, pos, valueLen, StandardCharsets.UTF_8)
                        .substringBefore('\u0000')
                        .trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        tags[key.uppercase(Locale.ROOT)] = arrayOf(value)
                    }
                }
                pos += valueLen
            }
            return extractFromTagMap(tags)
        }
        return emptyMap()
    }

    private fun findNullFrom(bytes: ByteArray, start: Int): Int {
        for (i in start until bytes.size) {
            if (bytes[i] == 0.toByte()) return i
        }
        return -1
    }

    private fun deunsynchronise(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        var i = 0
        while (i < input.size) {
            val b = input[i]
            out.write(b.toInt() and 0xFF)
            if (b == 0xFF.toByte() && i + 1 < input.size && input[i + 1] == 0x00.toByte()) {
                i += 2
            } else {
                i += 1
            }
        }
        return out.toByteArray()
    }

    private fun readSynchsafeInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun readBigEndianInt(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }
}
