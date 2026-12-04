package com.sakura.livephoto.jpeg

import com.sakura.livephoto.core.LivePhotoErrors
object ExifRewriter {
    private const val TAG_EXIF_IFD = 0x8769
    private const val TAG_XIAOMI_MOTION_PHOTO = 0x8897
    private const val TYPE_LONG = 4
    private val exifHeader = byteArrayOf(
        'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0
    )

    fun addXiaomiMotionPhotoTag(payload: ByteArray): ByteArray {
        return setXiaomiMotionPhotoTag(payload, enabled = true)
    }

    fun setXiaomiMotionPhotoTag(payload: ByteArray, enabled: Boolean): ByteArray {
        val tiff = if (payload.startsWith(exifHeader)) {
            payload.copyOfRange(exifHeader.size, payload.size)
        } else {
            payload.copyOf()
        }
        val rewritten = TiffEditor(tiff).setXiaomiTag(enabled)
        if (rewritten.size + exifHeader.size > 65_533) {
            throw LivePhotoErrors.invalidExif("Exif exceeds the APP1 limit")
        }
        return exifHeader + rewritten
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private data class DirectoryEntry(
        val offset: Int,
        val bytes: ByteArray
    )

    private data class Directory(
        val offset: Int,
        val entries: List<DirectoryEntry>,
        val nextOffset: Long
    ) {
        val count: Int get() = entries.size
    }

    private class TiffEditor(private val original: ByteArray) {
        private val littleEndian: Boolean
        private val reading: EndianReader
        private val writing: EndianWriter

        init {
            if (original.size < 8) throw LivePhotoErrors.invalidExif("TIFF header is truncated")
            littleEndian = when {
                original[0] == 'I'.code.toByte() && original[1] == 'I'.code.toByte() -> true
                original[0] == 'M'.code.toByte() && original[1] == 'M'.code.toByte() -> false
                else -> throw LivePhotoErrors.invalidExif("Invalid TIFF byte order")
            }
            reading = EndianReader(original, littleEndian)
            writing = EndianWriter(littleEndian)
            if (reading.u16(2) != 42) throw LivePhotoErrors.invalidExif("Invalid TIFF magic")
        }

        fun setXiaomiTag(enabled: Boolean): ByteArray {
            val ifd0Offset = reading.u32(4)
            if (ifd0Offset > Int.MAX_VALUE) throw LivePhotoErrors.invalidExif("IFD0 is too large")
            val ifd0 = readDirectory(ifd0Offset.toInt())
            val exifPointer = ifd0.entries.firstOrNull { tagOf(it.bytes) == TAG_EXIF_IFD }

            val exifDirectory = if (exifPointer != null) {
                val offset = reading.u32(exifPointer.offset + 8)
                if (offset <= 0 || offset > Int.MAX_VALUE) {
                    throw LivePhotoErrors.invalidExif("Invalid ExifIFD pointer")
                }
                readDirectory(offset.toInt())
            } else {
                null
            }
            if (!enabled &&
                (exifDirectory == null ||
                    exifDirectory.entries.none { tagOf(it.bytes) == TAG_XIAOMI_MOTION_PHOTO })
            ) {
                return original
            }

            val newExifOffset = alignedSize(original.size)
            val updatedExif = rebuildDirectory(
                directory = exifDirectory,
                append = if (enabled) xiaomiEntry() else null,
                removeTag = if (enabled) null else TAG_XIAOMI_MOTION_PHOTO
            )
            val withExif = original.copyOf(newExifOffset + updatedExif.size)
            updatedExif.copyInto(withExif, newExifOffset)

            if (exifPointer != null) {
                writing.u32(withExif, exifPointer.offset + 8, newExifOffset.toLong())
                return withExif
            }

            val updatedIfd0 = rebuildDirectory(
                directory = ifd0,
                append = pointerEntry(TAG_EXIF_IFD, newExifOffset.toLong()),
                removeTag = null
            )
            val newIfd0Offset = alignedSize(withExif.size)
            val result = withExif.copyOf(newIfd0Offset + updatedIfd0.size)
            updatedIfd0.copyInto(result, newIfd0Offset)
            writing.u32(result, 4, newIfd0Offset.toLong())
            return result
        }

        private fun readDirectory(offset: Int): Directory {
            if (offset < 8 || offset + 2 > original.size) {
                throw LivePhotoErrors.invalidExif("IFD offset is outside Exif")
            }
            val count = reading.u16(offset)
            if (count > 4096) throw LivePhotoErrors.invalidExif("IFD entry count is invalid")
            val entriesEnd = offset.toLong() + 2 + count * 12L + 4
            if (entriesEnd > original.size) throw LivePhotoErrors.invalidExif("IFD is truncated")
            val entries = List(count) { index ->
                val start = offset + 2 + index * 12
                DirectoryEntry(start, original.copyOfRange(start, start + 12))
            }
            val next = reading.u32(offset + 2 + count * 12)
            return Directory(offset = offset, entries = entries, nextOffset = next)
        }

        private fun rebuildDirectory(
            directory: Directory?,
            append: DirectoryEntry?,
            removeTag: Int?
        ): ByteArray {
            val entries = directory?.entries.orEmpty()
                .filter { removeTag == null || tagOf(it.bytes) != removeTag }
                .toMutableList()
            if (append != null) {
                val tag = tagOf(append.bytes)
                val existingIndex = entries.indexOfFirst { tagOf(it.bytes) == tag }
                if (existingIndex >= 0) {
                    entries[existingIndex] = append
                } else {
                    entries += append
                }
            }
            entries.sortBy { tagOf(it.bytes) }

            val directorySize = 2 + entries.size * 12 + 4
            val output = ByteArray(directorySize)
            writing.u16(output, 0, entries.size)
            entries.forEachIndexed { index, entry ->
                entry.bytes.copyInto(output, 2 + index * 12)
            }
            writing.u32(output, 2 + entries.size * 12, directory?.nextOffset ?: 0)
            return output
        }

        private fun xiaomiEntry(): DirectoryEntry =
            pointerEntry(TAG_XIAOMI_MOTION_PHOTO, 1)

        private fun pointerEntry(tag: Int, value: Long): DirectoryEntry =
            DirectoryEntry(
                offset = -1,
                bytes = ByteArray(12).also { entry ->
                    writing.u16(entry, 0, tag)
                    writing.u16(entry, 2, TYPE_LONG)
                    writing.u32(entry, 4, 1)
                    writing.u32(entry, 8, value)
                }
            )

        private fun tagOf(entry: ByteArray): Int {
            val first = entry[0].toInt() and 0xFF
            val second = entry[1].toInt() and 0xFF
            return if (littleEndian) (second shl 8) or first else (first shl 8) or second
        }

        private fun alignedSize(value: Int): Int = if (value % 2 == 0) value else value + 1
    }

    private class EndianReader(
        private val bytes: ByteArray,
        private val littleEndian: Boolean
    ) {
        fun u16(offset: Int): Int {
            ensure(offset, 2)
            val first = bytes[offset].toInt() and 0xFF
            val second = bytes[offset + 1].toInt() and 0xFF
            return if (littleEndian) (second shl 8) or first else (first shl 8) or second
        }

        fun u32(offset: Int): Long {
            ensure(offset, 4)
            return if (littleEndian) {
                (bytes[offset].toLong() and 0xFF) or
                    ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
                    ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
                    ((bytes[offset + 3].toLong() and 0xFF) shl 24)
            } else {
                ((bytes[offset].toLong() and 0xFF) shl 24) or
                    ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                    ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                    (bytes[offset + 3].toLong() and 0xFF)
            }
        }

        private fun ensure(offset: Int, length: Int) {
            if (offset < 0 || offset + length > bytes.size) {
                throw LivePhotoErrors.invalidExif("Exif value is outside its segment")
            }
        }
    }

    private class EndianWriter(private val littleEndian: Boolean) {
        fun u16(bytes: ByteArray, offset: Int, value: Int) {
            require(offset >= 0 && offset + 2 <= bytes.size)
            if (littleEndian) {
                bytes[offset] = (value and 0xFF).toByte()
                bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            } else {
                bytes[offset] = ((value ushr 8) and 0xFF).toByte()
                bytes[offset + 1] = (value and 0xFF).toByte()
            }
        }

        fun u32(bytes: ByteArray, offset: Int, value: Long) {
            require(offset >= 0 && offset + 4 <= bytes.size)
            if (littleEndian) {
                repeat(4) { index ->
                    bytes[offset + index] = ((value ushr (index * 8)) and 0xFF).toByte()
                }
            } else {
                repeat(4) { index ->
                    bytes[offset + 3 - index] = ((value ushr (index * 8)) and 0xFF).toByte()
                }
            }
        }
    }
}
