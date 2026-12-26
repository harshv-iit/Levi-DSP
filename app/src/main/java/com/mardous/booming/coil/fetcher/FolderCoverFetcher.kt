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

package com.mardous.booming.coil.fetcher

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import coil3.request.bitmapConfig
import coil3.size.Dimension
import com.kyant.taglib.TagLib
import com.mardous.booming.coil.util.CoverThumbCache
import com.mardous.booming.coil.util.FolderCoverResolver
import com.mardous.booming.data.model.Folder
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jaudiotagger.audio.AudioFileIO
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Coil fetcher for [Folder] rows that performs bounded recursive subfolder artwork discovery
 * off the main thread (`Dispatchers.IO` via Coil).
 *
 * Uses a dedicated [dfsSemaphore] for directory traversal so recursive folder walks never starve
 * [CoverThumbCache.decodeSemaphore] used by normal artwork decodes. No nested semaphore acquires.
 */
class FolderCoverFetcher(
    private val options: Options,
    private val folder: Folder
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        coroutineContext.ensureActive()
        val reqW = (options.size.width as? Dimension.Pixels)?.px
        val reqH = (options.size.height as? Dimension.Pixels)?.px
        val sizeBucket = CoverThumbCache.resolveSizeBucket(reqW, reqH)

        // Dedicated traversal semaphore — never holds CoverThumbCache.decodeSemaphore during DFS.
        val resolved = dfsSemaphore.withPermit {
            coroutineContext.ensureActive()
            FolderCoverResolver.resolve(options.context, folder.filePath)
        }
        if (!resolved.hasArtwork) return null

        val targetFile = File(resolved.path)
        val canonicalPath = runCatching { targetFile.canonicalPath }.getOrDefault(resolved.path)
        val thumbKey = CoverThumbCache.computeCacheKey(
            canonicalPath = canonicalPath,
            fileSize = resolved.fileSize,
            lastModified = resolved.fileLastModified,
            sizeBucket = sizeBucket
        )

        // Serve straight from persistent thumbnail disk cache if present.
        val allowHardware = options.bitmapConfig == Bitmap.Config.HARDWARE
        CoverThumbCache.readBitmap(options.context, thumbKey, allowHardware = allowHardware)?.let { cached ->
            return ImageFetchResult(
                image = cached.asImage(),
                isSampled = true,
                dataSource = DataSource.DISK
            )
        }

        coroutineContext.ensureActive()
        val decoded = CoverThumbCache.decodeSemaphore.withPermit {
            coroutineContext.ensureActive()
            when (resolved.kind) {
                FolderCoverResolver.Kind.COVER_FILE -> {
                    CoverThumbCache.decodeSampledFile(targetFile, sizeBucket)
                }

                FolderCoverResolver.Kind.AUDIO_FILE -> {
                    val bytes = readEmbeddedArtBytes(targetFile)
                    if (bytes != null && bytes.isNotEmpty()) {
                        CoverThumbCache.decodeSampledBytes(bytes, sizeBucket)
                    } else {
                        null to false
                    }
                }

                FolderCoverResolver.Kind.NONE -> null to false
            }
        }

        val bitmap = decoded.first ?: return null
        if (!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE) {
            CoverThumbCache.writeBitmap(options.context, thumbKey, bitmap)
        }
        return ImageFetchResult(
            image = bitmap.asImage(),
            isSampled = decoded.second,
            dataSource = DataSource.DISK
        )
    }

    private fun readEmbeddedArtBytes(file: File): ByteArray? {
        val tagLibBytes = runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                TagLib.getFrontCover(pfd.dup().detachFd())?.data
            }
        }.getOrNull()
        if (tagLibBytes != null && tagLibBytes.isNotEmpty()) return tagLibBytes

        val mmr = MediaMetadataRetriever()
        val mmrBytes = try {
            mmr.setDataSource(file.absolutePath)
            mmr.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
        if (mmrBytes != null && mmrBytes.isNotEmpty()) return mmrBytes

        return runCatching {
            AudioFileIO.read(file)?.tag?.firstArtwork?.binaryData
        }.getOrNull()
    }

    class Factory : Fetcher.Factory<Folder> {
        override fun create(
            data: Folder,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = FolderCoverFetcher(options, data)
    }

    companion object {
        /** Separate from [CoverThumbCache.decodeSemaphore] so DFS walks never starve artwork decodes. */
        private val dfsSemaphore = Semaphore(permits = 2)
    }
}
