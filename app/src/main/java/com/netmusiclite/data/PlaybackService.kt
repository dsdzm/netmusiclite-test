package com.netmusiclite.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import com.netmusiclite.ui.screens.player.FloatingLyrics
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.LruCache
import android.widget.RemoteViews
import androidx.media3.common.Player
import androidx.media3.ui.PlayerNotificationManager
import coil.Coil
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.netmusiclite.MainActivity
import com.netmusiclite.R
import com.netmusiclite.WmusicApp
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class PlaybackService : Service() {

    private var wearNotificationManager: PlayerNotificationManager? = null
    private var wearPlayer: Player? = null
    private var wearManagerCreating = false
    private var wearNotification: Notification? = null
    private var destroying = false

    // Small-screen Android watches without the system watch feature use RemoteViews.
    private val isWearOs: Boolean
        get() = packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH) ||
            (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) ==
            Configuration.UI_MODE_TYPE_WATCH

    private val legacyCompact: Boolean
        get() = !isWearOs && Build.VERSION.SDK_INT <= 28

    private val channelId: String
        get() = when {
            isWearOs -> CHANNEL_ID_WEAR
            legacyCompact || resources.configuration.smallestScreenWidthDp <= 240 -> CHANNEL_ID_WATCH
            else -> CHANNEL_ID
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        FloatingLyrics.service = this
        
        //   已经排了几百 ms 的队（转场/组合挤占主线程）。播放意图已成立就先补一次前台，
        //   onStartCommand 再按 action 收尾。
        if (PlayerEngine.playbackActive) enterForeground()
    }

    override fun onDestroy() {
        destroying = true
        wearNotificationManager?.setPlayer(null)
        wearNotificationManager = null
        wearPlayer = null
        wearNotification = null
        instance = null
        FloatingLyrics.service = null
        super.onDestroy()
    }

    

    override fun onTaskRemoved(rootIntent: Intent?) {
        CrashLogger.step("pb.onTaskRemoved active=${PlayerEngine.playbackActive}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        

        pendingStart = false
        
        //   startForeground 推到 action 分支之后，任何一次卡顿都直接踩 5s 窗口。
        var foregroundNow = false
        if (PlayerEngine.playbackActive) foregroundNow = enterForeground()
        when (intent?.action) {
            ACTION_PLAY -> PlayerEngine.playAction(PlaybackCommandSource.NOTIFICATION)
            ACTION_PAUSE -> PlayerEngine.pauseAction(PlaybackCommandSource.NOTIFICATION)
            ACTION_NEXT -> PlayerEngine.next()
            ACTION_PREV -> PlayerEngine.prev()
            ACTION_STOP -> {
                PlayerEngine.pauseAction(PlaybackCommandSource.NOTIFICATION)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // 包括 intent == null：不驱动任何播放动作
                android.util.Log.i(
                    "PlayDiag",
                    "service start no-op action=${intent?.action} active=${PlayerEngine.playbackActive}",
                )
            }
        }
        if (PlayerEngine.playbackActive) {
            if (!foregroundNow) enterForeground()
        } else {
            
            //   ensureStarted() 判定播放意图成立时才调 startForegroundService()，但意图可能在
            //   本回调执行前就翻转（用户立刻暂停 / 起播失败撤销 fgWanted / 队列被替换）——
            //   旧版这时直接 stopForeground+stopSelf，从未调用 startForeground()，系统在 5s 后
            //   抛 RemoteServiceException: "Context.startForegroundService() did not then call
            
            //   契约只对 startForegroundService 拉起的这次启动（本类走 ACTION_START）生效：
            //   先补一次 startForeground 满足契约，再立刻撤回（通知一闪即消，无残留）。
            if (intent?.action == ACTION_START) {
                enterForeground()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

     
    private fun enterForeground(): Boolean = runCatching {
        startForeground(NOTIF_ID, buildNotificationSafe())
        fgSeq = startSeq.get()
        if (isWearOs && PlayerEngine.playbackActive) ensureWearNotificationManager()
        true
    }.getOrElse { e ->
        CrashLogger.step("pb.fg failed: ${e.javaClass.simpleName}: ${e.message?.take(80)}")
        false
    }

    

    private fun buildNotificationSafe(): Notification {
        
        PlayerEngine.current?.let { song -> runCatching { ensureLargeIcon(song) } }
        if (isWearOs) wearNotification?.let { return it }
        return runCatching { buildNotification() }
            .getOrElse {
                CrashLogger.step("pb.notif fallback: ${it.javaClass.simpleName}")
                notificationBuilder()
                    .setSmallIcon(R.drawable.ic_notif_w)
                    .setContentTitle("正在播放")
                    .setOnlyAlertOnce(true)
                    .setOngoing(true)
                    .build()
            }
    }

    

    private fun ensureLargeIcon(song: Song, attempt: Int = 0) {
        if (iconCache.get(song.id) != null || iconLoadingFor == song.id) return
        val model = runCatching { songCoverModel(song) }.getOrNull()
        if (model == null) {
            
            //   这里做有限重试（1.5s × 3），封面落盘后把大图标补进同一条通知。
            if (attempt < 3 && PlayerEngine.current?.id == song.id) {
                mainHandler.postDelayed({
                    if (PlayerEngine.current?.id == song.id) ensureLargeIcon(song, attempt + 1)
                }, 1_500L)
            }
            return
        }
        iconLoadingFor = song.id
        val request = ImageRequest.Builder(this)
            .data(model)
            .size(ICON_PX)
            .allowHardware(false)
            .listener(object : ImageRequest.Listener {
                override fun onSuccess(request: ImageRequest, result: SuccessResult) {
                    if (iconLoadingFor == song.id) iconLoadingFor = 0L
                    val bmp = (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                        ?: return
                    iconCache.put(song.id, bmp)
                    refreshNotificationIfCurrent(song.id)
                }

                override fun onError(request: ImageRequest, result: ErrorResult) {
                    if (iconLoadingFor == song.id) iconLoadingFor = 0L
                }
            })
            .build()
        runCatching { Coil.imageLoader(this).enqueue(request) }
            .onFailure { if (iconLoadingFor == song.id) iconLoadingFor = 0L }
    }

     
    private fun refreshNotificationIfCurrent(songId: Long) {
        mainHandler.post {
            val s = instance ?: return@post
            if (PlayerEngine.current?.id != songId || !PlayerEngine.playbackActive) return@post
            runCatching { s.refreshNotification() }
        }
    }

    @Suppress("DEPRECATION")
    private fun notificationBuilder(): Notification.Builder {
        if (Build.VERSION.SDK_INT < 26) {
            return Notification.Builder(this).setPriority(
                if (legacyCompact) Notification.PRIORITY_DEFAULT else Notification.PRIORITY_LOW,
            )
        }
        ensureChannel()
        return Notification.Builder(this, channelId)
    }

    @androidx.annotation.RequiresApi(26)
    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId, getString(R.string.notif_channel_playing),
                    if (channelId == CHANNEL_ID) NotificationManager.IMPORTANCE_LOW
                    else NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = getString(R.string.notif_channel_playing_desc)
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                },
            )
        }
    }

    private fun buildNotification(): Notification {
        val song = PlayerEngine.current
        val playing = PlayerEngine.isPlaying
        val m3e = AppearancePrefs.isM3e
        val previousIcon = if (m3e) R.drawable.ic_m3e_notif_prev else R.drawable.ic_notif_prev
        val playIcon = if (m3e) R.drawable.ic_m3e_notif_play else R.drawable.ic_notif_play
        val pauseIcon = if (m3e) R.drawable.ic_m3e_notif_pause else R.drawable.ic_notif_pause
        val nextIcon = if (m3e) R.drawable.ic_m3e_notif_next else R.drawable.ic_notif_next
        val contentPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                
                .putExtra(EXTRA_OPEN_PLAYER, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun cmd(action: String): PendingIntent = PendingIntent.getService(
            this, action.hashCode(),
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = notificationBuilder()
            .setSmallIcon(R.drawable.ic_notif_w)
            .setContentTitle(song?.title ?: "NetMusicLite")
            .setContentText(song?.artist ?: "")
            .setContentIntent(contentPi)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(!legacyCompact)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, previousIcon), "上一首", cmd(ACTION_PREV)).build())
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(
                    this, if (playing) pauseIcon else playIcon),
                if (playing) "暂停" else "播放",
                cmd(if (playing) ACTION_PAUSE else ACTION_PLAY),
            ).build())
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, nextIcon), "下一首", cmd(ACTION_NEXT)).build())
        song?.let { s -> iconCache.get(s.id)?.let { bmp -> builder.setLargeIcon(bmp) } }
        if (legacyCompact) {
            val views = RemoteViews(packageName, R.layout.notification_media_compact)
            views.setTextViewText(R.id.notif_title, song?.title ?: "NetMusicLite")
            views.setTextViewText(R.id.notif_artist,
                listOfNotNull(song?.artist?.takeIf { it.isNotBlank() },
                    song?.album?.takeIf { it.isNotBlank() }).joinToString(" · "))
            val artwork = song?.let { iconCache.get(it.id) }
            if (artwork != null) views.setImageViewBitmap(R.id.notif_cover, artwork)
            else views.setImageViewResource(R.id.notif_cover, R.mipmap.ic_launcher)
            views.setImageViewResource(R.id.notif_prev, previousIcon)
            views.setImageViewResource(R.id.notif_toggle, if (playing) pauseIcon else playIcon)
            views.setImageViewResource(R.id.notif_next, nextIcon)
            views.setOnClickPendingIntent(R.id.notif_root, contentPi)
            views.setOnClickPendingIntent(R.id.notif_prev, cmd(ACTION_PREV))
            views.setOnClickPendingIntent(R.id.notif_toggle, cmd(if (playing) ACTION_PAUSE else ACTION_PLAY))
            views.setOnClickPendingIntent(R.id.notif_next, cmd(ACTION_NEXT))
            views.setOnClickPendingIntent(R.id.notif_close, cmd(ACTION_STOP))
            builder.setCustomContentView(views).setCustomBigContentView(views)
        } else PlayerEngine.mediaSessionToken?.let { token ->
            builder.setStyle(
                Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1, 2),
            )
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun refreshNotification() {
        // Preserve the synchronous foreground acknowledgement before Media3 posts asynchronously.
        enterForeground()
        if (isWearOs) wearNotificationManager?.invalidate()
    }

    private fun contentPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java)
            .putExtra(EXTRA_OPEN_PLAYER, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun ensureWearNotificationManager() {
        if (!isWearOs || destroying || wearNotificationManager != null || wearManagerCreating) return
        wearManagerCreating = true
        try {
            if (Build.VERSION.SDK_INT >= 26) ensureChannel()
            val player = PlayerEngine.sessionPlayerOrNull(this) ?: return
            val m3e = AppearancePrefs.isM3e
            val manager = PlayerNotificationManager.Builder(this, NOTIF_ID, CHANNEL_ID_WEAR)
                .setMediaDescriptionAdapter(object : PlayerNotificationManager.MediaDescriptionAdapter {
                    override fun getCurrentContentTitle(player: Player): CharSequence =
                        PlayerEngine.current?.title ?: "NetMusicLite"

                    override fun createCurrentContentIntent(player: Player): PendingIntent =
                        contentPendingIntent()

                    override fun getCurrentContentText(player: Player): CharSequence? =
                        PlayerEngine.current?.artist

                    override fun getCurrentSubText(player: Player): CharSequence? =
                        PlayerEngine.current?.album

                    override fun getCurrentLargeIcon(
                        player: Player,
                        callback: PlayerNotificationManager.BitmapCallback,
                    ): Bitmap? {
                        val song = PlayerEngine.current ?: return null
                        // Coil completion invalidates this same manager; no second artwork pipeline.
                        ensureLargeIcon(song)
                        return iconCache.get(song.id)
                    }
                })
                .setChannelNameResourceId(R.string.notif_channel_playing)
                .setChannelDescriptionResourceId(R.string.notif_channel_playing_desc)
                .setChannelImportance(NotificationManager.IMPORTANCE_DEFAULT)
                .setSmallIconResourceId(R.drawable.ic_notif_w)
                .setPlayActionIconResourceId(if (m3e) R.drawable.ic_m3e_notif_play else R.drawable.ic_notif_play)
                .setPauseActionIconResourceId(if (m3e) R.drawable.ic_m3e_notif_pause else R.drawable.ic_notif_pause)
                .setPreviousActionIconResourceId(if (m3e) R.drawable.ic_m3e_notif_prev else R.drawable.ic_notif_prev)
                .setNextActionIconResourceId(if (m3e) R.drawable.ic_m3e_notif_next else R.drawable.ic_notif_next)
                .setNotificationListener(object : PlayerNotificationManager.NotificationListener {
                    override fun onNotificationPosted(
                        notificationId: Int, notification: Notification, ongoing: Boolean,
                    ) {
                        mainHandler.post {
                            if (destroying || instance !== this@PlaybackService || !PlayerEngine.playbackActive) {
                                return@post
                            }
                            wearNotification = notification
                            runCatching { startForeground(NOTIF_ID, notification) }
                        }
                    }

                    override fun onNotificationCancelled(notificationId: Int, dismissedByUser: Boolean) {
                        // A temporary empty ExoPlayer item during queue loading is not a user stop.
                        if (!dismissedByUser) return
                        mainHandler.post {
                            if (destroying || instance !== this@PlaybackService) return@post
                            PlayerEngine.pauseAction(PlaybackCommandSource.NOTIFICATION)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                })
                .build()
            manager.setUsePreviousAction(true)
            manager.setUseNextAction(true)
            manager.setUsePlayPauseActions(true)
            manager.setUseStopAction(false)
            manager.setUseRewindAction(false)
            manager.setUseFastForwardAction(false)
            manager.setUsePreviousActionInCompactView(true)
            manager.setUseNextActionInCompactView(true)
            // Reuse the existing platform session; never create a notification-only session.
            PlayerEngine.mediaSessionToken?.let { manager.setMediaSessionToken(it) }
            val wrapped = EnginePlayer(player, PlaybackCommandSource.NOTIFICATION)
            wearPlayer = wrapped
            wearNotificationManager = manager
            manager.setPlayer(wrapped)
        } finally {
            wearManagerCreating = false
        }
    }

    companion object {
        private const val CHANNEL_ID = "playback"
        private const val CHANNEL_ID_WATCH = "playback_watch"
        private const val CHANNEL_ID_WEAR = "playback_wear"
        private const val NOTIF_ID = 42
        const val ACTION_START = "com.netmusiclite.playback.START"
        const val ACTION_REARM = "com.netmusiclite.playback.REARM"
        const val ACTION_PLAY = "com.netmusiclite.playback.PLAY"
        const val ACTION_PAUSE = "com.netmusiclite.playback.PAUSE"
        const val ACTION_NEXT = "com.netmusiclite.playback.NEXT"
        const val ACTION_PREV = "com.netmusiclite.playback.PREV"
        const val ACTION_STOP = "com.netmusiclite.playback.STOP"

         
        const val EXTRA_OPEN_PLAYER = "com.netmusiclite.extra.OPEN_PLAYER"

        private const val ICON_PX = 128
        private val iconCache = LruCache<Long, Bitmap>(3)
        @Volatile
        private var iconLoadingFor = 0L

         
        @Volatile
        private var instance: PlaybackService? = null

         
        @Volatile
        private var pendingStart = false

         
        private val startSeq = AtomicLong(0L)
        @Volatile
        private var fgSeq = 0L

        private const val FG_GUARD_MS = 3_800L

        private val guardExec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "pb-fg-guard").apply { isDaemon = true }
        }
        private var guardTask: ScheduledFuture<*>? = null
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        

        fun ensureStarted(ctx: Context) {
            instance?.let { s ->
                if (PlayerEngine.playbackActive) {
                    runCatching { s.refreshNotification() }
                        .onFailure {
                            CrashLogger.step("pb.fg direct failed: ${it.javaClass.simpleName}")
                        }
                    fgSeq = startSeq.get()
                }
                return
            }
            val intent = Intent(ctx, PlaybackService::class.java).setAction(ACTION_START)
            val seq = startSeq.incrementAndGet()
            pendingStart = true
            // 前台可见：startService 没有 5s 契约 —— 主线程再堵，服务晚起也只会晚一点，
            // 不会把整个进程带走（本次崩溃就是被这份契约杀的）。
            if (Build.VERSION.SDK_INT < 26 || WmusicApp.isForeground) {
                val started = runCatching { ctx.startService(intent) }.getOrNull()
                if (started != null) {
                    CrashLogger.step("pb.start svc seq=$seq")
                    return
                }
            }
            if (Build.VERSION.SDK_INT < 26) {
                pendingStart = false
                CrashLogger.step("pb.start svc unavailable")
                return
            }
            // 后台路径：系统只认 startForegroundService，契约无法回避，改用守护线程兜底。
            runCatching { ctx.startForegroundService(intent) }
                .onFailure {
                    pendingStart = false
                    CrashLogger.step("pb.start fgs rejected: ${it.javaClass.simpleName}")
                    return
                }
            CrashLogger.step("pb.start fgs seq=$seq")
            armFgGuard(ctx, seq)
        }

        

        private fun armFgGuard(ctx: Context, seq: Long) {
            guardTask?.cancel(false)
            guardTask = runCatching {
                guardExec.schedule({
                    if (fgSeq < seq) {
                        pendingStart = false
                        CrashLogger.step("pb.fg guard cancel seq=$seq")
                        runCatching { ctx.stopService(Intent(ctx, PlaybackService::class.java)) }
                        mainHandler.postDelayed({
                            if (WmusicApp.isForeground) {
                                runCatching {
                                    ctx.startService(
                                        Intent(ctx, PlaybackService::class.java).setAction(ACTION_REARM),
                                    )
                                }
                            }
                        }, 1_500L)
                    }
                }, FG_GUARD_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }

         
        fun stop(ctx: Context) {
            if (instance == null && !pendingStart) return
            pendingStart = false
            CrashLogger.step("pb.stop")
            runCatching { ctx.stopService(Intent(ctx, PlaybackService::class.java)) }
        }
    }
}
