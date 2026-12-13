package com.videosaver.android

import android.content.Context
import com.chaquo.python.PyException
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.net.URL
import java.util.Locale
import org.json.JSONException
import org.json.JSONObject

internal data class MediaRequest(
    val url: URL,
    val extension: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

internal data class SocialVideo(
    val title: String?,
    val video: MediaRequest,
    val audio: MediaRequest?,
)

internal object SocialMediaResolver {
    fun supports(url: URL): Boolean {
        val host = url.host.lowercase(Locale.ROOT).trimEnd('.')
        return host == "instagram.com" || host.endsWith(".instagram.com") ||
            host == "facebook.com" || host.endsWith(".facebook.com") ||
            host == "fb.watch" || host == "fb.com" || host == "www.fb.com"
    }

    fun resolve(context: Context, url: URL): SocialVideo {
        val result = try {
            JSONObject(python(context).getModule("social_media")
                .callAttr("resolve", url.toExternalForm()).toString())
        } catch (_: PyException) {
            throw DownloadException(R.string.error_social)
        } catch (_: JSONException) {
            throw DownloadException(R.string.error_social)
        }

        if (result.optString("status") == "live") {
            throw DownloadException(R.string.error_live_video)
        }
        val video = result.optJSONObject("video")?.let(::readRequest)
            ?: throw DownloadException(R.string.error_social)
        val audio = result.optJSONObject("audio")?.let(::readRequest)
        val title = result.optString("title", "").takeUnless { result.isNull("title") || it.isBlank() }
        return SocialVideo(title, video, audio)
    }

    @Synchronized
    private fun python(context: Context): Python {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        return Python.getInstance()
    }

    private fun readRequest(json: JSONObject): MediaRequest {
        val url = VideoLink.asUrl(json.optString("url"))
            ?: throw DownloadException(R.string.error_social)
        val headers = json.optJSONObject("headers")
        val values = headers?.keys()?.asSequence()?.associateWith { headers.optString(it) }.orEmpty()
        return MediaRequest(url, json.optString("extension"), values)
    }
}
