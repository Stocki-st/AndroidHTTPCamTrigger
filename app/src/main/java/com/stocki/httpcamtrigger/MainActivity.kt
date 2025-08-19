package com.stocki.httpcamtrigger

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.core.app.ActivityCompat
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

/* api 21 support */
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

class MainActivity : ComponentActivity() {

    private lateinit var imageCapture: ImageCapture
    private lateinit var videoCapture: VideoCapture<Recorder>
    private var recording: androidx.camera.video.Recording? = null
    private lateinit var cameraExecutor: ExecutorService

    private fun getMainThreadExecutor(): Executor {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) { // P is API 28
            ContextCompat.getMainExecutor(this)
        } else {
            HandlerExecutor()
        }
    }

    // Helper class for older APIs
    private class HandlerExecutor : Executor {
        private val handler = Handler(Looper.getMainLooper())
        override fun execute(command: Runnable) {
            handler.post(command)
        }
    }
    }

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

        server.post("/video", HttpServerRequestCallback { _, response ->
            if (recording == null) {
                takeVideo(response)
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

    private fun takeVideo(response: AsyncHttpServerResponse) {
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

        recording = videoCapture.output
            .prepareRecording(this, outputOptions)
            .start(ContextCompat.getMainExecutor(this)) { recordEvent ->
                when (recordEvent) {
                    is androidx.camera.video.VideoRecordEvent.Start -> {
                        Toast.makeText(applicationContext, "Videoaufnahme gestartet", Toast.LENGTH_SHORT).show()
                        Log.d("CameraX", "Videoaufnahme gestartet: ${videoFile.absolutePath}")
                        response.send("Videoaufnahme gestartet: ${videoFile.name}")
                    }
                    is androidx.camera.video.VideoRecordEvent.Finalize -> {
                        if (!recordEvent.hasError()) {
                            Toast.makeText(applicationContext, "Video gespeichert: ${recordEvent.outputResults.outputUri}", Toast.LENGTH_SHORT).show()
                            Log.d("CameraX", "Video gespeichert: ${recordEvent.outputResults.outputUri}")
                        } else {
                            recording?.close()
                            recording = null
                            Log.e("CameraX", "Videoaufnahme fehlgeschlagen: ${recordEvent.error}")
                            Toast.makeText(applicationContext, "Fehler bei der Videoaufnahme", Toast.LENGTH_SHORT).show()
                        }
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

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }
}
