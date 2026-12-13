package com.videosaver.android

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore

internal object MediaLibrary {
    private data class DatedItem(val media: SavedVideo, val added: Long)

    fun findSaved(context: Context): List<SavedVideo> {
        val video = read(context, MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
            Environment.DIRECTORY_MOVIES, "video/mp4")
        val audio = read(context, MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
            Environment.DIRECTORY_MUSIC, "audio/mp4")
        return (video + audio).sortedByDescending { it.added }.map { it.media }
    }

    private fun read(context: Context, collection: Uri, directory: String, mime: String): List<DatedItem> {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DURATION, MediaStore.MediaColumns.DATE_ADDED)
        return try {
            context.contentResolver.query(collection, columns,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0",
                arrayOf("$directory/VideoSaver/"), null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(DatedItem(SavedVideo(ContentUris.withAppendedId(collection, cursor.getLong(0)),
                            cursor.getString(1), cursor.getString(2) ?: mime, cursor.getLong(3)), cursor.getLong(4)))
                    }
                }
            }.orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }
    }
}
