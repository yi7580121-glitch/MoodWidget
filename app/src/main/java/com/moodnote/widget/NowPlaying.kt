package com.moodnote.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 系统媒体控制（锁屏 / 通知栏 / 下拉控制中心）。
 *
 * 生命周期：
 *   1. Activity onCreate() 调 activate() —— MediaSession 立刻创建并 setActive(true)，
 *      同时写入一个 STATE_NONE 的 PlaybackState，让系统把这个 App 注册成媒体应用。
 *   2. 网页每次播放 / 暂停 / 切歌 / 拖动进度，都会通过 AndroidBridge.updateNowPlaying(...)
 *      把歌名、时长、播放状态传进来，这里同步刷新 MediaMetadata、PlaybackState 与通知。
 *   3. 用户在锁屏 / 通知栏点按钮，走 MediaSession.Callback 或 MediaActionReceiver，
 *      再回调网页的 window.handleNativeMediaAction("next" / "prev" / "play" / "pause")。
 */
class NowPlaying(private val context: Context) {

    private var session: MediaSession? = null

    private var playing = false
    private var title = "心语 MoodNote"
    private var subtitle = ""
    private var positionMs = 0L
    private var durationMs = 0L

    /** 是否已经收到过真实曲目；没有曲目时不要发一条「心语 MoodNote」的假通知。 */
    private var hasContent = false

    /** 通知去重：上一次通知的签名与时间，避免每秒重建 MediaStyle 通知。 */
    private var lastPostSig = ""
    private var lastPostAt = 0L

    /** 由 MainActivity 注入：把系统指令转发给网页。 */
    var onControl: ((String) -> Unit)? = null

