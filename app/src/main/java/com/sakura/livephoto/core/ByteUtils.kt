package com.sakura.livephoto.core

import java.io.File
import java.security.MessageDigest

internal fun ByteArray.readU16Big(offset: Int): Int {
    require(offset >= 0 && offset + 2 <= size)
    return ((this[offset].toInt() and 0xFF) shl 8) or
        (this[offset + 1].toInt() and 0xFF)
}

internal fun ByteArray.readU32Big(offset: Int): Long {
    require(offset >= 0 && offset + 4 <= size)
    return (readU16Big(offset).toLong() shl 16) or readU16Big(offset + 2).toLong()
}

internal fun ByteArray.startsWithBytes(offset: Int, value: ByteArray): Boolean {
    if (offset < 0 || offset + value.size > size) return false
    return value.indices.all { this[offset + it] == value[it] }
}

internal fun String.utf8Bytes(): ByteArray = toByteArray(Charsets.UTF_8)

fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered(128 * 1024).use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun File.copyRangeTo(
    output: java.io.OutputStream,
    start: Long,
    endExclusive: Long,
    onProgress: ((Long) -> Unit)? = null
) {
    require(start >= 0 && endExclusive >= start && endExclusive <= length())
    java.io.RandomAccessFile(this, "r").use { source ->
        source.seek(start)
        val buffer = ByteArray(128 * 1024)
        var remaining = endExclusive - start
        var copied = 0L
        while (remaining > 0) {
            val wanted = minOf(buffer.size.toLong(), remaining).toInt()
            val read = source.read(buffer, 0, wanted)
            if (read <= 0) {
                throw LivePhotoErrors.verificationFailed("Unexpected EOF while copying file range")
            }
            output.write(buffer, 0, read)
            remaining -= read
            copied += read
            onProgress?.invoke(copied)
        }
    }
}
