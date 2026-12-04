package com.sakura.livephoto

import com.sakura.livephoto.core.GalleryCandidateProbe
import com.sakura.livephoto.core.LivePhotoInputLayout
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryCandidateProbeTest {
    @Test
    fun acceptsTailFtypAndExifStructure() {
        val bytes = syntheticLivePhoto()
        var maxRead = 0

        val supported = GalleryCandidateProbe.isSupported(bytes.size.toLong()) { offset, size ->
            maxRead = maxOf(maxRead, size)
            bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
        }

        assertTrue(supported)
        assertTrue(maxRead <= 64 * 1024)
        assertEquals(
            LivePhotoInputLayout.HONOR_HUAWEI_TRAILER,
            GalleryCandidateProbe.detectLayout(bytes.size.toLong()) { offset, size ->
                bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
            }
        )
    }

    @Test
    fun rejectsMissingExifBeforeReadingMiddleOfImage() {
        val source = syntheticLivePhoto()
        val exifOffset = find(source, "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
        val damaged = source.copyOf().also { bytes ->
            bytes[exifOffset] = 'X'.code.toByte()
        }
        var maxRead = 0

        val supported = GalleryCandidateProbe.isSupported(damaged.size.toLong()) { offset, size ->
            maxRead = maxOf(maxRead, size)
            damaged.copyOfRange(offset.toInt(), offset.toInt() + size)
        }

        assertFalse(supported)
        assertTrue(maxRead <= 64 * 1024)
    }

    @Test
    fun rejectsWrongFtypAndMissingTrailer() {
        val source = syntheticLivePhoto()
        val ftypOffset = find(source, "ftyp".toByteArray(Charsets.US_ASCII))
        val wrongFtyp = source.copyOf().also { it[ftypOffset] = 'x'.code.toByte() }
        assertFalse(probe(wrongFtyp))

        val missingTrailer = source.copyOf().also { bytes ->
            for (index in bytes.size - 60 until bytes.size) bytes[index] = ' '.code.toByte()
        }
        assertFalse(probe(missingTrailer))
    }

    @Test
    fun acceptsGoogleMotionPhotoWithoutHonorTail() {
        val bytes = syntheticGoogleMotionPhoto()
        var maxRead = 0

        val supported = GalleryCandidateProbe.isSupported(bytes.size.toLong()) { offset, size ->
            maxRead = maxOf(maxRead, size)
            bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
        }

        assertTrue(supported)
        assertTrue(maxRead <= 132 * 1024)
        assertEquals(
            LivePhotoInputLayout.GOOGLE_MOTION_PHOTO,
            GalleryCandidateProbe.detectLayout(bytes.size.toLong()) { offset, size ->
                bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
            }
        )
    }

    private fun probe(bytes: ByteArray): Boolean =
        GalleryCandidateProbe.isSupported(bytes.size.toLong()) { offset, size ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + size)
        }

    private fun syntheticLivePhoto(): ByteArray {
        val exif = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0A,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(),
            0, 0, 1, 2
        )
        val sos = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02)
        val middle = ByteArray(32 * 1024) { (it % 251).toByte() }
        val video = byteArrayOf(
            0, 0, 0, 8,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 0,
            'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()
        )
        val trailer = byteArrayOf(
            *"v3_f00".padEnd(20).toByteArray(Charsets.US_ASCII),
            *"0:1000".padEnd(20).toByteArray(Charsets.US_ASCII),
            *"LIVE_36".padEnd(20).toByteArray(Charsets.US_ASCII)
        )
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(exif)
            write(sos)
            write(middle)
            write(video)
            write(trailer)
        }.toByteArray()
    }

    private fun syntheticGoogleMotionPhoto(): ByteArray {
        val video = byteArrayOf(
            0, 0, 0, 8,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 0,
            'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()
        )
        val exif = appSegment(
            0xE1,
            byteArrayOf(
                'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(),
                'f'.code.toByte(), 0, 0, 0, 0
            )
        )
        val xmpXml = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                       xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                       xmlns:Container="http://ns.google.com/photos/1.0/container/"
                       xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
                <rdf:Description GCamera:MotionPhoto="1">
                  <Container:Directory><rdf:Seq>
                    <rdf:li><Container:Item Item:Semantic="Primary" Item:Length="0"/></rdf:li>
                    <rdf:li><Container:Item Item:Semantic="MotionPhoto"
                      Item:Length="${video.size}"/></rdf:li>
                  </rdf:Seq></Container:Directory>
                </rdf:Description>
              </rdf:RDF>
            </x:xmpmeta>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val xmp = appSegment(
            0xE1,
            "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII) + xmpXml
        )
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(exif)
            write(xmp)
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02))
            write(ByteArray(24 * 1024) { (it % 127).toByte() })
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
            write(video)
        }.toByteArray()
    }

    private fun appSegment(marker: Int, payload: ByteArray): ByteArray {
        val totalLength = payload.size + 2
        return byteArrayOf(
            0xFF.toByte(),
            marker.toByte(),
            (totalLength ushr 8).toByte(),
            totalLength.toByte()
        ) + payload
    }

    private fun find(bytes: ByteArray, pattern: ByteArray): Int {
        for (index in 0..bytes.size - pattern.size) {
            if (pattern.indices.all { bytes[index + it] == pattern[it] }) return index
        }
        error("pattern not found")
    }
}