    /**
     * 锁屏 / 耳机线控 / 系统媒体面板最终都会走到这里的 MediaSession.Callback。
     *
     * v15.2 只覆写了 onPlay/onPause/onStop，缺少 onSkipToNext/onSkipToPrevious，
     * 所以上一首 / 下一首按键完全没反应。这里补齐并把动作交给 MainActivity 转给网页。
     */
    private val callback = object : MediaSession.Callback() {
        override fun onPlay() {
            dispatch("play")
        }

        override fun onPause() {
            dispatch("pause")
        }

        override fun onStop() {
            dispatch("stop")
        }

        override fun onSkipToNext() {
            dispatch("next")
        }

        override fun onSkipToPrevious() {
            dispatch("prev")
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) {
            dispatch("play")
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "音乐播放",
                    NotificationManager.IMPORTANCE_LOW
                )
                channel.setShowBadge(false)
                manager().createNotificationChannel(channel)
            } catch (e: Exception) {
            }
        }
    }

    /**
     * App 启动时立刻调用：创建 MediaSession 并激活。
     *
     * 这一步不能等第一次 updateNowPlaying，否则系统媒体面板在本 App 还没播放时
     * 根本不知道它支持媒体控制；先 setActive(true) 并给出 STATE_NONE，播放时再切状态。
     */
    fun activate() {
        runOnMain {
            try {
                val s = ensureSession()
                s.isActive = true
                s.setPlaybackState(
                    PlaybackState.Builder()
                        .setActions(mediaActions())
                        .setState(PlaybackState.STATE_NONE, 0L, 0f)
                        .build()
                )
            } catch (e: Exception) {
            }
        }
    }

    /**
     * 网页播放状态变化时调用（可能在 JS 桥线程上）。
     * 所有与 MediaSession / 通知相关的操作都切回主线程执行。
     */
    fun update(
        newTitle: String,
        newSubtitle: String,
        isPlaying: Boolean,
        posMs: Long,
        durMs: Long
    ) {
        title = if (newTitle.trim().isEmpty()) "本地音乐" else newTitle.trim()
        subtitle = newSubtitle
        playing = isPlaying
        positionMs = posMs.coerceAtLeast(0L)
        durationMs = durMs.coerceAtLeast(0L)
        hasContent = true
        runOnMain {
            try {
                applyState()
            } catch (e: Exception) {
            }
        }
    }

    /** 通知权限刚被授予时调用：把之前因为没权限而没显示出来的通知补发一次。 */
    fun refresh() {
        runOnMain {
            try {
                if (hasContent) applyState(true)
            } catch (e: Exception) {
            }
        }
    }

    fun release() {
        runOnMain {
            hasContent = false
            lastPostSig = ""
            lastPostAt = 0L
            try {
                session?.isActive = false
                session?.release()
            } catch (e: Exception) {
            }
            session = null
            try {
                manager().cancel(NOTIFICATION_ID)
            } catch (e: Exception) {
            }
        }
    }

    /** 播放 / 暂停 / 切歌都走这里：metadata + playbackState + 通知一次同步。 */
    private fun applyState(forceNotification: Boolean = false) {
        if (!hasContent) return

        val s = ensureSession()
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            .build()
        s.setMetadata(metadata)

        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val playbackState = PlaybackState.Builder()
            .setActions(mediaActions())
            .setState(
                state,
                positionMs,
                if (playing) 1f else 0f,
                SystemClock.elapsedRealtime()
            )
            .build()
        s.setPlaybackState(playbackState)
        s.isActive = true

        postNotification(forceNotification)
    }

    /** 系统媒体面板可用的按钮集合。 */
    private fun mediaActions(): Long =
        PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_STOP

    private fun ensureSession(): MediaSession {
        val existing = session
        if (existing != null) return existing

        val s = MediaSession(context, "MoodNote")
        s.setCallback(callback, Handler(Looper.getMainLooper()))
        try {
            s.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            // 点下拉控制中心 / 锁屏的媒体卡片时回到 App，不重建 WebView
            s.setSessionActivity(openApp())
        } catch (e: Exception) {
        }
        s.isActive = true
        session = s
        return s
    }

    private fun postNotification(force: Boolean = false) {
        if (!hasContent) return
        val s = session ?: return
        // 网页 timeupdate 每秒会上报一次，但通知本身不需要每秒重建：
        // 只有歌名 / 播放状态变化、或距上次刷新超过 4 秒时才重新发。
        val sig = title + "|" + subtitle + "|" + playing
        val now = SystemClock.elapsedRealtime()
        if (!force && sig == lastPostSig && now - lastPostAt < 4000L) return
        lastPostSig = sig
        lastPostAt = now
        try {
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                Notification.Builder(context)
            }

            // 通知栏也要给出上一首 / 下一首，和锁屏的系统媒体按钮保持一致
            val actions = ArrayList<Notification.Action>()
            actions.add(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_previous,
                    "上一首",
                    actionIntent(ACTION_PREV)
                ).build()
            )
            if (playing) {
                actions.add(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_pause,
                        "暂停",
                        actionIntent(ACTION_PAUSE)
                    ).build()
                )
            } else {
                actions.add(
                    Notification.Action.Builder(
                        android.R.drawable.ic_media_play,
                        "播放",
                        actionIntent(ACTION_PLAY)
                    ).build()
                )
            }
            actions.add(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_next,
                    "下一首",
                    actionIntent(ACTION_NEXT)
                ).build()
            )

            builder.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(subtitle)
                .setContentIntent(openApp())
                .setShowWhen(false)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .apply { for (a in actions) addAction(a) }
                .setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(s.sessionToken)
                        .setShowActionsInCompactView(0, 1, 2)
                )

            manager().notify(NOTIFICATION_ID, builder.build())
        } catch (e: Exception) {
        }
    }

    private fun actionIntent(action: String): PendingIntent {
        val intent = Intent(context, MediaActionReceiver::class.java)
        intent.action = action
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getBroadcast(context, action.hashCode(), intent, flags)
    }

    private fun openApp(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return PendingIntent.getActivity(context, 7001, intent, flags)
    }

    private fun manager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post { block() }
        }
    }

    /** 收到系统指令后回到主线程再回调给网页。 */
    private fun dispatch(action: String) {
        runOnMain {
            try {
                onControl?.invoke(action)
            } catch (e: Exception) {
            }
        }
    }

    companion object {
        const val ACTION_PLAY = "com.moodnote.widget.MEDIA_PLAY"
        const val ACTION_PAUSE = "com.moodnote.widget.MEDIA_PAUSE"
        const val ACTION_NEXT = "com.moodnote.widget.MEDIA_NEXT"
        const val ACTION_PREV = "com.moodnote.widget.MEDIA_PREV"
        private const val CHANNEL_ID = "moodnote_media"
        private const val NOTIFICATION_ID = 2026

        @Volatile
        private var active: NowPlaying? = null

        fun bind(instance: NowPlaying) {
            active = instance
        }

        fun unbind(instance: NowPlaying) {
            if (active === instance) active = null
        }

        /** 供 MediaActionReceiver 使用：通知栏按钮 / 锁屏按钮被点击时转发。 */
        fun dispatchFromSystem(action: String) {
            val instance = active ?: return
            instance.dispatch(action)
        }
    }
}

/** 通知栏 / 锁屏上的播放暂停按钮会发广播到这里。 */
class MediaActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val mapped = when (action) {
            NowPlaying.ACTION_PLAY -> "play"
            NowPlaying.ACTION_PAUSE -> "pause"
            NowPlaying.ACTION_NEXT -> "next"
            NowPlaying.ACTION_PREV -> "prev"
            else -> "stop"
        }
        NowPlaying.dispatchFromSystem(mapped)
    }
}
