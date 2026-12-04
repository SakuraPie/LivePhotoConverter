package com.sakura.livephoto.jpeg

import com.sakura.livephoto.core.JpegLayout
import com.sakura.livephoto.core.JpegSegment
import com.sakura.livephoto.core.LivePhotoErrors
import com.sakura.livephoto.core.MpfImageEntry
import com.sakura.livephoto.core.MpfInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MpfParser {
    private const val TAG_NUMBER_OF_IMAGES = 0xB001
    private const val TAG_MP_ENTRY = 0xB002

    fun parse(file: File, layout: JpegLayout): MpfInfo? {
        val segment = layout.mpfSegment ?: return null
        val payload = JpegParser.decodeSegmentPayload(file, segment)
        if (payload.size < 14 || payload[0] != 'M'.code.toByte() ||
            payload[1] != 'P'.code.toByte() || payload[2] != 'F'.code.toByte() ||
            payload[3] != 0.toByte()
        ) {
            throw LivePhotoErrors.mpfDamaged("Invalid MPF identifier")
        }

        val tiffRelative = 4
        val byteOrder = when {
            payload[tiffRelative] == 'I'.code.toByte() &&
                payload[tiffRelative + 1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            payload[tiffRelative] == 'M'.code.toByte() &&
                payload[tiffRelative + 1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw LivePhotoErrors.mpfDamaged("Invalid MPF byte order")
        }
        val buffer = ByteBuffer.wrap(payload).order(byteOrder)
        if (buffer.getShort(tiffRelative + 2).toInt() and 0xFFFF != 42) {
            throw LivePhotoErrors.mpfDamaged("Invalid MPF TIFF header")
        }
        val ifdOffset = buffer.getInt(tiffRelative + 4).toLong() and 0xFFFFFFFFL
        val directory = tiffRelative + ifdOffset
        ensureRange(directory, 2, payload.size)
        val count = buffer.getShort(directory.toInt()).toInt() and 0xFFFF
        ensureRange(directory + 2, count * 12L + 4, payload.size)

        var numberOfImages: Int? = null
        var entryBytes: ByteArray? = null
        repeat(count) { index ->
            val entry = directory + 2 + index * 12L
            val tag = buffer.getShort(entry.toInt()).toInt() and 0xFFFF
            val type = buffer.getShort((entry + 2).toInt()).toInt() and 0xFFFF
            val valueCount = buffer.getInt((entry + 4).toInt()).toLong() and 0xFFFFFFFFL
            val valueOrOffset = buffer.getInt((entry + 8).toInt()).toLong() and 0xFFFFFFFFL
            when (tag) {
                TAG_NUMBER_OF_IMAGES -> {
                    if (type != 4 || valueCount != 1L) {
                        throw LivePhotoErrors.mpfDamaged("Invalid MPF image count")
                    }
                    numberOfImages = valueOrOffset.toInt()
                }

                TAG_MP_ENTRY -> {
                    if (type != 7 || valueCount % 16L != 0L || valueCount == 0L) {
                        throw LivePhotoErrors.mpfDamaged("Invalid MPF entry table")
                    }
                    val dataOffset = if (valueCount <= 4) entry + 8 else tiffRelative + valueOrOffset
                    ensureRange(dataOffset, valueCount, payload.size)
                    entryBytes = payload.copyOfRange(
                        dataOffset.toInt(),
                        (dataOffset + valueCount).toInt()
                    )
                }
            }
        }

        val images = numberOfImages ?: throw LivePhotoErrors.mpfDamaged("Missing image count")
        val entriesRaw = entryBytes ?: throw LivePhotoErrors.mpfDamaged("Missing MP entries")
        val entryCount = entriesRaw.size / 16
        if (entryCount != images) throw LivePhotoErrors.mpfDamaged("MP entry count mismatch")

        val entriesBuffer = ByteBuffer.wrap(entriesRaw).order(byteOrder)
        val entries = List(entryCount) { index ->
            val offset = index * 16
            val size = entriesBuffer.getInt(offset + 4).toLong() and 0xFFFFFFFFL
            val dataOffset = entriesBuffer.getInt(offset + 8).toLong() and 0xFFFFFFFFL
            MpfImageEntry(size = size, dataOffset = dataOffset)
        }
        val info = MpfInfo(numberOfImages = images, entries = entries)
        validateAgainstLayout(file, segment, tiffRelative, info, layout)
        return info
    }

    /**
     * Keeps the GainMap pointer valid when a rewritten metadata segment after MPF changes size.
     * The MP Entry offset is relative to the MP Endian field.
     */
    fun adjustSecondImageOffset(payload: ByteArray, adjustment: Long): ByteArray {
        if (adjustment == 0L) return payload
        if (payload.size < 14) throw LivePhotoErrors.mpfDamaged("MPF payload is truncated")
        val tiffRelative = 4
        val littleEndian = when {
            payload[tiffRelative] == 'I'.code.toByte() &&
                payload[tiffRelative + 1] == 'I'.code.toByte() -> true
            payload[tiffRelative] == 'M'.code.toByte() &&
                payload[tiffRelative + 1] == 'M'.code.toByte() -> false
            else -> throw LivePhotoErrors.mpfDamaged("Invalid MPF byte order")
        }
        val order = if (littleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val buffer = ByteBuffer.wrap(payload).order(order)
        val ifdOffset = buffer.getInt(tiffRelative + 4).toLong() and 0xFFFFFFFFL
        val directory = tiffRelative + ifdOffset
        ensureRange(directory, 2, payload.size)
        val count = buffer.getShort(directory.toInt()).toInt() and 0xFFFF
        ensureRange(directory + 2, count * 12L + 4, payload.size)

        repeat(count) { index ->
            val entry = directory + 2 + index * 12L
            val tag = buffer.getShort(entry.toInt()).toInt() and 0xFFFF
            val type = buffer.getShort((entry + 2).toInt()).toInt() and 0xFFFF
            val valueCount = buffer.getInt((entry + 4).toInt()).toLong() and 0xFFFFFFFFL
            if (tag == TAG_MP_ENTRY) {
                if (type != 7 || valueCount < 32 || valueCount % 16L != 0L) {
                    throw LivePhotoErrors.mpfDamaged("Invalid MP entry table")
                }
                val valueOrOffset =
                    buffer.getInt((entry + 8).toInt()).toLong() and 0xFFFFFFFFL
                val dataOffset = if (valueCount <= 4) entry + 8 else tiffRelative + valueOrOffset
                ensureRange(dataOffset, valueCount, payload.size)
                val secondOffsetField = dataOffset + 16 + 8
                ensureRange(secondOffsetField, 4, payload.size)
                val previous = buffer.getInt(secondOffsetField.toInt()).toLong() and 0xFFFFFFFFL
                val updated = previous + adjustment
                if (updated < 0 || updated > 0xFFFFFFFFL) {
                    throw LivePhotoErrors.mpfDamaged("Adjusted MPF offset is out of range")
                }
                val result = payload.copyOf()
                ByteBuffer.wrap(result).order(order).putInt(secondOffsetField.toInt(), updated.toInt())
                return result
            }
        }
        throw LivePhotoErrors.mpfDamaged("Missing MP entries")
    }

    private fun validateAgainstLayout(
        file: File,
        segment: JpegSegment,
        tiffRelative: Int,
        info: MpfInfo,
        layout: JpegLayout
    ) {
        if (info.numberOfImages == 1 && layout.gainMapStart == null) return
        if (info.numberOfImages != 2 || info.entries.size != 2) {
            throw LivePhotoErrors.mpfDamaged("Expected two MPF images")
        }
        val gainMapStart = layout.gainMapStart
            ?: throw LivePhotoErrors.mpfDamaged("MPF references a missing GainMap")
        val gainMapLength = layout.gainMapLength
            ?: throw LivePhotoErrors.mpfDamaged("Missing GainMap length")
        val tiffStart = segment.payloadOffset + tiffRelative
        val calculatedSecondStart = tiffStart + info.entries[1].dataOffset
        if (calculatedSecondStart != gainMapStart) {
            throw LivePhotoErrors.mpfDamaged(
                "MPF GainMap offset mismatch: $calculatedSecondStart != $gainMapStart"
            )
        }
        if (info.entries[1].size != gainMapLength) {
            throw LivePhotoErrors.mpfDamaged(
                "MPF GainMap size mismatch: ${info.entries[1].size} != $gainMapLength"
            )
        }
        if (info.entries[0].size <= 0 || info.entries[0].size > file.length()) {
            throw LivePhotoErrors.mpfDamaged("Invalid primary image size")
        }
    }

    private fun ensureRange(offset: Long, length: Long, total: Int) {
        if (offset < 0 || length < 0 || offset + length > total) {
            throw LivePhotoErrors.mpfDamaged("MPF data is outside its JPEG segment")
        }
    }
}
