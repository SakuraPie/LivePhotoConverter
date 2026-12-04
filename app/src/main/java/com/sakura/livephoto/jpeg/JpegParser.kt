package com.sakura.livephoto.jpeg

import com.sakura.livephoto.core.JpegLayout
import com.sakura.livephoto.core.JpegSegment
import com.sakura.livephoto.core.JpegSegmentType
import com.sakura.livephoto.core.LivePhotoErrors
import com.sakura.livephoto.core.readU16Big
import com.sakura.livephoto.core.startsWithBytes
import java.io.File
import java.io.RandomAccessFile

data class JpegMetadata(
    val segments: List<JpegSegment>,
    val sosOffset: Long
)

object JpegParser {
    private const val MARKER_PREFIX = 0xFF
    private const val SOI = 0xD8
    private const val EOI = 0xD9
    private const val SOS = 0xDA

    private val exifHeader = byteArrayOf(
        'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0
    )
    private val xmpHeader = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val mpfHeader = byteArrayOf(
        'M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0
    )
    private val iccHeader = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
    private val gainMapHeader =
        "urn:iso:std:iso:ts:21496:-1\u0000".toByteArray(Charsets.US_ASCII)

    fun readMetadata(file: File, limit: Long = file.length()): JpegMetadata {
        if (limit <= 2 || limit > file.length()) throw LivePhotoErrors.notJpeg()
        val segments = mutableListOf<JpegSegment>()
        var sosOffset = -1L
        RandomAccessFile(file, "r").use { raf ->
            if (raf.readUnsignedByte() != MARKER_PREFIX || raf.readUnsignedByte() != SOI) {
                throw LivePhotoErrors.notJpeg()
            }
            var position = 2L
            while (position + 1 < limit) {
                raf.seek(position)
                if (raf.readUnsignedByte() != MARKER_PREFIX) throw LivePhotoErrors.notJpeg()
                var markerCodePosition = position + 1
                raf.seek(markerCodePosition)
                var marker = raf.readUnsignedByte()
                while (marker == MARKER_PREFIX) {
                    markerCodePosition++
                    if (markerCodePosition >= limit) throw LivePhotoErrors.notJpeg()
                    raf.seek(markerCodePosition)
                    marker = raf.readUnsignedByte()
                }
                val markerPosition = markerCodePosition - 1
                if (marker == SOS) {
                    sosOffset = markerPosition
                    break
                }
                if (marker == EOI) break
                if (isStandaloneMarker(marker)) {
                    position = markerCodePosition + 1
                    continue
                }
                val lengthPosition = markerCodePosition + 1
                if (lengthPosition + 2 > limit) throw LivePhotoErrors.notJpeg()
                raf.seek(lengthPosition)
                val payloadLength = raf.readUnsignedShort() - 2
                if (payloadLength < 0) throw LivePhotoErrors.notJpeg()
                val payloadOffset = lengthPosition + 2
                val segmentEnd = payloadOffset + payloadLength
                if (segmentEnd > limit) throw LivePhotoErrors.notJpeg()
                val headerSize = minOf(payloadLength, 64)
                val header = ByteArray(headerSize)
                raf.seek(payloadOffset)
                raf.readFully(header)
                segments += JpegSegment(
                    type = classify(marker, header),
                    marker = marker,
                    offset = markerPosition,
                    payloadOffset = payloadOffset,
                    payloadLength = payloadLength,
                    endOffset = segmentEnd
                )
                position = segmentEnd
            }
        }
        if (sosOffset < 0) throw LivePhotoErrors.notJpeg()
        return JpegMetadata(segments, sosOffset)
    }

    fun parse(file: File, stillEnd: Long): JpegLayout {
        if (stillEnd <= 2 || stillEnd > file.length()) {
            throw LivePhotoErrors.notJpeg()
        }
        val segments = mutableListOf<JpegSegment>()
        var sosOffset = -1L

        RandomAccessFile(file, "r").use { raf ->
            if (raf.readUnsignedByte() != MARKER_PREFIX || raf.readUnsignedByte() != SOI) {
                throw LivePhotoErrors.notJpeg()
            }

            var position = 2L
            while (position + 1 < stillEnd) {
                raf.seek(position)
                if (raf.readUnsignedByte() != MARKER_PREFIX) {
                    throw LivePhotoErrors.notJpeg()
                }
                var markerCodePosition = position + 1
                raf.seek(markerCodePosition)
                var marker = raf.readUnsignedByte()
                while (marker == MARKER_PREFIX) {
                    markerCodePosition++
                    if (markerCodePosition >= stillEnd) throw LivePhotoErrors.notJpeg()
                    raf.seek(markerCodePosition)
                    marker = raf.readUnsignedByte()
                }
                val markerPosition = markerCodePosition - 1
                if (marker == EOI) throw LivePhotoErrors.notJpeg()

                if (marker == SOS) {
                    sosOffset = markerPosition
                    break
                }
                if (isStandaloneMarker(marker)) {
                    position = markerCodePosition + 1
                    continue
                }

                val lengthPosition = markerCodePosition + 1
                if (lengthPosition + 2 > stillEnd) throw LivePhotoErrors.notJpeg()
                raf.seek(lengthPosition)
                val payloadLength = raf.readUnsignedShort() - 2
                if (payloadLength < 0) throw LivePhotoErrors.notJpeg()
                val payloadOffset = lengthPosition + 2
                val segmentEnd = payloadOffset + payloadLength
                if (segmentEnd > stillEnd) throw LivePhotoErrors.notJpeg()

                val headerSize = minOf(payloadLength, 64)
                val header = ByteArray(headerSize)
                raf.seek(payloadOffset)
                raf.readFully(header)
                segments += JpegSegment(
                    type = classify(marker, header),
                    marker = marker,
                    offset = markerPosition,
                    payloadOffset = payloadOffset,
                    payloadLength = payloadLength,
                    endOffset = segmentEnd
                )
                position = segmentEnd
            }
        }

        if (sosOffset < 0) throw LivePhotoErrors.notJpeg()
        val primaryEoiEnd = findScanEnd(file, sosOffset, stillEnd)
        if (primaryEoiEnd >= stillEnd) {
            return JpegLayout(
                segments = segments,
                sosOffset = sosOffset,
                primaryEoiEnd = primaryEoiEnd,
                gainMapStart = null,
                gainMapEnd = null,
                gainMapLength = null
            )
        }

        if (primaryEoiEnd + 2 > stillEnd || !isSoi(file, primaryEoiEnd)) {
            throw LivePhotoErrors.mpfDamaged("Unexpected bytes after primary JPEG")
        }
        val gainMapStart = primaryEoiEnd
        val gainMapEnd = findJpegEnd(file, gainMapStart, stillEnd)

        return JpegLayout(
            segments = segments,
            sosOffset = sosOffset,
            primaryEoiEnd = primaryEoiEnd,
            gainMapStart = gainMapStart,
            gainMapEnd = gainMapEnd,
            gainMapLength = gainMapEnd - gainMapStart,
            gainMapTrailingLength = stillEnd - gainMapEnd
        )
    }

