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

package com.mardous.booming.util

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.widget.TextView
import androidx.core.view.isGone
import androidx.core.view.isVisible
import com.kyant.taglib.TagLib
import com.mardous.booming.R
import com.mardous.booming.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import java.io.File
import java.util.Locale

data class AudioFormatBadge(
    val fullLabel: String,
    val codecLabel: String,
    val isLossless: Boolean
) {
    fun label(compact: Boolean): String = if (compact) codecLabel else fullLabel
}

/**
 * Thread-safe, non-blocking audio format pill resolver with an in-memory [LruCache]
 * and a bounded background probe dispatcher (max 2 concurrent readers) so fast
 * scrolling across large libraries (~3,800+ tracks on API 27 devices) stays smooth.
 */
object AudioFormatBadgeResolver {

    private data class CacheKey(
        val songId: Long,
        val rawDateModified: Long,
        val path: String
    )

    private const val CACHE_SIZE = 1024
    private const val MAX_CONCURRENT_PROBES = 2

    private val losslessExtensions = setOf("flac", "wav", "wave", "ape", "wv", "dsf", "dff", "dsd", "aiff", "aif")
    private val cache = LruCache<CacheKey, AudioFormatBadge>(CACHE_SIZE)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val probeDispatcher = Dispatchers.IO.limitedParallelism(MAX_CONCURRENT_PROBES)
    private val scope = CoroutineScope(SupervisorJob() + probeDispatcher)

    private fun keyFor(song: Song): CacheKey = CacheKey(
        songId = song.id,
        rawDateModified = song.rawDateModified,
        path = song.data
    )

    /**
     * Pure formatting helper kept free of Android dependencies for easy host verification.
     */
    fun formatBadge(codec: String, bitrateKbps: Int, isLossless: Boolean): AudioFormatBadge? {
        val normalizedCodec = normalizeCodec(codec) ?: return null
        val lossless = isLossless || normalizedCodec in LOSSLESS_CODECS
        val full = if (lossless || bitrateKbps <= 0) {
            normalizedCodec
        } else {
            "$normalizedCodec $bitrateKbps"
        }
        return AudioFormatBadge(
            fullLabel = full,
            codecLabel = normalizedCodec,
            isLossless = lossless
        )
    }

    private fun normalizeCodec(raw: String?): String? {
        val clean = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return null
        return when (clean) {
            "WAVE" -> "WAV"
            "DSF", "DFF", "DSDIFF" -> "DSD"
            "AIF" -> "AIFF"
            "OGA" -> "OGG"
            "MP4" -> "M4A"
            "WV", "WAVPACK" -> "WV"
            "FLAC", "ALAC", "WAV", "APE", "DSD", "AIFF",
            "OPUS", "MP3", "AAC", "OGG", "M4A", "WMA", "AMR", "AC3", "EAC3" -> clean
            else -> clean.take(6)
        }
    }

    private fun immediateLosslessBadge(path: String): AudioFormatBadge? {
        val ext = extensionOf(path) ?: return null
        return when (ext) {
            "flac" -> formatBadge("FLAC", 0, true)
            "wav", "wave" -> formatBadge("WAV", 0, true)
            "ape" -> formatBadge("APE", 0, true)
            "wv" -> formatBadge("WV", 0, true)
            "dsf", "dff", "dsd" -> formatBadge("DSD", 0, true)
            "aiff", "aif" -> formatBadge("AIFF", 0, true)
            else -> null
        }
    }

    private fun extensionOf(path: String): String? {
        val dot = path.lastIndexOf('.')
        if (dot < 0 || dot >= path.lastIndex) return null
        return path.substring(dot + 1).lowercase(Locale.ROOT)
    }

    /**
     * Cancels any pending probe attached to [badgeView] and binds the resolved format pill
     * safely across ViewHolder recycling.
     */
    fun bind(badgeView: TextView?, song: Song?, compact: Boolean = false) {
        if (badgeView == null) return
        clear(badgeView)
        if (song == null || song == Song.emptySong || song.data.isBlank()) return

        // Zero-I/O fast path for unambiguous lossless extensions.
        val instant = immediateLosslessBadge(song.data)
        if (instant != null) {
            applyBadge(badgeView, instant, compact)
            return
        }

        val key = keyFor(song)
        val cached = cache.get(key)
        if (cached != null) {
            applyBadge(badgeView, cached, compact)
            return
        }

        badgeView.tag = key
        val appContext = badgeView.context.applicationContext
        val job = scope.launch {
            val resolved = probe(appContext, song)
            if (resolved != null) {
                cache.put(key, resolved)
            }
            withContext(Dispatchers.Main.immediate) {
                if (badgeView.tag == key) {
                    if (resolved != null) {
                        applyBadge(badgeView, resolved, compact)
                    } else {
                        badgeView.isGone = true
                    }
                }
            }
        }
        badgeView.setTag(R.id.format_badge_job_tag, job)
    }

