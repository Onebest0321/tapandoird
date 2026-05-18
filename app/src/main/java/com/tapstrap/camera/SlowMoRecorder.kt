package com.tapstrap.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.*
import android.media.MediaRecorder
import android.net.Uri
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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

    var currentFps: Int = 120
    var currentWidth: Int = 1920
    var currentHeight: Int = 1080
    var zoomRatio: Float = 1.0f
    var isoMode: String = "default"
    var manualIso: Int = 800
    val availableFpsModes = mutableListOf<Int>()

    suspend fun openCamera() {
        cameraManager.cameraIdList.forEach { id ->
            val chars   = cameraManager.getCameraCharacteristics(id)
            val facing  = chars.get(CameraCharacteristics.LENS_FACING)
            val ranges  = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val maxFps  = ranges?.maxByOrNull { it.upper }?.upper ?: 0
            val configs = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val hsSizes = configs?.highSpeedVideoSizes
            val hsFps   = configs?.highSpeedVideoFpsRanges
            android.util.Log.d("TAPSTRAP_CAM",
                "ID=$id facing=$facing maxFps=$maxFps HS=${hsSizes?.toList()} hsFps=${hsFps?.toList()}")
        }

        val camId = cameraManager.cameraIdList.first { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }

        val chars   = cameraManager.getCameraCharacteristics(camId)
        val configs = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)

        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        android.util.Log.d("TAPSTRAP_ISO", "ISO range: $isoRange")

        availableFpsModes.clear()
        fpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper)) {
                availableFpsModes.add(range.upper)
            }
        }
        configs?.highSpeedVideoFpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper)) {
                availableFpsModes.add(range.upper)
            }
        }
        availableFpsModes.sort()
        android.util.Log.d("TAPSTRAP_FPS", "Modes disponibles: $availableFpsModes")

        setFps(120)
        setResolution(1920, 1080)

        withContext(Dispatchers.Main) {
            try {
                cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        cameraDevice = cam
                        android.util.Log.d("TAPSTRAP", "Camera ouverte OK ID=$camId")
                    }
                    override fun onDisconnected(cam: CameraDevice) {
                        android.util.Log.w("TAPSTRAP", "Camera deconnectee")
                        cam.close()
                        cameraDevice = null
                    }
                    override fun onError(cam: CameraDevice, e: Int) {
                        android.util.Log.e("TAPSTRAP", "Camera erreur: $e")
                        cam.close()
                        cameraDevice = null
                    }
                }, null)
            } catch (e: SecurityException) { throw e }
        }

        var waited = 0
        while (cameraDevice == null && waited < 3000) {
            delay(100)
            waited += 100
        }
        if (cameraDevice == null) throw Exception("Camera timeout")
        startPreview()
    }

    fun setFps(fps: Int) {
        currentFps  = fps
        isHighSpeed = fps >= 120
        android.util.Log.d("TAPSTRAP", "FPS: $fps highSpeed=$isHighSpeed")
    }

    fun setResolution(width: Int, height: Int) {
        currentWidth  = width
        currentHeight = height
        android.util.Log.d("TAPSTRAP", "Resolution: ${width}x${height}")
    }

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
                        val req = cam.createCaptureRequest(
                            CameraDevice.TEMPLATE_PREVIEW
                        ).apply {
                            addTarget(previewSurface)
                            // Preview : AF continu pour pouvoir vérifier la mise au point
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                        }

                        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                                    ?.let { lastExposureTime = it }
                                result.get(CaptureResult.SENSOR_SENSITIVITY)
                                    ?.let { lastSensitivity = it }
                                result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                                    ?.let { lockedFocusDistance = it }
                            }
                        }

                        s.setRepeatingRequest(req.build(), captureCallback, null)
                        android.util.Log.d("TAPSTRAP", "Preview demarree")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "Preview failed: ${e.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    android.util.Log.e("TAPSTRAP", "Preview config failed")
                }
            }, null
        )
    }

    // ── Lock focus et attendre confirmation ──────────────────────────────
    private suspend fun lockFocusAndWait(): Float {
        val currentSession = session ?: return lockedFocusDistance
        val cam = cameraDevice ?: return lockedFocusDistance

        return suspendCancellableCoroutine { cont ->
            try {
                val lockReq = cam.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW
                ).apply {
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
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val distance = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: lockedFocusDistance
                            lockedFocusDistance = distance
                            android.util.Log.d("TAPSTRAP", "Focus locked: $distance")
                            if (cont.isActive) cont.resume(distance)
                        }
                        override fun onCaptureFailed(
                            s: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            android.util.Log.w("TAPSTRAP", "Focus lock failed, using last: $lockedFocusDistance")
                            if (cont.isActive) cont.resume(lockedFocusDistance)
                        }
                    }, null)
            } catch (e: Exception) {
                android.util.Log.w("TAPSTRAP", "lockFocus exception: ${e.message}")
                if (cont.isActive) cont.resume(lockedFocusDistance)
            }
        }
    }

    suspend fun startRecording(gestureName: String) {
        if (cameraDevice == null) {
            android.util.Log.e("TAPSTRAP", "Camera pas prete")
            return
        }

        // ── Lock focus et attendre la réponse avant de démarrer ─────────
        val focusDistance = lockFocusAndWait()
        android.util.Log.d("TAPSTRAP", "Démarrage enregistrement avec focus=$focusDistance")

        isRecorderStarted = false
        lastUri           = null
        recorderSurface   = null

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME,
                "tapstrap_${gestureName}_${currentFps}fps_${ts}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/TapStrap")
        }
        val uri = context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        ) ?: run {
            android.util.Log.e("TAPSTRAP", "MediaStore insert failed")
            return
        }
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
            android.util.Log.d("TAPSTRAP",
                "MediaRecorder OK — ${currentFps}fps ${currentWidth}x${currentHeight}")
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
                            // Focus gelé à la distance capturée
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDistance)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(currentFps, currentFps))
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                        }
                        s.setRepeatingRequest(req.build(), null, null)
                        recorder!!.start()
                        isRecorderStarted = true
                        android.util.Log.d("TAPSTRAP", "Normal session started")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "Normal session failed: ${e.message}")
                        startPreview()
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    android.util.Log.e("TAPSTRAP", "Normal session config failed")
                    startPreview()
                }
            }, null
        )
    }

    private fun startHighSpeedSession() {
        val maxExposureNs = 1_000_000_000L / currentFps

        val exposureNs: Long
        val isoFinal: Int
        val useManualExposure: Boolean

        when (isoMode) {
            "default" -> {
                exposureNs        = maxExposureNs
                isoFinal          = 800
                useManualExposure = false
            }
            "auto" -> {
                val ratio  = if (lastExposureTime > 0)
                    lastExposureTime.toFloat() / maxExposureNs else 4f
                val isoBase = if (lastSensitivity > 0) lastSensitivity else 400
                exposureNs        = maxExposureNs
                isoFinal          = (isoBase * ratio * 1.3f).toInt().coerceIn(100, 12800)
                useManualExposure = true
                android.util.Log.d("TAPSTRAP_EXPO", "AUTO isoFinal=$isoFinal")
            }
            else -> {
                exposureNs        = maxExposureNs
                isoFinal          = manualIso
                useManualExposure = true
                android.util.Log.d("TAPSTRAP_EXPO", "MANUEL iso=$isoFinal")
            }
        }

        cameraDevice?.createConstrainedHighSpeedCaptureSession(
            listOf(previewSurface, recorderSurface!!),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val highSpeedSession = s as CameraConstrainedHighSpeedCaptureSession
                        val req = cameraDevice!!.createCaptureRequest(
                            CameraDevice.TEMPLATE_RECORD
                        ).apply {
                            addTarget(previewSurface)
                            addTarget(recorderSurface!!)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(currentFps, currentFps))
                            // Focus gelé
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
                        val burstRequests = highSpeedSession.createHighSpeedRequestList(req.build())
                        s.setRepeatingBurst(burstRequests, null, null)
                        recorder!!.start()
                        isRecorderStarted = true
                        android.util.Log.d("TAPSTRAP", "HighSpeed OK ${currentFps}fps mode=$isoMode")
                    } catch (e: Exception) {
                        android.util.Log.e("TAPSTRAP", "HighSpeed failed: ${e.message}")
                        startPreview()
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    android.util.Log.e("TAPSTRAP", "HighSpeed config failed")
                    startPreview()
                }
            }, null
        )
    }

    suspend fun stopAndUpload(gestureName: String, rep: Int): Boolean {
        var waited = 0
        while (!isRecorderStarted && waited < 2000) {
            delay(100)
            waited += 100
        }

        try { session?.stopRepeating() } catch (e: Exception) {}
        try { session?.close() } catch (e: Exception) {}
        session = null

        if (isRecorderStarted) {
            try {
                recorder?.stop()
                android.util.Log.d("TAPSTRAP", "Stop OK")
            } catch (e: Exception) {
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
                val stream   = context.contentResolver.openInputStream(uri) ?: return@withContext false
                val bytes    = stream.readBytes()
                stream.close()

                val ts       = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val filename = "tapstrap_${gestureName}_rep${rep + 1}_${currentFps}fps_${ts}.mp4"

                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("video", filename,
                        bytes.toRequestBody("video/mp4".toMediaType()))
                    .addFormDataPart("gesture", gestureName)
                    .addFormDataPart("rep", (rep + 1).toString())
                    .addFormDataPart("fps", currentFps.toString())
                    .build()

                val resp = OkHttpClient().newCall(
                    Request.Builder()
                        .url("$serverUrl/api/upload_video")
                        .post(body)
                        .build()
                ).execute()

                val ok = resp.isSuccessful
                android.util.Log.d("TAPSTRAP", "Upload: ${if (ok) "OK" else "FAILED ${resp.code}"}")
                ok
            } catch (e: Exception) {
                android.util.Log.e("TAPSTRAP", "Upload erreur: ${e.message}")
                false
            }
        }
    }
}