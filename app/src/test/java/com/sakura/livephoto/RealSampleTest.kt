package com.sakura.livephoto

import com.sakura.livephoto.core.LivePhotoAnalyzer
import com.sakura.livephoto.core.LivePhotoConverter
import com.sakura.livephoto.core.LivePhotoInputLayout
import com.sakura.livephoto.core.LivePhotoOutputTarget
import com.sakura.livephoto.core.sha256
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RealSampleTest {
    @Test
    fun convertsMiSampleToHonorHybridAndBackToMiLayout() {
        val source = sampleFile("mitest.jpg")
        assumeTrue("mitest.jpg is not available", source != null)
        val sourceFile = source!!
        val sourceHash = sha256(sourceFile)
        val directory = Files.createTempDirectory("mi-live-photo-sample").toFile()
        try {
            val analyzed = LivePhotoAnalyzer.analyze(sourceFile, sourceFile.name)
            assertEquals(LivePhotoInputLayout.GOOGLE_MOTION_PHOTO, analyzed.inputLayout)
            assertEquals(299_671L, analyzed.motionPhotoTimestampUs)

            val hybrid = File(directory, "mitest_HHX_MP.jpg")
            LivePhotoConverter.convert(
                sourceFile = sourceFile,
                outputFile = hybrid,
                outputName = hybrid.name,
                outputTarget = LivePhotoOutputTarget.HONOR_HUAWEI
            )
            val hybridInspection = LivePhotoAnalyzer.analyze(hybrid, hybrid.name)
            assertEquals(
                LivePhotoInputLayout.HONOR_HUAWEI_TRAILER,
                hybridInspection.inputLayout
            )
            assertEquals(299_671L, hybridInspection.xmp.motionPhotoTimestampUs)

            val miOutput = File(directory, "mitest_MI_MP.jpg")
            LivePhotoConverter.convert(
                sourceFile = hybrid,
                outputFile = miOutput,
                outputName = miOutput.name,
                outputTarget = LivePhotoOutputTarget.XIAOMI
            )
            val miInspection = LivePhotoAnalyzer.analyze(miOutput, miOutput.name)
            assertEquals(LivePhotoInputLayout.GOOGLE_MOTION_PHOTO, miInspection.inputLayout)
            assertEquals(miInspection.videoLength, miInspection.xmp.motionPhotoLength)
            assertEquals(sourceHash, sha256(sourceFile))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun convertsHonorSampleWithoutExistingXmp() {
        val source = sampleFile("honortest2.jpg")
        assumeTrue("honortest2.jpg is not available", source != null)
        val sourceFile = source!!
        val sourceHash = sha256(sourceFile)
        val directory = Files.createTempDirectory("honor-live-photo-sample").toFile()
        try {
            val output = File(directory, "honortest2_MP.jpg")
            val analyzed = LivePhotoAnalyzer.analyze(sourceFile, sourceFile.name)
            assertEquals(null, analyzed.layout.xmpSegment)
            assertEquals(null, analyzed.layout.gainMapLength)
            assertEquals(null, analyzed.mpf)

            val artifact = LivePhotoConverter.convert(
                sourceFile,
                output,
                "honortest2_MP.jpg"
            )
            val result = LivePhotoAnalyzer.analyze(output, output.name)

            assertEquals(1, result.xmp.primaryPhotoCount)
            assertEquals(0, result.xmp.gainMapCount)
            assertEquals(1, result.xmp.motionPhotoCount)
            assertEquals(result.videoLength + 60, result.xmp.motionPhotoLength)
            assertEquals(analyzed.videoLength, result.videoLength)
            assertTrue(artifact.fileSize > sourceFile.length())
            assertEquals(sourceFile.lastModified(), output.lastModified())
            assertEquals(sourceHash, sha256(sourceFile))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun repeatedConversionProducesIdenticalOutputBytes() {
        val source = sampleFile("honortest2.jpg")
        assumeTrue("honortest2.jpg is not available", source != null)
        val sourceFile = source!!
        val directory = Files.createTempDirectory("live-photo-repeat").toFile()
        try {
            val first = File(directory, "first_MP.jpg")
            val second = File(directory, "second_MP.jpg")
            val firstArtifact = LivePhotoConverter.convert(
                sourceFile,
                first,
                "honortest2_MP.jpg",
                outputTarget = LivePhotoOutputTarget.XIAOMI
            )
            val secondArtifact = LivePhotoConverter.convert(
                sourceFile,
                second,
                "honortest2_MP.jpg",
                outputTarget = LivePhotoOutputTarget.XIAOMI
            )

            assertEquals(firstArtifact.fileSize, secondArtifact.fileSize)
            assertEquals(firstArtifact.sha256, secondArtifact.sha256)
            assertEquals(sha256(first), sha256(second))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun convertsHonorHdrSampleWithGainMapTrailingData() {
        val source = sampleFile("honorhdrtest.jpg")
        assumeTrue("honorhdrtest.jpg is not available", source != null)
        val sourceFile = source!!
        val sourceHash = sha256(sourceFile)
        val directory = Files.createTempDirectory("honor-hdr-live-photo-sample").toFile()
        try {
            val analyzed = LivePhotoAnalyzer.analyze(sourceFile, sourceFile.name)
            assertTrue((analyzed.layout.gainMapLength ?: 0) > 0)
            assertTrue(analyzed.layout.gainMapTrailingLength > 0)
            assertEquals(2, analyzed.mpf?.numberOfImages)

            val output = File(directory, "honorhdrtest_MP.jpg")
            LivePhotoConverter.convert(
                sourceFile,
                output,
                output.name,
                outputTarget = LivePhotoOutputTarget.HONOR_HUAWEI
            )
            val result = LivePhotoAnalyzer.analyze(output, output.name)

            assertEquals(analyzed.videoLength, result.videoLength)
            assertEquals(analyzed.layout.gainMapLength, result.layout.gainMapLength)
            assertEquals(
                analyzed.layout.gainMapTrailingLength,
                result.layout.gainMapTrailingLength
            )
            assertEquals(1, result.xmp.motionPhotoCount)
            assertEquals(1, result.xmp.gainMapCount)
            assertEquals(sourceHash, sha256(sourceFile))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun convertsProvidedGeneralSampleWithoutDuplicatingContainerItems() {
        val source = sampleFile("general.JPG")
        assumeTrue("general.JPG is not available", source != null)
        val sourceFile = source!!
        val sourceHash = sha256(sourceFile)
        val directory = Files.createTempDirectory("live-photo-real-sample").toFile()
        try {
            val output = File(directory, "general_MP.jpg")
            val analyzed = LivePhotoAnalyzer.analyze(sourceFile, sourceFile.name)
            assertEquals(5_035_697L, analyzed.videoLength)
            assertEquals(1_263_891L, analyzed.layout.gainMapLength)
            assertEquals(1_263_891L, analyzed.xmp.gainMapLength)

            val artifact = LivePhotoConverter.convert(
                sourceFile,
                output,
                "general_MP.jpg"
            )
            val result = LivePhotoAnalyzer.analyze(output, output.name)

            assertEquals(1, result.xmp.primaryPhotoCount)
            assertEquals(1, result.xmp.gainMapCount)
            assertEquals(1, result.xmp.motionPhotoCount)
            assertEquals(result.videoLength + 60, result.xmp.motionPhotoLength)
            assertEquals(analyzed.videoLength, result.videoLength)
            assertEquals(2, result.mpf?.numberOfImages)
            assertTrue(artifact.videoSha256.isNotBlank())
            assertEquals(sourceFile.lastModified(), output.lastModified())
            assertEquals(sourceHash, sha256(sourceFile))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun sampleFile(name: String): File? {
        return listOf(
            File(System.getProperty("user.dir"), "samples/$name"),
            File(System.getProperty("user.dir"), "../samples/$name"),
            File(System.getProperty("user.dir"), name),
            File(System.getProperty("user.dir"), "../$name")
        ).firstOrNull(File::isFile)
    }
}
