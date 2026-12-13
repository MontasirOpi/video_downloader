package com.videosaver.android

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.videosaver.android.databinding.ActivityMainBinding

class MainActivity : ComponentActivity() {
    private lateinit var binding: ActivityMainBinding
    private val model by viewModels<DownloadViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(0, 0),
            navigationBarStyle = SystemBarStyle.light(0, getColor(R.color.surface)),
        )
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            WindowInsetsCompat.CONSUMED
        }

        binding.pasteButton.setOnClickListener { pasteLink() }
        binding.downloadButton.setOnClickListener { startDownload() }
        binding.videoLink.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_GO) return@setOnEditorActionListener false
            startDownload()
            true
        }
        model.state.observe(this, ::render)
        if (savedInstanceState == null) receiveShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveShare(intent)
    }

    private fun receiveShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        val clip = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val link = VideoLink.fromText(extra)
            ?: VideoLink.fromText(clip?.text ?: clip?.uri?.toString())
        if (link == null) model.invalidLink() else fillLink(link)
    }

    private fun pasteLink() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.let { it.text ?: it.uri?.toString() }
        if (text.isNullOrBlank()) {
            Toast.makeText(this, R.string.error_empty_clipboard, Toast.LENGTH_SHORT).show()
            return
        }
        val link = VideoLink.fromText(text)
        if (link == null) model.invalidLink() else fillLink(link)
    }

    private fun fillLink(link: String) {
        binding.videoLink.setText(link)
        binding.videoLink.setSelection(link.length)
        model.linkChanged()
    }

    private fun startDownload() {
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(binding.videoLink.windowToken, 0)
        binding.videoLink.clearFocus()
        model.download(binding.videoLink.text)
    }

    private fun render(state: DownloadState) = with(binding) {
        val busy = state is DownloadState.Resolving || state is DownloadState.Downloading ||
            state is DownloadState.Saving
        downloadButton.isEnabled = !busy
        statusPanel.isVisible = state != DownloadState.Ready
        statusPanel.backgroundTintList = if (state is DownloadState.Error) {
            ColorStateList.valueOf(getColor(R.color.error_soft))
        } else {
            null
        }
        statusTitle.setTextColor(getColor(if (state is DownloadState.Error) R.color.error else R.color.ink))
        progress.isVisible = busy
        statusDetail.isVisible = state is DownloadState.Complete || state is DownloadState.Error
        openButton.isVisible = state is DownloadState.Complete
        openButton.setOnClickListener(null)

        when (state) {
            DownloadState.Ready -> Unit
            DownloadState.Resolving -> {
                statusTitle.setText(R.string.resolving)
                progress.isIndeterminate = true
            }
            is DownloadState.Downloading -> {
                val percent = state.percent
                statusTitle.text = if (percent == null) getString(R.string.downloading)
                else getString(R.string.progress, percent)
                progress.isIndeterminate = percent == null
                if (percent != null) progress.setProgress(percent, true)
            }
            DownloadState.Saving -> {
                statusTitle.setText(R.string.saving)
                progress.isIndeterminate = true
            }
            is DownloadState.Complete -> {
                statusTitle.setText(R.string.saved)
                statusDetail.text = getString(R.string.saved_detail, state.video.displayName)
                openButton.setOnClickListener { openVideo(state.video) }
            }
            is DownloadState.Error -> {
                statusTitle.setText(R.string.error_title)
                statusDetail.text = state.code?.let { getString(state.message, it) } ?: getString(state.message)
            }
        }
    }

    private fun openVideo(video: SavedVideo) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(video.uri, video.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.error_player, Toast.LENGTH_LONG).show()
        }
    }
}
