package com.grabador.pantalla

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggle: MaterialButton
    private lateinit var txtStatus: TextView
    private lateinit var swInternal: MaterialSwitch
    private lateinit var swMic: MaterialSwitch

    private val prefs by lazy { getSharedPreferences("ajustes", MODE_PRIVATE) }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            render(
                intent.getBooleanExtra(RecorderService.EXTRA_RECORDING, false),
                intent.getBooleanExtra(RecorderService.EXTRA_BUSY, false),
                intent.getStringExtra(RecorderService.EXTRA_MESSAGE)
            )
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            requestProjection()
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                Toast.makeText(this, "Hace falta el permiso de captura de pantalla", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            val audioGranted = hasPermission(Manifest.permission.RECORD_AUDIO)
            val intent = Intent(this, RecorderService::class.java).apply {
                action = RecorderService.ACTION_START
                putExtra(RecorderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(RecorderService.EXTRA_DATA, data)
                putExtra(RecorderService.EXTRA_INTERNAL, swInternal.isChecked && audioGranted)
                putExtra(RecorderService.EXTRA_MIC, swMic.isChecked && audioGranted)
            }
            if ((swInternal.isChecked || swMic.isChecked) && !audioGranted) {
                Toast.makeText(
                    this,
                    "Sin permiso de micrófono no se puede grabar audio: se graba solo video",
                    Toast.LENGTH_LONG
                ).show()
            }
            ContextCompat.startForegroundService(this, intent)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnToggle = findViewById(R.id.btnToggle)
        txtStatus = findViewById(R.id.txtStatus)
        swInternal = findViewById(R.id.swInternal)
        swMic = findViewById(R.id.swMic)

        swInternal.isChecked = prefs.getBoolean("internal", true)
        swMic.isChecked = prefs.getBoolean("mic", false)
        swInternal.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("internal", checked).apply()
        }
        swMic.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("mic", checked).apply()
        }

        btnToggle.setOnClickListener {
            if (RecorderService.isRecording) {
                startService(
                    Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP)
                )
            } else {
                begin()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, stateReceiver, IntentFilter(RecorderService.ACTION_STATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        render(RecorderService.isRecording, RecorderService.isBusy, null)
    }

    override fun onStop() {
        unregisterReceiver(stateReceiver)
        super.onStop()
    }

    private fun begin() {
        val needed = ArrayList<String>()
        if ((swInternal.isChecked || swMic.isChecked) &&
            !hasPermission(Manifest.permission.RECORD_AUDIO)
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) requestProjection() else permissionLauncher.launch(needed.toTypedArray())
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun render(recording: Boolean, busy: Boolean, message: String?) {
        btnToggle.text = getString(if (recording) R.string.btn_stop else R.string.btn_start)
        btnToggle.isEnabled = !busy
        swInternal.isEnabled = !recording && !busy
        swMic.isEnabled = !recording && !busy
        txtStatus.text = message
            ?: getString(if (recording) R.string.status_recording else R.string.status_ready)
    }
}
