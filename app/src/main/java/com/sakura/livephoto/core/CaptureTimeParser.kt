package com.sakura.livephoto.core

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object CaptureTimeParser {
    private val exifFormatter = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    private val simpleVideoFormatters = listOf(
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
    )

    fun parseExif(value: String?, offset: String?): Long? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val local = runCatching { LocalDateTime.parse(trimmed, exifFormatter) }.getOrNull()
            ?: return null
        val zone = offset?.trim()?.takeIf { it.isNotEmpty() }?.let {
            runCatching { ZoneOffset.of(it) }.getOrNull()
        } ?: ZoneId.systemDefault()
        return local.atZone(zone).toInstant().toEpochMilli()
    }

    fun parseVideo(value: String?): Long? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        runCatching { Instant.parse(trimmed) }.getOrNull()?.let { return it.toEpochMilli() }
        runCatching { OffsetDateTime.parse(trimmed) }.getOrNull()?.let {
            return it.toInstant().toEpochMilli()
        }
        runCatching { LocalDateTime.parse(trimmed, DateTimeFormatter.ISO_LOCAL_DATE_TIME) }
            .getOrNull()
            ?.let { return it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }
        simpleVideoFormatters.forEach { formatter ->
            runCatching { LocalDateTime.parse(trimmed, formatter) }.getOrNull()?.let {
                return it.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }
        }
        return null
    }
}
