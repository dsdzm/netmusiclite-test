package com.netmusiclite.data

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player

/** Routes Media3 and Wear notification controls through the business queue. */
internal class EnginePlayer(
    delegate: Player,
    private val source: PlaybackCommandSource = PlaybackCommandSource.MEDIA3,
) : ForwardingPlayer(delegate) {

    override fun play() {
        android.util.Log.i("PlayDiag", "media3 session play request")
        PlayerEngine.playAction(source)
    }

    override fun pause() = PlayerEngine.pauseAction(source)

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        android.util.Log.i("PlayDiag", "media3 session setPlayWhenReady=$playWhenReady")
        if (playWhenReady) {
            PlayerEngine.playAction(source)
        } else {
            PlayerEngine.pauseAction(source)
        }
    }

    override fun seekTo(positionMs: Long) = PlayerEngine.seekTo(positionMs)

    // 上/下一首：新老控制器的命令 ID 不同，四个入口都要接
    override fun seekToNext() = PlayerEngine.next()
    override fun seekToPrevious() = PlayerEngine.prev()
    override fun seekToNextMediaItem() = PlayerEngine.next()
    override fun seekToPreviousMediaItem() = PlayerEngine.prev()

    override fun getRepeatMode(): Int = when (PlayerEngine.playMode) {
        PlayMode.SINGLE -> Player.REPEAT_MODE_ONE
        PlayMode.LOOP, PlayMode.SHUFFLE, PlayMode.HEART -> Player.REPEAT_MODE_ALL
    }

    override fun setRepeatMode(repeatMode: Int) {
        val target = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> PlayMode.SINGLE
            else -> if (PlayerEngine.playMode == PlayMode.SINGLE) PlayMode.LOOP else PlayerEngine.playMode
        }
        PlayerEngine.setMode(target)
    }

    override fun getShuffleModeEnabled(): Boolean = PlayerEngine.playMode == PlayMode.SHUFFLE

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        val target = if (shuffleModeEnabled) PlayMode.SHUFFLE else PlayMode.LOOP
        PlayerEngine.setMode(target)
    }

    override fun stop() = PlayerEngine.pauseAction(source)

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SET_REPEAT_MODE)
            .add(Player.COMMAND_SET_SHUFFLE_MODE)
            .build()
}
