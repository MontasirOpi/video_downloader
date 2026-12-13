package com.videosaver.android

import android.app.Application
import android.system.ErrnoException
import android.system.OsConstants
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface DownloadState {
    data object InvalidLink : DownloadState
    data object Ready : DownloadState
    data object Resolving : DownloadState
    data class Downloading(val percent: Int?) : DownloadState
    data object Saving : DownloadState
    data class Complete(val video: SavedVideo) : DownloadState
    data class Error(val message: Int, val code: Int? = null) : DownloadState
}

internal data class DownloadSelection(
    val options: DownloadOptions,
    val videoIndex: Int = 0,
    val audioMode: Boolean = options.videos.isEmpty(),
) {
    val choice: DownloadChoice?
        get() = if (audioMode) options.audio else options.videos.getOrNull(videoIndex)
}

internal class DownloadViewModel(application: Application) : AndroidViewModel(application) {
    private val downloader = VideoDownload(application)
    private val mutableState = MutableLiveData<DownloadState>(DownloadState.Ready)
    private val mutableSelection = MutableLiveData<DownloadSelection?>(null)
    val state: LiveData<DownloadState> = mutableState
    val selection: LiveData<DownloadSelection?> = mutableSelection

    val busy: Boolean
        get() = mutableState.value is DownloadState.Resolving ||
            mutableState.value is DownloadState.Downloading || mutableState.value is DownloadState.Saving

    fun linkChanged() {
        if (busy) return
        mutableSelection.value = null
        mutableState.value = DownloadState.Ready
    }

    fun invalidLink() {
        if (busy) return
        mutableSelection.value = null
        mutableState.value = DownloadState.InvalidLink
    }

    fun selectAudio(audio: Boolean) {
        val current = mutableSelection.value ?: return
        if (busy || (audio && current.options.audio == null) ||
            (!audio && current.options.videos.isEmpty())) return
        mutableSelection.value = current.copy(audioMode = audio)
    }

    fun selectVideo(index: Int) {
        val current = mutableSelection.value ?: return
        if (!busy && index in current.options.videos.indices) {
            mutableSelection.value = current.copy(videoIndex = index, audioMode = false)
        }
    }

    fun analyze(input: CharSequence) {
        if (busy) return
        val url = VideoLink.fromText(input)?.let(VideoLink::asUrl)
        if (url == null) {
            invalidLink()
            return
        }
        mutableSelection.value = null
        mutableState.value = DownloadState.Resolving
        viewModelScope.launch {
            mutableState.value = perform {
                val options = withContext(Dispatchers.IO) { downloader.inspect(url) }
                mutableSelection.value = DownloadSelection(options)
                DownloadState.Ready
            }
        }
    }

    fun save() {
        val selected = mutableSelection.value ?: return
        val choice = selected.choice ?: return
        if (busy) return
        mutableState.value = DownloadState.Downloading(null)
        viewModelScope.launch {
            mutableState.value = perform {
                val result = withContext(Dispatchers.IO) {
                    downloader.save(selected.options, choice,
                        update = { percent ->
                            withContext(Dispatchers.Main) {
                                mutableState.value = DownloadState.Downloading(percent)
                            }
                        },
                        saving = {
                            withContext(Dispatchers.Main) { mutableState.value = DownloadState.Saving }
                        },
                    )
                }
                DownloadState.Complete(result)
            }
            if (mutableState.value is DownloadState.Error && choice is DownloadChoice.Video) {
                val remaining = downloader.available(selected.options)
                if (remaining.videos.size < selected.options.videos.size) {
                    val original = remaining.videos.indexOfFirst { it.height == 0 }.coerceAtLeast(0)
                    mutableSelection.value = if (remaining.videos.isEmpty() && remaining.audio == null) null
                        else DownloadSelection(remaining, original)
                }
            }
        }
    }

    private suspend fun perform(action: suspend () -> DownloadState): DownloadState = try {
        action()
    } catch (error: DownloadException) {
        DownloadState.Error(error.messageId, error.code)
    } catch (_: SocketTimeoutException) {
        DownloadState.Error(R.string.error_timeout)
    } catch (_: SecurityException) {
        DownloadState.Error(R.string.error_gallery)
    } catch (error: IOException) {
        val noSpace = (error.cause as? ErrnoException)?.errno == OsConstants.ENOSPC
        DownloadState.Error(if (noSpace) R.string.error_space else R.string.error_io)
    }
}
