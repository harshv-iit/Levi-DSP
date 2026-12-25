/*
 * Copyright (c) 2026 BoomingMusicDSP Contributors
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

package com.mardous.booming.playback.dsp

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.json.Json

data class PeqPresetImportResult(
    val presetName: String,
    val preampDb: Float?,
    val bands: List<NativeDspPeqBand>,
    val warnings: List<String> = emptyList()
)

/**
 * Parses Parametric EQ presets from either:
 * 1. Equalizer APO / AutoEQ `.txt` (`Preamp: ... dB` and `Filter N: ON|OFF PK|LS|HS|LP|HP|NO|BP Fc ... Hz [Gain ... dB] [Q ...]`),
 *    matching PowerampMac's AutoEQParser.swift conventions.
 * 2. JSON array exports matching [NativeDspPeqBand].
 */
object NativeDspPeqPresetParser {

    const val MAX_BANDS = 32
    private const val DEFAULT_SHELF_Q = 0.70710677f

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(context: Context, uri: Uri): PeqPresetImportResult? {
        val rawName = getDisplayName(context, uri) ?: "Imported PEQ"
        val presetName = rawName
            .removeSuffix(".txt").removeSuffix(".TXT")
            .removeSuffix(".json").removeSuffix(".JSON")
            .trim()
            .ifEmpty { "Imported PEQ" }

        val text = context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader().readText()
        } ?: return null

