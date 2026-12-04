package com.sakura.livephoto.core

import java.io.File

enum class JpegSegmentType {
    EXIF,
    XMP,
    MPF,
    ICC,
    GAIN_MAP,
    OTHER
}

data class JpegSegment(
    val type: JpegSegmentType,
    val marker: Int,
    val offset: Long,
    val payloadOffset: Long,
    val payloadLength: Int,
    val endOffset: Long
)

data class JpegLayout(
    val segments: List<JpegSegment>,
    val sosOffset: Long,
    val primaryEoiEnd: Long,
    val gainMapStart: Long?,
    val gainMapEnd: Long?,
    val gainMapLength: Long?,
    val gainMapTrailingLength: Long = 0L
) {
    val exifSegment: JpegSegment? = segments.firstOrNull { it.type == JpegSegmentType.EXIF }
    val xmpSegment: JpegSegment? = segments.firstOrNull { it.type == JpegSegmentType.XMP }
    val mpfSegment: JpegSegment? = segments.firstOrNull { it.type == JpegSegmentType.MPF }
}

data class HuaweiTrailer(
    val fields: List<String>,
    val raw: ByteArray,
    val encodedLength: Long
) {
    val videoLength: Long = encodedLength - 20
}

data class XmpInfo(
    val motionPhotoCount: Int,
    val motionPhotoLength: Long?,
    val gainMapLength: Long?,
    val primaryPhotoCount: Int = 0,
    val gainMapCount: Int = 0,
    val motionPhotoTimestampUs: Long? = null
)

enum class LivePhotoInputLayout {
    HONOR_HUAWEI_TRAILER,
    GOOGLE_MOTION_PHOTO
}

enum class LivePhotoOutputTarget {
    HONOR_HUAWEI,
    XIAOMI
}

val LivePhotoOutputTarget.nativeInputLayout: LivePhotoInputLayout
    get() = when (this) {
        LivePhotoOutputTarget.HONOR_HUAWEI -> LivePhotoInputLayout.HONOR_HUAWEI_TRAILER
        LivePhotoOutputTarget.XIAOMI -> LivePhotoInputLayout.GOOGLE_MOTION_PHOTO
    }

data class MpfImageEntry(
    val size: Long,
    val dataOffset: Long
)

data class MpfInfo(
    val numberOfImages: Int,
    val entries: List<MpfImageEntry>
)

data class InspectedSource(
    val fileName: String,
    val fileSize: Long,
    val sha256: String,
    val videoStart: Long,
    val videoEnd: Long,
    val videoLength: Long,
    val stillEnd: Long,
    val trailer: HuaweiTrailer?,
    val inputLayout: LivePhotoInputLayout,
    val motionPhotoTimestampUs: Long,
    val layout: JpegLayout,
    val xmp: XmpInfo,
    val mpf: MpfInfo?
)

data class ConversionArtifact(
    val tempFile: File,
    val outputName: String,
    val fileSize: Long,
    val sha256: String,
    val videoSha256: String
)

enum class ConversionStage {
    ANALYZING,
    REWRITING_METADATA,
    VALIDATING_STRUCTURE,
    SAVING_TO_GALLERY,
    VERIFYING_COPY
}

class LivePhotoException(
    val userMessage: String,
    val detail: String? = null,
    cause: Throwable? = null
) : Exception(detail ?: userMessage, cause)

object LivePhotoErrors {
    fun notJpeg() = LivePhotoException("这不是受支持的 JPEG 图片。", "Missing JPEG SOI")

    fun missingTrailer() =
        LivePhotoException("没有找到 HUAWEI / HONOR 动态照片尾标。", "Invalid LIVE_ trailer")

    fun invalidVideoOffset(detail: String = "Video range or ftyp is invalid") =
        LivePhotoException("图片中的视频数据位置无效，暂时无法转换。", detail)

    fun invalidXmp(detail: String? = null) =
        LivePhotoException("图片的 XMP 元数据损坏，无法安全转换。", detail)

    fun invalidExif(detail: String? = null) =
        LivePhotoException("图片的 Exif 元数据损坏，无法安全转换。", detail)

    fun mpfDamaged(detail: String? = null) =
        LivePhotoException("图片的主图与 HDR GainMap 关系异常。", detail)

    fun videoNotDecodable(detail: String? = null) =
        LivePhotoException("图片内的视频无法被系统解码。", detail)

    fun verificationFailed(detail: String? = null) =
        LivePhotoException("输出文件校验未通过，源文件已保留。", detail)

    fun saveFailed(detail: String? = null) =
        LivePhotoException("保存到系统相册失败，源文件已保留。", detail)
}
