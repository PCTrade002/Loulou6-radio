package fr.loulou6.radio

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Lecture en arrière-plan : le son continue écran éteint,
 * avec les contrôles dans la notification et sur l'écran de verrouillage.
 */
class RadioService : MediaSessionService() {

    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepAt = 0L
    private val sleepRunnable = Runnable {
        sleepAt = 0L
        session?.player?.let {
            it.stop()
            it.clearMediaItems()
        }
    }

    companion object {
        var instance: RadioService? = null
            private set
    }

    /** Arrêt automatique dans [minutes] minutes (0 = annuler). */
    fun setSleep(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        if (minutes > 0) {
            val ms = minutes * 60_000L
            sleepAt = System.currentTimeMillis() + ms
            handler.postDelayed(sleepRunnable, ms)
        } else {
            sleepAt = 0L
        }
    }

    /** Millisecondes restantes avant l'arrêt automatique (0 si inactif). */
    fun sleepLeft(): Long = if (sleepAt == 0L) 0L else maxOf(0L, sleepAt - System.currentTimeMillis())

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        instance = this
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        // Beaucoup de flux redirigent de http vers https (ou l'inverse) : on suit ces redirections.
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Loulou6Radio")
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(sleepRunnable)
        instance = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}
