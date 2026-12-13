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
import java.nio.file.Files
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

internal data class SavedVideo(
    val uri: Uri, val displayName: String, val mimeType: String, val duration: Long = 0,
) {
    val isAudio: Boolean get() = mimeType.startsWith("audio/")
}

internal class DownloadException(val messageId: Int, val code: Int? = null) : IOException()

internal class VideoDownload(private val context: Context) {
    private val invalidFileNameCharacters = Regex("""[\p{Cntrl}/\\:*?"<>|]""")

    fun inspect(url: URL): DownloadOptions {
        val directName = URLUtil.guessFileName(url.toExternalForm(), null, null)
        MediaFormatType.byName(directName)?.let { return direct(url, directName, it) }
        try {
            val connection = openVideo(MediaRequest(url))
            try {
                val name = fileName(connection)
                MediaFormatType.resolve(connection.contentType, name, null)?.let {
                    return direct(connection.url, name, it)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            // The page resolver may handle a site with a distinct media endpoint.
        }
        val options = available(SocialMediaResolver.resolve(context, url))
        if (options.videos.isEmpty() && options.audio == null) throw DownloadException(R.string.error_social)
        return options
    }

    private fun direct(url: URL, fileName: String, type: MediaFormatType): DownloadOptions {
        val request = MediaRequest(url, type.extension)
        val videos = if (type.isAudio) emptyList() else listOf(DownloadChoice.Video(request))
        return DownloadOptions(fileName.substringBeforeLast('.'), url.host.removePrefix("www."),
            videos, DownloadChoice.Audio(request, extract = !type.isAudio))
    }

    suspend fun save(
        options: DownloadOptions,
        choice: DownloadChoice,
        update: suspend (Int?) -> Unit,
        saving: suspend () -> Unit,
    ): SavedVideo {
        try {
            return attempt(options, choice, update, saving)
        } catch (error: IOException) {
            val backup = (choice as? DownloadChoice.Video)?.backup ?: throw error
            if (error is DownloadException && error.messageId in setOf(R.string.error_gallery, R.string.error_space)) throw error
            if (error.cause is android.system.ErrnoException) throw error
            currentCoroutineContext().ensureActive()
            update(null)
            return attempt(options, backup, update, saving)
        }
    }

    // Some hosts return a plausible header but an invalid file. Quarantine only
    // that exact rendition for a short time, never Original or a network timeout.
    fun available(options: DownloadOptions): DownloadOptions {
        fun usable(video: DownloadChoice.Video): Boolean {
            val failure = rejected.get(video.source.url.toExternalForm()) ?: return true
            return video.height == 0 || SystemClock.elapsedRealtime() - failure > 10 * 60_000L
        }
        return options.copy(videos = options.videos.mapNotNull { video ->
            val backup = video.backup?.takeIf(::usable)
            if (usable(video)) video.copy(backup = backup) else backup
        })
    }

    private companion object {
        val rejected = android.util.LruCache<String, Long>(64)
    }

    private suspend fun attempt(
        options: DownloadOptions,
        choice: DownloadChoice,
        update: suspend (Int?) -> Unit,
        saving: suspend () -> Unit,
    ): SavedVideo {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "media-").toFile()
        return try {
            when (choice) {
                is DownloadChoice.Video -> saveVideo(directory, options.title, choice, update, saving)
                is DownloadChoice.Audio -> saveAudio(directory, options.title, choice, update, saving)
            }
        } catch (error: DownloadException) {
            if (choice is DownloadChoice.Video && choice.height > 0 && error.messageId in setOf(
                    R.string.error_merge, R.string.error_video_format, R.string.error_direct_link,
                    R.string.error_access, R.string.error_missing,
                )) {
                rejected.put(choice.source.url.toExternalForm(), SystemClock.elapsedRealtime())
            }
            throw error
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun saveVideo(
        directory: File, title: String, choice: DownloadChoice.Video,
        update: suspend (Int?) -> Unit, saving: suspend () -> Unit,
    ): SavedVideo {
        val video = File(directory, "video.part")
        val audio = choice.audio
        val format = fetch(choice.source, video) { percent ->
            update(if (audio != null) percent?.let { it * 85 / 100 } else percent)
        }
        if (audio == null && choice.source.stream == null) {
            saving()
            checkTrack(video, audioOnly = false)
            return publish(video, displayName(title, format.extension), format.mime)
        }
        val sound = if (audio == null) video else File(directory, "audio.part").also { file ->
            fetch(audio, file) { percent -> update(percent?.let { 85 + it * 15 / 100 }) }
        }
        saving()
        val webm = format.extension == "webm"
        val resultType = if (webm) MediaFormatType.WEBM else MediaFormatType.MP4
        val merged = File(directory, "merged.${resultType.extension}")
        Mp4Muxer.combine(video, sound, merged, webm, requireAudio = audio != null)
        checkTrack(merged, audioOnly = false)
        return publish(merged, displayName(title, resultType.extension), resultType.mime)
    }

    private suspend fun saveAudio(
        directory: File, title: String, choice: DownloadChoice.Audio,
        update: suspend (Int?) -> Unit, saving: suspend () -> Unit,
    ): SavedVideo {
        val source = File(directory, "source.part")
        val format = fetch(choice.source, source, update)
        saving()
        if (!choice.extract && choice.source.stream == null) {
            checkTrack(source, audioOnly = true)
            val audioType = MediaFormatType.byExtension(choice.source.extension.orEmpty(), audio = true)
                ?: format.takeIf { it.isAudio } ?: throw DownloadException(R.string.error_audio_track)
            return publish(source, displayName(title, audioType.extension), audioType.mime)
        }
        val extracted = File(directory, "audio.part")
        val extension = Mp4Muxer.extractAudio(source, extracted)
        val type = MediaFormatType.byExtension(extension, audio = true)
            ?: throw DownloadException(R.string.error_audio_track)
        checkTrack(extracted, audioOnly = true)
        return publish(extracted, displayName(title, extension), type.mime)
    }

    private suspend fun fetch(
        request: MediaRequest, destination: File, update: suspend (Int?) -> Unit,
    ): MediaFormatType {
        request.stream?.let { stream ->
            update(null)
            SocialMediaResolver.transfer(context, stream, destination)
            currentCoroutineContext().ensureActive()
            return MediaFormatType.byExtension(request.extension.orEmpty()) ?: MediaFormatType.MP4
        }
        val connection = openVideo(request)
        try {
            val type = MediaFormatType.resolve(connection.contentType, fileName(connection), request.extension)
                ?: throw DownloadException(R.string.error_direct_link)
            connection.inputStream.use { input ->
                copyDownload(input, destination, connection.contentLengthLong, update)
            }
            return type
        } finally {
            connection.disconnect()
        }
    }

    private fun fileName(connection: HttpURLConnection): String = URLUtil.guessFileName(
        connection.url.toExternalForm(), connection.getHeaderField("Content-Disposition"), null,
    )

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
                currentCoroutineContext().ensureActive()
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

    private fun checkTrack(file: File, audioOnly: Boolean) {
        val extractor = MediaExtractor()
        val valid = try {
            extractor.setDataSource(file.absolutePath)
            val types = (0 until extractor.trackCount).mapNotNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
            }
            val hasVideo = types.any { it.startsWith("video/") }
            if (audioOnly) !hasVideo && types.any { it.startsWith("audio/") } else hasVideo
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } finally {
            extractor.release()
        }
        if (!valid) throw DownloadException(if (audioOnly) R.string.error_audio_track else R.string.error_video_format)
    }

    private fun publish(file: File, name: String, mime: String): SavedVideo {
        val resolver = context.contentResolver
        val isAudio = mime.startsWith("audio/")
        val folder = if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${folder}/VideoSaver")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (isAudio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw DownloadException(R.string.error_gallery)
        var published = false
        try {
            val output = resolver.openOutputStream(uri) ?: throw DownloadException(R.string.error_gallery)
            output.use { destination -> file.inputStream().use { it.copyTo(destination) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) != 1) {
                throw DownloadException(R.string.error_gallery)
            }
            published = true
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }

        val savedName = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return SavedVideo(uri, savedName ?: name, mime)
    }

    private fun displayName(name: String, extension: String): String {
        val base = name
            .replace(invalidFileNameCharacters, "_")
            .take(48)
            .trim(' ', '.')
            .ifBlank { "Video" }
        return "$base.$extension"
    }

    private enum class MediaFormatType(val extension: String, val mime: String, vararg val aliases: String) {
        MP4("mp4", "video/mp4", "video/x-m4v", "application/mp4"),
        WEBM("webm", "video/webm"),
        MKV("mkv", "video/x-matroska"),
        MOV("mov", "video/quicktime"),
        THREE_GP("3gp", "video/3gpp"),
        M4A("m4a", "audio/mp4", "audio/x-m4a"),
        AUDIO_WEBM("webm", "audio/webm"),
        OPUS("opus", "audio/opus"),
        OGG("ogg", "audio/ogg", "application/ogg"),
        MP3("mp3", "audio/mpeg", "audio/mp3"),
        AAC("aac", "audio/aac", "audio/aacp"),
        FLAC("flac", "audio/flac", "audio/x-flac"),
        WAV("wav", "audio/wav", "audio/x-wav");

        val isAudio: Boolean get() = mime.startsWith("audio/")

        companion object {
            fun byExtension(extension: String, audio: Boolean = false): MediaFormatType? =
                when (extension.lowercase()) {
                    "m4v" -> MP4
                    "mp4" -> if (audio) M4A else MP4
                    "webm" -> if (audio) AUDIO_WEBM else WEBM
                    else -> entries.firstOrNull { it.extension == extension.lowercase() }
                }

            fun byName(name: String): MediaFormatType? = byExtension(name.substringAfterLast('.', ""))

            fun resolve(contentType: String?, name: String, hint: String?): MediaFormatType? {
                val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
                if (mime != null) entries.firstOrNull { mime == it.mime || mime in it.aliases }
                    ?.let { return it }
                if (!mime.isNullOrBlank() && mime !in setOf(
                        "application/octet-stream", "binary/octet-stream", "application/download",
                    )) return null
                return hint?.let { byExtension(it) } ?: byName(name)
            }
        }
    }
}
