package io.jcz.predestination.exo

import android.app.Activity
import android.app.AlertDialog
import android.content.res.Configuration
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import io.github.anilbeesetti.nextlib.media3ext.renderer.NextTextRenderer

@androidx.annotation.OptIn(UnstableApi::class, ExperimentalApi::class)
internal class TvActivity : Activity(), Renderer {
    private lateinit var player: ExoPlayer
    private lateinit var video: PlayerView
    private lateinit var musicBackground: MusicBackgroundView
    private lateinit var artworkView: android.widget.ImageView
    private lateinit var artwork: CastArtwork
    private lateinit var castImage: CastArtwork
    private var imageState: String? = null
    private var imageError: Int? = null
    private var hasArtwork = false
    private lateinit var musicInfo: MusicInfo
    private lateinit var lyricsLayoutButton: android.widget.Button
    private lateinit var musicStage: MusicStage
    private var musicMode = false
    private val onlineLyrics by lazy {
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        OnlineLyrics(java.io.File(filesDir, "lyrics-v1"), version)
    }
    private var onlineLyricQuery: LyricQuery? = null
    private var subtitleRead: java.util.concurrent.Future<*>? = null
    private var lyricGeneration = 0
    private var lyricStatus = R.string.lyrics_unavailable
    private var lyricKey: Any? = null
    private var lyricFormats: List<Format> = emptyList()
    private var lyrics = EmbeddedLyrics(emptyList())
    private val lyricRefresh = object : Runnable {
        override fun run() {
            if (!playerActive || sleeping || !musicMode ||
                lyrics.lines.isEmpty()) return
            musicStage.updateLyrics(lyrics, player.currentPosition)
            main.postDelayed(this, 200)
        }
    }
    private lateinit var osd: TvOsd
    private val history by lazy { getSharedPreferences("last_media", MODE_PRIVATE) }

    private fun remember(url: String, position: Long, image: Boolean = false) {
        if (Uri.parse(url).host == BrowserMedia.HOST) return
        if (history.getString("url", null) == url && history.getLong("position", 0) == position &&
            history.getBoolean("image", false) == image) return
        history.edit().putString("url", url).putLong("position", position)
            .putBoolean("image", image).apply()
    }

    private fun rememberPosition() {
        if (!playerActive) return
        val url = player.currentMediaItem?.localConfiguration?.uri ?: return
        val resumeAt = when (player.playbackState) {
            Player.STATE_ENDED -> 0L
            Player.STATE_READY -> player.currentPosition.let { position ->
                if (player.duration > 0 && position >= player.duration) 0L else position
            }
            else -> return
        }
        remember(url.toString(), resumeAt)
    }

    private fun playLast() {
        val last = history.getString("url", null) ?: return
        val saved = history.getLong("position", 0)
        if (history.getBoolean("image", false)) {
            setCurrentTransportUri(last, "<class xmlns='urn:schemas-upnp-org:metadata-1-0/upnp/'>object.item.imageItem.photo</class>")
            startPlayback()
        } else {
            setCurrentTransportUri("", "")
            uri = last
            player.setMediaItem(MediaItem.fromUri(last), saved)
            player.prepare()
            player.play()
        }
    }

