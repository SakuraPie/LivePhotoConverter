package com.sakura.livephoto.core

import java.io.File

object HuaweiTrailerParser {
    private const val TAIL_SIZE = 60
    private const val FIELD_SIZE = 20
    private val livePattern = Regex("""LIVE_(\d{1,15})""")

    fun parse(file: File): HuaweiTrailer {
        if (file.length() < TAIL_SIZE) throw LivePhotoErrors.missingTrailer()
        val raw = ByteArray(TAIL_SIZE)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(file.length() - TAIL_SIZE)
            raf.readFully(raw)
        }
        return parse(raw)
    }

    fun parseOrNull(file: File): HuaweiTrailer? {
        return try {
            parse(file)
        } catch (_: LivePhotoException) {
            null
        }
    }

    fun parse(raw: ByteArray): HuaweiTrailer {
        if (raw.size != TAIL_SIZE) throw LivePhotoErrors.missingTrailer()
        val fields = (0 until 3).map { index ->
            val start = index * FIELD_SIZE
            String(raw, start, FIELD_SIZE, Charsets.US_ASCII).trimEnd(' ', '\u0000')
        }
        val match = livePattern.matchEntire(fields[2].trim())
            ?: throw LivePhotoErrors.missingTrailer()
        val encoded = match.groupValues[1].toLongOrNull()
            ?: throw LivePhotoErrors.missingTrailer()
        if (encoded <= 20) throw LivePhotoErrors.missingTrailer()
        return HuaweiTrailer(fields = fields, raw = raw.copyOf(), encodedLength = encoded)
    }

    fun create(videoLength: Long, timestampUs: Long, frameRate: Float?): HuaweiTrailer {
        val frame = frameRate?.let {
            kotlin.math.round(timestampUs.toDouble() * it / 1_000_000.0)
                .toLong()
                .coerceAtLeast(0)
        } ?: 0L
        val millis = ((timestampUs + 500L) / 1000L).coerceAtLeast(0)
        val fields = listOf(
            "v2_f$frame",
            "$millis:1000",
            "LIVE_${videoLength + 20}"
        )
        val raw = ByteArray(60)
        var offset = 0
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.US_ASCII)
            if (bytes.size > 20) throw LivePhotoErrors.missingTrailer()
            bytes.copyInto(raw, offset)
            for (index in bytes.size until 20) raw[offset + index] = ' '.code.toByte()
            offset += 20
        }
        return HuaweiTrailer(fields, raw, videoLength + 20)
    }
}
