package hn.unitec.temiinspector

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.robotemi.sdk.Robot
import com.robotemi.sdk.listeners.OnGoToLocationStatusChangedListener
import com.robotemi.sdk.listeners.OnLocationsUpdatedListener
import com.robotemi.sdk.listeners.OnRobotReadyListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Foreground camera + IMU + Temi SDK + local media storage + HTTP control service.
 * Supports 3 operating modes (Patrol, Photo, Video), live Temi waypoint discovery,
 * custom route execution, and SAF/custom folder storage.
 */
class InspectionForegroundService :
    Service(),
    ImuMotionMonitor.Listener,
    LocalControlHttpServer.RequestHandler,
    OnGoToLocationStatusChangedListener,
    OnLocationsUpdatedListener,
    OnRobotReadyListener {

    companion object {
        private const val TAG = "TemiInspectService"
        private const val CHANNEL_ID = "temi_inspector_channel"
        private const val NOTIFICATION_ID = 1001
        const val HTTP_PORT = 8088

        const val IMG_WIDTH = 1920
        const val IMG_HEIGHT = 1080
        const val STABILIZATION_MS = 2000L
        const val PHOTOS_PER_WAYPOINT = 3
        const val PHOTO_SPACING_MS = 400L

        private const val CSV_HEADER =
            "frame_id,filename,t_cap_ms,t_cap_mono_ns,clock_offset_ms,mode,waypoint," +
                "x_r,y_r,theta_r,imu_yaw_rad,pose_source,nav_status,lux,lux_sensor,ae_awb_locked,sha256\n"
    }

    data class UiState(
        val deviceIp: String,
        val httpPort: Int,
        val activeMode: AppMode,
        val sessionName: String,
        val sessionPath: String?,
        val storageFolderLabel: String,
        val isCustomStorage: Boolean,
        val frameCounter: Int,
        val videoCounter: Int,
        val currentWaypointIdx: Int,
        val waypoints: List<WaypointPose>,
        val availableWaypoints: List<String>,
        val isUsingNativeLocations: Boolean,
        val activeRoute: List<String>,
        val savedRoutes: List<PatrolRoute>,
        val currentRouteStepIdx: Int,
        val currentPatrolLoop: Int,
        val targetPatrolLoops: Int,
        val activePatrolAction: PatrolAction,
        val isCameraOpen: Boolean,
        val isAeAwbLocked: Boolean,
        val hwAeLockSupported: Boolean,
        val hwAwbLockSupported: Boolean,
        val isAutoPatrolArmed: Boolean,
        val isContinuousActive: Boolean,
        val continuousIntervalMs: Long,
        val isRecordingVideo: Boolean,
        val videoElapsedMs: Long,
        val currentVideoFilename: String?,
        val videoUse720p: Boolean,
        val videoRecordAudio: Boolean,
        val isTemiProSdkActive: Boolean,
        val imu: ImuMotionMonitor.Snapshot,
        val statusMessage: String
    )

    interface StateListener {
        fun onServiceStateChanged(state: UiState)
    }

    private data class PendingMeta(
        val frameId: Int,
        val sessionName: String,
        val tCapMs: Long,
        val tCapMonoNs: Long,
        val mode: String,
        val waypoint: String,
        val x: Float,
        val y: Float,
        val yaw: Float,
        val imuYaw: Float,
        val poseSource: String,
        val navStatus: String,
        val lux: String,
        val luxSensor: Float?,
        val aeAwbLocked: Boolean
    )

    inner class LocalBinder : Binder() {
        fun getService(): InspectionForegroundService = this@InspectionForegroundService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var waypointStore: WaypointStore
    private lateinit var storageManager: MediaStorageManager
    private lateinit var imuMonitor: ImuMotionMonitor
    private lateinit var httpServer: LocalControlHttpServer
    private var robot: Robot? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // Camera2 & Video
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var captureSize: Size = Size(IMG_WIDTH, IMG_HEIGHT)
    private var videoSize1080p: Size = Size(1920, 1080)
    private var videoSize720p: Size = Size(1280, 720)

    private var mediaRecorder: MediaRecorder? = null
    private var mediaRecorderSurface: Surface? = null
    private var activeVideoTarget: MediaStorageManager.VideoOutputTarget? = null
    private var activeVideoResolutionStr: String = "1920x1080"
    private var activeVideoAudioFlag: Boolean = false
    private var activeVideoModeLabel: String = "VIDEO"
    private var activeVideoWaypointLabel: String = "-"
    private var activeVideoRouteLabel: String = "-"
    private var videoStartWallMs: Long = 0L
    private var videoStartElapsedMs: Long = 0L

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var isCameraOpen = false
    @Volatile private var isOpeningCamera = false
    @Volatile private var hwAeLockSupported = false
    @Volatile private var hwAwbLockSupported = false
    @Volatile private var isAeAwbLocked = false

    @Volatile private var isRecordingVideo = false
    @Volatile private var videoUse720p = false
    @Volatile private var videoRecordAudio = false
    @Volatile private var currentVideoFilename: String? = null
    @Volatile private var videoCounter = 0

    // Session, Waypoints, Route & Patrol State
    private val pendingMetaQueue = ArrayDeque<PendingMeta>()
    private var waypoints: MutableList<WaypointPose> = mutableListOf()
    private var availableWaypoints: MutableList<String> = mutableListOf()
    private var activeRoute: MutableList<String> = mutableListOf()
    private var savedRoutes: MutableList<PatrolRoute> = mutableListOf()

    @Volatile private var isUsingNativeLocations = false
    @Volatile private var activeMode: AppMode = AppMode.PATROL
    @Volatile private var currentWaypointIdx = 0
    @Volatile private var activeSessionName = ""
    @Volatile private var manualLuxText = ""
    @Volatile private var sessionInitialized = false
    @Volatile private var frameCounter = 0

    @Volatile private var isAutoPatrolArmed = false
    @Volatile private var targetPatrolLoops = 1
    @Volatile private var currentPatrolLoop = 1
    @Volatile private var currentRouteStepIdx = 0
    @Volatile private var activePatrolAction = PatrolAction.PHOTOS_PER_WP
    @Volatile private var isBurstInProgress = false
    @Volatile private var isContinuousActive = false
    @Volatile private var continuousIntervalMs = WaypointStore.DEFAULT_CONTINUOUS_INTERVAL_MS
    @Volatile private var continuousLabel = "run"
    @Volatile private var statusMessage = "Service started (HTTP :$HTTP_PORT)"

    @Volatile private var stateListener: StateListener? = null

    private val scheduledBurstRunnables = mutableListOf<Runnable>()

    private val continuousCaptureRunnable = object : Runnable {
        override fun run() {
            if (!isContinuousActive) return
            captureSinglePhoto(
                waypointName = "cont_$continuousLabel",
                mode = "CONTINUOUS_025"
            )
            mainHandler.postDelayed(this, continuousIntervalMs)
        }
    }

    private val videoTimerRunnable = object : Runnable {
        override fun run() {
            if (!isRecordingVideo) return
            notifyStateChanged()
            mainHandler.postDelayed(this, 500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        waypointStore = WaypointStore(this)
        storageManager = MediaStorageManager(this, waypointStore)

        waypoints = waypointStore.loadWaypoints().toMutableList()
        activeRoute = waypointStore.loadActiveRoute().toMutableList()
        savedRoutes = waypointStore.loadSavedRoutes().toMutableList()
        continuousIntervalMs = waypointStore.loadContinuousIntervalMs()

        try {
            robot = Robot.getInstance()
            robot?.addOnRobotReadyListener(this)
            robot?.addOnLocationsUpdatedListener(this)
            robot?.addOnGoToLocationStatusChangedListener(this)
        } catch (t: Throwable) {
            Log.w(TAG, "Robot.getInstance() unavailable: ${t.message}")
        }

        refreshAvailableWaypointsInternal(notify = false)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TemiInspector::CaptureWakeLock")
        wakeLock?.acquire(4 * 60 * 60 * 1000L)

        startBackgroundThread()

        imuMonitor = ImuMotionMonitor(this, stabilizationMs = STABILIZATION_MS).apply {
            listener = this@InspectionForegroundService
            start()
        }

        httpServer = LocalControlHttpServer(HTTP_PORT, this).apply {
            start()
        }

        startForegroundNotification()
        openCameraIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        openCameraIfPermitted()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        try {
            robot?.removeOnRobotReadyListener(this)
            robot?.removeOnLocationsUpdateListener(this)
            robot?.removeOnGoToLocationStatusChangedListener(this)
        } catch (_: Throwable) {
        }
        isContinuousActive = false
        isAutoPatrolArmed = false
        cancelPendingBurstRunnables()
        mainHandler.removeCallbacksAndMessages(null)
        if (isRecordingVideo) {
            stopMediaRecorderSyncOnDestroy()
        }
        httpServer.stop()
        imuMonitor.stop()
        closeCamera()
        stopBackgroundThread()
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    // ---------------------------------------------------------
    // Temi SDK Callbacks
    // ---------------------------------------------------------
    override fun onRobotReady(isReady: Boolean) {
        Log.i(TAG, "onRobotReady: $isReady")
        if (isReady) {
            refreshAvailableWaypoints()
        } else {
            notifyStateChanged()
        }
    }

    override fun onLocationsUpdated(locations: List<String>) {
        Log.i(TAG, "onLocationsUpdated: $locations")
        refreshAvailableWaypointsInternal(explicitNative = locations, notify = true)
    }

    // ---------------------------------------------------------
    // Public API for Activity & Remote Control
    // ---------------------------------------------------------
    fun setStateListener(listener: StateListener?) {
        stateListener = listener
        notifyStateChanged()
    }

    fun getCurrentState(): UiState = synchronized(this) {
        val elapsedVideo = if (isRecordingVideo && videoStartElapsedMs > 0L) {
            (SystemClock.elapsedRealtime() - videoStartElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val activeSession = activeSessionName.ifBlank { "no_session" }
        UiState(
            deviceIp = getLocalIpv4Address(),
            httpPort = HTTP_PORT,
            activeMode = activeMode,
            sessionName = activeSessionName,
            sessionPath = if (sessionInitialized) storageManager.getCurrentSessionDisplayPath(activeSession) else null,
            storageFolderLabel = storageManager.getDisplayFolderLabel(),
            isCustomStorage = storageManager.isCustomFolderSelected(),
            frameCounter = frameCounter,
            videoCounter = videoCounter,
            currentWaypointIdx = currentWaypointIdx,
            waypoints = waypoints.toList(),
            availableWaypoints = availableWaypoints.toList(),
            isUsingNativeLocations = isUsingNativeLocations,
            activeRoute = activeRoute.toList(),
            savedRoutes = savedRoutes.toList(),
            currentRouteStepIdx = currentRouteStepIdx,
            currentPatrolLoop = currentPatrolLoop,
            targetPatrolLoops = targetPatrolLoops,
            activePatrolAction = activePatrolAction,
            isCameraOpen = isCameraOpen,
            isAeAwbLocked = isAeAwbLocked,
            hwAeLockSupported = hwAeLockSupported,
            hwAwbLockSupported = hwAwbLockSupported,
            isAutoPatrolArmed = isAutoPatrolArmed,
            isContinuousActive = isContinuousActive,
            continuousIntervalMs = continuousIntervalMs,
            isRecordingVideo = isRecordingVideo,
            videoElapsedMs = elapsedVideo,
            currentVideoFilename = currentVideoFilename,
            videoUse720p = videoUse720p,
            videoRecordAudio = videoRecordAudio,
            isTemiProSdkActive = isTemiProSdkActive(),
            imu = imuMonitor.currentSnapshot(),
            statusMessage = statusMessage
        )
    }

    fun setActiveMode(mode: AppMode) {
        activeMode = mode
        notifyStateChanged()
    }

    fun setStorageTreeUri(uri: Uri) {
        storageManager.setTreeUri(uri)
        updateStatus("Save folder set: ${storageManager.getDisplayFolderLabel()}")
    }

    fun setStorageCustomDir(dir: File) {
        storageManager.setCustomDirectory(dir)
        updateStatus("Save folder set: ${storageManager.getDisplayFolderLabel()}")
    }

    fun resetStorageToDefault() {
        storageManager.resetToDefault()
        updateStatus("Save folder reset to default")
    }

    fun setVideoSettings(use720p: Boolean, recordAudio: Boolean) {
        videoUse720p = use720p
        videoRecordAudio = recordAudio
        notifyStateChanged()
    }

    fun refreshAvailableWaypoints(): List<String> {
        return refreshAvailableWaypointsInternal(notify = true)
    }

    private fun refreshAvailableWaypointsInternal(
        explicitNative: List<String>? = null,
        notify: Boolean = true
    ): List<String> {
        val nativeRaw = try {
            explicitNative ?: robot?.locations ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val nativeClean = nativeRaw.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        synchronized(this) {
            if (nativeClean.isNotEmpty()) {
                isUsingNativeLocations = true
                val existingByLower = waypoints.associateBy { it.name.lowercase(Locale.US) }
                val merged = mutableListOf<WaypointPose>()
                for (name in nativeClean) {
                    val prev = existingByLower[name.lowercase(Locale.US)]
                    merged.add(
                        if (prev != null) prev.copy(name = name)
                        else WaypointPose(name, 0f, 0f, 0f)
                    )
                }
                for (old in waypoints) {
                    if (nativeClean.none { it.equals(old.name, ignoreCase = true) }) {
                        merged.add(old)
                    }
                }
                waypoints = merged
                waypointStore.saveWaypoints(waypoints)
                availableWaypoints = nativeClean.toMutableList()
            } else {
                isUsingNativeLocations = false
                availableWaypoints = waypoints.map { it.name }.toMutableList()
            }
            if (currentWaypointIdx !in waypoints.indices) {
                currentWaypointIdx = 0
            }
        }
        if (notify) notifyStateChanged()
        return synchronized(this) { availableWaypoints.toList() }
    }

    fun addCustomWaypoint(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        synchronized(this) {
            if (waypoints.none { it.name.equals(clean, ignoreCase = true) }) {
                waypoints.add(WaypointPose(clean, 0f, 0f, 0f))
                waypointStore.saveWaypoints(waypoints)
            }
            if (availableWaypoints.none { it.equals(clean, ignoreCase = true) }) {
                availableWaypoints.add(clean)
            }
            currentWaypointIdx = waypoints.indexOfFirst { it.name.equals(clean, ignoreCase = true) }.coerceAtLeast(0)
        }
        updateStatus("Waypoint added: $clean")
    }

    fun goToSingleWaypoint(name: String) {
        if (isAutoPatrolArmed) {
            updateStatus("Stop active patrol before sending manual navigation.")
            return
        }
        val r = robot
        if (r == null) {
            updateStatus("Temi SDK unavailable to navigate to $name.")
            return
        }
        val native = try {
            r.locations
        } catch (_: Throwable) {
            emptyList()
        }
        val target = native.firstOrNull { it.equals(name, ignoreCase = true) }
        if (target == null) {
            updateStatus("'$name' does not exist on Temi's current map.")
            return
        }
        synchronized(this) {
            val idx = waypoints.indexOfFirst { it.name.equals(target, ignoreCase = true) }
            if (idx >= 0) currentWaypointIdx = idx
        }
        updateStatus("Navigating to $target...")
        r.goTo(target)
    }

    fun addWaypointToRoute(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        synchronized(this) {
            activeRoute.add(clean)
            waypointStore.saveActiveRoute(activeRoute)
        }
        updateStatus("Added '$clean' to route (${activeRoute.size} stops)")
    }

    fun removeRouteStep(index: Int) {
        synchronized(this) {
            if (index in activeRoute.indices) {
                val removed = activeRoute.removeAt(index)
                waypointStore.saveActiveRoute(activeRoute)
                updateStatus("Removed '$removed' from route")
            }
        }
    }

    fun moveRouteStep(fromIdx: Int, toIdx: Int) {
        synchronized(this) {
            if (fromIdx in activeRoute.indices && toIdx in activeRoute.indices && fromIdx != toIdx) {
                val item = activeRoute.removeAt(fromIdx)
                activeRoute.add(toIdx, item)
                waypointStore.saveActiveRoute(activeRoute)
            }
        }
        notifyStateChanged()
    }

    fun clearRoute() {
        synchronized(this) {
            activeRoute.clear()
            waypointStore.saveActiveRoute(activeRoute)
        }
        updateStatus("Route cleared")
    }

    fun addAllWaypointsToRoute() {
        synchronized(this) {
            val source = if (availableWaypoints.isNotEmpty()) availableWaypoints else waypoints.map { it.name }
            activeRoute.clear()
            activeRoute.addAll(source)
            waypointStore.saveActiveRoute(activeRoute)
        }
        updateStatus("Route populated with ${activeRoute.size} available waypoints")
    }

    fun saveCurrentRouteAs(name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        synchronized(this) {
            if (activeRoute.isEmpty()) return false
            val existingIdx = savedRoutes.indexOfFirst { it.name.equals(clean, ignoreCase = true) }
            val route = PatrolRoute(clean, activeRoute.toList())
            if (existingIdx >= 0) {
                savedRoutes[existingIdx] = route
            } else {
                savedRoutes.add(route)
            }
            waypointStore.saveSavedRoutes(savedRoutes)
        }
        updateStatus("Route '$clean' saved (${activeRoute.size} stops)")
        return true
    }

    fun loadSavedRoute(name: String) {
        synchronized(this) {
            val found = savedRoutes.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return
            activeRoute.clear()
            activeRoute.addAll(found.waypoints)
            waypointStore.saveActiveRoute(activeRoute)
        }
        updateStatus("Route '$name' loaded (${activeRoute.size} stops)")
    }

    fun deleteSavedRoute(name: String) {
        synchronized(this) {
            savedRoutes.removeAll { it.name.equals(name, ignoreCase = true) }
            waypointStore.saveSavedRoutes(savedRoutes)
        }
        updateStatus("Route '$name' deleted")
    }

    fun attachPreviewSurface(surface: Surface) {
        bgHandler?.post {
            previewSurface = surface
            if (cameraDevice != null) {
                createCameraSessionOnBgThread()
            } else {
                openCameraIfPermitted()
            }
        }
    }

    fun detachPreviewSurface() {
        bgHandler?.post {
            previewSurface = null
            if (cameraDevice != null) {
                createCameraSessionOnBgThread()
            }
        }
    }

    fun openCameraIfPermitted() {
        if (isCameraOpen || isOpeningCamera) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("Camera permission required. Grant it on screen.")
            return
        }
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull() ?: run {
            updateStatus("No camera detected on Temi.")
            return
        }

        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            hwAeLockSupported = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
            hwAwbLockSupported = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            selectBestCameraSizes(map)
            Log.i(
                TAG,
                "Camera $cameraId | hwAeLock=$hwAeLockSupported | hwAwbLock=$hwAwbLockSupported | " +
                    "jpeg=$captureSize | vid1080=$videoSize1080p | vid720=$videoSize720p"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error reading CameraCharacteristics", e)
        }

        if (imageReader == null) {
            imageReader = ImageReader.newInstance(captureSize.width, captureSize.height, ImageFormat.JPEG, 4).apply {
                setOnImageAvailableListener({ reader ->
                    reader.acquireLatestImage()?.use { image ->
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        savePhotoBytes(bytes)
                    }
                }, bgHandler)
            }
        }

        isOpeningCamera = true
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    isOpeningCamera = false
                    isCameraOpen = true
                    cameraDevice = camera
                    createCameraSessionOnBgThread()
                    val lockNote = if (hwAeLockSupported && hwAwbLockSupported) {
                        "HW AE/AWB"
                    } else {
                        "Built-in UVC"
                    }
                    updateStatus("Camera ready (${captureSize.width}×${captureSize.height}, $lockNote). HTTP :$HTTP_PORT")
                }

                override fun onDisconnected(camera: CameraDevice) {
                    isOpeningCamera = false
                    isCameraOpen = false
                    camera.close()
                    cameraDevice = null
                    updateStatus("Camera disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    isOpeningCamera = false
                    isCameraOpen = false
                    camera.close()
                    cameraDevice = null
                    updateStatus("Camera error ($error)")
                }
            }, bgHandler)
        } catch (e: SecurityException) {
            isOpeningCamera = false
            updateStatus("Camera permission denied: ${e.message}")
        } catch (e: Exception) {
            isOpeningCamera = false
            updateStatus("Error opening camera: ${e.message}")
        }
    }

    private fun selectBestCameraSizes(map: StreamConfigurationMap?) {
        if (map == null) return
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        if (jpegSizes.isNotEmpty()) {
            captureSize = pickClosestSize(jpegSizes, IMG_WIDTH, IMG_HEIGHT)
        }
        val recSizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
        if (recSizes.isNotEmpty()) {
            videoSize1080p = pickClosestSize(recSizes, 1920, 1080)
            videoSize720p = pickClosestSize(recSizes, 1280, 720)
        }
    }

    private fun pickClosestSize(sizes: List<Size>, targetW: Int, targetH: Int): Size {
        val exact = sizes.firstOrNull { it.width == targetW && it.height == targetH }
        if (exact != null) return exact
        return sizes.minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) }
            ?: Size(targetW, targetH)
    }

    fun updateSessionInputs(sessionName: String, luxText: String) {
        val cleanName = sessionName.trim()
        manualLuxText = luxText.trim()
        if (cleanName.isNotEmpty() && cleanName != activeSessionName) {
            activeSessionName = cleanName
            sessionInitialized = false
        }
    }

    fun ensureSessionInitialized(forceNew: Boolean = false) {
        if (!forceNew && sessionInitialized) return
        val name = activeSessionName.ifBlank {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            "session_$stamp".also { activeSessionName = it }
        }
        sessionInitialized = true
        frameCounter = 0
        videoCounter = 0
        updateStatus("Active session: $name (${storageManager.getDisplayFolderLabel()})")
    }

    fun selectWaypoint(index: Int) {
        synchronized(this) {
            if (index in waypoints.indices) {
                currentWaypointIdx = index
            }
        }
        notifyStateChanged()
    }

    fun selectWaypointByName(name: String) {
        synchronized(this) {
            val idx = waypoints.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            if (idx >= 0) {
                currentWaypointIdx = idx
            }
        }
        notifyStateChanged()
    }

    fun updateWaypointPose(index: Int, x: Float, y: Float, thetaRad: Float) {
        synchronized(this) {
            if (index in waypoints.indices) {
                val old = waypoints[index]
                waypoints[index] = old.copy(x = x, y = y, thetaRad = thetaRad)
                waypointStore.saveWaypoints(waypoints)
                updateStatus(
                    "Pose saved ${old.name}: x=${"%.2f".format(x)}, y=${"%.2f".format(y)}, θ=${"%.1f".format(Math.toDegrees(thetaRad.toDouble()))}°"
                )
            }
        }
    }

    fun zeroImuYaw() {
        imuMonitor.zeroYawReference()
        updateStatus("IMU Yaw reference zeroed to 0.0°")
    }

    fun lockExposureAndWhiteBalance(): String {
        isAeAwbLocked = true
        bgHandler?.post {
            val builder = previewBuilder
            val session = captureSession
            if (builder != null && session != null && previewSurface != null) {
                try {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    builder.set(CaptureRequest.SENSOR_SENSITIVITY, 200)
                    builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 1000000000L / 125L)
                    builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
                    builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    session.setRepeatingRequest(builder.build(), null, bgHandler)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to update previewBuilder with AE/AWB lock", e)
                }
            }
        }
        val msg = if (hwAeLockSupported && hwAwbLockSupported) {
            "Hardware AE/AWB locked."
        } else {
            "AE/AWB lock flagged for capture (note: Temi UVC HAL reports aeLockAvailable=false; keep lighting constant)."
        }
        updateStatus(msg)
        return msg
    }

    fun captureManualPhoto() {
        if (isRecordingVideo) {
            updateStatus("Stop video recording before taking photos.")
            return
        }
        ensureSessionInitialized()
        val wpName = currentWaypoint()?.name ?: "manual"
        captureSinglePhoto(waypointName = "${wpName}_manual", mode = "MANUAL")
    }

    fun captureCurrentWaypointBurst(
        waitStabilization: Boolean = true,
        advanceAfter: Boolean = true,
        count: Int = PHOTOS_PER_WAYPOINT,
        spacingMs: Long = PHOTO_SPACING_MS,
        mode: String = "STATIC_000",
        explicitWaypoint: String? = null
    ) {
        if (isRecordingVideo) {
            updateStatus("Stop video recording before capturing burst.")
            return
        }
        ensureSessionInitialized()
        val targetWp = explicitWaypoint ?: (currentWaypoint()?.name ?: "wp1")
        val delayMs = if (waitStabilization) STABILIZATION_MS else 0L
        isBurstInProgress = true
        cancelPendingBurstRunnables()

        updateStatus(
            if (waitStabilization) "At $targetWp: waiting ${STABILIZATION_MS / 1000.0} s for stabilization..."
            else "Capturing $count photos at $targetWp..."
        )

        val startBurstRunnable = Runnable {
            for (k in 0 until count) {
                val photoRun = Runnable {
                    captureSinglePhoto(waypointName = targetWp, mode = mode)
                }
                scheduleBurstRunnable(photoRun, k * spacingMs)
            }
            val finishRun = Runnable {
                isBurstInProgress = false
                if (advanceAfter) {
                    advanceWaypointOrFinishAutoPatrol(targetWp)
                } else {
                    updateStatus("Capture complete at $targetWp ($frameCounter photos in session).")
                }
            }
            scheduleBurstRunnable(finishRun, count * spacingMs + 250L)
        }
        scheduleBurstRunnable(startBurstRunnable, delayMs)
    }

    private fun scheduleBurstRunnable(r: Runnable, delayMs: Long) {
        synchronized(scheduledBurstRunnables) {
            scheduledBurstRunnables.add(r)
        }
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelPendingBurstRunnables() {
        synchronized(scheduledBurstRunnables) {
            for (r in scheduledBurstRunnables) {
                mainHandler.removeCallbacks(r)
            }
            scheduledBurstRunnables.clear()
        }
        isBurstInProgress = false
    }

    fun setAutoPatrolArmed(
        armed: Boolean,
        loops: Int = 1,
        action: PatrolAction = activePatrolAction
    ) {
        if (armed) {
            activePatrolAction = action
            val routeSnapshot = synchronized(this) { activeRoute.toList() }
            if (routeSnapshot.isEmpty()) {
                updateStatus("Route is empty. Tap waypoints to build your route.")
                return
            }
            val r = robot
            if (r == null) {
                updateStatus("ERROR: Robot SDK not initialized (robot=null).")
                isAutoPatrolArmed = false
                updateNotificationText()
                return
            }

            val nativeLocations = try {
                r.locations
            } catch (_: Throwable) {
                emptyList()
            }
            val missing = routeSnapshot.filter { stop ->
                nativeLocations.none { it.equals(stop, ignoreCase = true) }
            }
            if (missing.isNotEmpty()) {
                updateStatus("ERROR: Stops not found on Temi: $missing. Available: $nativeLocations")
                isAutoPatrolArmed = false
                updateNotificationText()
                return
            }

            if (action == PatrolAction.PHOTOS_PER_WP && isRecordingVideo) {
                stopVideoRecording()
            }

            setContinuousCapture(false)
            ensureSessionInitialized()
            imuMonitor.resetArrivalArming()

            isAutoPatrolArmed = true
            targetPatrolLoops = loops.coerceAtLeast(1)
            currentPatrolLoop = 1
            currentRouteStepIdx = 0

            val firstStop = resolveNativeLocationName(routeSnapshot[0], nativeLocations)
            syncCurrentWaypointIdxToName(firstStop)

            if (action == PatrolAction.VIDEO_DURING_PATROL && !isRecordingVideo) {
                startVideoRecording(
                    use720p = videoUse720p,
                    recordAudio = videoRecordAudio,
                    modeLabel = "PATROL_VIDEO",
                    waypointLabel = firstStop,
                    routeLabel = routeSnapshot.joinToString("->")
                )
            }

            val actionLabel = when (action) {
                PatrolAction.PHOTOS_PER_WP -> "Photos/WP"
                PatrolAction.VIDEO_DURING_PATROL -> "Continuous Video"
                PatrolAction.NAVIGATE_ONLY -> "Navigate Only"
            }
            updateStatus(
                "Patrol ARMED [$actionLabel] (Loop 1/$targetPatrolLoops, stop 1/${routeSnapshot.size}). Going to $firstStop."
            )
            r.goTo(firstStop)
        } else {
            isAutoPatrolArmed = false
            cancelPendingBurstRunnables()
            try {
                robot?.stopMovement()
            } catch (_: Throwable) {
            }
            if (isRecordingVideo && activePatrolAction == PatrolAction.VIDEO_DURING_PATROL) {
                stopVideoRecording()
            }
            updateStatus("Patrol stopped.")
        }
        updateNotificationText()
    }

    fun setContinuousCapture(active: Boolean, intervalMs: Long? = null, label: String? = null) {
        if (intervalMs != null) {
            continuousIntervalMs = intervalMs.coerceIn(150L, 5000L)
            waypointStore.saveContinuousIntervalMs(continuousIntervalMs)
        }
        if (!label.isNullOrBlank()) {
            continuousLabel = label.trim()
        }
        if (active) {
            if (isRecordingVideo) {
                updateStatus("Stop video recording before starting continuous capture.")
                return
            }
            isAutoPatrolArmed = false
            ensureSessionInitialized()
            isContinuousActive = true
            mainHandler.removeCallbacks(continuousCaptureRunnable)
            mainHandler.post(continuousCaptureRunnable)
            val fps = 1000.0 / continuousIntervalMs
            updateStatus("Continuous mode ACTIVE (${String.format(Locale.US, "%.1f", fps)} FPS).")
        } else {
            isContinuousActive = false
            mainHandler.removeCallbacks(continuousCaptureRunnable)
            updateStatus("Continuous mode stopped ($frameCounter photos in session).")
        }
        updateNotificationText()
    }

    // ---------------------------------------------------------
    // Video Recording (MediaRecorder + Camera2)
    // ---------------------------------------------------------
    fun startVideoRecording(
        use720p: Boolean = videoUse720p,
        recordAudio: Boolean = videoRecordAudio,
        modeLabel: String = "VIDEO_MANUAL",
        waypointLabel: String? = null,
        routeLabel: String? = null
    ) {
        videoUse720p = use720p
        videoRecordAudio = recordAudio

        if (isRecordingVideo) {
            updateStatus("Video recording is already in progress.")
            return
        }
        if (cameraDevice == null || !isCameraOpen) {
            updateStatus("Camera is not ready to record video.")
            openCameraIfPermitted()
            return
        }

        if (isContinuousActive) {
            setContinuousCapture(false)
        }
        ensureSessionInitialized()

        val size = if (use720p) videoSize720p else videoSize1080p
        val bitrate = if (use720p) 4_500_000 else 8_000_000
        val hasAudioPerm = ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val includeAudio = recordAudio && hasAudioPerm

        val sessionName = activeSessionName.ifBlank { "session" }
        val wpLabel = waypointLabel ?: (currentWaypoint()?.name ?: "video")
        val safeWp = wpLabel.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val baseName = String.format(Locale.US, "video_%03d_%s_%s", videoCounter + 1, safeWp, stamp)

        val target = try {
            storageManager.openVideoOutput(sessionName, baseName)
        } catch (e: Exception) {
            updateStatus("Could not create video file: ${e.message}")
            return
        }

        activeVideoTarget = target
        activeVideoResolutionStr = "${size.width}x${size.height}"
        activeVideoAudioFlag = includeAudio
        activeVideoModeLabel = modeLabel
        activeVideoWaypointLabel = wpLabel
        activeVideoRouteLabel = routeLabel ?: activeRoute.joinToString("->").ifBlank { "-" }
        currentVideoFilename = target.displayName

        bgHandler?.post {
            try {
                val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(this)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }

                if (includeAudio) {
                    recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                if (target.pfd != null) {
                    recorder.setOutputFile(target.pfd.fileDescriptor)
                } else if (target.file != null) {
                    recorder.setOutputFile(target.file.absolutePath)
                } else {
                    throw IllegalStateException("No video output destination")
                }

                recorder.setVideoEncodingBitRate(bitrate)
                recorder.setVideoFrameRate(30)
                recorder.setVideoSize(size.width, size.height)
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (includeAudio) {
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    recorder.setAudioEncodingBitRate(128_000)
                    recorder.setAudioSamplingRate(44_100)
                }
                recorder.prepare()

                mediaRecorder = recorder
                mediaRecorderSurface = recorder.surface
                videoStartWallMs = System.currentTimeMillis()
                videoStartElapsedMs = SystemClock.elapsedRealtime()
                isRecordingVideo = true

                createCameraSessionForRecordingOnBgThread(startRecorderNow = true)
            } catch (e: Exception) {
                Log.e(TAG, "Error preparing MediaRecorder", e)
                cleanupFailedRecorderOnBgThread()
                mainHandler.post {
                    updateStatus("Error starting video: ${e.message}")
                    updateNotificationText()
                }
            }
        }
    }

    fun stopVideoRecording() {
        if (!isRecordingVideo && mediaRecorder == null) return
        mainHandler.removeCallbacks(videoTimerRunnable)
        bgHandler?.post {
            val recorder = mediaRecorder
            val target = activeVideoTarget
            val durationMs = if (videoStartElapsedMs > 0L) {
                (SystemClock.elapsedRealtime() - videoStartElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }

            try {
                captureSession?.stopRepeating()
            } catch (_: Exception) {
            }

            var savedOk = false
            if (recorder != null) {
                try {
                    recorder.stop()
                    savedOk = durationMs >= 300L
                } catch (e: RuntimeException) {
                    Log.w(TAG, "MediaRecorder.stop() failed (short duration ${durationMs}ms): ${e.message}")
                    target?.deleteIfEmpty(this)
                } finally {
                    try {
                        recorder.reset()
                        recorder.release()
                    } catch (_: Exception) {
                    }
                }
            }

            target?.close()

            mediaRecorder = null
            mediaRecorderSurface = null
            activeVideoTarget = null
            isRecordingVideo = false
            val savedName = currentVideoFilename
            currentVideoFilename = null

            if (savedOk && savedName != null) {
                videoCounter++
                val sessionName = activeSessionName.ifBlank { "session" }
                val row = String.format(
                    Locale.US,
                    "%s,%d,%d,%s,%b,%s,%s,%s\n",
                    savedName,
                    videoStartWallMs,
                    durationMs,
                    activeVideoResolutionStr,
                    activeVideoAudioFlag,
                    activeVideoModeLabel,
                    activeVideoWaypointLabel.replace(",", "_"),
                    activeVideoRouteLabel.replace(",", ";")
                )
                try {
                    storageManager.appendVideoMetadata(sessionName, row)
                } catch (e: Exception) {
                    Log.w(TAG, "Error writing videos_metadata.csv", e)
                }
            }

            createCameraSessionOnBgThread()

            mainHandler.post {
                if (savedOk && savedName != null) {
                    val secs = durationMs / 1000.0
                    updateStatus("Video saved: $savedName (${String.format(Locale.US, "%.1f", secs)} s)")
                } else {
                    updateStatus("Recording cancelled or too short.")
                }
                updateNotificationText()
            }
        }
    }

    private fun stopMediaRecorderSyncOnDestroy() {
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        activeVideoTarget?.close()
        mediaRecorder = null
        mediaRecorderSurface = null
        activeVideoTarget = null
        isRecordingVideo = false
    }

    private fun cleanupFailedRecorderOnBgThread() {
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        activeVideoTarget?.deleteIfEmpty(this)
        activeVideoTarget?.close()
        mediaRecorder = null
        mediaRecorderSurface = null
        activeVideoTarget = null
        isRecordingVideo = false
        currentVideoFilename = null
        createCameraSessionOnBgThread()
    }

    // ---------------------------------------------------------
    // ImuMotionMonitor.Listener & Temi Navigation Listener
    // ---------------------------------------------------------
    override fun onImuUpdated(snapshot: ImuMotionMonitor.Snapshot) {
        notifyStateChanged()
    }

    override fun onStabilizedAfterMotion(snapshot: ImuMotionMonitor.Snapshot) {
        // Patrol completion is driven by Temi SDK OnGoToLocationStatusChangedListener.
    }

    override fun onGoToLocationStatusChanged(
        location: String,
        status: String,
        descriptionId: Int,
        description: String
    ) {
        Log.i(TAG, "onGoToLocationStatusChanged: $location, status: $status")
        if (!isAutoPatrolArmed) {
            if (status == OnGoToLocationStatusChangedListener.COMPLETE) {
                updateStatus("Temi arrived at $location.")
            } else if (status == OnGoToLocationStatusChangedListener.ABORT) {
                updateStatus("Navigation to $location aborted ($description).")
            }
            return
        }

        if (status == OnGoToLocationStatusChangedListener.COMPLETE) {
            val expectedStop = synchronized(this) { activeRoute.getOrNull(currentRouteStepIdx) } ?: return
            if (!location.equals(expectedStop, ignoreCase = true)) return

            when (activePatrolAction) {
                PatrolAction.PHOTOS_PER_WP -> {
                    if (isBurstInProgress) return
                    captureCurrentWaypointBurst(
                        waitStabilization = true,
                        advanceAfter = true,
                        count = PHOTOS_PER_WAYPOINT,
                        spacingMs = PHOTO_SPACING_MS,
                        mode = "STATIC_SLAM_AUTO",
                        explicitWaypoint = location
                    )
                }
                PatrolAction.VIDEO_DURING_PATROL -> {
                    if (isBurstInProgress) return
                    isBurstInProgress = true
                    updateStatus("At $location (recording video)... advancing in 1.5 s")
                    val r = Runnable {
                        isBurstInProgress = false
                        advanceWaypointOrFinishAutoPatrol(location)
                    }
                    scheduleBurstRunnable(r, 1500L)
                }
                PatrolAction.NAVIGATE_ONLY -> {
                    if (isBurstInProgress) return
                    isBurstInProgress = true
                    updateStatus("Temi arrived at $location... advancing in 1.0 s")
                    val r = Runnable {
                        isBurstInProgress = false
                        advanceWaypointOrFinishAutoPatrol(location)
                    }
                    scheduleBurstRunnable(r, 1000L)
                }
            }
        } else if (status == OnGoToLocationStatusChangedListener.ABORT) {
            isAutoPatrolArmed = false
            cancelPendingBurstRunnables()
            if (isRecordingVideo && activePatrolAction == PatrolAction.VIDEO_DURING_PATROL) {
                stopVideoRecording()
            }
            updateStatus("Patrol ABORTED on the way to $location ($description).")
            updateNotificationText()
        }
    }

    private fun advanceWaypointOrFinishAutoPatrol(completedWp: String) {
        var nextWp: String? = null
        var nextStepNumber = 1
        var routeSize = 0
        synchronized(this) {
            routeSize = activeRoute.size
            if (currentRouteStepIdx + 1 < activeRoute.size) {
                currentRouteStepIdx++
                nextWp = activeRoute[currentRouteStepIdx]
                nextStepNumber = currentRouteStepIdx + 1
            } else if (currentPatrolLoop < targetPatrolLoops && activeRoute.isNotEmpty()) {
                currentPatrolLoop++
                currentRouteStepIdx = 0
                nextWp = activeRoute[0]
                nextStepNumber = 1
            } else {
                isAutoPatrolArmed = false
            }
        }
        imuMonitor.resetArrivalArming()

        val targetWp = nextWp
        if (targetWp != null && isAutoPatrolArmed) {
            val nativeLocations = try {
                robot?.locations ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            val resolved = resolveNativeLocationName(targetWp, nativeLocations)
            if (nativeLocations.none { it.equals(resolved, ignoreCase = true) }) {
                isAutoPatrolArmed = false
                if (isRecordingVideo && activePatrolAction == PatrolAction.VIDEO_DURING_PATROL) {
                    stopVideoRecording()
                }
                updateStatus("ERROR: '$targetWp' does not exist on Temi. Patrol aborted.")
            } else {
                syncCurrentWaypointIdxToName(resolved)
                updateStatus(
                    "$completedWp completed. Loop $currentPatrolLoop/$targetPatrolLoops ($nextStepNumber/$routeSize) -> $resolved"
                )
                robot?.goTo(resolved)
            }
        } else {
            if (isRecordingVideo && activePatrolAction == PatrolAction.VIDEO_DURING_PATROL) {
                stopVideoRecording()
            }
            updateStatus(
                "Route completed ($targetPatrolLoops loops, final stop: $completedWp, $frameCounter photos, $videoCounter videos)."
            )
        }
        updateNotificationText()
    }

    private fun resolveNativeLocationName(candidate: String, nativeLocations: List<String>): String {
        return nativeLocations.firstOrNull { it.equals(candidate, ignoreCase = true) } ?: candidate
    }

    private fun syncCurrentWaypointIdxToName(name: String) {
        synchronized(this) {
            val idx = waypoints.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            if (idx >= 0) currentWaypointIdx = idx
        }
    }

    // ---------------------------------------------------------
    // Camera2 Core (Preview + ImageReader or Preview + MediaRecorder)
    // ---------------------------------------------------------
    private fun createCameraSessionOnBgThread() {
        if (isRecordingVideo && mediaRecorderSurface != null) {
            createCameraSessionForRecordingOnBgThread(startRecorderNow = false)
            return
        }
        val device = cameraDevice ?: return
        val readerSurface = imageReader?.surface ?: return
        val preview = previewSurface

        val targets = if (preview != null && preview.isValid) {
            listOf(preview, readerSurface)
        } else {
            listOf(readerSurface)
        }

        try {
            captureSession?.close()
            captureSession = null
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        if (preview != null && preview.isValid && previewSurface === preview) {
                            try {
                                previewBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(preview)
                                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                    if (isAeAwbLocked) {
                                        set(CaptureRequest.CONTROL_AE_LOCK, true)
                                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                    }
                                }
                                session.setRepeatingRequest(previewBuilder!!.build(), null, bgHandler)
                            } catch (e: Exception) {
                                Log.e(TAG, "Error starting preview repeating request", e)
                            }
                        } else {
                            previewBuilder = null
                        }
                        notifyStateChanged()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Failed configuring CameraCaptureSession")
                        updateStatus("Error configuring camera session")
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Exception creating CameraCaptureSession", e)
        }
    }

    private fun createCameraSessionForRecordingOnBgThread(startRecorderNow: Boolean) {
        val device = cameraDevice ?: return
        val recSurface = mediaRecorderSurface ?: return
        val preview = previewSurface

        val targets = if (preview != null && preview.isValid) {
            listOf(preview, recSurface)
        } else {
            listOf(recSurface)
        }

        try {
            captureSession?.close()
            captureSession = null
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(recSurface)
                                if (preview != null && preview.isValid && previewSurface === preview) {
                                    addTarget(preview)
                                }
                                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                                if (isAeAwbLocked) {
                                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                                }
                            }
                            previewBuilder = builder
                            session.setRepeatingRequest(builder.build(), null, bgHandler)

                            if (startRecorderNow) {
                                mediaRecorder?.start()
                                mainHandler.post {
                                    mainHandler.removeCallbacks(videoTimerRunnable)
                                    mainHandler.post(videoTimerRunnable)
                                    updateStatus("Recording video: ${currentVideoFilename ?: ""}")
                                    updateNotificationText()
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error starting recording session", e)
                            if (startRecorderNow) {
                                cleanupFailedRecorderOnBgThread()
                                mainHandler.post {
                                    updateStatus("Error starting recording: ${e.message}")
                                    updateNotificationText()
                                }
                            } else {
                                mainHandler.post { stopVideoRecording() }
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Failed configuring Camera2 video session")
                        if (startRecorderNow) {
                            cleanupFailedRecorderOnBgThread()
                            mainHandler.post {
                                updateStatus("Camera did not support video configuration.")
                                updateNotificationText()
                            }
                        } else {
                            mainHandler.post { stopVideoRecording() }
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            Log.e(TAG, "Exception configuring recording session", e)
            if (startRecorderNow) {
                cleanupFailedRecorderOnBgThread()
            }
        }
    }

    private fun captureSinglePhoto(waypointName: String, mode: String) {
        if (isRecordingVideo) return
        bgHandler?.post {
            if (isRecordingVideo) return@post
            val device = cameraDevice
            val session = captureSession
            val readerSurface = imageReader?.surface
            if (device == null || session == null || readerSurface == null) {
                Log.w(TAG, "Camera not ready when capturing ($waypointName); retrying open")
                openCameraIfPermitted()
                return@post
            }

            try {
                val id = ++frameCounter
                val captureBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(readerSurface)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    if (isAeAwbLocked) {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_SENSITIVITY, 200)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, 1000000000L / 125L)
                    }
                    set(CaptureRequest.CONTROL_AE_LOCK, isAeAwbLocked)
                    set(CaptureRequest.CONTROL_AWB_LOCK, isAeAwbLocked)
                }

                session.capture(captureBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long
                    ) {
                        val tCapMs = System.currentTimeMillis()
                        val tCapMonoNs = timestamp
                        val imu = imuMonitor.currentSnapshot()
                        val pose = resolvePoseAtCapture(waypointName, mode, imu)
                        val navStatus = determineNavStatus(mode, imu, pose)
                        val luxStr = manualLuxText.ifBlank {
                            imu.ambientLux?.let { String.format(Locale.US, "%.1f", it) } ?: "NA"
                        }

                        val meta = PendingMeta(
                            frameId = id,
                            sessionName = activeSessionName.ifBlank { "session" },
                            tCapMs = tCapMs,
                            tCapMonoNs = tCapMonoNs,
                            mode = mode,
                            waypoint = waypointName,
                            x = pose.x,
                            y = pose.y,
                            yaw = pose.yaw,
                            imuYaw = imu.yawRad,
                            poseSource = pose.source,
                            navStatus = navStatus,
                            lux = luxStr,
                            luxSensor = imu.ambientLux,
                            aeAwbLocked = isAeAwbLocked
                        )

                        synchronized(pendingMetaQueue) {
                            pendingMetaQueue.addLast(meta)
                        }
                    }
                }, bgHandler)
            } catch (e: Exception) {
                Log.e(TAG, "Error executing session.capture()", e)
            }
        }
    }

    private fun savePhotoBytes(jpegBytes: ByteArray) {
        val meta = synchronized(pendingMetaQueue) {
            if (pendingMetaQueue.isEmpty()) null else pendingMetaQueue.removeFirst()
        } ?: return

        val safeWp = meta.waypoint.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val filename = String.format(Locale.US, "frame_%04d_%s.jpg", meta.frameId, safeWp)
        val sha256 = sha256Hex(jpegBytes)
        val csvRow = String.format(
            Locale.US,
            "%d,%s,%d,%d,%.2f,%s,%s,%.4f,%.4f,%.4f,%.4f,%s,%s,%s,%s,%b,%s\n",
            meta.frameId,
            filename,
            meta.tCapMs,
            meta.tCapMonoNs,
            0.0,
            meta.mode,
            meta.waypoint,
            meta.x,
            meta.y,
            meta.yaw,
            meta.imuYaw,
            meta.poseSource,
            meta.navStatus,
            meta.lux,
            meta.luxSensor?.let { String.format(Locale.US, "%.1f", it) } ?: "NA",
            meta.aeAwbLocked,
            sha256
        )

        var savedDisplay = filename
        try {
            savedDisplay = storageManager.savePhoto(
                sessionName = meta.sessionName,
                filename = filename,
                jpegBytes = jpegBytes,
                csvHeader = CSV_HEADER,
                csvRow = csvRow
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error saving $filename", e)
        }

        mainHandler.post {
            statusMessage = "Saved $savedDisplay (${meta.poseSource}: x=${"%.2f".format(meta.x)}, y=${"%.2f".format(meta.y)}, θ=${"%.2f".format(meta.yaw)})"
            notifyStateChanged()
        }
    }

    // ---------------------------------------------------------
    // Pose & Nav Status Resolution
    // ---------------------------------------------------------
    private data class ResolvedPose(val x: Float, val y: Float, val yaw: Float, val source: String)

    private fun isTemiProSdkActive(): Boolean = robot != null

    private fun resolvePoseAtCapture(waypointName: String, mode: String, imu: ImuMotionMonitor.Snapshot): ResolvedPose {
        if (isTemiProSdkActive()) {
            try {
                val p = robot!!.getPosition()
                if (p.x == 0f && p.y == 0f && p.yaw == 0f) {
                    return ResolvedPose(p.x, p.y, p.yaw, "LOCALIZATION_UNRELIABLE")
                }
                return ResolvedPose(p.x, p.y, p.yaw, "TEMI_SLAM")
            } catch (_: Throwable) {
            }
        }
        val wp = synchronized(this) {
            waypoints.firstOrNull { it.name.equals(waypointName, ignoreCase = true) }
                ?: waypoints.getOrNull(currentWaypointIdx)
        }
        val x = wp?.x ?: 0f
        val y = wp?.y ?: 0f
        val yaw = if (!mode.startsWith("CONTINUOUS") && wp != null && abs(wp.thetaRad) > 0.001f) {
            wp.thetaRad
        } else {
            imu.yawRad
        }
        val source = if (mode.startsWith("CONTINUOUS")) "CONTINUOUS_IMU" else "WAYPOINT_IMU"
        return ResolvedPose(x, y, yaw, source)
    }

    private fun determineNavStatus(mode: String, imu: ImuMotionMonitor.Snapshot, pose: ResolvedPose): String {
        return when {
            pose.source == "LOCALIZATION_UNRELIABLE" -> "LOCALIZATION_UNRELIABLE"
            imu.isVibrationExcessive -> "LOCALIZATION_UNRELIABLE"
            mode.startsWith("CONTINUOUS") -> "MOVING_CONTINUOUS"
            !imu.isMoving && imu.stillDurationMs >= STABILIZATION_MS -> "STATIC_STABILIZED"
            !imu.isMoving -> "STATIC_SETTLING"
            else -> "MOVING"
        }
    }

    private fun currentWaypoint(): WaypointPose? = synchronized(this) {
        waypoints.getOrNull(currentWaypointIdx)
    }

    // ---------------------------------------------------------
    // LocalControlHttpServer.RequestHandler (Port 8088)
    // ---------------------------------------------------------
    override fun onGetStatus(): JSONObject {
        val st = getCurrentState()
        val wpArr = JSONArray()
        for (w in st.waypoints) {
            wpArr.put(
                JSONObject()
                    .put("name", w.name)
                    .put("x", w.x.toDouble())
                    .put("y", w.y.toDouble())
                    .put("theta_rad", w.thetaRad.toDouble())
            )
        }
        val availArr = JSONArray().apply { st.availableWaypoints.forEach { put(it) } }
        val routeArr = JSONArray().apply { st.activeRoute.forEach { put(it) } }
        return JSONObject()
            .put("ok", true)
            .put("device_ip", st.deviceIp)
            .put("http_port", st.httpPort)
            .put("active_mode", st.activeMode.name)
            .put("session", st.sessionName)
            .put("session_path", st.sessionPath ?: JSONObject.NULL)
            .put("storage_folder", st.storageFolderLabel)
            .put("frame_count", st.frameCounter)
            .put("video_count", st.videoCounter)
            .put("video_recording", st.isRecordingVideo)
            .put("current_waypoint_idx", st.currentWaypointIdx)
            .put("current_waypoint", st.waypoints.getOrNull(st.currentWaypointIdx)?.name ?: JSONObject.NULL)
            .put("waypoints", wpArr)
            .put("available_waypoints", availArr)
            .put("active_route", routeArr)
            .put("camera_open", st.isCameraOpen)
            .put("ae_awb_locked", st.isAeAwbLocked)
            .put("hw_ae_lock_supported", st.hwAeLockSupported)
            .put("hw_awb_lock_supported", st.hwAwbLockSupported)
            .put("auto_patrol_armed", st.isAutoPatrolArmed)
            .put("continuous_active", st.isContinuousActive)
            .put("continuous_interval_ms", st.continuousIntervalMs)
            .put("temi_pro_sdk_active", st.isTemiProSdkActive)
            .put("imu_moving", st.imu.isMoving)
            .put("imu_still_ms", st.imu.stillDurationMs)
            .put("imu_yaw_rad", st.imu.yawRad.toDouble())
            .put("imu_accel_mag", st.imu.linearAccelMag.toDouble())
            .put("imu_gyro_mag", st.imu.gyroMag.toDouble())
            .put("lux_sensor", st.imu.ambientLux?.toDouble() ?: JSONObject.NULL)
            .put("status_message", st.statusMessage)
    }

    override fun onStartSession(name: String?, lux: String?): JSONObject {
        mainHandler.post {
            if (!name.isNullOrBlank()) activeSessionName = name.trim()
            if (lux != null) manualLuxText = lux.trim()
            ensureSessionInitialized(forceNew = true)
        }
        return JSONObject().put("ok", true).put("session", name ?: activeSessionName)
    }

    override fun onSetWaypoint(name: String, x: Float?, y: Float?, thetaRad: Float?): JSONObject {
        synchronized(this) {
            val idx = waypoints.indexOfFirst { it.name.equals(name, ignoreCase = true) }
            if (idx >= 0) {
                currentWaypointIdx = idx
                val cur = waypoints[idx]
                waypoints[idx] = cur.copy(
                    x = x ?: cur.x,
                    y = y ?: cur.y,
                    thetaRad = thetaRad ?: cur.thetaRad
                )
                waypointStore.saveWaypoints(waypoints)
            } else {
                waypoints.add(WaypointPose(name, x ?: 0f, y ?: 0f, thetaRad ?: 0f))
                currentWaypointIdx = waypoints.lastIndex
                waypointStore.saveWaypoints(waypoints)
            }
        }
        notifyStateChanged()
        return JSONObject().put("ok", true).put("waypoint", name)
    }

    override fun onLockAeAwb(): JSONObject {
        var msg = ""
        mainHandler.post { msg = lockExposureAndWhiteBalance() }
        return JSONObject().put("ok", true).put("hw_ae_lock", hwAeLockSupported).put("note", msg)
    }

    override fun onZeroYaw(): JSONObject {
        zeroImuYaw()
        return JSONObject().put("ok", true)
    }

    override fun onCapture(waypoint: String?, count: Int, spacingMs: Long, mode: String): JSONObject {
        mainHandler.post {
            captureCurrentWaypointBurst(
                waitStabilization = false,
                advanceAfter = false,
                count = count,
                spacingMs = spacingMs,
                mode = mode,
                explicitWaypoint = waypoint
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("waypoint", waypoint ?: currentWaypoint()?.name)
            .put("count", count)
            .put("spacing_ms", spacingMs)
    }

    override fun onAutoPatrol(enable: Boolean): JSONObject {
        mainHandler.post { setAutoPatrolArmed(enable) }
        return JSONObject().put("ok", true).put("auto_patrol_armed", enable)
    }

    override fun onContinuous(enable: Boolean, intervalMs: Long?, label: String?): JSONObject {
        mainHandler.post { setContinuousCapture(enable, intervalMs, label) }
        return JSONObject().put("ok", true).put("continuous_active", enable)
    }

    override fun onSyncClock(): JSONObject {
        return JSONObject().put("ok", false).put("note", "WebSocket GPU server disabled")
    }

    // ---------------------------------------------------------
    // Helpers (Foreground Notification, Threads, IP)
    // ---------------------------------------------------------
    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Temi Inspector Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotificationText() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, DatasetCaptureActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val currentStop = synchronized(this) { activeRoute.getOrNull(currentRouteStepIdx) } ?: ""
        val modeLabel = when {
            isAutoPatrolArmed -> "Patrol active -> $currentStop ($frameCounter photos, $videoCounter videos)"
            isRecordingVideo -> "Recording video: ${currentVideoFilename ?: ""}"
            isContinuousActive -> "Continuous photo active ($frameCounter photos)"
            else -> "Ready — HTTP ${getLocalIpv4Address()}:$HTTP_PORT"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Temi Inspector")
            .setContentText(modeLabel)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateStatus(msg: String) {
        statusMessage = msg
        Log.i(TAG, msg)
        notifyStateChanged()
    }

    private fun notifyStateChanged() {
        val listener = stateListener ?: return
        val snapshot = getCurrentState()
        mainHandler.post { listener.onServiceStateChanged(snapshot) }
    }

    private fun startBackgroundThread() {
        bgThread = HandlerThread("CameraBgService").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)
    }

    private fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join(1000)
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
            cameraDevice?.close()
            imageReader?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        cameraDevice = null
        imageReader = null
        isCameraOpen = false
    }

    private fun getLocalIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: "0.0.0.0"
                    }
                }
            }
            "0.0.0.0"
        } catch (_: Exception) {
            "0.0.0.0"
        }
    }
}
