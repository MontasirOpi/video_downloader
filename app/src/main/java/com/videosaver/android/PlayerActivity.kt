package com.videosaver.android

import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.activity.result.contract.ActivityResultContracts
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import com.videosaver.android.databinding.PlaybackControlsBinding
import kotlin.math.abs
import android.widget.PopupMenu
import android.widget.SeekBar
import androidx.activity.SystemBarStyle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import com.videosaver.android.databinding.ActivityPlayerBinding

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {
    private lateinit var binding: ActivityPlayerBinding
    private lateinit var controls: PlaybackControlsBinding
    private var locked = false
    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull().orEmpty()
        val mime = when (name.substringAfterLast('.').lowercase()) {
            "vtt" -> MimeTypes.TEXT_VTT
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            else -> {
                android.widget.Toast.makeText(this, R.string.subtitle_error, android.widget.Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
        }
        val subtitle = MediaItem.SubtitleConfiguration.Builder(uri).setMimeType(mime)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        val item = player.currentMediaItem ?: return@registerForActivityResult
        player.replaceMediaItem(player.currentMediaItemIndex, item.buildUpon()
            .setSubtitleConfigurations(listOf(subtitle)).build())
    }
    private lateinit var player: ExoPlayer
    private lateinit var items: List<Entry>
    private var session: MediaSession? = null
    private var fullscreen = false
    private var fill = false
    private var resumeOnStart = false
    private val prefs by lazy { getSharedPreferences("playback", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(getColor(R.color.player)))
        items = readQueue()
        if (items.isEmpty()) {
            finish()
            return
        }

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        controls = PlaybackControlsBinding.bind(binding.root.findViewById(R.id.controls))
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            if (fullscreen || isInPictureInPictureMode) view.setPadding(0, 0, 0, 0)
            else view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsetsCompat.CONSUMED
        }

        player = ExoPlayer.Builder(this).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        binding.mediaView.player = player
        controls.playerSpeed.text = getString(R.string.speed_value, "1")
        installGestures()
        controls.backTen.setOnClickListener { player.seekBack() }
        controls.forwardTen.setOnClickListener { player.seekForward() }
        controls.queue.setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.queue)
                .setSingleChoiceItems(items.map { it.title }.toTypedArray(), player.currentMediaItemIndex) { dialog, i ->
                    rememberPosition()
                    player.seekToDefaultPosition(i)
                    player.play()
                    dialog.dismiss()
                }.show()
        }
        controls.more.setOnClickListener { showMenu() }
        controls.playerLock.setOnClickListener { setLocked(true) }
        binding.unlock.setOnClickListener { setLocked(false) }
        binding.mediaView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            controls.playerTools.isVisible = view.height > 325 * resources.displayMetrics.density
        }
        binding.mediaView.setShowPreviousButton(items.size > 1)
        binding.mediaView.setShowNextButton(items.size > 1)
        binding.mediaView.setFullscreenButtonClickListener { updateFullscreen(it) }
        binding.mediaView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePipParams() }
        session = MediaSession.Builder(this, player).setId("VideoSaver-${System.identityHashCode(this)}").build()
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateTitle()
                binding.playerErrorPanel.isVisible = false
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.mediaView.keepScreenOn = isPlaying && !current().isAudio
                updatePipParams()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateInfo()
                updatePipParams()
            }

            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                controls.playerSpeed.text = getString(R.string.speed_value, playbackParameters.speed.toString().removeSuffix(".0"))
            }

            override fun onPlayerError(error: PlaybackException) {
                setLocked(false)
                binding.playerErrorPanel.isVisible = true
            }
        })

        controls.closePlayer.setOnClickListener { if (fullscreen) updateFullscreen(false) else finish() }
        controls.playerPip.setOnClickListener { showPip() }
        binding.playerRetry.setOnClickListener {
            binding.playerErrorPanel.isVisible = false
            player.prepare()
            player.play()
        }
        controls.playerSpeed.setOnClickListener { speedMenu() }
        controls.playerFit.setOnClickListener {
            fill = !fill
            binding.mediaView.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            controls.playerFit.contentDescription = getString(if (fill) R.string.player_fit else R.string.player_fill)
            controls.playerFit.isSelected = fill
            feedback(getString(if (fill) R.string.player_fill else R.string.player_fit))
        }
        controls.playerLoop.setOnClickListener {
            val loop = player.repeatMode != Player.REPEAT_MODE_ONE
            player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            controls.playerLoop.isSelected = loop
            controls.playerLoop.setColorFilter(getColor(if (loop) R.color.amber else android.R.color.white))
        }
        controls.playerMute.setOnClickListener { volumeDialog() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (locked) { setLocked(false); return }
                if (fullscreen) updateFullscreen(false) else finish()
            }
        })

        val index = (savedInstanceState?.getInt("index") ?: intent.getIntExtra("index", 0))
            .coerceIn(items.indices)
        val entry = items[index]
        val previous = if (prefs.getBoolean("resume", true)) prefs.getLong("position:${entry.uri}", 0L) else 0L
        player.setMediaItems(items.map(Entry::asItem), index, savedInstanceState?.getLong("position") ?: previous)
        player.prepare()
        player.playWhenReady = savedInstanceState?.getBoolean("playing") ?: true
        updateTitle()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::player.isInitialized) {
            outState.putInt("index", player.currentMediaItemIndex)
            outState.putLong("position", player.currentPosition)
            outState.putBoolean("playing", player.playWhenReady)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        if (::player.isInitialized) rememberPosition()
        super.onPause()
    }

    override fun onStop() {
        if (::player.isInitialized) {
            rememberPosition()
            if (!isInPictureInPictureMode) {
                resumeOnStart = player.playWhenReady
                player.pause()
            }
        }
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (resumeOnStart && ::player.isInitialized) player.play()
    }

    override fun onDestroy() {
        if (::player.isInitialized) {
            session?.release()
            binding.mediaView.player = null
            player.release()
        }
        super.onDestroy()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        binding.mediaView.useController = !isInPictureInPictureMode && !locked
        binding.unlock.isVisible = locked && !isInPictureInPictureMode
        updateChrome()
    }

    private fun updateTitle() {
        val entry = current()
        controls.playerTitle.text = entry.title.substringBeforeLast('.')
        updateInfo()
        controls.playerFit.isVisible = !entry.isAudio
        controls.playerPip.isVisible = !entry.isAudio && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        prefs.edit {
            putString("last-uri", entry.uri)
            putString("last-name", entry.title)
            putString("last-mime", entry.mime)
        }
        updatePipParams()
    }

    private fun rememberPosition() {
        val position = if (player.playbackState == Player.STATE_ENDED) 0L else player.currentPosition
        prefs.edit {
            putLong("position:${current().uri}", position)
            putLong("last-duration", player.duration)
        }
    }

    private fun current(): Entry = items[player.currentMediaItemIndex.coerceIn(items.indices)]

    private fun updateInfo() {
        val size = player.videoSize
        val format = current().mime.substringAfter('/').uppercase()
        controls.playerInfo.text = if (current().isAudio || size.height == 0) format
            else "${minOf(size.width, size.height)}p · $format"
    }

    private fun setLocked(value: Boolean) {
        locked = value
        binding.mediaView.useController = !locked && !isInPictureInPictureMode
        binding.unlock.isVisible = locked && !isInPictureInPictureMode
        if (binding.mediaView.useController) binding.mediaView.showController()
    }

    private fun showMenu() {
        PopupMenu(this, controls.more).apply {
            if (!current().isAudio) menu.add(R.string.subtitle_file).setOnMenuItemClickListener {
                subtitlePicker.launch(arrayOf("*/*"))
                true
            }
            menu.add(R.string.shuffle).apply {
                isCheckable = true
                isChecked = player.shuffleModeEnabled
                setOnMenuItemClickListener { player.shuffleModeEnabled = !player.shuffleModeEnabled; true }
            }
            if (!controls.playerTools.isVisible) {
                listOf(controls.playerLock, controls.playerSpeed, controls.playerMute, controls.playerPip, controls.playerFit)
                    .filter { it.isVisible }.forEach { button ->
                        menu.add(button.contentDescription).setOnMenuItemClickListener { button.performClick() }
                    }
            }
            show()
        }
    }

    private val clearFeedback = Runnable { binding.gestureFeedback.isVisible = false }

    private fun feedback(label: String) = with(binding.gestureFeedback) {
        removeCallbacks(clearFeedback)
        text = label
        isVisible = true
        postDelayed(clearFeedback, 900)
    }

    private fun installGestures() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var initial = 0f
        var position = 0L
        var target = 0L
        var direction = 0
        binding.mediaView.setOnTouchListener { view, event ->
            if (locked || isInPictureInPictureMode) return@setOnTouchListener true
            if (!prefs.getBoolean("gestures", true)) return@setOnTouchListener false
            val dx = event.x - startX
            val dy = startY - event.y
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    direction = 0
                    position = player.currentPosition
                    target = position
                    initial = if (startX > view.width / 2) player.volume else window.attributes.screenBrightness
                        .takeIf { it >= 0 } ?: (android.provider.Settings.System.getInt(contentResolver,
                            android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (direction == 0 && maxOf(abs(dx), abs(dy)) > slop) {
                        direction = if (abs(dx) > abs(dy)) 1 else 2
                    }
                    if (direction == 1 && player.duration > 0) {
                        val delta = dx / view.width * minOf(player.duration, 120000L)
                        target = (position + delta.toLong()).coerceIn(0, player.duration)
                        feedback(android.text.format.DateUtils.formatElapsedTime(target / 1000))
                    } else if (direction == 2) {
                        val value = (initial + dy * 1.5f / view.height).coerceIn(0f, 1f)
                        val volume = startX > view.width / 2
                        if (volume) player.volume = value
                        else window.attributes = window.attributes.apply { screenBrightness = value.coerceAtLeast(0.02f) }
                        feedback(getString(R.string.level, getString(if (volume) R.string.player_volume else R.string.brightness),
                            (100 * value).toInt()))
                    }
                }
                MotionEvent.ACTION_UP -> when (direction) {
                    0 -> view.performClick()
                    1 -> player.seekTo(target)
                }
            }
            true
        }
    }

    private fun speedMenu() {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        PopupMenu(this, if (controls.playerTools.isVisible) controls.playerSpeed else controls.more).apply {
            speeds.forEachIndexed { index, speed ->
                menu.add(0, index, index, getString(R.string.speed_value, speed.toString()))
            }
            setOnMenuItemClickListener { item ->
                val speed = speeds[item.itemId]
                player.setPlaybackSpeed(speed)
                controls.playerSpeed.text = getString(R.string.speed_value, speed.toString())
                true
            }
            show()
        }
    }

    private fun volumeDialog() {
        val volume = SeekBar(this).apply {
            max = 100
            progress = (player.volume * 100).toInt()
            contentDescription = getString(R.string.player_volume)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) player.volume = progress / 100f
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        AlertDialog.Builder(this).setTitle(R.string.player_volume).setView(volume)
            .setNeutralButton(if (player.volume == 0f) R.string.player_unmute else R.string.player_mute) { _, _ ->
                player.volume = if (player.volume == 0f) 1f else 0f
            }.setPositiveButton(android.R.string.ok, null).show()
    }

    private fun updateFullscreen(value: Boolean) {
        fullscreen = value
        requestedOrientation = if (value) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        updateChrome()
    }

    private fun updateChrome() {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun showPip() {
        if (!current().isAudio) runCatching { enterPictureInPictureMode(pipParams()) }
    }

    private fun updatePipParams() {
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) && !isInPictureInPictureMode) {
            setPictureInPictureParams(pipParams())
        }
    }

    private fun pipParams(): PictureInPictureParams {
        val video = player.videoSize
        val ratio = if (video.width > 0 && video.height > 0) {
            val proportion = (video.width.toFloat() / video.height).coerceIn(0.45f, 2.3f)
            Rational((proportion * 1000).toInt(), 1000)
        } else Rational(16, 9)
        val builder = PictureInPictureParams.Builder().setAspectRatio(ratio)
        val rectangle = Rect()
        if (binding.mediaView.getGlobalVisibleRect(rectangle)) builder.setSourceRectHint(rectangle)
        if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(player.isPlaying && !current().isAudio)
        return builder.build()
    }

    private fun readQueue(): List<Entry> {
        val uris = intent.getStringArrayListExtra("uris").orEmpty()
        val titles = intent.getStringArrayListExtra("titles").orEmpty()
        val types = intent.getStringArrayListExtra("types").orEmpty()
        return uris.mapIndexed { index, uri ->
            Entry(uri, titles.getOrNull(index) ?: getString(R.string.player), types.getOrNull(index) ?: "video/mp4")
        }
    }

    private data class Entry(val uri: String, val title: String, val mime: String) {
        val isAudio: Boolean get() = mime.startsWith("audio/")
        fun asItem(): MediaItem = MediaItem.Builder().setUri(uri.toUri())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()
    }

    internal companion object {
        fun intent(context: Context, queue: List<SavedVideo>, index: Int): Intent =
            Intent(context, PlayerActivity::class.java).apply {
                putStringArrayListExtra("uris", ArrayList(queue.map { it.uri.toString() }))
                putStringArrayListExtra("titles", ArrayList(queue.map { it.displayName }))
                putStringArrayListExtra("types", ArrayList(queue.map { it.mimeType }))
                putExtra("index", index)
            }
    }
}
