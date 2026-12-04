package com.sakura.livephoto

import com.sakura.livephoto.core.LivePhotoAnalyzer
import com.sakura.livephoto.core.LivePhotoConverter
import com.sakura.livephoto.core.LivePhotoInputLayout
import com.sakura.livephoto.core.LivePhotoOutputTarget
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleMotionPhotoConverterTest {
    @Test
    fun convertsMiInputToHybridAndBackToMiLayout() {
        val directory = Files.createTempDirectory("google-motion-photo").toFile()
        try {
            val source = File(directory, "mitest.jpg").apply {
                writeBytes(syntheticGoogleMotionPhoto())
            }
            val hybrid = File(directory, "mi_to_hhx.jpg")
            val mi = File(directory, "hhx_back_to_mi.jpg")

            val sourceInspection = LivePhotoAnalyzer.analyze(source, source.name)
            assertEquals(
                LivePhotoInputLayout.GOOGLE_MOTION_PHOTO,
                sourceInspection.inputLayout
            )
            assertEquals(299_671L, sourceInspection.motionPhotoTimestampUs)
            assertNull(sourceInspection.trailer)

            LivePhotoConverter.convert(
                sourceFile = source,
                outputFile = hybrid,
                outputName = hybrid.name,
                outputTarget = LivePhotoOutputTarget.HONOR_HUAWEI
            )
            val hybridInspection = LivePhotoAnalyzer.analyze(hybrid, hybrid.name)
            assertEquals(
                LivePhotoInputLayout.HONOR_HUAWEI_TRAILER,
                hybridInspection.inputLayout
            )
            assertEquals("300:1000", hybridInspection.trailer?.fields?.get(1))
            assertEquals(hybridInspection.videoLength + 60, hybridInspection.xmp.motionPhotoLength)
            assertEquals(299_671L, hybridInspection.xmp.motionPhotoTimestampUs)

            LivePhotoConverter.convert(
                sourceFile = hybrid,
                outputFile = mi,
                outputName = mi.name,
                outputTarget = LivePhotoOutputTarget.XIAOMI
            )
            val miInspection = LivePhotoAnalyzer.analyze(mi, mi.name)
            assertEquals(LivePhotoInputLayout.GOOGLE_MOTION_PHOTO, miInspection.inputLayout)
            assertNull(miInspection.trailer)
            assertEquals(miInspection.videoLength, miInspection.xmp.motionPhotoLength)
            assertEquals(299_671L, miInspection.xmp.motionPhotoTimestampUs)
            assertTrue(miInspection.videoLength > 0)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun syntheticGoogleMotionPhoto(): ByteArray {
        val video = byteArrayOf(
            0, 0, 0, 8,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            0, 0, 0, 0,
            'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte()
        )
        val exif = appSegment(0xE1, minimalExif())
        val xmpXml = """
            <x:xmpmeta xmlns:x="adobe:ns:meta/">
              <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
                       xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                       xmlns:Container="http://ns.google.com/photos/1.0/container/"
                       xmlns:Item="http://ns.google.com/photos/1.0/container/item/">
                <rdf:Description GCamera:MotionPhoto="1"
                  GCamera:MotionPhotoPresentationTimestampUs="299671">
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
            write(ByteArray(1024) { (it % 97).toByte() })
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

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        repeat(4) { index ->
            bytes[offset + index] = ((value ushr (index * 8)) and 0xFF).toByte()
        }
    }
}
