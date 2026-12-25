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
import com.mardous.booming.extensions.files.getCanonicalPathSafe
import com.mardous.booming.util.StorageUtil
import java.io.File

interface SpecialRepository {
    suspend fun releaseYears(): List<ReleaseYear>
    suspend fun releaseYear(year: Int): ReleaseYear
    suspend fun songsByYear(year: Int, query: String?): List<Song>
    suspend fun musicFolders(): FileSystemQuery
    suspend fun folderByPath(path: String): Folder
    suspend fun songsByFolder(path: String, includeSubfolders: Boolean): List<Song>
    suspend fun songsByFolder(path: String, query: String): List<Song>
    suspend fun musicFilesInPath(path: String, recursiveSubfolders: Boolean = true): FileSystemQuery
}

class RealSpecialRepository(private val songRepository: RealSongRepository) : SpecialRepository {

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
            val dirPath = path.takeIf { it.endsWith("/") } ?: "$path/"
            val cursor = songRepository.makeSongCursor(
                selection = "${AudioColumns.DATA} LIKE ?",
                selectionValues = arrayOf("$dirPath%")
            )
            val msSongs = songRepository.songs(cursor)
            val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter {
                it.data.startsWith(dirPath, ignoreCase = true)
            }
            mergeDistinctByPath(msSongs, opusExtras)
        } else {
            songRepository.songs().filter { song -> path == song.folderPath() }
        }
        return with(SongSortMode.FolderSongs) { songs.sorted() }
    }

    override suspend fun songsByFolder(path: String, query: String): List<Song> {
        val pattern = RealSongRepository.generateSearchPattern(query)
        val cursor = songRepository.makeSongCursor(
            selection = pattern.first,
            selectionValues = pattern.second
        )
        val msSongs = songRepository.songs(cursor).filter { song ->
            path == song.folderPath()
        }
        val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter { song ->
            path == song.folderPath() && (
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
        val name = storageVolumes.firstNotNullOfOrNull {
            if (it.filePath == path) it.fileName else null
        } ?: path.trimEnd('/').substringAfterLast("/")
        val cursor = songRepository.makeSongCursor(
            "lower(${AudioColumns.DATA}) LIKE ?",
            arrayOf("${path.lowercase()}%")
        )
        val msSongs = songRepository.songs(cursor)
        val opusExtras = OpusFallbackScanner.getAllCachedSongs().filter { song ->
            song.data.startsWith(path, ignoreCase = true)
        }
        val allSongs = mergeDistinctByPath(msSongs, opusExtras)
        val parentPath = path.substringBeforeLast("/")
        if (allSongs.isEmpty()) {
            return FileSystemQuery(name, path, parentPath, emptyList())
        }
        val subFoldersMap = allSongs
            .mapNotNull { song ->
                val folderPath = song.folderPath()
                if (folderPath != path && folderPath.startsWith("$path/")) {
                    val relative = folderPath.removePrefix("$path/")
                    val firstSegment = relative.substringBefore("/")
                    if (firstSegment.isNotEmpty()) {
                        val normalized = "$path/${firstSegment.lowercase()}"
                        normalized to "$path/$firstSegment"
                    } else null
                } else null
            }
            .toMap()

        val subfolders = subFoldersMap.values.map { subPath ->
            val innerMusicFiles = if (recursiveSubfolders) {
                musicFilesInPath(subPath, recursiveSubfolders = false).children
            } else emptyList()

            Folder(subPath, innerMusicFiles)
        }

        val songsInThisFolder = allSongs.filter { it.folderPath().equals(path, ignoreCase = true) }

        val children = buildList {
            addAll(subfolders)
            addAll(songsInThisFolder)
        }.sortedWith(
            compareBy<FileSystemItem> { it is Song }.thenBy(sortingCollator()) { it.fileName }
        )

        return FileSystemQuery(name, path, parentPath, children)
    }

    private fun Song.folderPath() = data.substringBeforeLast("/", missingDelimiterValue = "")

    private fun mergeDistinctByPath(primary: List<Song>, secondary: List<Song>): List<Song> {
        if (secondary.isEmpty()) return primary
        val seen = HashSet<String>(primary.size * 2)
        val out = ArrayList<Song>(primary.size + secondary.size)
        for (song in primary) {
            if (song.data.isNotEmpty()) {
                seen.add(File(song.data).getCanonicalPathSafe())
            }
            out.add(song)
        }
        for (song in secondary) {
            if (song.data.isEmpty()) continue
            val key = File(song.data).getCanonicalPathSafe()
            if (seen.add(key)) {
                out.add(song)
            }
        }
        return out
    }
}
