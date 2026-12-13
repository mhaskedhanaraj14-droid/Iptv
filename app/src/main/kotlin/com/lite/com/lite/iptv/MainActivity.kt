package com.lite.iptv

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

@UnstableApi
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val hideBadge = Runnable { badge.visibility = View.GONE }

    private lateinit var prefs: SharedPreferences
    private lateinit var playerView: PlayerView
    private lateinit var drawer: View
    private lateinit var loadButton: Button
    private lateinit var list: RecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: ChannelAdapter
    private lateinit var badge: TextView

    private var player: ExoPlayer? = null
    private var dialog: AlertDialog? = null
    private var server: LocalWebServer? = null
    private var toast: Toast? = null

    private var channels: List<Channel> = emptyList()
    private var current = 0
    private var cursor = 0
    private var armedKey = KeyEvent.KEYCODE_UNKNOWN
    private var lastBackAt = 0L
    private var loadGeneration = 0
    private var hlsRetried = false

    private val drawerOpen: Boolean
        get() = drawer.visibility == View.VISIBLE

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            recover(error)
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                showToast(R.string.unsupported_video)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("iptv", Context.MODE_PRIVATE)
        playerView = findViewById(R.id.player_view)
        drawer = findViewById(R.id.drawer)
        loadButton = findViewById(R.id.load_button)
        list = findViewById(R.id.channel_list)
        badge = findViewById(R.id.osd_badge)

        adapter = ChannelAdapter({ cursor = it }, { select(it) })
        layoutManager = LinearLayoutManager(this)
        list.layoutManager = layoutManager
        list.adapter = adapter
        list.itemAnimator = null
        list.setHasFixedSize(true)

        loadButton.setOnClickListener { showUrlDialog() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                OnBackInvokedCallback { handleBack() }
            )
        }

        loadButton.requestFocus()
        prefs.getString(KEY_URL, null)?.let { loadPlaylist(it) }
    }

    override fun onStart() {
        super.onStart()
        if (player == null) {
            player = buildPlayer()
            playerView.player = player
            if (channels.isNotEmpty()) play(current)
        }
    }

    override fun onStop() {
        server?.stop()
        dialog?.dismiss()
        releasePlayer()
        super.onStop()
    }

    override fun onDestroy() {
        server?.stop()
        releasePlayer()
        handler.removeCallbacksAndMessages(null)
        executor.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        when (code) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (first) {
                    armedKey = code
                } else if (event.action == KeyEvent.ACTION_UP && armedKey == code) {
                    armedKey = KeyEvent.KEYCODE_UNKNOWN
                    if (!event.isCanceled) {
                        if (code == KeyEvent.KEYCODE_BACK) handleBack() else handleSelect()
                    }
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> if (down) {
                if (drawerOpen) moveCursor(-1) else if (first) zap(-1)
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                if (drawerOpen) moveCursor(1) else if (first) zap(1)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (first && !drawerOpen) openDrawer()
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (first && drawerOpen) closeDrawer()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun handleBack() {
        if (!drawerOpen) {
            lastBackAt = 0L
            openDrawer()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lastBackAt != 0L && now - lastBackAt < EXIT_WINDOW_MS) {
            toast?.cancel()
            finish()
        } else {
            lastBackAt = now
            showToast(R.string.exit_confirm)
        }
    }

    private fun handleSelect() {
        when {
            !drawerOpen -> openDrawer()
            loadButton.isFocused -> showUrlDialog()
            cursor in channels.indices -> select(cursor)
        }
    }

    private fun select(position: Int) {
        if (position != current || player?.playbackState == Player.STATE_IDLE) play(position)
        closeDrawer()
    }

    private fun openDrawer() {
        drawer.visibility = View.VISIBLE
        if (channels.isEmpty()) {
            loadButton.requestFocus()
            return
        }
        cursor = current
        layoutManager.scrollToPositionWithOffset(current, list.height / 3)
        val target = current
        list.post { if (drawerOpen) layoutManager.findViewByPosition(target)?.requestFocus() }
    }

    private fun closeDrawer() {
        lastBackAt = 0L
        drawer.visibility = View.GONE
    }

    private fun moveCursor(delta: Int) {
        if (loadButton.isFocused) {
            if (delta > 0 && channels.isNotEmpty()) focusRow(cursor.coerceIn(channels.indices))
            return
        }
        if (channels.isEmpty() || (delta < 0 && cursor == 0)) {
            loadButton.requestFocus()
            return
        }
        focusRow((cursor + delta).coerceIn(channels.indices))
    }

    private fun focusRow(position: Int) {
        cursor = position
        val row = layoutManager.findViewByPosition(position)
        if (row != null) {
            row.requestFocus()
            return
        }
        layoutManager.scrollToPosition(position)
        list.post { if (drawerOpen) layoutManager.findViewByPosition(position)?.requestFocus() }
    }

    private fun zap(delta: Int) {
        if (channels.isEmpty()) return
        play((current + delta + channels.size) % channels.size)
    }

    private fun play(position: Int) {
        current = position
        adapter.setPlaying(position)
        prefs.edit().putInt(KEY_INDEX, position).apply()
        showBadge()
        val exo = player ?: return
        hlsRetried = false
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(MediaItem.fromUri(channels[position].url))
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun showBadge() {
        badge.text = "${current + 1}. ${channels[current].name}"
        badge.visibility = View.VISIBLE
        handler.removeCallbacks(hideBadge)
        handler.postDelayed(hideBadge, BADGE_MS)
    }

    private fun buildPlayer(): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(5000, 15000, 1500, 3000)
            .setTargetBufferBytes(8 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val trackSelector = DefaultTrackSelector(this)
        trackSelector.setParameters(
            trackSelector.buildUponParameters()
                .setMaxVideoSize(1920, 1080)
                .setExceedVideoConstraintsIfNecessary(false)
                .build()
        )

        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(M3uParser.USER_AGENT)
            .setConnectTimeoutMs(10000)
            .setReadTimeoutMs(10000)
            .setAllowCrossProtocolRedirects(true)
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
        exo.addListener(playerListener)
        return exo
    }

    private fun recover(error: PlaybackException) {
        val exo = player ?: return
        when {
            error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                exo.seekToDefaultPosition()
                exo.prepare()
            }
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED &&
                !hlsRetried && current in channels.indices -> {
                hlsRetried = true
                val item = MediaItem.Builder()
                    .setUri(channels[current].url)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                exo.setMediaItem(item)
                exo.prepare()
            }
            else -> {
                exo.stop()
                exo.clearMediaItems()
                showToast(R.string.stream_offline)
            }
        }
    }

    private fun releasePlayer() {
        val exo = player ?: return
        player = null
        playerView.player = null
        exo.removeListener(playerListener)
        exo.stop()
        exo.clearMediaItems()
        exo.release()
    }

    private fun showUrlDialog() {
        if (dialog?.isShowing == true) return
        val builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
        val context = builder.context
        val padding = (20 * resources.displayMetrics.density).toInt()

        val input = EditText(context).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setHint(R.string.url_hint)
            setText(prefs.getString(KEY_URL, SAMPLE_URL))
            setSelection(text.length)
        }
        val phoneHint = TextView(context)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(input)
            addView(phoneHint)
        }

        val alert = builder
            .setTitle(R.string.load_url)
            .setView(content)
            .setPositiveButton(R.string.load) { _, _ -> loadPlaylist(input.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                alert.dismiss()
                loadPlaylist(input.text.toString())
                true
            } else {
                false
            }
        }

        val web = LocalWebServer(
            onReady = { port ->
                val address = LocalWebServer.localIpv4()
                handler.post {
                    phoneHint.text = if (address != null) {
                        getString(R.string.phone_hint, address, port)
                    } else {
                        getString(R.string.no_network)
                    }
                }
            },
            onSubmit = { url ->
                handler.post {
                    if (alert.isShowing) {
                        input.setText(url)
                        alert.dismiss()
                        loadPlaylist(url)
                    }
                }
            }
        )

        alert.setOnDismissListener {
            web.stop()
            if (dialog === alert) {
                dialog = null
                server = null
            }
        }

        dialog = alert
        server = web
        alert.show()
        web.start()
    }

    private fun loadPlaylist(raw: String) {
        val address = M3uParser.normalizeUrl(raw)
        if (address == null) {
            showToast(R.string.load_failed)
            return
        }
        val generation = ++loadGeneration
        showToast(R.string.loading)
        executor.execute {
            val result = runCatching { M3uParser.fetch(address) }
            handler.post {
                if (isDestroyed || generation != loadGeneration) return@post
                val loaded = result.getOrNull()
                when {
                    loaded == null -> showToast(R.string.load_failed)
                    loaded.isEmpty() -> showToast(R.string.no_channels)
                    else -> showChannels(address, loaded)
                }
            }
        }
    }

    private fun showChannels(address: String, loaded: List<Channel>) {
        val saved = if (prefs.getString(KEY_URL, null) == address) prefs.getInt(KEY_INDEX, 0) else 0
        prefs.edit().putString(KEY_URL, address).apply()
        channels = loaded
        current = saved.coerceIn(loaded.indices)
        adapter.submit(loaded, current)
        play(current)
        openDrawer()
    }

    private fun showToast(message: Int) {
        toast?.cancel()
        toast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private companion object {
        const val KEY_URL = "url"
        const val KEY_INDEX = "index"
        const val SAMPLE_URL = "https://iptv-org.github.io/iptv/categories/news.m3u"
        const val BADGE_MS = 3000L
        const val EXIT_WINDOW_MS = 2000L
    }
}
