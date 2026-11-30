package fr.loulou6.radio

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Service de lecture en arrière-plan : le son continue écran éteint, avec les contrôles
 * dans la notification et sur l'écran de verrouillage (MediaSession).
 *
 * Il porte aussi les deux minuteries, pour qu'elles marchent même appli fermée :
 * l'arrêt automatique ([setSleep]) et le mode aléatoire ([setShuffle]).
 * L'activité y accède par [instance].
 */
class RadioService : MediaSessionService() {

    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var sleepAt = 0L
    /** Arrêt automatique : coupe la radio et vide la liste de lecture. */
    private val sleepRunnable = Runnable {
        sleepAt = 0L
        session?.player?.let {
            it.stop()
            it.clearMediaItems()
        }
    }

    /* ---------- mode aléatoire : change de station toutes les N minutes, avec un jingle ---------- */
    private class St(val u: String, val n: String, val g: String)
    @Volatile private var shuffleList: List<St> = emptyList()
    @Volatile private var shuffleMs = 0L
    @Volatile private var shuffleAt = 0L
    private var prevUrl = ""
    private val shuffleRunnable = object : Runnable {
        override fun run() {
            val p = session?.player
            // On ne change que si la radio joue (pas après un arrêt ou l'arrêt automatique)
            if (p != null && p.playWhenReady && shuffleList.size > 1) {
                val now = p.currentMediaItem?.mediaId.orEmpty()
                val pool = shuffleList.filter { it.u != now && it.u != prevUrl }.ifEmpty { shuffleList.filter { it.u != now } }
                if (pool.isNotEmpty()) {
                    val next = pool.random()
                    if (now.isNotEmpty() && now != JINGLE) prevUrl = now
                    val jingle = MediaItem.Builder()
                        .setUri("asset:///jingle.wav")
                        .setMediaId(JINGLE)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle("Changement de station…").setArtist(next.n).build())
                        .build()
                    val item = MediaItem.Builder()
                        .setUri(next.u)
                        .setMediaId(next.u)
                        .setMediaMetadata(MediaMetadata.Builder().setTitle(next.n).setArtist(next.g).build())
                        .build()
                    // Liste de lecture : le jingle (1,5 s) puis la nouvelle radio, enchaînés par ExoPlayer.
                    p.setMediaItems(listOf(jingle, item))
                    p.prepare()
                    p.play()
                }
            }
            schedule()
        }
    }

    private fun schedule() {
        handler.removeCallbacks(shuffleRunnable)
        if (shuffleMs > 0) {
            shuffleAt = System.currentTimeMillis() + shuffleMs
            handler.postDelayed(shuffleRunnable, shuffleMs)
        } else shuffleAt = 0L
    }

    /** Mode aléatoire toutes les [minutes] minutes (0 = arrêt) parmi [stations] (tableau JSON {u, n, g}). */
    fun setShuffle(minutes: Int, stations: String) {
        shuffleList = try {
            val a = org.json.JSONArray(stations)
            (0 until a.length()).map { a.getJSONObject(it) }
                .filter { it.optString("u").isNotEmpty() }
                .map { St(it.optString("u"), it.optString("n"), it.optString("g")) }
        } catch (e: Exception) { emptyList() }
        shuffleMs = if (minutes > 0) minutes * 60_000L else 0L
        schedule()
    }

    /** Lecture lancée depuis l'appli : on retient la station précédente (l'arrêt du mode aléatoire est décidé par l'appli). */
    fun shuffleTouch(url: String) {
        val now = session?.player?.currentMediaItem?.mediaId.orEmpty()
        if (now.isNotEmpty() && now != JINGLE && now != url) prevUrl = now
    }

    fun shuffleLeft(): Long = if (shuffleAt > 0) maxOf(0L, shuffleAt - System.currentTimeMillis()) else 0L

    companion object {
        const val JINGLE = "jingle"

        /** Service en cours (null s'il n'est pas démarré). */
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
            .setHandleAudioBecomingNoisy(true) // pause si on débranche le casque
            .setWakeMode(C.WAKE_MODE_NETWORK) // garde le Wi-Fi et le processeur éveillés écran éteint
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

    /** Appli balayée des récentes : on s'arrête seulement si rien ne joue. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(sleepRunnable)
        handler.removeCallbacks(shuffleRunnable)
        instance = null
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}
