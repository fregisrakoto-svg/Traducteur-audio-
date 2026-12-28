package com.exemple.traducteur

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var langueChoisie: Langue = Langues.TOUTES[0]
    private var lireAVoix = true
    private var vitesse = 1.0f
    private var taille = 18f

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { resultats ->
        if (resultats[Manifest.permission.RECORD_AUDIO] == true) {
            demanderCapture()
        } else {
            Toast.makeText(this, "Permission micro/audio refusée", Toast.LENGTH_LONG).show()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, TraductionService::class.java).apply {
                action = TraductionService.ACTION_START
                putExtra(TraductionService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(TraductionService.EXTRA_DATA, result.data)
                putExtra(TraductionService.EXTRA_LANGUE, langueChoisie.code)
                putExtra(TraductionService.EXTRA_VOCAL, lireAVoix)
                putExtra(TraductionService.EXTRA_VITESSE, vitesse)
                putExtra(TraductionService.EXTRA_TAILLE, taille)
            }
            ContextCompat.startForegroundService(this, intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val titre = TextView(this).apply {
            text = "Traduction audio vers le français"
            textSize = 22f
            gravity = Gravity.CENTER
        }

        val libelleLangue = TextView(this).apply {
            text = "Langue source"
            textSize = 16f
        }
        val choix = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                Langues.TOUTES.map { it.nom }
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    langueChoisie = Langues.TOUTES[pos]
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

        val vocal = CheckBox(this).apply {
            text = "Lire la traduction à voix haute"
            isChecked = lireAVoix
            setOnCheckedChangeListener { _, coche -> lireAVoix = coche }
        }

        val libelleVitesse = TextView(this).apply {
            textSize = 16f
            text = "Vitesse de la voix : 1,0×"
        }
        val curseurVitesse = curseur(150, 50) { p ->
            vitesse = (50 + p) / 100f
            libelleVitesse.text = "Vitesse de la voix : ${"%.1f".format(vitesse)}×"
        }

        val libelleTaille = TextView(this).apply {
            textSize = 16f
            text = "Taille des sous-titres : 18"
        }
        val curseurTaille = curseur(18, 6) { p ->
            taille = (12 + p).toFloat()
            libelleTaille.text = "Taille des sous-titres : ${taille.toInt()}"
        }

        val demarrer = Button(this).apply {
            text = "Démarrer"
            setOnClickListener { verifierPermissions() }
        }
        val arreter = Button(this).apply {
            text = "Arrêter"
            setOnClickListener {
                startService(Intent(this@MainActivity, TraductionService::class.java)
                    .setAction(TraductionService.ACTION_STOP))
            }
        }

        val aide = TextView(this).apply {
            text = "Choisissez la langue, puis appuyez sur Démarrer. " +
                "Au premier usage, le modèle de la langue se télécharge (Wi-Fi conseillé)."
            textSize = 14f
            gravity = Gravity.CENTER
        }

        val contenu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 48, 64, 48)
            addView(ligne(titre, 0))
            addView(ligne(libelleLangue, 40))
            addView(ligne(choix, 8))
            addView(ligne(vocal, 24))
            addView(ligne(libelleVitesse, 32))
            addView(ligne(curseurVitesse, 8))
            addView(ligne(libelleTaille, 32))
            addView(ligne(curseurTaille, 8))
            addView(ligne(demarrer, 40))
            addView(ligne(arreter, 16))
            addView(ligne(aide, 32))
        }

        setContentView(ScrollView(this).apply { addView(contenu) })
    }

    /** Curseur qui transmet sa valeur (0 à maximum) à chaque changement. */
    private fun curseur(maximum: Int, depart: Int, surChangement: (Int) -> Unit): SeekBar =
        SeekBar(this).apply {
            max = maximum
            progress = depart
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, deUtilisateur: Boolean) {
                    surChangement(p)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

    /** Largeur pleine, avec une marge au-dessus. */
    private fun ligne(vue: View, margeHaut: Int): View =
        vue.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = margeHaut }
        }

    private fun verifierPermissions() {
        permissionsLauncher.launch(
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        )
    }

    private fun demanderCapture() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Autorisez l'affichage par-dessus les autres applis", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
