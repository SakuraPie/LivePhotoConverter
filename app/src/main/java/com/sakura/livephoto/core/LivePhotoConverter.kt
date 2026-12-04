package com.sakura.livephoto.core

import com.sakura.livephoto.jpeg.ExifRewriter
import com.sakura.livephoto.jpeg.JpegParser
import com.sakura.livephoto.jpeg.MpfParser
import com.sakura.livephoto.jpeg.XmpRewriter
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

object LivePhotoAnalyzer {
    fun analyze(file: File, fileName: String): InspectedSource {
        if (file.length() < 64) throw LivePhotoErrors.notJpeg()
        val fileSize = file.length()
        verifyJpegStart(file)

        val metadata = JpegParser.readMetadata(file)
        if (metadata.segments.count { it.type == JpegSegmentType.EXIF } != 1) {
            throw LivePhotoErrors.invalidExif("Expected exactly one Exif segment")
        }
        if (metadata.segments.count { it.type == JpegSegmentType.XMP } > 1) {
            throw LivePhotoErrors.invalidXmp("Expected at most one standard XMP segment")
        }
        val metadataXmp = metadata.segments
            .firstOrNull { it.type == JpegSegmentType.XMP }
            ?.let { XmpRewriter.readInfoLenient(JpegParser.decodeSegmentPayload(file, it)) }
            ?: XmpInfo(motionPhotoCount = 0, motionPhotoLength = null, gainMapLength = null)

        val trailer = HuaweiTrailerParser.parseOrNull(file)
        val hhxRange = trailer?.let {
            val end = fileSize - it.raw.size
            val start = end - it.videoLength
            if (start > 0 && end > start && isValidFtyp(file, start, end)) start to end else null
        }
        val rangeAndLayout = if (hhxRange != null) {
            hhxRange to LivePhotoInputLayout.HONOR_HUAWEI_TRAILER
        } else {
            val motionLength = metadataXmp.motionPhotoLength
                ?: throw LivePhotoErrors.missingTrailer()
            val end = fileSize
            val start = end - motionLength
            if (start <= 0 || end <= start || !isValidFtyp(file, start, end)) {
                throw LivePhotoErrors.invalidVideoOffset()
            }
            (start to end) to LivePhotoInputLayout.GOOGLE_MOTION_PHOTO
        }
        val videoStart = rangeAndLayout.first.first
        val videoEnd = rangeAndLayout.first.second
        val inputLayout = rangeAndLayout.second

        val layout = JpegParser.parse(file, videoStart)
        val exifSegment = layout.exifSegment
            ?: throw LivePhotoErrors.invalidExif("Missing Exif segment")
        val xmp = layout.xmpSegment?.let { xmpSegment ->
            XmpRewriter.readInfoLenient(JpegParser.decodeSegmentPayload(file, xmpSegment))
        } ?: XmpInfo(motionPhotoCount = 0, motionPhotoLength = null, gainMapLength = null)
        val mpf = MpfParser.parse(file, layout)
        if (layout.gainMapLength != null && mpf == null) {
            throw LivePhotoErrors.mpfDamaged("GainMap exists without MPF")
        }
        if (xmp.gainMapLength != null && layout.gainMapLength != null &&
            xmp.gainMapLength != layout.gainMapLength
        ) {
            throw LivePhotoErrors.mpfDamaged(
                "XMP GainMap length ${xmp.gainMapLength} != ${layout.gainMapLength}"
            )
        }
        if (exifSegment.payloadLength <= 0) {
            throw LivePhotoErrors.invalidExif("Empty Exif segment")
        }

        return InspectedSource(
            fileName = fileName,
            fileSize = fileSize,
            sha256 = sha256(file),
            videoStart = videoStart,
            videoEnd = videoEnd,
            videoLength = videoEnd - videoStart,
            stillEnd = videoStart,
            trailer = trailer,
            inputLayout = inputLayout,
            motionPhotoTimestampUs = xmp.motionPhotoTimestampUs ?: 0L,
            layout = layout,
            xmp = xmp,
            mpf = mpf
        )
    }