    private fun classify(marker: Int, header: ByteArray): JpegSegmentType {
        if (marker != 0xE1 && marker != 0xE2) return JpegSegmentType.OTHER
        return when {
            header.startsWithBytes(0, exifHeader) -> JpegSegmentType.EXIF
            header.startsWithBytes(0, xmpHeader) -> JpegSegmentType.XMP
            header.startsWithBytes(0, mpfHeader) -> JpegSegmentType.MPF
            header.startsWithBytes(0, iccHeader) -> JpegSegmentType.ICC
            header.startsWithBytes(0, gainMapHeader) -> JpegSegmentType.GAIN_MAP
            else -> JpegSegmentType.OTHER
        }
    }

    private fun isStandaloneMarker(marker: Int): Boolean =
        marker == 0x01 || marker in 0xD0..0xD7

    private fun isSoi(file: File, offset: Long): Boolean {
        if (offset + 2 > file.length()) return false
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readUnsignedByte() == MARKER_PREFIX && raf.readUnsignedByte() == SOI
        }
    }

    fun findJpegEnd(file: File, start: Long, limit: Long): Long {
        if (start + 2 > limit) throw LivePhotoErrors.notJpeg()
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            if (raf.readUnsignedByte() != MARKER_PREFIX || raf.readUnsignedByte() != SOI) {
                throw LivePhotoErrors.notJpeg()
            }
            var position = start + 2
            while (position + 1 < limit) {
                raf.seek(position)
                if (raf.readUnsignedByte() != MARKER_PREFIX) throw LivePhotoErrors.notJpeg()
                var markerCodePosition = position + 1
                raf.seek(markerCodePosition)
                var marker = raf.readUnsignedByte()
                while (marker == MARKER_PREFIX) {
                    markerCodePosition++
                    if (markerCodePosition >= limit) throw LivePhotoErrors.notJpeg()
                    raf.seek(markerCodePosition)
                    marker = raf.readUnsignedByte()
                }
                val markerPosition = markerCodePosition - 1
                if (marker == SOS) {
                    return findScanEnd(file, markerPosition, limit)
                }
                if (marker == EOI) return markerCodePosition + 1
                if (isStandaloneMarker(marker)) {
                    position = markerCodePosition + 1
                    continue
                }
                val lengthPosition = markerCodePosition + 1
                if (lengthPosition + 2 > limit) throw LivePhotoErrors.notJpeg()
                raf.seek(lengthPosition)
                val payloadLength = raf.readUnsignedShort() - 2
                if (payloadLength < 0) throw LivePhotoErrors.notJpeg()
                position = lengthPosition + 2 + payloadLength
                if (position > limit) throw LivePhotoErrors.notJpeg()
            }
        }
        throw LivePhotoErrors.notJpeg()
    }

    /**
     * Metadata before SOS may contain embedded JPEG thumbnails. Parse those segments first;
     * only the entropy-coded scan is searched for the final EOI marker.
     */
    private fun findScanEnd(file: File, start: Long, limit: Long): Long {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var previous = -1
            var position = start
            val buffer = ByteArray(64 * 1024)
            while (position < limit) {
                val wanted = minOf(buffer.size.toLong(), limit - position).toInt()
                val read = raf.read(buffer, 0, wanted)
                if (read <= 0) break
                for (index in 0 until read) {
                    val current = buffer[index].toInt() and 0xFF
                    if (previous == MARKER_PREFIX && current == EOI) {
                        return position + index + 1
                    }
                    previous = current
                }
                position += read
            }
        }
        throw LivePhotoErrors.notJpeg()
    }

    fun decodeSegmentPayload(file: File, segment: JpegSegment): ByteArray {
        if (segment.payloadLength > 65_533) {
            throw LivePhotoErrors.invalidXmp("JPEG metadata segment is too large")
        }
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(segment.payloadOffset)
            ByteArray(segment.payloadLength).also(raf::readFully)
        }
    }

    fun encodeSegment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        require(length <= 0xFFFF) { "JPEG segment exceeds 65535 bytes" }
        return ByteArray(payload.size + 4).also { result ->
            result[0] = MARKER_PREFIX.toByte()
            result[1] = marker.toByte()
            result[2] = ((length ushr 8) and 0xFF).toByte()
            result[3] = (length and 0xFF).toByte()
            payload.copyInto(result, 4)
        }
    }

}
