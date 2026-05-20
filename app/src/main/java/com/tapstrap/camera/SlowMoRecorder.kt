package com.tapstrap.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.*
import android.media.MediaRecorder
import android.net.Uri
import android.provider.MediaStore
import android.util.Range
import android.view.Surface
import android.view.View
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

class SlowMoRecorder(
    private val context: Context,
    private val cameraManager: CameraManager,
    private val previewSurface: Surface,
    private val serverUrl: String
) {
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var isRecorderStarted = false
    private var lastUri: Uri? = null
    private var lastExposureTime: Long = 0L
    private var lastSensitivity: Int = 0
    private var lockedFocusDistance: Float = 0f
    private var isHighSpeed = false
    private var lslCamStart: Double = 0.0   // t1 = LSL de la première frame
    private var lslCamStop: Double  = 0.0   // t4 = LSL du stop

    // ── Références injectées depuis MainActivity ───────────────────────────
    // flashOverlayRef : View blanche par-dessus la preview (android:id="@+id/flash_overlay")
    // mainScope       : CoroutineScope du thread UI pour afficher le flash
    var flashOverlayRef: View? = null
    var mainScope: CoroutineScope? = null

    // ── Clock sync ────────────────────────────────────────────────────────────
    // lslOffset : tel que local_clock_flask ≈ System.nanoTime()/1e9 + lslOffset
    // Mesuré via syncLslClock() (NTP simplifié Android↔Flask)
    @Volatile var lslOffset: Double = 0.0
    @Volatile var lslSynced: Boolean = false

    // ── Première frame ────────────────────────────────────────────────────────
    @Volatile private var firstFrameCaptured = false

    var currentFps: Int = 120
    var currentWidth: Int = 1920
    var currentHeight: Int = 1080
    var zoomRatio: Float = 1.0f
    var isoMode: String = "default"
    var manualIso: Int = 800
    val availableFpsModes = mutableListOf<Int>()

    // ────────────────────────────────────────────────────────────────────────
    //  Conversion horloge Android → LSL Flask
    //
    //  System.nanoTime() est en nanosecondes (CLOCK_MONOTONIC depuis le boot).
    //  local_clock() Flask est en secondes depuis le boot du PC.
    //  syncLslClock() mesure l'offset entre les deux via NTP simplifié HTTP.
    // ────────────────────────────────────────────────────────────────────────
    fun nanoToLsl(nanoTime: Long): Double = nanoTime / 1_000_000_000.0 + lslOffset

    // ────────────────────────────────────────────────────────────────────────
    //  syncLslClock — NTP simplifié Android↔Flask
    //
    //  Fait N allers-retours HTTP vers /api/lsl_sync.
    //  Garde la mesure avec le RTT le plus faible (= moins de jitter réseau).
    //  Résultat : lslOffset tel que nanoToLsl(System.nanoTime()) ≈ local_clock() Flask.
    // ────────────────────────────────────────────────────────────────────────
    suspend fun syncLslClock(samples: Int = 10) = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        var bestRtt    = Double.MAX_VALUE
        var bestOffset = 0.0

        repeat(samples) {
            try {
                val tSendNano = System.nanoTime()
                val resp      = client.newCall(
                    Request.Builder().url("$serverUrl/api/lsl_sync").get().build()
                ).execute()
                val tRecvNano = System.nanoTime()

                val body   = resp.body?.string() ?: return@repeat
                val json   = org.json.JSONObject(body)
                val tFlask = json.getDouble("lsl_now")

                val rtt    = (tRecvNano - tSendNano) / 1_000_000_000.0
                val tMid   = tSendNano / 1_000_000_000.0 + rtt / 2.0
                val offset = tFlask - tMid

                android.util.Log.d("TAPSTRAP_LSL",
                    "sync: rtt=${(rtt*1000).toInt()}ms  offset=${"%.6f".format(offset)}")

                if (rtt < bestRtt) { bestRtt = rtt; bestOffset = offset }
            } catch (e: Exception) {
                android.util.Log.w("TAPSTRAP_LSL", "sync sample failed: ${e.message}")
            }
            Thread.sleep(50)
        }

        if (bestRtt < Double.MAX_VALUE) {
            lslOffset = bestOffset
            lslSynced = true
            android.util.Log.d("TAPSTRAP_LSL",
                "✓ LSL sync OK — offset=${"%.6f".format(lslOffset)}" +
                        "  bestRtt=${(bestRtt*1000).toInt()}ms")
        } else {
            android.util.Log.e("TAPSTRAP_LSL", "✗ LSL sync FAILED")
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  startFlashServer — mini serveur HTTP sur le port 5001
    //
    //  Flask envoie POST http://[android_ip]:5001/flash au moment EXACT
    //  où local_clock() = t2 (START). Android reçoit la commande et affiche
    //  l'overlay blanc pendant exactement 1 frame dans la vidéo.
    //
    //  Latence : RTT WiFi local (~1-2ms) vs jitter poll Android (±200ms).
    //  → beaucoup plus précis que détecter le START via pollServerState().
    //
    //  Le timestamp LSL du flash = t2 Flask → ancre parfaite pour
    //  synchroniser vidéo et CSV.
    // ────────────────────────────────────────────────────────────────────────
    fun startFlashServer() {
        Thread {
            try {
                val server = java.net.ServerSocket(5001)
                android.util.Log.d("TAPSTRAP_FLASH", "Flash server écoute sur :5001")
                while (true) {
                    val sock = server.accept()
                    Thread {
                        try {
                            // Lire la requête HTTP minimalement (évite le reset TCP)
                            val reader = sock.getInputStream().bufferedReader()
                            val firstLine = reader.readLine() ?: ""
                            // Vider les headers sans bloquer
                            var line = firstLine
                            while (line.isNotEmpty()) {
                                line = reader.readLine() ?: break
                            }
                            // Répondre immédiatement
                            sock.outputStream.write(
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray()
                            )
                            sock.outputStream.flush()
                            sock.close()

                            android.util.Log.d("TAPSTRAP_FLASH", "⚡ Flash reçu de Flask")
                            triggerFlashOverlay()
                        } catch (e: Exception) {
                            android.util.Log.w("TAPSTRAP_FLASH", "Flash conn error: ${e.message}")
                        }
                    }.start()
                }
            } catch (e: Exception) {
                android.util.Log.e("TAPSTRAP_FLASH", "Flash server error: ${e.message}")
            }
        }.apply { isDaemon = true; start() }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  triggerFlashOverlay — affiche l'overlay blanc pendant 1 frame
    //
    //  Doit s'exécuter sur le thread UI. La View blanche est par-dessus la
    //  SurfaceView de preview, donc elle est capturée dans la vidéo car
    //  MediaRecorder capture la surface de preview.
    //
    //  Durée : 1000ms / fps = 8.3ms à 120fps = exactement 1 frame.
    // ────────────────────────────────────────────────────────────────────────
    private fun triggerFlashOverlay() {
        val overlay = flashOverlayRef ?: run {
            android.util.Log.w("TAPSTRAP_FLASH", "flashOverlayRef non défini")
            return
        }
        val scope = mainScope ?: run {
            android.util.Log.w("TAPSTRAP_FLASH", "mainScope non défini")
            return
        }
        scope.launch(Dispatchers.Main) {
            overlay.visibility = View.VISIBLE
            delay(1000L / currentFps)   // 1 frame exactement
            overlay.visibility = View.GONE
            android.util.Log.d("TAPSTRAP_FLASH",
                "Flash affiché ${1000L / currentFps}ms (1 frame à ${currentFps}fps)")
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  openCamera
    // ────────────────────────────────────────────────────────────────────────
    suspend fun openCamera() {
        cameraManager.cameraIdList.forEach { id ->
            val chars   = cameraManager.getCameraCharacteristics(id)
            val facing  = chars.get(CameraCharacteristics.LENS_FACING)
            val ranges  = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val maxFps  = ranges?.maxByOrNull { it.upper }?.upper ?: 0
            val configs = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            android.util.Log.d("TAPSTRAP_CAM",
                "ID=$id facing=$facing maxFps=$maxFps HS=${configs?.highSpeedVideoSizes?.toList()}")
        }

        val camId = cameraManager.cameraIdList.first { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }

        val chars     = cameraManager.getCameraCharacteristics(camId)
        val configs   = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)

        availableFpsModes.clear()
        fpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper))
                availableFpsModes.add(range.upper)
        }
        configs?.highSpeedVideoFpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper))
                availableFpsModes.add(range.upper)
        }
        availableFpsModes.sort()
        android.util.Log.d("TAPSTRAP_FPS", "Modes: $availableFpsModes")

        setFps(120)
        setResolution(1920, 1080)

        withContext(Dispatchers.Main) {
            try {
                cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        cameraDevice = cam
                        android.util.Log.d("TAPSTRAP", "Camera ouverte OK")
                    }
                    override fun onDisconnected(cam: CameraDevice) {
                        cam.close(); cameraDevice = null
                    }
                    override fun onError(cam: CameraDevice, e: Int) {
                        cam.close(); cameraDevice = null
                    }
                }, null)
            } catch (e: SecurityException) { throw e }
        }

        var waited = 0
        while (cameraDevice == null && waited < 3000) { delay(100); waited += 100 }
        if (cameraDevice == null) throw Exception("Camera timeout")
        startPreview()
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Setters
    // ────────────────────────────────────────────────────────────────────────
    fun setFps(fps: Int) {
        currentFps  = fps
        isHighSpeed = fps >= 120
    }

    fun setResolution(width: Int, height: Int) {
        currentWidth  = width
        currentHeight = height
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Preview
    // ────────────────────────────────────────────────────────────────────────
    fun startPreview() {
        val cam = cameraDevice ?: return
        session?.close()
        session = null

        cam.createCaptureSession(
            listOf(previewSurface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                        }
                        s.setRepeatingRequest(req.build(),
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    s: CameraCaptureSession,
                                    r: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                                        ?.let { lastExposureTime = it }
                                    result.get(CaptureResult.SENSOR_SENSITIVITY)
                                        ?.let { lastSensitivity = it }
                                    result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                                        ?.let { lockedFocusDistance = it }
                                }
                            }, null)
                        android.util.Log.d("TAPSTRAP", "Preview demarree")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "Preview failed: ${e.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {}
            }, null
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Lock focus
    // ────────────────────────────────────────────────────────────────────────
    private suspend fun lockFocusAndWait(): Float {
        val currentSession = session ?: return lockedFocusDistance
        val cam = cameraDevice ?: return lockedFocusDistance

        return suspendCancellableCoroutine { cont ->
            try {
                val lockReq = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER,
                        CaptureRequest.CONTROL_AF_TRIGGER_START)
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                }
                currentSession.capture(lockReq.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            s: CameraCaptureSession,
                            r: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                                ?.let { lockedFocusDistance = it }
                            if (cont.isActive) cont.resume(lockedFocusDistance)
                        }
                        override fun onCaptureFailed(
                            s: CameraCaptureSession,
                            r: CaptureRequest,
                            f: CaptureFailure
                        ) {
                            if (cont.isActive) cont.resume(lockedFocusDistance)
                        }
                    }, null)
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(lockedFocusDistance)
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Callback première frame — t1
    //
    //  onCaptureStarted se déclenche quand le driver caméra commence
    //  à exposer la frame. C'est le moment le plus proche possible de
    //  la première frame réellement encodée dans le MP4.
    //
    //  lslCamStart = t1 en LSL Flask (via nanoToLsl + offset NTP mesuré).
    //  Biais empirique mesuré : t1sys est ~16ms en avance sur la vraie
    //  première frame encodée (délai pipeline encodeur H264).
    //  Mais l'ancre principale reste le flash blanc déclenché par Flask
    //  au moment de t2, détectable via OpenCV en post-processing.
    // ────────────────────────────────────────────────────────────────────────
    private val firstFrameCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            timestamp: Long,
            frameNumber: Long
        ) {
            if (!firstFrameCaptured && isRecorderStarted) {
                firstFrameCaptured = true

                val nanoNow  = System.nanoTime()
                val lslNow   = nanoToLsl(nanoNow)
                lslCamStart  = lslNow

                android.util.Log.d(
                    "TAPSTRAP_LSL",
                    "🎬 PREMIÈRE FRAME  t1=${"%.6f".format(lslNow)}" +
                            "  offset=${"%.6f".format(lslOffset)}" +
                            "  frame#$frameNumber"
                )

                sendFirstFrameTimestamp(lslNow)
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Envoi HTTP du t1 à Flask (non bloquant)
    // ────────────────────────────────────────────────────────────────────────
    private fun sendFirstFrameTimestamp(lslTimestamp: Double) {
        Thread {
            try {
                val body = okhttp3.FormBody.Builder()
                    .add("lsl_cam_start", "%.9f".format(lslTimestamp))
                    .build()
                OkHttpClient().newCall(
                    Request.Builder()
                        .url("$serverUrl/api/cam_first_frame_ts")
                        .post(body)
                        .build()
                ).execute().close()
                android.util.Log.d("TAPSTRAP_LSL",
                    "✓ first_frame_ts envoyé: ${"%.6f".format(lslTimestamp)}")
            } catch (e: Exception) {
                android.util.Log.e("TAPSTRAP_LSL",
                    "✗ sendFirstFrameTs error: ${e.message}")
            }
        }.start()
    }

    // ────────────────────────────────────────────────────────────────────────
    //  startRecording
    // ────────────────────────────────────────────────────────────────────────
    suspend fun startRecording(gestureName: String) {
        if (cameraDevice == null) return

        lockFocusAndWait()

        isRecorderStarted  = false
        firstFrameCaptured = false
        lastUri            = null
        recorderSurface    = null
        lslCamStart        = 0.0
        lslCamStop         = 0.0

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,
                "tapstrap_${gestureName}_${currentFps}fps_${ts}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/TapStrap")
        }
        val uri = context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        ) ?: return
        lastUri = uri

        try {
            recorder = MediaRecorder(context).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(
                    context.contentResolver.openFileDescriptor(uri, "w")!!.fileDescriptor
                )
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setVideoSize(currentWidth, currentHeight)
                setVideoFrameRate(currentFps)
                setVideoEncodingBitRate(60_000_000)
                setCaptureRate(currentFps.toDouble())
                prepare()
            }
            recorderSurface = recorder!!.surface
        } catch (e: Exception) {
            android.util.Log.e("TAPSTRAP", "MediaRecorder FAILED: ${e.message}")
            recorder = null
            startPreview()
            return
        }

        session?.close()
        session = null
        if (isHighSpeed) startHighSpeedSession() else startNormalSession()
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Session normale (≤ 60 fps)
    // ────────────────────────────────────────────────────────────────────────
    private fun startNormalSession() {
        cameraDevice?.createCaptureSession(
            listOf(previewSurface, recorderSurface!!),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = cameraDevice!!.createCaptureRequest(
                            CameraDevice.TEMPLATE_RECORD
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(recorderSurface!!)
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistance)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(currentFps, currentFps))
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                        }
                        recorder!!.start()
                        isRecorderStarted = true
                        s.setRepeatingRequest(req.build(), firstFrameCallback, null)
                        android.util.Log.d("TAPSTRAP", "Normal session started")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "Normal session failed: ${e.message}")
                        startPreview()
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { startPreview() }
            }, null
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Session high-speed (120 / 240 fps)
    // ────────────────────────────────────────────────────────────────────────
    private fun startHighSpeedSession() {
        val maxExposureNs = 1_000_000_000L / currentFps
        val exposureNs: Long
        val isoFinal: Int
        val useManualExposure: Boolean

        when (isoMode) {
            "default" -> {
                exposureNs = maxExposureNs; isoFinal = 800; useManualExposure = false
            }
            "auto" -> {
                val ratio   = if (lastExposureTime > 0)
                    lastExposureTime.toFloat() / maxExposureNs else 4f
                val isoBase = if (lastSensitivity > 0) lastSensitivity else 400
                exposureNs        = maxExposureNs
                isoFinal          = (isoBase * ratio * 1.3f).toInt().coerceIn(100, 12800)
                useManualExposure = true
            }
            else -> {
                exposureNs = maxExposureNs; isoFinal = manualIso; useManualExposure = true
            }
        }

        cameraDevice?.createConstrainedHighSpeedCaptureSession(
            listOf(previewSurface, recorderSurface!!),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val hs  = s as CameraConstrainedHighSpeedCaptureSession
                        val req = cameraDevice!!.createCaptureRequest(
                            CameraDevice.TEMPLATE_RECORD
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(recorderSurface!!)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(currentFps, currentFps))
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistance)
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                            if (useManualExposure) {
                                set(CaptureRequest.CONTROL_AE_MODE,
                                    CaptureRequest.CONTROL_AE_MODE_OFF)
                                set(CaptureRequest.CONTROL_MODE,
                                    CaptureRequest.CONTROL_MODE_OFF)
                                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                                set(CaptureRequest.SENSOR_SENSITIVITY, isoFinal)
                            } else {
                                set(CaptureRequest.CONTROL_AE_MODE,
                                    CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_MODE,
                                    CaptureRequest.CONTROL_MODE_AUTO)
                            }
                        }
                        recorder!!.start()
                        isRecorderStarted = true
                        s.setRepeatingBurst(
                            hs.createHighSpeedRequestList(req.build()),
                            firstFrameCallback,
                            null
                        )
                        android.util.Log.d("TAPSTRAP", "HighSpeed OK ${currentFps}fps")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "HighSpeed failed: ${e.message}")
                        startPreview()
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { startPreview() }
            }, null
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    //  stopAndUpload
    // ────────────────────────────────────────────────────────────────────────
    suspend fun stopAndUpload(gestureName: String, rep: Int): Boolean {
        var waited = 0
        while (!isRecorderStarted && waited < 2000) { delay(100); waited += 100 }

        lslCamStop = nanoToLsl(System.nanoTime())
        android.util.Log.d("TAPSTRAP_LSL", "t4 camStop=${"%.6f".format(lslCamStop)}")

        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        session = null

        if (isRecorderStarted) {
            try { recorder?.stop() } catch (e: Exception) {
                android.util.Log.e("TAPSTRAP", "stop error: ${e.message}")
            }
        }

        recorder?.release()
        recorder          = null
        recorderSurface   = null
        isRecorderStarted = false

        startPreview()

        val uri = lastUri ?: return true

        return withContext(Dispatchers.IO) {
            try {
                val stream = context.contentResolver.openInputStream(uri)
                    ?: return@withContext false
                val bytes  = stream.readBytes()
                stream.close()

                val ts       = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val filename = "tapstrap_${gestureName}_rep${rep+1}_${currentFps}fps_${ts}.mp4"

                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("video", filename,
                        bytes.toRequestBody("video/mp4".toMediaType()))
                    .addFormDataPart("gesture",      gestureName)
                    .addFormDataPart("rep",          (rep + 1).toString())
                    .addFormDataPart("fps",          currentFps.toString())
                    .addFormDataPart("lsl_cam_start","%.9f".format(lslCamStart))
                    .addFormDataPart("lsl_cam_stop", "%.9f".format(lslCamStop))
                    .build()

                android.util.Log.d("TAPSTRAP_LSL",
                    "upload t1=${"%.6f".format(lslCamStart)}  t4=${"%.6f".format(lslCamStop)}")

                val resp = OkHttpClient().newCall(
                    Request.Builder()
                        .url("$serverUrl/api/upload_video")
                        .post(body).build()
                ).execute()

                resp.isSuccessful
            } catch (e: Exception) {
                android.util.Log.e("TAPSTRAP", "Upload erreur: ${e.message}")
                false
            }
        }
    }
}