package com.mardous.booming.coil.fetcher

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.util.Log
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.request.bitmapConfig
import coil3.size.Dimension
import com.kyant.taglib.TagLib
import com.mardous.booming.coil.model.AudioCover
import com.mardous.booming.coil.util.AudioCoverUtils
import com.mardous.booming.coil.util.CoverThumbCache
import com.mardous.booming.core.storage.StorageAccessManager
import com.mardous.booming.data.model.network.NetworkFeature
import com.mardous.booming.data.repository.Repository
import com.mardous.booming.extensions.media.asAlbumCoverUri
import com.mardous.booming.extensions.media.isArtistNameUnknown
import com.mardous.booming.util.ImageSize
import com.mardous.booming.util.PREFERRED_IMAGE_SIZE
import com.mardous.booming.util.Preferences.requireString
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withPermit
import okio.IOException
import okio.buffer
import okio.source
import org.jaudiotagger.audio.AudioFileIO
import java.io.File
import kotlin.coroutines.coroutineContext

class AudioCoverFetcher(
    private val loader: ImageLoader,
    private val options: Options,
    private val repository: Repository,
    private val storageAccessManager: StorageAccessManager,
    private val cover: AudioCover,
    private val imageSize: String
) : Fetcher {

    private val contentResolver get() = options.context.contentResolver

    override suspend fun fetch(): FetchResult? {
        coroutineContext.ensureActive()

        // For album views only, honor MediaStore albumart when the user explicitly disabled
        // ignoring MediaStore. For individual songs (Folders, lists, Mini-Player, Now Playing),
        // NEVER fall back to shared albumart/<album_id> thumbnails because tracks sharing an
        // empty/generic ALBUM tag collide onto the wrong cover image on API 27.
        if (cover.isAlbum && !cover.isIgnoreMediaStore) {
            val albumStream = try {
                contentResolver.openInputStream(cover.albumId.asAlbumCoverUri())
            } catch (e: IOException) {
                Log.e(TAG, "Unable to open MediaStore album art for ${cover.path}", e)
                null
            } catch (e: SecurityException) {
                Log.e(TAG, "Permission denied for MediaStore album art ${cover.path}", e)
                null
            }
            if (albumStream != null) {
                return SourceFetchResult(
                    source = ImageSource(
                        source = albumStream.source().buffer(),
                        fileSystem = options.fileSystem,
                        metadata = null
                    ),
                    mimeType = null,
                    dataSource = DataSource.DISK
                )
            }
        }

        // 1. Track's own embedded artwork with persistent size-bucketed disk cache (256/512/1024px)
        //    and bounded decode concurrency (max 2 parallel native tag reads on API 27).
        val reqWidth = (options.size.width as? Dimension.Pixels)?.px
        val reqHeight = (options.size.height as? Dimension.Pixels)?.px
        val sizeBucket = CoverThumbCache.resolveSizeBucket(reqWidth, reqHeight)
        val thumbCacheKey = if (cover.path.isNotEmpty()) {
            val canonical = runCatching { File(cover.path).canonicalPath }.getOrDefault(cover.path)
            CoverThumbCache.computeCacheKey(
                canonicalPath = canonical,
                fileSize = cover.fileSize,
                lastModified = cover.lastModified,
                sizeBucket = sizeBucket
            )
        } else null

        val allowHardware = options.bitmapConfig == Bitmap.Config.HARDWARE
        if (thumbCacheKey != null) {
            CoverThumbCache.readBitmap(options.context, thumbCacheKey, allowHardware = allowHardware)?.let { cached ->
                return ImageFetchResult(
                    image = cached.asImage(),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            }
        }

        coroutineContext.ensureActive()
        val decoded = CoverThumbCache.decodeSemaphore.withPermit {
            coroutineContext.ensureActive()
            val embeddedBytes = try {
                readEmbeddedArtworkBytes()
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to read embedded artwork for ${cover.path}", t)
                null
            }
            coroutineContext.ensureActive()
            if (embeddedBytes != null && embeddedBytes.isNotEmpty()) {
                CoverThumbCache.decodeSampledBytes(embeddedBytes, sizeBucket)
            } else {
                null to false
            }
        }
        val bitmap = decoded.first
        if (bitmap != null) {
            if (thumbCacheKey != null && !bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE) {
                CoverThumbCache.writeBitmap(options.context, thumbCacheKey, bitmap)
            }
            return ImageFetchResult(
                image = bitmap.asImage(),
                isSampled = decoded.second,
                dataSource = DataSource.DISK
            )
        }

        // 2. Folder cover file (cover.jpg / folder.jpg / album.jpg) if enabled.
        val folderStream = try {
            AudioCoverUtils.fallback(storageAccessManager, cover.path, cover.isUseFolderArt)
        } catch (e: IOException) {
            Log.e(TAG, "Unable to decode folder cover image for ${cover.path}", e)
            null
        }
        if (folderStream != null) {
            return SourceFetchResult(
                source = ImageSource(
                    source = folderStream.source().buffer(),
                    fileSystem = options.fileSystem,
                    metadata = null
                ),
                mimeType = null,
                dataSource = DataSource.DISK
            )
        }

        // 3. Online Deezer artwork fallback (existing behavior when enabled).
        if (!cover.artistName.isArtistNameUnknown() &&
            NetworkFeature.Images.Albums.isEnabled
        ) {
            val imageUrl = if (cover.isAlbum) {
                repository.deezerAlbum(cover.artistName, cover.albumName)?.getBestImage(cover.albumName, imageSize)
                    ?: repository.deezerTrack(cover.artistName, cover.title)?.getBestImage(imageSize)
            } else {
                repository.deezerTrack(cover.artistName, cover.title)?.getBestImage(imageSize)
            }
            if (imageUrl != null) {
                val data = loader.components.map(imageUrl, options)
                val output = loader.components.newFetcher(data, options, loader)
                val (fetcher) = checkNotNull(output) { "no supported fetcher for $imageUrl" }
                return fetcher.fetch()
            }
        }

        // 4. Safe placeholder (Coil shows configured placeholder/error drawable).
        return null
    }

    private suspend fun readEmbeddedArtworkBytes(): ByteArray? {
        // Primary: TagLib supports ID3v2 APIC (MP3), FLAC PICTURE, and Ogg/Opus METADATA_BLOCK_PICTURE.
        val tagLibBytes = readWithTagLib()
        if (tagLibBytes != null && tagLibBytes.isNotEmpty()) {
            return tagLibBytes
        }
        coroutineContext.ensureActive()

        // Secondary: MediaMetadataRetriever (always released in finally to prevent native FD leaks on API 27).
        val mmrBytes = readWithMediaMetadataRetriever()
        if (mmrBytes != null && mmrBytes.isNotEmpty()) {
            return mmrBytes
        }
        coroutineContext.ensureActive()

        // Tertiary: JAudioTagger fallback for edge-case containers/tags on API 27.
        return readWithJAudioTagger()
    }

    private fun readWithTagLib(): ByteArray? {
        val file = cover.path.takeIf { it.isNotEmpty() }?.let(::File)
        val pfd = try {
            if (cover.uri.scheme == "file" && file != null && file.isFile) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                contentResolver.openFileDescriptor(cover.uri, "r")
                    ?: if (file != null && file.isFile) {
                        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    } else null
            }
        } catch (_: Throwable) {
            if (file != null && file.isFile) {
                runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
            } else null
        } ?: return null

        return pfd.use { fd ->
            runCatching {
                TagLib.getFrontCover(fd.dup().detachFd())?.data
            }.getOrNull()
        }
    }

    private fun readWithMediaMetadataRetriever(): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            val file = cover.path.takeIf { it.isNotEmpty() }?.let(::File)
            if (file != null && file.isFile) {
                retriever.setDataSource(file.absolutePath)
            } else {
                retriever.setDataSource(options.context, cover.uri)
            }
            retriever.embeddedPicture
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readWithJAudioTagger(): ByteArray? {
        val path = cover.path
        if (path.isEmpty()) return null
        val file = File(path)
        if (!file.isFile) return null
        return runCatching {
            AudioFileIO.read(file)?.tag?.firstArtwork?.binaryData
        }.getOrNull()
    }

    class Factory(
        private val preferences: SharedPreferences,
        private val repository: Repository,
        private val storageAccessManager: StorageAccessManager
    ) : Fetcher.Factory<AudioCover> {
        override fun create(
            data: AudioCover,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher {
            return AudioCoverFetcher(
                loader = imageLoader,
                options = options,
                repository = repository,
                storageAccessManager = storageAccessManager,
                cover = data,
                imageSize = preferences.requireString(PREFERRED_IMAGE_SIZE, ImageSize.MEDIUM)
            )
        }
    }

    companion object {
        private const val TAG = "AudioCoverFetcher"

        internal fun calculateInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            reqWidth: Int,
            reqHeight: Int
        ): Int = CoverThumbCache.calculateInSampleSize(srcWidth, srcHeight, reqWidth, reqHeight)
    }
}
