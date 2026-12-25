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

package com.mardous.booming.data.local.lyrics

import android.content.Context
import androidx.core.content.edit
import com.mardous.booming.data.model.Song
import org.json.JSONObject

/**
 * Lightweight JSON-backed per-track lyrics sync offset store.
 * Avoids any Room schema migration and works uniformly across embedded,
 * sidecar (.lrc/.srt/.ttml), and downloaded synced lyrics.
 *
 * Sign convention:
 * - `+100 ms` delays lyrics that appear too early (effective timestamp = raw + offset).
 * - `-100 ms` advances lyrics that appear too late (effective timestamp = raw - offset).
 */
class LyricsSyncOffsetStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var cache: MutableMap<String, Long>? = null

    @Synchronized
    private fun ensureLoaded(): MutableMap<String, Long> {
        cache?.let { return it }
        val map = mutableMapOf<String, Long>()
        val raw = prefs.getString(KEY_OFFSETS_JSON, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optLong(key, 0L).coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
                    if (value != 0L) {
                        map[key] = value
                    }
                }
            }
        }
        cache = map
        return map
    }

    @Synchronized
    fun getOffset(song: Song): Long {
        if (song == Song.emptySong) return 0L
        val key = keyFor(song) ?: return 0L
        return ensureLoaded()[key] ?: 0L
    }

    @Synchronized
    fun setOffset(songKey: String, offsetMs: Long): Long {
        val clamped = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        val map = ensureLoaded()
        if (clamped == 0L) {
            map.remove(songKey)
        } else {
            map[songKey] = clamped
        }
        persistLocked(map)
        return clamped
    }

    private fun persistLocked(map: Map<String, Long>) {
        val obj = JSONObject()
        for ((k, v) in map) {
            if (v != 0L) obj.put(k, v)
        }
        prefs.edit {
            putString(KEY_OFFSETS_JSON, obj.toString())
        }
    }

    companion object {
        private const val PREFS_NAME = "lyrics_sync_offsets"
        private const val KEY_OFFSETS_JSON = "offsets_json"

        const val STEP_MS = 100L
        const val MIN_OFFSET_MS = -10_000L
        const val MAX_OFFSET_MS = 10_000L

        fun keyFor(song: Song): String? = when {
            song == Song.emptySong -> null
            song.id > 0L -> song.id.toString()
            song.data.isNotBlank() -> song.data
            else -> null
        }

        fun clamp(offsetMs: Long): Long = offsetMs.coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)

        fun formatOffsetMs(offsetMs: Long): String = when {
            offsetMs > 0L -> "+$offsetMs ms"
            offsetMs < 0L -> "$offsetMs ms"
            else -> "0 ms"
        }
    }
}
