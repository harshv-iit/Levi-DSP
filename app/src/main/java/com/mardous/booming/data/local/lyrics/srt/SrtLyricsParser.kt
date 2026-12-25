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

package com.mardous.booming.data.local.lyrics.srt

import com.mardous.booming.data.local.lyrics.LyricsInfo
import com.mardous.booming.data.local.lyrics.LyricsParser
import com.mardous.booming.data.model.lyrics.SyncedLyrics
import java.io.Reader

/**
 * Lightweight parser for SubRip (.srt) sidecar subtitle/lyrics files.
 */
class SrtLyricsParser : LyricsParser {

    override fun getInfo(lyrics: String): LyricsInfo {
        if (lyrics.isBlank()) return LyricsInfo.Invalid
        var hasCue = false
        for (line in lyrics.lineSequence()) {
            if (TIMECODE_LINE_REGEX.matches(line.trim())) {
                hasCue = true
                break
            }
        }
        return if (hasCue) LyricsInfo.Valid(actuallySynced = true) else LyricsInfo.Invalid
    }

    override fun parseAsPlain(reader: Reader): String? {
        val text = reader.use { it.readText() }
        val lines = mutableListOf<String>()
        for (block in text.split(BLOCK_SPLIT_REGEX)) {
            val blockLines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (blockLines.isEmpty()) continue
            val timeIdx = blockLines.indexOfFirst { TIMECODE_LINE_REGEX.matches(it) }
            if (timeIdx == -1) continue
            val cueText = blockLines.drop(timeIdx + 1)
                .joinToString("\n") { HTML_TAG_REGEX.replace(it, "").trim() }
                .trim()
            if (cueText.isNotEmpty()) lines.add(cueText)
        }
        return lines.joinToString("\n").trim().ifEmpty { null }
    }

    override fun parse(
        reader: Reader,
        trackLength: Long,
        userOffset: Long,
        ignoreBlankLines: Boolean
    ): SyncedLyrics? {
        val text = reader.use { it.readText() }
        if (text.isBlank()) return null

        val parsedLines = mutableListOf<SyncedLyrics.Line>()
        for (block in text.split(BLOCK_SPLIT_REGEX)) {
            val blockLines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (blockLines.isEmpty()) continue
            val timeIdx = blockLines.indexOfFirst { TIMECODE_LINE_REGEX.matches(it) }
            if (timeIdx == -1) continue
            val match = TIMECODE_LINE_REGEX.matchEntire(blockLines[timeIdx]) ?: continue
            val startMs = parseTimeMs(
                match.groupValues[1],
                match.groupValues[2],
                match.groupValues[3],
                match.groupValues[4]
            )
            val endMs = parseTimeMs(
                match.groupValues[5],
                match.groupValues[6],
                match.groupValues[7],
                match.groupValues[8]
            )
            if (startMs < 0 || endMs < startMs) continue

            val cueText = blockLines.drop(timeIdx + 1)
                .joinToString("\n") { HTML_TAG_REGEX.replace(it, "").trim() }
                .trim()
            if (cueText.isEmpty() && ignoreBlankLines) continue

            parsedLines.add(
                SyncedLyrics.Line(
                    start = startMs,
                    end = endMs,
                    duration = (endMs - startMs).coerceAtLeast(0L),
                    content = if (cueText.isEmpty()) {
                        SyncedLyrics.EmptyContent
                    } else {
                        SyncedLyrics.TextContent(
                            content = cueText,
                            backgroundContent = null,
                            rawContent = cueText,
                            syllables = emptyList()
                        )
                    },
                    transliteration = null,
                    translation = null,
                    actor = null
                )
            )
        }

        if (parsedLines.isEmpty()) return null
        val sorted = parsedLines.sortedBy { it.start }.toMutableList()
        if (sorted.first().start > SyncedLyrics.MIN_OFFSET_TIME) {
            sorted.add(
                0,
                SyncedLyrics.Line(
                    start = 0L,
                    end = sorted.first().start,
                    content = SyncedLyrics.EmptyContent,
                    transliteration = null,
                    translation = null,
                    actor = null
                )
            )
        }
        return SyncedLyrics(lines = sorted, offset = userOffset)
    }

    private fun parseTimeMs(hours: String, minutes: String, seconds: String, millis: String): Long {
        val h = hours.toLongOrNull() ?: return -1L
        val m = minutes.toLongOrNull() ?: return -1L
        val s = seconds.toLongOrNull() ?: return -1L
        val ms = millis.padEnd(3, '0').take(3).toLongOrNull() ?: return -1L
        return h * 3_600_000L + m * 60_000L + s * 1_000L + ms
    }

    companion object {
        private val BLOCK_SPLIT_REGEX = Regex("\\r?\\n\\s*\\r?\\n")
        private val TIMECODE_LINE_REGEX = Regex(
            "^(\\d{1,3}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,3}):(\\d{2}):(\\d{2})[,.](\\d{1,3})(?:\\s+.*)?$"
        )
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
    }
}
