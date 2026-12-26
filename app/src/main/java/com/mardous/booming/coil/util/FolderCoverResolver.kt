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

package com.mardous.booming.coil.util

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.kyant.taglib.TagLib
import org.jaudiotagger.audio.AudioFileIO
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Bounded, cached recursive folder artwork resolver (strictly for background `Dispatchers.IO` use).
 *
 * Resolution order for a root folder:
 *  (a) Folder's own cover file (`cover.jpg`/`folder.jpg`/`album.jpg`, etc.).
 *  (b) First direct playable audio file that resolves embedded artwork.
 *  (c) Bounded recursive alphabetical DFS into subfolders (`maxDepth = 3`, `maxVisitedDirs = 32`,
 *      `maxProbedTracks = 12`), skipping hidden dirs, `.nomedia`, `Android/data`, and `Android/obb`.
 *
 * Results (including empty/artless sentinels) are cached in memory and persisted as lightweight JSON
 * keyed by `(folderPath, folderLastModified)` so scrolling `Folders` never re-walks the filesystem.
 */
object FolderCoverResolver {

    enum class Kind { COVER_FILE, AUDIO_FILE, NONE }

    data class ResolvedCover(
        val kind: Kind,
        val path: String,
        val folderLastModified: Long,
        val fileSize: Long = 0L,
        val fileLastModified: Long = 0L
    ) {
        val hasArtwork: Boolean get() = kind != Kind.NONE && path.isNotEmpty()
    }

    const val MAX_DEPTH = 3
    const val MAX_VISITED_DIRS = 32
    const val MAX_PROBED_TRACKS = 12

    private const val CACHE_FILE_NAME = "folder_cover_cache_v1.json"
    private const val MEM_CACHE_SIZE = 256

    private val COVER_FILENAMES = arrayOf(
        "cover.jpg", "folder.jpg", "album.jpg",
        "cover.png", "folder.png", "album.png",
        "cover.jpeg", "folder.jpeg", "album.jpeg"
    )

