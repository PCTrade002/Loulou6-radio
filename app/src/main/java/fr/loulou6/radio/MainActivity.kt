package fr.loulou6.radio

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject

/**
 * Écran unique de l'appli.
 *
 * - L'interface (roue, réglages) est la page assets/index.html, affichée dans une WebView.
 * - Le son est joué par RadioService (ExoPlayer) ; l'activité le pilote avec un MediaController,
 *   ce qui permet à la radio de continuer quand l'écran est éteint ou l'appli fermée.
 * - La page appelle le natif via [Bridge] (window.AndroidRadio) ; le natif lui répond avec [js]
 *   (onNativeState, onNativeTitle, onNativeStation, onHttp).
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var future: ListenableFuture<MediaController>
    private var controller: MediaController? = null
    /** Commande de lecture reçue avant que le MediaController soit connecté : rejouée à la connexion. */
    private var pending: (() -> Unit)? = null
    /** Nom de la station en cours : sert à ne pas afficher le nom de la radio comme « titre ». */
    private var stationName = ""
    private var lastError = false
    /** Vrai seulement au vrai lancement de l'appli : l'intro ne se joue qu'une fois. */
    @Volatile private var intro = false

    /** Sélecteur de photo pour l'arrière-plan (<input type="file"> de la page). */
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        fileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileCallback = null
    }

    @Suppress("DEPRECATION")
    private val vibrator: Vibrator by lazy {
        if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
    }

    /** Tout changement du lecteur est renvoyé à la page. */
    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = pushState()
        override fun onPlaybackStateChanged(playbackState: Int) = pushState()
        override fun onPlayerError(error: PlaybackException) {
            lastError = true
            pushState()
        }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = pushTitle(mediaMetadata)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = pushStation()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intro = savedInstanceState == null
        val bg = Color.parseColor("#0d1b2a")
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        web = WebView(this).apply {
            setBackgroundColor(bg)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "AndroidRadio")
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = filePathCallback
                    return try {
                        pickImage.launch("image/*")
                        true
                    } catch (e: Exception) {
                        fileCallback = null
                        false
                    }
                }
            }
            loadUrl("file:///android_asset/index.html")
        }
        root.addView(
            web,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        // Android 15 affiche l'appli sous les barres système : on garde la page en dehors.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(root)

        // Retour : la page ferme d'abord ses panneaux ; s'il n'y a rien à fermer, l'appli passe
        // en arrière-plan (sans s'arrêter) pour que la radio continue.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.onBack ? onBack() : false") { r ->
                    if (r != "true") moveTaskToBack(true)
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        // Connexion au service de lecture (il démarre s'il ne tourne pas déjà).
        val token = SessionToken(this, ComponentName(this, RadioService::class.java))
        future = MediaController.Builder(this, token).buildAsync()
        future.addListener({
            val c = try { future.get() } catch (e: Exception) { null } ?: return@addListener
            controller = c
            c.addListener(listener)
            pending?.invoke()
            pending = null
            pushState()
            pushTitle(c.mediaMetadata)
            pushStation()
        }, ContextCompat.getMainExecutor(this))
    }

    /** Exécute du JavaScript dans la page, toujours depuis le fil principal. */
    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    /** Station en cours côté lecteur (changée par le mode aléatoire, ou déjà en lecture à l'ouverture). */
    private fun pushStation() {
        val c = controller ?: return
        val id = c.currentMediaItem?.mediaId.orEmpty()
        if (id.isNotEmpty() && id != RadioService.JINGLE) {
            stationName = c.currentMediaItem?.mediaMetadata?.title?.toString().orEmpty()
            lastError = false
        }
        js("window.onNativeStation && onNativeStation(${JSONObject.quote(id)})")
    }

    /** Traduit l'état d'ExoPlayer en un des états compris par la page. */
    private fun pushState() {
        val c = controller ?: return
        val s = when {
            lastError -> "error"
            c.mediaItemCount == 0 -> "idle"
            c.isPlaying -> "playing"
            c.playbackState == Player.STATE_BUFFERING -> "buffering"
            c.playbackState == Player.STATE_IDLE || c.playbackState == Player.STATE_ENDED -> "idle"
            c.playWhenReady -> "buffering"
            else -> "idle"
        }
        js("window.onNativeState && onNativeState('$s')")
    }

    /** Titre en cours : fourni par la radio dans le flux (métadonnées ICY « Artiste - Titre »). */
    private fun pushTitle(m: MediaMetadata) {
        val t = m.title?.toString()?.trim().orEmpty()
        val shown = if (t.isEmpty() || t == stationName) "" else t
        js("window.onNativeTitle && onNativeTitle(${JSONObject.quote(shown)})")
    }

    /**
     * Méthodes appelables depuis la page (window.AndroidRadio).
     * Elles arrivent sur un fil de la WebView : tout ce qui touche au lecteur repasse par runOnUiThread.
     */
    inner class Bridge {
        @JavascriptInterface
        fun play(url: String, name: String, genre: String) = runOnUiThread {
            val action: () -> Unit = {
                RadioService.instance?.shuffleTouch(url)
                controller?.let { c ->
                    if (c.currentMediaItem?.mediaId == url && c.playWhenReady) {
                        // Déjà en lecture (appli rouverte pendant que la radio tourne) : on ne relance pas.
                        stationName = name
                        pushState()
                        return@let
                    }
                    stationName = name
                    lastError = false
                    val meta = MediaMetadata.Builder()
                        .setTitle(name)
                        .setArtist(genre)
                        .build()
                    val item = MediaItem.Builder()
                        .setUri(url)
                        .setMediaId(url)
                        .setMediaMetadata(meta)
                        .build()
                    c.setMediaItem(item)
                    c.prepare()
                    c.play()
                }
            }
            if (controller == null) pending = action else action()
        }

        @JavascriptInterface
        fun stop() = runOnUiThread {
            pending = null
            stationName = ""
            lastError = false
            controller?.let {
                it.stop()
                it.clearMediaItems()
            }
        }

        @JavascriptInterface
        fun setVolume(v: Double) = runOnUiThread {
            controller?.volume = v.toFloat().coerceIn(0f, 1f)
        }

        // Synchrone (pas de runOnUiThread) : la page relit le temps restant juste après,
        // il doit déjà être à jour. Le service ne fait que programmer un Handler, ce qui est sûr ici.
        @JavascriptInterface
        fun setSleep(minutes: Int) {
            RadioService.instance?.setSleep(minutes)
        }

        @JavascriptInterface
        fun sleepLeft(): Double = (RadioService.instance?.sleepLeft() ?: 0L).toDouble()

        @JavascriptInterface
        fun setShuffle(minutes: Int, stations: String) {
            RadioService.instance?.setShuffle(minutes, stations)
        }

        @JavascriptInterface
        fun shuffleLeft(): Double = (RadioService.instance?.shuffleLeft() ?: 0L).toDouble()

        /** Renvoie vrai une seule fois, au lancement de l'appli, pour jouer l'animation d'ouverture. */
        @JavascriptInterface
        fun takeIntro(): Boolean {
            val v = intro
            intro = false
            return v
        }

        /** Numéro de version de l'APK (versionName), ex. « 1.0.7 ». */
        @Suppress("DEPRECATION")
        @JavascriptInterface
        fun appVersion(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }

        /** Requête HTTP en arrière-plan (titre en cours via l'API d'une plateforme) ; réponse dans onHttp(id, texte). */
        @JavascriptInterface
        fun httpGet(id: Int, url: String) {
            Thread {
                val body = try {
                    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 8000
                    c.readTimeout = 8000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", "Loulou6Radio")
                    c.inputStream.bufferedReader().use { it.readText().take(20000) }
                } catch (e: Exception) {
                    ""
                }
                js("window.onHttp && onHttp($id, ${JSONObject.quote(body)})")
            }.start()
        }

        /** Petite vibration à chaque cran de la roue. */
        @JavascriptInterface
        fun tick() {
            try {
                if (vibrator.hasVibrator()) {
                    vibrator.vibrate(VibrationEffect.createOneShot(14, VibrationEffect.DEFAULT_AMPLITUDE))
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        controller?.removeListener(listener)
        MediaController.releaseFuture(future)
        web.destroy()
        super.onDestroy()
    }
}
