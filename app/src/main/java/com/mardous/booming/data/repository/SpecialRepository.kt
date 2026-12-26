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

package com.mardous.booming.data.repository

import android.provider.MediaStore.Audio.AudioColumns
import com.mardous.booming.core.model.filesystem.FileSystemItem
import com.mardous.booming.core.model.filesystem.FileSystemQuery
import com.mardous.booming.core.sort.SongSortMode
import com.mardous.booming.core.sort.YearSortMode
import com.mardous.booming.core.sort.sortingCollator
import com.mardous.booming.data.local.OpusFallbackScanner
import com.mardous.booming.data.model.Folder
import com.mardous.booming.data.model.ReleaseYear
import com.mardous.booming.data.model.Song
import com.mardous.booming.util.StorageUtil
import java.util.concurrent.ConcurrentHashMap

interface SpecialRepository {
    suspend fun releaseYears(): List<ReleaseYear>
    suspend fun releaseYear(year: Int): ReleaseYear
    suspend fun songsByYear(year: Int, query: String?): List<Song>
    suspend fun musicFolders(): FileSystemQuery
    suspend fun folderByPath(path: String): Folder
    suspend fun songsByFolder(path: String, includeSubfolders: Boolean): List<Song>
    suspend fun songsByFolder(path: String, query: String): List<Song>
    suspend fun musicFilesInPath(path: String, recursiveSubfolders: Boolean = true): FileSystemQuery
    fun invalidateFolderCache()
}

class RealSpecialRepository(private val songRepository: RealSongRepository) : SpecialRepository {

    private val folderQueryCache = ConcurrentHashMap<String, FileSystemQuery>()

    @Volatile
    private var allSongsSnapshot: List<Song>? = null

    override fun invalidateFolderCache() {
        folderQueryCache.clear()
        allSongsSnapshot = null
    }

    override suspend fun releaseYears(): List<ReleaseYear> {
        val songs = songRepository.songs(
            songRepository.makeSongCursor("${AudioColumns.YEAR} > 0", null)
        )
        val grouped = songs.groupBy { it.year }
        val years = grouped.map { ReleaseYear(it.key, it.value) }
        return with(YearSortMode.AllYears) { years.sorted() }
    }

    override suspend fun releaseYear(year: Int): ReleaseYear {
        val songs = songRepository.songs(
            songRepository.makeSongCursor(
                selection = "${AudioColumns.YEAR}=?",
                selectionValues = arrayOf(year.toString())
            )
        )
        return ReleaseYear(year, with(SongSortMode.YearSongs) { songs.sorted() })
    }

    override suspend fun songsByYear(year: Int, query: String?): List<Song> {
        val cursor = if (query.isNullOrEmpty()) {
            songRepository.makeSongCursor(
                selection = "${AudioColumns.YEAR}=?",
                selectionValues = arrayOf(year.toString())
            )
        } else {
            val pattern = RealSongRepository.generateSearchPattern(query)
            songRepository.makeSongCursor(
                selection = "${AudioColumns.YEAR}=? AND (${pattern.first})",
                selectionValues = arrayOf(year.toString()) + pattern.second
            )
        }
        return songRepository.songs(cursor)
    }

    override suspend fun musicFolders(): FileSystemQuery {
        val allSongs = songRepository.songs()
        allSongsSnapshot = allSongs
        val songsByFolder = allSongs.groupBy { song ->
            song.folderPath()
        }.filter {
            it.key.isNotEmpty()
        }
        val folders = songsByFolder.map { (folderPath, songs) -> Folder(folderPath, songs) }
        return FileSystemQuery(folders)
    }

    override suspend fun folderByPath(path: String): Folder {
        val songs = songRepository.songs().filter { song ->
            path == song.folderPath()
        }
        return Folder(path, with(SongSortMode.FolderSongs) { songs.sorted() })
    }

    override suspend fun songsByFolder(path: String, includeSubfolders: Boolean): List<Song> {
        val songs = if (includeSubfolders) {
            val dirPath = path.trimEnd('/') + "/"
            val cursor = songRepository.makeSongCursor(
                selection = "${AudioColumns.DATA} LIKE ?",
                selectionValues = arrayOf("$dirPath%")
            )
            val msSongs = songRepository.songs(cursor)
            songRepository.ensureOpusFallbackScanned()
            val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter {
                it.data.startsWith(dirPath, ignoreCase = true)
            }
            mergeDistinctByPath(msSongs, opusExtras)
        } else {
            val cleanPath = path.trimEnd('/')
            songRepository.songs().filter { song -> cleanPath == song.folderPath() }
        }
        return with(SongSortMode.FolderSongs) { songs.sorted() }
    }

    override suspend fun songsByFolder(path: String, query: String): List<Song> {
        val cleanPath = path.trimEnd('/')
        val pattern = RealSongRepository.generateSearchPattern(query)
        val cursor = songRepository.makeSongCursor(
            selection = pattern.first,
            selectionValues = pattern.second
        )
        val msSongs = songRepository.songs(cursor).filter { song ->
            cleanPath == song.folderPath()
        }
        songRepository.ensureOpusFallbackScanned()
        val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter { song ->
            cleanPath == song.folderPath() && (
                song.title.contains(query, ignoreCase = true) ||
                    song.artistName.contains(query, ignoreCase = true) ||
                    song.albumName.contains(query, ignoreCase = true)
                )
        }
        return mergeDistinctByPath(msSongs, opusExtras)
    }

