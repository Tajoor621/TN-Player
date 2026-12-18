@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.tplayer.mediaplayer.ui

import android.app.PictureInPictureParams
import android.content.*
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.util.Rational
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.*
import androidx.media3.session.*
import androidx.media3.session.MediaController
import androidx.media3.ui.*
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.common.util.concurrent.ListenableFuture
import com.tplayer.mediaplayer.R
import com.tplayer.mediaplayer.data.*
import com.tplayer.mediaplayer.playback.MediaPlaybackService
import com.tplayer.mediaplayer.playback.PlaybackPolicy
import kotlinx.coroutines.*
import com.tplayer.mediaplayer.subtitle.*
import java.io.File

class PlayerUiState : ViewModel() {
    var screenshot: android.graphics.Bitmap? = null
    var captions: ExternalCaptions? = null
    var subtitlePreferences: SubtitlePreferences? = null
    var subtitlePreferencesId: String? = null
    var subtitlePreferencesDirty = false
    var subtitleGestures = false
    var subtitleExport: String? = null
    var pendingSubtitle: Uri? = null
    var pendingQueue: List<Uri> = emptyList()
    var pendingSubtitleMediaId: String? = null
}
class PlayerActivity : AppCompatActivity() {
    private lateinit var video: PlayerView
    private lateinit var speedBadge: TextView
    private val subtitlePreferences by lazy { SubtitlePreferenceRepository.get(this) }
    private lateinit var gestures: PlayerGestures
    private lateinit var externalCaption: TextView
    private lateinit var playerStatus: TextView
    private var statusSecond = -1L
    private var restoreCaptionJob: Job? = null
    private val captionStore by lazy { CaptionRepository.get(this) }
    private var lastCaptionHtml = ""
    private var lastCaptionStyle: List<Any>? = null
    private val captionTicker = object : Runnable { override fun run() { renderCaptions(); renderStatus(); video.postDelayed(this, if (ui.captions != null && controller?.isPlaying == true) 50 else 250) } }
    private lateinit var top: LinearLayout
    private lateinit var title: TextView
    private lateinit var shortcuts: HorizontalScrollView
    private lateinit var bottom: LinearLayout
    private lateinit var dockQueueRow: LinearLayout
    private lateinit var dockTransport: LinearLayout
    private lateinit var dockTools: LinearLayout
    private lateinit var previousFile: com.google.android.material.button.MaterialButton
    private lateinit var nextFile: com.google.android.material.button.MaterialButton
    private lateinit var queuePosition: TextView
    private lateinit var playPause: com.google.android.material.button.MaterialButton
    private lateinit var seekBack: com.google.android.material.button.MaterialButton
    private lateinit var seekForward: com.google.android.material.button.MaterialButton
    private lateinit var muteButton: com.google.android.material.button.MaterialButton
    private lateinit var modeButton: com.google.android.material.button.MaterialButton
    private var unmutedVolume = 1f
    private lateinit var unlock: android.view.View
    private var chromeVisibility = android.view.View.VISIBLE
    private var fullscreen = false
    private val ui by viewModels<PlayerUiState>()
    private val saveScreenshot = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bitmap = ui.screenshot; ui.screenshot = null
        if (uri != null && bitmap != null) launchUi {
            withContext(Dispatchers.IO) { checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) } }
            Toast.makeText(this@PlayerActivity, "Screenshot saved", Toast.LENGTH_SHORT).show()
        }
    }
    private val saveCaptions = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        val text = ui.subtitleExport; ui.subtitleExport = null
        if (uri != null && text != null) launchUi {
            withContext(Dispatchers.IO) { checkNotNull(contentResolver.openOutputStream(uri, "wt")).bufferedWriter(Charsets.UTF_8).use { it.write(text) } }
            Toast.makeText(this@PlayerActivity, "Adjusted subtitles saved", Toast.LENGTH_SHORT).show()
        }
    }
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pendingIntent: Intent? = null
    private var inputJob: Job? = null
    private var subtitleJob: Job? = null
    private var pinRequested = false
    private var loopA: Long? = null
    private var locked = false
    private var resumeRequested = false
    private val dao by lazy { MediaDatabase.get(this).media() }
    private val settings by lazy { Settings(this) }
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            val heading = player.mediaMetadata.title?.toString() ?: "TN-Player"
            if (title.text.toString() != heading) title.text = heading
            if (resumeRequested && player.mediaItemCount > 0) { resumeRequested = false; startPlayback(player) }
            renderCaptions(); updateSpeed(); updateAwake(); updateQueueControls()
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_VIDEO_SIZE_CHANGED,
                    Player.EVENT_TRACKS_CHANGED)) updatePip()
        }
        override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
            gestures.cancel()
            if (ui.subtitlePreferencesId != item?.mediaId) { ui.subtitlePreferencesId = null; ui.subtitlePreferences = null }
            loopA = null
            if (ui.captions?.mediaId != item?.mediaId) ui.captions = null
            controller?.let { restoreCaptions(it) }
            if (ui.pendingSubtitleMediaId != null && ui.pendingSubtitleMediaId != item?.mediaId) { subtitleJob?.cancel(); ui.pendingSubtitle = null; ui.pendingSubtitleMediaId = null }
        }
    }
    private val queuePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) { ui.pendingQueue = uris; appendPendingQueue() }
    }
    private var queueImportJob: Job? = null
    private fun appendPendingQueue() {
        val player = controller ?: return
        val uris = ui.pendingQueue
        if (uris.isEmpty() || queueImportJob?.isActive == true) return
        queueImportJob = launchUi {
            val entries = withContext(Dispatchers.IO) {
                uris.distinct().take(1000).map { uri ->
                    ensureActive()
                    try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) {}
                    Triple(uri, displayName(uri), runCatching { contentResolver.getType(uri) }.getOrNull())
                }
            }
            if (controller !== player) return@launchUi
            ui.pendingQueue = emptyList()
            val existing = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
            val used = existing.map { it.mediaId }.toMutableSet()
            val items = entries.filter { used.add(it.first.toString()) }.mapNotNull { (uri, name, mime) -> makeItem(uri, name, mime) }
            val room = (1000 - existing.size).coerceAtLeast(0)
            val combined = existing + items.take(room)
            val error = PlaybackPolicy.queueError(combined.map { it.mediaId }, combined.map { it.mediaMetadata.title?.toString()?.take(1024) ?: "Media" }, combined.map { it.mediaMetadata.extras?.getString("mime").orEmpty() })
            if (items.isEmpty() || room == 0 || error != null) {
                info("Add to queue", error ?: if (room == 0) "Queue is full." else "The selected files are already in the queue.")
            } else {
                player.addMediaItems(items.take(room))
                if (existing.isEmpty()) { applyQueueOrder(player); player.prepare(); player.play() }
                Toast.makeText(this@PlayerActivity, "Added ${minOf(room, items.size)} file(s) to the queue", Toast.LENGTH_SHORT).show()
                updateQueueControls()
            }
        }
    }
    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
            ui.pendingSubtitle = uri
            if (controller != null) attachSubtitle(uri)
        }
    }
    private fun sendCommand(player: MediaController, action: String, args: Bundle, success: String) {
        val result = player.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
        result.addListener({
            if (!isFinishing && !isDestroyed) {
                val accepted = try { result.get().resultCode == SessionResult.RESULT_SUCCESS } catch (_: Exception) { false }
                if (accepted) Toast.makeText(this, success, Toast.LENGTH_SHORT).show()
                else info("Playback setting", "The player could not apply this setting. Check that the media is still available and supports this action.")
            }
        }, ContextCompat.getMainExecutor(this))
    }
    private fun launchUi(action: suspend CoroutineScope.() -> Unit): Job = lifecycleScope.launch {
        try { action() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { info("Action unavailable", e.message ?: "Check storage access and try again.") }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        if (settings.amoled) setTheme(R.style.Theme_TNPlayer_Amoled)
        super.onCreate(savedInstanceState)
        pendingIntent = if (savedInstanceState?.getBoolean("consumed") == true) null else intent
        locked = savedInstanceState?.getBoolean("locked") ?: false
        fullscreen = savedInstanceState?.getBoolean("fullscreen") ?: settings.startFullscreen
        pinRequested = savedInstanceState?.getBoolean("pinRequested") ?: false
        applyOrientation()
        resumeRequested = savedInstanceState?.getBoolean("resumeRequested") ?: false
        val frame = PlayerGestureFrame(this)
        video = (layoutInflater.inflate(R.layout.player_surface, frame, false) as PlayerView).apply {
            setShowSubtitleButton(true); setShowNextButton(true); setShowPreviousButton(true)
            setShowFastForwardButton(true); setShowRewindButton(true)
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            controllerShowTimeoutMs = settings.controlTimeoutMs
            setControllerAnimationEnabled(false)
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        frame.addView(video, FrameLayout.LayoutParams(-1, -1))
        externalCaption = TextView(this).apply {
            tag = "external-subtitles"; maxLines = 8; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER; visibility = View.GONE
            setPadding(dp(16), 0, dp(16), 0); setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), android.graphics.Color.BLACK)
        }
        frame.addView(externalCaption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        playerStatus = TextView(this).apply {
            tag = "player-status"; textSize = 12f; setTextColor(-1); setPadding(dp(8), dp(4), dp(8), dp(4)); setBackgroundColor(0xB0000000.toInt()); visibility = View.GONE
        }
        frame.addView(playerStatus, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(112); marginEnd = dp(8) })
        video.resizeMode = intArrayOf(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectRatioFrameLayout.RESIZE_MODE_ZOOM)[settings.aspectRatio]
        applySubtitleStyle()
        val gestureOverlay = TextView(this).apply {
            textSize = 20f; setTextColor(-1); setBackgroundColor(0xCC081D21.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12)); visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        frame.addView(gestureOverlay, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        gestureOverlay.tag = "gesture-feedback"
        gestures = PlayerGestures(this, frame, video, gestureOverlay, { controller },
            { settings.gestures && !inPip() }, { locked }, { if (::unlock.isInitialized) unlock else null }, { setLocked(false) },
            { ui.subtitleGestures }, { value -> updateSubtitleStyle(position = value) }, { value -> updateSubtitleStyle(scale = value, overrideFont = true) },
            { currentSubtitlePreferences().position }, { currentSubtitlePreferences().scale }, { persistSubtitlePreferences() },
            { settings.mirror to settings.verticalFlip }, { jumpCaption(it) })
        speedBadge = TextView(this).apply {
            tag = "playback-speed"; setTextColor(-1); setBackgroundColor(0xA0000000.toInt()); textSize = 14f
            setPadding(dp(8), dp(4), dp(8), dp(4)); text = "1×"
            contentDescription = "Current playback speed 1×"
        }
        frame.addView(speedBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = dp(120); marginStart = dp(24) })
        buildChrome(frame)
        setContentView(frame)
        applyFullscreen()
        video.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            chromeVisibility = visibility; updateChrome()
        })
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (locked) Toast.makeText(this@PlayerActivity, "Hold Unlock to restore controls", Toast.LENGTH_SHORT).show()
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pinRequested", pinRequested); outState.putBoolean("fullscreen", fullscreen); outState.putBoolean("consumed", pendingIntent == null); outState.putBoolean("locked", locked); outState.putBoolean("resumeRequested", resumeRequested)
        super.onSaveInstanceState(outState)
    }
    private fun startPlayback(player: Player) {
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }
    private fun updateAwake() {
        if (controller?.isPlaying == true) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); inputJob?.cancel(); setIntent(intent); pendingIntent = intent
        if (controller != null) consumeIntent()
    }
    override fun onStart() {
        super.onStart()
        video.removeCallbacks(captionTicker); video.post(captionTicker)
        val token = SessionToken(this, ComponentName(this, MediaPlaybackService::class.java))
        val connecting = MediaController.Builder(this, token).buildAsync()
        future = connecting
        connecting.addListener({
            if (future !== connecting) return@addListener
            try {
                val player = connecting.get(); controller = player; video.player = player
                player.addListener(listener); consumeIntent()
                ui.pendingSubtitle?.let { attachSubtitle(it) }
                appendPendingQueue()
                title.text = player.mediaMetadata.title?.toString() ?: "TN-Player"; applyDisplay(); updateAwake(); updatePip()
                restoreCaptions(player); video.showController(); updateChrome(); updateQueueControls()
            } catch (e: Exception) { info("Player unavailable", e.cause?.message ?: e.message ?: "Cannot connect to playback service.") }
        }, ContextCompat.getMainExecutor(this))
    }
    override fun onStop() {
        gestures.cancel(); persistSubtitlePreferences()
        inputJob?.cancel(); subtitleJob?.cancel(); restoreCaptionJob?.cancel(); queueImportJob?.cancel(); queueImportJob = null; video.removeCallbacks(captionTicker)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!settings.backgroundPlayback && !isChangingConfigurations && !inPip()) controller?.pause()
        video.player = null
        controller?.removeListener(listener); controller = null; updateQueueControls()
        future?.let { MediaController.releaseFuture(it) }; future = null
        super.onStop()
    }
    private fun currentSubtitlePreferences() = ui.subtitlePreferences ?: SubtitlePreferences(
        position = settings.subtitlePosition, scale = intArrayOf(65, 100, 140)[settings.subtitleSize])
    private fun restoreCaptions(player: MediaController) {
        val id = player.currentMediaItem?.mediaId ?: return
        if (ui.subtitlePreferencesId == id) return
        restoreCaptionJob?.cancel()
        restoreCaptionJob = launchUi {
            val savedResult = withContext(Dispatchers.IO) { runCatching { captionStore.read(id) } }
            val preferencesResult = runCatching { subtitlePreferences.read(id) }.onFailure { if (it is CancellationException) throw it }
            val saved = savedResult.getOrNull()
            val preferences = preferencesResult.getOrNull() ?: SubtitlePreferences(delayMs = saved?.delayMs ?: 0, position = settings.subtitlePosition, scale = intArrayOf(65, 100, 140)[settings.subtitleSize])
            if (controller === player && player.currentMediaItem?.mediaId == id) {
                ui.subtitlePreferencesId = id; ui.subtitlePreferences = preferences; ui.subtitlePreferencesDirty = false
                if (savedResult.isFailure || preferencesResult.isFailure) Toast.makeText(this@PlayerActivity, "Saved subtitle state is unavailable; using defaults for this session", Toast.LENGTH_LONG).show()
                ui.captions = saved?.copy(delayMs = preferences.delayMs)
                applyNativeSubtitleDelay(); applySubtitleStyle()
            }
        }
    }
    private fun persistSubtitlePreferences() {
        if (!ui.subtitlePreferencesDirty) return
        val id = ui.subtitlePreferencesId ?: return
        val value = ui.subtitlePreferences ?: return
        val saved = subtitlePreferences.save(id, value)
        lifecycleScope.launch {
            val result = saved.await()
            if (result.isSuccess && ui.subtitlePreferencesId == id && ui.subtitlePreferences == value) ui.subtitlePreferencesDirty = false
            if (result.isFailure) Toast.makeText(this@PlayerActivity, "Subtitle preferences could not be saved", Toast.LENGTH_LONG).show()
        }
    }
    private fun updateSubtitleStyle(position: Int = currentSubtitlePreferences().position, scale: Int = currentSubtitlePreferences().scale, overrideFont: Boolean = currentSubtitlePreferences().overrideNativeFont) {
        if (ui.subtitlePreferencesId != controller?.currentMediaItem?.mediaId) return
        ui.subtitlePreferences = currentSubtitlePreferences().copy(position = position, scale = scale, overrideNativeFont = overrideFont); ui.subtitlePreferencesDirty = true
        applySubtitleStyle()
    }
    private fun applyNativeSubtitleDelay() {
        val p = controller ?: return
        val id = ui.subtitlePreferencesId ?: return
        if (id != p.currentMediaItem?.mediaId) return
        p.sendCustomCommand(SessionCommand("SUBTITLE_DELAY", Bundle.EMPTY), Bundle().apply {
            putString("mediaId", id); putLong("delay_ms", if (ui.captions?.mediaId == id) 0 else currentSubtitlePreferences().delayMs)
        })
    }
    private fun adjustSubtitleDelay(delta: Long) {
        if (ui.subtitlePreferencesId != controller?.currentMediaItem?.mediaId) return
        val value = (currentSubtitlePreferences().delayMs + delta).coerceIn(-GestureThresholds.SUBTITLE_MAX_DELAY_MS, GestureThresholds.SUBTITLE_MAX_DELAY_MS)
        ui.subtitlePreferences = currentSubtitlePreferences().copy(delayMs = value); ui.subtitlePreferencesDirty = true
        ui.captions?.takeIf { it.mediaId == ui.subtitlePreferencesId }?.let { publishCaptions(it.copy(delayMs = value)) }
        applyNativeSubtitleDelay(); persistSubtitlePreferences()
        gestures.say("Subtitle delay ${"%+.1f".format(value / 1000.0)} s")
    }
    private fun updateSpeed() {
        if (!::speedBadge.isInitialized) return
        val speed = controller?.playbackParameters?.speed ?: 1f
        speedBadge.text = getString(if (ui.subtitleGestures) R.string.player_speed_subtitle_badge else R.string.player_speed_badge, java.math.BigDecimal(speed.toString()).stripTrailingZeros().toPlainString())
        speedBadge.contentDescription = "Current playback speed ${speedBadge.text}"
        speedBadge.visibility = if (inPip()) View.GONE else View.VISIBLE
    }
    private suspend fun persistCaptions(captions: ExternalCaptions) {
        try { withContext(NonCancellable + Dispatchers.IO) { captionStore.save(captions) } }
        catch (e: Exception) { if (!isDestroyed && !isFinishing) info("Subtitles not saved", "Loaded for this session, but persistence failed: ${e.message.orEmpty()}") }
    }
    private fun removeExternalCaptions() {
        val player = controller ?: return
        val item = player.currentMediaItem ?: return
        subtitleJob?.cancel(); restoreCaptionJob?.cancel(); ui.pendingSubtitle = null; ui.captions = null; ui.subtitleGestures = false; renderCaptions()
        subtitleJob = launchUi {
            withContext(NonCancellable + Dispatchers.IO) { captionStore.remove(item.mediaId) }
            if (controller === player && player.currentMediaItem?.mediaId == item.mediaId) { replaceCaptions(player, item, emptyList()); applyNativeSubtitleDelay() }
        }
    }
    private fun consumeIntent() {
        val source = pendingIntent ?: return
        inputJob?.cancel()
        inputJob = launchUi {
            try {
                consumeSource(source)
                if (pendingIntent === source) pendingIntent = null
            } catch (e: CancellationException) { throw e }
            catch (_: android.os.BadParcelableException) { pendingIntent = null; info("Invalid media request", "The sharing app supplied invalid media data.") }
            catch (_: ClassCastException) { pendingIntent = null; info("Invalid media request", "Choose a valid media file or stream.") }
            catch (_: IllegalArgumentException) { pendingIntent = null; info("Invalid media request", "The playlist or source is invalid or too large.") }
        }
    }
    private suspend fun consumeSource(source: Intent) {
        if (source.data != null || source.hasExtra("queue") || source.hasExtra(Intent.EXTRA_STREAM)) com.tplayer.mediaplayer.playback.PlaybackWorkGate.opening()
        val player = controller ?: return
        val queue = source.getStringArrayListExtra("queue")
        val titles = source.getStringArrayListExtra("titles")
        val mimes = source.getStringArrayListExtra("mimes")
        if (!queue.isNullOrEmpty()) {
            require(PlaybackPolicy.queueError(queue, queue.indices.map { titles?.getOrNull(it)?.take(1024) ?: "Media" }, queue.indices.map { mimes?.getOrNull(it)?.take(128).orEmpty() }) == null)
            val startIndex = source.getIntExtra("queueIndex", 0)
            require(startIndex in queue.indices)
            val items = queue.mapIndexed { index, value -> makeItem(Uri.parse(value), titles?.getOrNull(index) ?: "Media", mimes?.getOrNull(index)) ?: return }
            val selected = items[startIndex]
            val sameItem = player.currentMediaItem?.mediaId == selected.mediaId
            val startPosition = if (sameItem && player.playbackState != Player.STATE_ENDED) player.currentPosition else C.TIME_UNSET
            resumeRequested = false
            applyQueueOrder(player)
            player.setMediaItems(items, startIndex, startPosition); player.prepare(); player.play()
            return
        }
        if (source.action == Intent.ACTION_SEND_MULTIPLE) {
            @Suppress("DEPRECATION")
            val shared = source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            require(shared.size in 1..1000)
            val items = shared.mapNotNull { uri ->
                require(uri.scheme?.lowercase() in setOf("content", "file"))
                withContext(Dispatchers.IO) { try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { } }
                makeItem(uri, withContext(Dispatchers.IO) { displayName(uri) }, source.type?.takeUnless { it.contains('*') })
            }
            if (items.isNotEmpty()) { resumeRequested = false; applyQueueOrder(player); player.setMediaItems(items); player.prepare(); player.play() }
            return
        }
        @Suppress("DEPRECATION")
        val uri = source.data ?: source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (uri == null) {
            if (source.getBooleanExtra("resume", false)) {
                if (player.mediaItemCount > 0) startPlayback(player) else resumeRequested = true
            }
            return
        }
        val item = makeItem(uri, source.getStringExtra("title") ?: withContext(Dispatchers.IO) { displayName(uri) }, source.getStringExtra("mime")?.ifBlank { source.type } ?: source.type) ?: return
        resumeRequested = false
        if (source.getBooleanExtra("orderedPlayback", false)) { applyQueueOrder(player) }
        if (player.currentMediaItem?.mediaId == item.mediaId && player.mediaMetadata.extras?.getString("mime").orEmpty() == item.mediaMetadata.extras?.getString("mime").orEmpty()) { startPlayback(player); return }
        applyQueueOrder(player)
        player.setMediaItem(item); player.prepare(); player.play()
    }
    private fun makeItem(uri: Uri, name: String, mime: String? = null): MediaItem? {
        require(uri.toString().length <= 32768)
        val scheme = uri.scheme?.lowercase()
        if (scheme !in setOf("content", "file", "https", "rtsp")) {
            info("Unsupported source", "Use a local file, content URI, HTTPS media URL or RTSP stream. HTTP is blocked by the secure default.")
            return null
        }
        if (scheme == "https" || scheme == "rtsp") {
            PlaybackPolicy.validateStream(uri.toString())?.let { info("Invalid stream", it); return null }
        }
        return MediaItem.Builder().setUri(uri).setMediaId(uri.toString()).setMimeType(mime?.take(128)?.ifBlank { null })
            .setMediaMetadata(MediaMetadata.Builder().setTitle(name.take(1024)).setExtras(Bundle().apply { putString("mime", mime.orEmpty().take(128)) }).build()).build()
    }
    private fun displayName(uri: Uri): String {
        if (uri.scheme?.lowercase() in setOf("https", "rtsp")) return uri.host ?: "Network stream"
        if (uri.scheme == "content") try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) return it.getString(0) ?: "Media"
            }
        } catch (_: Exception) { }
        return uri.lastPathSegment ?: "Media"
    }
    private fun chromeButton(label: String, action: () -> Unit) = button(label, action).apply {
        minWidth = 0; minimumWidth = 0; textSize = 12f; setAllCaps(false); letterSpacing = 0f
        insetTop = 0; insetBottom = 0; setPadding(dp(3), 0, dp(3), 0)
        setTextColor(android.graphics.Color.WHITE); backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        elevation = 0f; stateListAnimator = null
        layoutParams = LinearLayout.LayoutParams(dp(56), dp(48))
    }
    private fun buildChrome(frame: FrameLayout) {
        top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xD9000000.toInt()) }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(chromeButton("Back") { finish() })
        title = TextView(this).apply { text = "TN-Player"; textSize = 15f; setTextColor(-1); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(chromeButton("PiP") { enterPip() }); row.addView(chromeButton("More") { menu() })
        top.addView(row)
        shortcuts = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        top.addView(shortcuts); renderShortcuts()
        frame.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(0xD9000000.toInt()) }
        val queueRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        queuePosition = TextView(this).apply {
            tag = "queue-position"; text = "Connecting…"; gravity = Gravity.CENTER; textSize = 13f; setTextColor(0xffa6e4dd.toInt())
            isClickable = true; isFocusable = true; contentDescription = "Open playing queue"; setOnClickListener { queueMenu() }
        }
        modeButton = chromeButton("In order") { control(9) }.apply {
            tag = "playback-order"; contentDescription = "Playback order"; textSize = 12f
        }
        queueRow.addView(queuePosition, LinearLayout.LayoutParams(0, dp(48), 1f))
        queueRow.addView(modeButton, LinearLayout.LayoutParams(dp(116), dp(48)))
        val transport = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        fun transportButton(label: String, description: String, id: String, action: () -> Unit) =
            chromeButton(label, action).apply { tag = id; contentDescription = description; textSize = 13f; maxLines = 1 }
        previousFile = transportButton("Prev", "Previous file", "queue-prev") { navigateFile(false) }
        seekBack = transportButton("−10s", "Seek backward", "seek-back") { seekRelative(false) }
        playPause = transportButton("Play", "Play or pause", "play-toggle") {
            controller?.let { if (it.playWhenReady && it.playbackState != Player.STATE_ENDED) it.pause() else startPlayback(it) }
            video.showController()
        }.apply {
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xff1d665f.toInt())
            cornerRadius = dp(24)
        }
        seekForward = transportButton("+10s", "Seek forward", "seek-forward") { seekRelative(true) }
        nextFile = transportButton("Next", "Next file", "queue-next") { navigateFile(true) }
        listOf(previousFile, seekBack, playPause, seekForward, nextFile).forEach { control ->
            transport.addView(control, LinearLayout.LayoutParams(0, dp(48), if (control === playPause) 1.3f else 1f))
        }
        val tools = LinearLayout(this).apply { gravity = Gravity.CENTER }
        muteButton = chromeButton("Mute") { toggleMute() }.apply { tag = "mute-toggle" }
        val toolsButtons = listOf(
            chromeButton("Rotate") { orientationMenu() },
            chromeButton("Lock") { setLocked(true) },
            muteButton,
            chromeButton("CC") { subtitleMenu() }.apply { contentDescription = "Subtitle controls"; tag = "subtitle-controls" },
            chromeButton("Full screen") { toggleFullscreen() }.apply { tag = "fullscreen-toggle"; textSize = 11f },
            chromeButton("Settings") { playbackSettingsMenu() }.apply { tag = "playback-settings"; contentDescription = "Playback settings" }
        )
        toolsButtons.forEach { tools.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        dockQueueRow = queueRow; dockTransport = transport; dockTools = tools
        frame.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        layoutDock()
        updateQueueControls()
        unlock = chromeButton("Hold Unlock") { Toast.makeText(this, "Hold Unlock to restore controls", Toast.LENGTH_SHORT).show() }.apply {
            visibility = View.GONE; contentDescription = "Hold to unlock player controls"; tag = "hold-unlock"
            setOnLongClickListener { setLocked(false); true }
        }
        frame.addView(unlock, FrameLayout.LayoutParams(dp(110), dp(56), Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(32); marginEnd = dp(24) })
        applyDisplay()
    }
    private fun layoutDock() {
        if (!::dockTools.isInitialized) return
        // PlayerActivity handles rotation without recreation; reparent the same controls so
        // session state, focus and listeners remain intact.
        listOf(dockQueueRow, dockTransport, dockTools).forEach { (it.parent as? ViewGroup)?.removeView(it) }
        bottom.removeAllViews()
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            val compact = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            compact.addView(dockQueueRow, LinearLayout.LayoutParams(0, dp(48), 1.1f))
            compact.addView(dockTransport, LinearLayout.LayoutParams(0, dp(48), 2f))
            bottom.addView(compact, LinearLayout.LayoutParams(-1, dp(48)))
        } else {
            bottom.addView(dockQueueRow, LinearLayout.LayoutParams(-1, dp(48)))
            bottom.addView(dockTransport, LinearLayout.LayoutParams(-1, dp(48)))
        }
        bottom.addView(dockTools, LinearLayout.LayoutParams(-1, dp(48)))
        video.findViewById<View>(androidx.media3.ui.R.id.exo_controller)?.setPadding(0, 0, 0, dp(if (landscape) 100 else 148))
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::unlock.isInitialized && ::dockTools.isInitialized) { gestures.cancel(); layoutDock(); applySubtitleStyle(); updateChrome() }
    }
    private fun updateQueueControls() {
        if (!::previousFile.isInitialized) return
        val p = controller
        val count = p?.mediaItemCount ?: 0
        val position = if (count > 0) (p?.currentMediaItemIndex ?: 0) + 1 else 0
        val canPlay = p != null && count > 0
        previousFile.isEnabled = p?.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) == true && p.hasPreviousMediaItem()
        nextFile.isEnabled = p?.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) == true && p.hasNextMediaItem()
        playPause.isEnabled = canPlay
        val active = p?.playWhenReady == true && p.playbackState != Player.STATE_ENDED
        playPause.text = if (active) "Pause" else "Play"
        playPause.contentDescription = if (active) "Pause playback" else "Play media"
        seekBack.isEnabled = p?.isCurrentMediaItemSeekable == true
        seekForward.isEnabled = seekBack.isEnabled
        val seconds = settings.seekMs / 1000
        seekBack.text = "−${seconds}s"; seekForward.text = "+${seconds}s"
        seekBack.contentDescription = "Seek backward $seconds seconds"; seekForward.contentDescription = "Seek forward $seconds seconds"
        muteButton.text = if (p?.volume == 0f) "Unmute" else "Mute"
        muteButton.isEnabled = canPlay
        modeButton.text = when {
            p?.shuffleModeEnabled == true -> "Shuffle"
            p?.repeatMode == Player.REPEAT_MODE_ONE -> "Repeat one"
            p?.repeatMode == Player.REPEAT_MODE_ALL -> "Repeat all"
            else -> "In order"
        }
        modeButton.isEnabled = canPlay
        queuePosition.text = when {
            p == null -> "Connecting…"
            count == 0 -> "No media queued"
            count == 1 -> "1 file · Queue"
            else -> "$position / $count · Queue"
        }
    }
    private fun seekRelative(forward: Boolean) {
        val player = controller ?: return
        if (player.isCurrentMediaItemSeekable) {
            player.seekTo(GesturePolicy.seek(player.currentPosition, if (forward) settings.seekMs else -settings.seekMs, player.duration))
            video.showController()
        }
    }
    private fun toggleMute() {
        val player = controller ?: return
        if (player.volume > 0f) { unmutedVolume = player.volume; player.volume = 0f }
        else player.volume = unmutedVolume.coerceIn(.01f, 1f)
        updateQueueControls()
    }
    private fun applyQueueOrder(player: Player) {
        player.repeatMode = when (settings.queueOrder) { 1 -> Player.REPEAT_MODE_ONE; 2 -> Player.REPEAT_MODE_ALL; else -> Player.REPEAT_MODE_OFF }
        player.shuffleModeEnabled = settings.queueOrder == 3
    }
    private fun navigateFile(forward: Boolean) {
        val p = controller ?: return
        if (forward && p.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) && p.hasNextMediaItem()) p.seekToNextMediaItem()
        else if (!forward && p.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) && p.hasPreviousMediaItem()) p.seekToPreviousMediaItem()
        video.showController()
    }
    private fun renderShortcuts() {
        if (!::shortcuts.isInitialized) return
        shortcuts.removeAllViews()
        val row = LinearLayout(this)
        PlayerShortcut.values().filter { it in settings.playerShortcuts }.forEach { shortcut ->
            row.addView(chromeButton(shortcut.label) { this@PlayerActivity.shortcut(shortcut) }.apply { maxLines = 2; layoutParams = LinearLayout.LayoutParams(dp(94), dp(56)) })
        }
        shortcuts.addView(row); shortcuts.visibility = if (settings.showPlayerShortcuts) View.VISIBLE else View.GONE
    }
    private fun updateChrome() {
        val hide = inPip() || locked
        top.visibility = if (hide) View.GONE else chromeVisibility
        bottom.visibility = if (hide) View.GONE else chromeVisibility
        unlock.visibility = if (locked && !inPip()) View.VISIBLE else View.GONE
        if (video.useController == hide) video.useController = !hide
    }
    private fun setLocked(value: Boolean) {
        if (!value && pinRequested) {
            try { stopLockTask() } catch (_: Exception) { }
            pinRequested = false
        }
        gestures.cancel(); locked = value; video.useController = !value
        if (value) { video.hideController(); updatePip() }
        if (!value) { updatePip(); chromeVisibility = View.VISIBLE; video.showController() }
        updateChrome()
    }
    private fun applyOrientation() {
        requestedOrientation = when (settings.playerOrientation) { 1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT; 2 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE; else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    private fun orientationMenu() {
        MaterialAlertDialogBuilder(this).setTitle("Screen rotation").setSingleChoiceItems(arrayOf("Follow device setting", "Portrait", "Landscape"), settings.playerOrientation) { dialog, index ->
            settings.playerOrientation = index; applyOrientation(); dialog.dismiss()
        }.show()
    }
    private fun toggleFullscreen() {
        fullscreen = !fullscreen; applyFullscreen()
    }
    private fun applyFullscreen() {
        val insets = androidx.core.view.WindowCompat.getInsetsController(window, video)
        insets.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) insets.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars()) else insets.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }
    private fun applyDisplay() {
        if (!::video.isInitialized) return
        video.videoSurfaceView?.visibility = if (settings.videoDisplay) View.VISIBLE else View.INVISIBLE
        video.videoSurfaceView?.alpha = if (settings.playerNight) .65f else 1f
        if (::gestures.isInitialized) gestures.refreshTransform()
        controller?.let { player ->
            if (player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !settings.videoDisplay).build()
        }
    }
    private fun menu() {
        playerTools(listOf(
            PlayerTool("Audio Track", R.drawable.hub_music) { trackDialog(C.TRACK_TYPE_AUDIO) },
            PlayerTool("Subtitle", R.drawable.player_subtitle) { subtitleMenu() },
            PlayerTool("Playing Queue", R.drawable.hub_playlist) { queueMenu() },
            PlayerTool("Aspect Ratio", R.drawable.player_aspect) { control(1) },
            PlayerTool("Display Settings", R.drawable.hub_settings) { displayMenu() },
            PlayerTool("Playback Settings", R.drawable.hub_settings) { playbackSettingsMenu() },
            PlayerTool("Information", R.drawable.player_info) { currentInformation() },
            PlayerTool("Share", R.drawable.player_share) { shareCurrent() },
            PlayerTool("Tutorial", R.drawable.hub_help) { info("Player guide", "Rotate chooses portrait, landscape or your device setting. Full screen hides system bars; swipe from an edge to reveal them. Lock blocks touch controls; hold the visible Unlock button to restore them. Swipe left/right to preview seeking, up/down on the left for brightness or right for volume. Double-tap either side to seek by your selected interval; hold the playing video for 2× speed. Pinch zooms, drag pans while zoomed; two-finger double-tap resets zoom. Subtitle tools add external caption timing, previous/next cue seeking and a separate subtitle gesture mode. Pin player in More offers Android screen pinning. Tools includes track selection, queue, per-file details and custom shortcuts. Resume and last-played history are saved locally.") },
            PlayerTool("More", R.drawable.hub_settings) { advancedMenu() }
        ), settings.videoDisplay, settings.showPlayerShortcuts,
            { settings.videoDisplay = it; applyDisplay(); updatePip() }, { settings.showPlayerShortcuts = it; renderShortcuts() }, { customizeShortcuts() })
    }
    private fun trackDialog(type: Int) {
        if (type == C.TRACK_TYPE_TEXT && ui.captions != null) {
            MaterialAlertDialogBuilder(this).setTitle("Switch to embedded subtitles?").setMessage("This removes the saved external subtitle association for this file. Original subtitle files are retained.")
                .setNegativeButton("Cancel", null).setPositiveButton("Switch") { _, _ ->
                    val id = controller?.currentMediaItem?.mediaId ?: return@setPositiveButton
                    subtitleJob?.cancel(); restoreCaptionJob?.cancel()
                    launchUi { withContext(NonCancellable + Dispatchers.IO) { captionStore.remove(id) }; ui.captions = null; renderCaptions(); trackDialog(type) }
                }.show(); return
        }
        val player = controller ?: return
        if (player.currentTracks.groups.none { it.type == type }) { info("Tracks", "No embedded track of this type is available. External subtitles can be loaded from Subtitle."); return }
        TrackSelectionDialogBuilder(this, if (type == C.TRACK_TYPE_AUDIO) "Audio Track" else "Subtitle", player, type).setShowDisableOption(type == C.TRACK_TYPE_TEXT).build().show()
    }
    private fun subtitleMenu() {
        val options = arrayOf("Embedded tracks", "Load external subtitle", "Subtitle style", "Subtitle timing", "Previous caption", "Next caption", if (ui.subtitleGestures) "Subtitle gestures: on" else "Subtitle gestures: off", "Remove external subtitle", "Supported subtitle formats", "Export adjusted subtitles", "Subtitle speed correction")
        MaterialAlertDialogBuilder(this).setTitle("Subtitle").setItems(options) { _, index -> when (index) {
            0 -> trackDialog(C.TRACK_TYPE_TEXT); 1 -> control(2); 2 -> control(14)
            3 -> subtitleTiming(); 4 -> jumpCaption(-1); 5 -> jumpCaption(1)
            6 -> { gestures.cancel(); ui.subtitleGestures = !ui.subtitleGestures; updateSpeed(); info("Subtitle gestures", if (ui.subtitleGestures) "Swipe horizontally to jump to previous/next timed captions, vertically to move subtitles, and pinch to change text size. Subtitle timing offers ±0.1 s buttons, remembered for this file. Turn this mode off for video brightness/volume and zoom/pan. System edges remain reserved for Android." else "Video seek, brightness, volume, zoom and pan gestures restored.") }
            7 -> removeExternalCaptions()
            9 -> {
                val captions = ui.captions?.takeIf { it.mediaId == controller?.currentMediaItem?.mediaId }
                if (captions == null) info("Export subtitles", "Load a timed external text subtitle first.")
                else launchUi {
                    ui.subtitleExport = withContext(Dispatchers.Default) { captions.document.srt(captions.delayMs, captions.ratePermille) }
                    saveCaptions.launch("TN-Player-adjusted-subtitles.srt")
                }
            }
            10 -> subtitleRate()
            8 -> info("Subtitle formats", "Timed import: SRT, WebVTT, MPL2 (.mpl), PJS, MicroDVD (.sub with frame-rate header), SubViewer 2.0 (.sub), TMPlayer (.txt). Native rendering: ASS/SSA and TTML/DFXP. Text must use UTF-8 or BOM-marked UTF-16, up to 2 MB. Delay and cue navigation apply to timed imports; advanced WebVTT and legacy styling is not retained.")
        } }.show()
    }
    private fun subtitleTiming() {
        if (ui.subtitlePreferencesId != controller?.currentMediaItem?.mediaId) { info("Subtitle timing", "Wait for this file's saved preferences to load."); return }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val label = TextView(this)
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            hint = "Exact delay in milliseconds"; contentDescription = "Exact subtitle delay in milliseconds"
        }
        fun refresh() {
            label.text = getString(R.string.player_subtitle_delay, "%+.1f".format(currentSubtitlePreferences().delayMs / 1000.0))
            input.setText(currentSubtitlePreferences().delayMs.toString())
        }
        refresh(); box.addView(label)
        box.addView(button("−0.1 s · Earlier") { adjustSubtitleDelay(-GestureThresholds.SUBTITLE_SYNC_STEP_MS); refresh() }.apply { tag = "subtitle-earlier" })
        box.addView(button("+0.1 s · Later") { adjustSubtitleDelay(GestureThresholds.SUBTITLE_SYNC_STEP_MS); refresh() }.apply { tag = "subtitle-later" })
        box.addView(button("Reset delay") { adjustSubtitleDelay(-currentSubtitlePreferences().delayMs); refresh() })
        box.addView(input)
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Subtitle delay (ms)").setView(box)
            .setPositiveButton("Apply", null).setNegativeButton("Done", null).create()
        dialog.setOnShowListener { dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text.toString().toLongOrNull()
            if (value == null || value !in -GestureThresholds.SUBTITLE_MAX_DELAY_MS..GestureThresholds.SUBTITLE_MAX_DELAY_MS) input.error = "Enter milliseconds within ±600000"
            else { adjustSubtitleDelay(value - currentSubtitlePreferences().delayMs); dialog.dismiss() }
        } }; dialog.show()
    }

    private fun subtitleRate() {
        val captions = ui.captions?.takeIf { it.mediaId == controller?.currentMediaItem?.mediaId }
        if (captions == null) { info("Subtitle speed", "Load a timed external text subtitle first."); return }
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(java.math.BigDecimal(captions.ratePermille).movePointLeft(1).toPlainString()) }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("Subtitle speed (%)").setMessage("50–200%, steps of 0.1%. Higher values display captions earlier. Delay is applied after speed correction. Video speed is unchanged.").setView(input).setNegativeButton("Cancel", null).setPositiveButton("Apply", null).create()
        dialog.setOnShowListener { dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val rate = try { java.math.BigDecimal(input.text.toString()).movePointRight(1).intValueExact() } catch (_: Exception) { -1 }
            if (rate !in 500..2000) input.error = "Enter 50–200%, steps of 0.1%" else { publishCaptions(captions.copy(ratePermille = rate)); dialog.dismiss() }
        } }; dialog.show()
    }
    private fun jumpCaption(direction: Int) {
        val player = controller ?: return
        val captions = ui.captions?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }
        if (captions == null || !player.isCurrentMediaItemSeekable) { Toast.makeText(this, "Load a timed external subtitle on seekable media first", Toast.LENGTH_SHORT).show(); return }
        val target = captions.document.adjacent(player.currentPosition, direction, captions.delayMs, captions.ratePermille)
        if (target == null) Toast.makeText(this, "No more captions in this direction", Toast.LENGTH_SHORT).show()
        else player.seekTo(target.coerceAtMost(player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
    }
    private fun decoderMenu() {
        MaterialAlertDialogBuilder(this).setTitle("Decoder preference").setMessage("Uses codecs available on this device. Hardware is preferred by default. Compatible platform decoders are tried first; bundled FFmpeg audio and AV1/VP9 extensions provide fallback. Applying briefly reinitializes playback at the current position.")
            .setSingleChoiceItems(arrayOf("Automatic", "Prefer hardware codecs", "Prefer platform software codecs"), settings.decoderPreference) { dialog, mode ->
                controller?.let { player -> sendCommand(player, "DECODER_PREFERENCE", Bundle().apply { putInt("mode", mode) }, "Decoder preference applied") }; dialog.dismiss()
            }.setNegativeButton("Cancel", null).show()
    }
    private fun kidsLock() {
        MaterialAlertDialogBuilder(this).setTitle("Pin player · kids lock").setMessage("Android will ask to pin TN-Player on screen. Enable screen pinning in your device settings if needed. Android controls approval, emergency access and the unpin gesture. Unlock player controls also requests unpinning. This is not a parental-control password.")
            .setNegativeButton("Cancel", null).setPositiveButton("Pin player") { _, _ ->
                try { pinRequested = true; startLockTask(); setLocked(true); updatePip() }
                catch (_: Exception) { pinRequested = false; info("Screen pinning unavailable", "Enable screen pinning in Android's security settings and try again.") }
            }.show()
    }
    private fun queueMenu() {
        val player = controller ?: run { info("Playing Queue", "Connecting to the player. Try again in a moment."); return }
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        if (items.isEmpty()) {
            MaterialAlertDialogBuilder(this).setTitle("Playing Queue").setMessage("No media is queued.")
                .setPositiveButton("Add files") { _, _ -> queuePicker.launch(arrayOf("*/*")) }.setNegativeButton("Close", null).show()
            return
        }
        MaterialAlertDialogBuilder(this).setTitle("Playing Queue · ${items.size}")
            .setSingleChoiceItems(items.map { it.mediaMetadata.title?.toString() ?: "Media" }.toTypedArray(), player.currentMediaItemIndex) { dialog, index ->
                if (index != player.currentMediaItemIndex) launchUi {
                    val saved = if (settings.resume) com.tplayer.mediaplayer.playback.PlaybackPersistence.get(this@PlayerActivity).historyFor(items[index].mediaId) else null
                    if (controller === player && index < player.mediaItemCount && player.getMediaItemAt(index).mediaId == items[index].mediaId) {
                        player.seekTo(index, if (saved != null) PlaybackPolicy.resumePosition(saved.position, saved.duration) else 0)
                        startPlayback(player)
                    }
                }
                dialog.dismiss()
            }.setNeutralButton("Add files") { _, _ -> queuePicker.launch(arrayOf("*/*")) }
            .setPositiveButton("Manage") { _, _ -> queueManagement() }.setNegativeButton("Close", null).show()
    }
    private fun queueManagement() {
        val player = controller ?: return
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        if (items.isEmpty()) return
        MaterialAlertDialogBuilder(this).setTitle("Manage queue").setItems(items.map { it.mediaMetadata.title?.toString() ?: "Media" }.toTypedArray()) { _, index ->
            val selected = items[index]
            MaterialAlertDialogBuilder(this).setTitle(selected.mediaMetadata.title?.toString() ?: "Media")
                .setItems(arrayOf("Play next", "Move to end", "Remove from queue")) manage@{ _, operation ->
                    if (controller !== player || index >= player.mediaItemCount || player.getMediaItemAt(index).mediaId != selected.mediaId) {
                        info("Queue changed", "Open the current queue and try again."); return@manage
                    }
                    when (operation) {
                        0 -> if (index != player.currentMediaItemIndex) {
                            val destination = (player.currentMediaItemIndex + if (index > player.currentMediaItemIndex) 1 else 0).coerceIn(0, player.mediaItemCount - 1)
                            player.moveMediaItem(index, destination)
                        }
                        1 -> player.moveMediaItem(index, player.mediaItemCount - 1)
                        2 -> player.removeMediaItem(index)
                    }
                    updateQueueControls()
                }.setNegativeButton("Cancel", null).show()
        }.setNegativeButton("Close", null).show()
    }
    private fun displayMenu() {
        MaterialAlertDialogBuilder(this).setTitle("Display Settings").setItems(arrayOf("Screen rotation", "Aspect ratio", "Night display", "Mirror mode", "Vertical flip", "Reset zoom", "Clock overlay", "Battery overlay", "Remaining time overlay", "Control visibility timeout", "Screen brightness", "Gesture controls", "Playback order", if (settings.skipUnreadable) "Skip unreadable local files: On" else "Skip unreadable local files: Off")) { _, index ->
            when (index) { 0 -> orientationMenu(); 1 -> control(1); 2 -> shortcut(PlayerShortcut.NIGHT); 3 -> shortcut(PlayerShortcut.MIRROR); 4 -> shortcut(PlayerShortcut.FLIP); 5 -> control(16); 6 -> { settings.showPlayerClock = !settings.showPlayerClock; statusSecond = -1; renderStatus() }; 7 -> { settings.showPlayerBattery = !settings.showPlayerBattery; statusSecond = -1; renderStatus() }; 8 -> { settings.showRemainingTime = !settings.showRemainingTime; statusSecond = -1; renderStatus() }; 9 -> controlTimeoutMenu(); 10 -> brightnessMenu(); 11 -> gestureMenu(); 12 -> control(9); 13 -> { settings.skipUnreadable = !settings.skipUnreadable; Toast.makeText(this, "Skip unreadable files ${if (settings.skipUnreadable) "on" else "off"}", Toast.LENGTH_SHORT).show() } }
        }.show()
    }
    private fun controlTimeoutMenu() {
        val values = intArrayOf(2000, 4000, 8000, 0)
        MaterialAlertDialogBuilder(this).setTitle("Hide playback controls")
            .setSingleChoiceItems(arrayOf("After 2 seconds", "After 4 seconds", "After 8 seconds", "Keep visible"), values.indexOf(settings.controlTimeoutMs)) { dialog, index ->
                settings.controlTimeoutMs = values[index]; video.controllerShowTimeoutMs = values[index]; video.showController(); dialog.dismiss()
            }.setNegativeButton("Cancel", null).show()
    }
    private fun playbackSettingsMenu() {
        val prefs = settings
        val labels = arrayOf("Playback speed & pitch", "Playback order", "Audio effects / equalizer", "Audio track", "Subtitles", "Screen & gestures",
            "Play in background", "Auto picture-in-picture", "Audio-only mode", "Start in full screen", "Seek interval", "Decoder preference", "Sleep timer",
            "Customize shortcuts", "Volume")
        val options = labels.clone()
        fun flag(index: Int, active: Boolean) { options[index] = labels[index] + if (active) " · On" else " · Off" }
        flag(6, prefs.backgroundPlayback); flag(7, prefs.autoPip); flag(8, !prefs.videoDisplay); flag(9, prefs.startFullscreen)
        MaterialAlertDialogBuilder(this).setTitle("TN-Player · Playback settings").setItems(options) { _, index ->
            when (index) {
                0 -> controller?.let(::speedMenu)
                1 -> control(9); 2 -> controller?.let(::audioEnhancements); 3 -> trackDialog(C.TRACK_TYPE_AUDIO)
                4 -> subtitleMenu(); 5 -> displayMenu()
                6 -> { prefs.backgroundPlayback = !prefs.backgroundPlayback; playbackSettingsMenu() }
                7 -> { prefs.autoPip = !prefs.autoPip; updatePip(); playbackSettingsMenu() }
                8 -> { prefs.videoDisplay = !prefs.videoDisplay; applyDisplay(); updatePip(); playbackSettingsMenu() }
                9 -> { prefs.startFullscreen = !prefs.startFullscreen; playbackSettingsMenu() }
                10 -> MaterialAlertDialogBuilder(this).setTitle("Seek interval").setSingleChoiceItems(arrayOf("5 seconds", "10 seconds", "30 seconds"),
                    longArrayOf(5000, 10000, 30000).indexOf(settings.seekMs)) { dialog, choice ->
                    settings.seekMs = longArrayOf(5000, 10000, 30000)[choice]; updateQueueControls(); dialog.dismiss()
                }.setNegativeButton("Cancel", null).show()
                11 -> decoderMenu(); 12 -> control(10); 13 -> customizeShortcuts(); 14 -> volumeMenu()
            }
        }.setNegativeButton("Done", null).show()
    }
    private fun volumeMenu() {
        val player = controller ?: return
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(16)) }
        val label = TextView(this).apply { text = "Volume ${(player.volume * 100).toInt()}%" }
        val bar = SeekBar(this).apply { max = 100; progress = (player.volume * 100).toInt(); contentDescription = "Player volume" }
        layout.addView(label); layout.addView(bar)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                label.text = "Volume $progress%"
                if (fromUser) { player.volume = progress / 100f; if (progress > 0) unmutedVolume = player.volume; updateQueueControls() }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        MaterialAlertDialogBuilder(this).setTitle("Player volume").setView(layout).setPositiveButton("Done", null).show()
    }
    private fun speedMenu(player: Player) {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        val label = TextView(this)
        val slider = SeekBar(this).apply { max = 75; progress = ((player.playbackParameters.speed - .25f) * 20).toInt().coerceIn(0, 75); contentDescription = "Playback speed" }
        val preserve = CheckBox(this).apply { text = "Preserve original pitch"; isChecked = player.playbackParameters.pitch == 1f }
        fun apply() {
            val speed = .25f + slider.progress / 20f
            label.text = String.format(java.util.Locale.ROOT, "%.2f×", speed)
            player.playbackParameters = PlaybackParameters(speed, if (preserve.isChecked) 1f else speed); updateSpeed()
        }
        label.text = String.format(java.util.Locale.ROOT, "%.2f×", player.playbackParameters.speed)
        layout.addView(label); layout.addView(slider); layout.addView(preserve)
        val presets = LinearLayout(this).apply { gravity = Gravity.CENTER }
        listOf(.5f, 1f, 1.5f, 2f).forEach { speed ->
            presets.addView(button("${speed}×") { slider.progress = ((speed - .25f) * 20).toInt(); apply() }.apply { minWidth = 0; minimumWidth = 0; setPadding(0, 0, 0, 0) }, LinearLayout.LayoutParams(0, dp(52), 1f))
        }
        layout.addView(presets)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser) apply() }
            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
        preserve.setOnCheckedChangeListener { _, _ -> apply() }
        MaterialAlertDialogBuilder(this).setTitle("Playback speed · 0.25×–4×").setView(layout).setPositiveButton("Done", null).show()
    }
    private fun brightnessMenu() {
        val current = window.attributes.screenBrightness
        val slider = SeekBar(this).apply { max = 100; progress = if (current < 0f) 50 else (current * 100).toInt().coerceIn(0, 100) }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(16)); addView(slider) }
        fun apply(value: Float) { window.attributes = window.attributes.apply { screenBrightness = value } }
        MaterialAlertDialogBuilder(this).setTitle("Player screen brightness").setView(container)
            .setNeutralButton("System default") { _, _ -> apply(-1f) }
            .setPositiveButton("Apply") { _, _ -> apply((slider.progress / 100f).coerceAtLeast(.05f)) }
            .setNegativeButton("Cancel", null).show()
    }
    private fun gestureMenu() { GestureSettings.show(this) { gestures.cancel() } }

    private fun renderStatus() {
        if (!::playerStatus.isInitialized) return
        val visible = !inPip() && (settings.showPlayerClock || settings.showPlayerBattery || settings.showRemainingTime)
        playerStatus.visibility = if (visible) View.VISIBLE else View.GONE
        val second = android.os.SystemClock.elapsedRealtime() / 1000
        if (!visible || second == statusSecond) return
        statusSecond = second
        val fields = mutableListOf<String>()
        if (settings.showPlayerClock) fields += android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date())
        if (settings.showPlayerBattery) {
            val level = (getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            fields += if (level in 0..100) "Battery $level%" else "Battery unavailable"
        }
        if (settings.showRemainingTime) {
            val player = controller; val duration = player?.duration ?: C.TIME_UNSET
            fields += if (duration > 0 && player != null) "Remaining ${mediaTime((duration - player.currentPosition).coerceAtLeast(0))}" else "Remaining —"
        }
        playerStatus.text = fields.joinToString(" · ")
    }
    private fun decoderDiagnostics() {
        val player = controller ?: return
        val result = player.sendCustomCommand(SessionCommand("PLAYBACK_DIAGNOSTICS", Bundle.EMPTY), Bundle.EMPTY)
        result.addListener({
            if (controller !== player || isFinishing || isDestroyed) return@addListener
            try { info("Decoder diagnostics", result.get().extras.getString("report") ?: "No format information available yet.") }
            catch (_: Exception) { Toast.makeText(this, "Decoder diagnostics unavailable", Toast.LENGTH_SHORT).show() }
        }, ContextCompat.getMainExecutor(this))
    }
    private fun currentInformation() { controller?.let { player ->
        val item = player.currentMediaItem ?: return
        launchUi { info("File information", MediaDetails(this@PlayerActivity).describe(LibraryItem(item.mediaId, title.text.toString(), mimeType = player.mediaMetadata.extras?.getString("mime").orEmpty()), com.tplayer.mediaplayer.playback.PlaybackPersistence.get(this@PlayerActivity).historyFor(item.mediaId))) }
    } }
    private fun shareCurrent() {
        val item = controller?.currentMediaItem ?: return
        val uri = Uri.parse(item.mediaId)
        val share = if (uri.scheme == "content") Intent(Intent.ACTION_SEND).setType(item.mediaMetadata.extras?.getString("mime")?.ifBlank { "*/*" } ?: "*/*").putExtra(Intent.EXTRA_STREAM, uri).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); clipData = ClipData.newRawUri("Media", uri)
        } else if (uri.scheme in setOf("https", "rtsp")) Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, uri.toString())
        else { info("Share", "Open this file through Android's picker to share a content URI securely."); return }
        try { startActivity(Intent.createChooser(share, "Share media")) } catch (_: Exception) { info("Share", "Android could not share this source. Check that access is still available.") }
    }
    private fun customizeShortcuts() {
        val checked = settings.playerShortcuts.toMutableSet()
        val scroll = ScrollView(this)
        val grid = GridLayout(this).apply { columnCount = 2; setPadding(dp(12), 0, dp(12), dp(8)) }
        PlayerShortcut.values().forEachIndexed { index, shortcut ->
            grid.addView(CheckBox(this).apply { text = shortcut.label; minHeight = dp(56); isChecked = shortcut in checked; setOnCheckedChangeListener { _, value -> if (value) checked.add(shortcut) else checked.remove(shortcut) } },
                GridLayout.LayoutParams(GridLayout.spec(index / 2), GridLayout.spec(index % 2, 1f)).apply { width = 0; height = -2 })
        }
        scroll.addView(grid)
        MaterialAlertDialogBuilder(this).setTitle("Customise items").setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Apply") { _, _ -> settings.playerShortcuts = checked; renderShortcuts() }.show()
    }
    private fun shortcut(action: PlayerShortcut) {
        val player = controller ?: return
        when (action) {
            PlayerShortcut.ROTATION -> orientationMenu()
            PlayerShortcut.SPEED -> control(0)
            PlayerShortcut.BACKGROUND -> { settings.backgroundPlayback = !settings.backgroundPlayback; Toast.makeText(this, "Background play ${if (settings.backgroundPlayback) "on" else "off"}", Toast.LENGTH_SHORT).show() }
            PlayerShortcut.MUTE -> toggleMute()
            PlayerShortcut.EQUALIZER, PlayerShortcut.EFFECTS -> control(15)
            PlayerShortcut.SLEEP -> control(10)
            PlayerShortcut.LOOP -> control(9)
            PlayerShortcut.SHUFFLE -> player.shuffleModeEnabled = !player.shuffleModeEnabled
            PlayerShortcut.AB -> control(7)
            PlayerShortcut.NIGHT -> { settings.playerNight = !settings.playerNight; applyDisplay() }
            PlayerShortcut.SCREENSHOT -> captureFrame()
            PlayerShortcut.MIRROR -> { settings.mirror = !settings.mirror; applyDisplay() }
            PlayerShortcut.FLIP -> { settings.verticalFlip = !settings.verticalFlip; applyDisplay() }
        }
    }
    private fun captureFrame() {
        val surface = video.videoSurfaceView as? android.view.TextureView
        if (surface == null || !surface.isAvailable || controller?.videoSize?.width?.let { it > 0 } != true || !settings.videoDisplay) { info("Screenshot", "Play a visible video first."); return }
        try {
            val scale = minOf(1f, 1920f / maxOf(surface.width, surface.height).coerceAtLeast(1))
            ui.screenshot = surface.getBitmap((surface.width * scale).toInt().coerceAtLeast(1), (surface.height * scale).toInt().coerceAtLeast(1)) ?: error("The source did not expose a frame.")
            saveScreenshot.launch("TN-Player-frame-${System.currentTimeMillis()}.png")
        } catch (_: Exception) { ui.screenshot = null; info("Screenshot", "This source cannot provide a frame. Protected video may prevent capture.") }
    }
    private fun advancedMenu() {
        val choices = arrayOf("Playback speed", "Aspect ratio", "External subtitle", "Subtitle size", "Add/remove favorite", "Add bookmark", "Bookmarks", "Set A–B repeat", "Clear A–B repeat", "Loop / shuffle", "Sleep timer", "Rotate screen", "Lock controls", "Stop playback", "Subtitle style", "Audio enhancements", "Reset zoom", "Pin player · kids lock", "Decoder preference", "Gesture controls", "Decoder diagnostics")
        MaterialAlertDialogBuilder(this).setTitle("Playback controls").setItems(choices) { _, index -> when (index) { 17 -> kidsLock(); 18 -> decoderMenu(); 19 -> gestureMenu(); 20 -> decoderDiagnostics(); else -> control(index) } }.show()
    }
    private fun control(index: Int) {
        val player = controller ?: return
        when (index) {
            0 -> speedMenu(player)
            1 -> MaterialAlertDialogBuilder(this).setTitle("Aspect ratio").setItems(arrayOf("Fit", "Fill / stretch", "Crop / zoom")) { _, i -> settings.aspectRatio = i; video.resizeMode = intArrayOf(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectRatioFrameLayout.RESIZE_MODE_ZOOM)[i] }.show()
            2 -> subtitlePicker.launch(arrayOf("*/*"))
            3 -> MaterialAlertDialogBuilder(this).setTitle("Subtitle size").setItems(arrayOf("Small", "Medium", "Large")) { _, i -> settings.subtitleSize = i; updateSubtitleStyle(scale = intArrayOf(65, 100, 140)[i], overrideFont = true); persistSubtitlePreferences() }.show()
            4 -> launchUi {
                val item = player.currentMediaItem ?: return@launchUi
                if (dao.isFavorite(item.mediaId)) { dao.removeFavorite(item.mediaId); Toast.makeText(this@PlayerActivity, "Favorite removed", Toast.LENGTH_SHORT).show() }
                else { dao.addFavorite(Favorite(item.mediaId, title.text.toString(), player.mediaMetadata.extras?.getString("mime").orEmpty())); Toast.makeText(this@PlayerActivity, "Favorite saved", Toast.LENGTH_SHORT).show() }
            }
            5 -> launchUi { val item = player.currentMediaItem ?: return@launchUi; dao.addBookmark(Bookmark(uri = item.mediaId, title = title.text.toString(), position = player.currentPosition)); Toast.makeText(this@PlayerActivity, "Bookmark saved", Toast.LENGTH_SHORT).show() }
            6 -> launchUi {
                val values = dao.bookmarks(player.currentMediaItem?.mediaId ?: "")
                if (values.isEmpty()) info("Bookmarks", "No bookmarks for this file yet.")
                else MaterialAlertDialogBuilder(this@PlayerActivity).setTitle("Bookmarks").setItems(values.map { "${it.position / 60000}:${((it.position / 1000) % 60).toString().padStart(2, '0')}" }.toTypedArray()) { _, i -> player.seekTo(values[i].position) }.show()
            }
            7 -> {
                if (!player.isCurrentMediaItemSeekable) { info("A–B repeat", "This stream does not allow seeking."); return }
                val a = loopA
                if (a == null) { loopA = player.currentPosition; Toast.makeText(this, "A set. Seek forward and select Set A–B repeat again.", Toast.LENGTH_LONG).show() }
                else if (PlaybackPolicy.validLoop(a, player.currentPosition)) {
                    sendCommand(player, "SET_LOOP", Bundle().apply { putLong("a", a); putLong("b", player.currentPosition) }, "A–B repeat enabled"); loopA = null
                } else info("A–B repeat", "B must be at least half a second after A.")
            }
            8 -> { loopA = null; player.sendCustomCommand(SessionCommand("SET_LOOP", Bundle.EMPTY), Bundle().apply { putLong("a", -1); putLong("b", -1) }) }
            9 -> MaterialAlertDialogBuilder(this).setTitle("Playback order")
                .setSingleChoiceItems(arrayOf("Continue in order", "Repeat one", "Repeat entire list", "Shuffle"),
                    when { player.shuffleModeEnabled -> 3; player.repeatMode == Player.REPEAT_MODE_ONE -> 1; player.repeatMode == Player.REPEAT_MODE_ALL -> 2; else -> 0 }) { dialog, i ->
                    settings.queueOrder = i; applyQueueOrder(player); updateQueueControls(); dialog.dismiss()
                }.setNegativeButton("Close", null).show()
            10 -> MaterialAlertDialogBuilder(this).setTitle("Sleep timer").setItems(arrayOf("Off", "15 minutes", "30 minutes", "60 minutes")) { _, i ->
                sendCommand(player, "SLEEP_TIMER", Bundle().apply { putLong("minutes", longArrayOf(0, 15, 30, 60)[i]) }, "Sleep timer updated")
            }.show()
            11 -> orientationMenu()
            12 -> setLocked(true)
            13 -> { player.stop(); player.clearMediaItems(); finish() }
            14 -> subtitleStyleMenu()
            15 -> audioEnhancements(player)
            16 -> gestures.resetZoom()
        }
    }

    private fun applySubtitleStyle() {
        renderCaptions()
        video.subtitleView?.apply {
            setApplyEmbeddedStyles(settings.embeddedSubtitleStyles)
            setFractionalTextSize(.0533f * currentSubtitlePreferences().scale / 100f)
            setApplyEmbeddedFontSizes(!currentSubtitlePreferences().overrideNativeFont)
            setBottomPaddingFraction(.08f)
            translationY = -video.height * (currentSubtitlePreferences().position - GestureThresholds.SUBTITLE_DEFAULT_POSITION) / 100f
            setStyle(CaptionStyleCompat(settings.subtitleColor,
                if (settings.subtitleBackground) 0xB0000000.toInt() else android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK,
                arrayOf(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.SERIF, android.graphics.Typeface.MONOSPACE)[settings.subtitleFont]))
        }
    }
    private fun subtitleStyleMenu() {
        MaterialAlertDialogBuilder(this).setTitle("Subtitle style").setItems(arrayOf("Text size", "Text color", "Typeface", "Toggle background", "Position", if (settings.embeddedSubtitleStyles) "Embedded styles: on" else "Embedded styles: off")) { _, choice ->
            when (choice) {
                0 -> MaterialAlertDialogBuilder(this).setTitle("Text size").setSingleChoiceItems(arrayOf("Small", "Medium", "Large"), settings.subtitleSize) { dialog, index -> settings.subtitleSize = index; updateSubtitleStyle(scale = intArrayOf(65, 100, 140)[index], overrideFont = true); persistSubtitlePreferences(); dialog.dismiss() }.show()
                1 -> MaterialAlertDialogBuilder(this).setTitle("Text color").setItems(arrayOf("White", "Yellow", "Cyan")) { _, index -> settings.subtitleColor = intArrayOf(-1, -256, -16711681)[index]; applySubtitleStyle() }.show()
                2 -> MaterialAlertDialogBuilder(this).setTitle("Typeface").setSingleChoiceItems(arrayOf("Sans", "Serif", "Monospace"), settings.subtitleFont) { dialog, index -> settings.subtitleFont = index; applySubtitleStyle(); dialog.dismiss() }.show()
                3 -> { settings.subtitleBackground = !settings.subtitleBackground; applySubtitleStyle() }
                4 -> MaterialAlertDialogBuilder(this).setTitle("Position").setItems(arrayOf("Low", "Raised", "High")) { _, index -> settings.subtitlePosition = intArrayOf(8, 16, 28)[index]; updateSubtitleStyle(position = settings.subtitlePosition); persistSubtitlePreferences() }.show()
                5 -> { settings.embeddedSubtitleStyles = !settings.embeddedSubtitleStyles; applySubtitleStyle() }
            }
        }.show()
    }
    private fun audioEnhancements(player: MediaController) {
        val result = player.sendCustomCommand(SessionCommand("AUDIO_EFFECTS_STATE", Bundle.EMPTY), Bundle.EMPTY)
        result.addListener({
            if (isFinishing || isDestroyed) return@addListener
            val response = try { result.get() } catch (_: Exception) { null }
            if (response?.resultCode != SessionResult.RESULT_SUCCESS) { info("Audio enhancements", "Effects are unavailable for this audio output."); return@addListener }
            val state = response.extras
            if (!state.getBoolean("eq") && !state.getBoolean("bass") && !state.getBoolean("virtualizer")) { info("Audio enhancements", "Start audio playback first. Device effects may be unavailable for this output or passthrough path."); return@addListener }
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
            val enabled = CheckBox(this).apply { text = "Enable equalizer"; isChecked = state.getBoolean("enabled"); isEnabled = state.getBoolean("eq") }
            box.addView(enabled)
            val frequencies = state.getIntArray("frequencies") ?: intArrayOf()
            val levels = state.getIntArray("levels") ?: intArrayOf()
            val low = state.getInt("min"); val high = state.getInt("max")
            fun slider(label: String, min: Int, max: Int, value: Int): SeekBar {
                val heading = TextView(this).apply { text = "$label: $value" }; box.addView(heading)
                val seek = SeekBar(this).apply { this.max = (max - min).coerceAtLeast(1); progress = (value - min).coerceIn(0, this.max); contentDescription = label; minimumHeight = dp(48) }
                seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { heading.text = "$label: ${progress + min}" }
                    override fun onStartTrackingTouch(bar: SeekBar) {}
                    override fun onStopTrackingTouch(bar: SeekBar) {}
                })
                box.addView(seek); return seek
            }
            val bands = frequencies.indices.map { index -> slider("${frequencies[index]} Hz · millibels", low, high, levels.getOrElse(index) { 0 }) }
            if (bands.isNotEmpty()) {
                val presets = arrayOf("Flat", "Bass", "Treble", "Voice", "Cinema")
                box.addView(button("Equalizer presets") {
                    MaterialAlertDialogBuilder(this).setTitle("Equalizer preset").setItems(presets) { _, preset ->
                        enabled.isChecked = true
                        bands.forEachIndexed { index, bar ->
                            val level = com.tplayer.mediaplayer.playback.EqualizerPresets.level(preset, frequencies[index], low, high)
                            bar.progress = level - low
                        }
                    }.show()
                })
            }
            box.addView(button("Reset bands to flat") { bands.forEach { it.progress = -low } })
            val bass = if (state.getBoolean("bass")) slider("Bass strength", 0, 1000, state.getInt("bassStrength")) else null
            val virtual = if (state.getBoolean("virtualizer")) slider("Virtualizer strength", 0, 1000, state.getInt("virtualizerStrength")) else null
            MaterialAlertDialogBuilder(this).setTitle("Audio · ${bands.size} device EQ bands")
                .setView(ScrollView(this).apply { addView(box) }).setNegativeButton("Cancel", null)
                .setPositiveButton("Apply") { _, _ ->
                    sendCommand(player, "AUDIO_EFFECTS_SET", Bundle().apply {
                        putBoolean("enabled", enabled.isChecked); putIntArray("levels", bands.map { it.progress + low }.toIntArray())
                        putInt("bassStrength", bass?.progress ?: 0); putInt("virtualizerStrength", virtual?.progress ?: 0)
                    }, "Audio effects applied")
                }.show()
        }, ContextCompat.getMainExecutor(this))
    }
    internal fun attachSubtitle(uri: Uri) {
        val player = controller ?: return
        val item = player.currentMediaItem ?: return
        subtitleJob?.cancel()
        ui.pendingSubtitle = uri; ui.pendingSubtitleMediaId = item.mediaId
        subtitleJob = launchUi {
            try {
            val imported = withContext(Dispatchers.IO) {
                require(uri.scheme in setOf("content", "file")) { "Choose a local subtitle file." }
                val name = displayName(uri)
                val text = checkNotNull(contentResolver.openInputStream(uri)).use { SubtitleImport.read(it) }
                Triple(name, text, name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT))
            }
            if (controller !== player || player.currentMediaItem?.mediaId != item.mediaId) return@launchUi
            if (imported.third in setOf("ass", "ssa", "ttml", "dfxp")) {
                // Keep native styling; never label this as full libass support.
                val file = withContext(Dispatchers.IO) { captionFile(imported.second) }
                if (controller !== player || player.currentMediaItem?.mediaId != item.mediaId) return@launchUi
                val mime = if (imported.third in setOf("ass", "ssa")) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_TTML
                val config = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setMimeType(mime).setLanguage("und").setLabel(imported.first).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
                replaceCaptions(player, item, listOf(config)); withContext(NonCancellable + Dispatchers.IO) { captionStore.remove(item.mediaId) }; ui.captions = null; ui.pendingSubtitle = null; applyNativeSubtitleDelay(); renderCaptions()
            } else {
                val document = withContext(Dispatchers.Default) { SubtitleImport.parse(imported.second, imported.first) }
                if (controller === player && player.currentMediaItem?.mediaId == item.mediaId) applyCaptions(player, item, ExternalCaptions(item.mediaId, imported.first, document, delayMs = currentSubtitlePreferences().delayMs))
            }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { ui.pendingSubtitle = null; ui.pendingSubtitleMediaId = null; throw e }
        }
    }
    private fun captionFile(text: String): File {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val folder = File(cacheDir, "subtitles").apply { check(mkdirs() || isDirectory) }
        val file = File(folder, "$key.subtitle")
        if (!file.exists()) {
            val stage = File.createTempFile("caption-", ".part", folder)
            try { stage.writeBytes(bytes); check(stage.renameTo(file)) } finally { stage.delete() }
        }
        file.setLastModified(System.currentTimeMillis())
        return file
    }
    private fun publishCaptions(captions: ExternalCaptions) {
        val player = controller ?: return
        val item = player.currentMediaItem ?: return
        subtitleJob?.cancel()
        subtitleJob = launchUi { applyCaptions(player, item, captions) }
    }
    private suspend fun applyCaptions(player: MediaController, item: MediaItem, captions: ExternalCaptions) {
        if (controller !== player || player.currentMediaItem?.mediaId != captions.mediaId) return
        // Timed imports use the same position as the controller, including while paused/seeking.
        // Avoid replacing native media sources for each delay edit and avoid duplicate embedded captions.
        if (ui.captions?.mediaId != captions.mediaId) replaceCaptions(player, item, emptyList())
        if (controller !== player || player.currentMediaItem?.mediaId != captions.mediaId) return
        ui.captions = captions; ui.pendingSubtitle = null
        if (ui.subtitlePreferencesId == captions.mediaId && currentSubtitlePreferences().delayMs != captions.delayMs) {
            ui.subtitlePreferences = currentSubtitlePreferences().copy(delayMs = captions.delayMs); ui.subtitlePreferencesDirty = true
        }
        applyNativeSubtitleDelay(); renderCaptions(); persistCaptions(captions); persistSubtitlePreferences()
    }
    private fun renderCaptions() {
        if (!::externalCaption.isInitialized) return
        val player = controller
        val captions = ui.captions?.takeIf { it.mediaId == player?.currentMediaItem?.mediaId }
        val nativeVisibility = if (captions == null) View.VISIBLE else View.GONE
        video.subtitleView?.let { if (it.visibility != nativeVisibility) it.visibility = nativeVisibility }
        if (captions == null || player == null) {
            if (externalCaption.visibility != View.GONE) externalCaption.visibility = View.GONE
            return
        }
        val plain = captions.document.activeAt(player.currentPosition, captions.delayMs, captions.ratePermille).joinToString("<br>") { it.text.take(8192).replace("\n", "<br>") }.take(8192)
        val style = listOf(settings.subtitleColor, settings.subtitleFont, currentSubtitlePreferences().scale, settings.subtitleBackground, settings.embeddedSubtitleStyles, video.height, resources.configuration.fontScale)
        if (lastCaptionHtml != plain || lastCaptionStyle != style) {
            val parsed = androidx.core.text.HtmlCompat.fromHtml(plain.take(8192), androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY).trimEnd()
            externalCaption.text = if (settings.embeddedSubtitleStyles) parsed else parsed.toString()
            externalCaption.setTextColor(settings.subtitleColor)
            externalCaption.typeface = arrayOf(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.SERIF, android.graphics.Typeface.MONOSPACE)[settings.subtitleFont]
            externalCaption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, video.height.coerceAtLeast(1) * .0533f * currentSubtitlePreferences().scale / 100f * resources.configuration.fontScale)
            externalCaption.setBackgroundColor(if (settings.subtitleBackground && parsed.isNotEmpty()) 0xB0000000.toInt() else android.graphics.Color.TRANSPARENT)
            lastCaptionHtml = plain; lastCaptionStyle = style
        }
        externalCaption.visibility = if (externalCaption.text.isEmpty()) View.GONE else View.VISIBLE
        val margin = (video.height * currentSubtitlePreferences().position / 100) + if (::bottom.isInitialized && bottom.visibility == View.VISIBLE) (bottom.height.takeIf { it > 0 } ?: dp(if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) 96 else 144)) else 0
        val layout = externalCaption.layoutParams as FrameLayout.LayoutParams
        if (layout.bottomMargin != margin) { layout.bottomMargin = margin; externalCaption.layoutParams = layout }
    }
    private suspend fun replaceCaptions(player: MediaController, item: MediaItem, captions: List<MediaItem.SubtitleConfiguration>) {
        val caption = captions.firstOrNull()
        val result = player.sendCustomCommand(SessionCommand("EXTERNAL_SUBTITLE", Bundle.EMPTY), Bundle().apply {
            putString("mediaId", item.mediaId); putString("uri", caption?.uri?.toString().orEmpty())
            putString("mime", caption?.mimeType.orEmpty()); putString("label", caption?.label.orEmpty())
        })
        val accepted = withContext(Dispatchers.IO) { result.get(10, java.util.concurrent.TimeUnit.SECONDS).resultCode == SessionResult.RESULT_SUCCESS }
        check(accepted) { "The subtitle could not be attached. Check that the same media is still open." }
    }
    private fun inPip() = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode
    @androidx.annotation.ChecksSdkIntAtLeast(api = 26)
    private fun pipSupported() = Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    @androidx.annotation.RequiresApi(26)
    private fun pipParams(): PictureInPictureParams {
        val player = controller
        val size = player?.videoSize
        val width = (size?.width ?: 0).takeIf { it > 0 } ?: 16
        val height = (size?.height ?: 0).takeIf { it > 0 } ?: 9
        val ratio = (width.toFloat() / height).coerceIn(0.42f, 2.39f)
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
        if (player != null) {
            val specs = listOf(Triple("PREVIOUS", "Previous", android.R.drawable.ic_media_previous),
                Triple("TOGGLE_PLAYBACK", if (player.isPlaying) "Pause" else "Play", if (player.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
                Triple("NEXT", "Next", android.R.drawable.ic_media_next))
            builder.setActions(specs.map { (action, label, icon) -> android.app.RemoteAction(
                android.graphics.drawable.Icon.createWithResource(this, icon), label, label,
                com.tplayer.mediaplayer.widget.PlaybackActions.pending(this, action)).apply {
                    isEnabled = when (action) { "PREVIOUS" -> player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) && player.hasPreviousMediaItem(); "NEXT" -> player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) && player.hasNextMediaItem(); else -> true }
                } })
        }
        if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(settings.autoPip && !pinRequested && !locked && player?.isPlaying == true && player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
        return builder.build()
    }
    private fun updatePip() { if (pipSupported()) try { setPictureInPictureParams(pipParams()) } catch (_: IllegalArgumentException) { } }
    private fun enterPip() {
        if (!pipSupported()) { info("Picture-in-picture", "Requires Android 8+ and device support."); return }
        if (controller?.currentTracks?.isTypeSelected(C.TRACK_TYPE_VIDEO) != true) { info("Picture-in-picture", "Play a video first."); return }
        try { enterPictureInPictureMode(pipParams()) } catch (_: IllegalStateException) { info("Picture-in-picture", "Enable PiP for TN-Player in Android Settings.") }
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && settings.autoPip && !pinRequested && !locked && controller?.isPlaying == true && controller?.currentTracks?.isTypeSelected(C.TRACK_TYPE_VIDEO) == true) enterPip()
    }
    @androidx.annotation.RequiresApi(26)
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        video.useController = !isInPictureInPictureMode && !locked
        updateChrome()
    }
    override fun onDestroy() { if (::gestures.isInitialized) gestures.release(); super.onDestroy() }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (locked && event.keyCode !in setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)) return true
        return super.dispatchKeyEvent(event)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (locked && keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return true
        val player = controller ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> if (player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) && player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
            KeyEvent.KEYCODE_MEDIA_NEXT -> if (player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) && player.hasNextMediaItem()) player.seekToNextMediaItem()
            KeyEvent.KEYCODE_SPACE -> if (player.isPlaying) player.pause() else startPlayback(player)
            KeyEvent.KEYCODE_DPAD_LEFT -> seekRelative(false)
            KeyEvent.KEYCODE_DPAD_RIGHT -> seekRelative(true)
            KeyEvent.KEYCODE_M -> toggleMute()
            KeyEvent.KEYCODE_F -> toggleFullscreen()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }
}
