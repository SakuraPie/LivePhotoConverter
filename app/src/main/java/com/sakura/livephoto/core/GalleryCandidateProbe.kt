package com.sakura.livephoto.core

import com.sakura.livephoto.jpeg.XmpRewriter

object GalleryCandidateProbe {
    private val xmpHeader = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)

    fun isSupported(
        fileLength: Long,
        readAt: (offset: Long, size: Int) -> ByteArray
    ): Boolean = detectLayout(fileLength, readAt) != null

    fun detectLayout(
        fileLength: Long,
        readAt: (offset: Long, size: Int) -> ByteArray
    ): LivePhotoInputLayout? {
        if (fileLength < 68) return null
        return try {
            val jpegHeader = readAt(0, 2)
            if (jpegHeader[0] != 0xFF.toByte() || jpegHeader[1] != 0xD8.toByte()) {
                return null
            }
            val tail = readAt(fileLength - 60, 60)
            val trailer = runCatching { HuaweiTrailerParser.parse(tail) }.getOrNull()
            if (trailer != null) {
                val videoEnd = fileLength - 60
                val videoStart = videoEnd - trailer.videoLength
                if (videoStart <= 2 || videoEnd <= videoStart ||
                    !hasFtyp(readAt(videoStart, 8), videoStart, videoEnd)
                ) {
                    return null
                }
                val headerLength = minOf(64 * 1024L, videoStart).toInt()
                return if (hasExifSegment(readAt(0, headerLength))) {
                    LivePhotoInputLayout.HONOR_HUAWEI_TRAILER
                } else {
                    null
                }
            }

            val headerLength = minOf(132 * 1024L, fileLength).toInt()
            val header = readAt(0, headerLength)
            if (!hasExifSegment(header)) return null
            val motionLength = findGoogleMotionLength(header) ?: return null
            val videoStart = fileLength - motionLength
            if (videoStart <= 2 || videoStart + 8 > fileLength) return null
            if (hasFtyp(readAt(videoStart, 8), videoStart, fileLength)) {
                LivePhotoInputLayout.GOOGLE_MOTION_PHOTO
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasFtyp(header: ByteArray, videoStart: Long, videoEnd: Long): Boolean {
        val boxSize = ((header[0].toLong() and 0xFF) shl 24) or
            ((header[1].toLong() and 0xFF) shl 16) or
            ((header[2].toLong() and 0xFF) shl 8) or
            (header[3].toLong() and 0xFF)
        val ftyp = String(header, 4, 4, Charsets.US_ASCII)
        return ftyp == "ftyp" && boxSize >= 8 && videoStart + boxSize <= videoEnd
    }

    private fun findGoogleMotionLength(header: ByteArray): Long? {
        var position = 2
        while (position + 4 <= header.size) {
            if (header[position] != 0xFF.toByte()) return null
            val marker = header[position + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) return null
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                position += 2
                continue
            }
            val length = ((header[position + 2].toInt() and 0xFF) shl 8) or
                (header[position + 3].toInt() and 0xFF)
            if (length < 2 || position + 2 + length > header.size) return null
            if (marker == 0xE1 && length > xmpHeader.size) {
                val payloadStart = position + 4
                if (xmpHeader.indices.all {
                        header[payloadStart + it] == xmpHeader[it]
                    }
                ) {
                    val payload = header.copyOfRange(
                        payloadStart,
                        position + 2 + length
                    )
                    return XmpRewriter.readInfoLenient(payload).motionPhotoLength
                }
            }
            position += 2 + length
        }
        return null
    }

    private fun hasExifSegment(header: ByteArray): Boolean {
        var position = 2
        while (position + 4 <= header.size) {
            if (header[position] != 0xFF.toByte()) return false
            val marker = header[position + 1].toInt() and 0xFF
            if (marker == 0xDA) return false
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 ||
                marker in 0xD0..0xD7
            ) {
                position += 2
                continue
            }
            val length = ((header[position + 2].toInt() and 0xFF) shl 8) or
                (header[position + 3].toInt() and 0xFF)
            if (length < 2 || position + 2 + length > header.size) return false
            if (marker == 0xE1 && length >= 8 &&
                header[position + 4] == 'E'.code.toByte() &&
                header[position + 5] == 'x'.code.toByte() &&
                header[position + 6] == 'i'.code.toByte() &&
                header[position + 7] == 'f'.code.toByte() &&
                header[position + 8] == 0.toByte() &&
                header[position + 9] == 0.toByte()
            ) {
                return true
            }
            position += 2 + length
        }
        return false
    }
}