    private fun openFile() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
        try { startActivityForResult(pick, 43) }
        catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, tr(R.string.osd_no_picker), Toast.LENGTH_SHORT).show()
        }
    }
    private var playlistDialog: AlertDialog? = null
    private var playlistLoaded = false
    private lateinit var status: TextView
    private lateinit var wallPage: WallPage
    private val wallSettings by lazy { WallSettings(this) }
    private var wallConfig = WallSettings.Config()
    private val wallTimer = IdleScreenTimer()
    private lateinit var loadControl: RebufferLoadControl
    private lateinit var bufferingPanel: LinearLayout
    private lateinit var bufferingText: TextView
    private lateinit var bufferingProgress: ProgressBar
    private var updateDialog: AlertDialog? = null
    private var adminDialog: AlertDialog? = null
    private var shownApproval: AdminPage.Approval? = null
    private val apkUpdate by lazy { ApkUpdate(applicationContext) }
    private val main = Handler(Looper.getMainLooper())
    private var uri = ""
    private var pendingOpen: Intent? = null
    private var externalItems: List<MediaItem> = emptyList()
    private var metadata = ""
    private var castArtworkUrl: String? = null
    private var castTitle: String? = null
    private var nextUri = ""
    private var nextMetadata = ""
    private var volume = 100
    private var muted = false
    private val audioGain = AudioGain()
    private var gainDialog: AlertDialog? = null
    private var exitDialog: AlertDialog? = null
    private var lastBackAt: Long? = null
    private var exitHint: Toast? = null
    private var playerActive = false
    private var playerHidden = false
    private var checkHiddenTracks = false
    private var sleeping = false
    private var resumed = false
    private var screenOffSupported = false
    private val wakeKeys = WakeKeyFilter()
    private val idleScreenTimer = IdleScreenTimer()
    private lateinit var sleepCountdown: TextView
    private val playlistExecutor = java.util.concurrent.Executors.newCachedThreadPool()
    private var playlistTask: java.util.concurrent.Future<*>? = null
    private var playlistGeneration = 0
    private var loadingPlaylist = false
    private var displayedLanguage = ""
    private val localizedDialogs = mutableListOf<AlertDialog>()
    private var playlistError: Int? = null
    private var endedUntil = 0L
    private lateinit var playButton: android.widget.Button
    private lateinit var gestureFeedback: TextView
    private val hideGestureFeedback = Runnable { gestureFeedback.visibility = View.GONE }
    private lateinit var endedCountdown: TextView

    private val refresh = object : Runnable {
        override fun run() {
            rememberPosition()
            refreshLanguage()
            updateStatus()
            checkIdleScreen()
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingOpen = intent.takeIf(ExternalMedia::isOpen)
        screenOffSupported = AudioOnlyMode.supported(this)
        AudioOnlyMode.restore(this)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }
        val installedAt = packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        if (apkUpdate.pending.lastModified() < installedAt) apkUpdate.pending.delete()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        video = PlayerView(this).apply {
            useController = false
            isFocusable = false
            artworkDisplayMode = PlayerView.ARTWORK_DISPLAY_MODE_OFF
        }
        musicBackground = MusicBackgroundView(this).apply {
            visibility = View.GONE
        }
        artworkView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        artwork = CastArtwork { bitmap ->
            hasArtwork = bitmap != null
            artworkView.setImageBitmap(bitmap)
            if (bitmap == null) artworkView.visibility = View.GONE
        }
        musicStage = MusicStage(this, musicBackground, artworkView)
        musicInfo = musicStage.footer
        castImage = CastArtwork { bitmap -> artworkView.setImageBitmap(bitmap) }
        osd = TvOsd(this).apply {
            toggle = { togglePlayback() }
            seek = { seconds -> seekFromOsd(position() + seconds) }
            skip = ::skipFromOsd
            seekFraction = { fraction -> seekFromOsd(duration() * fraction) }
            addButton(R.string.previous) { skipFromOsd(false) }
            playButton = addButton(R.string.play_pause) { togglePlayback() }
            addButton(R.string.next) { skipFromOsd(true) }
            addButton(R.string.stop) { stopPlayback() }
            addButton(R.string.osd_more) { toggleMore() }
            addButton(R.string.osd_last) { playLast() }
            addButton(R.string.osd_open) { openFile() }
            lyricsLayoutButton = extra(R.string.audio_book_mode) {
                musicStage.audioBookMode = !musicStage.audioBookMode
                musicBackground.audioBookMode = musicStage.audioBookMode
                hide()
                updateStatus()
            }
            extra(R.string.choose_track) { showPlaylist() }
            extra(R.string.subtitles) { showTracks(C.TRACK_TYPE_TEXT) }
            extra(R.string.audio_tracks) { showTracks(C.TRACK_TYPE_AUDIO) }
            extra(R.string.playback_speed) { showPlaybackSpeed() }
            extra(R.string.audio_gain) { showGainDialog() }
        }
        status = TextView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            gravity = Gravity.CENTER
            textSize = 22f
        }
        wallPage = WallPage(this)
        bufferingText = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 22f
            setLineSpacing(textSize * 0.7f, 1f)
        }
        bufferingProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        sleepCountdown = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            setPadding(16, 16, 16, 24)
            visibility = View.GONE
        }
        bufferingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(0xcc202020.toInt())
            visibility = View.GONE
            addView(bufferingText)
            addView(bufferingProgress, LinearLayout.LayoutParams(-1, -2))
        }
        endedCountdown = TextView(this).apply {
            setBackgroundColor(0xcc202020.toInt())
            setTextColor(android.graphics.Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 20f
            setLineSpacing(textSize * 0.7f, 1f)
            setPadding(24, 24, 24, 24)
            visibility = View.GONE
        }
        setContentView(TvRemoteFrame(this) { event ->
            !wallPage.active && playerActive &&
                (handleEndedKey(event) || osd.handleKey(event))
        }.apply {
            setOnClickListener {
                if (playerActive && !wallPage.active) {
                    if (osd.visibility == View.VISIBLE) osd.hide() else osd.show()
                }
            }
            enablePlaybackGestures(this)
            addView(video, FrameLayout.LayoutParams(-1, -1))
            addView(musicStage, FrameLayout.LayoutParams(-1, -1))
            addView(status, FrameLayout.LayoutParams(-1, -1))
            addView(wallPage, FrameLayout.LayoutParams(-1, -1))
            addView(bufferingPanel, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(osd, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(rotationTools, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT))
            addView(sleepCountdown, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            gestureFeedback = TextView(this@TvActivity).apply {
                textSize = 36f
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.CENTER
                setShadowLayer(5f, 0f, 1f, android.graphics.Color.BLACK)
                visibility = View.GONE
            }
            addView(gestureFeedback, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            addView(endedCountdown, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })
        osd.visibilityChanged = {
            updateMusicInfoVisibility()
            rotationTools.setOsdVisible(osd.visibility == View.VISIBLE)
        }
        rotationTools.setOsdVisible(osd.visibility == View.VISIBLE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val content = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            if (portrait) {
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets.inset(safe.left, safe.top, safe.right, safe.bottom)
            } else {
                view.setPadding(0, 0, 0, 0)
                insets
            }
        }
        updateSystemBars(window)
        ViewCompat.requestApplyInsets(content)
    }

    private fun refreshLanguage() {
        localizedDialogs.removeAll { !it.isShowing }
        val language = LanguageSettings(this).language()
        if (language == displayedLanguage) return
        displayedLanguage = language
        osd.refreshLanguage()
        rotationTools.refreshLanguage()
        // Refresh transient UI without recreating the player or WebView.
        val gainWasShowing = gainDialog?.isShowing == true
        val playlistWasShowing = playlistDialog?.isShowing == true
        localizedDialogs.toList().forEach { it.dismiss() }
        localizedDialogs.clear()
        shownApproval = null
        if (gainWasShowing) showGainDialog()
        if (playlistWasShowing) showPlaylist()
        CastService.refreshLanguage()
    }

    private val portrait get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rotationTools.updateButton()
        updateSystemBars(window)
        localizedDialogs.filter { it.isShowing }.forEach { it.window?.let(::updateSystemBars) }
        ViewCompat.requestApplyInsets(findViewById(android.R.id.content))
    }

    private fun updateSystemBars(target: android.view.Window) {
        WindowCompat.getInsetsController(target, target.decorView).apply {
            if (portrait) {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
                show(WindowInsetsCompat.Type.systemBars())
            } else {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateSystemBars(window)
    }

    override fun onStart() {
        super.onStart()
        if (playerActive) {
            playerHidden = false
            checkHiddenTracks = false
            video.player = player
            consumeExternalMedia()
            main.removeCallbacks(lyricRefresh)
            main.removeCallbacks(refresh)
            refresh.run()
            return
        }
        setAudioGain(0)
        val renderers = object : NextRenderersFactory(this@TvActivity) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setAudioProcessors(arrayOf(audioGain))
                    .build()
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val subtitleRenderers = RenderersFactory { handler, videoEvents, audioEvents, textOutput, metadataOutput ->
            renderers.createRenderers(handler, videoEvents, audioEvents, textOutput, metadataOutput)
                .also { list ->
                    list.filterIsInstance<NextTextRenderer>().forEach {
                        @Suppress("DEPRECATION")
                        it.delegate.experimentalSetLegacyDecodingEnabled(true)
                    }
                }
        }
        val parsers = DefaultSubtitleParserFactory()
        val subtitleParsers = object : SubtitleParser.Factory by parsers {
                // Leave PGS compressed until its track is selected for rendering.
                override fun supportsFormat(format: Format): Boolean =
                    format.sampleMimeType != MimeTypes.APPLICATION_PGS && parsers.supportsFormat(format)
            }
        loadControl = RebufferLoadControl(BufferSettings(applicationContext))
        player = ExoPlayer.Builder(this).setRenderersFactory(subtitleRenderers)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setMediaSourceFactory(DefaultMediaSourceFactory(BrowserMedia.factory(this)).setSubtitleParserFactory(subtitleParsers))
            .setLoadControl(loadControl).build().apply {
            setAudioAttributes(AudioAttributes.DEFAULT, true)
            addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime, decoderName: String,
                    initializedTimestampMs: Long, initializationDurationMs: Long
                ) {
                    AppLog.record("TvExoVideo", "decoder=$decoderName output=${video.videoSurfaceView?.javaClass?.simpleName}")
                }

                override fun onVideoInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime, format: Format,
                    decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
                ) {
                    AppLog.record("TvExoVideo", "input=${format.sampleMimeType} codecs=${format.codecs} " +
                        "size=${format.width}x${format.height} fps=${format.frameRate} color=${format.colorInfo}")
                }

                override fun onRenderedFirstFrame(
                    eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long
                ) {
                    AppLog.record("TvExoVideo", "first frame output=${video.videoSurfaceView?.javaClass?.simpleName} " +
                        "view=${video.videoSurfaceView?.width}x${video.videoSurfaceView?.height} " +
                        "video=${player.videoSize}")
                }

                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long
                ) {
                    AppLog.record("TvExoPlayback", "Dropped video frames=$droppedFrames over ${elapsedMs}ms")
                }
            })
            addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    if (tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) && !tracks.containsType(C.TRACK_TYPE_VIDEO) &&
                        !tracks.isTypeSelected(C.TRACK_TYPE_TEXT) &&
                        C.TRACK_TYPE_TEXT !in player.trackSelectionParameters.disabledTrackTypes) {
                        val group = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT &&
                            (0 until it.length).any(it::isTrackSupported) }
                        if (group != null) {
                            val index = (0 until group.length).first(group::isTrackSupported)
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index))
                                .build()
                        }
                    }
                    gainDialog?.dismiss()
                    gainDialog = null
                    val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    AppLog.record("TvExoAudio", "Audio groups=${audioGroups.size}, total groups=${tracks.groups.size}")
                    audioGroups.forEachIndexed { groupIndex, group ->
                        for (trackIndex in 0 until group.length) {
                            val format = group.getTrackFormat(trackIndex)
                            AppLog.record("TvExoAudio", "Audio $groupIndex:$trackIndex " +
                                "mime=${format.sampleMimeType} codecs=${format.codecs} " +
                                "channels=${format.channelCount} sampleRate=${format.sampleRate} " +
                                "supported=${group.isTrackSupported(trackIndex)} " +
                                "supportCode=${group.getTrackSupport(trackIndex)} " +
                                "selected=${group.isTrackSelected(trackIndex)}")
                        }
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) rememberPosition()
                    endedUntil = if (playbackState == Player.STATE_ENDED && nextUri.isEmpty() &&
                        player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                        android.os.SystemClock.elapsedRealtime() + 10_000L
                    } else 0L
                    if (playbackState == Player.STATE_ENDED && nextUri.isNotEmpty()) {
                        // Defer player mutation until this event batch has finished.
                        val finishedItem = player.currentMediaItem
                        main.post {
                            if (playerActive && player.playbackState == Player.STATE_ENDED &&
                                player.currentMediaItem === finishedItem) playNextTransportUri()
                        }
                    }
                    val label = when (playbackState) {
                        Player.STATE_BUFFERING -> "buffering"
                        Player.STATE_READY -> "ready"
                        Player.STATE_ENDED -> "ended"
                        else -> "idle"
                    }
                    AppLog.record("TvExoPlayback",
                        "$label position=${player.currentPosition}ms buffered=${player.totalBufferedDuration}ms")
                }

                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    AppLog.record("TvExoPlayback", "Playback error: ${error.errorCodeName}")
                    generateSequence<Throwable>(error) { it.cause }.take(8).forEach { cause ->
                        AppLog.record("TvExoPlayback", "${cause.javaClass.simpleName}: ${cause.message}")
                        cause.stackTrace.take(6).forEach { frame ->
                            AppLog.record("TvExoPlayback", "  at $frame")
                        }
                    }
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    if (playerHidden) {
                        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) checkHiddenTracks = true
                        pauseHiddenVideo()
                    }
                    if (playerActive) syncMediaSession()
                    if (events.contains(Player.EVENT_POSITION_DISCONTINUITY) ||
                        events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) musicStage.skipAnimation()
                    updateStatus()
                }
            })
        }
        video.player = player
        playerActive = true
        applyVolume()
        CastService.attach(this, this)
        consumeExternalMedia()
        refresh.run()
    }

    override fun onNewIntent(incoming: Intent) {
        super.onNewIntent(incoming)
        setIntent(incoming)
        if (ExternalMedia.isOpen(incoming)) {
            pendingOpen = incoming
            if (playerActive) consumeExternalMedia()
        }
    }

    private fun consumeExternalMedia() {
        val incoming = pendingOpen ?: return
        pendingOpen = null
        runCatching {
            val items = ExternalMedia.items(this, incoming)
            require(items.isNotEmpty()) { tr(R.string.unsupported_media) }
            restoreScreen()
            setCurrentTransportUri("", "")
            externalItems = items
            uri = items.first().localConfiguration!!.uri.toString()
            startPlayback()
            AppLog.record("TvExoPlayback", "Opened external media: count=${items.size}")
        }.onFailure { error ->
            AppLog.record("TvExoPlayback", "External media failed: ${error.javaClass.simpleName}")
            Toast.makeText(this, tr(R.string.file_open_error, error.message.orEmpty()), Toast.LENGTH_LONG).show()
        }
    }

    override fun liveMode() = share != null

    override fun playbackTitle() = TvOsd.displayTitle(player.mediaMetadata.title?.toString(), currentTrackUri(),
        if (player.mediaItemCount <= 1) castTitle else null, tr(R.string.cast_media))

    internal fun syncMediaSession() {
        val activePlayer = player.takeIf { playerActive &&
            (it.playbackState == Player.STATE_BUFFERING || it.playbackState == Player.STATE_READY) }
        CastService.syncMedia(activePlayer, ::stopPlayback, ::playbackTitle)
    }

    private fun pauseHiddenVideo() {
        if (!checkHiddenTracks) return
        val tracks = player.currentTracks
        if (tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
            checkHiddenTracks = false
            player.pause()
        } else if (tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) {
            checkHiddenTracks = false
        }
    }

    override fun onStop() {
        closeShare()
        main.removeCallbacks(hideGestureFeedback)
        gestureFeedback.visibility = View.GONE
        rememberPosition()
        leaveWallPage()
        playlistDialog?.dismiss()
        exitHint?.cancel()
        lastBackAt = null
        musicBackground.setPlaying(false)
        if (!isFinishing && !sleeping && playerActive &&
            (uri.isNotEmpty() || loadingPlaylist || player.mediaItemCount > 0)) {
            playerHidden = true
            checkHiddenTracks = true
            pauseHiddenVideo()
            main.removeCallbacks(refresh)
            main.removeCallbacks(lyricRefresh)
            video.player = null
            super.onStop()
            return
        }
        if (sleeping && !isFinishing) {
            AppLog.record("TvExoScreen", "Screen off: keeping playback and cast receiver active")
            super.onStop()
            return
        }
        cancelPlaylist()
        imageState = null
        imageError = null
        castImage.clear()
        artwork.clear()
        exitDialog?.dismiss()
        exitDialog = null
        osd.hide()
        gainDialog?.dismiss()
        gainDialog = null
        main.removeCallbacks(lyricRefresh)
        main.removeCallbacks(refresh)
        adminDialog?.dismiss()
        adminDialog = null
        shownApproval = null
        updateDialog?.dismiss()
        updateDialog = null
        CastService.detach(this, this)
        video.player = null
        player.release()
        playerActive = false
        externalItems = emptyList()
        uri = ""
        metadata = ""
        castArtworkUrl = null
        castTitle = null
        super.onStop()
    }

    override fun onDestroy() {
        wallPage.hide()
        castImage.close()
        artwork.close()
        AudioOnlyMode.restore(this)
        main.removeCallbacks(lyricRefresh)
        main.removeCallbacks(refresh)
        if (playerActive) {
            cancelPlaylist()
            CastService.detach(this, this)
            video.player = null
            player.release()
            playerActive = false
        }
        onlineLyrics.close()
        playlistExecutor.shutdownNow()
        super.onDestroy()
    }

    private val rotationTools by lazy { RotationTools(this) }

    override fun onResume() {
        super.onResume()
        resumed = true
        rotationTools.resume()
        if (!sleeping) restoreScreen()
    }

    override fun onPause() {
        rotationTools.pause()
        resumed = false
        super.onPause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        wallTimer.reset()
        idleScreenTimer.reset()
        sleepCountdown.visibility = View.GONE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (wakeKeys.consume(event, sleeping)) {
            if (sleeping) restoreScreen()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private var wakingTouch = false

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (sleeping || wakingTouch) {
            if (sleeping) restoreScreen()
            wakingTouch = event.actionMasked != android.view.MotionEvent.ACTION_UP &&
                event.actionMasked != android.view.MotionEvent.ACTION_CANCEL
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    private fun restoreScreen() {
        wallTimer.reset()
        exitHint?.cancel()
        lastBackAt = null
        sleeping = false
        AudioOnlyMode.restore(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        idleScreenTimer.reset()
        sleepCountdown.visibility = View.GONE
        if (playerActive) updateStatus()
    }

    private var availableRelease: GithubUpdates.Release? = null
    private var releaseBusy = false
    private val releasePrefs by lazy { getSharedPreferences("github_updates", MODE_PRIVATE) }

    private fun checkRelease() {
        if (releaseBusy || apkUpdate.pending.exists()) return
        val release = availableRelease
        if (release != null) {
            availableRelease = null
            updateDialog = AlertDialog.Builder(this)
                .setMessage(tr(R.string.github_update_available, release.version))
                .setNeutralButton(tr(R.string.github_skip_version)) { _, _ ->
                    releasePrefs.edit().putString("skipped_version", release.version).apply()
                }
                .setNegativeButton(tr(R.string.cancel), null)
                .setPositiveButton(tr(R.string.github_download)) { _, _ ->
                    releaseBusy = true
                    playlistExecutor.execute {
                        val result = runCatching { GithubUpdates.download(release, apkUpdate) }
                        main.post {
                            releaseBusy = false
                            val error = result.exceptionOrNull()?.toString()
                                ?: result.getOrNull()?.takeIf { it.status != 200 }?.body
                            if (error != null && !isDestroyed) {
                                availableRelease = release
                                AppLog.record("TvExoUpdate", "GitHub download: $error")
                                Toast.makeText(this, tr(R.string.github_download_failed), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }.show()
            return
        }
        val now = System.currentTimeMillis()
        if (now < releasePrefs.getLong("next_check", 0)) return
        releaseBusy = true
        val installed = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        playlistExecutor.execute {
            val result = runCatching { GithubUpdates.latest(installed) }
            main.post {
                releaseBusy = false
                availableRelease = result.getOrNull()?.takeUnless {
                    it.version == releasePrefs.getString("skipped_version", null)
                }
                val hours = if (result.isSuccess) 24 else 1
                releasePrefs.edit().putLong("next_check", now + hours * 3600000L).apply()
                result.exceptionOrNull()?.let { AppLog.record("TvExoUpdate", "GitHub check: $it") }
            }
        }
    }

    private fun checkIdleScreen() {
        val config = wallSettings.read()
        if (config != wallConfig) {
            wallConfig = config
            leaveWallPage()
        }
        if (sleeping) return
        val idle = share == null && resumed &&
            hasWindowFocus() && adminDialog?.isShowing != true && updateDialog?.isShowing != true &&
            gainDialog?.isShowing != true && exitDialog?.isShowing != true && osd.visibility != View.VISIBLE && isWaiting()
        val now = android.os.SystemClock.elapsedRealtime()
        if (idle && !wallPage.active) checkRelease()
        if (config.url.isNotEmpty()) {
            idleScreenTimer.reset()
            val due = wallTimer.update(now, idle && !wallPage.active)
            val seconds = wallTimer.countdownSeconds(now)
            sleepCountdown.visibility = if (seconds == null) View.GONE else View.VISIBLE
            if (seconds != null) sleepCountdown.text = quantityText(R.plurals.wall_countdown, seconds)
            if (due) {
                runCatching { wallPage.show(config) }.onFailure {
                    wallPage.hide()
                    AppLog.record("TvExoWall", "WebView unavailable: ${it.javaClass.simpleName}")
                    Toast.makeText(this, tr(R.string.wall_open_error), Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        wallTimer.reset()
        val eligible = screenOffSupported && AudioOnlyMode.enabled(this) && idle
        val due = idleScreenTimer.update(now, eligible)
        val seconds = idleScreenTimer.countdownSeconds(now)
        sleepCountdown.visibility = if (seconds == null) View.GONE else View.VISIBLE
        if (seconds != null) sleepCountdown.text = quantityText(R.plurals.sleep_countdown, seconds)
        if (due) enterScreenOff()
    }

    private fun leaveWallPage() {
        if (wallPage.active) {
            WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            wallPage.hide()
        }
        wallTimer.reset()
        lastBackAt = null
    }

    private fun enterScreenOff() {
        if (!screenOffSupported || sleeping) return
        leaveWallPage()
        sleeping = true
        sleepCountdown.visibility = View.GONE
        osd.hide()
        musicBackground.setPlaying(false)
        if (android.os.Build.VERSION.SDK_INT >= 27) setTurnScreenOn(false)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        AppLog.record("TvExoScreen", "Entering audio-only screen-off mode")
        AudioOnlyMode.set(this, true) { success ->
            if (!success && sleeping && !isDestroyed) {
                screenOffSupported = false
                restoreScreen()
                Toast.makeText(this, tr(R.string.screen_off_error), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (wallPage.active) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (event.repeatCount == 0) togglePlayback()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                if (imageState in listOf("PLAYING", "TRANSITIONING")) {
                    imageState = "PAUSED_PLAYBACK"
                    updateStatus()
                } else player.pause()
            }
            else if (uri.isNotEmpty()) action(AV, SoapAction("Play", mapOf("Speed" to "1")))
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_STOP && uri.isNotEmpty()) {
            stopPlayback()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Legacy Android back navigation; newer versions use OnBackInvokedDispatcher.")
    @android.annotation.SuppressLint("GestureBackNavigation") // API 33+ callback registered in onCreate.
    override fun onBackPressed() = handleBack()

    private fun handleEndedKey(event: KeyEvent): Boolean {
        if (!holdingLastFrame() || event.keyCode !in listOf(
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) togglePlayback()
        return true
    }

    private fun handleBack() {
        if (share != null) {
            if (osd.visibility == View.VISIBLE) osd.hide() else closeShare()
            return
        }
        if (sleeping) { restoreScreen(); return }
        if (holdingLastFrame()) {
            lastBackAt = null
            exitHint?.cancel()
            stopPlayback()
            return
        }
        if (wallPage.active) {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
            if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
                WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            } else if (!wallPage.goBack()) leaveWallPage()
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = lastBackAt
        lastBackAt = now
        if (exitDialog?.isShowing != true && osd.visibility == View.VISIBLE) {
            exitHint?.cancel()
            if (osd.collapseMore()) return
            osd.hide()
            return
        }
        if (previous != null && now - previous in 0L..500L) {
            exitApp()
            return
        }
        exitHint?.cancel()
        if (exitDialog?.isShowing == true) {
            exitDialog?.dismiss()
            return
        }
        exitHint = Toast.makeText(this, tr(R.string.exit_hint), Toast.LENGTH_SHORT).also { it.show() }
        idleScreenTimer.reset()
        osd.hide()
        val actions = buildList<Pair<String, () -> Unit>> {
            if (!isWaiting()) add(tr(R.string.stop_playback) to { stopPlayback() })
            if (screenOffSupported) add(tr(R.string.screen_off) to { enterScreenOff() })
            add(tr(R.string.exit) to { exitApp() })
            add(tr(R.string.cancel) to {})
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val dialog = AlertDialog.Builder(this).setTitle(tr(R.string.exit_confirm)).setView(row).create()
        actions.forEach { (label, action) ->
            row.addView(android.widget.Button(this).apply {
                text = label
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    action()
                }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        exitDialog = dialog
        dialog.setOnDismissListener {
            exitDialog = null
            idleScreenTimer.reset()
        }
        dialog.show()
        trackDialogBack(dialog)
        row.getChildAt(0).requestFocus()
    }

    private fun exitApp() {
        exitDialog?.dismiss()
        stopPlayback()
        restoreScreen()
        finishAndRemoveTask()
    }

    @android.annotation.SuppressLint("GestureBackNavigation") // API 33+ callback is also registered below.
    private fun trackDialogBack(dialog: AlertDialog) {
        localizedDialogs.add(dialog)
        dialog.window?.let(::updateSystemBars)
        fun cancelFromBack() {
            if (dialog === exitDialog) handleBack() else dialog.cancel()
        }
        dialog.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK) false
            else {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) cancelFromBack()
                true
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { cancelFromBack() }
        }
    }

    private fun togglePlayback() {
        if (uri.isEmpty()) return
        if (imageState != null) {
            action(AV, if (imageState in listOf("PLAYING", "TRANSITIONING")) SoapAction("Pause", emptyMap())
                else SoapAction("Play", mapOf("Speed" to "1")))
            return
        }
        if (canPausePlayback()) player.pause()
        else action(AV, SoapAction("Play", mapOf("Speed" to "1")))
    }

    private fun canPausePlayback() = player.playWhenReady &&
        player.playbackState != Player.STATE_IDLE && player.playbackState != Player.STATE_ENDED

    private fun enablePlaybackGestures(surface: View) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val edgeMargin = 24f * resources.displayMetrics.density
        var startX = 0f
        var startY = 0f
        var startSeconds = 0.0
        var track: MediaItem? = null
        var horizontal = false
        var aborted = false
        fun playbackSurface() = playerActive && !wallPage.active && !isWaiting() && imageState == null
        var detectTaps = false
        val taps = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(event: MotionEvent) = true

            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                if (resumed && playbackSurface()) surface.performClick()
                return true
            }

            override fun onDoubleTapEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP && !horizontal && !aborted && playbackSurface()) {
                    togglePlayback()
                    gestureFeedback.text = if (canPausePlayback()) "▶" else "Ⅱ"
                    gestureFeedback.visibility = View.VISIBLE
                    main.removeCallbacks(hideGestureFeedback)
                    main.postDelayed(hideGestureFeedback, 500)
                }
                return true
            }
        }).apply { setIsLongpressEnabled(false) }
        surface.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    detectTaps = playbackSurface()
                    startX = event.x
                    startY = event.y
                    horizontal = false
                    aborted = false
                    val gestures = androidx.core.view.ViewCompat.getRootWindowInsets(view)
                        ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemGestures())
                    val atEdge = startX <= maxOf(edgeMargin, gestures?.left?.toFloat() ?: 0f) ||
                        view.width - startX <= maxOf(edgeMargin, gestures?.right?.toFloat() ?: 0f) ||
                        startY <= maxOf(edgeMargin, gestures?.top?.toFloat() ?: 0f) ||
                        view.height - startY <= maxOf(edgeMargin, gestures?.bottom?.toFloat() ?: 0f)
                    track = if (!atEdge && playerActive && !wallPage.active && !isWaiting() &&
                        player.isCurrentMediaItemSeekable) player.currentMediaItem else null
                    startSeconds = if (track != null) position() else 0.0
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> aborted = true
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dx = event.x - startX
                    val dy = event.y - startY
                    if (!horizontal && !aborted) {
                        if (kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                            horizontal = true
                        } else if (kotlin.math.abs(dy) > slop) aborted = true
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP && !aborted) {
                        if (!horizontal && !detectTaps) view.performClick()
                        else if (horizontal && track != null && playerActive && track === player.currentMediaItem &&
                            view.width > 0 && player.isCurrentMediaItemSeekable) {
                            seekFromOsd(startSeconds + dx / view.width * minOf(duration(), 120.0))
                        }
                    }
                }
            }
            if (detectTaps) taps.onTouchEvent(event)
            true
        }
    }

    private fun seekFromOsd(seconds: Double) {
        if (player.isCurrentMediaItemSeekable) {
            player.seekTo((seconds.coerceIn(0.0, duration()) * 1000).toLong())
        }
    }

    private fun showTracks(type: Int) {
        val choices = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        val labels = listOf(if (type == C.TRACK_TYPE_TEXT) tr(R.string.subtitles_off) else tr(R.string.automatic)) +
            choices.mapIndexed { index, (group, track) ->
                val format = group.getTrackFormat(track)
                listOfNotNull("${index + 1}", format.label, format.language, format.sampleMimeType)
                    .joinToString(" · ")
            }
        AlertDialog.Builder(this)
            .setTitle(if (type == C.TRACK_TYPE_TEXT) tr(R.string.subtitles) else tr(R.string.audio_tracks))
            .setItems(labels.toTypedArray()) { _, index ->
                val parameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
                    .setTrackTypeDisabled(type, type == C.TRACK_TYPE_TEXT && index == 0)
                if (index > 0) {
                    val (group, track) = choices[index - 1]
                    parameters.addOverride(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, track))
                }
                player.trackSelectionParameters = parameters.build()
            }
            .setNegativeButton(tr(R.string.cancel), null)
            .show().also(::trackDialogBack)
    }

    private fun setAudioGain(db: Int) {
        audioGain.setGain(db)
        AppLog.record("TvExoAudio", "Audio gain=${db}dB")
    }

    private fun showPlaybackSpeed() {
        // Integer steps keep the labels and the selected speed in sync.
        val steps = 10..40
        val labels = steps.map { java.lang.String.format(java.util.Locale.ROOT, "%.2f×", it / 20.0) }
        val current = Math.round(player.playbackParameters.speed * 20).coerceIn(steps)
        AlertDialog.Builder(this)
            .setTitle(tr(R.string.playback_speed))
            .setSingleChoiceItems(labels.toTypedArray(), current - steps.first) { dialog, index ->
                player.setPlaybackSpeed((steps.first + index) / 20f)
                dialog.dismiss()
            }
            .setNegativeButton(tr(R.string.cancel), null)
            .show().also(::trackDialogBack)
    }

    private fun showGainDialog() {
        if (gainDialog?.isShowing == true) return
        gainDialog = audioControls(this, audioGain, ::setAudioGain).also {
            it.show()
            trackDialogBack(it)
        }
    }

    private fun skipTrack(next: Boolean): Boolean {
        if (next && player.hasNextMediaItem()) player.seekToNextMediaItem()
        else if (next && nextUri.isNotEmpty()) return playNextTransportUri()
        else if (!next && player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
        else return false
        return true
    }

    private fun setCurrentTransportUri(next: String, nextMeta: String) {
        closeShare()
        if (next.isNotEmpty()) Protocol.mediaUri(next)
        externalItems = emptyList()
        nextUri = ""
        nextMetadata = ""
        gainDialog?.dismiss()
        gainDialog = null
        audioGain.resetChannels()
        audioGain.nightMode = false
        setAudioGain(0)
        uri = next
        metadata = nextMeta
        castArtworkUrl = CastArtwork.artworkUrl(nextMeta)
        castTitle = CastTitle.parse(metadata)
        stopPlayback()
    }

    private fun playNextTransportUri(): Boolean {
        if (nextUri.isEmpty()) return false
        val target = nextUri
        val targetMetadata = nextMetadata
        setCurrentTransportUri(target, targetMetadata)
        startPlayback()
        AppLog.record("TvExoCast", "Advanced to supplied next transport URI")
        return true
    }

    private fun skipFromOsd(next: Boolean) {
        if (!skipTrack(next)) {
            Toast.makeText(this, if (next) tr(R.string.no_next) else tr(R.string.no_previous), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showPlaylist() {
        if (player.mediaItemCount == 0 || playlistDialog?.isShowing == true) return
        val items = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        val labels = items.mapIndexed { index, item ->
            val title = TvOsd.displayTitle(item.mediaMetadata.title?.toString(),
                item.localConfiguration?.uri?.toString().orEmpty(), fallback = tr(R.string.cast_media))
            "${index + 1}. $title"
        }.toTypedArray()
        playlistDialog = AlertDialog.Builder(this)
            .setTitle(tr(R.string.choose_track))
            .setSingleChoiceItems(labels, player.currentMediaItemIndex) { dialog, index ->
                if (player.mediaItemCount == items.size && player.getMediaItemAt(index) == items[index]) {
                    player.seekToDefaultPosition(index)
                    player.play()
                    updateStatus()
                }
                dialog.dismiss()
            }
            .setNegativeButton(tr(R.string.cancel), null)
            .create().also { dialog ->
                dialog.setOnDismissListener { playlistDialog = null }
                dialog.show()
                trackDialogBack(dialog)
            }
    }

    private var share: ScreenShare? = null

    private fun closeShare() {
        val current = share ?: return
        share = null
        current.close()
        osd.hide()
        if (playerActive) updateStatus()
    }

    override fun signal(command: String, id: String, offer: String): String {
        if (command == "start") {
            require(playerActive && resumed) { "Open the receiver on the device" }
            val media = offer.lineSequence().filter { it.startsWith("m=") }
                .map { it.substringBefore(' ') }.toList()
            require(offer.startsWith("v=0") && media.count { it == "m=video" } == 1 &&
                media.all { it == "m=video" || it == "m=audio" } && media.size <= 2) {
                "Expected one video track and at most one audio track"
            }
            require(share == null) { "Screen sharing already active" }
            restoreScreen()
            stopPlayback()
            uri = ""
            osd.hide()
            val current = ScreenShare(this, id, offer) { if (share === it) closeShare() }
            share = current
            val root = osd.parent as FrameLayout
            root.addView(current.container, root.indexOfChild(osd), FrameLayout.LayoutParams(-1, -1))
            updateStatus()
            return ""
        }
        val current = share?.takeIf { it.id == id } ?: throw IllegalStateException("Screen sharing ended")
        return when (command) {
            "status" -> { current.heartbeat(); current.answer }
            "stop" -> { closeShare(); "" }
            else -> throw IllegalArgumentException("Unknown command")
        }
    }

    private fun stopPlayback() {
        closeShare()
        rememberPosition()
        endedUntil = 0L
        leaveWallPage()
        playlistDialog?.dismiss()
        playlistLoaded = false
        imageState = null
        imageError = null
        castImage.clear()
        artwork.clear()
        cancelPlaylist()
        player.stop()
        player.clearMediaItems()
        updateStatus()
    }

    private fun state() = when {
        uri.isEmpty() -> "NO_MEDIA_PRESENT"
        imageState != null -> imageState!!
        loadingPlaylist -> "TRANSITIONING"
        player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> "STOPPED"
        !player.playWhenReady -> "PAUSED_PLAYBACK"
        player.playbackState == Player.STATE_BUFFERING -> "TRANSITIONING"
        else -> "PLAYING"
    }

    private fun confirmUpdate() {
        if (!apkUpdate.pending.isFile || !hasWindowFocus() ||
            updateDialog?.isShowing == true || adminDialog?.isShowing == true) return
        updateDialog = AlertDialog.Builder(this)
            .setMessage(tr(R.string.install_prompt))
            .setPositiveButton(tr(R.string.continue_action)) { _, _ ->
                val apk = FileProvider.getUriForFile(this, "$packageName.updates", apkUpdate.pending)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(apk, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivityForResult(intent, 42)
                    AppLog.record("TvExoUpdate", "System installer opened")
                } catch (_: android.content.ActivityNotFoundException) {
                    apkUpdate.pending.delete()
                    Toast.makeText(this, tr(R.string.installer_unavailable), Toast.LENGTH_LONG).show()
                } catch (_: SecurityException) {
                    apkUpdate.pending.delete()
                    Toast.makeText(this, tr(R.string.install_denied), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(tr(R.string.cancel)) { _, _ -> apkUpdate.pending.delete() }
            .setOnCancelListener { apkUpdate.pending.delete() }
            .show()
            .also {
                trackDialogBack(it)
                it.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
            }
    }

    @Deprecated("Uses the platform installer activity result to release the staged APK.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 43 && resultCode == RESULT_OK) {
            val selected = data?.data ?: return
            runCatching { contentResolver.takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            pendingOpen = Intent(Intent.ACTION_VIEW, selected)
            if (playerActive) consumeExternalMedia()
        }
        if (requestCode == 42) {
            val apk = FileProvider.getUriForFile(this, "$packageName.updates", apkUpdate.pending)
            revokeUriPermission(apk, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            apkUpdate.pending.delete()
        }
    }

    private fun updateAdminApproval() {
        val page = CastService.adminPage()
        val approval = page?.awaitingApproval()
        if (approval == shownApproval) return
        adminDialog?.dismiss()
        adminDialog = null
        shownApproval = approval
        if (approval == null) return

        val remember = android.widget.CheckBox(this).apply { text = tr(R.string.remember_device) }
        adminDialog = AlertDialog.Builder(this)
            .setView(FrameLayout(this).apply {
                val inset = (24 * resources.displayMetrics.density + 0.5f).toInt()
                setPaddingRelative(inset, 0, inset, 0)
                addView(remember)
            })
            .setTitle(tr(R.string.admin_approve_title))
            .setMessage(tr(R.string.admin_approve_message, approval.peer, approval.code))
            .setPositiveButton(tr(R.string.allow)) { _, _ -> page.resolve(approval, true, remember.isChecked) }
            .setNegativeButton(tr(R.string.deny)) { _, _ -> page.resolve(approval, false, remember.isChecked) }
            .setOnCancelListener { page.ignore(approval) }
            .show()
            .also {
                trackDialogBack(it)
                it.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
            }
    }

    private fun updateBufferingProgress() {
        if (imageState == "TRANSITIONING") {
            bufferingPanel.visibility = View.VISIBLE
            bufferingText.text = tr(R.string.loading_image)
            bufferingProgress.isIndeterminate = true
            return
        }
        if (loadingPlaylist) {
            bufferingPanel.visibility = View.VISIBLE
            bufferingText.text = tr(R.string.loading_playlist)
            bufferingProgress.isIndeterminate = true
            return
        }
        bufferingProgress.isIndeterminate = false
        val buffering = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
        bufferingPanel.visibility = if (buffering) View.VISIBLE else View.GONE
        if (!buffering) return
        val target = loadControl.targetMs
        bufferingProgress.isIndeterminate = target == 0L
        if (target == 0L) {
            bufferingText.text = tr(R.string.buffering)
            return
        }
        val buffered = player.totalBufferedDuration.coerceIn(0, target)
        bufferingProgress.max = target.toInt()
        bufferingProgress.progress = buffered.toInt()
        bufferingText.text = tr(R.string.buffering_progress, buffered / 1000.0, target / 1000.0)
    }

    private fun updateMusicInfoVisibility() {
        musicInfo.visibility = when {
            !musicMode -> View.GONE
            osd.visibility == View.VISIBLE -> View.GONE
            else -> View.VISIBLE
        }
    }

    private fun updateLyrics() {
        val selectedText = musicMode && player.currentTracks.isTypeSelected(C.TRACK_TYPE_TEXT)
        val timedTracks = if (selectedText) player.currentTracks.groups.filter { group ->
            group.type == C.TRACK_TYPE_TEXT && (group.getTrackFormat(0).let {
                it.sampleMimeType == MimeTypes.APPLICATION_TX3G || it.codecs == MimeTypes.APPLICATION_TX3G
            })
        } else emptyList()
        val ordinal = timedTracks.indexOfFirst { it.isSelected }
        val key = if (musicMode) Triple(player.currentMediaItem, player.currentMediaItemIndex, ordinal) else null
        val formats = if (musicMode) player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { group -> (0 until group.length).filter { group.isTrackSelected(it) }
                .map { group.getTrackFormat(it) } } else emptyList()
        if (key != lyricKey || formats != lyricFormats) {
            lyricGeneration++
            onlineLyricQuery = null
            lyricStatus = R.string.lyrics_unavailable
            lyricKey = key
            lyricFormats = formats
            subtitleRead?.cancel(true)
            lyrics = if (selectedText) EmbeddedLyrics(emptyList()) else EmbeddedLyrics.from(formats)
            val source = player.currentMediaItem?.localConfiguration?.uri
            if (ordinal >= 0 && source != null) {
                val generation = lyricGeneration
                subtitleRead = playlistExecutor.submit {
                    val result = runCatching { TimedTextLyrics.read(applicationContext, source, ordinal) }
                    main.post {
                        if (playerActive && generation == lyricGeneration && !isDestroyed) {
                            result.onSuccess { lyrics = it }
                            AppLog.record("TvExoLyrics", "Timed text lines=${lyrics.lines.size} error=${result.exceptionOrNull()?.javaClass?.simpleName}")
                            updateStatus()
                        }
                    }
                }
            }
            musicStage.updateLyrics(EmbeddedLyrics(emptyList()), 0)
            if (musicMode) AppLog.record("TvExoLyrics", "Embedded timed lyrics: lines=${lyrics.lines.size}")
        }
        if (musicMode && !selectedText && lyrics.lines.isEmpty() && player.duration in 1000..3_600_000) {
            val media = player.mediaMetadata
            val cast = if (player.mediaItemCount == 1) metadata else ""
            val ns = "urn:schemas-upnp-org:metadata-1-0/upnp/"
            val title = media.title?.toString()?.takeIf { it.isNotBlank() } ?: CastTitle.parse(cast)
            val artist = media.artist?.toString()?.takeIf { it.isNotBlank() }
                ?: CastTitle.field(cast, ns, "artist")
            val album = media.albumTitle?.toString() ?: CastTitle.field(cast, ns, "album").orEmpty()
            if (!title.isNullOrBlank() && !artist.isNullOrBlank()) {
                val query = LyricQuery(title, artist, album, player.duration / 1000)
                if (query != onlineLyricQuery) {
                    onlineLyricQuery = query
                    lyricStatus = R.string.lyrics_downloading
                    val generation = lyricGeneration
                    AppLog.record("TvExoLyrics", "LRCLIB lookup: title=$title artist=$artist duration=${query.seconds}s")
                    onlineLyrics.load(query) { result, failed ->
                        main.post {
                            if (playerActive && musicMode && generation == lyricGeneration &&
                                key == lyricKey && query == onlineLyricQuery && lyrics.lines.isEmpty()) {
                                lyrics = result
                                musicStage.skipAnimation()
                                lyricStatus = if (failed) R.string.lyrics_failed else R.string.lyrics_unavailable
                                musicStage.showLyricStatus(if (lyrics.lines.isEmpty()) tr(lyricStatus) else null)
                                main.removeCallbacks(lyricRefresh)
                                lyricRefresh.run()
                            }
                        }
                    }
                }
            }
        }
        musicStage.split = musicMode
        musicStage.showLyricStatus(when {
            lyrics.lines.isNotEmpty() -> null
            selectedText -> player.currentCues.cues.mapNotNull { it.text }.joinToString("\n")
            else -> tr(lyricStatus)
        })
        main.removeCallbacks(lyricRefresh)
        lyricRefresh.run()
    }

    private fun holdingLastFrame() = player.playbackState == Player.STATE_ENDED &&
        android.os.SystemClock.elapsedRealtime() < endedUntil

    private fun isWaiting() = !holdingLastFrame() && state() in listOf("STOPPED", "NO_MEDIA_PRESENT")

    private fun updateStatus() {
        if (playerHidden) return
        if (sleeping) return
        updateAdminApproval()
        confirmUpdate()
        updateBufferingProgress()
        if (share != null) {
            osd.title.text = tr(R.string.live_mode)
            osd.source.visibility = View.GONE
            osd.playbackState.text = tr(R.string.playing)
            osd.configure(setOf(R.string.stop), emptyMap(), emptySet(), R.string.stop,
                transport = false, hasDuration = false, seekable = false)
            return
        }
        val waiting = isWaiting()
        val holding = holdingLastFrame()
        endedCountdown.visibility = if (holding) View.VISIBLE else View.GONE
        if (holding) {
            val seconds = ((endedUntil - android.os.SystemClock.elapsedRealtime() + 999) / 1000)
                .coerceAtLeast(1).toInt()
            endedCountdown.text = tr(R.string.ended_countdown, seconds)
        }
        if (!waiting && wallPage.active) leaveWallPage()
        val tracks = player.currentTracks
        val audioOnly = tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) &&
            !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        video.visibility = if (waiting || imageState != null || audioOnly) View.INVISIBLE else View.VISIBLE
        if (imageState == null && !waiting && !loadingPlaylist) {
            artwork.loadMedia(player.currentMediaItemIndex to player.currentMediaItem,
                player.mediaMetadata.artworkData,
                if (player.mediaItemCount <= 1) castArtworkUrl else null)
        }
        val wasMusic = musicMode
        musicMode = !waiting && audioOnly
        if (musicMode && !wasMusic) osd.hide()
        updateMusicInfoVisibility()
        val showArtwork = !waiting && (imageState != null ||
            (audioOnly && hasArtwork))
        artworkView.visibility = if (showArtwork) View.VISIBLE else View.GONE
        val showRecord = !waiting && audioOnly && !showArtwork
        musicBackground.visibility = if (showRecord) View.VISIBLE else View.GONE
        musicBackground.setPlaying(showRecord && player.isPlaying)
        status.visibility = if (waiting) View.VISIBLE else View.GONE
        osd.title.text = playbackTitle()
        osd.source.text = TvOsd.displaySource(currentTrackUri())
        osd.source.visibility = if (uri.isEmpty()) View.GONE else View.VISIBLE
        osd.playbackState.text = when {
            holding -> tr(R.string.playback_finished)
            waiting -> tr(R.string.waiting_playback)
            imageState == "TRANSITIONING" -> tr(R.string.loading_image)
            imageState == "PAUSED_PLAYBACK" -> tr(R.string.paused)
            imageState == "PLAYING" -> tr(R.string.showing_image)
            player.playbackState == Player.STATE_BUFFERING -> tr(R.string.buffering)
            !player.playWhenReady -> tr(R.string.paused)
            else -> tr(R.string.playing)
        }
        val playLabel = tr(if (canPausePlayback()) R.string.action_pause else R.string.action_play)
        if (playButton.text != playLabel) playButton.text = playLabel
        val showPlaylist = !waiting && player.mediaItemCount > 0 &&
            (playlistLoaded || player.mediaItemCount > 1)
        val hasLast = history.contains("url")
        val transport = !waiting && imageState == null
        val primary = when {
            waiting -> setOf(R.string.osd_last, R.string.osd_open)
            transport -> setOf(R.string.previous, R.string.play_pause, R.string.next, R.string.stop, R.string.osd_more)
            else -> setOf(R.string.stop)
        }
        val secondary = buildSet {
            if (transport) {
                if (audioOnly) {
                    add(R.string.audio_book_mode)
                    val label = tr(if (musicStage.audioBookMode) R.string.music_player_mode else R.string.audio_book_mode)
                    if (lyricsLayoutButton.text != label) lyricsLayoutButton.text = label
                }
                add(R.string.playback_speed)
                if (tracks.containsType(C.TRACK_TYPE_AUDIO)) add(R.string.audio_gain)
                if (tracks.containsType(C.TRACK_TYPE_TEXT)) add(R.string.subtitles)
                if (tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.sumOf { it.length } > 1)
                    add(R.string.audio_tracks)
                if (showPlaylist) add(R.string.choose_track)
            }
        }
        val default = when {
            waiting -> if (hasLast) R.string.osd_last else R.string.osd_open
            transport -> R.string.play_pause
            else -> R.string.stop
        }
        osd.configure(primary, mapOf(R.string.osd_last to hasLast,
            R.string.previous to player.hasPreviousMediaItem(),
            R.string.next to (player.hasNextMediaItem() || nextUri.isNotEmpty())),
            secondary, default, transport, duration() > 0, player.isCurrentMediaItemSeekable)
        if (showPlaylist) {
            osd.playbackState.append(" ${player.currentMediaItemIndex + 1}/${player.mediaItemCount}")
        }
        osd.updateProgress(position(), duration(), player.isCurrentMediaItemSeekable)
        if (musicStage.title.text != osd.title.text) musicStage.title.text = osd.title.text
        musicInfo.update(osd.playbackState.text, position(), duration())
        updateLyrics()
        if (!waiting) return
        val error = (imageError ?: playlistError)?.let { tr(it) } ?: player.playerError?.errorCodeName
        status.text = listOfNotNull("Predestination TV Exo · ${android.os.Build.MODEL}",
            CastService.status(this), error?.let { tr(R.string.playback_error, it) }).joinToString("\n")
    }

    private fun applyVolume() {
        player.volume = if (muted) 0f else volume / 100f
    }

    private fun duration() = player.duration.coerceAtLeast(0) / 1000.0

    private fun position() = player.currentPosition.coerceAtLeast(0) / 1000.0

    private fun transportStatus() =
        if (player.playerError == null && playlistError == null && imageError == null) "OK" else "ERROR_OCCURRED"

    private fun currentTrackUri() = player.currentMediaItem?.localConfiguration?.uri?.toString() ?: uri

    private fun cancelPlaylist() {
        playlistGeneration++
        playlistTask?.cancel(true)
        playlistTask = null
        loadingPlaylist = false
        playlistError = null
    }

    private fun startPlayback() {
        leaveWallPage()
        if (loadingPlaylist) return
        if (externalItems.isNotEmpty()) {
            player.setMediaItems(externalItems)
            player.prepare()
            player.play()
            return
        }
        if (CastImage.matches(uri, metadata)) {
            stopPlayback()
            imageState = "TRANSITIONING"
            osd.hide()
            AppLog.record("TvExoImage", "Loading image: $uri")
            castImage.loadUrl(uri, maxEdge = 3840, maxBytes = 32 * 1024 * 1024) { success ->
                if (success) {
                    remember(uri, 0, true)
                    if (imageState == "TRANSITIONING") imageState = "PLAYING"
                } else {
                    imageState = "STOPPED"
                    imageError = R.string.image_load_error
                }
                AppLog.record("TvExoImage", "Image load success=$success state=$imageState")
                updateStatus()
            }
            updateStatus()
            return
        }
        artwork.clear()
        if (!M3uPlaylist.matches(uri)) {
            val subtitles = CastSubtitles.parse(metadata)
            if (subtitles.isNotEmpty()) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setPreferredTextLanguage(null)
                    .setSelectUndeterminedTextLanguage(true).build()
            }
            AppLog.record("TvExoSubtitle", "External subtitles=${subtitles.size}")
            player.setMediaItem(MediaItem.Builder().setUri(Uri.parse(uri).normalizeScheme())
                .setSubtitleConfigurations(subtitles).build())
            player.prepare()
            player.play()
            return
        }
        cancelPlaylist()
        loadingPlaylist = true
        val generation = playlistGeneration
        val source = uri
        updateStatus()
        playlistTask = playlistExecutor.submit {
            val result = runCatching { M3uPlaylist.load(source) }
            main.post {
                if (generation != playlistGeneration) return@post
                loadingPlaylist = false
                playlistTask = null
                result.onSuccess { list ->
                    val items = list.entries.map { entry ->
                        MediaItem.Builder().setUri(entry.url)
                            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                                .setTitle(entry.title).build())
                            .apply { if (list.hls) setMimeType(MimeTypes.APPLICATION_M3U8) }
                            .build()
                    }
                    AppLog.record("TvExoCast", "Playlist loaded: tracks=${items.size} hls=${list.hls}")
                    playlistLoaded = !list.hls
                    player.setMediaItems(items)
                    player.prepare()
                    player.play()
                }.onFailure { error ->
                    // Avoid logging exception URLs: playlist links can contain access tokens.
                    playlistError = R.string.playlist_load_error
                    AppLog.record("TvExoCast", "Playlist load failed: ${error.javaClass.simpleName}")
                }
                updateStatus()
            }
        }
    }

    private fun transportActions(): String {
        if (uri.isEmpty()) return ""
        return buildList {
            add("Play")
            add("Stop")
            if (state() in listOf("PLAYING", "TRANSITIONING")) add("Pause")
            if (player.isCurrentMediaItemSeekable) add("Seek")
            if (player.hasNextMediaItem() || nextUri.isNotEmpty()) add("Next")
            if (player.hasPreviousMediaItem()) add("Previous")
        }.joinToString(",")
    }

    override fun action(service: String, action: SoapAction): Map<String, String> {
        val args = action.args
        if (sleeping && action.name in listOf("SetAVTransportURI", "Play")) {
            restoreScreen()
            if (!resumed) {
                runCatching {
                    startActivity(Intent(this, TvActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                }.onFailure { AppLog.record("TvExoScreen", "Wake activity failed: ${it.javaClass.simpleName}") }
            }
        }
        return when (action.name) {
            "SetAVTransportURI" -> {
                setCurrentTransportUri(args.getValue("CurrentURI"), args.getValue("CurrentURIMetaData"))
                emptyMap()
            }
            "SetNextAVTransportURI" -> {
                val next = args.getValue("NextURI")
                if (next.isNotEmpty()) Protocol.mediaUri(next)
                nextUri = next
                nextMetadata = if (next.isEmpty()) "" else args.getValue("NextURIMetaData")
                AppLog.record("TvExoCast", "SetNextAVTransportURI present=${next.isNotEmpty()} " +
                    "metadata=${nextMetadata.isNotBlank()}")
                emptyMap()
            }
            "Play" -> {
                if (args["Speed"] != "1") throw UpnpError(717, "Unsupported speed")
                if (uri.isEmpty()) throw UpnpError(701, "No media present")
                if (imageState in listOf("PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK")) {
                    if (imageState == "PAUSED_PLAYBACK") imageState = "PLAYING"
                    updateStatus()
                    return emptyMap()
                }
                if (player.playbackState == Player.STATE_ENDED && player.mediaItemCount > 0) {
                    endedUntil = 0L
                    player.seekToDefaultPosition(player.currentMediaItemIndex)
                    player.play()
                    updateStatus()
                } else if (player.playbackState == Player.STATE_IDLE) {
                    startPlayback()
                } else player.play()
                emptyMap()
            }
            "Pause" -> {
                if (imageState in listOf("PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK")) {
                    imageState = "PAUSED_PLAYBACK"
                    updateStatus()
                    return emptyMap()
                }
                if (loadingPlaylist) {
                    cancelPlaylist()
                    updateStatus()
                    return emptyMap()
                }
                if (state() in listOf("STOPPED", "NO_MEDIA_PRESENT"))
                    throw UpnpError(701, "Transition not available")
                player.pause()
                emptyMap()
            }
            "Stop" -> {
                stopPlayback()
                emptyMap()
            }
            "Seek" -> {
                if (args["Unit"] !in listOf("REL_TIME", "ABS_TIME") || !player.isCurrentMediaItemSeekable)
                    throw UpnpError(710, "Seek not available")
                val target = Protocol.seconds(args.getValue("Target"))
                if (duration() > 0 && target > duration()) throw UpnpError(711, "Illegal seek target")
                player.seekTo((target * 1000).toLong())
                emptyMap()
            }
            "Next", "Previous" -> {
                if (!skipTrack(action.name == "Next")) throw UpnpError(701, "Transition not available")
                emptyMap()
            }
            "GetTransportInfo" -> mapOf("CurrentTransportState" to state(),
                "CurrentTransportStatus" to transportStatus(), "CurrentSpeed" to "1")
            "GetPositionInfo" -> mapOf("Track" to if (uri.isEmpty()) "0" else (player.currentMediaItemIndex + 1).toString(),
                "TrackDuration" to Protocol.time(duration()), "TrackMetaData" to metadata,
                "TrackURI" to currentTrackUri(),
                "RelTime" to Protocol.time(position()), "AbsTime" to Protocol.time(position()),
                "RelCount" to "2147483647", "AbsCount" to "2147483647")
            "GetMediaInfo" -> mapOf("NrTracks" to if (uri.isEmpty()) "0" else player.mediaItemCount.coerceAtLeast(1).toString(),
                "MediaDuration" to Protocol.time(duration()), "CurrentURI" to uri,
                "CurrentURIMetaData" to metadata, "NextURI" to nextUri, "NextURIMetaData" to nextMetadata,
                "PlayMedium" to "NETWORK", "RecordMedium" to "NOT_IMPLEMENTED", "WriteStatus" to "NOT_IMPLEMENTED")
            "GetDeviceCapabilities" -> mapOf("PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED",
                "RecQualityModes" to "NOT_IMPLEMENTED")
            "GetTransportSettings" -> mapOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED")
            "GetCurrentTransportActions" -> mapOf("Actions" to transportActions())
            "GetVolume" -> mapOf("CurrentVolume" to volume.toString())
            "SetVolume" -> {
                val value = args["DesiredVolume"]?.toIntOrNull()
                if (value == null || value !in 0..100) throw UpnpError(402, "Invalid volume")
                volume = value
                applyVolume()
                emptyMap()
            }
            "GetMute" -> mapOf("CurrentMute" to if (muted) "1" else "0")
            "SetMute" -> {
                val value = args["DesiredMute"]
                if (value !in listOf("0", "1", "true", "false")) throw UpnpError(402, "Invalid mute")
                muted = value in listOf("1", "true")
                applyVolume()
                emptyMap()
            }
            "GetProtocolInfo" -> mapOf("Source" to "", "Sink" to SINK)
            "GetCurrentConnectionIDs" -> mapOf("ConnectionIDs" to "0")
            "GetCurrentConnectionInfo" -> {
                if (args["ConnectionID"] != "0") throw UpnpError(706, "Invalid connection reference")
                mapOf("RcsID" to "0", "AVTransportID" to "0", "ProtocolInfo" to "http-get:*:*:*",
                    "PeerConnectionManager" to "", "PeerConnectionID" to "-1", "Direction" to "Input", "Status" to "OK")
            }
            else -> throw UpnpError(401, "Invalid Action")
        }
    }

    override fun event(service: String): Map<String, String> {
        if (service == CM) return mapOf("SourceProtocolInfo" to "", "SinkProtocolInfo" to SINK,
            "CurrentConnectionIDs" to "0")
        val values = if (service == AV) mapOf("TransportState" to state(), "TransportStatus" to transportStatus(),
            "CurrentTrackURI" to currentTrackUri(),
            "AVTransportURI" to uri, "CurrentTrackMetaData" to metadata,
            "NextAVTransportURI" to nextUri, "NextAVTransportURIMetaData" to nextMetadata,
            "CurrentTrackDuration" to Protocol.time(duration()), "CurrentTransportActions" to
                transportActions())
        else mapOf("Volume" to volume.toString(),
            "Mute" to if (muted) "1" else "0")
        val namespace = if (service == AV) "AVT" else "RCS"
        return mapOf("LastChange" to "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/$namespace/\">" +
            "<InstanceID val=\"0\">" + values.entries.joinToString("") {
                "<${it.key} ${if (service == RC) "channel=\"Master\" " else ""}val=\"${xml(it.value)}\"/>"
            } + "</InstanceID></Event>")
    }
}
