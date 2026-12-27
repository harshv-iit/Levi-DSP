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

package com.mardous.booming.data.local

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import com.kyant.taglib.TagLib
import com.mardous.booming.data.model.Album
import com.mardous.booming.data.model.Song
import com.mardous.booming.extensions.files.getCanonicalPathSafe
import com.mardous.booming.util.StorageUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight, API 26–35 safe filesystem + MediaStore.Files fallback scanner for `.opus` files.
 *
 * Android 8.1 (API 27) MediaStore frequently omits `.opus` files from `MediaStore.Audio.Media`
 * or indexes them only in `MediaStore.Files` with `is_music = 0` / `media_type = 0` / NULL mime.
 * This scanner discovers those files strictly inside Booming's active music roots, deduplicates
 * by canonical path against MediaStore results, assigns deterministic negative synthetic IDs
 * strictly `<= -2L` (never colliding with `Song.emptySong` = `-1L` or positive MediaStore `_ID`s),
 * and caches parsed metadata keyed by `(canonicalPath, fileSize, lastModified)` in app-private storage.
 */
object OpusFallbackScanner {

    private const val TAG = "OpusFallbackScanner"
    private const val CACHE_FILE_NAME = "opus_metadata_cache_v1.json"
    private const val SYNTHETIC_ID_MASK = 0x3FFFFFFFFFFFFFFFL // 62-bit positive range
    private const val MAX_SCAN_DEPTH_VOLUME_ROOT = 4
    private const val MAX_SCAN_DEPTH_MEDIA_PARENT = 2
    private const val MAX_SCAN_DEPTH_WHITELIST = 5
    private const val MAX_FILES_PER_SCAN = 20000

    private val STANDARD_MUSIC_SUBDIRS = arrayOf("Music", "Download", "Downloads", "Audio", "Podcasts")

    private data class CachedOpusMeta(
        val canonicalPath: String,
        val fileSize: Long,
        val lastModifiedMs: Long,
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String?,
        val genre: String?,
        val trackNumber: Int,
        val year: Int,
        val durationMs: Long
    )

    private val metadataCache = ConcurrentHashMap<String, CachedOpusMeta>()
    private val syntheticById = ConcurrentHashMap<Long, Song>()
    private val syntheticByCanonicalPath = ConcurrentHashMap<String, Song>()

    private val scanLock = Any()

    @Volatile
    private var cacheLoaded = false

    @Volatile
    private var scanCompletedOnce = false

    @Volatile
    private var lastFilterFingerprint: String? = null

    val cachedCount: Int
        get() = syntheticById.size

    fun hasScanLatched(): Boolean = scanCompletedOnce && syntheticById.isNotEmpty()

    fun hasStorageReadPermission(context: Context): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun invalidate() {
        scanCompletedOnce = false
        lastFilterFingerprint = null
    }

    private fun buildFilterFingerprint(
        whitelistEnabled: Boolean,
        whitelistedPaths: List<String>,
        blacklistEnabled: Boolean,
        blacklistedPaths: List<String>,
        minimumDurationSec: Int
    ): String {
        val wl = if (whitelistEnabled) whitelistedPaths.sorted().joinToString("\n") else ""
        val bl = if (blacklistEnabled) blacklistedPaths.sorted().joinToString("\n") else ""
        return "$whitelistEnabled|$wl|$blacklistEnabled|$bl|$minimumDurationSec"
    }

    fun findById(songId: Long): Song? {
        if (songId > Song.SYNTHETIC_OPUS_ID_MAX) return null
        return syntheticById[songId]
    }

    fun findByPath(filePath: String): Song? {
        if (!isOpusFileName(filePath)) return null
        val canonical = File(filePath).getCanonicalPathSafe()
        return syntheticByCanonicalPath[canonical]
    }

    fun getAllCachedSongs(): List<Song> = syntheticById.values.toList()