        return parseContent(presetName, text)
    }

    fun parseContent(presetName: String, rawText: String): PeqPresetImportResult? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("[")) {
            return parseJsonArray(presetName, trimmed)
        }
        return parseEqualizerApoText(presetName, trimmed)
    }

    private fun parseJsonArray(presetName: String, jsonText: String): PeqPresetImportResult? {
        val decoded = runCatching {
            json.decodeFromString<List<NativeDspPeqBand>>(jsonText)
        }.getOrNull() ?: return null

        if (decoded.isEmpty()) return null
        val warnings = mutableListOf<String>()
        if (decoded.size > MAX_BANDS) {
            warnings.add("Trimmed to $MAX_BANDS bands (file contained ${decoded.size}).")
        }
        val sanitized = decoded.take(MAX_BANDS).mapIndexed { index, band ->
            band.copy(
                id = index + 1,
                freqHz = band.freqHz.coerceIn(10f, 24000f),
                gainDb = band.gainDb.coerceIn(-24f, 24f),
                q = band.q.coerceIn(0.1f, 20f),
                typeId = NativeDspFilterType.fromNativeId(band.typeId).nativeId,
                routingId = NativeDspChannelRouting.fromNativeId(band.routingId).nativeId
            )
        }
        return PeqPresetImportResult(
            presetName = presetName,
            preampDb = null,
            bands = sanitized,
            warnings = warnings
        )
    }

    private fun parseEqualizerApoText(presetName: String, text: String): PeqPresetImportResult? {
        var preampDb: Float? = null
        val bands = mutableListOf<NativeDspPeqBand>()
        val warnings = mutableListOf<String>()

        text.lineSequence().forEachIndexed { idx, rawLine ->
            val lineNumber = idx + 1
            val trimmed = rawLine.trim().replace('\u2212', '-')
            if (trimmed.isEmpty()) return@forEachIndexed
            if (trimmed.startsWith("#") || trimmed.startsWith(";") || trimmed.startsWith("//")) {
                return@forEachIndexed
            }

            val cleaned = trimmed
                .substringBefore("#")
                .substringBefore(";")
                .trim()
            if (cleaned.isEmpty()) return@forEachIndexed

            val lower = cleaned.lowercase()
            if (lower.startsWith("preamp:")) {
                val parsed = parsePreampLine(cleaned)
                if (parsed != null) {
                    preampDb = parsed.coerceIn(-24f, 12f)
                } else {
                    warnings.add("Line $lineNumber: Could not parse Preamp.")
                }
                return@forEachIndexed
            }

            if (lower.startsWith("filter")) {
                val parsedBand = parseFilterLine(cleaned, id = bands.size + 1)
                if (parsedBand == null) {
                    warnings.add("Line $lineNumber: Could not parse filter.")
                    return@forEachIndexed
                }
                if (bands.size >= MAX_BANDS) {
                    warnings.add("Line $lineNumber: Exceeded $MAX_BANDS-band limit; remaining ignored.")
                    return@forEachIndexed
                }
                bands.add(parsedBand)
                return@forEachIndexed
            }

            if (lower.startsWith("graphiceq")) {
                warnings.add("GraphicEQ format detected — import ParametricEQ .txt or JSON.")
            }
        }

        if (bands.isEmpty()) return null
        return PeqPresetImportResult(
            presetName = presetName,
            preampDb = preampDb,
            bands = bands,
            warnings = warnings
        )
    }

    private fun parsePreampLine(line: String): Float? {
        val rhs = line.substringAfter(":", "").trim()
        val firstToken = rhs.split(Regex("\\s+")).firstOrNull() ?: return null
        return firstToken.replace("dB", "", ignoreCase = true).trim().toFloatOrNull()
            ?.takeIf { it.isFinite() }
    }

    private fun parseFilterLine(line: String, id: Int): NativeDspPeqBand? {
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return null
        val prefix = line.substring(0, colonIdx).trim().lowercase()
        if (!prefix.startsWith("filter")) return null

        val tokens = line.substring(colonIdx + 1)
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.size < 4) return null

        val enabled = when (tokens[0].uppercase()) {
            "ON" -> true
            "OFF" -> false
            else -> return null
        }

        val filterType = mapFilterType(tokens[1].uppercase()) ?: return null

        var freqHz: Float? = null
        var gainDb: Float? = null
        var qFactor: Float? = null

        var i = 2
        while (i < tokens.size) {
            when (tokens[i].uppercase()) {
                "FC" -> {
                    if (i + 1 >= tokens.size) return null
                    freqHz = parseNumericToken(tokens[i + 1], "HZ") ?: return null
                    i += 2
                    if (i < tokens.size && tokens[i].equals("HZ", ignoreCase = true)) i += 1
                }

                "GAIN" -> {
                    if (i + 1 >= tokens.size) return null
                    gainDb = parseNumericToken(tokens[i + 1], "DB") ?: return null
                    i += 2
                    if (i < tokens.size && tokens[i].equals("DB", ignoreCase = true)) i += 1
                }

                "Q" -> {
                    if (i + 1 >= tokens.size) return null
                    qFactor = parseNumericToken(tokens[i + 1], "") ?: return null
                    i += 2
                }

                else -> i += 1
            }
        }

        val resolvedFreq = freqHz?.takeIf { it > 0f } ?: return null
        val supportsGain = filterType == NativeDspFilterType.PEAKING ||
            filterType == NativeDspFilterType.LOW_SHELF ||
            filterType == NativeDspFilterType.HIGH_SHELF
        val resolvedGain = gainDb ?: if (supportsGain) return null else 0f
        val resolvedQ = qFactor?.takeIf { it > 0f } ?: DEFAULT_SHELF_Q

        return NativeDspPeqBand(
            id = id,
            enabled = enabled,
            freqHz = resolvedFreq.coerceIn(10f, 24000f),
            gainDb = resolvedGain.coerceIn(-24f, 24f),
            q = resolvedQ.coerceIn(0.1f, 20f),
            typeId = filterType.nativeId,
            routingId = NativeDspChannelRouting.STEREO.nativeId
        )
    }

    private fun mapFilterType(token: String): NativeDspFilterType? = when (token) {
        "PK", "PEQ" -> NativeDspFilterType.PEAKING
        "LS", "LSC" -> NativeDspFilterType.LOW_SHELF
        "HS", "HSC" -> NativeDspFilterType.HIGH_SHELF
        "LP", "LPQ" -> NativeDspFilterType.LOW_PASS
        "HP", "HPQ" -> NativeDspFilterType.HIGH_PASS
        "NO" -> NativeDspFilterType.NOTCH
        "BP" -> NativeDspFilterType.BAND_PASS
        else -> null
    }

    private fun parseNumericToken(raw: String, unit: String): Float? {
        var cleaned = raw.replace('\u2212', '-')
        if (unit.isNotEmpty()) {
            cleaned = cleaned.replace(unit, "", ignoreCase = true)
        }
        return cleaned.trim().toFloatOrNull()?.takeIf { it.isFinite() }
    }

    private fun getDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx)
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
