package com.sakura.livephoto

import com.sakura.livephoto.core.CaptureTimeParser
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureTimeParserTest {
    @Test
    fun parsesExifOriginalTimeWithOffset() {
        val expected = Instant.parse("2026-12-04T02:48:51Z").toEpochMilli()

        assertEquals(
            expected,
            CaptureTimeParser.parseExif("2026:12:04 10:48:51", "+08:00")
        )
    }

    @Test
    fun parsesIsoVideoDate() {
        val expected = Instant.parse("2026-12-04T02:48:51Z").toEpochMilli()

        assertEquals(
            expected,
            CaptureTimeParser.parseVideo("2026-12-04T02:48:51Z")
        )
    }

    @Test
    fun rejectsUnknownDates() {
        assertNull(CaptureTimeParser.parseExif(null, null))
        assertNull(CaptureTimeParser.parseExif("not-a-date", "+08:00"))
        assertNull(CaptureTimeParser.parseVideo(""))
    }
}