    /**
     * Deterministic negative ID strictly `<= -2L`, safe against `Song.emptySong` (`-1L`),
     * `0L`, `Long.MIN_VALUE`, and all positive MediaStore `_ID` values.
     */
    fun computeSyntheticId(canonicalPath: String, usedIds: Set<Long> = emptySet()): Long {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPath.toByteArray(Charsets.UTF_8))
        var raw = 0L
        for (i in 0 until 8) {
            raw = (raw shl 8) or (digest[i].toLong() and 0xFFL)
        }
        val base = raw and SYNTHETIC_ID_MASK
        var candidate = -(base + 2L)
        while (candidate in usedIds || candidate > Song.SYNTHETIC_OPUS_ID_MAX || candidate == Long.MIN_VALUE) {
            candidate = if (candidate <= -(SYNTHETIC_ID_MASK + 2L)) {
                Song.SYNTHETIC_OPUS_ID_MAX
            } else {
                candidate - 1L
            }
        }
        return candidate
    }

    fun isOpusFileName(name: String): Boolean = name.endsWith(".opus", ignoreCase = true)

    fun isExcludedDirectory(dir: File): Boolean {
        val name = dir.name
        if (name.startsWith(".")) return true
        val lowerPath = dir.absolutePath.lowercase(Locale.ROOT)
        if (lowerPath.contains("/android/data") || lowerPath.contains("/android/obb")) return true
        if (File(dir, ".nomedia").exists()) return true
        return false
    }

    fun isAllowedByFilters(
        canonicalPath: String,
        whitelistEnabled: Boolean,
        whitelistedPaths: List<String>,
        blacklistEnabled: Boolean,
        blacklistedPaths: List<String>
    ): Boolean {
        if (whitelistEnabled && whitelistedPaths.isNotEmpty()) {
            val allowed = whitelistedPaths.any { matchesRoot(canonicalPath, it) }
            if (!allowed) return false
        }
        if (blacklistEnabled && blacklistedPaths.isNotEmpty()) {
            val blocked = blacklistedPaths.any { matchesRoot(canonicalPath, it) }
            if (blocked) return false
        }
        return true
    }

    private fun matchesRoot(filePath: String, rootPath: String): Boolean {
        val cleanRoot = rootPath.trimEnd('/')
        if (cleanRoot.isEmpty()) return false
        return filePath == cleanRoot || filePath.startsWith("$cleanRoot/")
    }

    fun ensureScanned(
        context: Context,
        mediaStoreSongsProvider: () -> List<Song>,
        whitelistEnabled: Boolean,
        whitelistedPaths: List<String>,
        blacklistEnabled: Boolean,
        blacklistedPaths: List<String>,
        minimumDurationSec: Int
    ) {
        val filterFingerprint = buildFilterFingerprint(
            whitelistEnabled = whitelistEnabled,
            whitelistedPaths = whitelistedPaths,
            blacklistEnabled = blacklistEnabled,
            blacklistedPaths = blacklistedPaths,
            minimumDurationSec = minimumDurationSec
        )
        if (scanCompletedOnce && lastFilterFingerprint == filterFingerprint && syntheticById.isNotEmpty()) {
            return
        }
        if (!hasStorageReadPermission(context)) {
            return
        }
        synchronized(scanLock) {
            if (scanCompletedOnce && lastFilterFingerprint == filterFingerprint && syntheticById.isNotEmpty()) {
                return
            }
            scanAndMerge(
                context = context,
                mediaStoreSongs = mediaStoreSongsProvider(),
                whitelistEnabled = whitelistEnabled,
                whitelistedPaths = whitelistedPaths,
                blacklistEnabled = blacklistEnabled,
                blacklistedPaths = blacklistedPaths,
                minimumDurationSec = minimumDurationSec
            )
        }
    }

    private fun mergeWithCached(
        mediaStoreSongs: List<Song>,
        cached: List<Song>,
        whitelistEnabled: Boolean,
        whitelistedPaths: List<String>,
        blacklistEnabled: Boolean,
        blacklistedPaths: List<String>,
        minimumDurationSec: Int
    ): List<Song> {
        val seen = HashSet<String>(mediaStoreSongs.size * 2)
        val out = ArrayList<Song>(mediaStoreSongs.size + cached.size)
        for (song in mediaStoreSongs) {
            if (song.data.isNotEmpty()) {
                seen.add(File(song.data).getCanonicalPathSafe().ifEmpty { song.data })
            }
            out.add(song)
        }
        val minDurationMs = minimumDurationSec.coerceAtLeast(0) * 1000L
        for (song in cached) {
            val key = File(song.data).getCanonicalPathSafe().ifEmpty { song.data }
            if (!isAllowedByFilters(key, whitelistEnabled, whitelistedPaths, blacklistEnabled, blacklistedPaths)) {
                continue
            }
            if (minDurationMs > 0L && song.duration in 1L until minDurationMs) {
                continue
            }
            if (seen.add(key)) {
                out.add(song)
            }
        }
        return out
    }

    fun scanAndMerge(
        context: Context,
        mediaStoreSongs: List<Song>,
        whitelistEnabled: Boolean,
        whitelistedPaths: List<String>,
        blacklistEnabled: Boolean,
        blacklistedPaths: List<String>,
        minimumDurationSec: Int
    ): List<Song> {
        ensureCacheLoaded(context)

        val filterFingerprint = buildFilterFingerprint(
            whitelistEnabled = whitelistEnabled,
            whitelistedPaths = whitelistedPaths,
            blacklistEnabled = blacklistEnabled,
            blacklistedPaths = blacklistedPaths,
            minimumDurationSec = minimumDurationSec
        )

        if (scanCompletedOnce && lastFilterFingerprint == filterFingerprint) {
            val cached = getAllCachedSongs()
            if (cached.isNotEmpty()) {
                return mergeWithCached(
                    mediaStoreSongs = mediaStoreSongs,
                    cached = cached,
                    whitelistEnabled = whitelistEnabled,
                    whitelistedPaths = whitelistedPaths,
                    blacklistEnabled = blacklistEnabled,
                    blacklistedPaths = blacklistedPaths,
                    minimumDurationSec = minimumDurationSec
                )
            }
        }

        if (!hasStorageReadPermission(context)) {
            return mediaStoreSongs
        }

        return synchronized(scanLock) {
            if (scanCompletedOnce && lastFilterFingerprint == filterFingerprint) {
                val cached = getAllCachedSongs()
                if (cached.isNotEmpty()) {
                    return@synchronized mergeWithCached(
                        mediaStoreSongs = mediaStoreSongs,
                        cached = cached,
                        whitelistEnabled = whitelistEnabled,
                        whitelistedPaths = whitelistedPaths,
                        blacklistEnabled = blacklistEnabled,
                        blacklistedPaths = blacklistedPaths,
                        minimumDurationSec = minimumDurationSec
                    )
                } else {
                    scanCompletedOnce = false
                    lastFilterFingerprint = null
                }
            }

            if (!hasStorageReadPermission(context)) {
                return@synchronized mediaStoreSongs
            }

            val existingPaths = HashSet<String>(mediaStoreSongs.size * 2)
            for (song in mediaStoreSongs) {
                if (song.data.isNotEmpty()) {
                    existingPaths.add(File(song.data).getCanonicalPathSafe().ifEmpty { song.data })
                }
            }

            val discoveredFiles = LinkedHashMap<String, File>()
            var hadError = false
            var readableRootCount = 0

            try {
                collectFromMediaStoreFiles(context, existingPaths, discoveredFiles)

                val scanRoots = LinkedHashMap<String, Int>()
                for (song in mediaStoreSongs) {
                    val parent = File(song.data).parentFile ?: continue
                    val key = parent.getCanonicalPathSafe()
                    val prev = scanRoots[key] ?: 0
                    if (MAX_SCAN_DEPTH_MEDIA_PARENT > prev) {
                        scanRoots[key] = MAX_SCAN_DEPTH_MEDIA_PARENT
                    }
                }
                if (whitelistEnabled) {
                    for (path in whitelistedPaths) {
                        val dir = File(path)
                        if (dir.isDirectory) {
                            val key = dir.getCanonicalPathSafe()
                            scanRoots[key] = maxOf(scanRoots[key] ?: 0, MAX_SCAN_DEPTH_WHITELIST)
                        }
                    }
                }
                for (volume in StorageUtil.storageVolumes) {
                    val volRoot = File(volume.filePath)
                    if (!volRoot.isDirectory) continue
                    for (sub in STANDARD_MUSIC_SUBDIRS) {
                        val dir = File(volRoot, sub)
                        if (dir.isDirectory) {
                            val key = dir.getCanonicalPathSafe()
                            scanRoots[key] = maxOf(scanRoots[key] ?: 0, MAX_SCAN_DEPTH_VOLUME_ROOT)
                        }
                    }
                }

                val visitedDirs = HashSet<String>()
                for ((rootPath, maxDepth) in scanRoots) {
                    if (discoveredFiles.size >= MAX_FILES_PER_SCAN) break
                    val rootDir = File(rootPath)
                    if (!rootDir.isDirectory || isExcludedDirectory(rootDir)) continue
                    val entries = runCatching { rootDir.listFiles() }.getOrNull()
                    if (entries != null) {
                        readableRootCount++
                        walkDir(rootDir, 0, maxDepth, visitedDirs, existingPaths, discoveredFiles)
                    }
                }
            } catch (t: Throwable) {
                hadError = true
                Log.w(TAG, "Opus fallback scan failed: ${t.message}")
            }

            if (discoveredFiles.isEmpty()) {
                Log.i(
                    TAG,
                    "Opus scan complete: readableRootCount=$readableRootCount discovered=0 fallback=0 hadError=$hadError"
                )
                return@synchronized mediaStoreSongs
            }

            val minDurationMs = minimumDurationSec.coerceAtLeast(0) * 1000L
            val usedIds = HashSet<Long>()
            val fallbackSongs = ArrayList<Song>(discoveredFiles.size)
            val freshById = HashMap<Long, Song>(discoveredFiles.size)
            val freshByPath = HashMap<String, Song>(discoveredFiles.size)
            var cacheDirty = false

            for ((canonicalPath, file) in discoveredFiles) {
                if (!isAllowedByFilters(canonicalPath, whitelistEnabled, whitelistedPaths, blacklistEnabled, blacklistedPaths)) {
                    continue
                }
                val size = file.length()
                val lastModifiedMs = file.lastModified()
                if (size <= 0L) continue

                val cached = metadataCache[canonicalPath]
                val meta = if (cached != null && cached.fileSize == size && cached.lastModifiedMs == lastModifiedMs) {
                    cached
                } else {
                    parseOpusMetadata(file, canonicalPath, size, lastModifiedMs).also {
                        metadataCache[canonicalPath] = it
                        cacheDirty = true
                    }
                }

                if (minDurationMs > 0L && meta.durationMs in 1L until minDurationMs) {
                    continue
                }

                val id = computeSyntheticId(canonicalPath, usedIds)
                usedIds.add(id)
                val albumId = id
                val artistId = id
                val dateModifiedSec = (lastModifiedMs / 1000L).coerceAtLeast(0L)

                val song = Song(
                    id = id,
                    data = canonicalPath,
                    title = meta.title,
                    trackNumber = meta.trackNumber,
                    year = meta.year,
                    size = size,
                    duration = meta.durationMs,
                    dateAdded = dateModifiedSec,
                    rawDateModified = dateModifiedSec,
                    albumId = albumId,
                    albumName = meta.album,
                    artistId = artistId,
                    artistName = meta.artist,
                    albumArtistName = meta.albumArtist,
                    genreName = meta.genre,
                    volumeName = null,
                    resolvedFromFile = false
                )
                fallbackSongs.add(song)
                freshById[id] = song
                freshByPath[canonicalPath] = song
            }

            if (cacheDirty) {
                saveCacheSafe(context)
            }

            Log.i(
                TAG,
                "Opus scan complete: readableRootCount=$readableRootCount discovered=${discoveredFiles.size} fallback=${fallbackSongs.size} hadError=$hadError"
            )

            if (fallbackSongs.isEmpty()) {
                return@synchronized mediaStoreSongs
            }

            syntheticById.clear()
            syntheticById.putAll(freshById)
            syntheticByCanonicalPath.clear()
            syntheticByCanonicalPath.putAll(freshByPath)

            val merged = ArrayList<Song>(mediaStoreSongs.size + fallbackSongs.size)
            merged.addAll(mediaStoreSongs)
            for (song in fallbackSongs) {
                val key = File(song.data).getCanonicalPathSafe().ifEmpty { song.data }
                if (existingPaths.add(key)) {
                    merged.add(song)
                }
            }
            if (!hadError && readableRootCount > 0 && fallbackSongs.isNotEmpty()) {
                lastFilterFingerprint = filterFingerprint
                scanCompletedOnce = true
            }
            merged
        }
    }

    private fun collectFromMediaStoreFiles(
        context: Context,
        existingPaths: Set<String>,
        out: MutableMap<String, File>
    ) {
        try {
            val filesUri = MediaStore.Files.getContentUri("external")
            val projection = arrayOf(MediaStore.Files.FileColumns.DATA)
            val selection = "${MediaStore.Files.FileColumns.DATA} LIKE ?"
            val selectionArgs = arrayOf("%.opus")
            context.contentResolver.query(filesUri, projection, selection, selectionArgs, null)?.use { cursor ->
                val dataIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                if (dataIdx < 0) return
                while (cursor.moveToNext() && out.size < MAX_FILES_PER_SCAN) {
                    val path = cursor.getString(dataIdx) ?: continue
                    if (!isOpusFileName(path)) continue
                    val file = File(path)
                    if (!file.isFile) continue
                    val parent = file.parentFile
                    if (parent != null && isExcludedDirectory(parent)) continue
                    val canonical = file.getCanonicalPathSafe()
                    if (canonical !in existingPaths && canonical !in out) {
                        out[canonical] = file
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MediaStore.Files .opus lookup skipped: ${t.message}")
        }
    }

    private fun walkDir(
        dir: File,
        depth: Int,
        maxDepth: Int,
        visitedDirs: MutableSet<String>,
        existingPaths: Set<String>,
        out: MutableMap<String, File>
    ) {
        if (depth > maxDepth || out.size >= MAX_FILES_PER_SCAN) return
        val canonicalDir = dir.getCanonicalPathSafe()
        if (!visitedDirs.add(canonicalDir)) return
        if (isExcludedDirectory(dir)) return

        val entries = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (entry in entries) {
            if (out.size >= MAX_FILES_PER_SCAN) return
            if (entry.isDirectory) {
                if (depth < maxDepth && !isExcludedDirectory(entry)) {
                    walkDir(entry, depth + 1, maxDepth, visitedDirs, existingPaths, out)
                }
            } else if (entry.isFile && isOpusFileName(entry.name)) {
                val canonical = entry.getCanonicalPathSafe()
                if (canonical !in existingPaths && canonical !in out) {
                    out[canonical] = entry
                }
            }
        }
    }

    private fun parseOpusMetadata(
        file: File,
        canonicalPath: String,
        size: Long,
        lastModifiedMs: Long
    ): CachedOpusMeta {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        var genre: String? = null
        var trackNumber = 0
        var year = 0
        var durationMs = 0L

        // 1. TagLib reads Opus Vorbis comments + exact header duration accurately on API 27.
        runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val meta = TagLib.getMetadata(pfd.dup().detachFd(), readPictures = false)
                val props = TagLib.getAudioProperties(pfd.dup().detachFd())
                if (props != null && props.length > 0) {
                    durationMs = props.length.toLong()
                }
                val map = meta?.propertyMap
                if (map != null) {
                    fun firstCaseInsensitive(vararg keys: String): String? {
                        for (target in keys) {
                            map[target]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
                            val match = map.entries.firstOrNull { it.key.equals(target, ignoreCase = true) }
                            match?.value?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
                        }
                        return null
                    }
                    title = firstCaseInsensitive("TITLE")
                    artist = firstCaseInsensitive("ARTIST")
                    album = firstCaseInsensitive("ALBUM")
                    albumArtist = firstCaseInsensitive("ALBUMARTIST", "ALBUM ARTIST")
                    genre = firstCaseInsensitive("GENRE")
                    trackNumber = firstCaseInsensitive("TRACKNUMBER", "TRACK")
                        ?.substringBefore("/")?.toIntOrNull() ?: 0
                    year = firstCaseInsensitive("DATE", "YEAR")
                        ?.take(4)?.toIntOrNull() ?: 0
                }
            }
        }

        // 2. MediaExtractor duration fallback if TagLib missed duration.
        if (durationMs <= 0L) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(canonicalPath)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/") && format.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                        break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { extractor.release() }
            }
        }

        // 3. MediaMetadataRetriever fallback (always released in finally to prevent FD leaks).
        if (title.isNullOrBlank() || durationMs <= 0L) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(canonicalPath)
                if (title.isNullOrBlank()) {
                    title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (artist.isNullOrBlank()) {
                    artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (album.isNullOrBlank()) {
                    album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (albumArtist.isNullOrBlank()) {
                    albumArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                        ?.trim()?.takeIf { it.isNotEmpty() }
                }
                if (durationMs <= 0L) {
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                }
                if (year <= 0) {
                    year = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                        ?.take(4)?.toIntOrNull() ?: 0
                }
                if (trackNumber <= 0) {
                    trackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                        ?.substringBefore("/")?.toIntOrNull() ?: 0
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { retriever.release() }
            }
        }

        return CachedOpusMeta(
            canonicalPath = canonicalPath,
            fileSize = size,
            lastModifiedMs = lastModifiedMs,
            title = title ?: file.nameWithoutExtension,
            artist = artist.orEmpty(),
            album = album ?: Album.UNKNOWN_ALBUM_DISPLAY_NAME,
            albumArtist = albumArtist,
            genre = genre,
            trackNumber = trackNumber,
            year = year,
            durationMs = durationMs.coerceAtLeast(0L)
        )
    }

    private fun ensureCacheLoaded(context: Context) {
        if (cacheLoaded) return
        synchronized(this) {
            if (cacheLoaded) return
            try {
                val file = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
                if (file.isFile) {
                    val array = JSONArray(file.readText(Charsets.UTF_8))
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val path = obj.optString("path").takeIf { it.isNotEmpty() } ?: continue
                        metadataCache[path] = CachedOpusMeta(
                            canonicalPath = path,
                            fileSize = obj.optLong("size", 0L),
                            lastModifiedMs = obj.optLong("mtime", 0L),
                            title = obj.optString("title", File(path).nameWithoutExtension),
                            artist = obj.optString("artist", ""),
                            album = obj.optString("album", Album.UNKNOWN_ALBUM_DISPLAY_NAME),
                            albumArtist = obj.optString("albumArtist").takeIf { it.isNotEmpty() },
                            genre = obj.optString("genre").takeIf { it.isNotEmpty() },
                            trackNumber = obj.optInt("track", 0),
                            year = obj.optInt("year", 0),
                            durationMs = obj.optLong("duration", 0L)
                        )
                    }
                }
            } catch (_: Throwable) {
            }
            cacheLoaded = true
        }
    }

    private fun saveCacheSafe(context: Context) {
        synchronized(this) {
            try {
                val array = JSONArray()
                for (meta in metadataCache.values) {
                    array.put(
                        JSONObject().apply {
                            put("path", meta.canonicalPath)
                            put("size", meta.fileSize)
                            put("mtime", meta.lastModifiedMs)
                            put("title", meta.title)
                            put("artist", meta.artist)
                            put("album", meta.album)
                            meta.albumArtist?.let { put("albumArtist", it) }
                            meta.genre?.let { put("genre", it) }
                            put("track", meta.trackNumber)
                            put("year", meta.year)
                            put("duration", meta.durationMs)
                        }
                    )
                }
                val dir = context.applicationContext.filesDir
                val target = File(dir, CACHE_FILE_NAME)
                val tmp = File(dir, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(array.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(array.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Throwable) {
            }
        }
    }
}
