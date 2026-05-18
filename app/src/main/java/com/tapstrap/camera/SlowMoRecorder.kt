package com.tapstrap.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.*
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.*

class SlowMoRecorder(
    private val context: Context,
    private val cameraManager: CameraManager,
    private val previewSurface: Surface,
    private val serverUrl: String
) {

    var manualExposure: Long = -1L  // -1 = auto calculé
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    var isoMode: String = "default"  // "default", "auto", "manual"
    var manualIso: Int = 800
    private var recorderSurface: Surface? = null
    private var isRecorderStarted = false
    private var lastUri: Uri? = null
    private var lastExposureTime: Long = 0L
    private var lastSensitivity: Int = 0
    private var isHighSpeed = false
    var zoomRatio: Float = 1.0f

    var currentFps: Int = 30
    var currentWidth: Int = 1920
    var currentHeight: Int = 1080
    val availableFpsModes = mutableListOf<Int>()

    // Résolutions supportées en HighSpeed
    private val highSpeedSizes = mutableListOf<Size>()

    suspend fun openCamera() {
        // Logger et collecter tous les modes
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

        // Prend la caméra arrière (ID=0)
        val camId = cameraManager.cameraIdList.first { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }

        val chars   = cameraManager.getCameraCharacteristics(camId)
        val configs = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)

        // Collecte FPS normaux
        availableFpsModes.clear()
        fpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper)) {
                availableFpsModes.add(range.upper)
            }
        }

        // Collecte FPS HighSpeed
        highSpeedSizes.clear()
        configs?.highSpeedVideoSizes?.forEach { size ->
            highSpeedSizes.add(size)
        }
        configs?.highSpeedVideoFpsRanges?.forEach { range ->
            if (range.lower == range.upper && !availableFpsModes.contains(range.upper)) {
                availableFpsModes.add(range.upper)
            }
        }

        availableFpsModes.sort()
        android.util.Log.d("TAPSTRAP_FPS", "Modes disponibles: $availableFpsModes")

        // Par défaut 120fps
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
            } catch (e: SecurityException) {
                throw e
            }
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
        currentFps    = fps
        isHighSpeed   = fps >= 120
        android.util.Log.d("TAPSTRAP", "Mode: ${fps}fps ${currentWidth}x${currentHeight} highSpeed=$isHighSpeed")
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

        // La preview tourne toujours en mode normal (30fps)
        cam.createCaptureSession(
            listOf(previewSurface),

            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val req = cam.createCaptureRequest(
                            // Dans startPreview() et dans startNormalSession() et startHighSpeedSession()
                            // set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
                            CameraDevice.TEMPLATE_PREVIEW
                        ).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            // Dans startPreview() et dans startNormalSession() et startHighSpeedSession()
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

    fun startRecording(gestureName: String) {
        if (cameraDevice == null) {
            android.util.Log.e("TAPSTRAP", "Camera pas prete")
            return
        }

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

        if (isHighSpeed) {
            startHighSpeedSession()
        } else {
            startNormalSession()
        }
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
                            set(CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            set(CaptureRequest.CONTROL_AE_MODE,
                                CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                Range(currentFps, currentFps))
                            // Dans startPreview() et dans startNormalSession() et startHighSpeedSession()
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
                // Laisse le driver gérer — on met juste le FPS range
                exposureNs = maxExposureNs
                isoFinal   = 800  // valeur ignorée car on reste en AE auto
                useManualExposure = false
                android.util.Log.d("TAPSTRAP_EXPO", "Mode DEFAUT — driver gère l'expo")
            }
            "auto" -> {
                // Calcule depuis la preview
                val ratio  = if (lastExposureTime > 0)
                    lastExposureTime.toFloat() / maxExposureNs else 4f
                val isoBase = if (lastSensitivity > 0) lastSensitivity else 400
                exposureNs = maxExposureNs
                isoFinal   = (isoBase * ratio * 1.3f).toInt().coerceIn(100, 12800)
                useManualExposure = true
                android.util.Log.d("TAPSTRAP_EXPO", "Mode AUTO isoFinal=$isoFinal")
            }
            else -> {
                // Manuel
                exposureNs = maxExposureNs
                isoFinal   = manualIso
                useManualExposure = true
                android.util.Log.d("TAPSTRAP_EXPO", "Mode MANUEL iso=$isoFinal")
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

                            if (useManualExposure) {
                                // Exposition manuelle
                                set(CaptureRequest.CONTROL_AE_MODE,
                                    CaptureRequest.CONTROL_AE_MODE_OFF)
                                set(CaptureRequest.CONTROL_MODE,
                                    CaptureRequest.CONTROL_MODE_OFF)
                                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs)
                                set(CaptureRequest.SENSOR_SENSITIVITY, isoFinal)
                            } else {
                                // Laisse le driver gérer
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
        recorder        = null
        recorderSurface = null
        isRecorderStarted = false

        startPreview()

        val uri = lastUri ?: return true

        return withContext(Dispatchers.IO) {
            try {
                val stream   = context.contentResolver.openInputStream(uri) ?: return@withContext false
                val bytes    = stream.readBytes()
                stream.close()

                val ts       = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val filename = "tapstrap_${gestureName}_rep${rep}_${currentFps}fps_${ts}.mp4"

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