    override suspend fun musicFilesInPath(path: String, recursiveSubfolders: Boolean): FileSystemQuery {
        val storageVolumes = StorageUtil.storageVolumes
        if (!FileSystemQuery.isNavigablePath(path)) {
            return FileSystemQuery(null, path, null, storageVolumes, isStorageRoot = true)
        }
        val cleanPath = path.trimEnd('/')
        val cacheKey = "$cleanPath|$recursiveSubfolders"
        folderQueryCache[cacheKey]?.let { return it }

        val dirPath = "$cleanPath/"
        val name = storageVolumes.firstNotNullOfOrNull {
            if (it.filePath == path) it.fileName else null
        } ?: cleanPath.substringAfterLast("/")
        val allSongs = findSongsFromCachedAncestor(cleanPath, dirPath) ?: run {
            val cursor = songRepository.makeSongCursor(
                "lower(${AudioColumns.DATA}) LIKE ?",
                arrayOf("${dirPath.lowercase()}%")
            )
            val msSongs = songRepository.songs(cursor)
            songRepository.ensureOpusFallbackScanned()
            val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter { song ->
                song.data.startsWith(dirPath, ignoreCase = true)
            }
            mergeDistinctByPath(msSongs, opusExtras)
        }
        val parentPath = cleanPath.substringBeforeLast("/")
        if (allSongs.isEmpty()) {
            val emptyResult = FileSystemQuery(name, path, parentPath, emptyList())
            folderQueryCache[cacheKey] = emptyResult
            return emptyResult
        }
        val subFoldersMap = LinkedHashMap<String, String>()
        val songsBySubFolder = HashMap<String, MutableList<Song>>()
        val songsInThisFolder = ArrayList<Song>()

        for (song in allSongs) {
            val folderPath = song.folderPath()
            when {
                folderPath.equals(cleanPath, ignoreCase = true) -> {
                    songsInThisFolder.add(song)
                }

                folderPath.startsWith(dirPath, ignoreCase = true) -> {
                    val relative = folderPath.substring(dirPath.length)
                    val firstSegment = relative.substringBefore("/")
                    if (firstSegment.isNotEmpty()) {
                        val normalized = "$cleanPath/${firstSegment.lowercase()}"
                        subFoldersMap.putIfAbsent(normalized, "$cleanPath/$firstSegment")
                        if (recursiveSubfolders) {
                            songsBySubFolder.getOrPut(normalized) { ArrayList() }.add(song)
                        }
                    }
                }
            }
        }

        val itemOrder = compareBy<FileSystemItem> { it is Song }.thenBy(sortingCollator()) { it.fileName }
        val subfolders = subFoldersMap.entries.map { (normalized, subPath) ->
            val innerMusicFiles = if (recursiveSubfolders) {
                val subCleanPath = subPath.trimEnd('/')
                val subDirPath = "$subCleanPath/"
                songsBySubFolder[normalized].orEmpty()
                    .filter { song ->
                        val songFolder = song.folderPath()
                        songFolder.equals(subCleanPath, ignoreCase = true) ||
                            songFolder.startsWith(subDirPath, ignoreCase = true)
                    }
                    .sortedWith(itemOrder)
            } else {
                emptyList()
            }

            Folder(subPath, innerMusicFiles)
        }

        val children = buildList {
            addAll(subfolders)
            addAll(songsInThisFolder)
        }.sortedWith(itemOrder)

        val result = FileSystemQuery(name, path, parentPath, children)
        folderQueryCache[cacheKey] = result
        return result
    }

    private fun findSongsFromCachedAncestor(cleanPath: String, dirPath: String): List<Song>? {
        allSongsSnapshot?.let { snapshot ->
            return snapshot.filter { song -> song.data.startsWith(dirPath, ignoreCase = true) }
        }
        var bestDepth = -1
        var bestSongs: List<Song>? = null
        for ((key, query) in folderQueryCache) {
            if (!key.endsWith("|true")) continue
            val cachedClean = key.substringBeforeLast("|")
            if (cachedClean.length <= bestDepth) continue
            val isExact = cleanPath.equals(cachedClean, ignoreCase = true)
            val cachedDir = "$cachedClean/"
            val isUnder = cleanPath.startsWith(cachedDir, ignoreCase = true)
            if (!isExact && !isUnder) continue
            val candidate = if (isExact) {
                query.children.flatMap { item ->
                    when (item) {
                        is Song -> listOf(item)
                        is Folder -> item.musicFiles.filterIsInstance<Song>()
                        else -> emptyList()
                    }
                }
            } else {
                val relative = cleanPath.substring(cachedDir.length)
                val firstSegment = relative.substringBefore("/")
                val targetSubPath = "$cachedClean/$firstSegment"
                val matchingFolder = query.children.firstOrNull { item ->
                    item is Folder && item.filePath.equals(targetSubPath, ignoreCase = true)
                } as? Folder
                matchingFolder?.musicFiles?.filterIsInstance<Song>().orEmpty()
                    .filter { song -> song.data.startsWith(dirPath, ignoreCase = true) }
            }
            bestDepth = cachedClean.length
            bestSongs = candidate
        }
        return bestSongs
    }

    private fun Song.folderPath() = data.substringBeforeLast("/", missingDelimiterValue = "")

    private fun mergeDistinctByPath(primary: List<Song>, secondary: List<Song>): List<Song> {
        if (secondary.isEmpty()) return primary
        val seen = HashSet<String>(primary.size * 2)
        val out = ArrayList<Song>(primary.size + secondary.size)
        for (song in primary) {
            if (song.data.isNotEmpty()) {
                seen.add(song.data.trimEnd('/').lowercase())
            }
            out.add(song)
        }
        for (song in secondary) {
            if (song.data.isEmpty()) continue
            val key = song.data.trimEnd('/').lowercase()
            if (seen.add(key)) {
                out.add(song)
            }
        }
        return out
    }
}