    private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "opus", "m4a", "ogg", "wav")

    private val memoryCache = LruCache<String, ResolvedCover>(MEM_CACHE_SIZE)

    @Volatile
    private var diskLoaded = false

    private val diskLock = Any()

    fun peekCached(folderPath: String, folderLastModified: Long): ResolvedCover? {
        val cached = memoryCache.get(folderPath) ?: return null
        return if (cached.folderLastModified == folderLastModified) cached else null
    }

    fun resolve(context: Context, folderPath: String): ResolvedCover {
        ensureDiskLoaded(context)
        val rootDir = File(folderPath)
        if (!rootDir.isDirectory || isExcludedDirectory(rootDir)) {
            return ResolvedCover(Kind.NONE, "", 0L)
        }
        val mtime = rootDir.lastModified()
        peekCached(folderPath, mtime)?.let { return it }

        val resolved = resolveUncached(rootDir, mtime)
        memoryCache.put(folderPath, resolved)
        saveDiskSafe(context)
        return resolved
    }

    fun invalidate(folderPath: String? = null) {
        if (folderPath == null) {
            memoryCache.evictAll()
        } else {
            memoryCache.remove(folderPath)
        }
    }

    private fun resolveUncached(rootDir: File, rootMtime: Long): ResolvedCover {
        var visitedDirs = 0
        var probedTracks = 0

        fun findCoverFileInDir(dir: File): File? {
            for (name in COVER_FILENAMES) {
                val f = File(dir, name)
                if (f.isFile && f.length() > 0L) return f
            }
            return null
        }

        fun probeAudioArtwork(file: File): Boolean {
            // 1. TagLib (handles MP3/ID3v2, FLAC, Opus METADATA_BLOCK_PICTURE, OGG, M4A).
            val tagLibHas = runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    val bytes = TagLib.getFrontCover(pfd.dup().detachFd())?.data
                    bytes != null && bytes.isNotEmpty()
                }
            }.getOrDefault(false)
            if (tagLibHas) return true

            // 2. MediaMetadataRetriever fallback (always released in finally).
            val mmr = MediaMetadataRetriever()
            val mmrHas = try {
                mmr.setDataSource(file.absolutePath)
                val bytes = mmr.embeddedPicture
                bytes != null && bytes.isNotEmpty()
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { mmr.release() }
            }
            if (mmrHas) return true

            // 3. JAudioTagger last resort.
            return runCatching {
                val data = AudioFileIO.read(file)?.tag?.firstArtwork?.binaryData
                data != null && data.isNotEmpty()
            }.getOrDefault(false)
        }

        fun dfs(dir: File, depth: Int): ResolvedCover? {
            if (depth > MAX_DEPTH || visitedDirs >= MAX_VISITED_DIRS) return null
            if (isExcludedDirectory(dir)) return null
            visitedDirs++

            // (a) Check folder's own cover file first.
            findCoverFileInDir(dir)?.let { coverFile ->
                return ResolvedCover(
                    kind = Kind.COVER_FILE,
                    path = coverFile.absolutePath,
                    folderLastModified = rootMtime,
                    fileSize = coverFile.length(),
                    fileLastModified = coverFile.lastModified()
                )
            }

            val entries = runCatching { dir.listFiles() }.getOrNull() ?: return null
            val sortedEntries = entries.sortedBy { it.name.lowercase(Locale.ROOT) }

            // (b) Check direct playable audio files in deterministic alphabetical order.
            for (entry in sortedEntries) {
                if (probedTracks >= MAX_PROBED_TRACKS) return null
                if (entry.isFile && isPlayableAudioFile(entry.name)) {
                    probedTracks++
                    if (probeAudioArtwork(entry)) {
                        return ResolvedCover(
                            kind = Kind.AUDIO_FILE,
                            path = entry.absolutePath,
                            folderLastModified = rootMtime,
                            fileSize = entry.length(),
                            fileLastModified = entry.lastModified()
                        )
                    }
                }
            }

            // (c) Recurse into subfolders within depth/node/probe budgets.
            if (depth < MAX_DEPTH) {
                for (entry in sortedEntries) {
                    if (visitedDirs >= MAX_VISITED_DIRS || probedTracks >= MAX_PROBED_TRACKS) return null
                    if (entry.isDirectory && !isExcludedDirectory(entry)) {
                        dfs(entry, depth + 1)?.let { return it }
                    }
                }
            }
            return null
        }

        return dfs(rootDir, 0) ?: ResolvedCover(Kind.NONE, "", rootMtime)
    }

    fun isPlayableAudioFile(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot >= name.lastIndex) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in AUDIO_EXTENSIONS
    }

    fun isExcludedDirectory(dir: File): Boolean {
        val name = dir.name
        if (name.startsWith(".")) return true
        val lowerPath = dir.absolutePath.lowercase(Locale.ROOT)
        if (lowerPath.contains("/android/data") || lowerPath.contains("/android/obb")) return true
        if (File(dir, ".nomedia").exists()) return true
        return false
    }

    private fun ensureDiskLoaded(context: Context) {
        if (diskLoaded) return
        synchronized(diskLock) {
            if (diskLoaded) return
            runCatching {
                val file = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
                if (!file.isFile) return@runCatching
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val keys = root.keys()
                while (keys.hasNext()) {
                    val folderPath = keys.next()
                    val obj = root.optJSONObject(folderPath) ?: continue
                    val kindName = obj.optString("k", Kind.NONE.name)
                    val kind = runCatching { Kind.valueOf(kindName) }.getOrDefault(Kind.NONE)
                    memoryCache.put(
                        folderPath,
                        ResolvedCover(
                            kind = kind,
                            path = obj.optString("p", ""),
                            folderLastModified = obj.optLong("fm", 0L),
                            fileSize = obj.optLong("sz", 0L),
                            fileLastModified = obj.optLong("lm", 0L)
                        )
                    )
                }
            }
            diskLoaded = true
        }
    }

    private fun saveDiskSafe(context: Context) {
        synchronized(diskLock) {
            runCatching {
                val snapshot = memoryCache.snapshot()
                val root = JSONObject()
                for ((folderPath, entry) in snapshot) {
                    root.put(
                        folderPath,
                        JSONObject().apply {
                            put("k", entry.kind.name)
                            put("p", entry.path)
                            put("fm", entry.folderLastModified)
                            put("sz", entry.fileSize)
                            put("lm", entry.fileLastModified)
                        }
                    )
                }
                val dir = context.applicationContext.filesDir
                val target = File(dir, CACHE_FILE_NAME)
                val tmp = File(dir, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(root.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }
}
