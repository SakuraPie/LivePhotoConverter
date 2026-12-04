package com.sakura.livephoto.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.sakura.livephoto.core.GalleryCandidateProbe
import com.sakura.livephoto.core.LivePhotoInputLayout
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class GalleryCandidate(
    val uri: Uri,
    val fileName: String,
    val fileSize: Long
)

data class GalleryScanProgress(
    val scanned: Int,
    val total: Int
)

data class GalleryScanResult(
    val candidates: List<GalleryCandidate>,
    val scanned: Int,
    val errors: Int,
    val skippedNative: Int
)

object GalleryScanner {
    fun scan(
        context: Context,
        skipLayout: LivePhotoInputLayout? = null,
        onProgress: (GalleryScanProgress) -> Unit,
        isCancelled: () -> Boolean
    ): GalleryScanResult {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE
        )
        val selection = "${MediaStore.Images.Media.MIME_TYPE} IN (?, ?)"
        val args = arrayOf("image/jpeg", "image/jpg")

        resolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
        )?.use { cursor ->
            val total = cursor.count.coerceAtLeast(0)
            var scanned = 0
            var errors = 0
            var skippedNative = 0
            val candidates = ArrayList<GalleryCandidate>()
            while (cursor.moveToNext() && !isCancelled()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: "$id.jpg"
                val size = if (cursor.isNull(2)) -1L else cursor.getLong(2)
                val uri = ContentUris.withAppendedId(collection, id)
                val layout = try {
                    isSupportedLivePhoto(context, uri, size)
                } catch (_: Exception) {
                    errors++
                    null
                }
                if (layout == skipLayout) {
                    skippedNative++
                } else if (layout != null) {
                    candidates += GalleryCandidate(uri, name, size)
                }
                scanned++
                if (scanned == total || scanned % 16 == 0) {
                    onProgress(GalleryScanProgress(scanned, total))
                }
            }
            if (scanned < total) {
                onProgress(GalleryScanProgress(scanned, total))
            }
            return GalleryScanResult(candidates, scanned, errors, skippedNative)
        }
        return GalleryScanResult(emptyList(), 0, 0, 0)
    }

    private fun isSupportedLivePhoto(
        context: Context,
        uri: Uri,
        mediaSize: Long
    ): LivePhotoInputLayout? {
        val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: return null
        descriptor.use {
            val length = if (descriptor.length >= 0) descriptor.length else mediaSize
            if (length < 68) return null
            ParcelFileDescriptor.dup(descriptor.fileDescriptor).use { duplicate ->
                FileInputStream(duplicate.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    return GalleryCandidateProbe.detectLayout(length) { offset, size ->
                        readAt(channel, descriptor.startOffset + offset, size)
                    }
                }
            }
        }
    }

    private fun readAt(channel: FileChannel, position: Long, size: Int): ByteArray {
        if (position < 0) throw IllegalArgumentException("negative position")
        val buffer = ByteBuffer.allocate(size)
        channel.position(position)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) <= 0) {
                throw IllegalArgumentException("unexpected EOF")
            }
        }
        return buffer.array()
    }
}
