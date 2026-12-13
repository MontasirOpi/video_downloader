package com.videosaver.android

import android.content.Context
import com.chaquo.python.PyException
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.net.URL
import org.json.JSONException
import org.json.JSONObject

internal data class MediaRequest(
    val url: URL,
    val extension: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val stream: String? = null,
)

internal sealed interface DownloadChoice {
    data class Video(
        val source: MediaRequest,
        val audio: MediaRequest? = null,
        val height: Int = 0,
        val backup: Video? = null,
    ) : DownloadChoice
    data class Audio(val source: MediaRequest, val extract: Boolean, val bitrate: Int = 0) : DownloadChoice
}

internal data class DownloadOptions(
    val title: String,
    val source: String,
    val videos: List<DownloadChoice.Video>,
    val audio: DownloadChoice.Audio?,
)

internal object SocialMediaResolver {
    fun resolve(context: Context, url: URL): DownloadOptions {
        val result = try {
            JSONObject(python(context).getModule("social_media")
                .callAttr("resolve", url.toExternalForm(), context.cacheDir.absolutePath).toString())
        } catch (_: PyException) {
            throw DownloadException(R.string.error_social)
        } catch (_: JSONException) {
            throw DownloadException(R.string.error_social)
        }

        if (result.optString("status") == "live") throw DownloadException(R.string.error_live_video)
        val options = result.optJSONArray("videos")
        val videos = List(options?.length() ?: 0) { index ->
            val item = options!!.getJSONObject(index)
            val primary = readVideo(item)
            val backup = item.optJSONObject("backup")?.let(::readVideo)
            primary.copy(backup = backup?.takeIf { it.height == primary.height && it.height > 0 })
        }
        val audio = result.optJSONObject("audio_only")?.let { item ->
            DownloadChoice.Audio(readRequest(item.getJSONObject("source")),
                item.optBoolean("extract"), item.optInt("bitrate"))
        }
        if (videos.isEmpty() && audio == null) throw DownloadException(R.string.error_social)
        val title = result.optString("title").takeUnless { result.isNull("title") || it.isBlank() }
        return DownloadOptions(title ?: url.host, url.host.removePrefix("www."), videos, audio)
    }

    fun transfer(context: Context, stream: String, destination: File) {
        val success = try {
            python(context).getModule("social_media")
                .callAttr("transfer_stream", stream, destination.absolutePath).toBoolean()
        } catch (_: PyException) {
            false
        }
        if (!success || destination.length() == 0L) throw DownloadException(R.string.error_incomplete)
    }

    @Synchronized
    private fun python(context: Context): Python {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        return Python.getInstance()
    }

    private fun readVideo(item: JSONObject) = DownloadChoice.Video(
        readRequest(item.getJSONObject("video")),
        item.optJSONObject("audio")?.let(::readRequest),
        item.optInt("height"),
    )

    private fun readRequest(json: JSONObject): MediaRequest {
        val url = VideoLink.asUrl(json.optString("url")) ?: throw DownloadException(R.string.error_social)
        val headers = json.optJSONObject("headers")
        val values = headers?.keys()?.asSequence()?.associateWith { headers.optString(it) }.orEmpty()
        return MediaRequest(url, json.optString("extension"), values, json.optJSONObject("stream")?.toString())
    }
}
