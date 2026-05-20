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

    private var recorder: SlowMoRecorder? = null
    private lateinit var preview: SurfaceView
    private lateinit var btnRec: Button
    private lateinit var btnRotate: Button
    private lateinit var btnFps: Button
    private lateinit var btnIso: Button
    private lateinit var tvStatus: TextView
    private lateinit var seekbarZoom: android.widget.SeekBar
    private lateinit var tvZoom: TextView

    // ── Overlay flash blanc — affiché pendant 1 frame au signal START Flask ──
    // Dans le layout XML : <View android:id="@+id/flash_overlay"
    //   android:layout_width="match_parent" android:layout_height="match_parent"
    //   android:background="#FFFFFF" android:visibility="gone" android:elevation="10dp"/>
    private lateinit var flashOverlay: android.view.View

    private var isRecording  = false
    private var cameraReady  = false
    private var surfaceReady = false
    private var isLandscape  = true
    private var zoomHideJob: Job? = null

    private val scope  = CoroutineScope(Dispatchers.Main)
    private val server = "http://192.168.1.100:5000"  // ← remplace par ton IP Flask

    // ────────────────────────────────────────────────────────────────────────
    //  Lifecycle
    // ────────────────────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val perms = arrayOf(
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.RECORD_AUDIO
        )
        if (perms.any {
                checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
            }) { requestPermissions(perms, 1); return }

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
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.all {
                it == android.content.pm.PackageManager.PERMISSION_GRANTED
            }) recreate()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ────────────────────────────────────────────────────────────────────────
    //  UI
    // ────────────────────────────────────────────────────────────────────────
    private fun initUI() {
        preview      = findViewById(R.id.preview)
        btnRec       = findViewById(R.id.btn_record)
        btnRotate    = findViewById(R.id.btn_rotate)
        btnFps       = findViewById(R.id.btn_fps)
        btnIso       = findViewById(R.id.btn_iso)
        tvStatus     = findViewById(R.id.tv_status)
        seekbarZoom  = findViewById(R.id.seekbar_zoom)
        tvZoom       = findViewById(R.id.tv_zoom)
        flashOverlay = findViewById(R.id.flash_overlay)

        btnRotate.setOnClickListener {
            isLandscape = !isLandscape
            requestedOrientation = if (isLandscape)
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        btnFps.setOnClickListener { showFpsSelector() }
        btnIso.setOnClickListener { showIsoSelector() }

        seekbarZoom.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    sb: android.widget.SeekBar, p: Int, fromUser: Boolean
                ) {
                    val zoom        = 1f + 2f * p / 100f
                    val zoomRounded = (zoom * 10).toInt() / 10f
                    recorder?.zoomRatio = zoom
                    recorder?.startPreview()
                    tvZoom.text       = "${zoomRounded}x"
                    tvZoom.visibility = android.view.View.VISIBLE
                    zoomHideJob?.cancel()
                    zoomHideJob = scope.launch {
                        delay(1500)
                        tvZoom.visibility = android.view.View.INVISIBLE
                    }
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            }
        )

        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                holder.setFixedSize(1280, 720)
                surfaceReady = true
                scope.launch {
                    try {
                        recorder = SlowMoRecorder(
                            this@MainActivity,
                            getSystemService(CAMERA_SERVICE) as CameraManager,
                            holder.surface,
                            server
                        )
                        // Passe la référence à l'overlay pour que SlowMoRecorder
                        // puisse déclencher le flash depuis le signal Flask
                        recorder!!.flashOverlayRef = flashOverlay
                        recorder!!.mainScope       = scope

                        recorder!!.openCamera()
                        cameraReady = true
                        val maxFps  = recorder!!.availableFpsModes.maxOrNull() ?: 120
                        btnFps.text = "${maxFps}fps 1080p"

                        // ── Clock sync initial ───────────────────────────────
                        tvStatus.text = "Synchro horloge LSL..."
                        recorder!!.syncLslClock(samples = 10)
                        tvStatus.text = if (recorder!!.lslSynced)
                            "LSL sync OK (offset=${"%.3f".format(recorder!!.lslOffset)}s)"
                        else "LSL sync FAILED — vérifie Flask"

                        // ── Serveur flash (port 5001) ────────────────────────
                        // Écoute les commandes flash envoyées par Flask au moment exact du START.
                        // Flask connaît t2 précisément → déclenche le flash sans jitter de poll.
                        recorder!!.startFlashServer()

                        // Lance le polling Flask + resync périodique
                        launch { pollServerState() }
                        launch { periodicLslSync() }

                    } catch (e: Exception) {
                        tvStatus.text = "Erreur camera: ${e.message}"
                    }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {
                val params = preview.layoutParams
                if (isLandscape) { params.width = w; params.height = w * 9 / 16 }
                else             { params.width = h * 9 / 16; params.height = h }
                preview.layoutParams = params
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false; cameraReady = false
            }
        })

        btnRec.setOnClickListener {
            if (!isRecording) startManualRec() else stopManualRec()
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Resync LSL périodique — toutes les 30s hors enregistrement
    // ────────────────────────────────────────────────────────────────────────
    private suspend fun periodicLslSync() {
        while (true) {
            delay(30_000)
            if (!isRecording) {
                android.util.Log.d("TAPSTRAP_LSL", "Resync périodique LSL...")
                recorder?.syncLslClock(samples = 5)
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Polling Flask — détecte les changements de phase
    // ────────────────────────────────────────────────────────────────────────
    private suspend fun pollServerState() {
        var wasRecording   = false
        var startedGesture = ""
        var startedRep     = 0
        val client         = OkHttpClient()

        while (true) {
            delay(200)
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
                    phase == "countdown"             -> "Countdown: ${countdown}s — REC"
                    phase == "recording"             -> "REC: $gesture rep${rep + 1}"
                    phase == "done"                  -> "Session terminee"
                    else                             -> phase
                }

                if (phase == "countdown" && !wasRecording && !isRecording && cameraReady) {
                    wasRecording   = true
                    isRecording    = true
                    startedGesture = gesture
                    startedRep     = rep
                    btnRec.text    = "Stop"
                    // La caméra démarre pendant le countdown.
                    // Le flash blanc sera déclenché par Flask via /flash (port 5001)
                    // au moment EXACT du START — pas ici, pas avec le jitter du poll.
                    scope.launch { recorder!!.startRecording(startedGesture) }
                    android.util.Log.d("TAPSTRAP_LSL",
                        "START: $startedGesture rep${startedRep + 1}" +
                                "  lsl_offset=${"%.6f".format(recorder?.lslOffset ?: 0.0)}")

                } else if (phase == "ready" && wasRecording) {
                    wasRecording = false
                    delay(500)
                    val ok = recorder!!.stopAndUpload(startedGesture, startedRep)
                    isRecording   = false
                    btnRec.text   = "Rec"
                    tvStatus.text = if (ok) "OK: $startedGesture rep${startedRep + 1}"
                    else "Erreur upload"
                    android.util.Log.d("TAPSTRAP_LSL",
                        "STOP: $startedGesture rep${startedRep + 1} ok=$ok")
                }

            } catch (e: Exception) {
                android.util.Log.w("TAPSTRAP", "Poll: ${e.message}")
                tvStatus.text = "Flask non accessible — reconnexion..."
                delay(2000)
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Enregistrement manuel (bouton)
    // ────────────────────────────────────────────────────────────────────────
    private fun startManualRec() {
        if (!cameraReady || recorder == null) { tvStatus.text = "Camera pas prete"; return }
        isRecording   = true
        btnRec.text   = "Stop"
        tvStatus.text = "REC manuel..."
        scope.launch { recorder!!.startRecording("manual") }
    }

    private fun stopManualRec() {
        isRecording = false
        btnRec.text = "Rec"
        scope.launch {
            val ok = recorder!!.stopAndUpload("manual", 0)
            tvStatus.text = if (ok) "OK" else "Erreur upload"
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Sélecteur FPS
    // ────────────────────────────────────────────────────────────────────────
    private fun showFpsSelector() {
        val modes = recorder?.availableFpsModes ?: return
        val options = mutableListOf<Triple<String, Int, Pair<Int, Int>>>()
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
        android.app.AlertDialog.Builder(this)
            .setTitle("Mode d'enregistrement")
            .setItems(options.map { it.first }.toTypedArray()) { _, i ->
                val (_, fps, res) = options[i]
                recorder?.setFps(fps)
                recorder?.setResolution(res.first, res.second)
                btnFps.text = "${fps}fps ${res.second}p"
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Sélecteur ISO
    // ────────────────────────────────────────────────────────────────────────
    private fun showIsoSelector() {
        val rec    = recorder ?: return
        val isoMin = 100; val isoMax = 12800
        val dialogView = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 24)
        }
        val tvMode = android.widget.TextView(this).apply {
            text = when (rec.isoMode) {
                "default" -> "Mode: Défaut système"
                "auto"    -> "Mode: Auto calculé"
                else      -> "ISO manuel: ${rec.manualIso}"
            }
            textSize = 15f; setTextColor(0xFF4fffb0.toInt())
            gravity = android.view.Gravity.CENTER; setPadding(0, 0, 0, 16)
        }
        val btnDefault = android.widget.Button(this).apply {
            text = "Défaut système"
            setBackgroundColor(if (rec.isoMode == "default") 0xFF4fffb0.toInt() else 0xFF223344.toInt())
            setTextColor(if (rec.isoMode == "default") 0xFF0d0f14.toInt() else 0xFFffffff.toInt())
        }
        val btnAutoCalc = android.widget.Button(this).apply {
            text = "Auto (calcul preview)"
            setBackgroundColor(if (rec.isoMode == "auto") 0xFF4fffb0.toInt() else 0xFF223344.toInt())
            setTextColor(if (rec.isoMode == "auto") 0xFF0d0f14.toInt() else 0xFFffffff.toInt())
        }
        val tvSliderLabel = android.widget.TextView(this).apply {
            text = "Manuel — glisser pour choisir l'ISO :"
            textSize = 12f; setTextColor(0xFF888888.toInt()); setPadding(0, 24, 0, 8)
        }
        val tvIsoValue = android.widget.TextView(this).apply {
            text = "ISO: ${rec.manualIso}"; textSize = 14f
            setTextColor(0xFF4fffb0.toInt()); gravity = android.view.Gravity.CENTER
        }
        val seekBar = android.widget.SeekBar(this).apply {
            max = 100
            progress = ((rec.manualIso - isoMin).toFloat() / (isoMax - isoMin) * 100)
                .toInt().coerceIn(0, 100)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    sb: android.widget.SeekBar, p: Int, f: Boolean
                ) {
                    val iso = (isoMin + (isoMax - isoMin) * p / 100f).toInt()
                    rec.manualIso = iso; tvIsoValue.text = "ISO: $iso"
                    rec.isoMode = "manual"; tvMode.text = "ISO manuel: $iso"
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
            rec.isoMode = "default"; tvMode.text = "Mode: Défaut système"
            btnDefault.setBackgroundColor(0xFF4fffb0.toInt())
            btnDefault.setTextColor(0xFF0d0f14.toInt())
            btnAutoCalc.setBackgroundColor(0xFF223344.toInt())
            btnAutoCalc.setTextColor(0xFFffffff.toInt())
        }
        btnAutoCalc.setOnClickListener {
            rec.isoMode = "auto"; tvMode.text = "Mode: Auto calculé"
            btnAutoCalc.setBackgroundColor(0xFF4fffb0.toInt())
            btnAutoCalc.setTextColor(0xFF0d0f14.toInt())
            btnDefault.setBackgroundColor(0xFF223344.toInt())
            btnDefault.setTextColor(0xFFffffff.toInt())
        }
        val tvHint = android.widget.TextView(this).apply {
            text = "ISO $isoMin ←─────────────→ ISO $isoMax"
            textSize = 10f; setTextColor(0xFF666666.toInt())
            gravity = android.view.Gravity.CENTER; setPadding(0, 4, 0, 0)
        }
        dialogView.addView(tvMode); dialogView.addView(btnDefault)
        dialogView.addView(btnAutoCalc); dialogView.addView(tvSliderLabel)
        dialogView.addView(tvIsoValue); dialogView.addView(seekBar)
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
}