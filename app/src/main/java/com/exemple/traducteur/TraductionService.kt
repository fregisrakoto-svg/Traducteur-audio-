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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

class TraductionService : Service() {

    companion object {
        const val ACTION_START = "com.exemple.traducteur.START"
        const val ACTION_STOP = "com.exemple.traducteur.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_LANGUE = "langue"
        const val EXTRA_VOCAL = "vocal"
        const val EXTRA_VITESSE = "vitesse"
        const val EXTRA_TAILLE = "taille"

        private const val CANAL_ID = "traduction"
        private const val NOTIF_ID = 1
        private const val FREQ_CAPTURE = 48000   // fréquence de capture système
        private const val FREQ_VOSK = 16000      // fréquence attendue par Vosk
        private const val FACTEUR = FREQ_CAPTURE / FREQ_VOSK // = 3

        // Réglages de détection de fin de phrase (à ajuster par essais)
        private const val SEUIL_SILENCE = 250.0  // amplitude en dessous de laquelle c'est du silence
        private const val DELAI_SILENCE_MS = 400L // silence après lequel la phrase est validée
        private const val MAX_FILE_VOCALE = 2     // au-delà, la file vocale est vidée
    }

    /** Une traduction provisoire en attente, avec la génération de phrase à laquelle elle appartient. */
    private data class Partiel(val texte: String, val generation: Int)

    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var modele: Model? = null
    private var reconnaissance: Recognizer? = null
    private var traducteur: Translator? = null
    private var tts: TextToSpeech? = null
    private var lireAVoix = false
    private var vitesseVoix = 1.0f
    private var tailleTexte = 18f
    private var thread: Thread? = null
    @Volatile private var actif = false

    private val traductionEnCours = AtomicBoolean(false)
    @Volatile private var partielEnAttente: Partiel? = null
    @Volatile private var generation = 0

    // Nombre de phrases en attente de lecture vocale
    private val enFileVocale = AtomicInteger(0)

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

