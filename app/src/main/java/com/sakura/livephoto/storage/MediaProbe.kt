package com.sakura.livephoto.storage

import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import com.sakura.livephoto.core.InspectedSource
import com.sakura.livephoto.core.LivePhotoException
import com.sakura.livephoto.core.LivePhotoErrors
import com.sakura.livephoto.core.copyRangeTo
import java.io.File
import java.io.FileInputStream

data class VideoInfo(
    val videoMime: String,
    val audioMime: String?,
    val durationUs: Long?,
    val frameRate: Float?
)

object MediaProbe {
    fun extractVideo(source: File, inspection: InspectedSource, destination: File) {
        destination.parentFile?.mkdirs()
        destination.outputStream().buffered(128 * 1024).use { output ->
            source.copyRangeTo(output, inspection.videoStart, inspection.videoEnd)
        }
    }

    fun inspectVideo(videoFile: File): VideoInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(videoFile.absolutePath)
            var videoMime: String? = null
            var audioMime: String? = null
            var durationUs: Long? = null
            var frameRate: Float? = null
            var videoTrackIndex: Int? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") && videoMime == null -> {
                        videoMime = mime
                        videoTrackIndex = index
                        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            format.getLong(MediaFormat.KEY_DURATION)
                        } else {
                            null
                        }
                        frameRate = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                                .getOrElse { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
                        } else {
                            null
                        }
                    }

                    mime.startsWith("audio/") && audioMime == null -> audioMime = mime
                }
            }
            if (videoMime == null) {
                throw LivePhotoErrors.videoNotDecodable("No video track")
            }
            videoTrackIndex?.let { index ->
                val duration = durationUs
                if (duration != null && duration > 0) {
                    val count = runCatching {
                        extractor.selectTrack(index)
                        var frames = 0
                        while (extractor.sampleTime >= 0) {
                            frames++
                            if (!extractor.advance()) break
                        }
                        extractor.unselectTrack(index)
                        frames
                    }.getOrDefault(0)
                    if (count > 0) {
                        frameRate = (count * 1_000_000f / duration)
                    }
                }
            }
            return VideoInfo(videoMime, audioMime, durationUs, frameRate)
        } catch (error: LivePhotoException) {
            throw error
        } catch (error: Exception) {
            throw LivePhotoErrors.videoNotDecodable(error.message)
        } finally {
            extractor.release()
        }
    }

    fun validateImage(file: File, inspection: InspectedSource) {
        val primary = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, primary)
        if (primary.outMimeType != "image/jpeg" || primary.outWidth <= 0 || primary.outHeight <= 0) {
            throw LivePhotoErrors.verificationFailed("Primary JPEG cannot be decoded")
        }

        val gainMapStart = inspection.layout.gainMapStart ?: return
        FileInputStream(file).use { input ->
            input.channel.position(gainMapStart)
            val gainMap = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, gainMap)
            if (gainMap.outMimeType != "image/jpeg" ||
                gainMap.outWidth <= 0 || gainMap.outHeight <= 0
            ) {
                throw LivePhotoErrors.verificationFailed("GainMap JPEG cannot be decoded")
            }
        }
    }
}
