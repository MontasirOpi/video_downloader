package com.videosaver.android

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

internal object Mp4Muxer {
    private const val MAX_SAMPLE_BYTES = 32 * 1024 * 1024

    fun combine(video: File, audio: File, output: File) {
        try {
            withTrack(video, "video/") { videoTrack, videoFormat ->
                withTrack(audio, "audio/") { audioTrack, audioFormat ->
                    val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val rotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION, 0)
                        if (rotation in listOf(90, 180, 270)) muxer.setOrientationHint(rotation)
                        val videoIndex = muxer.addTrack(videoFormat)
                        val audioIndex = muxer.addTrack(audioFormat)
                        muxer.start()
                        copySamples(videoTrack, muxer, videoIndex)
                        copySamples(audioTrack, muxer, audioIndex)
                        muxer.stop()
                    } finally {
                        muxer.release()
                    }
                }
            }
        } catch (_: IOException) {
            throw DownloadException(R.string.error_merge)
        } catch (_: IllegalArgumentException) {
            throw DownloadException(R.string.error_merge)
        } catch (_: IllegalStateException) {
            throw DownloadException(R.string.error_merge)
        }
    }

    private inline fun withTrack(
        file: File,
        prefix: String,
        action: (MediaExtractor, MediaFormat) -> Unit,
    ) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
            } ?: throw IOException("Missing media track")
            extractor.selectTrack(index)
            action(extractor, extractor.getTrackFormat(index))
        } finally {
            extractor.release()
        }
    }

    private fun copySamples(input: MediaExtractor, output: MediaMuxer, track: Int) {
        var buffer = ByteBuffer.allocate(256 * 1024)
        val info = MediaCodec.BufferInfo()
        if (input.sampleSize < 0) throw IOException("Empty media track")
        while (input.sampleSize >= 0) {
            val size = input.sampleSize
            if (size > MAX_SAMPLE_BYTES) throw IOException("Media sample is too large")
            if (buffer.capacity() < size) buffer = ByteBuffer.allocate(size.toInt())
            buffer.clear()
            val read = input.readSampleData(buffer, 0)
            if (read < 0) throw IOException("Media sample could not be read")
            val flags = if (input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            info.set(0, read, input.sampleTime, flags)
            output.writeSampleData(track, buffer, info)
            input.advance()
        }
    }
}
