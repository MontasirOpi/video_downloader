package com.videosaver.android

import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.doOnAttach
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.videosaver.android.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences("playback", MODE_PRIVATE) }
    private val model by viewModels<DownloadViewModel>()
    private var library = emptyList<SavedVideo>()
    private var lastComplete: Uri? = null
    private var libraryPage = false
    private var filter = LibraryFilter.ALL
    private var restoring = false
    private var libraryJob: Job? = null
    private val thumbnailCache = LruCache<Uri, Bitmap>(36)
    private val thumbnailSlots = Semaphore(3)

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            lifecycleScope.launch {
                val file = withContext(Dispatchers.IO) {
                    val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: "video/mp4"
                    val title = runCatching {
                        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                    }.getOrNull()
                    SavedVideo(uri, title ?: getString(R.string.player), mime)
                }
                play(file)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoring = savedInstanceState != null
        enableEdgeToEdge(SystemBarStyle.light(0, 0), SystemBarStyle.light(0, getColor(R.color.surface)))
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.requestFocus()
        binding.heroCard.clipToOutline = true
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            binding.dock.isVisible = !insets.isVisible(WindowInsetsCompat.Type.ime())
            WindowInsetsCompat.CONSUMED
        }

        binding.settings.setOnClickListener {
            val keys = arrayOf("resume", "gestures")
            android.app.AlertDialog.Builder(this).setTitle(R.string.settings)
                .setMultiChoiceItems(arrayOf(getString(R.string.resume), getString(R.string.gestures)),
                    BooleanArray(keys.size) { prefs.getBoolean(keys[it], true) }) { _, index, enabled ->
                    prefs.edit { putBoolean(keys[index], enabled) }
                    renderLibrary()
                }.setNeutralButton(R.string.licenses) { _, _ ->
                    val license = resources.openRawResource(R.raw.lucide_license).bufferedReader().use { it.readText() }
                    android.app.AlertDialog.Builder(this).setTitle(R.string.licenses).setMessage(license)
                        .setPositiveButton(android.R.string.ok, null).show()
                }.setPositiveButton(android.R.string.ok, null).show()
        }
        binding.pickFile.setOnClickListener { pickFile() }
        binding.pasteButton.setOnClickListener { pasteLink() }
        binding.downloadButton.setOnClickListener { analyze() }
        binding.saveChoice.setOnClickListener { model.save() }
        binding.chooseVideo.setOnClickListener { model.selectAudio(false) }
        binding.chooseAudio.setOnClickListener { model.selectAudio(true) }
        binding.chooseQuality.setOnClickListener { showQualityOptions() }
        binding.videoLink.doAfterTextChanged { if (!restoring) model.linkChanged() }
        binding.videoLink.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_GO) return@setOnEditorActionListener false
            analyze()
            true
        }
        binding.tabDownload.setOnClickListener { showPage(false) }
        binding.tabLibrary.setOnClickListener { showPage(true) }
        binding.viewLibrary.setOnClickListener { showPage(true) }
        binding.tabPlayer.setOnClickListener { openLast() }
        binding.filterAll.setOnClickListener { filterLibrary(LibraryFilter.ALL) }
        binding.filterVideo.setOnClickListener { filterLibrary(LibraryFilter.VIDEO) }
        binding.filterAudio.setOnClickListener { filterLibrary(LibraryFilter.AUDIO) }
        binding.librarySearch.doAfterTextChanged { if (libraryPage) renderLibrary() }

        model.state.observe(this, ::render)
        model.selection.observe(this) { renderSelection() }
        filter = savedInstanceState?.getString("filter")?.let(LibraryFilter::valueOf) ?: LibraryFilter.ALL
        showPage(savedInstanceState?.getBoolean("library") ?: false)
        if (savedInstanceState == null) receiveShare(intent)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        restoring = false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("library", libraryPage)
        outState.putString("filter", filter.name)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        loadLibrary()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveShare(intent)
    }

    private fun receiveShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val clip = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val link = VideoLink.fromText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
            ?: VideoLink.fromText(clip?.text ?: clip?.uri?.toString())
        showPage(false)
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
        if (model.busy) {
            Toast.makeText(this, R.string.error_busy, Toast.LENGTH_SHORT).show()
            return
        }
        binding.videoLink.setText(link)
        binding.videoLink.setSelection(link.length)
    }

    private fun analyze() {
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(binding.videoLink.windowToken, 0)
        binding.videoLink.clearFocus()
        model.analyze(binding.videoLink.text)
    }

    private fun qualityLabel(option: DownloadChoice.Video): String =
        if (option.height == 0) getString(R.string.quality_original)
        else getString(R.string.quality_resolution, option.height)

    private fun showQualityOptions() {
        val options = model.selection.value?.options?.videos.orEmpty()
        PopupMenu(this, binding.chooseQuality).apply {
            options.forEachIndexed { index, option -> menu.add(0, index, index, qualityLabel(option)) }
            setOnMenuItemClickListener { model.selectVideo(it.itemId); true }
            show()
        }
    }

    private fun renderSelection() = with(binding) {
        val selection = model.selection.value
        val reveal = selection != null && !optionsPanel.isVisible && !this@MainActivity.libraryPage
        optionsPanel.isVisible = selection != null
        if (reveal) optionsPanel.post {
            val rectangle = android.graphics.Rect(0, 0, optionsPanel.width, optionsPanel.height)
            optionsPanel.requestRectangleOnScreen(rectangle, false)
        }
        selection ?: return@with
        val (options, index, audioMode) = selection
        mediaTitle.text = options.title
        mediaSource.text = options.source
        chooseVideo.isVisible = options.videos.isNotEmpty()
        chooseAudio.isVisible = options.audio != null
        chooseVideo.isSelected = !audioMode
        chooseAudio.isSelected = audioMode
        chooseVideo.isEnabled = !model.busy
        chooseAudio.isEnabled = !model.busy
        chooseQuality.isVisible = !audioMode
        chooseQuality.isEnabled = !model.busy && options.videos.size > 1
        options.videos.getOrNull(index)?.let { option ->
            chooseQuality.text = if (options.videos.size == 1) qualityLabel(option)
                else getString(R.string.quality_button, qualityLabel(option))
        }
        audioDetail.isVisible = audioMode
        audioDetail.text = options.audio?.bitrate?.takeIf { it > 0 }?.let {
            getString(R.string.audio_bitrate, it)
        } ?: getString(R.string.audio_guide)
        saveChoice.setText(if (audioMode) R.string.download_audio else R.string.download_video)
        saveChoice.isEnabled = !model.busy
    }

    private fun render(state: DownloadState) = with(binding) {
        downloadButton.isEnabled = !model.busy
        pasteButton.isEnabled = !model.busy
        videoLink.isEnabled = !model.busy
        linkHint.isVisible = state == DownloadState.InvalidLink
        statusPanel.isVisible = state != DownloadState.Ready && !linkHint.isVisible
        statusPanel.backgroundTintList = if (state is DownloadState.Error) ColorStateList.valueOf(getColor(R.color.error_soft))
            else null
        statusTitle.setTextColor(getColor(if (state is DownloadState.Error) R.color.error else R.color.ink))
        progress.isVisible = model.busy
        progress.isIndeterminate = state !is DownloadState.Downloading || state.percent == null
        statusDetail.isVisible = state is DownloadState.Complete || state is DownloadState.Error
        openButton.isVisible = state is DownloadState.Complete
        openButton.setOnClickListener(null)

        when (state) {
            DownloadState.Ready, DownloadState.InvalidLink -> Unit
            DownloadState.Resolving -> statusTitle.setText(R.string.checking_link)
            is DownloadState.Downloading -> {
                statusTitle.text = state.percent?.let { getString(R.string.progress, it) }
                    ?: getString(R.string.downloading)
                state.percent?.let { progress.setProgress(it, true) }
            }
            DownloadState.Saving -> statusTitle.setText(R.string.saving)
            is DownloadState.Complete -> {
                statusTitle.setText(R.string.saved)
                statusDetail.text = getString(R.string.saved_detail, state.video.displayName,
                    if (state.video.isAudio) "Music" else "Movies")
                openButton.setOnClickListener { play(state.video) }
                if (lastComplete != state.video.uri) {
                    lastComplete = state.video.uri
                    loadLibrary()
                }
            }
            is DownloadState.Error -> {
                statusTitle.setText(R.string.error_title)
                statusDetail.text = state.code?.let { getString(state.message, it) } ?: getString(state.message)
            }
        }
        renderSelection()
    }

    private fun showPage(showLibrary: Boolean) = with(binding) {
        this@MainActivity.libraryPage = showLibrary
        downloadPage.isVisible = !showLibrary
        this.libraryPage.isVisible = showLibrary
        tabDownload.isSelected = !showLibrary
        tabLibrary.isSelected = showLibrary
        tabDownload.setTextColor(getColor(if (showLibrary) R.color.dock_muted else R.color.accent))
        tabLibrary.setTextColor(getColor(if (showLibrary) R.color.accent else R.color.dock_muted))
        pageTitle.setText(if (showLibrary) R.string.library else R.string.app_name)
        contentScroll.scrollTo(0, 0)
        renderLibrary()
    }

    private enum class LibraryFilter { ALL, VIDEO, AUDIO }

    private fun filterLibrary(value: LibraryFilter) {
        filter = value
        renderLibrary()
    }

    private fun loadLibrary() {
        libraryJob?.cancel()
        libraryJob = lifecycleScope.launch {
            library = withContext(Dispatchers.IO) { MediaLibrary.findSaved(this@MainActivity) }
            renderLibrary()
        }
    }

    private fun renderLibrary() = with(binding) {
        filterAll.isSelected = filter == LibraryFilter.ALL
        filterVideo.isSelected = filter == LibraryFilter.VIDEO
        filterAudio.isSelected = filter == LibraryFilter.AUDIO
        if (!this@MainActivity.libraryPage) {
            val last = prefs.getString("last-uri", null)
            val position = prefs.getLong("position:$last", 0L)
            val saved = library.firstOrNull { it.uri.toString() == last }
            val local = last?.takeIf { it.startsWith("content://") && !it.startsWith("content://media/") && saved == null && position > 0 }
                ?.let { SavedVideo(it.toUri(), prefs.getString("last-name", null) ?: getString(R.string.player),
                    prefs.getString("last-mime", null) ?: "video/mp4", prefs.getLong("last-duration", 0)) }
            val resume = (saved ?: local)?.takeIf {
                !it.isAudio && position in 1 until it.duration && prefs.getBoolean("resume", true)
            }
            resumeSection.isVisible = resume != null
            if (resume != null) {
                heroImage.scaleType = ImageView.ScaleType.CENTER
                heroImage.setImageResource(R.drawable.ic_circle_play)
                loadThumbnail(resume, heroImage)
                heroTitle.text = resume.displayName.substringBeforeLast('.')
                remaining.text = getString(R.string.remaining,
                    android.text.format.DateUtils.formatElapsedTime((resume.duration - position + 999) / 1000))
                watched.progress = (1000L * position / resume.duration).toInt()
                heroCard.setOnClickListener { play(resume, if (saved == null) listOf(resume) else library) }
            }
            renderGrid(recentMedia, library.take(3), R.string.empty_library)
            return@with
        }
        val query = librarySearch.text.toString().trim()
        val matches = library.filter { item ->
            val matchesType = when (filter) {
                LibraryFilter.ALL -> true
                LibraryFilter.VIDEO -> !item.isAudio
                LibraryFilter.AUDIO -> item.isAudio
            }
            matchesType && item.displayName.contains(query, ignoreCase = true)
        }
        renderGrid(libraryMedia, matches, if (library.isEmpty()) R.string.empty_library else R.string.empty_filtered)
    }

    private fun renderGrid(container: LinearLayout, items: List<SavedVideo>, empty: Int) {
        container.removeAllViews()
        if (items.isEmpty()) {
            container.addView(TextView(this).apply {
                setText(empty)
                setTextColor(getColor(R.color.muted))
                textSize = 14f
                setPadding(dp(13), dp(13), dp(13), dp(13))
                setBackgroundResource(R.drawable.link_card)
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }
        val queue = if (libraryPage) items else library
        items.forEach { item ->
            container.addView(mediaCard(item, queue), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(13) })
        }
    }

    private fun mediaCard(item: SavedVideo, queue: List<SavedVideo>) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        contentDescription = getString(R.string.play_media_description, item.displayName)
        setOnClickListener { play(item, queue) }
        addView(ImageView(this@MainActivity).apply {
            setBackgroundResource(R.drawable.media_tile)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (item.isAudio) {
                scaleType = ImageView.ScaleType.CENTER
                setImageResource(R.drawable.ic_music)
                setColorFilter(getColor(R.color.accent))
            } else {
                scaleType = ImageView.ScaleType.CENTER
                setImageResource(R.drawable.ic_circle_play)
                loadThumbnail(item, this)
            }
        }, LinearLayout.LayoutParams(dp(88), dp(59)))
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = item.displayName.substringBeforeLast('.')
                setTextColor(getColor(R.color.ink))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(TextView(this@MainActivity).apply {
                val type = getString(if (item.isAudio) R.string.audio else R.string.video)
                text = if (item.duration > 0) getString(R.string.library_type_duration, type,
                    android.text.format.DateUtils.formatElapsedTime(item.duration / 1000)) else type
                setTextColor(getColor(R.color.muted))
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        addView(android.widget.ImageButton(this@MainActivity).apply {
            contentDescription = getString(R.string.options)
            background = null
            setImageResource(R.drawable.ic_ellipsis_vertical)
            setColorFilter(getColor(R.color.muted))
            setOnClickListener { anchor ->
                PopupMenu(this@MainActivity, anchor).apply {
                    menu.add(R.string.play_saved).setOnMenuItemClickListener { play(item, queue); true }
                    menu.add(R.string.share).setOnMenuItemClickListener {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = item.mimeType
                            putExtra(Intent.EXTRA_STREAM, item.uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(send, getString(R.string.share)))
                        true
                    }
                    show()
                }
            }
        }, LinearLayout.LayoutParams(dp(44), dp(48)))
    }

    private fun loadThumbnail(item: SavedVideo, view: ImageView) {
        view.tag = item.uri
        thumbnailCache.get(item.uri)?.let {
            view.scaleType = ImageView.ScaleType.CENTER_CROP
            view.setImageBitmap(it)
            return
        }
        view.doOnAttach {
            lifecycleScope.launch {
                val bitmap = thumbnailSlots.withPermit {
                    if (!view.isAttachedToWindow) return@withPermit null
                    withContext(Dispatchers.IO) {
                        runCatching { contentResolver.loadThumbnail(item.uri, Size(420, 240), null) }.getOrNull()
                    }
                } ?: return@launch
                thumbnailCache.put(item.uri, bitmap)
                if (view.tag == item.uri) {
                    view.scaleType = ImageView.ScaleType.CENTER_CROP
                    view.setImageBitmap(bitmap)
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun pickFile() = openDocument.launch(arrayOf("video/*", "audio/*"))

    private fun openLast() {
        val uri = prefs.getString("last-uri", null)?.let(Uri::parse)
        if (uri != null) {
            play(SavedVideo(uri, prefs.getString("last-name", null) ?: getString(R.string.player),
                prefs.getString("last-mime", null) ?: "video/mp4"))
        } else pickFile()
    }

    private fun play(item: SavedVideo, queue: List<SavedVideo> = listOf(item)) {
        val index = queue.indexOfFirst { it.uri == item.uri }.coerceAtLeast(0)
        startActivity(PlayerActivity.intent(this, queue, index))
    }
}
