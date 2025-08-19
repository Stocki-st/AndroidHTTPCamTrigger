package com.stocki.httpcamtrigger

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent

import androidx.core.content.ContextCompat
import com.koushikdutta.async.http.server.AsyncHttpServer
import com.koushikdutta.async.http.server.HttpServerRequestCallback
import com.koushikdutta.async.http.server.AsyncHttpServerResponse
import java.io.File
import java.lang.Thread.sleep
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var imageCapture: ImageCapture
    private lateinit var videoCapture: VideoCapture<Recorder>
    private var recording: androidx.camera.video.Recording? = null
    private lateinit var cameraExecutor: ExecutorService

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted: Boolean ->
            if (isGranted) {
                startCamera()
            } else {
                Toast.makeText(this, "Kamerazugriff verweigert", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            startCamera()

        }

        startHttpServer()
        cameraExecutor = Executors.newSingleThreadExecutor()
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(null) // Kein Preview nötig
            }

            imageCapture = ImageCapture.Builder().build()
            val recorder = Recorder.Builder().build()
            videoCapture = VideoCapture.withOutput(recorder)

            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    this, cameraSelector, preview, imageCapture, videoCapture
                )
                Log.i("CameraX", "Kamera gebunden")
            } catch (exc: Exception) {
                Log.e("CameraX", "Kamera-Bindung fehlgeschlagen", exc)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startHttpServer() {
        val server = AsyncHttpServer()
        server.listen(8080)

        server.post("/trigger", HttpServerRequestCallback { _, response ->
            takePhoto(response)
        })

        server.post("/video/toggle", HttpServerRequestCallback { _, response ->
            if (recording == null) {
                startVideo(response)
            } else {
                stopVideo(response)
            }
        })

        server.post("/video/fixedduration", HttpServerRequestCallback { _, response ->
            if (recording == null) {
                takeFixedDurationVideo(response)
            } else {
                stopVideo(response)
            }
        })

        server.post("/series", HttpServerRequestCallback { _, response ->
            for (i in 1..5) {
                takePhoto(response)
                sleep(350)
            }
        })


        Log.i("HTTPServer", "HTTP-Server läuft auf Port 8080")
    }

    private fun takePhoto(response: AsyncHttpServerResponse) {
        val photoFile = File(
            externalMediaDirs.first(),
            SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.GERMANY)
                .format(System.currentTimeMillis()) + ".jpg"
        )

        val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()

        imageCapture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onError(exc: ImageCaptureException) {
                    Log.e("CameraX", "Photo capture failed: ${exc.message}", exc)
                    Toast.makeText(applicationContext, "Fehler beim Aufnehmen", Toast.LENGTH_SHORT).show()
                    response.send("Fehler beim Aufnehmen")
                }

                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    Toast.makeText(applicationContext, "Foto gespeichert: ${photoFile.absolutePath}", Toast.LENGTH_SHORT).show()
                    Log.d("CameraX", "Foto gespeichert: ${photoFile.absolutePath}")
                    response.send("Foto gespeichert: ${photoFile.name}")
                }
            }
        )
    }

    private fun startVideo(response: AsyncHttpServerResponse) {
        val videoFile = File(
            externalMediaDirs.first(),
            SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.GERMANY)
                .format(System.currentTimeMillis()) + ".mp4"
        )

        val outputOptions = MediaStoreOutputOptions.Builder(
            contentResolver,
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, videoFile.name)
            })
            .build()

        // Ensure there's no active recording from a previous attempt that wasn't stopped
        if (recording != null) {
            Log.w("CameraX", "takeVideo called while a recording might still be active. Stopping previous.")
            recording?.stop()
            recording = null
        }

        recording = videoCapture.output
            .prepareRecording(this, outputOptions)
            .apply {
                // If you need to enable audio, uncomment the following line and ensure
                // you have the RECORD_AUDIO permission requested and granted.
                // withAudioEnabled()
            }
            .start(ContextCompat.getMainExecutor(this)) { recordEvent ->
                when (recordEvent) {
                    is androidx.camera.video.VideoRecordEvent.Start -> {
                        Toast.makeText(applicationContext, "Videoaufnahme gestartet", Toast.LENGTH_SHORT).show()
                        Log.d("CameraX", "Videoaufnahme gestartet: ${videoFile.absolutePath}")
                        response.send("Videoaufnahme gestartet: ${videoFile.name}")

                        // --- Automatically stop recording after 10 seconds ---
                        Handler(Looper.getMainLooper()).postDelayed({
                            // Check if this specific recording is still active
                            // This check is important if a new recording was started quickly
                            // and this delayed task is for an older, already stopped recording.
                            if (recording != null && recordEvent.recordingStats.numBytesRecorded >= 0 /* Check if it actually started */) {
                                Log.i("CameraX", "Automatisch Videoaufnahme nach 10 Sekunden gestoppt.")
                                Toast.makeText(applicationContext, "Videoaufnahme automatisch nach 10s gestoppt", Toast.LENGTH_SHORT).show()
                                recording?.stop() // This will trigger the Finalize event
                                // recording = null; // Let the Finalize event handle setting recording to null on success
                            }
                        }, 10000) // 10000 milliseconds = 10 seconds
                        // --- End of automatic stop ---
                    }
                    is androidx.camera.video.VideoRecordEvent.Finalize -> {
                        if (!recordEvent.hasError()) {
                            Toast.makeText(applicationContext, "Video gespeichert: ${recordEvent.outputResults.outputUri}", Toast.LENGTH_SHORT).show()
                            Log.d("CameraX", "Video gespeichert: ${recordEvent.outputResults.outputUri}")
                            // Optionally, send another HTTP response or log that it was auto-stopped if you want to distinguish
                        } else {
                            // If an error occurred (even during auto-stop), log it
                            Log.e("CameraX", "Videoaufnahme fehlgeschlagen: ${recordEvent.error}, Output URI: ${recordEvent.outputResults.outputUri}")
                            Toast.makeText(applicationContext, "Fehler bei der Videoaufnahme: ${recordEvent.error}", Toast.LENGTH_LONG).show()
                        }
                        // Always clear the recording session on finalize
                        recording?.close() // Ensure resources are released
                        recording = null
                    }
                    is androidx.camera.video.VideoRecordEvent.Status -> {
                        // You can log ongoing recording status if needed
                        // val stats = recordEvent.recordingStats
                        // Log.d("CameraX", "Recording: ${stats.numBytesRecorded} bytes, ${stats.recordedDurationNanos / 1_000_000_000.0} seconds")
                    }
                }
            }
    }


    private fun stopVideo(response: AsyncHttpServerResponse) {
        recording?.stop()
        recording = null
        response.send("Videoaufnahme gestoppt")
        Log.d("CameraX", "Videoaufnahme gestoppt")
        Toast.makeText(applicationContext, "Videoaufnahme gestoppt", Toast.LENGTH_SHORT).show()
    }


    private fun takeFixedDurationVideo(response: AsyncHttpServerResponse) {
        val videoFile = File(
            externalMediaDirs.first(),
            SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.GERMANY).format(System.currentTimeMillis()) + ".mp4"
        )

        val outputOptions = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, videoFile.name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4") // Set MIME type
            })
            .build()

        if (recording != null) {
            Log.w("CameraX", "takeVideo called while a recording might still be active. Stopping previous.")
            recording?.stop()
            recording = null
        }

        recording = videoCapture.output
            .prepareRecording(this, outputOptions)
            .apply {
                // Uncomment if audio is needed
                // withAudioEnabled()
            }
            .start(ContextCompat.getMainExecutor(this)) { recordEvent ->
                when (recordEvent) {
                    is VideoRecordEvent.Start -> {
                        Toast.makeText(applicationContext, "Videoaufnahme gestartet", Toast.LENGTH_SHORT).show()
                        Log.d("CameraX", "Videoaufnahme gestartet: ${videoFile.absolutePath}")
                        response.send("Videoaufnahme gestartet: ${videoFile.name}")

                        Handler(Looper.getMainLooper()).postDelayed({
                            if (recording != null && recordEvent.recordingStats.numBytesRecorded >= 0) {
                                Log.i("CameraX", "Automatisch Videoaufnahme nach 10 Sekunden gestoppt.")
                                Toast.makeText(applicationContext, "Videoaufnahme automatisch nach 10s gestoppt", Toast.LENGTH_SHORT).show()
                                recording?.stop()
                            }
                        }, 10000)
                    }
                    is VideoRecordEvent.Finalize -> {
                        if (!recordEvent.hasError()) {
                            Toast.makeText(applicationContext, "Video gespeichert: ${recordEvent.outputResults.outputUri}", Toast.LENGTH_SHORT).show()
                            Log.d("CameraX", "Video gespeichert: ${recordEvent.outputResults.outputUri}")
                        } else {
                            Log.e("CameraX", "Videoaufnahme fehlgeschlagen: ${recordEvent.error}, Output URI: ${recordEvent.outputResults.outputUri}")
                            Toast.makeText(applicationContext, "Fehler bei der Videoaufnahme: ${recordEvent.error}", Toast.LENGTH_LONG).show()
                        }
                        recording?.close()
                        recording = null
                    }
                    is VideoRecordEvent.Status -> {
                        // Optional: Log ongoing recording status
                    }
                }
            }
    }


    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
