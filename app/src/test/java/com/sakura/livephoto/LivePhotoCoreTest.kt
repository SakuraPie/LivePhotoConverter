package com.sakura.livephoto

import com.sakura.livephoto.core.HuaweiTrailerParser
import com.sakura.livephoto.core.LivePhotoAnalyzer
import com.sakura.livephoto.core.LivePhotoConverter
import com.sakura.livephoto.jpeg.ExifRewriter
import com.sakura.livephoto.jpeg.JpegParser
import com.sakura.livephoto.jpeg.XmpRewriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePhotoCoreTest {
    @Test
    fun parsesHuaweiTrailer() {
        val trailer = trailer(videoLength = 5_035_697)
        val parsed = HuaweiTrailerParser.parse(trailer)

        assertEquals("v3_f00", parsed.fields[0])
        assertEquals("0:1000", parsed.fields[1])
        assertEquals(5_035_697L, parsed.videoLength)
    }

    @Test
    fun createsHonorTrailerFromMiTimestampAndAverageFrameRate() {
        val generated = HuaweiTrailerParser.create(
            videoLength = 1_423_819,
            timestampUs = 299_671,
            frameRate = 27.626f
        )

        assertEquals("v2_f8", generated.fields[0])
        assertEquals("300:1000", generated.fields[1])
        assertEquals("LIVE_1423839", generated.fields[2])
    }

    @Test
    fun rewritesXmpWithoutDuplicatingMotionPhoto() {
        val source = xmpPayload(gainMapLength = 1_263_891)
        val first = XmpRewriter.rewrite(source, 5_035_757, 1_263_891)
        val second = XmpRewriter.rewrite(first, 5_035_757, 1_263_891)
        val info = XmpRewriter.readInfo(second)

        assertEquals(1, info.motionPhotoCount)
        assertEquals(5_035_757L, info.motionPhotoLength)
        assertEquals(1_263_891L, info.gainMapLength)
        assertEquals(1, info.primaryPhotoCount)
        assertEquals(1, info.gainMapCount)
    }

    @Test
    fun repairsTrailingNullsAndBareAmpersandInXmp() {
        val valid = String(xmpPayload(1_263_891), Charsets.UTF_8)
        val damaged = valid
            .replace("<rdf:Description>", "<rdf:Description>note & value\u0000")
            .toByteArray(Charsets.UTF_8) + byteArrayOf(0, 0, 0)

        val rewritten = XmpRewriter.rewrite(damaged, 5_035_757, 1_263_891)
        val info = XmpRewriter.readInfo(rewritten)

        assertEquals(1, info.primaryPhotoCount)
        assertEquals(1, info.gainMapCount)
        assertEquals(1, info.motionPhotoCount)
    }

    @Test
    fun addsXiaomiTagToExifIfdAndPreservesOriginalTag() {
        val rewritten = ExifRewriter.addXiaomiMotionPhotoTag(minimalExif())
        val tiff = rewritten.copyOfRange(6, rewritten.size)

        assertEquals(42, u16(tiff, 2))
        assertTrue(tiff[0] == 'I'.code.toByte())
        val ifd0 = u32(tiff, 4)
        assertEquals(1, u16(tiff, ifd0.toInt()))
        val exifIfd = u32(tiff, ifd0.toInt() + 2 + 8)
        val count = u16(tiff, exifIfd.toInt())
        assertEquals(2, count)
        val tags = (0 until count).map { u16(tiff, exifIfd.toInt() + 2 + it * 12) }
        assertTrue(0x9003 in tags)
        assertTrue(0x8897 in tags)
        val xiaomiEntry = exifIfd.toInt() + 2 + tags.indexOf(0x8897) * 12
        assertEquals(4, u16(tiff, xiaomiEntry + 2))
        assertEquals(1L, u32(tiff, xiaomiEntry + 4))
        assertEquals(1L, u32(tiff, xiaomiEntry + 8))
    }

    @Test
    fun removesXiaomiTagForGoogleMotionPhotoTarget() {
        val withTag = ExifRewriter.addXiaomiMotionPhotoTag(minimalExif())
        val removed = ExifRewriter.setXiaomiMotionPhotoTag(withTag, enabled = false)
        val tiff = removed.copyOfRange(6, removed.size)
        val ifd0 = u32(tiff, 4).toInt()
        val exifIfd = u32(tiff, ifd0 + 2 + 8).toInt()
        val count = u16(tiff, exifIfd)
        val tags = (0 until count).map { u16(tiff, exifIfd + 2 + it * 12) }

        assertTrue(0x9003 in tags)
        assertTrue(0x8897 !in tags)
    }

    @Test
    fun convertsCompositeWithoutChangingVideoOrGainMap() {
        val directory = Files.createTempDirectory("live-photo-test").toFile()
        try {
            val sourceBytes = syntheticComposite()
            val source = File(directory, "general.JPG").apply { writeBytes(sourceBytes) }
            val originalTime = 1_700_000_000_000L
            assertTrue(source.setLastModified(originalTime))
            val output = File(directory, "general_MP.jpg")
            val inspected = LivePhotoAnalyzer.analyze(source, source.name)

            assertEquals(10L, inspected.layout.gainMapLength)
            assertEquals(2, inspected.mpf?.numberOfImages)
            assertNotNull(inspected.layout.mpfSegment)

            val artifact = LivePhotoConverter.convert(
                source,
                output,
                "general_MP.jpg"
            )
            val outputInspection = LivePhotoAnalyzer.analyze(output, output.name)

            assertArrayEquals(sourceBytes, source.readBytes())
            assertEquals(1, outputInspection.xmp.motionPhotoCount)
            assertEquals(1, outputInspection.xmp.primaryPhotoCount)
            assertEquals(1, outputInspection.xmp.gainMapCount)
            assertEquals(
                outputInspection.videoLength + 60,
                outputInspection.xmp.motionPhotoLength
            )
            assertEquals(10L, outputInspection.layout.gainMapLength)
            assertEquals(2, outputInspection.mpf?.numberOfImages)
            assertTrue(artifact.fileSize > 0)
            assertTrue(output.length() > source.length())
            assertEquals(originalTime, output.lastModified())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun syntheticComposite(): ByteArray {
        val gainMap = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02,
            0x55, 0x66,
            0xFF.toByte(), 0xD9.toByte()
        )
        val exif = appSegment(0xE1, minimalExif())
        val xmp = appSegment(0xE1, xmpPayload(gainMap.size.toLong()))
        val mpfSegmentOffset = 2 + exif.size
        val mpfTiffStart = mpfSegmentOffset + 8
        val mpfPayloadLength = 4 + 70
        val mpfSegmentLength = mpfPayloadLength + 4
        val scan = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val primaryLength = 2 + exif.size + mpfSegmentLength + xmp.size + 4 + scan.size + 2
        val gainMapStart = primaryLength
        val gainMapOffset = gainMapStart - mpfTiffStart

        val mpf = appSegment(
            0xE2,
            ByteArrayOutputStream().apply {
                write("MPF\u0000".toByteArray(Charsets.US_ASCII))
                write(mpfTiff(gainMapOffset, primaryLength.toLong(), gainMap.size.toLong()))
            }.toByteArray()
        )

        val primary = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(exif)
            write(mpf)
            write(xmp)
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02))
            write(scan)
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        check(primary.size == primaryLength)

        val video = byteArrayOf(
            0, 0, 0, 8,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 4,
            'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()
        )
        return primary + gainMap + video + trailer(video.size.toLong())
    }

    private fun minimalExif(): ByteArray {
        val tiff = ByteArray(49)
        tiff[0] = 'I'.code.toByte()
        tiff[1] = 'I'.code.toByte()
        putU16(tiff, 2, 42)
        putU32(tiff, 4, 8)
        putU16(tiff, 8, 1)
        putU16(tiff, 10, 0x8769)
        putU16(tiff, 12, 4)
        putU32(tiff, 14, 1)
        putU32(tiff, 18, 26)
        putU32(tiff, 22, 0)
        putU16(tiff, 26, 1)
        putU16(tiff, 28, 0x9003)
        putU16(tiff, 30, 2)
        putU32(tiff, 32, 5)
        putU32(tiff, 36, 44)
        putU32(tiff, 40, 0)
        "2026\u0000".toByteArray(Charsets.US_ASCII).copyInto(tiff, 44)
        return "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
    }

    private fun mpfTiff(secondOffset: Int, primarySize: Long, gainMapSize: Long): ByteArray {
        val tiff = ByteArray(70)
        tiff[0] = 'I'.code.toByte()
        tiff[1] = 'I'.code.toByte()
        putU16(tiff, 2, 42)
        putU32(tiff, 4, 8)
        putU16(tiff, 8, 2)

        putU16(tiff, 10, 0xB001)
        putU16(tiff, 12, 4)
        putU32(tiff, 14, 1)
        putU32(tiff, 18, 2)

        putU16(tiff, 22, 0xB002)
        putU16(tiff, 24, 7)
        putU32(tiff, 26, 32)
        putU32(tiff, 30, 38)
        putU32(tiff, 34, 0)

        putU32(tiff, 38 + 4, primarySize)
        putU32(tiff, 38 + 8, 0)
        putU32(tiff, 54 + 4, gainMapSize)
        putU32(tiff, 54 + 8, secondOffset.toLong())
        return tiff
    }

    private fun xmpPayload(gainMapLength: Long): ByteArray {
        val xml = """
            <?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                       xmlns:Container="http://ns.google.com/photos/1.0/container/"
                       xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
                <rdf:Description>
                  <Container:Directory>
                    <rdf:Seq>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"
                          Item:Length="0" Item:Padding="0"/>
                      </rdf:li>
                      <rdf:li rdf:parseType="Resource">
                        <Container:Item Item:Mime="image/jpeg" Item:Semantic="GainMap"
                          Item:Length="$gainMapLength" Item:Padding="0"/>
                      </rdf:li>
                    </rdf:Seq>
                  </Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
            <?xpacket end="w"?>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        return "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII) + xml
    }

    private fun trailer(videoLength: Long): ByteArray {
        val values = listOf(
            "v3_f00",
            "0:1000",
            "LIVE_${videoLength + 20}"
        )
        val output = ByteArrayOutputStream()
        values.forEach { value ->
            val bytes = value.toByteArray(Charsets.US_ASCII)
            output.write(bytes)
            repeat(20 - bytes.size) { output.write(' '.code) }
        }
        return output.toByteArray().also { check(it.size == 60) }
    }

    private fun appSegment(marker: Int, payload: ByteArray): ByteArray {
        return JpegParser.encodeSegment(marker, payload)
    }

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { index ->
            bytes[offset + index] = ((value ushr (index * 8)) and 0xFF).toByte()
        }
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }
}
