package com.exemple.traducteur

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.util.zip.ZipInputStream

class TraductionService : Service() {

    companion object {
        const val ACTION_START = "com.exemple.traducteur.START"
        const val ACTION_STOP = "com.exemple.traducteur.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        private const val CANAL_ID = "traduction"
        private const val NOTIF_ID = 1
        private const val FREQ_CAPTURE = 48000   // fréquence de capture système
        private const val FREQ_VOSK = 16000      // fréquence attendue par Vosk
        private const val FACTEUR = FREQ_CAPTURE / FREQ_VOSK // = 3
        private const val URL_MODELE =
            "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
    }

    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var modele: Model? = null
    private var reconnaissance: Recognizer? = null
    private var traducteur: Translator? = null
    private var thread: Thread? = null
    @Volatile private var actif = false

    private lateinit var fenetre: WindowManager
    private var sousTitres: TextView? = null
    private val ui = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> demarrer(intent)
            ACTION_STOP -> arreter()
        }
        return START_NOT_STICKY
    }

    private fun demarrer(intent: Intent) {
        if (actif) return
        creerCanal()
        startForeground(
            NOTIF_ID, notification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        if (data == null) { arreter(); return }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { arreter() }
        }, ui)

        afficherSousTitres()

        // 1) Modèle de reconnaissance vocale : téléchargé au premier lancement
        preparerModele { m ->
            modele = m
            reconnaissance = Recognizer(m, FREQ_VOSK.toFloat())
            // 2) Traduction anglais -> français (modèle ML Kit téléchargé une fois)
            traducteur = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(TranslateLanguage.ENGLISH)
                    .setTargetLanguage(TranslateLanguage.FRENCH)
                    .build()
            )
            traducteur?.downloadModelIfNeeded()
            demarrerCapture()
        }
    }

    /** Télécharge et décompresse le modèle Vosk s'il n'est pas déjà présent. */
    private fun preparerModele(onPret: (Model) -> Unit) {
        Thread {
            try {
                val racine = File(filesDir, "vosk")
                val dossier = trouverModele(racine) ?: run {
                    afficher("Téléchargement du modèle vocal (environ 40 Mo)…")
                    racine.mkdirs()
                    val zip = File(racine, "modele.zip")
                    URL(URL_MODELE).openStream().use { entree ->
                        zip.outputStream().use { sortie -> entree.copyTo(sortie) }
                    }
                    afficher("Décompression du modèle…")
                    decompresser(zip, racine)
                    zip.delete()
                    trouverModele(racine)
                        ?: throw IllegalStateException("modèle introuvable après décompression")
                }
                onPret(Model(dossier.absolutePath))
            } catch (e: Exception) {
                afficher("Erreur modèle : ${e.message}")
            }
        }.apply { name = "preparation-modele"; start() }
    }

    /** Cherche le dossier qui contient le sous-dossier « am », signe d'un modèle Vosk valide. */
    private fun trouverModele(racine: File): File? =
        racine.walkTopDown()
            .maxDepth(2)
            .firstOrNull { it.isDirectory && File(it, "am").exists() }

    private fun decompresser(zip: File, destination: File) {
        ZipInputStream(zip.inputStream()).use { zis ->
            var entree = zis.nextEntry
            while (entree != null) {
                val fichier = File(destination, entree.name)
                if (entree.isDirectory) {
                    fichier.mkdirs()
                } else {
                    fichier.parentFile?.mkdirs()
                    fichier.outputStream().use { zis.copyTo(it) }
                }
                zis.closeEntry()
                entree = zis.nextEntry
            }
        }
    }

    @SuppressLint("MissingPermission") // permission RECORD_AUDIO demandée dans MainActivity
    private fun demarrerCapture() {
        val proj = projection ?: return
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(FREQ_CAPTURE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val taille = AudioRecord.getMinBufferSize(
            FREQ_CAPTURE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        ) * 2

        recorder = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(taille)
            .build()

        actif = true
        recorder?.startRecording()
        thread = Thread { boucleAudio() }.apply { name = "audio-traduction"; start() }
        afficher("Écoute de l'audio…")
    }

    /** Lit l'audio stéréo 48 kHz, le passe en mono 16 kHz et le donne à Vosk. */
    private fun boucleAudio() {
        val tampon = ShortArray(8192)
        while (actif) {
            val lus = recorder?.read(tampon, 0, tampon.size) ?: break
            if (lus <= 0) continue

            val frames = lus / 2
            val sortie = ByteArray(((frames + FACTEUR - 1) / FACTEUR) * 2)
            var o = 0
            var f = 0
            while (f < frames) {
                val gauche = tampon[2 * f].toInt()
                val droite = tampon[2 * f + 1].toInt()
                val mono = ((gauche + droite) / 2).toShort().toInt()
                sortie[o] = (mono and 0xFF).toByte()
                sortie[o + 1] = ((mono shr 8) and 0xFF).toByte()
                o += 2
                f += FACTEUR // sous-échantillonnage simple
            }

            val reco = reconnaissance ?: break
            if (reco.acceptWaveForm(sortie, o)) {
                val texte = JSONObject(reco.result).optString("text")
                if (texte.isNotBlank()) traduire(texte)
            } else {
                val partiel = JSONObject(reco.partialResult).optString("partial")
                if (partiel.isNotBlank()) afficher("… $partiel")
            }
        }
    }

    private fun traduire(anglais: String) {
        val t = traducteur
        if (t == null) { afficher(anglais); return }
        t.translate(anglais)
            .addOnSuccessListener { fr -> afficher(fr) }
            .addOnFailureListener { afficher(anglais) }
    }

    private fun afficher(texte: String) {
        ui.post { sousTitres?.text = texte }
    }

    private fun afficherSousTitres() {
        fenetre = getSystemService(WindowManager::class.java)
        val vue = TextView(this).apply {
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(32, 24, 32, 24)
            text = "Chargement…"
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = 200
        }
        fenetre.addView(vue, params)
        sousTitres = vue
    }

    private fun arreter() {
        actif = false
        thread?.join(1000)
        thread = null
        try { recorder?.stop() } catch (_: Exception) {}
        recorder?.release(); recorder = null
        reconnaissance?.close(); reconnaissance = null
        modele?.close(); modele = null
        traducteur?.close(); traducteur = null
        projection?.stop(); projection = null
        sousTitres?.let { try { fenetre.removeView(it) } catch (_: Exception) {} }
        sousTitres = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        arreter()
        super.onDestroy()
    }

    private fun creerCanal() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CANAL_ID, "Traduction audio", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(): Notification =
        NotificationCompat.Builder(this, CANAL_ID)
            .setContentTitle("Traduction audio active")
            .setContentText("Traduction de l'audio en cours")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
}
