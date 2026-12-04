package com.sakura.livephoto.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.security.MessageDigest

data class ScannedDuplicatePhoto(
    val entry: DuplicateEntry,
    val uri: Uri
)

data class ScannedDuplicateGroup(
    val sha256: String,
    val photos: List<ScannedDuplicatePhoto>
) {
    val keeper: ScannedDuplicatePhoto get() = photos.first()
    val duplicates: List<ScannedDuplicatePhoto> get() = photos.drop(1)
}

data class DuplicateScanProgress(
    val processed: Int,
    val total: Int
)

data class DuplicateScanResult(
    val scannedPhotos: Int,
    val hashedCandidates: Int,
    val groups: List<ScannedDuplicateGroup>,
    val duplicatesToDelete: List<ScannedDuplicatePhoto>,
    val hashErrors: Int
)

object DuplicatePhotoScanner {
    fun scan(
        context: Context,
        onProgress: (DuplicateScanProgress) -> Unit,
        isCancelled: () -> Boolean
    ): DuplicateScanResult {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE
        )
        val indexed = mutableListOf<ScannedDuplicatePhoto>()
        resolver.query(
            collection,
            projection,
            "${MediaStore.Images.Media.SIZE}>0",
            null,
            "${MediaStore.Images.Media._ID} ASC"
        )?.use { cursor ->
            while (cursor.moveToNext() && !isCancelled()) {
                val mediaId = cursor.getLong(0)
                val displayName = cursor.getString(1) ?: "$mediaId"
                val size = cursor.getLong(2)
                indexed += ScannedDuplicatePhoto(
                    entry = DuplicateEntry(
                        mediaId = mediaId,
                        displayName = displayName,
                        fileSize = size,
                        sha256 = ""
                    ),
                    uri = ContentUris.withAppendedId(collection, mediaId)
                )
            }
        }

        val sizeCandidates = indexed
            .groupBy { it.entry.fileSize }
            .values
            .filter { it.size > 1 }
            .flatten()
        if (isCancelled()) {
            return DuplicateScanResult(indexed.size, 0, emptyList(), emptyList(), 0)
        }

        val hashed = ArrayList<ScannedDuplicatePhoto>(sizeCandidates.size)
        var errors = 0
        onProgress(DuplicateScanProgress(0, sizeCandidates.size))
        sizeCandidates.forEachIndexed { index, photo ->
            if (isCancelled()) {
                return DuplicateScanResult(indexed.size, index, emptyList(), emptyList(), errors)
            }
            val hash = try {
                resolver.openInputStream(photo.uri)?.use { input ->
                    sha256(input, isCancelled)
                }
            } catch (_: Exception) {
                null
            }
            if (hash == null) {
                errors++
            } else {
                hashed += photo.copy(entry = photo.entry.copy(sha256 = hash))
            }
            if ((index + 1) % 8 == 0 || index + 1 == sizeCandidates.size) {
                onProgress(DuplicateScanProgress(index + 1, sizeCandidates.size))
            }
        }
        if (isCancelled()) {
            return DuplicateScanResult(
                indexed.size,
                sizeCandidates.size,
                emptyList(),
                emptyList(),
                errors
            )
        }

        val selection = DuplicatePhotoSelector.select(hashed.map { it.entry })
        val photoBySha = hashed.groupBy { it.entry.sha256 }
        val groups = selection.groups.mapNotNull { group ->
            val photos = photoBySha[group.sha256]
                ?.sortedBy { it.entry.mediaId }
                ?: return@mapNotNull null
            ScannedDuplicateGroup(group.sha256, photos)
        }
        val deleteIds = selection.duplicatesToDelete.mapTo(mutableSetOf()) { it.mediaId }
        val duplicatesToDelete = groups
            .flatMap(ScannedDuplicateGroup::duplicates)
            .filter { it.entry.mediaId in deleteIds }
        return DuplicateScanResult(
            scannedPhotos = indexed.size,
            hashedCandidates = sizeCandidates.size,
            groups = groups,
            duplicatesToDelete = duplicatesToDelete,
            hashErrors = errors
        )
    }

    private fun sha256(
        input: java.io.InputStream,
        isCancelled: () -> Boolean
    ): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        while (true) {
            if (isCancelled()) return null
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
