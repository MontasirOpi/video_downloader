package com.videosaver.android

import java.net.URI
import java.net.URISyntaxException
import java.net.URL

internal object VideoLink {
    private val linkInText = Regex("""https?://[^\s<>"“”]+""", RegexOption.IGNORE_CASE)

    fun fromText(text: CharSequence?): String? {
        val value = text?.toString()?.trim().orEmpty()
        if (asUrl(value) != null) return value

        return linkInText.findAll(value)
            .map { it.value.trimEnd('.', ',', ';', '!', ')', ']', '}') }
            .firstOrNull { asUrl(it) != null }
    }

    fun asUrl(value: String): URL? {
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            return null
        }
        if (!isWeb(uri.scheme) || uri.host == null || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return uri.toURL()
    }

    private fun isWeb(scheme: String?): Boolean =
        scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true)
}
