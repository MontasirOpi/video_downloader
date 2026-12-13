package com.videosaver.android

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

internal object Mp4Muxer {
    private const val MAX_SAMPLE_BYTES = 32 * 1024 * 1024

    fun combine(video: File, audio: File, output: File, webm: Boolean, requireAudio: Boolean) {
        compatible {
            openTrack(video, "video/")?.use { picture ->
                openTrack(audio, "audio/").use { sound ->
                    if (requireAudio && sound == null) throw IOException("Missing audio track")
                    mux(output, webm, listOfNotNull(picture, sound))
                }
            } ?: throw IOException("Missing video track")
        }
    }

    fun extractAudio(input: File, output: File): String = compatible {
        openTrack(input, "audio/")?.use { track ->
            val mime = track.format.getString(MediaFormat.KEY_MIME)
            when (mime) {
                MediaFormat.MIMETYPE_AUDIO_AAC -> {
                    mux(output, false, listOf(track))
                    "m4a"
                }
                MediaFormat.MIMETYPE_AUDIO_OPUS, MediaFormat.MIMETYPE_AUDIO_VORBIS -> {
                    mux(output, true, listOf(track))
                    "webm"
                }
                MediaFormat.MIMETYPE_AUDIO_MPEG -> {
                    output.outputStream().buffered().use { file ->
                        copySamples(track.extractor) { buffer, info ->
                            file.write(buffer.array(), info.offset, info.size)
                        }
                    }
                    "mp3"
                }
                else -> throw DownloadException(R.string.error_audio_track)
            }
        } ?: throw DownloadException(R.string.error_audio_track)
    }

    private fun mux(file: File, webm: Boolean, tracks: List<Track>) {
        val format = if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        val muxer = MediaMuxer(file.absolutePath, format)
        try {
            val rotation = tracks.first().format.getInteger(MediaFormat.KEY_ROTATION, 0)
            if (!webm && rotation in listOf(90, 180, 270)) muxer.setOrientationHint(rotation)
            val indexes = tracks.map { muxer.addTrack(it.format) }
            muxer.start()
            tracks.zip(indexes).forEach { (track, index) ->
                copySamples(track.extractor) { buffer, info -> muxer.writeSampleData(index, buffer, info) }
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private inline fun <T> compatible(action: () -> T): T = try {
        action()
    } catch (error: DownloadException) {
        throw error
    } catch (_: IOException) {
        throw DownloadException(R.string.error_merge)
    } catch (_: IllegalArgumentException) {
        throw DownloadException(R.string.error_merge)
    } catch (_: IllegalStateException) {
        throw DownloadException(R.string.error_merge)
    }

    private fun openTrack(file: File, prefix: String): Track? {
        val input = MediaExtractor()
        try {
            input.setDataSource(file.absolutePath)
            for (index in 0 until input.trackCount) {
                val format = input.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) {
                    input.selectTrack(index)
                    return Track(input, format)
                }
            }
        } catch (error: Exception) {
            input.release()
            throw error
        }
        input.release()
        return null
    }

    private class Track(val extractor: MediaExtractor, val format: MediaFormat) : Closeable {
        override fun close() = extractor.release()
    }

    private inline fun copySamples(input: MediaExtractor, write: (ByteBuffer, MediaCodec.BufferInfo) -> Unit) {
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
            } else 0
            info.set(0, read, input.sampleTime, flags)
            write(buffer, info)
            input.advance()
        }
    }
}
