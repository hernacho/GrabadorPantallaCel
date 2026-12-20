package com.grabador.pantalla

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class RecorderService : Service() {

    companion object {
        const val ACTION_START = "com.grabador.pantalla.START"
        const val ACTION_STOP = "com.grabador.pantalla.STOP"
        const val ACTION_STATE = "com.grabador.pantalla.STATE"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_INTERNAL = "internal_audio"
        const val EXTRA_MIC = "mic_audio"

        const val EXTRA_RECORDING = "recording"
        const val EXTRA_BUSY = "busy"
        const val EXTRA_MESSAGE = "message"

        private const val CHANNEL_ID = "grabacion"
        private const val NOTIF_ID = 1

        @Volatile
        var isRecording = false

        @Volatile
        var isBusy = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var engine: ScreenRecorderEngine? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(intent)
            ACTION_STOP -> stopRecording()
            else -> if (!isRecording) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ----------------------------------------------------------------- inicio

    private fun startRecording(intent: Intent) {
        if (isRecording || isBusy) return

        val internal = intent.getBooleanExtra(EXTRA_INTERNAL, false)
        val mic = intent.getBooleanExtra(EXTRA_MIC, false)

        // 1) Hay que pasar a primer plano ANTES de obtener la MediaProjection.
        createChannel()
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 30 && (internal || mic)) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (e: Exception) {
            fail("No se pudo iniciar la grabación: ${e.message}")
            return
        }

        try {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
                ?: throw IllegalStateException("Falta el permiso de captura")

            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(resultCode, data)
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    // El sistema (o el usuario desde la barra de estado) cortó la captura.
                    handler.post { stopRecording() }
                }
            }
            proj.registerCallback(cb, handler)
            projection = proj
            projectionCallback = cb

            // 2) Archivo de salida en la Galería (Películas/GrabadorPantalla).
            val name = "Grabacion_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GrabadorPantalla")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("No se pudo crear el archivo")
            outputUri = uri
            val descriptor = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("No se pudo abrir el archivo")
            pfd = descriptor

            // 3) Motor de grabación.
            val (w, h, dpi) = computeSize()
            val eng = ScreenRecorderEngine(proj, w, h, dpi, internal, mic, descriptor.fileDescriptor)
            eng.start()
            engine = eng

            isRecording = true
            broadcast(true, false, "🔴 Grabando · ${eng.audioSummary}")
        } catch (e: Exception) {
            cleanupAfterFailure()
            fail("No se pudo iniciar la grabación: ${e.message}")
        }
    }

    // ------------------------------------------------------------------- stop

    private fun stopRecording() {
        if (!isRecording || isBusy) return
        isBusy = true
        isRecording = false
        broadcast(false, true, "Guardando video…")

        Thread {
            var saved = false
            try {
                engine?.stop()
                saved = engine?.wroteData == true
            } catch (_: Exception) {
            }
            try {
                projectionCallback?.let { projection?.unregisterCallback(it) }
                projection?.stop()
            } catch (_: Exception) {
            }
            try { pfd?.close() } catch (_: Exception) {}

            val uri = outputUri
            try {
                if (uri != null) {
                    if (saved) {
                        val done = ContentValues().apply {
                            put(MediaStore.Video.Media.IS_PENDING, 0)
                        }
                        contentResolver.update(uri, done, null, null)
                    } else {
                        contentResolver.delete(uri, null, null)
                    }
                }
            } catch (_: Exception) {
            }

            val summary = engine?.audioSummary
            handler.post {
                engine = null
                projection = null
                projectionCallback = null
                pfd = null
                outputUri = null
                isBusy = false
                val msg = if (saved) {
                    "✅ Video guardado en Películas/GrabadorPantalla ($summary)"
                } else {
                    "No se grabó nada (la grabación fue demasiado corta)"
                }
                broadcast(false, false, msg)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }.start()
    }

    private fun cleanupAfterFailure() {
        try { engine?.stop() } catch (_: Exception) {}
        try {
            projectionCallback?.let { projection?.unregisterCallback(it) }
            projection?.stop()
        } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        try { outputUri?.let { contentResolver.delete(it, null, null) } } catch (_: Exception) {}
        engine = null
        projection = null
        projectionCallback = null
        pfd = null
        outputUri = null
    }

    private fun fail(message: String) {
        isRecording = false
        isBusy = false
        broadcast(false, false, message)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (isRecording) {
            // Por si el sistema mata el servicio: cerrar el archivo lo mejor posible.
            try { engine?.stop() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            try {
                outputUri?.let {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    contentResolver.update(it, done, null, null)
                }
            } catch (_: Exception) {}
            isRecording = false
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- helpers

    /** Devuelve (ancho, alto, dpi) con el lado largo limitado a 1920 y múltiplos de 16. */
    @Suppress("DEPRECATION")
    private fun computeSize(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        display.getRealMetrics(dm)
        val scale = min(1f, 1920f / max(dm.widthPixels, dm.heightPixels))
        val w = max(16, (dm.widthPixels * scale).toInt() / 16 * 16)
        val h = max(16, (dm.heightPixels * scale).toInt() / 16 * 16)
        return Triple(w, h, dm.densityDpi)
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notif_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openPi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(R.drawable.ic_stat_rec, getString(R.string.notif_stop), stopPi)
            .build()
    }

    private fun broadcast(recording: Boolean, busy: Boolean, message: String?) {
        sendBroadcast(
            Intent(ACTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_RECORDING, recording)
                .putExtra(EXTRA_BUSY, busy)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }
}
