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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import kotlinx.coroutines.sync.Semaphore
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Shared bounded artwork decode concurrency gate and lightweight persistent thumbnail disk cache
 * (`cacheDir/cover_thumbs_v1/`, capped at 64 MB LRU/mtime prune).
 *
 * Keeps Snapdragon 625 / 4 GB RAM scrolling smooth by:
 * - Capping parallel TagLib / MediaMetadataRetriever / BitmapFactory decodes to 3.
 * - Isolating list thumbnails (256px) from medium (512px) and full Now Playing covers (1024px).
 * - Serving subsequent scrolls and app restarts straight from compressed JPEG (85%) cache files.
 */
object CoverThumbCache {

    private const val CACHE_DIR_NAME = "cover_thumbs_v1"
    private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L // 64 MB
    private const val TARGET_CACHE_BYTES = 48L * 1024L * 1024L // Prune down to 48 MB
    private const val JPEG_QUALITY = 85
    private const val PRUNE_EVERY_WRITES = 32
    private const val MAX_PENDING_WRITES = 32

    const val BUCKET_LIST = 256
    const val BUCKET_MEDIUM = 512
    const val BUCKET_FULL = 1024

    /** Shared gate limiting concurrent native tag reads and bitmap decodes across all cover fetchers. */
    val decodeSemaphore = Semaphore(permits = 3)

    private val writesSincePrune = AtomicInteger(0)

    private val writeExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(MAX_PENDING_WRITES),
        ThreadFactory { runnable ->
            Thread(runnable, "CoverThumbWriter").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    fun resolveSizeBucket(reqWidthPx: Int?, reqHeightPx: Int?): Int {
        val w = reqWidthPx ?: 0
        val h = reqHeightPx ?: 0
        val maxReq = max(w, h)
        return when {
            maxReq <= 0 -> BUCKET_FULL
            maxReq <= 320 -> BUCKET_LIST
            maxReq <= 640 -> BUCKET_MEDIUM
            else -> BUCKET_FULL
        }
    }

    fun computeCacheKey(
        canonicalPath: String,
        fileSize: Long,
        lastModified: Long,
        sizeBucket: Int
    ): String {
        val payload = "$canonicalPath|$fileSize|$lastModified|$sizeBucket"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    fun getCacheFile(context: Context, key: String): File {
        val dir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
        return File(dir, "$key.jpg")
    }

    fun readBitmap(context: Context, key: String, allowHardware: Boolean = false): Bitmap? {
        val file = getCacheFile(context, key)
        if (!file.isFile || file.length() <= 0L) return null
        val useHardware = allowHardware && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = if (useHardware) Bitmap.Config.HARDWARE else Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
    }

    fun writeBitmap(context: Context, key: String, bitmap: Bitmap) {
        if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) return
        val appContext = context.applicationContext
        writeExecutor.execute {
            if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) return@execute
            var tmpFile: File? = null
            try {
                val dir = File(appContext.cacheDir, CACHE_DIR_NAME)
                if (!dir.exists() && !dir.mkdirs()) return@execute
                val target = File(dir, "$key.jpg")
                val tmp = File(dir, "$key.jpg.tmp")
                tmpFile = tmp
                val compressed = FileOutputStream(tmp).use { out ->
                    val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    if (ok) out.flush()
                    ok
                }
                if (!compressed) {
                    tmp.delete()
                    return@execute
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                if (writesSincePrune.incrementAndGet() >= PRUNE_EVERY_WRITES) {
                    writesSincePrune.set(0)
                    pruneIfNeeded(dir)
                }
            } catch (_: Throwable) {
                try {
                    tmpFile?.delete()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun clampToBucket(bitmap: Bitmap, sizeBucket: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val maxDim = max(w, h)
        if (sizeBucket <= 0 || maxDim <= sizeBucket) return bitmap
        val targetW: Int
        val targetH: Int
        if (w >= h) {
            targetW = sizeBucket
            targetH = max(1, (h.toLong() * sizeBucket / w).toInt())
        } else {
            targetH = sizeBucket
            targetW = max(1, (w.toLong() * sizeBucket / h).toInt())
        }
        val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }

    fun decodeSampledBytes(
        bytes: ByteArray,
        sizeBucket: Int
    ): Pair<Bitmap?, Boolean> {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW <= 0 || outH <= 0) return null to false

        var sampleSize = calculateInSampleSize(outW, outH, sizeBucket, sizeBucket)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        } catch (_: OutOfMemoryError) {
            sampleSize *= 2
            decodeOpts.inSampleSize = sampleSize
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
        } ?: return null to false
        val clampedBmp = clampToBucket(bmp, sizeBucket)
        val clamped = clampedBmp !== bmp
        return clampedBmp to (sampleSize > 1 || clamped)
    }

    fun decodeSampledFile(
        file: File,
        sizeBucket: Int
    ): Pair<Bitmap?, Boolean> {
        if (!file.isFile || file.length() <= 0L) return null to false
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW <= 0 || outH <= 0) return null to false

        var sampleSize = calculateInSampleSize(outW, outH, sizeBucket, sizeBucket)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = try {
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: OutOfMemoryError) {
            sampleSize *= 2
            decodeOpts.inSampleSize = sampleSize
            runCatching { BitmapFactory.decodeFile(file.absolutePath, decodeOpts) }.getOrNull()
        } ?: return null to false
        val clampedBmp = clampToBucket(bmp, sizeBucket)
        val clamped = clampedBmp !== bmp
        return clampedBmp to (sampleSize > 1 || clamped)
    }

    fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        reqHeight: Int
    ): Int {
        var inSampleSize = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfHeight = max(1, srcHeight / 2)
            val halfWidth = max(1, srcWidth / 2)
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    private fun pruneIfNeeded(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (total <= TARGET_CACHE_BYTES) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
