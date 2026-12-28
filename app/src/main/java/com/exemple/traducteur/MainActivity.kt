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
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var langueChoisie: Langue = Langues.TOUTES[0]
    private var lireAVoix = true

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

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            addView(titre)
            addView(choix)
            addView(vocal)
            addView(demarrer)
            addView(arreter)
        })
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
