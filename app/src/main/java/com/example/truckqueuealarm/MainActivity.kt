package com.example.truckqueuealarm

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class MainActivity : Activity(), SensorEventListener {

    private companion object {
        const val REQ_CAMERA = 100
        const val ANALYSIS_INTERVAL_MS = 250L
        const val SHAKE_COOLDOWN_MS = 800L
        const val ANALYSIS_WIDTH = 160
    }

    private data class CamInfo(
        val id: String,
        val normFocal: Float,
        val zoomRange: Range<Float>?,
        val maxDigitalZoom: Float,
        val physicalIds: Set<String>
    )

    private lateinit var previewArea: FrameLayout
    private lateinit var previewFrame: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var overlayView: OverlayView
    private lateinit var statusText: TextView
    private lateinit var btnStopAlarm: Button
    private lateinit var btnArm: Button
    private lateinit var btnDnd: Button
    private lateinit var switchNight: Switch
    private lateinit var switchDim: Switch
    private lateinit var labelSensitivity: TextView
    private lateinit var labelDebounce: TextView
    private lateinit var labelGyro: TextView
    private val zoomButtons = linkedMapOf<String, Button>()

    private lateinit var cameraManager: CameraManager
    private lateinit var sensorManager: SensorManager
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private val backCameras = mutableListOf<CamInfo>()
    private var wideCam: CamInfo? = null
    private var ultrawideCam: CamInfo? = null
    private var activeCamId: String? = null
    private var selectedPresetLabel = "1x"
    private var currentZoomRatio = 1.0f

    @Volatile
    private var cameraDevice: CameraDevice? = null
    @Volatile
    private var activeCharacteristics: CameraCharacteristics? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSize = Size(1280, 720)
    private var sensorOrientation = 90

    private var motionSensor: Sensor? = null
    private var lastShakeTimeMs = 0L
    private var prevAccelMag = -1f

    // Settings
    private var sensitivityThreshold = 20f // %
    private var confirmMs = 2000L
    private var gyroThreshold = 0.12f // rad/s

    // Monitoring state
    private var armed = false
    private var armedRoiLeft = 0.25f
    private var armedRoiTop = 0.30f
    private var armedRoiRight = 0.75f
    private var armedRoiBottom = 0.65f
    private var analysisBitmap: Bitmap? = null
    private var refPixels: IntArray? = null
    private var curPixels: IntArray? = null
    private var refW = 0
    private var refH = 0
    private var refMeanL = 0f
    private var refRedCount = 0
    private var refRedCx = 0f
    private var refRedCy = 0f
    private var overThresholdStartMs = 0L

    // Alarm state
    @Volatile
    private var alarmActive = false
    private var alarmThread: Thread? = null
    private var prevAlarmVolume = -1
    private var prevInterruptionFilter = -1
    private var stopHoldTriggered = false

    private val stopHoldRunnable = Runnable {
        stopHoldTriggered = true
        stopAlarm()
        disarm("Alarmă oprită manual")
    }

    private val analysisRunnable = object : Runnable {
        override fun run() {
            if (armed && !alarmActive) {
                analyzeFrame()
                mainHandler.postDelayed(this, ANALYSIS_INTERVAL_MS)
            }
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (hasCameraPermission()) openCamera()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        motionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        loadBackCameras()
        buildUi()

        if (!hasCameraPermission()) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111111"))
        }

        previewArea = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        previewFrame = FrameLayout(this)
        textureView = TextureView(this).apply {
            surfaceTextureListener = surfaceListener
        }
        overlayView = OverlayView(this)
        previewFrame.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        previewFrame.addView(
            overlayView,
            FrameLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        )
        previewArea.addView(
            previewFrame,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )
        root.addView(
            previewArea,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1F1F1F"))
            textSize = 12f
            setPadding(dp(12), dp(8), dp(12), dp(8))
            text = "Pregătit — poziționează chenarul peste camionul din față"
        }
        root.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val scroll = ScrollView(this)
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }

        btnStopAlarm = Button(this).apply {
            text = "OPREȘTE ALARMA (ține apăsat 1s)"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#D50000"))
            textSize = 15f
            visibility = View.GONE
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        stopHoldTriggered = false
                        text = "ȚINE APĂSAT..."
                        mainHandler.postDelayed(stopHoldRunnable, 1000L)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(stopHoldRunnable)
                        if (!stopHoldTriggered) {
                            text = "OPREȘTE ALARMA (ține apăsat 1s)"
                        }
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        controls.addView(
            btnStopAlarm,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(64)).apply {
                bottomMargin = dp(8)
            }
        )

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnArm = Button(this).apply {
            text = "ARMEAZĂ"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00E676"))
            setOnClickListener {
                if (armed) disarm("Dezarmat") else arm()
            }
        }
        btnDnd = Button(this).apply {
            textSize = 12f
            maxLines = 2
            minHeight = dp(48)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                } catch (_: Exception) {
                }
            }
        }
        btnRow.addView(btnArm, LinearLayout.LayoutParams(0, dp(50), 1.6f).apply { marginEnd = dp(6) })
        btnRow.addView(btnDnd, LinearLayout.LayoutParams(0, dp(50), 1f))
        controls.addView(btnRow)

        val zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }
        val presets = listOf("0.6x" to 0.6f, "1x" to 1.0f, "3x" to 3.0f, "5x" to 5.0f)
        presets.forEachIndexed { idx, (label, ratio) ->
            val btn = Button(this).apply {
                text = label
                textSize = 13f
                setPadding(0, 0, 0, 0)
                setOnClickListener { switchPreset(label, ratio) }
            }
            zoomButtons[label] = btn
            zoomRow.addView(
                btn,
                LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(6)
                }
            )
        }
        controls.addView(zoomRow)
        updateZoomButtonStyles()

        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(4))
        }
        switchNight = Switch(this).apply {
            text = "Noapte (roșu) "
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, _ ->
                if (armed) disarm("Mod schimbat — rearmează")
            }
        }
        switchDim = Switch(this).apply {
            text = "Ecran slab armat "
            setTextColor(Color.WHITE)
            isChecked = true
        }
        switchRow.addView(switchNight, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        switchRow.addView(switchDim, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(switchRow)

        labelSensitivity = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            text = "Prag mișcare (sensibilitate): ${sensitivityThreshold.toInt()}%"
        }
        val seekSensitivity = SeekBar(this).apply {
            max = 55 // 5..60%
            progress = 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    sensitivityThreshold = (progress + 5).toFloat()
                    labelSensitivity.text = "Prag mișcare (sensibilitate): ${sensitivityThreshold.toInt()}%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        controls.addView(labelSensitivity)
        controls.addView(seekSensitivity)

        labelDebounce = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            text = "Confirmare (anti-pieton): 2.0 s"
        }
        val seekDebounce = SeekBar(this).apply {
            max = 9 // 0.5..5.0 s
            progress = 3
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val sec = (progress + 1) * 0.5f
                    confirmMs = (sec * 1000f).toLong()
                    labelDebounce.text = "Confirmare (anti-pieton): %.1f s".format(sec)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        controls.addView(labelDebounce)
        controls.addView(seekDebounce)

        labelGyro = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            textSize = 12f
            text = "Filtru balans cabină: 0.12 rad/s"
        }
        val seekGyro = SeekBar(this).apply {
            max = 19 // 0.02..0.40 rad/s
            progress = 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    gyroThreshold = (progress + 1) * 0.02f
                    labelGyro.text = "Filtru balans cabină: %.2f rad/s".format(gyroThreshold)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        controls.addView(labelGyro)
        controls.addView(seekGyro)

        scroll.addView(controls)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        setContentView(root)
        updateDndButton()
    }

    override fun onResume() {
        super.onResume()
        updateDndButton()
        startCameraThread()
        motionSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        if (hasCameraPermission() && textureView.isAvailable) {
            openCamera()
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(analysisRunnable)
        if (!alarmActive && armed) {
            disarm("Oprit — aplicația a trecut în fundal")
        }
        closeCamera()
        stopCameraThread()
        sensorManager.unregisterListener(this)
        super.onPause()
    }

    override fun onDestroy() {
        stopAlarm()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            if (textureView.isAvailable) openCamera()
        } else {
            statusText.text = "Permisiunea Cameră a fost refuzată"
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun updateDndButton() {
        btnDnd.text = if (notificationManager.isNotificationPolicyAccessGranted) "DND: OK" else "Permite DND"
    }

    private fun updateZoomButtonStyles() {
        for ((label, btn) in zoomButtons) {
            if (label == selectedPresetLabel) {
                btn.setBackgroundColor(Color.parseColor("#00E676"))
                btn.setTextColor(Color.BLACK)
            } else {
                btn.setBackgroundColor(Color.parseColor("#333333"))
                btn.setTextColor(Color.WHITE)
            }
        }
    }

    private fun loadBackCameras() {
        backCameras.clear()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }
                val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val normFocal = if (sensorSize != null && sensorSize.width > 0f && focals != null && focals.isNotEmpty()) {
                    focals[0] / sensorSize.width
                } else {
                    0f
                }
                val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                } else {
                    null
                }
                val maxDigital = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
                    .coerceAtLeast(1.0f)
                val physIds = chars.physicalCameraIds.toSet()
                backCameras.add(CamInfo(id, normFocal, zoomRange, maxDigital, physIds))
            }
        } catch (_: CameraAccessException) {
        }

        val withFocal = backCameras.filter { it.normFocal > 0f }
        wideCam = when {
            withFocal.size == 2 -> withFocal.maxByOrNull { it.normFocal }
            withFocal.size >= 3 -> withFocal.minByOrNull { abs(it.normFocal - 0.64f) }
            withFocal.size == 1 -> withFocal.first()
            else -> backCameras.firstOrNull { it.id == "0" } ?: backCameras.firstOrNull()
        }
        val wf = wideCam?.normFocal ?: 0f
        ultrawideCam = if (wf > 0f) {
            withFocal.filter { it.id != wideCam?.id && it.normFocal < wf * 0.85f }
                .minByOrNull { it.normFocal }
        } else {
            backCameras.firstOrNull { it.id != wideCam?.id }
        }
        activeCamId = wideCam?.id ?: backCameras.firstOrNull()?.id
    }

    private fun findDedicatedCamera(targetRatio: Float): CamInfo? {
        val wf = wideCam?.normFocal ?: 0f
        if (wf <= 0f) return null
        val range = if (targetRatio < 4f) 2.2f..3.8f else 4.0f..6.5f
        return backCameras
            .filter { it.id != wideCam?.id && it.normFocal > 0f && (it.normFocal / wf) in range }
            .minByOrNull { abs((it.normFocal / wf) - targetRatio) }
    }

    private fun switchPreset(label: String, ratio: Float) {
        if (backCameras.isEmpty()) return
        if (armed) disarm("Zoom schimbat — rearmează")
        selectedPresetLabel = label
        updateZoomButtonStyles()

        val targetPair: Pair<CamInfo, Float> = when (label) {
            "0.6x" -> {
                val wc = wideCam
                val uw = ultrawideCam
                if (wc?.zoomRange != null && wc.zoomRange.lower <= 0.65f) {
                    wc to 0.6f
                } else if (uw != null) {
                    uw to 1.0f
                } else {
                    (wc ?: backCameras.first()) to 0.6f
                }
            }
            "1x" -> (wideCam ?: backCameras.first()) to 1.0f
            else -> {
                val dedicated = findDedicatedCamera(ratio)
                if (dedicated != null) {
                    dedicated to 1.0f
                } else {
                    (wideCam ?: backCameras.first()) to ratio
                }
            }
        }

        val targetCam = targetPair.first
        currentZoomRatio = targetPair.second

        if (targetCam.id == activeCamId && cameraDevice != null && captureSession != null) {
            updateRepeatingZoom()
        } else {
            activeCamId = targetCam.id
            closeCamera()
            if (hasCameraPermission() && textureView.isAvailable) {
                openCamera()
            }
        }
    }

    private fun applyZoomToBuilder(
        builder: CaptureRequest.Builder,
        targetRatio: Float,
        chars: CameraCharacteristics
    ): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                val clamped = targetRatio.coerceIn(range.lower, range.upper)
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                return clamped
            }
        }
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return 1.0f
        val maxDigital = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f)
            .coerceAtLeast(1.0f)
        val clamped = targetRatio.coerceIn(1.0f, maxDigital)
        val cropW = (activeArray.width() / clamped).toInt().coerceAtLeast(1)
        val cropH = (activeArray.height() / clamped).toInt().coerceAtLeast(1)
        val left = activeArray.left + (activeArray.width() - cropW) / 2
        val top = activeArray.top + (activeArray.height() - cropH) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        return clamped
    }

    private fun buildCamStatus(applied: Float, chars: CameraCharacteristics): String {
        val camId = activeCamId ?: "?"
        val rangeText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                ?.let { "%.1f-%.1fx".format(it.lower, it.upper) }
        } else {
            null
        } ?: "1.0-%.1fx".format((chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f))
        val phys = chars.physicalCameraIds
        val physText = if (phys.isEmpty()) "-" else phys.sorted().joinToString(",")
        return "Cam $camId | Zoom %.1fx (lim %s) | phys: %s".format(applied, rangeText, physText)
    }

    private fun updateRepeatingZoom() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val chars = activeCharacteristics ?: return
        val handler = cameraHandler ?: return
        val applied = applyZoomToBuilder(builder, currentZoomRatio, chars)
        try {
            session.setRepeatingRequest(builder.build(), null, handler)
            if (!armed && !alarmActive) {
                statusText.text = buildCamStatus(applied, chars)
            }
        } catch (_: CameraAccessException) {
        } catch (_: IllegalStateException) {
        }
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("CameraThread").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null
    }

    private fun openCamera() {
        if (!hasCameraPermission() || backCameras.isEmpty()) return
        if (cameraDevice != null) return
        val camId = activeCamId ?: wideCam?.id ?: backCameras.first().id
        activeCamId = camId
        try {
            val chars = cameraManager.getCameraCharacteristics(camId)
            activeCharacteristics = chars
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            previewSize = choosePreviewSize(sizes)
            updatePreviewBounds()

            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createPreviewSession(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cameraDevice === camera) cameraDevice = null
                    runOnUiThread {
                        statusText.text = "Eroare cameră (cod $error)"
                    }
                }
            }, cameraHandler)
        } catch (e: SecurityException) {
            statusText.text = "Lipsește permisiunea cameră"
        } catch (e: CameraAccessException) {
            statusText.text = "Cameră indisponibilă"
        }
    }

    private fun choosePreviewSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        val filtered = sizes.filter { it.width in 640..1280 && it.height <= 960 }
        return filtered.maxByOrNull { it.width * it.height } ?: sizes.minByOrNull { it.width * it.height }!!
    }

    private fun updatePreviewBounds() {
        previewArea.post {
            val areaW = previewArea.width
            val areaH = previewArea.height
            if (areaW <= 0 || areaH <= 0) return@post

            val displayRatio = if (sensorOrientation == 90 || sensorOrientation == 270) {
                previewSize.height.toFloat() / previewSize.width.toFloat()
            } else {
                previewSize.width.toFloat() / previewSize.height.toFloat()
            }

            val targetW: Int
            val targetH: Int
            if (areaW.toFloat() / areaH.toFloat() > displayRatio) {
                targetH = areaH
                targetW = (areaH * displayRatio).toInt()
            } else {
                targetW = areaW
                targetH = (areaW / displayRatio).toInt()
            }

            previewFrame.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        }
    }

    private fun createPreviewSession(device: CameraDevice) {
        val st = textureView.surfaceTexture ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(st)
        val chars = activeCharacteristics ?: try {
            cameraManager.getCameraCharacteristics(device.id)
        } catch (_: CameraAccessException) {
            return
        }
        try {
            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            requestBuilder.addTarget(surface)
            val applied = applyZoomToBuilder(requestBuilder, currentZoomRatio, chars)

            val outputConfig = OutputConfiguration(surface)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(outputConfig),
                mainExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (cameraDevice !== device) return
                        captureSession = session
                        previewRequestBuilder = requestBuilder
                        try {
                            session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler)
                            if (!armed && !alarmActive) {
                                statusText.text = buildCamStatus(applied, chars)
                            }
                        } catch (_: CameraAccessException) {
                        } catch (_: IllegalStateException) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        statusText.text = "Configurare previzualizare eșuată"
                    }
                }
            )
            device.createCaptureSession(sessionConfig)
        } catch (_: CameraAccessException) {
        } catch (_: IllegalStateException) {
        }
    }

    private fun closeCamera() {
        previewRequestBuilder = null
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        activeCharacteristics = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val mag = sqrt(
                event.values[0] * event.values[0] +
                    event.values[1] * event.values[1] +
                    event.values[2] * event.values[2]
            )
            if (mag > gyroThreshold) {
                lastShakeTimeMs = SystemClock.elapsedRealtime()
            }
        } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
            val mag = sqrt(
                event.values[0] * event.values[0] +
                    event.values[1] * event.values[1] +
                    event.values[2] * event.values[2]
            )
            if (prevAccelMag >= 0f && abs(mag - prevAccelMag) > gyroThreshold * 4f) {
                lastShakeTimeMs = SystemClock.elapsedRealtime()
            }
            prevAccelMag = mag
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun isCabinShaking(): Boolean =
        (SystemClock.elapsedRealtime() - lastShakeTimeMs) < SHAKE_COOLDOWN_MS

    private fun ensureAnalysisBitmap(): Bitmap? {
        val tw = textureView.width
        val th = textureView.height
        if (tw <= 0 || th <= 0) return null
        val aw = ANALYSIS_WIDTH
        val ah = ((th.toFloat() / tw.toFloat()) * aw).toInt().coerceIn(80, 320)
        if (analysisBitmap == null || refW != aw || refH != ah) {
            analysisBitmap?.recycle()
            analysisBitmap = Bitmap.createBitmap(aw, ah, Bitmap.Config.ARGB_8888)
            refPixels = IntArray(aw * ah)
            curPixels = IntArray(aw * ah)
            refW = aw
            refH = ah
        }
        return analysisBitmap
    }

    private fun arm() {
        val bmp = ensureAnalysisBitmap() ?: run {
            statusText.text = "Camera nu este pregătită"
            return
        }
        if (textureView.getBitmap(bmp) == null) {
            statusText.text = "Nu pot captura cadrul de referință"
            return
        }

        armedRoiLeft = overlayView.roiLeft
        armedRoiTop = overlayView.roiTop
        armedRoiRight = overlayView.roiRight
        armedRoiBottom = overlayView.roiBottom

        val pixels = refPixels ?: return
        bmp.getPixels(pixels, 0, refW, 0, 0, refW, refH)

        val x0 = (armedRoiLeft * refW).toInt().coerceIn(0, refW - 1)
        val y0 = (armedRoiTop * refH).toInt().coerceIn(0, refH - 1)
        val x1 = (armedRoiRight * refW).toInt().coerceIn(0, refW - 1)
        val y1 = (armedRoiBottom * refH).toInt().coerceIn(0, refH - 1)
        if (x1 <= x0 || y1 <= y0) return

        var sumL = 0f
        var count = 0
        var redCount = 0
        var redX = 0f
        var redY = 0f

        for (y in y0..y1) {
            val row = y * refW
            for (x in x0..x1) {
                val p = pixels[row + x]
                sumL += luminance(p)
                count++
                if (isRedTailLight(p)) {
                    redCount++
                    redX += x
                    redY += y
                }
            }
        }

        if (switchNight.isChecked && redCount < 5) {
            statusText.text = "Mod Noapte: încadrează stopurile roșii în chenar (detectați doar $redCount px)"
            return
        }

        refMeanL = if (count > 0) sumL / count else 0f
        refRedCount = redCount
        refRedCx = if (redCount > 0) redX / redCount else 0f
        refRedCy = if (redCount > 0) redY / redCount else 0f

        armed = true
        overThresholdStartMs = 0L
        overlayView.armed = true
        overlayView.locked = true
        overlayView.alarmTriggered = false
        overlayView.invalidate()

        btnArm.text = "DEZARMEAZĂ"
        btnArm.setBackgroundColor(Color.parseColor("#FFAB00"))
        if (switchDim.isChecked) setScreenBrightness(0.05f)

        mainHandler.removeCallbacks(analysisRunnable)
        mainHandler.postDelayed(analysisRunnable, ANALYSIS_INTERVAL_MS)
    }

    private fun disarm(message: String) {
        armed = false
        overThresholdStartMs = 0L
        mainHandler.removeCallbacks(analysisRunnable)
        overlayView.armed = false
        overlayView.locked = false
        overlayView.alarmTriggered = false
        overlayView.invalidate()

        btnArm.text = "ARMEAZĂ"
        btnArm.isEnabled = true
        btnArm.setBackgroundColor(Color.parseColor("#00E676"))
        setScreenBrightness(-1f)
        statusText.text = message
    }

    private fun analyzeFrame() {
        val bmp = analysisBitmap ?: return
        val rPix = refPixels ?: return
        val cPix = curPixels ?: return
        if (textureView.getBitmap(bmp) == null) return
        bmp.getPixels(cPix, 0, refW, 0, 0, refW, refH)

        val x0 = (armedRoiLeft * refW).toInt().coerceIn(0, refW - 1)
        val y0 = (armedRoiTop * refH).toInt().coerceIn(0, refH - 1)
        val x1 = (armedRoiRight * refW).toInt().coerceIn(0, refW - 1)
        val y1 = (armedRoiBottom * refH).toInt().coerceIn(0, refH - 1)
        if (x1 <= x0 || y1 <= y0) return

        val metric: Float
        if (switchNight.isChecked) {
            var curRedCount = 0
            var redX = 0f
            var redY = 0f
            for (y in y0..y1) {
                val row = y * refW
                for (x in x0..x1) {
                    if (isRedTailLight(cPix[row + x])) {
                        curRedCount++
                        redX += x
                        redY += y
                    }
                }
            }
            metric = if (curRedCount < 3) {
                100f
            } else {
                val cx = redX / curRedCount
                val cy = redY / curRedCount
                val areaDrop = max(0f, (refRedCount - curRedCount).toFloat() / max(1, refRedCount)) * 100f
                val diag = hypot((x1 - x0).toFloat(), (y1 - y0).toFloat()).coerceAtLeast(1f)
                val shift = hypot(cx - refRedCx, cy - refRedCy) / diag * 220f
                max(areaDrop, shift).coerceIn(0f, 100f)
            }
        } else {
            var sumL = 0f
            var count = 0
            for (y in y0..y1) {
                val row = y * refW
                for (x in x0..x1) {
                    sumL += luminance(cPix[row + x])
                    count++
                }
            }
            val curMeanL = if (count > 0) sumL / count else 0f
            var changed = 0
            for (y in y0..y1) {
                val row = y * refW
                for (x in x0..x1) {
                    val idx = row + x
                    val rl = luminance(rPix[idx])
                    val cl = luminance(cPix[idx])
                    val diffNorm = abs((cl - curMeanL) - (rl - refMeanL))
                    val diffRaw = abs(cl - rl)
                    if (0.7f * diffNorm + 0.3f * diffRaw > 20f) changed++
                }
            }
            metric = if (count > 0) changed * 100f / count else 0f
        }

        val now = SystemClock.elapsedRealtime()
        val shaking = isCabinShaking()

        if (shaking) {
            overThresholdStartMs = 0L
        } else if (metric >= sensitivityThreshold) {
            if (overThresholdStartMs == 0L) overThresholdStartMs = now
            val elapsed = now - overThresholdStartMs
            if (elapsed >= confirmMs) {
                startAlarm()
                statusText.text = "ALARMĂ! Mișcare %.1f%% (prag %.0f%%)".format(metric, sensitivityThreshold)
                return
            }
        } else {
            overThresholdStartMs = 0L
        }

        val holdSec = if (overThresholdStartMs > 0L) (now - overThresholdStartMs) / 1000f else 0f
        val cabState = if (shaking) "BALANS" else "OK"
        statusText.text = "ARMAT | %.1f%% / %.0f%% | %.1fs / %.1fs | Cab: %s".format(
            metric,
            sensitivityThreshold,
            holdSec,
            confirmMs / 1000f,
            cabState
        )
    }

    private fun startAlarm() {
        if (alarmActive) return
        alarmActive = true
        mainHandler.removeCallbacks(analysisRunnable)
        overlayView.alarmTriggered = true
        overlayView.invalidate()
        setScreenBrightness(1.0f)
        btnStopAlarm.visibility = View.VISIBLE
        btnStopAlarm.text = "OPREȘTE ALARMA (ține apăsat 1s)"
        btnArm.isEnabled = false

        try {
            if (notificationManager.isNotificationPolicyAccessGranted) {
                prevInterruptionFilter = notificationManager.currentInterruptionFilter
                notificationManager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }
        } catch (_: SecurityException) {
        }
        try {
            prevAlarmVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        } catch (_: SecurityException) {
        }

        getVibrator()?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 200), 0))

        val thread = Thread {
            val sampleRate = 22050
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val chunkSamples = sampleRate / 10
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, chunkSamples * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            val buffer = ShortArray(chunkSamples)
            var phase = 0.0
            var sampleIndex = 0L

            try {
                track.play()
                while (alarmActive) {
                    for (i in 0 until chunkSamples) {
                        val freq = if ((sampleIndex / (sampleRate / 3)) % 2L == 0L) 880.0 else 1520.0
                        phase += 2.0 * Math.PI * freq / sampleRate
                        if (phase > 2.0 * Math.PI) phase -= 2.0 * Math.PI
                        val s = sin(phase)
                        val shaped = when {
                            s > 0.35 -> 0.95
                            s < -0.35 -> -0.95
                            else -> s * 2.7
                        }
                        buffer[i] = (shaped * Short.MAX_VALUE).toInt().toShort()
                        sampleIndex++
                    }
                    track.write(buffer, 0, chunkSamples)
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track.stop()
                } catch (_: Exception) {
                }
                track.release()
            }
        }
        alarmThread = thread
        thread.start()
    }

    private fun stopAlarm() {
        if (!alarmActive) return
        alarmActive = false
        try {
            alarmThread?.join(500)
        } catch (_: InterruptedException) {
        }
        alarmThread = null
        getVibrator()?.cancel()
        btnStopAlarm.visibility = View.GONE
        btnArm.isEnabled = true

        if (prevAlarmVolume >= 0) {
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_ALARM, prevAlarmVolume, 0)
            } catch (_: SecurityException) {
            }
            prevAlarmVolume = -1
        }
        if (prevInterruptionFilter >= 0 && notificationManager.isNotificationPolicyAccessGranted) {
            try {
                notificationManager.setInterruptionFilter(prevInterruptionFilter)
            } catch (_: SecurityException) {
            }
            prevInterruptionFilter = -1
        }
    }

    private fun getVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun setScreenBrightness(value: Float) {
        val lp = window.attributes
        lp.screenBrightness = value
        window.attributes = lp
    }

    private fun luminance(pixel: Int): Float =
        0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)

    private fun isRedTailLight(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 125 && (r - g) > 55 && (r - b) > 55
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
