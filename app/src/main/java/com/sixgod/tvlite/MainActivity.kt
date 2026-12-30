package com.sixgod.tvlite

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var hubClient: HubClient
    private lateinit var playerView: PlayerView
    private lateinit var drawerOverlay: View
    private lateinit var rvGroups: RecyclerView
    private lateinit var rvChannels: RecyclerView
    private lateinit var tvDrawerSummary: TextView
    private lateinit var btnDrawerRefresh: Button
    private lateinit var btnDrawerSettings: Button
    private lateinit var osdPanel: View
    private lateinit var tvOsdNumber: TextView
    private lateinit var tvOsdName: TextView
    private lateinit var tvOsdMeta: TextView
    private lateinit var tvCenterStatus: TextView

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter

    private var player: ExoPlayer? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var allChannels: List<TvChannel> = emptyList()
    private var allGroups: List<String> = listOf("全部")
    private var selectedGroup: String = "全部"
    private var currentChannel: TvChannel? = null
    private var currentLineIndex: Int = 0
    private var currentForceHls: Boolean = true
    private var triedAltFormat: Boolean = false
    private var retryAttemptsForChannel: Int = 0
    private var lastBackPressMs: Long = 0L

    private val hideOsdTask = Runnable { osdPanel.visibility = View.GONE }
    private val retryPlayTask = Runnable {
        val ch = currentChannel ?: return@Runnable
        playChannel(ch, currentLineIndex, showOsd = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        enterImmersiveFullscreen()

        hubClient = HubClient(this)
        bindViews()
        setupLists()
        initPlayer()
        loadInitialChannels()
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        drawerOverlay = findViewById(R.id.drawerOverlay)
        rvGroups = findViewById(R.id.rvGroups)
        rvChannels = findViewById(R.id.rvChannels)
        tvDrawerSummary = findViewById(R.id.tvDrawerSummary)
        btnDrawerRefresh = findViewById(R.id.btnDrawerRefresh)
        btnDrawerSettings = findViewById(R.id.btnDrawerSettings)
        osdPanel = findViewById(R.id.osdPanel)
        tvOsdNumber = findViewById(R.id.tvOsdNumber)
        tvOsdName = findViewById(R.id.tvOsdName)
        tvOsdMeta = findViewById(R.id.tvOsdMeta)
        tvCenterStatus = findViewById(R.id.tvCenterStatus)

        btnDrawerRefresh.setOnClickListener {
            showToast("正在从 N1 同步最新活频道...")
            fetchRemoteChannels(autoPlayIfEmpty = currentChannel == null)
        }
        btnDrawerSettings.setOnClickListener {
            closeDrawer()
            showSettingsDialog()
        }
        playerView.setOnClickListener {
            if (isDrawerOpen()) closeDrawer() else openDrawer()
        }
    }

    private fun setupLists() {
        groupAdapter = GroupAdapter(
            onSelectGroup = { grp ->
                selectedGroup = grp
                refreshDisplayedChannels()
            },
            onMoveRight = {
                rvChannels.requestFocus()
            }
        )
        channelAdapter = ChannelAdapter(
            onPlay = { ch ->
                closeDrawer()
                playChannel(ch, lineIndex = 0, showOsd = true)
            },
            onMoveLeft = {
                rvGroups.requestFocus()
            }
        )

        rvGroups.layoutManager = LinearLayoutManager(this)
        rvGroups.adapter = groupAdapter

        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = channelAdapter
    }

    @OptIn(UnstableApi::class)
    private fun initPlayer() {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("SixGodTVLite/1.0")
            .setConnectTimeoutMs(6000)
            .setReadTimeoutMs(10000)
            .setAllowCrossProtocolRedirects(true)

        // Low-memory, fast-zapping buffer tuning tailored for 1GB RAM Android TV boxes
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                4_000,   // minBufferMs
                15_000,  // maxBufferMs
                1_200,   // bufferForPlaybackMs (fast start)
                2_000    // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (currentChannel != null) {
                            tvCenterStatus.text = "缓冲中..."
                            tvCenterStatus.visibility = View.VISIBLE
                        }
                    }
                    Player.STATE_READY -> {
                        tvCenterStatus.visibility = View.GONE
                        retryAttemptsForChannel = 0
                    }
                    Player.STATE_ENDED -> {
                        handlePlaybackFailure("直播流已结束，尝试重连...")
                    }
                    else -> Unit
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val ch = currentChannel ?: return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    updateOsdMeta(ch, "${videoSize.width}×${videoSize.height}")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val ch = currentChannel
                // Auto fallback between HLS and Progressive when upstream stream type mismatches
                val isFormatError = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                if (ch != null && !triedAltFormat && isFormatError) {
                    triedAltFormat = true
                    currentForceHls = !currentForceHls
                    playChannel(ch, currentLineIndex, showOsd = false, forceHlsOverride = currentForceHls)
                    return
                }
                handlePlaybackFailure("线路异常 (${error.errorCodeName})")
            }
        })

        player = exo
        playerView.player = exo
        applyResizeMode(hubClient.getResizeMode())
    }

    private fun loadInitialChannels() {
        val cached = hubClient.loadCachedChannels()
        if (cached != null && cached.channels.isNotEmpty()) {
            applyChannelPayload(cached, autoPlay = true)
            fetchRemoteChannels(autoPlayIfEmpty = false)
        } else {
            tvCenterStatus.text = "正在连接网关 ${hubClient.getHubUrl()} ..."
            tvCenterStatus.visibility = View.VISIBLE
            fetchRemoteChannels(autoPlayIfEmpty = true)
        }
    }

    private fun fetchRemoteChannels(autoPlayIfEmpty: Boolean) {
        ioExecutor.execute {
            val res = hubClient.fetchChannels()
            mainHandler.post {
                res.onSuccess { payload ->
                    if (payload.channels.isNotEmpty()) {
                        applyChannelPayload(payload, autoPlay = autoPlayIfEmpty)
                    } else if (payload.refreshing) {
                        tvCenterStatus.text = "N1 正在首次测活频道（约 30 秒），请稍候..."
                        tvCenterStatus.visibility = View.VISIBLE
                        mainHandler.postDelayed({ fetchRemoteChannels(autoPlayIfEmpty) }, 5000)
                    } else {
                        tvCenterStatus.text = "网关暂无可用频道，请按菜单键检查设置"
                        tvCenterStatus.visibility = View.VISIBLE
                    }
                }.onFailure { err ->
                    if (allChannels.isEmpty()) {
                        tvCenterStatus.text = "无法连接网关 ${hubClient.getHubUrl()}\n按菜单键可修改地址\n(${err.message})"
                        tvCenterStatus.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun applyChannelPayload(payload: ChannelPayload, autoPlay: Boolean) {
        allChannels = payload.channels
        allGroups = listOf("全部") + payload.groups
        if (selectedGroup !in allGroups) {
            selectedGroup = "全部"
        }
        tvDrawerSummary.text = "已验活 ${allChannels.size} 台 · ${hubClient.getHubUrl()}"
        groupAdapter.submit(allGroups, selectedGroup)
        refreshDisplayedChannels()

        if (autoPlay && allChannels.isNotEmpty()) {
            val lastId = hubClient.getLastChannelId()
            val target = allChannels.firstOrNull { it.id == lastId } ?: allChannels.first()
            playChannel(target, lineIndex = 0, showOsd = true)
        }
    }

    private fun refreshDisplayedChannels() {
        val list = if (selectedGroup == "全部") {
            allChannels
        } else {
            allChannels.filter { it.group == selectedGroup }
        }
        channelAdapter.submit(list, currentChannel?.id.orEmpty())
    }

    private fun playChannel(
        channel: TvChannel,
        lineIndex: Int,
        showOsd: Boolean,
        forceHlsOverride: Boolean? = null
    ) {
        mainHandler.removeCallbacks(retryPlayTask)
        val safeLine = if (channel.lineCount > 0) lineIndex % channel.lineCount else 0
        currentChannel = channel
        currentLineIndex = safeLine
        if (forceHlsOverride == null) {
            triedAltFormat = false
            currentForceHls = channel.format == "hls" ||
                channel.playUrl.contains(".m3u8", ignoreCase = true) ||
                channel.format == "auto"
        } else {
            currentForceHls = forceHlsOverride
        }
        hubClient.setLastChannelId(channel.id)
        channelAdapter.setPlayingId(channel.id)

        val streamUrl = if (safeLine == 0) {
            channel.playUrl
        } else {
            val sep = if (channel.playUrl.contains("?")) "&" else "?"
            "${channel.playUrl}${sep}line=$safeLine"
        }

        val itemBuilder = MediaItem.Builder().setUri(streamUrl)
        if (currentForceHls) {
            itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }

        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(itemBuilder.build())
        exo.prepare()
        exo.playWhenReady = true

        if (showOsd) {
            showOsdForChannel(channel)
        }
    }

    private fun handlePlaybackFailure(reason: String) {
        val ch = currentChannel ?: return
        retryAttemptsForChannel++
        if (retryAttemptsForChannel <= ch.lineCount.coerceAtLeast(2)) {
            val nextLine = (currentLineIndex + 1) % ch.lineCount.coerceAtLeast(1)
            currentLineIndex = nextLine
            tvCenterStatus.text = "$reason，正在切换线路 ${nextLine + 1}/${ch.lineCount}..."
            tvCenterStatus.visibility = View.VISIBLE
            mainHandler.removeCallbacks(retryPlayTask)
            mainHandler.postDelayed(retryPlayTask, 1500)
        } else {
            tvCenterStatus.text = "当前频道暂时无法播放，按上下键换台"
            tvCenterStatus.visibility = View.VISIBLE
        }
    }

    private fun zapChannel(delta: Int) {
        if (allChannels.isEmpty()) return
        val curIdx = currentChannel?.let { c -> allChannels.indexOfFirst { it.id == c.id } } ?: -1
        val nextIdx = if (curIdx < 0) 0 else (curIdx + delta + allChannels.size) % allChannels.size
        retryAttemptsForChannel = 0
        playChannel(allChannels[nextIdx], lineIndex = 0, showOsd = true)
    }

    private fun switchLine() {
        val ch = currentChannel ?: return
        if (ch.lineCount <= 1) {
            showToast("当前频道仅 1 条线路")
            return
        }
        val nextLine = (currentLineIndex + 1) % ch.lineCount
        retryAttemptsForChannel = 0
        playChannel(ch, lineIndex = nextLine, showOsd = true)
    }

    private fun showOsdForChannel(ch: TvChannel) {
        tvOsdNumber.text = String.format("%02d", ch.number)
        tvOsdName.text = ch.name
        updateOsdMeta(ch, null)
        osdPanel.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideOsdTask)
        mainHandler.postDelayed(hideOsdTask, 3500)
    }

    private fun updateOsdMeta(ch: TvChannel, resolution: String?) {
        val parts = mutableListOf(ch.group, "线路 ${currentLineIndex + 1}/${ch.lineCount}")
        if (ch.latencyMs > 0) parts.add("${ch.latencyMs}ms")
        if (!resolution.isNullOrEmpty()) parts.add(resolution)
        tvOsdMeta.text = parts.joinToString(" · ")
    }

    private fun isDrawerOpen(): Boolean = drawerOverlay.visibility == View.VISIBLE

    private fun openDrawer() {
        drawerOverlay.visibility = View.VISIBLE
        osdPanel.visibility = View.GONE
        refreshDisplayedChannels()
        val idx = currentChannel?.let { channelAdapter.indexOfChannel(it.id) } ?: -1
        if (idx >= 0) {
            rvChannels.scrollToPosition(idx)
            rvChannels.post {
                rvChannels.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                    ?: rvChannels.requestFocus()
            }
        } else {
            rvChannels.post { rvChannels.requestFocus() }
        }
    }

    private fun closeDrawer() {
        drawerOverlay.visibility = View.GONE
    }

    @OptIn(UnstableApi::class)
    private fun applyResizeMode(mode: Int) {
        val safeMode = mode % 3
        hubClient.setResizeMode(safeMode)
        playerView.resizeMode = when (safeMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun resizeModeLabel(mode: Int): String = when (mode % 3) {
        1 -> "铺满（等比裁切）"
        2 -> "拉伸（占满全屏）"
        else -> "适应（原比例）"
    }

    private fun showSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }

        val tvStatus = TextView(this).apply {
            text = "正在查询 N1 网关状态..."
            textSize = 14f
        }
        val etUrl = EditText(this).apply {
            setText(hubClient.getHubUrl())
            hint = HubClient.DEFAULT_HUB_URL
            setSingleLine(true)
        }
        val btnRatio = Button(this).apply {
            text = "画面比例：${resizeModeLabel(hubClient.getResizeMode())}（点击切换）"
            setOnClickListener {
                val next = (hubClient.getResizeMode() + 1) % 3
                applyResizeMode(next)
                text = "画面比例：${resizeModeLabel(next)}（点击切换）"
            }
        }
        val btnHubRefresh = Button(this).apply {
            text = "通知 N1 立即重新抓取并测活"
            setOnClickListener {
                ioExecutor.execute {
                    val r = hubClient.triggerHubRefresh()
                    mainHandler.post {
                        r.onSuccess { started ->
                            showToast(if (started) "N1 已开始后台测活，约 30 秒后刷新台表" else "N1 正在测活中")
                        }.onFailure {
                            showToast("请求 N1 失败：${it.message}")
                        }
                    }
                }
            }
        }

        container.addView(tvStatus)
        container.addView(etUrl)
        container.addView(btnRatio)
        container.addView(btnHubRefresh)

        ioExecutor.execute {
            val h = hubClient.fetchHealth()
            mainHandler.post {
                h.onSuccess { info ->
                    val stateTxt = if (info.refreshing) "后台测活中" else "在线正常"
                    tvStatus.text = "网关 v${info.version} · $stateTxt · 活频道 ${info.aliveChannels} 台 / ${info.aliveLines} 线"
                }.onFailure {
                    tvStatus.text = "网关离线或地址不可达 (${it.message})"
                }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("SixGod TV Lite · 网关设置")
            .setView(container)
            .setPositiveButton("保存并同步") { _, _ ->
                hubClient.setHubUrl(etUrl.text.toString())
                fetchRemoteChannels(autoPlayIfEmpty = true)
                showToast("已保存网关：${hubClient.getHubUrl()}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isDrawerOpen()) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE) {
                closeDrawer()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                closeDrawer()
                showSettingsDialog()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                zapChannel(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                zapChannel(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                openDrawer()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                switchLine()
                true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                showSettingsDialog()
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2500) {
                    finish()
                } else {
                    lastBackPressMs = now
                    showToast("再按一次返回键退出电视")
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun enterImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun showToast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
        player?.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        player?.playWhenReady = false
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
