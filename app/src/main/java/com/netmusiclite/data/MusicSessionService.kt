package com.netmusiclite.data

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

class MusicSessionService : MediaSessionService() {

    private var session: MediaSession? = null

    

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        obtainSession()

    

    private fun obtainSession(): MediaSession? {
        session?.let { return it }
        val player: Player = PlayerEngine.sessionPlayerOrNull(this) ?: return null
        return MediaSession.Builder(this, EnginePlayer(player))
            .setSessionActivity(openAppIntent())
            .build()
            .also { session = it }
    }

     
    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, com.netmusiclite.MainActivity::class.java)
            .putExtra(PlaybackService.EXTRA_OPEN_PLAYER, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    

    override fun onUpdateNotification(session: MediaSession) = Unit

    

    override fun onTaskRemoved(rootIntent: Intent?) {
        CrashLogger.step("media3 session onTaskRemoved keep-alive")
    }

    override fun onDestroy() {
        session?.release()
        session = null
        super.onDestroy()
        // 注意：ExoPlayer 不在这里 release —— 它归 PlayerEngine，服务只借了引用
    }

    

}