        val langue = Langues.parCode(intent.getStringExtra(EXTRA_LANGUE) ?: "en")
        lireAVoix = intent.getBooleanExtra(EXTRA_VOCAL, false)
        vitesseVoix = intent.getFloatExtra(EXTRA_VITESSE, 1.0f)
        tailleTexte = intent.getFloatExtra(EXTRA_TAILLE, 18f)
        if (lireAVoix) initialiserVoix()

        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { arreter() }
        }, ui)

        afficherSousTitres()

        // 1) Modèle vocal de la langue choisie, téléchargé au premier usage
        preparerModele(langue) { m ->
            modele = m
            reconnaissance = Recognizer(m, FREQ_VOSK.toFloat())
            // 2) Traduction langue choisie -> français (modèle ML Kit téléchargé une fois)
            traducteur = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(langue.codeMlKit)
                    .setTargetLanguage(TranslateLanguage.FRENCH)
                    .build()
            )
            traducteur?.downloadModelIfNeeded()
            demarrerCapture()
        }
    }

    /** Prépare la lecture vocale en français, à la vitesse choisie. */
    private fun initialiserVoix() {
        tts = TextToSpeech(this) { statut ->
            val moteur = tts
            if (moteur != null && statut == TextToSpeech.SUCCESS) {
                moteur.language = Locale.FRANCE
                moteur.setSpeechRate(vitesseVoix)
                moteur.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                moteur.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { decrementerFileVocale() }
                    override fun onError(id: String?) { decrementerFileVocale() }
                })
            } else if (statut != TextToSpeech.SUCCESS) {
                afficher("Synthèse vocale indisponible")
            }
        }
    }

    /** Ajoute une phrase à la file de lecture. Si la file est trop longue, on repart à neuf. */
    private fun lireVoix(texte: String) {
        val moteur = tts ?: return
        if (enFileVocale.get() >= MAX_FILE_VOCALE) {
            moteur.stop()
            enFileVocale.set(0)
        }
        enFileVocale.incrementAndGet()
        val resultat = moteur.speak(texte, TextToSpeech.QUEUE_ADD, null, System.nanoTime().toString())
        if (resultat == TextToSpeech.ERROR) decrementerFileVocale()
    }

    private fun decrementerFileVocale() {
        if (enFileVocale.get() > 0) enFileVocale.decrementAndGet()
    }

    /** Télécharge et décompresse le modèle Vosk de la langue s'il n'est pas déjà présent. */
    private fun preparerModele(langue: Langue, onPret: (Model) -> Unit) {
        Thread {
            try {
                val racine = File(filesDir, "vosk/${langue.code}")
                val dossier = trouverModele(racine) ?: run {
                    afficher("Téléchargement du modèle ${langue.nom} (environ 40 à 50 Mo)…")
                    racine.mkdirs()
                    val zip = File(racine, "modele.zip")
                    URL(langue.urlModele).openStream().use { entree ->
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

    /**
     * Lit l'audio, le passe en mono 16 kHz et le donne à Vosk.
     * Valide la phrase dès que Vosk le fait, ou dès qu'un silence assez long est détecté.
     */
    private fun boucleAudio() {
        val tampon = ShortArray(8192)
        var dernierPartiel = ""
        var dernierSon = 0L
        var parle = false
        while (actif) {
            val lus = recorder?.read(tampon, 0, tampon.size) ?: break
            if (lus <= 0) continue

            val octets = reduireEnMono16k(tampon, lus)
            val silence = energie(octets) < SEUIL_SILENCE
            val maintenant = System.currentTimeMillis()
            if (!silence) {
                dernierSon = maintenant
                parle = true
            }

            val reco = reconnaissance ?: break
            if (reco.acceptWaveForm(octets, octets.size)) {
                // Vosk a validé la phrase lui-même
                val texte = JSONObject(reco.result).optString("text")
                if (texte.isNotBlank()) traduireFinale(texte)
                dernierPartiel = ""
                parle = false
            } else if (parle && silence && maintenant - dernierSon > DELAI_SILENCE_MS) {
                // Silence assez long : on valide la phrase sans attendre Vosk
                val texte = JSONObject(reco.finalResult).optString("text")
                if (texte.isNotBlank()) traduireFinale(texte)
                dernierPartiel = ""
                parle = false
            } else {
                val partiel = JSONObject(reco.partialResult).optString("partial")
                if (partiel.isNotBlank() && partiel != dernierPartiel) {
                    dernierPartiel = partiel
                    traduirePartiel(partiel)
                }
            }
        }
    }

    /** Amplitude moyenne (RMS) d'un bloc audio 16 bits : sert à détecter les silences. */
    private fun energie(octets: ByteArray): Double {
        val n = octets.size / 2
        if (n == 0) return 0.0
        var somme = 0.0
        for (i in 0 until n) {
            val s = ((octets[2 * i + 1].toInt() shl 8) or (octets[2 * i].toInt() and 0xFF))
                .toShort().toDouble()
            somme += s * s
        }
        return Math.sqrt(somme / n)
    }

    /**
     * Passe le son de 48 kHz stéréo à 16 kHz mono.
     * Chaque échantillon de sortie est la moyenne de 3 échantillons consécutifs (filtre passe-bas simple).
     */
    private fun reduireEnMono16k(src: ShortArray, lus: Int): ByteArray {
        val frames = lus / 2
        val nbSorties = frames / FACTEUR
        val sortie = ByteArray(nbSorties * 2)
        for (s in 0 until nbSorties) {
            var somme = 0
            val debut = s * FACTEUR
            for (k in 0 until FACTEUR) {
                val i = debut + k
                somme += (src[2 * i] + src[2 * i + 1]) / 2
            }
            val mono = somme / FACTEUR
            sortie[2 * s] = (mono and 0xFF).toByte()
            sortie[2 * s + 1] = ((mono shr 8) and 0xFF).toByte()
        }
        return sortie
    }

    /** Phrase complète : traduction prioritaire, elle remplace le provisoire et est lue à voix haute. */
    private fun traduireFinale(texteSource: String) {
        generation++
        partielEnAttente = null
        val t = traducteur ?: return
        t.translate(texteSource).addOnSuccessListener { fr ->
            afficher(fr)
            if (lireAVoix) lireVoix(fr)
        }
    }

    /** Traduction provisoire : une seule à la fois, seule la plus récente est gardée. */
    private fun traduirePartiel(texte: String) {
        partielEnAttente = Partiel(texte, generation)
        if (traductionEnCours.compareAndSet(false, true)) lancerTraductionPartielle()
    }

    private fun lancerTraductionPartielle() {
        val p = partielEnAttente
        partielEnAttente = null
        val t = traducteur
        if (p == null || t == null) {
            traductionEnCours.set(false)
            return
        }
        t.translate(p.texte)
            .addOnSuccessListener { fr ->
                if (partielEnAttente == null && p.generation == generation) afficher(fr)
            }
            .addOnCompleteListener {
                if (partielEnAttente != null) lancerTraductionPartielle()
                else traductionEnCours.set(false)
            }
    }

    private fun afficher(texte: String) {
        ui.post { sousTitres?.text = texte }
    }

    private fun afficherSousTitres() {
        fenetre = getSystemService(WindowManager::class.java)
        val vue = TextView(this).apply {
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            setTextColor(Color.WHITE)
            textSize = tailleTexte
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
        tts?.stop(); tts?.shutdown(); tts = null
        enFileVocale.set(0)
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

/** Une langue source : son code, son nom affiché, son modèle vocal Vosk et son code ML Kit. */
data class Langue(
    val code: String,
    val nom: String,
    val urlModele: String,
    val codeMlKit: String
)

object Langues {
    private const val BASE = "https://alphacephei.com/vosk/models/"

    val TOUTES = listOf(
        Langue("en", "Anglais", BASE + "vosk-model-small-en-us-0.15.zip", TranslateLanguage.ENGLISH),
        Langue("es", "Espagnol", BASE + "vosk-model-small-es-0.42.zip", TranslateLanguage.SPANISH),
        Langue("ar", "Arabe (tunisien)", BASE + "vosk-model-small-ar-tn-0.1-linto-2.2.0.zip", TranslateLanguage.ARABIC),
        Langue("zh", "Mandarin", BASE + "vosk-model-small-cn-0.22.zip", TranslateLanguage.CHINESE),
        Langue("ja", "Japonais", BASE + "vosk-model-small-ja-0.22.zip", TranslateLanguage.JAPANESE)
    )

    fun parCode(code: String): Langue = TOUTES.firstOrNull { it.code == code } ?: TOUTES[0]
}
