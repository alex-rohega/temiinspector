package hn.unitec.temiinspector

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.text.InputType
import android.view.LayoutInflater
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.util.Locale

/**
 * Modernized dark robotics UI controller bound to [InspectionForegroundService].
 * Provides 3 modes (Patrol, Photo, Video), selectable save folder (SAF + fallback),
 * live Temi waypoint discovery, and a custom route builder.
 */
class DatasetCaptureActivity : AppCompatActivity(), InspectionForegroundService.StateListener {

    companion object {
        private const val REQ_PERMISSIONS = 101
        private const val REQ_AUDIO_PERMISSION = 102
    }

    // Left Pane
    private lateinit var surfaceView: SurfaceView
    private lateinit var tvBadgeSdk: TextView
    private lateinit var tvBadgeCamera: TextView
    private lateinit var tvBadgeRecording: TextView
    private lateinit var tvModeOverlay: TextView
    private lateinit var tvAeLockBadge: TextView
    private lateinit var tvTeleWp: TextView
    private lateinit var tvTeleImu: TextView
    private lateinit var tvTeleLux: TextView
    private lateinit var tvTeleCounts: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvDeviceHttp: TextView

    // Right Pane Header & Session/Storage
    private lateinit var toggleMode: MaterialButtonToggleGroup
    private lateinit var etSessionName: TextInputEditText
    private lateinit var etLux: TextInputEditText
    private lateinit var tvStoragePath: TextView
    private lateinit var btnSelectFolder: MaterialButton
    private lateinit var btnResetFolder: MaterialButton

    // Mode Panels
    private lateinit var panelPatrol: LinearLayout
    private lateinit var panelPhoto: LinearLayout
    private lateinit var panelVideo: LinearLayout

    // Patrol Panel
    private lateinit var tvWaypointSource: TextView
    private lateinit var chipGroupAvailableWaypoints: ChipGroup
    private lateinit var tvNoWaypoints: TextView
    private lateinit var tvRouteHeader: TextView
    private lateinit var routeStepsContainer: LinearLayout
    private lateinit var tvRouteEmptyHint: TextView
    private lateinit var spinnerPatrolAction: Spinner
    private lateinit var etPatrolLoops: TextInputEditText
    private lateinit var btnStartPatrol: MaterialButton

    // Photo Panel
    private lateinit var spinnerPhotoWaypoint: Spinner
    private lateinit var etIntervalMs: TextInputEditText
    private lateinit var btnContinuousMode: MaterialButton

    // Video Panel
    private lateinit var toggleVideoQuality: MaterialButtonToggleGroup
    private lateinit var switchRecordAudio: SwitchMaterial
    private lateinit var tvVideoTimer: TextView
    private lateinit var tvVideoStateHint: TextView
    private lateinit var btnToggleVideo: MaterialButton

    private var service: InspectionForegroundService? = null
    private var isBound = false
    private var isSurfaceReady = false
    private var currentMode: AppMode = AppMode.PATROL

    // Diff caches to avoid rebuilding dynamic lists on every 200ms IMU update
    private var lastRenderedAvailableWaypoints: List<String> = emptyList()
    private var lastRenderedUsingNative: Boolean? = null
    private var lastRenderedRoute: List<String> = emptyList()
    private var lastRenderedRouteStepIdx: Int = -1
    private var lastRenderedPatrolArmed: Boolean = false
    private var lastSpinnerWaypoints: List<String> = emptyList()
    private var lastSyncedWaypointIdx: Int = -1
    private var suppressingPhotoSpinnerCallback = false
    private var suppressingModeCallback = false
    private var suppressingVideoCallbacks = false

