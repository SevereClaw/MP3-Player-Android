package com.severeclaw.mp3player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Плавный переход между песнями: конец одной звучит вместе с началом следующей.
 *
 * Плееров два. Пока [active] доигрывает песню, запасной заранее открывает следующую; когда до конца
 * остаётся время перехода, запасной начинает играть и становится главным ([onSwap]), а прежний затихает.
 * Кнопки, экран блокировки и виджет всегда управляют главным.
 */
@OptIn(UnstableApi::class)
class Crossfade(
    ctx: Context,
    private val seconds: () -> Int,
    private val onSwap: (ExoPlayer) -> Unit,
) {
    private val attrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private val ui = Handler(Looper.getMainLooper())
    private val step = Runnable { step() }

    /**
     * Один поток на оба плеера: команды выполняются строго по очереди, и прежний успевает отдать аудиофокус
     * до того, как его возьмёт новый (иначе система остановила бы прежний на полуслове).
     */
    private val thread = HandlerThread("playback", Process.THREAD_PRIORITY_AUDIO).apply { start() }

    /** Главный плеер: им управляют все кнопки. */
    var active: ExoPlayer = newPlayer(ctx)
        private set
    private var spare: ExoPlayer = newPlayer(ctx)

    private var ready = false                       // в запасном открыта следующая песня
    private var fading = false                      // сейчас идёт переход (запасной затихает)
    private var fadeStart = 0L
    private var fadeMs = 1L

    init {
        active.setAudioAttributes(attrs, true)
    }

    private fun newPlayer(ctx: Context) = ExoPlayer.Builder(ctx)
        // Аудиофокус держит только главный: иначе плееры ставили бы друг друга на паузу.
        .setAudioAttributes(attrs, /* handleAudioFocus = */ false)
        .setHandleAudioBecomingNoisy(true)          // выдернул наушники — пауза
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .setPlaybackLooper(thread.looper)
        .build()

    private val listener = object : Player.Listener {
        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) endFade()          // переключил или перемотал
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
            endFade()                                                          // включил другой список
            forgetNext()
        }

        override fun onEvents(p: Player, events: Player.Events) {
            if (onlyVolume(events)) return
            val stopped = !p.playWhenReady || p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
                p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED
            if (fading && stopped) endFade()                                   // пауза, звонок — затихнуть сразу
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                )) forgetNext()                                                // следующая песня могла смениться
            again(0)
        }
    }

    init {
        active.addListener(listener)
    }

    fun release() {
        ui.removeCallbacksAndMessages(null)
        active.release()
        spare.release()
        thread.quitSafely()
    }

    private fun again(ms: Long) {
        ui.removeCallbacks(step)
        ui.postDelayed(step, ms)
    }

    private fun step() {
        if (fading) {
            val f = (SystemClock.elapsedRealtime() - fadeStart).toFloat() / fadeMs
            if (f < 1f) {
                // «равная мощность»: в середине перехода нет провала громкости
                active.volume = sin(f * PI / 2).toFloat()
                spare.volume = cos(f * PI / 2).toFloat()
                again(50)
                return
            }
            endFade()
        }
        val p = active
        if (!p.isPlaying) return                    // заиграет — разбудит событие
        val fade = seconds() * 1000L
        val next = p.nextMediaItemIndex
        val dur = p.duration
        if (fade <= 0 || next == C.INDEX_UNSET || dur <= 0 || p.repeatMode == Player.REPEAT_MODE_ONE) {
            forgetNext()
            again(IDLE_MS)
            return
        }
        val left = ((dur - p.currentPosition) / p.playbackParameters.speed).toLong()
        if (left > fade + PREPARE_MS) {
            again(minOf(IDLE_MS, left - fade - PREPARE_MS))
            return
        }
        if (!ready) prepareNext(next)
        val opened = spare.playbackState == Player.STATE_READY
        // короткие песни не должны состоять из одних переходов
        val nextDur = spare.duration.takeIf { opened && it > 0 } ?: Long.MAX_VALUE
        val start = minOf(fade, dur / 3, nextDur / 3)
        when {
            left > start -> again((left - start).coerceIn(20, 500))
            left < MIN_MS -> again(500)             // не успели — песня сменится обычным образом
            opened -> begin(left - TAIL_MS)
            else -> again(50)
        }
    }

    /** Открыть в запасном плеере тот же список на следующей песне — на паузе и без звука. */
    private fun prepareNext(next: Int) {
        val p = active
        val s = spare
        s.playWhenReady = false
        s.volume = 0f
        s.setMediaItems((0 until p.mediaItemCount).map { p.getMediaItemAt(it) }, next, 0L)
        s.shuffleOrder = p.shuffleOrder             // порядок «вперемешку» после перехода останется тем же
        s.shuffleModeEnabled = p.shuffleModeEnabled
        s.repeatMode = p.repeatMode
        s.playbackParameters = p.playbackParameters
        s.prepare()
        ready = true
    }

    private fun begin(ms: Long) {
        val old = active
        val new = spare
        old.removeListener(listener)
        old.setAudioAttributes(attrs, false)
        new.setAudioAttributes(attrs, true)
        active = new
        spare = old
        ready = false
        fading = true
        fadeStart = SystemClock.elapsedRealtime()
        fadeMs = ms
        new.play()
        new.addListener(listener)
        onSwap(new)
        again(0)
    }

    private fun endFade() {
        if (!fading) return
        fading = false
        active.volume = 1f
        clearSpare()
    }

    private fun forgetNext() {
        if (!ready) return
        ready = false
        clearSpare()
    }

    private fun clearSpare() {
        spare.playWhenReady = false
        spare.stop()
        spare.clearMediaItems()
    }

    companion object {
        val LEVELS = listOf("Выкл" to 0, "3 с" to 3, "5 с" to 5, "8 с" to 8, "12 с" to 12)
        private const val PREPARE_MS = 8_000L       // за сколько до перехода открывать следующую песню
        private const val IDLE_MS = 2_000L
        private const val MIN_MS = 500L             // короче переход не слышен
        private const val TAIL_MS = 100L            // затихнуть чуть раньше конца, чтобы старый не начал следующую

        /** Во время перехода громкость меняется 20 раз в секунду — это не повод что-то перерисовывать. */
        fun onlyVolume(events: Player.Events) = events.size() == 1 && events.contains(Player.EVENT_VOLUME_CHANGED)
    }
}
