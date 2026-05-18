package com.tapstrap.camera

import android.content.pm.ActivityInfo
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var btnIso: Button
    private var recorder: SlowMoRecorder? = null
    private lateinit var preview: SurfaceView
    private lateinit var btnRec: Button
    private lateinit var btnRotate: Button
    private lateinit var btnFps: Button
    private lateinit var tvStatus: TextView
    private var isRecording = false
    private var cameraReady = false
    private var surfaceReady = false
    private var isLandscape = true
    private val scope = CoroutineScope(Dispatchers.Main)
    private val server = "http://127.0.0.1:5000"
    private lateinit var seekbarZoom: android.widget.SeekBar
    private lateinit var tvZoom: TextView
    private var zoomHideJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val perms = arrayOf(
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.RECORD_AUDIO
        )
        if (perms.any {
                checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }) {
            requestPermissions(perms, 1)
            return
        }

        isLandscape = savedInstanceState?.getBoolean("isLandscape", true) ?: true
        requestedOrientation = if (isLandscape)
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        else
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        initUI()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("isLandscape", isLandscape)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.all {
                it == android.content.pm.PackageManager.PERMISSION_GRANTED
            }) recreate()
    }

    private fun initUI() {
        preview   = findViewById(R.id.preview)
        btnRec    = findViewById(R.id.btn_record)
        btnRotate = findViewById(R.id.btn_rotate)
        btnFps    = findViewById(R.id.btn_fps)
        btnIso = findViewById(R.id.btn_iso)
        btnIso.setOnClickListener { showIsoSelector() }
        tvStatus  = findViewById(R.id.tv_status)

        btnRotate.setOnClickListener {
            isLandscape = !isLandscape
            requestedOrientation = if (isLandscape)
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        btnFps.setOnClickListener {
            showFpsSelector()
        }
        seekbarZoom = findViewById(R.id.seekbar_zoom)
        tvZoom      = findViewById(R.id.tv_zoom)

// Vérifier le zoom max supporté par le capteur
        val camManager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val camId = camManager.cameraIdList.first { id ->
            camManager.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        }
        val chars   = camManager.getCameraCharacteristics(camId)
        val maxZoom = 3f

        seekbarZoom.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                // Mappe 0-100 sur 1.0x-maxZoom
                val zoom = 1f + (maxZoom - 1f) * p / 100f
                val zoomRounded = (zoom * 10).toInt() / 10f

                recorder?.zoomRatio = zoom
                recorder?.startPreview()  // applique le zoom en temps réel

                // Affiche le niveau de zoom temporairement
                tvZoom.text = "${zoomRounded}x"
                tvZoom.visibility = android.view.View.VISIBLE

                // Cache l'overlay après 1.5s
                zoomHideJob?.cancel()
                zoomHideJob = scope.launch {
                    delay(1500)
                    tvZoom.visibility = android.view.View.INVISIBLE
                }
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
        })

        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                holder.setFixedSize(1920, 1080)
                surfaceReady = true
                scope.launch {
                    try {
                        recorder = SlowMoRecorder(
                            this@MainActivity,
                            getSystemService(CAMERA_SERVICE) as CameraManager,
                            holder.surface,
                            server
                        )
                        recorder!!.openCamera()
                        cameraReady = true

                        // Affiche les FPS disponibles sur le bouton
                        val modes = recorder!!.availableFpsModes
                        val maxFps = modes.maxOrNull() ?: 120
                        btnFps.text = "${maxFps}fps"
                        android.util.Log.d("TAPSTRAP", "Modes FPS: $modes")

                        pollServerState()
                    } catch (e: Exception) {
                        tvStatus.text = "Erreur camera: ${e.message}"
                    }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {
                val params = preview.layoutParams
                if (isLandscape) {
                    params.width  = w
                    params.height = w * 9 / 16
                } else {
                    params.width  = h * 9 / 16
                    params.height = h
                }
                preview.layoutParams = params
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                cameraReady  = false
            }
        })

        btnRec.setOnClickListener {
            if (!isRecording) startManualRec() else stopManualRec()
        }
    }
    private fun showIsoSelector() {
        val rec = recorder ?: return

        val camManager = getSystemService(CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        val camId = camManager.cameraIdList.first { id ->
            camManager.getCameraCharacteristics(id)
                .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
        }
        val chars    = camManager.getCameraCharacteristics(camId)
        val isoRange = chars.get(
            android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
        )
        val isoMin = isoRange?.lower ?: 100
        val isoMax = (isoRange?.upper ?: 3200).coerceAtMost(12800)

        val dialogView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(60, 40, 60, 20)
        }

        val tvMode = android.widget.TextView(this).apply {
            text = when (rec.isoMode) {
                "default" -> "Mode: Défaut système"
                "auto"    -> "Mode: Auto calculé"
                else      -> "ISO manuel: ${rec.manualIso}"
            }
            textSize = 15f
            setTextColor(0xFF4fffb0.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, 0, 0, 16)
        }

        // Boutons de mode
        val btnDefault = android.widget.Button(this).apply {
            text = "Défaut système"
            setBackgroundColor(
                if (rec.isoMode == "default") 0xFF4fffb0.toInt() else 0xFF223344.toInt()
            )
            setTextColor(if (rec.isoMode == "default") 0xFF0d0f14.toInt() else 0xFFffffff.toInt())
        }
        val btnAutoCalc = android.widget.Button(this).apply {
            text = "Auto (calcul preview)"
            setBackgroundColor(
                if (rec.isoMode == "auto") 0xFF4fffb0.toInt() else 0xFF223344.toInt()
            )
            setTextColor(if (rec.isoMode == "auto") 0xFF0d0f14.toInt() else 0xFFffffff.toInt())
        }

        val tvSliderLabel = android.widget.TextView(this).apply {
            text = "Manuel — glisser pour choisir l'ISO :"
            textSize = 12f
            setTextColor(0xFF888888.toInt())
            setPadding(0, 24, 0, 8)
        }

        val tvIsoValue = android.widget.TextView(this).apply {
            text = "ISO: ${rec.manualIso}"
            textSize = 14f
            setTextColor(0xFF4fffb0.toInt())
            gravity = android.view.Gravity.CENTER
        }

        val seekBar = android.widget.SeekBar(this).apply {
            max = 100
            progress = ((rec.manualIso - isoMin).toFloat() / (isoMax - isoMin) * 100)
                .toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                    val iso = (isoMin + (isoMax - isoMin) * p / 100f).toInt()
                    rec.manualIso = iso
                    tvIsoValue.text = "ISO: $iso"
                    // Active le mode manuel automatiquement quand on bouge le slider
                    rec.isoMode = "manual"
                    tvMode.text = "ISO manuel: $iso"
                    btnDefault.setBackgroundColor(0xFF223344.toInt())
                    btnDefault.setTextColor(0xFFffffff.toInt())
                    btnAutoCalc.setBackgroundColor(0xFF223344.toInt())
                    btnAutoCalc.setTextColor(0xFFffffff.toInt())
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            })
        }

        btnDefault.setOnClickListener {
            rec.isoMode = "default"
            tvMode.text = "Mode: Défaut système"
            btnDefault.setBackgroundColor(0xFF4fffb0.toInt())
            btnDefault.setTextColor(0xFF0d0f14.toInt())
            btnAutoCalc.setBackgroundColor(0xFF223344.toInt())
            btnAutoCalc.setTextColor(0xFFffffff.toInt())
        }
        btnAutoCalc.setOnClickListener {
            rec.isoMode = "auto"
            tvMode.text = "Mode: Auto calculé"
            btnAutoCalc.setBackgroundColor(0xFF4fffb0.toInt())
            btnAutoCalc.setTextColor(0xFF0d0f14.toInt())
            btnDefault.setBackgroundColor(0xFF223344.toInt())
            btnDefault.setTextColor(0xFFffffff.toInt())
        }

        val tvHint = android.widget.TextView(this).apply {
            text = "ISO $isoMin ←─────────────→ ISO $isoMax"
            textSize = 10f
            setTextColor(0xFF666666.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, 4, 0, 0)
        }

        dialogView.addView(tvMode)
        dialogView.addView(btnDefault)
        dialogView.addView(btnAutoCalc)
        dialogView.addView(tvSliderLabel)
        dialogView.addView(tvIsoValue)
        dialogView.addView(seekBar)
        dialogView.addView(tvHint)

        android.app.AlertDialog.Builder(this)
            .setTitle("Exposition slow-mo")
            .setView(dialogView)
            .setPositiveButton("OK") { _, _ ->
                btnIso.text = when (rec.isoMode) {
                    "default" -> "ISO défaut"
                    "auto"    -> "ISO auto"
                    else      -> "ISO ${rec.manualIso}"
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }
    private fun showFpsSelector() {
        val modes = recorder?.availableFpsModes ?: return
        if (modes.isEmpty()) return

        // Options disponibles selon ce que le capteur supporte
        val options = mutableListOf<Triple<String, Int, Pair<Int,Int>>>()
        modes.forEach { fps ->
            when {
                fps <= 30  -> options.add(Triple("${fps}fps — 1080p", fps, Pair(1920, 1080)))
                fps == 120 -> {
                    options.add(Triple("120fps — 1080p slow-mo", fps, Pair(1920, 1080)))
                    options.add(Triple("120fps — 720p slow-mo",  fps, Pair(1280, 720)))
                }
                fps == 240 -> {
                    options.add(Triple("240fps — 1080p slow-mo", fps, Pair(1920, 1080)))
                    options.add(Triple("240fps — 720p slow-mo",  fps, Pair(1280, 720)))
                }
            }
        }

        val labels = options.map { it.first }.toTypedArray()

        android.app.AlertDialog.Builder(this)
            .setTitle("Mode d'enregistrement")
            .setItems(labels) { _, index ->
                val (label, fps, res) = options[index]
                recorder?.setFps(fps)
                recorder?.setResolution(res.first, res.second)
                btnFps.text = "${fps}fps ${res.second}p"
                android.util.Log.d("TAPSTRAP", "Mode choisi: $label")
            }
            .show()
    }

    private suspend fun pollServerState() {
        var wasRecording = false
        val client = OkHttpClient()

        while (true) {
            delay(20)
            try {
                val body = withContext(Dispatchers.IO) {
                    client.newCall(
                        Request.Builder().url("$server/api/state").build()
                    ).execute().body?.string()
                } ?: continue

                val json      = JSONObject(body)
                val phase     = json.getString("phase")
                val gesture   = json.optString("current_gesture", "unknown")
                val rep       = json.optInt("current_repetition", 0)
                val countdown = json.optInt("countdown", 0)

                tvStatus.text = when {
                    !cameraReady                     -> "Camera en init..."
                    phase == "idle"                  -> "En attente de participant..."
                    phase == "ready" && !isRecording -> "Pret: $gesture rep${rep + 1}"
                    phase == "countdown"             -> "Countdown: ${countdown}s"
                    phase == "recording"             -> "REC: $gesture rep${rep + 1}"
                    phase == "done"                  -> "Session terminee"
                    else                             -> phase
                }

                if (phase == "countdown" && !wasRecording && !isRecording && cameraReady) {
                    wasRecording = true
                    isRecording  = true
                    btnRec.text  = "Stop"
                    recorder!!.startRecording(gesture)
                    android.util.Log.d("TAPSTRAP", "START: $gesture rep${rep}")


                }else if (phase == "ready" && wasRecording) {
                    wasRecording = false
                    delay(1000)
                    val ok = recorder!!.stopAndUpload(gesture, rep)
                    isRecording = false
                    btnRec.text = "Rec"
                    tvStatus.text = if (ok) "OK: $gesture rep${rep + 1}" else "Erreur upload"
                    android.util.Log.d("TAPSTRAP", "STOP: ok=$ok")
                }

            } catch (e: Exception) {
                android.util.Log.w("TAPSTRAP", "Poll: ${e.message}")
                tvStatus.text = "Flask non accessible — reconnexion..."
                delay(2000)
            }
        }
    }

    private fun startManualRec() {
        if (!cameraReady || recorder == null) {
            tvStatus.text = "Camera pas prete"
            return
        }
        isRecording = true
        btnRec.text = "Stop"
        tvStatus.text = "REC manuel..."
        recorder!!.startRecording("manual")
    }

    private fun stopManualRec() {
        isRecording = false
        btnRec.text = "Rec"
        scope.launch {
            val ok = recorder!!.stopAndUpload("manual", 0)
            tvStatus.text = if (ok) "OK" else "Erreur upload"
        }
    }


    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}