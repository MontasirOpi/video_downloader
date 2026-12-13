package com.videosaver.android

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.webkit.URLUtil
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal data class SavedVideo(val uri: Uri, val displayName: String, val mimeType: String)

internal class DownloadException(val messageId: Int, val code: Int? = null) : IOException()

internal class VideoDownload(private val context: Context) {
    private val invalidFileNameCharacters = Regex("""[\p{Cntrl}/\\:*?"<>|]""")

    suspend fun save(
        url: URL,
        resolving: suspend () -> Unit,
        update: suspend (Int?) -> Unit,
        saving: suspend () -> Unit,
    ): SavedVideo {
        val social = if (SocialMediaResolver.supports(url)) {
            resolving()
            SocialMediaResolver.resolve(context, url)
        } else {
            null
        }
        val video = File.createTempFile("video-", ".part", context.cacheDir)
        try {
            val request = social?.video ?: MediaRequest(url)
            val (name, format) = fetchVideo(request, video, update)
            val title = social?.title?.let { "$it.${format.extension}" } ?: name
            val audio = social?.audio
            if (audio == null) {
                saving()
                checkVideo(video)
                return publish(video, displayName(title, format.extension), format.mime)
            }
            return saveWithAudio(video, audio, title, update, saving)
        } finally {
            video.delete()
        }
    }

    private suspend fun fetchVideo(
        request: MediaRequest,
        destination: File,
        update: suspend (Int?) -> Unit,
    ): Pair<String, VideoFormat> {
        val connection = openVideo(request)
        try {
            val name = URLUtil.guessFileName(
                connection.url.toExternalForm(),
                connection.getHeaderField("Content-Disposition"),
                null,
            )
            val format = VideoFormat.resolve(connection.contentType, name, request.extension)
                ?: throw DownloadException(R.string.error_direct_link)
            connection.inputStream.use { input ->
                copyDownload(input, destination, connection.contentLengthLong, update)
            }
            return name to format
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun saveWithAudio(
        video: File,
        audioRequest: MediaRequest,
        title: String,
        update: suspend (Int?) -> Unit,
        saving: suspend () -> Unit,
    ): SavedVideo {
        val audio = File.createTempFile("audio-", ".part", context.cacheDir)
        try {
            val connection = openVideo(audioRequest)
            try {
                connection.inputStream.use { input ->
                    copyDownload(input, audio, connection.contentLengthLong, update)
                }
            } finally {
                connection.disconnect()
            }
            saving()
            val merged = File.createTempFile("merged-", ".mp4", context.cacheDir)
            try {
                Mp4Muxer.combine(video, audio, merged)
                checkVideo(merged)
                return publish(merged, displayName(title, "mp4"), "video/mp4")
            } finally {
                merged.delete()
            }
        } finally {
            audio.delete()
        }
    }

    private fun openVideo(request: MediaRequest): HttpURLConnection {
        var url = request.url
        repeat(6) {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Accept", "video/*, audio/*, application/octet-stream;q=0.9, */*;q=0.1")
            }

            var retainConnection = false
            try {
                when (val code = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        retainConnection = true
                        return connection
                    }
                    301, 302, 303, 307, 308 -> {
                        val location = connection.getHeaderField("Location")
                            ?: throw DownloadException(R.string.error_redirect)
                        url = VideoLink.asUrl(URL(url, location).toExternalForm())
                            ?: throw DownloadException(R.string.error_redirect)
                    }
                    401, 403 -> throw DownloadException(R.string.error_access)
                    404, 410 -> throw DownloadException(R.string.error_missing)
                    else -> throw DownloadException(R.string.error_http, code)
                }
            } finally {
                if (!retainConnection) connection.disconnect()
            }
        }
        throw DownloadException(R.string.error_redirect)
    }

    private suspend fun copyDownload(
        input: InputStream,
        file: File,
        total: Long,
        update: suspend (Int?) -> Unit,
    ) {
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        var lastUpdate = SystemClock.elapsedRealtime()
        update(if (total > 0) 0 else null)

        file.outputStream().buffered().use { output ->
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                output.write(buffer, 0, count)
                bytes += count
                val now = SystemClock.elapsedRealtime()
                if (total > 0 && now - lastUpdate >= 200) {
                    update((100.0 * bytes / total).toInt().coerceIn(0, 99))
                    lastUpdate = now
                }
            }
        }

        if (bytes == 0L || total >= 0 && total != bytes) {
            throw DownloadException(R.string.error_incomplete)
        }
    }

    private fun checkVideo(file: File) {
        val extractor = MediaExtractor()
        val hasVideo = try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).any { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            }
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } finally {
            extractor.release()
        }
        if (!hasVideo) throw DownloadException(R.string.error_video_format)
    }

    private fun publish(file: File, name: String, mime: String): SavedVideo {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VideoSaver")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw DownloadException(R.string.error_gallery)
        var published = false
        try {
            val output = resolver.openOutputStream(uri) ?: throw DownloadException(R.string.error_gallery)
            output.use { destination -> file.inputStream().use { it.copyTo(destination) } }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) {
                throw DownloadException(R.string.error_gallery)
            }
            published = true
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }

        val savedName = runCatching {
            resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return SavedVideo(uri, savedName ?: name, mime)
    }

    private fun displayName(name: String, extension: String): String {
        val base = name.substringBeforeLast('.', name)
            .replace(invalidFileNameCharacters, "_")
            .take(48)
            .trim(' ', '.')
            .ifBlank { "Video" }
        return "$base.$extension"
    }

    private enum class VideoFormat(val extension: String, val mime: String, val aliases: Set<String> = emptySet()) {
        MP4("mp4", "video/mp4", setOf("video/x-m4v")),
        WEBM("webm", "video/webm"),
        MKV("mkv", "video/x-matroska", setOf("video/matroska")),
        MOV("mov", "video/quicktime"),
        THREE_GP("3gp", "video/3gpp");

        companion object {
            fun resolve(contentType: String?, name: String, hint: String?): VideoFormat? {
                val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
                entries.firstOrNull { mime == it.mime || mime in it.aliases }?.let { return it }
                if (!mime.isNullOrBlank() && mime != "application/octet-stream" &&
                    mime != "binary/octet-stream" && mime != "application/download"
                ) return null
                val extension = (hint ?: name.substringAfterLast('.', "")).lowercase()
                if (extension == "m4v") return MP4
                return entries.firstOrNull { it.extension == extension }
            }
        }
    }
}
