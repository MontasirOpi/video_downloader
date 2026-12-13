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
    data object Ready : DownloadState
    data object Resolving : DownloadState
    data class Downloading(val percent: Int?) : DownloadState
    data object Saving : DownloadState
    data class Complete(val video: SavedVideo) : DownloadState
    data class Error(val message: Int, val code: Int? = null) : DownloadState
}

internal class DownloadViewModel(application: Application) : AndroidViewModel(application) {
    private val downloader = VideoDownload(application)
    private val mutableState = MutableLiveData<DownloadState>(DownloadState.Ready)
    val state: LiveData<DownloadState> = mutableState

    private val busy: Boolean
        get() = mutableState.value is DownloadState.Resolving ||
            mutableState.value is DownloadState.Downloading ||
            mutableState.value is DownloadState.Saving

    fun linkChanged() {
        if (!busy) mutableState.value = DownloadState.Ready
    }

    fun invalidLink() {
        if (!busy) mutableState.value = DownloadState.Error(R.string.error_link)
    }

    fun download(input: CharSequence) {
        if (busy) return
        val url = VideoLink.fromText(input)?.let(VideoLink::asUrl)
        if (url == null) {
            invalidLink()
            return
        }

        mutableState.value = DownloadState.Downloading(null)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val video = downloader.save(url,
                        resolving = {
                            withContext(Dispatchers.Main) {
                                mutableState.value = DownloadState.Resolving
                            }
                        },
                        update = { percent ->
                            withContext(Dispatchers.Main) {
                                mutableState.value = DownloadState.Downloading(percent)
                            }
                        },
                        saving = {
                            withContext(Dispatchers.Main) {
                                mutableState.value = DownloadState.Saving
                            }
                        },
                    )
                    DownloadState.Complete(video)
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
            mutableState.value = result
        }
    }
}
