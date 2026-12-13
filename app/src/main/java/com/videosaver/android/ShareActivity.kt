package com.videosaver.android

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.view.isVisible
import com.videosaver.android.databinding.ActivityShareBinding

class ShareActivity : ComponentActivity() {
    private val model by viewModels<DownloadViewModel>()
    private lateinit var sheet: ActivityShareBinding
    private var link: String? = null
    private var sending = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        enqueue()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_SEND) {
            finish()
            return
        }
        sheet = ActivityShareBinding.inflate(layoutInflater)
        setContentView(sheet.root)
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        sheet.close.setOnClickListener { finish() }
        var startY = 0f
        sheet.grip.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> startY = event.rawY
                MotionEvent.ACTION_MOVE -> sheet.root.translationY = (event.rawY - startY).coerceAtLeast(0f)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP && sheet.root.translationY > view.height * 2) {
                        finish()
                    } else sheet.root.animate().translationY(0f).setDuration(160).start()
                    view.performClick()
                }
            }
            true
        }
        val clip = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        link = VideoLink.fromText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
            ?: VideoLink.fromText(clip?.text ?: clip?.uri?.toString())
        sheet.video.setOnClickListener { model.selectAudio(false) }
        sheet.audio.setOnClickListener { model.selectAudio(true) }
        if (model.state.value == DownloadState.Ready && model.selection.value == null) {
            model.analyze(link.orEmpty())
        }
        model.state.observe(this) { state ->
            sheet.loading.isVisible = state == DownloadState.Resolving
            sheet.options.isVisible = state == DownloadState.Ready
            sheet.save.isVisible = !sheet.loading.isVisible
            when (state) {
                DownloadState.Ready -> render()
                DownloadState.Resolving -> {
                    sheet.title.setText(R.string.checking_link)
                    sheet.source.text = link?.let(VideoLink::asUrl)?.host
                }
                DownloadState.InvalidLink -> {
                    sheet.title.setText(R.string.share_options)
                    sheet.source.setText(R.string.error_link)
                    sheet.save.setText(R.string.close_sheet)
                    sheet.save.setOnClickListener { finish() }
                }
                is DownloadState.Error -> {
                    sheet.title.setText(R.string.share_options)
                    sheet.source.text = state.code?.let { getString(state.message, it) } ?: getString(state.message)
                    sheet.save.setText(R.string.player_retry)
                    sheet.save.setOnClickListener { model.analyze(link.orEmpty()) }
                }
                else -> Unit
            }
        }
        model.selection.observe(this) { if (model.state.value == DownloadState.Ready) render() }
    }

    private fun render() = with(sheet) {
        val selected = model.selection.value ?: return@with
        val (formats, index, audioMode) = selected
        title.text = formats.title
        source.text = formats.source
        video.isVisible = formats.videos.isNotEmpty()
        audio.isVisible = formats.audio != null
        video.isSelected = !audioMode
        audio.isSelected = audioMode
        qualityLabel.isVisible = !audioMode && formats.videos.size > 1
        qualities.isVisible = audioMode || formats.videos.size > 1
        qualities.setOnCheckedChangeListener(null)
        qualities.removeAllViews()
        val labels = if (audioMode) {
            listOf(formats.audio?.bitrate?.takeIf { it > 0 }?.let { getString(R.string.audio_bitrate, it) }
                ?: getString(R.string.audio_guide))
        } else formats.videos.map {
            if (it.height > 0) getString(R.string.quality_resolution, it.height) else getString(R.string.quality_original)
        }
        labels.forEachIndexed { i, label ->
            qualities.addView(RadioButton(this@ShareActivity).apply {
                id = View.generateViewId()
                text = label
                minHeight = (48 * resources.displayMetrics.density).toInt()
                isChecked = i == (if (audioMode) 0 else index)
                isSaveEnabled = false
            }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        qualities.setOnCheckedChangeListener { group, checked ->
            val i = group.indexOfChild(group.findViewById<View>(checked))
            if (!audioMode && i >= 0 && i != index) model.selectVideo(i)
        }
        note.isVisible = !getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        save.setText(if (audioMode) R.string.download_audio else R.string.download_video)
        save.setOnClickListener {
            if (sending) return@setOnClickListener
            save.isEnabled = false
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else enqueue()
        }
    }

    private fun enqueue() {
        val selection = model.selection.value ?: return
        val url = link ?: return
        if (sending || isFinishing) return
        sending = true
        try {
            TransferService.start(this, url, selection)
            if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
                Toast.makeText(this, R.string.no_notifications, Toast.LENGTH_LONG).show()
            }
            finish()
        } catch (_: IllegalStateException) {
            sending = false
            sheet.save.isEnabled = true
            Toast.makeText(this, R.string.start_failure, Toast.LENGTH_LONG).show()
        }
    }
}
