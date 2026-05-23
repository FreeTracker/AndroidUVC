package net.d7z.net.oss.uvc

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import net.d7z.net.oss.uvc.ui.model.BuiltInControlsUi
import net.d7z.net.oss.uvc.ui.model.BulkStreamAction
import net.d7z.net.oss.uvc.ui.model.CameraDetailUi
import net.d7z.net.oss.uvc.ui.model.CameraNavItem
import net.d7z.net.oss.uvc.ui.model.CameraSourceType
import net.d7z.net.oss.uvc.ui.model.CameraUiStatus
import net.d7z.net.oss.uvc.ui.model.Destination
import net.d7z.net.oss.uvc.ui.model.MainUiCallbacks
import net.d7z.net.oss.uvc.ui.model.MainUiState
import net.d7z.net.oss.uvc.ui.screen.MainScreen
import net.d7z.net.oss.uvc.ui.theme.CameraComposeTheme
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.map
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val actionUsbPermission = "net.d7z.net.oss.uvc.USB_PERMISSION"
    private var uvcService: UvcStreamingService? = null
    private var isBound = false
    private var selectedStreamKey: String? = null
    private var uiState by mutableStateOf(MainUiState())

    private val mainHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val detailExecutor = Executors.newSingleThreadExecutor()
    private val isActivityAlive = AtomicBoolean(true)
    private val detailRequestToken = AtomicInteger(0)
    private val previewDecodeBusy = AtomicBoolean(false)
    private val requestingPermissions = mutableSetOf<String>()
    private val permissionCooldowns = mutableMapOf<String, Long>()
    private val logLines = mutableListOf<String>()
    private var bulkStreamAction: BulkStreamAction? = null
    private var cachedLocalIpAddress: String? = null
    private var cachedLocalIpAddressAtMillis = 0L

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            uvcService = (service as UvcStreamingService.LocalBinder).getService()
            isBound = true
            setupServiceListeners()
            syncPersistedSettings()
            mainHandler.postDelayed({ refreshDeviceList() }, 300)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            uvcService = null
            detailRequestToken.incrementAndGet()
            updateUiSnapshot()
        }
    }

    private val uiUpdater = object : Runnable {
        override fun run() {
            if (!isActivityAlive.get()) return
            updateUiSnapshot()
            if (isActivityAlive.get()) mainHandler.postDelayed(this, 1000)
        }
    }

    private val callbacks = MainUiCallbacks(
        onOpenDrawer = {},
        onOpenSettings = { startActivity(Intent(this, SettingsActivity::class.java)) },
        onOpenAbout = { startActivity(Intent(this, AboutActivity::class.java)) },
        onRefresh = { refreshDeviceList() },
        onStartAllStreaming = { startAllStreaming() },
        onStopAllStreaming = { stopAllStreaming() },
        onSelectHome = { selectHome() },
        onSelectCamera = { selectCamera(it) },
        onTogglePreview = { enabled -> setPreviewEnabled(enabled) },
        onResolutionSelected = { updateResolutionSelection(it) },
        onFpsSelected = { updateFpsSelection(it) },
        onToggleStreaming = { resolutionText, fpsText -> toggleStreaming(resolutionText, fpsText) },
        onBuiltInEncodeModeSelected = { updateBuiltInEncodeMode(it) },
        onBuiltInFocusDistanceChanged = { value ->
            updateBuiltInSettings { settings, session ->
                settings.copy(
                    focusDistance = if (value <= 0.01f) 0f else value.coerceIn(
                        0f,
                        session.capabilities.maxFocusDistance
                    )
                )
            }
        },
        onBuiltInExposureCompChanged = { value ->
            updateBuiltInSettings { settings, _ ->
                settings.copy(
                    exposureCompensation = value.roundToInt()
                )
            }
        },
        onBuiltInAwbChanged = { enabled -> updateBuiltInSettings { settings, _ -> settings.copy(awbEnabled = enabled) } },
        onBuiltInZoomChanged = { value ->
            updateBuiltInSettings { settings, _ ->
                settings.copy(
                    zoomRatio = value
                )
            }
        },
        onBuiltInTorchChanged = { enabled -> updateBuiltInSettings { settings, _ -> settings.copy(torchEnabled = enabled) } },
        onClearLogs = {
            logLines.clear()
            updateUiSnapshot()
        }
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        syncPersistedSettings()
        setContent {
            CameraComposeTheme {
                MainScreen(state = uiState, callbacks = callbacks)
            }
        }

        val intent = Intent(this, UvcStreamingService::class.java)
        try {
            startService(intent)
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to start service", e)
        }
        bindService(intent, serviceConnection, BIND_AUTO_CREATE)
        registerReceivers()
        mainHandler.post(uiUpdater)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        syncPersistedSettings()
    }

    private fun syncPersistedSettings() {
        val prefs = getSharedPreferences("uvc_prefs", MODE_PRIVATE)
        val httpPort = prefs.getInt("http_port", 8080)
        val rtspPort = prefs.getInt("rtsp_port", UvcStreamingService.RTSP_PORT)
        val filterBuiltIn = prefs.getBoolean("filter_builtin_cameras", true)
        val allowCustom = prefs.getBoolean("allow_builtin_custom_profiles", false)
        val hiddenSelectedBuiltIn = filterBuiltIn && selectedStreamKey?.startsWith(BUILTIN_PREFIX) == true
        if (hiddenSelectedBuiltIn) {
            resetSelectionToHome()
        }
        uiState = uiState.copy(
            currentPortText = httpPort.toString(),
            currentRtspPortText = rtspPort.toString(),
            filterBuiltInCameras = filterBuiltIn,
            allowBuiltInCustomProfiles = allowCustom,
            previewBitmap = if (hiddenSelectedBuiltIn) null else uiState.previewBitmap
        )
        uvcService?.updateHttpPort(httpPort)
        uvcService?.updateRtspPort(rtspPort)
        uvcService?.setFilterBuiltInCameras(filterBuiltIn)
        uvcService?.allowBuiltInCustomProfiles = allowCustom
        updateUiSnapshot()
    }

    private fun setupServiceListeners() {
        val service = uvcService ?: return
        service.onLogMessage = { logToUI(it) }
        service.onSessionCreatedListener = { session ->
            runOnUiThread {
                if (!isActivityAlive.get()) return@runOnUiThread
                if (selectedStreamKey == uvcStreamKey(session.device.deviceName)) {
                    requestCameraDetailRefresh(selectedStreamKey.orEmpty(), showLoading = false)
                }
                updateUiSnapshot()
            }
        }
        service.onSessionsChangedListener = {
            runOnUiThread {
                if (!isActivityAlive.get()) return@runOnUiThread
                updateUiSnapshot()
                (uiState.currentDestination as? Destination.Camera)?.streamKey?.let { key ->
                    if (!uiState.isCameraDetailLoading) requestCameraDetailRefresh(key)
                }
            }
        }
        service.onUvcFrameUpdateListener = { fd, bytes ->
            val session = service.sessionsByFd[fd]
            if (session != null) {
                val key = uvcStreamKey(session.device.deviceName)
                if (selectedStreamKey == key && session.isPreviewEnabled) decodePreview(key, bytes)
            }
        }
    }

    private fun decodePreview(streamKey: String, bytes: ByteArray) {
        if (!isActivityAlive.get() || !previewDecodeBusy.compareAndSet(false, true) || decodeExecutor.isShutdown) return
        try {
            decodeExecutor.execute {
                try {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    var sampleSize = 1
                    val halfHeight = options.outHeight / 2
                    val halfWidth = options.outWidth / 2
                    while (halfHeight / sampleSize >= 720 && halfWidth / sampleSize >= 1280) {
                        sampleSize *= 2
                    }
                    options.inSampleSize = sampleSize
                    options.inJustDecodeBounds = false
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    runOnUiThread {
                        if (
                            isActivityAlive.get() &&
                            selectedStreamKey == streamKey &&
                            uiState.currentDestination == Destination.Camera(streamKey)
                        ) {
                            uiState = uiState.copy(previewBitmap = bitmap)
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    previewDecodeBusy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            previewDecodeBusy.set(false)
        }
    }

    private fun updateUiSnapshot() {
        if (!isActivityAlive.get()) return
        val service = uvcService
        val uvcDevices = getUvcDevices()
        val currentPort = uiState.currentPortText
        val currentRtspPort = uiState.currentRtspPortText
        val currentDestination = uiState.currentDestination

        if (service == null) {
            uiState = uiState.copy(
                currentDestination = Destination.Home,
                cameraNavItems = emptyList(),
                cameraDetail = null,
                isCameraDetailLoading = false,
                previewBitmap = null,
                httpUrlText = "http://0.0.0.0:${currentPort.toIntOrNull() ?: 8080}",
                rtspUrlText = "rtsp://0.0.0.0:${currentRtspPort.toIntOrNull() ?: UvcStreamingService.RTSP_PORT}",
                connectedCount = uvcDevices.size,
                streamingCount = 0,
                filterBuiltInCameras = uiState.filterBuiltInCameras,
                allowBuiltInCustomProfiles = uiState.allowBuiltInCustomProfiles,
                bulkStreamAction = bulkStreamAction,
                logLines = logLines.toList()
            )
            return
        }

        val localIpAddress = getCachedLocalIpAddress() ?: "0.0.0.0"
        val builtInSessions = if (uiState.filterBuiltInCameras) {
            emptyList()
        } else {
            service.builtInSessions.values.sortedBy { it.index }
        }
        val connectedCount = uvcDevices.size + builtInSessions.size
        val streamingCount =
            service.sessionsByFd.values.count { it.isStreaming } + builtInSessions.count { it.isStreaming }
        val navItems = buildUvcNavItems(service, uvcDevices) + buildBuiltInNavItems(builtInSessions)
        val selectedKey = selectedStreamKey
        var destination = currentDestination
        var previewBitmap: Bitmap? = if (destination == Destination.Home) null else uiState.previewBitmap

        if (selectedKey != null && navItems.none { it.streamKey == selectedKey }) {
            selectedStreamKey = null
            destination = Destination.Home
            previewBitmap = null
        }
        val cameraDestination = destination as? Destination.Camera
        val cameraDetail =
            if (cameraDestination != null && uiState.cameraDetail?.streamKey == cameraDestination.streamKey) {
                uiState.cameraDetail
            } else {
                null
            }

        uiState = uiState.copy(
            currentDestination = destination,
            cameraNavItems = navItems,
            cameraDetail = cameraDetail,
            isCameraDetailLoading = if (cameraDestination != null) uiState.isCameraDetailLoading else false,
            previewBitmap = previewBitmap,
            bandwidthText = getString(R.string.bandwidth_label, service.currentBandwidthMbps),
            avgFpsText = getString(R.string.avg_fps_label, service.currentAvgFps),
            httpUrlText = getString(
                R.string.web_url_label,
                localIpAddress,
                currentPort.toIntOrNull() ?: 8080
            ),
            rtspUrlText = getString(
                R.string.rtsp_url_label,
                localIpAddress,
                currentRtspPort.toIntOrNull() ?: UvcStreamingService.RTSP_PORT
            ),
            streamStatusText = streamStatusText(service),
            connectedCount = connectedCount,
            streamingCount = streamingCount,
            filterBuiltInCameras = uiState.filterBuiltInCameras,
            allowBuiltInCustomProfiles = uiState.allowBuiltInCustomProfiles,
            bulkStreamAction = bulkStreamAction,
            logLines = logLines.toList()
        )

        if (cameraDestination != null && !uiState.isCameraDetailLoading) {
            requestCameraDetailRefresh(cameraDestination.streamKey)
        }
    }

    private fun buildUvcNavItems(service: UvcStreamingService, devices: List<UsbDevice>): List<CameraNavItem> {
        val manager = getSystemService(USB_SERVICE) as UsbManager
        return devices.map { device ->
            val session = service.sessionsByFd.values.find { it.device.deviceName == device.deviceName }
            val status = when {
                session?.isStreaming == true -> CameraUiStatus.Streaming
                session != null -> CameraUiStatus.Ready
                !manager.hasPermission(device) -> CameraUiStatus.Locked
                else -> CameraUiStatus.Discovered
            }
            CameraNavItem(
                streamKey = uvcStreamKey(device.deviceName),
                title = session?.let { getString(R.string.camera_title_format, it.index) } ?: (device.productName
                    ?: getString(R.string.camera_generic)),
                subtitle = "${device.productName ?: device.deviceName.takeLast(8)} • ${getString(status.labelRes)}",
                cameraIndex = session?.index,
                sourceType = CameraSourceType.Uvc,
                status = status
            )
        }.sortedWith(compareBy<CameraNavItem> { it.cameraIndex ?: Int.MAX_VALUE }.thenBy { it.title })
    }

    private fun buildBuiltInNavItems(sessions: List<UvcStreamingService.BuiltInCameraSession>): List<CameraNavItem> {
        return sessions.map { session ->
            val status = if (session.isStreaming) CameraUiStatus.Streaming else CameraUiStatus.Ready
            val fpsLabel = builtInActualFpsLabel(
                session,
                session.actualProfile?.fpsLabel ?: session.settings.fps.toString()
            )
            CameraNavItem(
                streamKey = builtInStreamKey(session.key),
                title = builtInCameraDisplayName(session),
                subtitle = "${getString(R.string.source_builtin)} • ${getString(status.labelRes)} • ${
                    builtInActualEncodingLabel(
                        session.actualProfile,
                        session.actualEncoding,
                        fpsLabel
                    )
                }",
                cameraIndex = session.index,
                sourceType = CameraSourceType.BuiltIn,
                status = status
            )
        }
    }

    private fun builtInCameraDisplayName(session: UvcStreamingService.BuiltInCameraSession): String {
        return when (session.facing) {
            UvcStreamingService.BuiltInFacing.BACK -> getString(R.string.back_camera)
            UvcStreamingService.BuiltInFacing.FRONT -> getString(R.string.front_camera)
            UvcStreamingService.BuiltInFacing.UNKNOWN -> getString(R.string.camera_generic)
        }
    }

    private fun builtInEncodeModeLabel(mode: UvcStreamingService.BuiltInEncodeMode): String = when (mode) {
        UvcStreamingService.BuiltInEncodeMode.HIGH_SPEED_AUTO -> getString(R.string.builtin_encode_auto)
        UvcStreamingService.BuiltInEncodeMode.HIGH_SPEED_HEVC -> getString(R.string.builtin_encode_hevc)
        UvcStreamingService.BuiltInEncodeMode.HIGH_SPEED_AV1 -> getString(R.string.builtin_encode_av1)
        UvcStreamingService.BuiltInEncodeMode.HIGH_SPEED_H264 -> getString(R.string.builtin_encode_h264)
    }

    private fun builtInActualEncodingLabel(
        profile: UvcStreamingService.BuiltInProfile?,
        fallback: String,
        fpsLabel: String? = null
    ): String {
        val codec = profile?.videoCodec?.label ?: return when (fallback) {
            "Idle" -> getString(R.string.idle)
            "Failed" -> getString(R.string.failed)
            else -> fallback
        }
        val streamMode = if (profile.constrainedHighSpeed) {
            getString(R.string.builtin_stream_mode_high_speed)
        } else {
            getString(R.string.builtin_stream_mode_hardware)
        }
        return getString(R.string.builtin_actual_encoding_value, streamMode, codec, fpsLabel ?: profile.fpsLabel)
    }

    private fun builtInDisplayedEncodingLabel(
        session: UvcStreamingService.BuiltInCameraSession,
        displayProfile: UvcStreamingService.BuiltInProfile?,
        fpsLabel: String
    ): String {
        if (session.actualEncoding == "Failed") return getString(R.string.failed)
        val profile = if (session.isStreaming) session.actualProfile else displayProfile
        return builtInActualEncodingLabel(profile, session.actualEncoding, fpsLabel)
    }

    private fun builtInActualFpsLabel(session: UvcStreamingService.BuiltInCameraSession, fallback: String): String {
        val actualFps = session.actualOutputFps
        if (!session.isStreaming || actualFps <= 0.05) return fallback
        val rounded = actualFps.roundToInt()
        return if (abs(actualFps - rounded) < 0.05) rounded.toString() else String.format(Locale.US, "%.1f", actualFps)
    }

    private fun streamStatusText(service: UvcStreamingService): String {
        val parts = mutableListOf<String>()
        service.sessionsByIndex.keys().toList().sorted().forEach { idx ->
            val session = service.sessionsByIndex[idx] ?: return@forEach
            parts += "${getString(R.string.source_uvc)}#$idx[${if (session.isStreaming) getString(R.string.streaming_status) else getString(R.string.ready_short)}]"
        }
        if (!uiState.filterBuiltInCameras) {
            service.builtInSessions.values.sortedBy { it.index }.forEach { session ->
                parts += "${builtInCameraDisplayName(session)}[${
                    if (session.isStreaming) getString(R.string.streaming_status) else getString(
                        R.string.ready_short
                    )
                }]"
            }
        }
        return getString(R.string.streams_prefix) + parts.ifEmpty { listOf(getString(R.string.none)) }.joinToString(" ")
    }

    private fun requestCameraDetailRefresh(streamKey: String, showLoading: Boolean = false) {
        val service = uvcService ?: return
        if (!isActivityAlive.get() || detailExecutor.isShutdown) return
        val requestId = detailRequestToken.incrementAndGet()
        if (showLoading || uiState.cameraDetail?.streamKey != streamKey) {
            uiState = uiState.copy(isCameraDetailLoading = true)
        }
        try {
            detailExecutor.execute {
                val detail = buildCameraDetail(service, streamKey)
                runOnUiThread {
                    if (!isActivityAlive.get()) return@runOnUiThread
                    if (detailRequestToken.get() != requestId || selectedStreamKey != streamKey) return@runOnUiThread
                    if (detail == null) {
                        resetSelectionToHome()
                        updateUiSnapshot()
                        return@runOnUiThread
                    }
                    uiState = uiState.copy(cameraDetail = detail, isCameraDetailLoading = false)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun buildCameraDetail(service: UvcStreamingService, streamKey: String): CameraDetailUi? {
        return if (streamKey.startsWith(BUILTIN_PREFIX)) {
            if (uiState.filterBuiltInCameras) return null
            buildBuiltInDetail(service, streamKey)
        } else {
            buildUvcDetail(service, streamKey)
        }
    }

    private fun buildUvcDetail(service: UvcStreamingService, streamKey: String): CameraDetailUi? {
        val deviceName = streamKey.removePrefix(UVC_PREFIX)
        val session = service.sessionsByFd.values.find { it.device.deviceName == deviceName } ?: return null
        if (!session.isStreaming && session.isPreviewEnabled) session.isPreviewEnabled = false
        val resolutionMap = parseResolutionMap(session.supportedFormats)
        val resolutions = resolutionMap.keys.toList()
        val selectedResolutionIndex = session.selectedResPos.coerceIn(0, (resolutions.size - 1).coerceAtLeast(0))
        if (session.selectedResPos != selectedResolutionIndex) {
            session.selectedResPos = selectedResolutionIndex
            session.selectedFpsPos = 0
        }
        val fpsOptions =
            if (resolutions.isNotEmpty()) resolutionMap[resolutions[selectedResolutionIndex]].orEmpty() else emptyList()
        val selectedFpsIndex = session.selectedFpsPos.coerceIn(0, (fpsOptions.size - 1).coerceAtLeast(0))
        if (session.selectedFpsPos != selectedFpsIndex) session.selectedFpsPos = selectedFpsIndex
        val selectedFormat = if (session.isStreaming) {
            session.streamFormat
        } else {
            resolutions.getOrNull(selectedResolutionIndex)?.let(::parseUvcFormat) ?: "MJPG"
        }
        val previewSupported = selectedFormat == "MJPG"
        if (!previewSupported && session.isPreviewEnabled) session.isPreviewEnabled = false
        val host = getLocalIpAddress() ?: "0.0.0.0"
        val port = uiState.currentPortText.toIntOrNull() ?: 8080
        val rtspPort = uiState.currentRtspPortText.toIntOrNull() ?: UvcStreamingService.RTSP_PORT
        val streamUrl = "http://$host:$port/uvc/camera/${session.index}.mjpg"
        val rtspUrl = "rtsp://$host:$rtspPort/uvc/camera/${session.index}"
        val facts = mutableListOf<Pair<String, String>>()
        if (previewSupported) {
            facts += getString(R.string.http_preview_url) to "http://$host:$port/uvc/camera/${session.index}"
            facts += getString(R.string.http_stream_url) to streamUrl
        } else {
            facts += getString(R.string.rtsp_stream_url) to rtspUrl
            facts += getString(R.string.actual_encoding_format) to if (session.isStreaming) {
                session.actualEncoding
            } else {
                "${getString(R.string.source_uvc)} $selectedFormat RTSP"
            }
        }
        facts += listOf(
            getString(R.string.usb_path) to session.device.deviceName,
            getString(R.string.vendor_product) to "0x${session.device.vendorId.toString(16)} / 0x${
                session.device.productId.toString(16)
            }",
            getString(R.string.fd_label) to session.fd.toString()
        )
        return CameraDetailUi(
            streamKey = streamKey,
            title = getString(R.string.camera_title_format, session.index),
            subtitle = session.device.productName ?: session.device.deviceName,
            cameraIndex = session.index,
            sourceType = CameraSourceType.Uvc,
            status = if (session.isStreaming) CameraUiStatus.Streaming else CameraUiStatus.Ready,
            isStreaming = session.isStreaming,
            isTransitioning = session.state == UvcStreamingService.SessionState.STARTING || session.state == UvcStreamingService.SessionState.STOPPING,
            isStopping = session.state == UvcStreamingService.SessionState.STOPPING,
            previewSupported = previewSupported,
            isPreviewEnabled = session.isPreviewEnabled,
            resolutionOptions = resolutions,
            selectedResolutionIndex = selectedResolutionIndex,
            resolutionText = null,
            fpsOptions = fpsOptions,
            selectedFpsIndex = selectedFpsIndex,
            fpsText = null,
            technicalFacts = facts
        )
    }

    private fun buildBuiltInDetail(service: UvcStreamingService, streamKey: String): CameraDetailUi? {
        val key = streamKey.removePrefix(BUILTIN_PREFIX)
        val session = service.builtInSessions[key] ?: return null
        val host = getLocalIpAddress() ?: "0.0.0.0"
        val port = uiState.currentPortText.toIntOrNull() ?: 8080
        val settings = session.settings
        val displayProfile = session.actualProfile ?: session.selectedOrFallbackProfile()
        val streamPath = displayProfile?.let { "http://$host:$port/builtin/${session.key}.${it.streamExtension}" }
            ?: "http://$host:$port/builtin/${session.key}.ts"
        val rtspPort = uiState.currentRtspPortText.toIntOrNull() ?: UvcStreamingService.RTSP_PORT
        val rtspPath = "rtsp://$host:$rtspPort/builtin/${session.key}"
        val displayWidth =
            session.actualOutputWidth.takeIf { it > 0 } ?: session.actualProfile?.size?.width ?: settings.width
        val displayHeight =
            session.actualOutputHeight.takeIf { it > 0 } ?: session.actualProfile?.size?.height ?: settings.height
        val displayFps = builtInActualFpsLabel(
            session,
            displayProfile?.fpsLabel ?: settings.fps.toString()
        )
        val displayEncoding = builtInDisplayedEncodingLabel(session, displayProfile, displayFps)
        val focusLabel = if (settings.focusDistance <= 0f) {
            getString(R.string.auto_value)
        } else {
            String.format(Locale.US, "%.2f", settings.focusDistance)
        }
        val exposureLabel = if (settings.exposureCompensation == 0) {
            getString(R.string.auto_value)
        } else {
            settings.exposureCompensation.toString()
        }
        val modes = session.availableModes()
        val fpsOptions = session.supportedFpsOptions()
        val supportedSizes = session.supportedSizes()
        val resolutionOptions = supportedSizes.map { size ->
            val fpsLabels = session.profiles
                .asSequence()
                .filter {
                    it.mode == settings.encodeMode &&
                            it.size.width == size.width &&
                            it.size.height == size.height
                }
                .map { it.fps }
                .distinct()
                .sortedDescending()
                .joinToString("/")
            if (fpsLabels.isBlank()) {
                "${size.width}x${size.height}"
            } else {
                "${size.width}x${size.height} (${fpsLabels} FPS)"
            }
        }
        val zoomMax = session.capabilities.maxZoom.coerceAtLeast(1f)
        val controls = BuiltInControlsUi(
            encodeModeOptions = modes.map(::builtInEncodeModeLabel),
            selectedEncodeModeIndex = modes.indexOf(settings.encodeMode).coerceAtLeast(0),
            actualEncoding = displayEncoding,
            autofocusSupported = session.capabilities.autofocusSupported,
            focusDistance = settings.focusDistance,
            focusDistanceMax = session.capabilities.maxFocusDistance,
            focusDistanceLabel = focusLabel,
            autoExposureSupported = session.capabilities.autoExposureSupported,
            exposureCompensation = settings.exposureCompensation.toFloat(),
            exposureCompMin = session.capabilities.exposureCompensationRange.first.toFloat(),
            exposureCompMax = session.capabilities.exposureCompensationRange.last.toFloat(),
            exposureCompSteps = (session.capabilities.exposureCompensationRange.last - session.capabilities.exposureCompensationRange.first - 1).coerceAtLeast(
                0
            ),
            exposureCompLabel = exposureLabel,
            exposureCompRangeText = "${session.capabilities.exposureCompensationRange.first}..${session.capabilities.exposureCompensationRange.last}",
            awbSupported = session.capabilities.awbSupported,
            awbEnabled = settings.awbEnabled,
            zoomRatio = settings.zoomRatio.coerceIn(1f, zoomMax),
            zoomMin = 1f,
            zoomMax = zoomMax,
            zoomLabel = String.format(Locale.US, "%.1f", settings.zoomRatio.coerceIn(1f, zoomMax)),
            zoomRangeText = "1.0..${String.format(Locale.US, "%.1f", zoomMax)}",
            torchSupported = session.capabilities.torchSupported,
            torchEnabled = settings.torchEnabled
        )
        return CameraDetailUi(
            streamKey = streamKey,
            title = builtInCameraDisplayName(session),
            subtitle = getString(R.string.source_builtin),
            cameraIndex = session.index,
            sourceType = CameraSourceType.BuiltIn,
            status = if (session.isStreaming) CameraUiStatus.Streaming else CameraUiStatus.Ready,
            isStreaming = session.isStreaming,
            isTransitioning = session.state == UvcStreamingService.SessionState.STARTING || session.state == UvcStreamingService.SessionState.STOPPING,
            isStopping = session.state == UvcStreamingService.SessionState.STOPPING,
            previewSupported = false,
            isPreviewEnabled = false,
            resolutionOptions = resolutionOptions,
            selectedResolutionIndex = session.selectedResPos,
            resolutionText = if (uiState.allowBuiltInCustomProfiles) "${displayWidth}x$displayHeight" else null,
            fpsOptions = fpsOptions.map { it.label },
            selectedFpsIndex = session.selectedFpsPos,
            fpsText = if (uiState.allowBuiltInCustomProfiles) displayFps else null,
            builtinControls = controls,
            technicalFacts = listOf(
                getString(R.string.http_stream_url) to streamPath,
                getString(R.string.rtsp_stream_url) to rtspPath,
                getString(R.string.camera2_id) to session.cameraId,
                getString(R.string.resolution_hint) to "${displayWidth}x$displayHeight",
                getString(R.string.fps_hint) to displayFps,
                getString(R.string.encoding_mode) to displayEncoding,
                getString(R.string.http_stream_format) to (displayProfile?.streamExtension?.uppercase() ?: "--")
            )
        )
    }

    private fun refreshDeviceList() {
        val service = uvcService ?: return
        processConnectedUvcDevices(getUvcDevices())
        val selected = selectedStreamKey
        val validKeys = buildUvcNavItems(service, getUvcDevices()).map { it.streamKey }.toSet() +
                buildBuiltInNavItems(service.builtInSessions.values.sortedBy { it.index }).map { it.streamKey }
        if (selected != null && selected !in validKeys) resetSelectionToHome()
        updateUiSnapshot()
    }

    private fun processConnectedUvcDevices(devices: List<UsbDevice>) {
        val service = uvcService ?: return
        val manager = getSystemService(USB_SERVICE) as UsbManager
        devices.forEach { device ->
            if (manager.hasPermission(device)) {
                if (service.sessionsByFd.values.none { it.device.deviceName == device.deviceName }) {
                    logToUI("Opening USB camera: ${device.deviceName}")
                    manager.openDevice(device)?.let { service.initCamera(device, it) }
                        ?: logToUI("FAIL: Failed to open connection for ${device.deviceName}")
                }
            } else {
                requestPermission(device)
            }
        }
    }

    private fun selectCamera(streamKey: String) {
        if (selectedStreamKey == streamKey && uiState.currentDestination == Destination.Camera(streamKey)) return
        if (streamKey.startsWith(BUILTIN_PREFIX)) {
            openBuiltIn(streamKey)
            return
        }
        val existingSession = uvcService?.sessionsByFd?.values?.find {
            uvcStreamKey(it.device.deviceName) == streamKey
        }
        if (existingSession != null) {
            showCameraDestination(streamKey, loadDetail = true)
            return
        }
        getUvcDevices().find { uvcStreamKey(it.deviceName) == streamKey }?.let { openUvcDevice(it) }
    }

    private fun openBuiltIn(streamKey: String) {
        showCameraDestination(streamKey, loadDetail = true)
    }

    private fun openUvcDevice(device: UsbDevice) {
        val streamKey = uvcStreamKey(device.deviceName)
        val service = uvcService
        val session = service?.sessionsByFd?.values?.find { it.device.deviceName == device.deviceName }
        if (session != null) {
            showCameraDestination(streamKey, loadDetail = true)
            return
        }
        showCameraDestination(streamKey, loadDetail = false)
        val manager = getSystemService(USB_SERVICE) as UsbManager
        if (manager.hasPermission(device)) {
            manager.openDevice(device)?.let { service?.initCamera(device, it) }
        } else {
            requestPermission(device)
        }
    }

    private fun showCameraDestination(streamKey: String, loadDetail: Boolean) {
        selectedStreamKey = streamKey
        uiState = uiState.copy(
            currentDestination = Destination.Camera(streamKey),
            cameraDetail = null,
            isCameraDetailLoading = true,
            previewBitmap = null
        )
        if (loadDetail) requestCameraDetailRefresh(streamKey, showLoading = false)
    }

    private fun selectHome() {
        detailRequestToken.incrementAndGet()
        resetSelectionToHome()
        updateUiSnapshot()
    }

    private fun setPreviewEnabled(enabled: Boolean) {
        val service = uvcService ?: return
        val streamKey = selectedStreamKey ?: return
        if (streamKey.startsWith(BUILTIN_PREFIX)) {
            showToast(getString(R.string.preview_not_supported))
            return
        } else {
            val deviceName = streamKey.removePrefix(UVC_PREFIX)
            val session = service.sessionsByFd.values.find { it.device.deviceName == deviceName } ?: return
            if (enabled && !session.isStreaming) {
                showToast(getString(R.string.preview_requires_streaming))
                return
            }
            session.isPreviewEnabled = enabled
        }
        if (!enabled) uiState = uiState.copy(previewBitmap = null)
        updateUiSnapshot()
    }

    private fun updateResolutionSelection(index: Int) {
        val service = uvcService ?: return
        val streamKey = selectedStreamKey ?: return
        if (streamKey.startsWith(BUILTIN_PREFIX)) {
            val session = service.builtInSessions[streamKey.removePrefix(BUILTIN_PREFIX)] ?: return
            if (session.isStreaming) {
                showToast(getString(R.string.stop_stream_before_changing_settings))
                return
            }
            val size = session.supportedSizes().getOrNull(index) ?: return
            service.updateBuiltInSettings(session.key, session.settings.copy(width = size.width, height = size.height))
        } else {
            val session = service.sessionsByFd.values.find { uvcStreamKey(it.device.deviceName) == streamKey } ?: return
            if (session.isStreaming) {
                showToast(getString(R.string.stop_stream_before_changing_settings))
                return
            }
            session.selectedResPos = index
            session.selectedFpsPos = 0
        }
        updateUiSnapshot()
    }

    private fun updateFpsSelection(index: Int) {
        val service = uvcService ?: return
        val streamKey = selectedStreamKey ?: return
        if (streamKey.startsWith(BUILTIN_PREFIX)) {
            val session = service.builtInSessions[streamKey.removePrefix(BUILTIN_PREFIX)] ?: return
            if (session.isStreaming) {
                showToast(getString(R.string.stop_stream_before_changing_settings))
                return
            }
            val fpsOption = session.supportedFpsOptions().getOrNull(index) ?: return
            service.updateBuiltInSettings(
                session.key,
                session.settings.copy(
                    fps = fpsOption.fps,
                    fpsRangeLower = fpsOption.range.lower,
                    fpsRangeUpper = fpsOption.range.upper
                )
            )
        } else {
            val session = service.sessionsByFd.values.find { uvcStreamKey(it.device.deviceName) == streamKey } ?: return
            if (session.isStreaming) {
                showToast(getString(R.string.stop_stream_before_changing_settings))
                return
            }
            session.selectedFpsPos = index
        }
        updateUiSnapshot()
    }

    private fun toggleStreaming(customResolutionText: String? = null, customFpsText: String? = null) {
        val service = uvcService ?: return
        val streamKey = selectedStreamKey ?: return
        if (streamKey.startsWith(BUILTIN_PREFIX)) {
            val key = streamKey.removePrefix(BUILTIN_PREFIX)
            val session = service.builtInSessions[key] ?: return
            if (session.isStreaming) {
                service.persistBuiltInSettings(key)
                service.stopBuiltInCamera(key) {
                    runOnUiThread {
                        uiState = uiState.copy(previewBitmap = null); updateUiSnapshot()
                    }
                }
            } else {
                if (service.builtInSessions.values.any { it.key != key && it.isStreaming }) {
                    showToast(getString(R.string.builtin_camera_single_stream_only))
                    return
                }
                if (!prepareBuiltInStartSettings(session, customResolutionText, customFpsText)) return
                service.startBuiltInCamera(key) {
                    if (session.isStreaming) service.persistBuiltInSettings(key)
                    runOnUiThread { updateUiSnapshot() }
                }
            }
            return
        }

        val session = service.sessionsByFd.values.find { uvcStreamKey(it.device.deviceName) == streamKey } ?: return
        val resolutionMap = parseResolutionMap(session.supportedFormats)
        val resolutions = resolutionMap.keys.toList()
        val selectedResolution =
            resolutions.getOrNull(session.selectedResPos.coerceIn(0, (resolutions.size - 1).coerceAtLeast(0)))
        val fpsOptions = selectedResolution?.let { resolutionMap[it].orEmpty() }.orEmpty()
        val selectedFps =
            fpsOptions.getOrNull(session.selectedFpsPos.coerceIn(0, (fpsOptions.size - 1).coerceAtLeast(0)))
        if (session.isStreaming) {
            session.isPreviewEnabled = false
            service.stopStreaming(session.fd) {
                runOnUiThread {
                    uiState = uiState.copy(previewBitmap = null); updateUiSnapshot()
                }
            }
            return
        }
        if (selectedResolution.isNullOrBlank() || selectedFps.isNullOrBlank()) {
            logToUI(getString(R.string.error_selection_incomplete))
            return
        }
        val wh = parseUvcResolution(selectedResolution)
        val format = parseUvcFormat(selectedResolution)
        service.startStreaming(
            session.fd,
            wh?.first ?: 640,
            wh?.second ?: 480,
            selectedFps.toIntOrNull() ?: 30,
            format
        ) {
            runOnUiThread { updateUiSnapshot() }
        }
    }

    private fun prepareBuiltInStartSettings(
        session: UvcStreamingService.BuiltInCameraSession,
        customResolutionText: String?,
        customFpsText: String?
    ): Boolean {
        if (!uiState.allowBuiltInCustomProfiles) return true
        val resolutionMatch =
            Regex("""^\s*(\d{2,5})\s*[xX×]\s*(\d{2,5})\s*$""").matchEntire(customResolutionText.orEmpty())
        val fps = customFpsText.orEmpty().filter(Char::isDigit).take(3).toIntOrNull()
        if (resolutionMatch == null || fps == null || fps <= 0) {
            showToast(getString(R.string.invalid_builtin_custom_profile))
            return false
        }
        val width = resolutionMatch.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: return false
        val height = resolutionMatch.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: return false
        uvcService?.updateBuiltInSettings(
            session.key,
            session.settings.copy(
                width = width,
                height = height,
                fps = fps,
                fpsRangeLower = fps,
                fpsRangeUpper = fps
            )
        )
        return true
    }

    private fun startAllStreaming() {
        if (bulkStreamAction != null) return
        val service = uvcService ?: return
        bulkStreamAction = BulkStreamAction.Starting
        updateUiSnapshot()
        refreshDeviceList()
        mainHandler.postDelayed({
            val targets = service.sessionsByFd.values.filter { !it.isStreaming }.mapNotNull { session ->
                val resolutionMap = parseResolutionMap(session.supportedFormats)
                val res = resolutionMap.keys.toList().getOrNull(session.selectedResPos) ?: return@mapNotNull null
                val fps = resolutionMap[res].orEmpty().getOrNull(session.selectedFpsPos)?.toIntOrNull()
                    ?: return@mapNotNull null
                val size = parseUvcResolution(res) ?: (640 to 480)
                Triple(session, size to parseUvcFormat(res), fps)
            }
            var remaining = targets.size
            if (remaining == 0) {
                bulkStreamAction = null
                updateUiSnapshot()
                return@postDelayed
            }
            targets.forEach { (session, target, fps) ->
                service.startStreaming(session.fd, target.first.first, target.first.second, fps, target.second) {
                    finishBulkStart(--remaining)
                }
            }
        }, 450L)
    }

    private fun finishBulkStart(remaining: Int) {
        runOnUiThread {
            if (remaining <= 0) bulkStreamAction = null
            updateUiSnapshot()
        }
    }

    private fun stopAllStreaming() {
        if (bulkStreamAction != null) return
        val service = uvcService ?: return
        val uvcTargets = service.sessionsByFd.values.filter { it.isStreaming }
        val builtInTargets = if (uiState.filterBuiltInCameras) {
            emptyList()
        } else {
            service.builtInSessions.values.filter { it.isStreaming }
        }
        var remaining = uvcTargets.size + builtInTargets.size
        if (remaining == 0) return
        bulkStreamAction = BulkStreamAction.Stopping
        updateUiSnapshot()
        uvcTargets.forEach { session ->
            session.isPreviewEnabled = false
            service.stopStreaming(session.fd) { finishBulkStop(--remaining) }
        }
        builtInTargets.forEach { session ->
            service.persistBuiltInSettings(session.key)
            service.stopBuiltInCamera(session.key) { finishBulkStop(--remaining) }
        }
    }

    private fun finishBulkStop(remaining: Int) {
        runOnUiThread {
            if (remaining <= 0) bulkStreamAction = null
            uiState = uiState.copy(previewBitmap = null)
            updateUiSnapshot()
        }
    }

    private fun updateBuiltInEncodeMode(index: Int) {
        updateBuiltInSettings { settings, session ->
            val mode = session.availableModes().getOrNull(index) ?: return@updateBuiltInSettings settings
            if (session.isStreaming) {
                showToast(getString(R.string.stop_stream_before_changing_settings))
                settings
            } else {
                settings.copy(encodeMode = mode)
            }
        }
    }

    private fun updateBuiltInSettings(update: (UvcStreamingService.BuiltInSettings, UvcStreamingService.BuiltInCameraSession) -> UvcStreamingService.BuiltInSettings) {
        val service = uvcService ?: return
        val key = selectedStreamKey?.removePrefix(BUILTIN_PREFIX) ?: return
        val session = service.builtInSessions[key] ?: return
        service.updateBuiltInSettings(key, update(session.settings, session))
        updateUiSnapshot()
    }

    private fun requestPermission(device: UsbDevice) {
        val now = System.currentTimeMillis()
        val lastDenied = permissionCooldowns[device.deviceName] ?: 0L
        if (now - lastDenied < 10_000L || requestingPermissions.contains(device.deviceName)) return
        requestingPermissions.add(device.deviceName)
        val manager = getSystemService(USB_SERVICE) as UsbManager
        val intent = Intent(actionUsbPermission).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        manager.requestPermission(device, PendingIntent.getBroadcast(this, device.deviceId, intent, flags))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) refreshDeviceList()
    }

    private val usbDynamicReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            if (intent.action == actionUsbPermission) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                device?.let {
                    requestingPermissions.remove(it.deviceName)
                    if (!granted) permissionCooldowns[it.deviceName] = System.currentTimeMillis()
                }
                if (granted) refreshDeviceList()
            }
        }
    }

    private val usbSystemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    device?.let { detached ->
                        requestingPermissions.remove(detached.deviceName)
                        permissionCooldowns.remove(detached.deviceName)
                        uvcService?.sessionsByFd?.values?.find { it.device.deviceName == detached.deviceName }?.let {
                            uvcService?.releaseCamera(it.fd)
                        }
                        if (selectedStreamKey == uvcStreamKey(detached.deviceName)) resetSelectionToHome()
                    }
                    refreshDeviceList()
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refreshDeviceList()
                "net.d7z.net.oss.uvc.EXIT" -> finish()
            }
        }
    }

    private fun resetSelectionToHome() {
        detailRequestToken.incrementAndGet()
        selectedStreamKey = null
        uiState = uiState.copy(
            currentDestination = Destination.Home,
            cameraDetail = null,
            isCameraDetailLoading = false,
            previewBitmap = null
        )
    }

    private fun registerReceivers() {
        val systemFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction("net.d7z.net.oss.uvc.EXIT")
        }
        ContextCompat.registerReceiver(this, usbSystemReceiver, systemFilter, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(
            this,
            usbDynamicReceiver,
            IntentFilter(actionUsbPermission),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun getUvcDevices(): List<UsbDevice> {
        val manager = getSystemService(USB_SERVICE) as UsbManager
        return manager.deviceList.values.filter {
            it.deviceClass == 239 || (0 until it.interfaceCount).any { i -> it.getInterface(i).interfaceClass == 14 }
        }
    }

    private fun parseResolutionMap(formatString: String): LinkedHashMap<String, List<String>> {
        val resolutionMap = linkedMapOf<String, List<String>>()
        formatString.split(";").forEach { part ->
            val segments = part.split(":")
            if (segments.size == 2) {
                val formatAndResolution = segments[0].split("|", limit = 2)
                val key = if (formatAndResolution.size == 2) {
                    "${formatAndResolution[0]} ${formatAndResolution[1]}"
                } else {
                    "MJPG ${segments[0]}"
                }
                resolutionMap[key] = segments[1].split(",").filter { it.isNotBlank() }
            }
        }
        return resolutionMap
    }

    private fun parseUvcFormat(display: String): String = display.substringBefore(' ', "MJPG")

    private fun parseUvcResolution(display: String): Pair<Int, Int>? {
        val resolution = display.substringAfter(' ', display)
        val parts = resolution.split('x')
        val width = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val height = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return width to height
    }

    private fun getLocalIpAddress(): String? = try {
        Collections.list(NetworkInterface.getNetworkInterfaces()).forEach { networkInterface ->
            Collections.list(networkInterface.inetAddresses).forEach { address ->
                if (!address.isLoopbackAddress && address is Inet4Address) return address.hostAddress
            }
        }
        null
    } catch (_: Exception) {
        null
    }

    private fun getCachedLocalIpAddress(): String? {
        val now = System.currentTimeMillis()
        if (cachedLocalIpAddressAtMillis != 0L && now - cachedLocalIpAddressAtMillis < LOCAL_IP_CACHE_TTL_MS) {
            return cachedLocalIpAddress
        }
        cachedLocalIpAddress = getLocalIpAddress()
        cachedLocalIpAddressAtMillis = now
        return cachedLocalIpAddress
    }

    private fun logToUI(msg: String) {
        Log.d("UVC_APP", msg)
        runOnUiThread {
            if (!isActivityAlive.get()) return@runOnUiThread
            logLines.add(0, "${System.currentTimeMillis() % 100000}: $msg")
            while (logLines.size > 120) logLines.removeAt(logLines.lastIndex)
            updateUiSnapshot()
        }
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        isActivityAlive.set(false)
        detailRequestToken.incrementAndGet()
        uvcService?.onUvcFrameUpdateListener = null
        uvcService?.onSessionCreatedListener = null
        uvcService?.onSessionsChangedListener = null
        uvcService?.onLogMessage = null
        if (isBound) {
            uvcService?.stopIfIdle()
            unbindService(serviceConnection)
        }
        mainHandler.removeCallbacks(uiUpdater)
        decodeExecutor.shutdown()
        detailExecutor.shutdown()
        try {
            unregisterReceiver(usbSystemReceiver)
            unregisterReceiver(usbDynamicReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun uvcStreamKey(deviceName: String): String = "$UVC_PREFIX$deviceName"
    private fun builtInStreamKey(key: String): String = "$BUILTIN_PREFIX$key"

    companion object {
        private const val UVC_PREFIX = "uvc:"
        private const val BUILTIN_PREFIX = "builtin:"
        private const val LOCAL_IP_CACHE_TTL_MS = 30_000L
    }
}