    fun clear(badgeView: TextView?) {
        if (badgeView == null) return
        (badgeView.getTag(R.id.format_badge_job_tag) as? Job)?.cancel()
        badgeView.setTag(R.id.format_badge_job_tag, null)
        badgeView.tag = null
        badgeView.text = null
        badgeView.isGone = true
    }

    private fun applyBadge(badgeView: TextView, badge: AudioFormatBadge, compact: Boolean) {
        badgeView.text = badge.label(compact)
        badgeView.isVisible = true
    }

    private fun probe(context: Context, song: Song): AudioFormatBadge? {
        val ext = extensionOf(song.data)
        if (ext != null && ext in losslessExtensions) {
            return immediateLosslessBadge(song.data)
        }

        var codec: String = when (ext) {
            "opus" -> "OPUS"
            "mp3" -> "MP3"
            "ogg", "oga" -> "OGG"
            "aac" -> "AAC"
            "m4a", "mp4" -> "M4A"
            "wma" -> "WMA"
            else -> ext?.uppercase(Locale.ROOT) ?: return null
        }
        var isLossless = false

        // Distinguish ALAC vs AAC inside M4A/MP4 containers when cheaply detectable.
        if (ext == "m4a" || ext == "mp4") {
            val containerInfo = detectMp4Codec(context, song)
            if (containerInfo.first != null) {
                codec = containerInfo.first!!
            }
            isLossless = containerInfo.second
            if (isLossless) {
                return formatBadge(codec, 0, true)
            }
        }

        val bitrateKbps = readAccurateBitrateKbps(context, song)
        return formatBadge(codec, bitrateKbps, isLossless)
    }

    private fun detectMp4Codec(context: Context, song: Song): Pair<String?, Boolean> {
        val extractor = MediaExtractor()
        try {
            if (song.id > 0) {
                extractor.setDataSource(context, song.uri, null)
            } else {
                extractor.setDataSource(song.data)
            }
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.ROOT) ?: continue
                if (mime.contains("alac")) return "ALAC" to true
                if (mime.contains("mp4a") || mime.contains("aac")) return "AAC" to false
            }
        } catch (_: Throwable) {
            // Fall through to jaudiotagger header check on older devices / uncommon containers.
        } finally {
            runCatching { extractor.release() }
        }

        return runCatching {
            val file = File(song.data)
            if (!file.exists()) return@runCatching null to false
            val header = AudioFileIO.read(file)?.audioHeader ?: return@runCatching null to false
            val enc = (header.encodingType ?: "").lowercase(Locale.ROOT)
            val fmt = (header.format ?: "").lowercase(Locale.ROOT)
            when {
                header.isLossless || enc.contains("alac") || fmt.contains("alac") -> "ALAC" to true
                enc.contains("aac") || fmt.contains("aac") -> "AAC" to false
                else -> "M4A" to false
            }
        }.getOrDefault(null to false)
    }

    private fun readAccurateBitrateKbps(context: Context, song: Song): Int {
        // Prefer exact container/header bitrate via TagLib (works accurately for Opus, MP3, OGG, M4A).
        val tagLibBitrate = runCatching {
            context.contentResolver.openFileDescriptor(song.uri, "r")?.use { pfd ->
                TagLib.getAudioProperties(pfd.dup().detachFd())?.bitrate ?: 0
            } ?: 0
        }.getOrDefault(0)
        if (tagLibBitrate > 0) return tagLibBitrate

        // MediaStore.Audio.Media.BITRATE exists strictly on API 30+ (Build.VERSION_CODES.R).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && song.id > 0) {
            val msBitrate = runCatching {
                context.contentResolver.query(
                    song.uri,
                    arrayOf(MediaStore.Audio.Media.BITRATE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                        if (idx >= 0 && !cursor.isNull(idx)) {
                            val bps = cursor.getInt(idx)
                            if (bps > 0) (bps + 500) / 1000 else 0
                        } else 0
                    } else 0
                } ?: 0
            }.getOrDefault(0)
            if (msBitrate > 0) return msBitrate
        }

        // Last resort header reader: MediaMetadataRetriever (never fileSize*8/durationMs stopgap).
        val retriever = MediaMetadataRetriever()
        return try {
            if (song.id > 0) {
                retriever.setDataSource(context, song.uri)
            } else {
                retriever.setDataSource(song.data)
            }
            val bps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            if (bps > 0) (bps + 500) / 1000 else 0
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private val LOSSLESS_CODECS = setOf("FLAC", "ALAC", "WAV", "APE", "WV", "DSD", "AIFF")
}