    private fun verifyJpegStart(file: File) {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.readUnsignedByte() != 0xFF || raf.readUnsignedByte() != 0xD8) {
                throw LivePhotoErrors.notJpeg()
            }
        }
    }

    private fun isValidFtyp(file: File, videoStart: Long, videoEnd: Long): Boolean {
        if (videoStart + 8 > videoEnd) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(videoStart)
                val boxSize = raf.readInt().toLong() and 0xFFFFFFFFL
                val ftyp = ByteArray(4)
                raf.readFully(ftyp)
                String(ftyp, Charsets.US_ASCII) == "ftyp" && boxSize >= 8 &&
                    videoStart + boxSize <= videoEnd
            }
        } catch (_: Exception) {
            false
        }
    }
}

object LivePhotoConverter {
    fun convert(
        sourceFile: File,
        outputFile: File,
        outputName: String,
        onStage: (ConversionStage) -> Unit = {},
        onLog: (String) -> Unit = {},
        sourceFrameRate: Float? = null,
        outputTarget: LivePhotoOutputTarget = LivePhotoOutputTarget.HONOR_HUAWEI
    ): ConversionArtifact {
        outputFile.parentFile?.mkdirs()
        try {
            onStage(ConversionStage.ANALYZING)
            onLog("开始分析源文件：${sourceFile.name}，${sourceFile.length()} 字节")
            val source = LivePhotoAnalyzer.analyze(sourceFile, sourceFile.name)
            onLog("源文件 SHA-256：${source.sha256}")
            onLog(
                "视频区间：${source.videoStart}..${source.videoEnd}，" +
                    "长度 ${source.videoLength} 字节"
            )
            onLog(
                if (source.trailer != null) {
                    "输入布局：HONOR/HUAWEI，尾标=" +
                        source.trailer.fields.joinToString(" | ")
                } else {
                    "输入布局：Google/MI MotionPhoto，时间戳=" +
                        source.motionPhotoTimestampUs + "us"
                }
            )
            onLog(
                "JPEG：Exif=${source.layout.exifSegment?.payloadLength ?: 0} B，" +
                    "XMP=${source.layout.xmpSegment?.payloadLength ?: 0} B，" +
                    "GainMap=${source.layout.gainMapLength ?: 0} B，" +
                    "MPF=${source.mpf?.numberOfImages ?: 0} 图"
            )
            onLog(
                "源 XMP：MotionPhoto=${source.xmp.motionPhotoCount}，" +
                    "Primary=${source.xmp.primaryPhotoCount}，" +
                    "GainMap=${source.xmp.gainMapCount}"
            )
            onStage(ConversionStage.REWRITING_METADATA)
            val layout = source.layout
            val exif = layout.exifSegment ?: throw LivePhotoErrors.invalidExif()
            val xmp = layout.xmpSegment
            val outputTrailer = if (outputTarget == LivePhotoOutputTarget.HONOR_HUAWEI) {
                source.trailer ?: HuaweiTrailerParser.create(
                    videoLength = source.videoLength,
                    timestampUs = source.motionPhotoTimestampUs,
                    frameRate = sourceFrameRate
                )
            } else {
                null
            }
            val motionItemLength = source.videoLength + (outputTrailer?.raw?.size ?: 0)
            onLog(
                "输出目标：$outputTarget，尾标=${outputTrailer?.raw?.size ?: 0} 字节"
            )

            val exifPayload = ExifRewriter.setXiaomiMotionPhotoTag(
                payload = JpegParser.decodeSegmentPayload(sourceFile, exif),
                enabled = outputTarget == LivePhotoOutputTarget.HONOR_HUAWEI
            )
            val xmpPayload = if (xmp == null) {
                XmpRewriter.create(
                    motionItemLength = motionItemLength,
                    gainMapLength = layout.gainMapLength,
                    timestampUs = source.motionPhotoTimestampUs,
                    includeLegacyFields = outputTarget == LivePhotoOutputTarget.HONOR_HUAWEI
                )
            } else {
                XmpRewriter.rewrite(
                    payload = JpegParser.decodeSegmentPayload(sourceFile, xmp),
                    motionItemLength = motionItemLength,
                    gainMapLength = layout.gainMapLength,
                    timestampUs = source.motionPhotoTimestampUs,
                    includeLegacyFields = outputTarget == LivePhotoOutputTarget.HONOR_HUAWEI
                )
            }
            onLog("Exif 重写：${exif.payloadLength} -> ${exifPayload.size} 字节")
            onLog(
                "XMP 重写：${xmp?.payloadLength ?: 0} -> ${xmpPayload.size} 字节，" +
                    "MotionPhoto=$motionItemLength"
            )
            val exifDelta = exifPayload.size.toLong() - exif.payloadLength
            val xmpDelta = if (xmp != null) {
                xmpPayload.size.toLong() - xmp.payloadLength
            } else {
                0L
            }
            val xmpInsertionOffset = if (xmp == null) {
                layout.segments
                    .firstOrNull { it.marker !in 0xE0..0xEF && it.marker != 0xDA }
                    ?.offset
                    ?: layout.sosOffset
            } else {
                null
            }
            val mpfSegment = layout.mpfSegment
            val mpfAdjustedPayload = mpfSegment?.let { segment ->
                var adjustment = listOfNotNull(exif, xmp)
                    .filter { it.offset > segment.offset }
                    .sumOf { changed ->
                        if (changed.type == JpegSegmentType.EXIF) exifDelta else xmpDelta
                    }
                if (xmp == null && xmpInsertionOffset != null &&
                    segment.offset < xmpInsertionOffset
                ) {
                    adjustment += xmpPayload.size + 4L
                }
                if (adjustment == 0L) {
                    null
                } else {
                    onLog("MPF GainMap 相对偏移修正：+$adjustment")
                    MpfParser.adjustSecondImageOffset(
                        JpegParser.decodeSegmentPayload(sourceFile, segment),
                        adjustment
                    )
                }
            }

            FileOutputStream(outputFile).use { stream ->
                BufferedOutputStream(stream, 256 * 1024).use { output ->
                    onLog(if (xmp == null) "源文件无 XMP，生成标准 Motion Photo XMP" else "替换现有 XMP")
                    output.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                    var copiedUntil = 2L
                    var xmpInserted = false
                    layout.segments.sortedBy { it.offset }.forEach { segment ->
                        if (segment.offset > copiedUntil) {
                            sourceFile.copyRangeTo(output, copiedUntil, segment.offset)
                        }
                        if (xmp == null && !xmpInserted &&
                            segment.offset == xmpInsertionOffset
                        ) {
                            output.write(JpegParser.encodeSegment(0xE1, xmpPayload))
                            xmpInserted = true
                        }
                        when (segment.type) {
                            JpegSegmentType.EXIF -> output.write(
                                JpegParser.encodeSegment(segment.marker, exifPayload)
                            )

                            JpegSegmentType.XMP -> output.write(
                                JpegParser.encodeSegment(segment.marker, xmpPayload)
                            )

                            JpegSegmentType.MPF -> {
                                if (mpfAdjustedPayload != null) {
                                    output.write(
                                        JpegParser.encodeSegment(
                                            segment.marker,
                                            mpfAdjustedPayload
                                        )
                                    )
                                } else {
                                    sourceFile.copyRangeTo(
                                        output,
                                        segment.offset,
                                        segment.endOffset
                                    )
                                }
                            }

                            else -> sourceFile.copyRangeTo(
                                output,
                                segment.offset,
                                segment.endOffset
                            )
                        }
                        copiedUntil = segment.endOffset
                    }
                    if (layout.sosOffset < copiedUntil) {
                        throw LivePhotoErrors.invalidVideoOffset("JPEG metadata overlap")
                    }
                    sourceFile.copyRangeTo(output, copiedUntil, layout.sosOffset)
                    if (xmp == null && !xmpInserted) {
                        output.write(JpegParser.encodeSegment(0xE1, xmpPayload))
                    }
                    sourceFile.copyRangeTo(output, layout.sosOffset, source.videoStart)
                    sourceFile.copyRangeTo(output, source.videoStart, source.videoEnd)
                    outputTrailer?.let { output.write(it.raw) }
                    output.flush()
                    stream.fd.sync()
                }
            }
            onLog("文件拼装完成：${outputFile.length()} 字节")

            onStage(ConversionStage.VALIDATING_STRUCTURE)
            val inspectedOutput = LivePhotoAnalyzer.analyze(outputFile, outputName)
            if (inspectedOutput.xmp.primaryPhotoCount != 1 ||
                inspectedOutput.xmp.motionPhotoCount != 1 ||
                inspectedOutput.xmp.motionPhotoLength != motionItemLength
            ) {
                throw LivePhotoErrors.verificationFailed("MotionPhoto XMP is invalid")
            }
            if (inspectedOutput.videoLength != source.videoLength ||
                sha256Range(outputFile, inspectedOutput.videoStart, inspectedOutput.videoEnd) !=
                sha256Range(sourceFile, source.videoStart, source.videoEnd)
            ) {
                throw LivePhotoErrors.verificationFailed("MP4 bytes changed")
            }

            val sourcePrimaryHash = sha256Range(
                sourceFile,
                layout.sosOffset,
                layout.primaryEoiEnd
            )
            val outputPrimaryHash = sha256Range(
                outputFile,
                inspectedOutput.layout.sosOffset,
                inspectedOutput.layout.primaryEoiEnd
            )
            if (sourcePrimaryHash != outputPrimaryHash) {
                throw LivePhotoErrors.verificationFailed("Primary JPEG bytes changed")
            }
            compareGainMap(sourceFile, source, outputFile, inspectedOutput)
            onLog("结构校验通过：主图、GainMap 与 MP4 字节保持一致")
            onLog(
                "输出 XMP：MotionPhoto=${inspectedOutput.xmp.motionPhotoCount}，" +
                    "Primary=${inspectedOutput.xmp.primaryPhotoCount}，" +
                    "GainMap=${inspectedOutput.xmp.gainMapCount}"
            )

            outputFile.setLastModified(sourceFile.lastModified())
            onLog("输出 SHA-256：${inspectedOutput.sha256}")
            return ConversionArtifact(
                tempFile = outputFile,
                outputName = inspectedOutput.fileName,
                fileSize = outputFile.length(),
                sha256 = inspectedOutput.sha256,
                videoSha256 = sha256Range(
                    outputFile,
                    inspectedOutput.videoStart,
                    inspectedOutput.videoEnd
                )
            )
        } catch (error: Throwable) {
            outputFile.delete()
            if (error is LivePhotoException) throw error
            throw LivePhotoErrors.verificationFailed(error.message)
        }
    }

