package com.sakura.livephoto.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.sakura.livephoto.core.ConversionArtifact
import com.sakura.livephoto.core.LivePhotoException
import com.sakura.livephoto.core.LivePhotoErrors
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

data class SavedMedia(
    val uri: Uri,
    val displayName: String,
    val size: Long,
    val sha256: String,
    val dateTaken: Long?,
    val dateModifiedSeconds: Long?,
    val backingFileModifiedAt: Long?
)

object MediaStoreSaver {
    private const val RELATIVE_PATH = "DCIM/LivePhoto"

    fun save(
        context: Context,
        artifact: ConversionArtifact,
        captureTimeMillis: Long?
    ): SavedMedia {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, artifact.outputName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            captureTimeMillis?.let {
                put(MediaStore.Images.Media.DATE_TAKEN, it)
                put(MediaStore.Images.Media.DATE_MODIFIED, it / 1000L)
                put(MediaStore.Images.Media.DATE_ADDED, it / 1000L)
            }
        }
        val uri = resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            values
        ) ?: throw LivePhotoErrors.saveFailed("MediaStore refused to create an item")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                artifact.tempFile.inputStream().buffered(128 * 1024).use { input ->
                    input.copyTo(output, 128 * 1024)
                }
                output.flush()
            } ?: throw LivePhotoErrors.saveFailed("Cannot open MediaStore output")

            captureTimeMillis?.let { applyBackingFileTime(context, uri, it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val finalValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                    captureTimeMillis?.let {
                        put(MediaStore.Images.Media.DATE_TAKEN, it)
                        put(MediaStore.Images.Media.DATE_MODIFIED, it / 1000L)
                        put(MediaStore.Images.Media.DATE_ADDED, it / 1000L)
                    }
                }
                resolver.update(
                    uri,
                    finalValues,
                    null,
                    null
                )
            }
            return readBack(context, uri)
        } catch (error: Throwable) {
            resolver.delete(uri, null, null)
            if (error is LivePhotoException) throw error
            throw LivePhotoErrors.saveFailed(error.message)
        }
    }

    fun delete(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.delete(uri, null, null) > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun readBack(context: Context, uri: Uri): SavedMedia {
        val resolver = context.contentResolver
        var displayName = ""
        var size = -1L
        var dateTaken: Long? = null
        var dateModifiedSeconds: Long? = null
        var backingFileModifiedAt: Long? = null
        resolver.query(
            uri,
            arrayOf(
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.DATA
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                displayName = cursor.getString(0).orEmpty()
                if (!cursor.isNull(1)) size = cursor.getLong(1)
                if (!cursor.isNull(2)) dateTaken = cursor.getLong(2)
                if (!cursor.isNull(3)) dateModifiedSeconds = cursor.getLong(3)
                if (!cursor.isNull(4)) {
                    @Suppress("DEPRECATION")
                    File(cursor.getString(4)).takeIf(File::exists)?.let {
                        backingFileModifiedAt = it.lastModified()
                    }
                }
            }
        }
        val hash = resolver.openInputStream(uri)?.use(::sha256)
            ?: throw LivePhotoErrors.saveFailed("Cannot read the saved item")
        return SavedMedia(
            uri,
            displayName,
            size,
            hash,
            dateTaken,
            dateModifiedSeconds,
            backingFileModifiedAt
        )
    }

    private fun applyBackingFileTime(context: Context, uri: Uri, captureTimeMillis: Long): Boolean {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Images.Media.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) return false
                @Suppress("DEPRECATION")
                val file = File(cursor.getString(0))
                file.exists() && file.setLastModified(captureTimeMillis)
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