    private val openFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(uri, flags)
                } catch (_: Exception) {
                }
                service?.setStorageTreeUri(uri)
                Toast.makeText(this, "Save folder updated", Toast.LENGTH_SHORT).show()
            }
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as InspectionForegroundService.LocalBinder).getService()
            service = svc
            isBound = true
            svc.setStateListener(this@DatasetCaptureActivity)
            if (isSurfaceReady && surfaceView.holder.surface.isValid) {
                svc.attachPreviewSurface(surfaceView.holder.surface)
            }
            populateInitialFields(svc.getCurrentState())
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            isBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dataset_capture)

        bindViews()
        setupModeToggle()
        setupSessionAndStorageControls()
        setupPatrolControls()
        setupPhotoControls()
        setupVideoControls()
        setupSurfaceCallback()
        requestRequiredPermissionsAndStartService()
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, InspectionForegroundService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        service?.detachPreviewSurface()
        service?.setStateListener(null)
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfacePreview)
        tvBadgeSdk = findViewById(R.id.tvBadgeSdk)
        tvBadgeCamera = findViewById(R.id.tvBadgeCamera)
        tvBadgeRecording = findViewById(R.id.tvBadgeRecording)
        tvModeOverlay = findViewById(R.id.tvModeOverlay)
        tvAeLockBadge = findViewById(R.id.tvAeLockBadge)
        tvTeleWp = findViewById(R.id.tvTeleWp)
        tvTeleImu = findViewById(R.id.tvTeleImu)
        tvTeleLux = findViewById(R.id.tvTeleLux)
        tvTeleCounts = findViewById(R.id.tvTeleCounts)
        tvStatus = findViewById(R.id.tvStatus)
        tvDeviceHttp = findViewById(R.id.tvDeviceHttp)

        toggleMode = findViewById(R.id.toggleMode)
        etSessionName = findViewById(R.id.etSessionName)
        etLux = findViewById(R.id.etLux)
        tvStoragePath = findViewById(R.id.tvStoragePath)
        btnSelectFolder = findViewById(R.id.btnSelectFolder)
        btnResetFolder = findViewById(R.id.btnResetFolder)

        panelPatrol = findViewById(R.id.panelPatrol)
        panelPhoto = findViewById(R.id.panelPhoto)
        panelVideo = findViewById(R.id.panelVideo)

        tvWaypointSource = findViewById(R.id.tvWaypointSource)
        chipGroupAvailableWaypoints = findViewById(R.id.chipGroupAvailableWaypoints)
        tvNoWaypoints = findViewById(R.id.tvNoWaypoints)
        tvRouteHeader = findViewById(R.id.tvRouteHeader)
        routeStepsContainer = findViewById(R.id.routeStepsContainer)
        tvRouteEmptyHint = findViewById(R.id.tvRouteEmptyHint)
        spinnerPatrolAction = findViewById(R.id.spinnerPatrolAction)
        etPatrolLoops = findViewById(R.id.etPatrolLoops)
        btnStartPatrol = findViewById(R.id.btnStartPatrol)

        spinnerPhotoWaypoint = findViewById(R.id.spinnerPhotoWaypoint)
        etIntervalMs = findViewById(R.id.etIntervalMs)
        btnContinuousMode = findViewById(R.id.btnContinuousMode)

        toggleVideoQuality = findViewById(R.id.toggleVideoQuality)
        switchRecordAudio = findViewById(R.id.switchRecordAudio)
        tvVideoTimer = findViewById(R.id.tvVideoTimer)
        tvVideoStateHint = findViewById(R.id.tvVideoStateHint)
        btnToggleVideo = findViewById(R.id.btnToggleVideo)
    }

    private fun setupModeToggle() {
        toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressingModeCallback) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btnModePhoto -> AppMode.PHOTO
                R.id.btnModeVideo -> AppMode.VIDEO
                else -> AppMode.PATROL
            }
            applyActiveMode(mode, notifyService = true)
        }
        applyActiveMode(AppMode.PATROL, notifyService = false)
    }

    private fun applyActiveMode(mode: AppMode, notifyService: Boolean) {
        currentMode = mode
        panelPatrol.visibility = if (mode == AppMode.PATROL) View.VISIBLE else View.GONE
        panelPhoto.visibility = if (mode == AppMode.PHOTO) View.VISIBLE else View.GONE
        panelVideo.visibility = if (mode == AppMode.VIDEO) View.VISIBLE else View.GONE

        tvModeOverlay.text = when (mode) {
            AppMode.PATROL -> "MODE: PATROL"
            AppMode.PHOTO -> "MODE: PHOTO"
            AppMode.VIDEO -> "MODE: VIDEO"
        }

        if (notifyService) {
            service?.setActiveMode(mode)
        }
    }

    private fun setupSessionAndStorageControls() {
        btnSelectFolder.setOnClickListener {
            try {
                openFolderLauncher.launch(null)
            } catch (_: ActivityNotFoundException) {
                showBuiltInFolderPickerDialog()
            } catch (_: Exception) {
                showBuiltInFolderPickerDialog()
            }
        }
        btnSelectFolder.setOnLongClickListener {
            showBuiltInFolderPickerDialog()
            true
        }
        btnResetFolder.setOnClickListener {
            service?.resetStorageToDefault()
            Toast.makeText(this, "Save folder reset to default", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupPatrolControls() {
        val actionLabels = listOf(
            "Take photos at each stop (3 photos)",
            "Record continuous video during route",
            "Navigate route only"
        )
        val actionAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, actionLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerPatrolAction.adapter = actionAdapter

        findViewById<Button>(R.id.btnRefreshWaypoints).setOnClickListener {
            val list = service?.refreshAvailableWaypoints().orEmpty()
            Toast.makeText(this, "Waypoints refreshed (${list.size})", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnAddCustomWp).setOnClickListener {
            showAddWaypointDialog()
        }

        findViewById<Button>(R.id.btnRouteAddAll).setOnClickListener {
            service?.addAllWaypointsToRoute()
        }

        findViewById<Button>(R.id.btnRouteClear).setOnClickListener {
            service?.clearRoute()
        }

        findViewById<Button>(R.id.btnRouteSave).setOnClickListener {
            showSaveRouteDialog()
        }

        findViewById<Button>(R.id.btnRouteLoad).setOnClickListener {
            showLoadRouteDialog()
        }

        btnStartPatrol.setOnClickListener {
            pushInputsToService()
            val st = service?.getCurrentState() ?: return@setOnClickListener
            if (st.isAutoPatrolArmed) {
                service?.setAutoPatrolArmed(false)
            } else {
                if (st.activeRoute.isEmpty()) {
                    Toast.makeText(
                        this,
                        "Add at least one waypoint to the route before starting.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                val loops = etPatrolLoops.text?.toString()?.toIntOrNull() ?: 1
                val action = when (spinnerPatrolAction.selectedItemPosition) {
                    1 -> PatrolAction.VIDEO_DURING_PATROL
                    2 -> PatrolAction.NAVIGATE_ONLY
                    else -> PatrolAction.PHOTOS_PER_WP
                }
                if (action == PatrolAction.VIDEO_DURING_PATROL &&
                    switchRecordAudio.isChecked &&
                    !hasAudioPermission()
                ) {
                    requestAudioPermission()
                }
                service?.setAutoPatrolArmed(true, loops, action)
            }
        }
    }

    private fun setupPhotoControls() {
        spinnerPhotoWaypoint.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (suppressingPhotoSpinnerCallback) return
                service?.selectWaypoint(pos)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        findViewById<Button>(R.id.btnGoToWaypoint).setOnClickListener {
            val selected = spinnerPhotoWaypoint.selectedItem as? String ?: return@setOnClickListener
            service?.goToSingleWaypoint(selected)
        }

        findViewById<Button>(R.id.btnEditPose).setOnClickListener {
            showPoseCalibrationDialog()
        }

        findViewById<Button>(R.id.btnTakePhoto).setOnClickListener {
            pushInputsToService()
            service?.captureManualPhoto()
        }

        findViewById<Button>(R.id.btnCaptureBurst).setOnClickListener {
            pushInputsToService()
            service?.captureCurrentWaypointBurst(
                waitStabilization = true,
                advanceAfter = false,
                mode = "STATIC_000"
            )
        }

        findViewById<Button>(R.id.btnLockExposurePhoto).setOnClickListener {
            val msg = service?.lockExposureAndWhiteBalance() ?: "Service not connected"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnZeroYawPhoto).setOnClickListener {
            service?.zeroImuYaw()
            Toast.makeText(this, "IMU Yaw set to 0.0°", Toast.LENGTH_SHORT).show()
        }

        btnContinuousMode.setOnClickListener {
            pushInputsToService()
            val currentlyActive = service?.getCurrentState()?.isContinuousActive == true
            val interval = etIntervalMs.text?.toString()?.toLongOrNull()
                ?: WaypointStore.DEFAULT_CONTINUOUS_INTERVAL_MS
            val label = etSessionName.text?.toString()?.ifBlank { "run" } ?: "run"
            service?.setContinuousCapture(!currentlyActive, interval, label)
        }
    }

    private fun setupVideoControls() {
        toggleVideoQuality.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressingVideoCallbacks) return@addOnButtonCheckedListener
            val use720p = checkedId == R.id.btnQuality720p
            service?.setVideoSettings(use720p = use720p, recordAudio = switchRecordAudio.isChecked)
        }

        switchRecordAudio.setOnCheckedChangeListener { _, isChecked ->
            if (suppressingVideoCallbacks) return@setOnCheckedChangeListener
            if (isChecked && !hasAudioPermission()) {
                requestAudioPermission()
            }
            val use720p = toggleVideoQuality.checkedButtonId == R.id.btnQuality720p
            service?.setVideoSettings(use720p = use720p, recordAudio = isChecked)
        }

        btnToggleVideo.setOnClickListener {
            pushInputsToService()
            val st = service?.getCurrentState() ?: return@setOnClickListener
            if (st.isRecordingVideo) {
                service?.stopVideoRecording()
            } else {
                val use720p = toggleVideoQuality.checkedButtonId == R.id.btnQuality720p
                val wantAudio = switchRecordAudio.isChecked
                if (wantAudio && !hasAudioPermission()) {
                    requestAudioPermission()
                    Toast.makeText(
                        this,
                        "Grant microphone permission or disable audio to record.",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                service?.startVideoRecording(use720p = use720p, recordAudio = wantAudio)
            }
        }

        findViewById<Button>(R.id.btnLockExposureVideo).setOnClickListener {
            val msg = service?.lockExposureAndWhiteBalance() ?: "Service not connected"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        findViewById<Button>(R.id.btnZeroYawVideo).setOnClickListener {
            service?.zeroImuYaw()
            Toast.makeText(this, "IMU Yaw set to 0.0°", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupSurfaceCallback() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                isSurfaceReady = true
                service?.attachPreviewSurface(holder.surface)
            }

            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                isSurfaceReady = false
                service?.detachPreviewSurface()
            }
        })
    }

    private fun pushInputsToService() {
        service?.updateSessionInputs(
            sessionName = etSessionName.text?.toString().orEmpty(),
            luxText = etLux.text?.toString().orEmpty()
        )
    }

    private fun populateInitialFields(state: InspectionForegroundService.UiState) {
        etIntervalMs.setText(state.continuousIntervalMs.toString())
        if (state.sessionName.isNotBlank() && etSessionName.text.isNullOrBlank()) {
            etSessionName.setText(state.sessionName)
        }

        suppressingModeCallback = true
        val modeBtnId = when (state.activeMode) {
            AppMode.PATROL -> R.id.btnModePatrol
            AppMode.PHOTO -> R.id.btnModePhoto
            AppMode.VIDEO -> R.id.btnModeVideo
        }
        toggleMode.check(modeBtnId)
        applyActiveMode(state.activeMode, notifyService = false)
        suppressingModeCallback = false

        suppressingVideoCallbacks = true
        toggleVideoQuality.check(if (state.videoUse720p) R.id.btnQuality720p else R.id.btnQuality1080p)
        switchRecordAudio.isChecked = state.videoRecordAudio
        suppressingVideoCallbacks = false

        onServiceStateChanged(state)
    }

    override fun onServiceStateChanged(state: InspectionForegroundService.UiState) {
        // Header Badges
        if (state.isTemiProSdkActive) {
            tvBadgeSdk.text = "TEMI PRO"
            tvBadgeSdk.setBackgroundResource(R.drawable.bg_badge_green)
            tvBadgeSdk.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            tvBadgeSdk.text = "NO SDK"
            tvBadgeSdk.setBackgroundResource(R.drawable.bg_badge_amber)
            tvBadgeSdk.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        }

        if (state.isCameraOpen) {
            tvBadgeCamera.text = "CAM OK"
            tvBadgeCamera.setBackgroundResource(R.drawable.bg_badge_green)
            tvBadgeCamera.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            tvBadgeCamera.text = "CAM OFF"
            tvBadgeCamera.setBackgroundResource(R.drawable.bg_badge_amber)
            tvBadgeCamera.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
        }

        if (state.isRecordingVideo) {
            val recTime = formatDurationMmSs(state.videoElapsedMs)
            tvBadgeRecording.visibility = View.VISIBLE
            tvBadgeRecording.text = "● REC $recTime"
            tvVideoTimer.text = recTime
            tvVideoTimer.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
            tvVideoStateHint.text = "Recording: ${state.currentVideoFilename ?: "..."}"
        } else {
            tvBadgeRecording.visibility = View.GONE
            tvVideoTimer.text = "00:00"
            tvVideoTimer.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            tvVideoStateHint.text = if (state.videoCounter > 0) {
                "${state.videoCounter} video(s) in session"
            } else {
                "Ready to record"
            }
        }

        tvAeLockBadge.text = if (state.isAeAwbLocked) "AE/AWB LOCKED" else "AE/AWB AUTO"
        tvAeLockBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.isAeAwbLocked) R.color.accent_amber else R.color.text_secondary
            )
        )

        // Telemetry Tiles
        val activeWp = state.waypoints.getOrNull(state.currentWaypointIdx)
        tvTeleWp.text = activeWp?.name ?: "-"

        val yawDeg = Math.toDegrees(state.imu.yawRad.toDouble())
        val imuShort = if (state.imu.isMoving) {
            String.format(Locale.US, "%+.0f° | MOV", yawDeg)
        } else {
            String.format(Locale.US, "%+.0f° | %.1fs", yawDeg, state.imu.stillDurationMs / 1000.0)
        }
        tvTeleImu.text = imuShort
        tvTeleImu.setTextColor(
            ContextCompat.getColor(
                this,
                if (state.imu.isMoving) R.color.accent_amber else R.color.accent_green
            )
        )

        tvTeleLux.text = state.imu.ambientLux?.let { String.format(Locale.US, "%.0f lx", it) } ?: "NA"
        tvTeleCounts.text = "${state.frameCounter}P / ${state.videoCounter}V"

        // Status & Storage
        tvStatus.text = state.statusMessage
        tvDeviceHttp.text = "${state.deviceIp}:${state.httpPort}"
        tvStoragePath.text = state.storageFolderLabel
        btnResetFolder.visibility = if (state.isCustomStorage) View.VISIBLE else View.GONE

        // Photo Waypoint Spinner
        syncPhotoWaypointSpinner(state)

        // Dynamic Waypoints & Route UI (diffed)
        renderAvailableWaypointsIfChanged(state.availableWaypoints, state.isUsingNativeLocations)
        renderRouteStepsIfChanged(state.activeRoute, state.currentRouteStepIdx, state.isAutoPatrolArmed)

        // Patrol CTA Button
        if (state.isAutoPatrolArmed) {
            btnStartPatrol.text = "Stop Patrol (${state.currentRouteStepIdx + 1}/${state.activeRoute.size} • Loop ${state.currentPatrolLoop}/${state.targetPatrolLoops})"
            btnStartPatrol.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_red))
            btnStartPatrol.setTextColor(ContextCompat.getColor(this, R.color.white))
        } else {
            btnStartPatrol.text = "Start Patrol"
            btnStartPatrol.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_cyan))
            btnStartPatrol.setTextColor(ContextCompat.getColor(this, R.color.bg_root))
        }

        // Continuous Photo CTA Button
        if (state.isContinuousActive) {
            btnContinuousMode.text = "Stop Continuous"
            btnContinuousMode.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_red))
            btnContinuousMode.setTextColor(ContextCompat.getColor(this, R.color.white))
        } else {
            btnContinuousMode.text = "Start Continuous"
            btnContinuousMode.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.bg_surface_elevated))
            btnContinuousMode.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        }

        // Video Record CTA Button
        if (state.isRecordingVideo) {
            btnToggleVideo.text = "Stop Recording"
            btnToggleVideo.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_red))
            btnToggleVideo.setTextColor(ContextCompat.getColor(this, R.color.white))
        } else {
            btnToggleVideo.text = "Record Video"
            btnToggleVideo.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_cyan))
            btnToggleVideo.setTextColor(ContextCompat.getColor(this, R.color.bg_root))
        }
        toggleVideoQuality.isEnabled = !state.isRecordingVideo
        switchRecordAudio.isEnabled = !state.isRecordingVideo
    }

    private fun syncPhotoWaypointSpinner(state: InspectionForegroundService.UiState) {
        val names = state.waypoints.map { it.name }
        if (names != lastSpinnerWaypoints) {
            lastSpinnerWaypoints = names
            suppressingPhotoSpinnerCallback = true
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            spinnerPhotoWaypoint.adapter = adapter
            if (state.currentWaypointIdx in names.indices) {
                spinnerPhotoWaypoint.setSelection(state.currentWaypointIdx)
                lastSyncedWaypointIdx = state.currentWaypointIdx
            }
            suppressingPhotoSpinnerCallback = false
        } else if (state.currentWaypointIdx != lastSyncedWaypointIdx && state.currentWaypointIdx in names.indices) {
            lastSyncedWaypointIdx = state.currentWaypointIdx
            suppressingPhotoSpinnerCallback = true
            spinnerPhotoWaypoint.setSelection(state.currentWaypointIdx)
            suppressingPhotoSpinnerCallback = false
        }
    }

    private fun renderAvailableWaypointsIfChanged(waypoints: List<String>, usingNative: Boolean) {
        if (waypoints == lastRenderedAvailableWaypoints && usingNative == lastRenderedUsingNative) {
            return
        }
        lastRenderedAvailableWaypoints = waypoints
        lastRenderedUsingNative = usingNative

        tvWaypointSource.text = if (usingNative) {
            "From Temi map (${waypoints.size}) • Tap to add to route"
        } else {
            "Local list (${waypoints.size}) • Tap to add to route"
        }

        chipGroupAvailableWaypoints.removeAllViews()
        if (waypoints.isEmpty()) {
            tvNoWaypoints.visibility = View.VISIBLE
            return
        }
        tvNoWaypoints.visibility = View.GONE

        val chipBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.chip_bg))
        val chipStroke = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.chip_stroke))
        val chipText = ContextCompat.getColor(this, R.color.text_primary)

        for (wpName in waypoints) {
            val chip = Chip(this).apply {
                text = "+ $wpName"
                isCheckable = false
                isClickable = true
                chipBackgroundColor = chipBg
                chipStrokeColor = chipStroke
                chipStrokeWidth = resources.displayMetrics.density * 1f
                setTextColor(chipText)
                textSize = 12f
                setOnClickListener {
                    service?.addWaypointToRoute(wpName)
                }
            }
            chipGroupAvailableWaypoints.addView(chip)
        }
    }

    private fun renderRouteStepsIfChanged(
        route: List<String>,
        currentStepIdx: Int,
        patrolArmed: Boolean
    ) {
        if (route == lastRenderedRoute &&
            currentStepIdx == lastRenderedRouteStepIdx &&
            patrolArmed == lastRenderedPatrolArmed
        ) {
            return
        }
        lastRenderedRoute = route
        lastRenderedRouteStepIdx = currentStepIdx
        lastRenderedPatrolArmed = patrolArmed

        tvRouteHeader.text = "Route (${route.size} ${if (route.size == 1) "stop" else "stops"})"
        routeStepsContainer.removeAllViews()

        if (route.isEmpty()) {
            tvRouteEmptyHint.visibility = View.VISIBLE
            return
        }
        tvRouteEmptyHint.visibility = View.GONE

        val inflater = LayoutInflater.from(this)
        route.forEachIndexed { idx, wpName ->
            val row = inflater.inflate(R.layout.item_route_step, routeStepsContainer, false)
            val isActiveStep = patrolArmed && idx == currentStepIdx
            row.setBackgroundResource(
                if (isActiveStep) R.drawable.bg_route_step_active else R.drawable.bg_route_step
            )

            val tvIndex = row.findViewById<TextView>(R.id.tvStepIndex)
            val tvName = row.findViewById<TextView>(R.id.tvStepName)
            val tvActiveTag = row.findViewById<TextView>(R.id.tvStepActiveTag)
            val btnUp = row.findViewById<Button>(R.id.btnStepUp)
            val btnDown = row.findViewById<Button>(R.id.btnStepDown)
            val btnRemove = row.findViewById<Button>(R.id.btnStepRemove)

            tvIndex.text = "${idx + 1}"
            tvName.text = wpName
            tvActiveTag.visibility = if (isActiveStep) View.VISIBLE else View.GONE

            btnUp.isEnabled = !patrolArmed && idx > 0
            btnUp.alpha = if (btnUp.isEnabled) 1f else 0.3f
            btnDown.isEnabled = !patrolArmed && idx < route.lastIndex
            btnDown.alpha = if (btnDown.isEnabled) 1f else 0.3f
            btnRemove.isEnabled = !patrolArmed
            btnRemove.alpha = if (btnRemove.isEnabled) 1f else 0.3f

            btnUp.setOnClickListener { service?.moveRouteStep(idx, idx - 1) }
            btnDown.setOnClickListener { service?.moveRouteStep(idx, idx + 1) }
            btnRemove.setOnClickListener { service?.removeRouteStep(idx) }

            routeStepsContainer.addView(row)
        }
    }

    // ---------------------------------------------------------
    // Dialogs (Folder Fallback, Custom WP, Pose Calibration, Save/Load Route)
    // ---------------------------------------------------------
    private fun showBuiltInFolderPickerDialog() {
        val options = arrayOf(
            "Default (Pictures/temi_datasets)",
            "Videos (Movies/temi_videos)",
            "DCIM (DCIM/TemiInspector)",
            "Enter custom subfolder..."
        )
        AlertDialog.Builder(this)
            .setTitle("Select save folder")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> service?.resetStorageToDefault()
                    1 -> {
                        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "temi_videos")
                        service?.setStorageCustomDir(dir)
                    }
                    2 -> {
                        val dir = File(getExternalFilesDir(Environment.DIRECTORY_DCIM), "TemiInspector")
                        service?.setStorageCustomDir(dir)
                    }
                    3 -> showCustomSubfolderInputDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCustomSubfolderInputDialog() {
        val input = EditText(this).apply {
            hint = "e.g. building_A_inspection"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("Custom folder name")
            .setMessage("It will be created inside the app's external storage:")
            .setView(input)
            .setPositiveButton("Use folder") { _, _ ->
                val raw = input.text.toString().trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
                if (raw.isNotEmpty()) {
                    val base = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                        ?: getExternalFilesDir(null)
                    if (base != null) {
                        service?.setStorageCustomDir(File(base, raw))
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddWaypointDialog() {
        val input = EditText(this).apply {
            hint = "Exact waypoint name (e.g. entrance)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("Add manual waypoint")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    service?.addCustomWaypoint(name)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPoseCalibrationDialog() {
        val state = service?.getCurrentState() ?: return
        val idx = state.currentWaypointIdx
        val wp = state.waypoints.getOrNull(idx) ?: return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etX = EditText(this).apply {
            hint = "X (m)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format(Locale.US, "%.2f", wp.x))
        }
        val etY = EditText(this).apply {
            hint = "Y (m)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format(Locale.US, "%.2f", wp.y))
        }
        val etTheta = EditText(this).apply {
            hint = "θ (°)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(String.format(Locale.US, "%.1f", Math.toDegrees(wp.thetaRad.toDouble())))
        }
        container.addView(etX)
        container.addView(etY)
        container.addView(etTheta)

        AlertDialog.Builder(this)
            .setTitle("Calibrate Pose: ${wp.name}")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                val x = etX.text.toString().toFloatOrNull() ?: wp.x
                val y = etY.text.toString().toFloatOrNull() ?: wp.y
                val thetaDeg = etTheta.text.toString().toFloatOrNull()
                    ?: Math.toDegrees(wp.thetaRad.toDouble()).toFloat()
                val thetaRad = Math.toRadians(thetaDeg.toDouble()).toFloat()
                service?.updateWaypointPose(idx, x, y, thetaRad)
                Toast.makeText(this, "Pose saved for ${wp.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSaveRouteDialog() {
        val state = service?.getCurrentState() ?: return
        if (state.activeRoute.isEmpty()) {
            Toast.makeText(this, "Current route is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "Route name (e.g. Ground_Floor)"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("Save route (${state.activeRoute.size} stops)")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    service?.saveCurrentRouteAs(name)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLoadRouteDialog() {
        val routes = service?.getCurrentState()?.savedRoutes.orEmpty()
        if (routes.isEmpty()) {
            Toast.makeText(this, "No saved routes yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = routes.map { "${it.name} (${it.waypoints.size}: ${it.waypoints.joinToString(" → ")})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Load saved route")
            .setItems(labels) { _, which ->
                service?.loadSavedRoute(routes[which].name)
            }
            .setNeutralButton("Delete route...") { _, _ ->
                showDeleteRouteDialog(routes)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDeleteRouteDialog(routes: List<PatrolRoute>) {
        val names = routes.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Delete route")
            .setItems(names) { _, which ->
                service?.deleteSavedRoute(names[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatDurationMmSs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }

    // ---------------------------------------------------------
    // Permissions & Service Startup
    // ---------------------------------------------------------
    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQ_AUDIO_PERMISSION
        )
    }

    private fun requestRequiredPermissionsAndStartService() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        } else {
            startInspectionService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_PERMISSIONS -> {
                startInspectionService()
                service?.openCameraIfPermitted()
            }
            REQ_AUDIO_PERMISSION -> {
                val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    suppressingVideoCallbacks = true
                    switchRecordAudio.isChecked = false
                    suppressingVideoCallbacks = false
                    val use720p = toggleVideoQuality.checkedButtonId == R.id.btnQuality720p
                    service?.setVideoSettings(use720p = use720p, recordAudio = false)
                    Toast.makeText(this, "Audio disabled (permission denied)", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startInspectionService() {
        val intent = Intent(this, InspectionForegroundService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }
}