    fun suggestedOutputName(fileName: String): String {
        val base = fileName.substringBeforeLast('.', fileName)
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .trim()
            .ifBlank { "live_photo" }
        return "${base}_MP.jpg"
    }

    private fun compareGainMap(
        sourceFile: File,
        source: InspectedSource,
        outputFile: File,
        output: InspectedSource
    ) {
        val sourceStart = source.layout.gainMapStart ?: return
        val sourceEnd = source.layout.gainMapEnd
        val outputStart = output.layout.gainMapStart
        val outputEnd = output.layout.gainMapEnd
        if (sourceEnd == null || outputStart == null || outputEnd == null) {
            throw LivePhotoErrors.verificationFailed("GainMap disappeared")
        }
        if (sha256Range(sourceFile, sourceStart, sourceEnd) !=
            sha256Range(outputFile, outputStart, outputEnd)
        ) {
            throw LivePhotoErrors.verificationFailed("GainMap bytes changed")
        }
    }
}

private fun sha256Range(file: File, start: Long, endExclusive: Long): String {
    require(start >= 0 && endExclusive >= start && endExclusive <= file.length())
    val digest = MessageDigest.getInstance("SHA-256")
    RandomAccessFile(file, "r").use { source ->
        source.seek(start)
        val buffer = ByteArray(128 * 1024)
        var remaining = endExclusive - start
        while (remaining > 0) {
            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) throw LivePhotoErrors.verificationFailed("Unexpected EOF")
            digest.update(buffer, 0, read)
            remaining -= read
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
