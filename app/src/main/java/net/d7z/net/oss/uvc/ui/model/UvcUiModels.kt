package net.d7z.net.oss.uvc.ui.model

import android.graphics.Bitmap
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Preview
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import net.d7z.net.oss.uvc.R

sealed interface Destination {
    data object Home : Destination
    data class Camera(val streamKey: String) : Destination
}

enum class CameraSourceType {
    Uvc,
    BuiltIn
}

enum class CameraUiStatus(@param:StringRes val labelRes: Int) {
    Streaming(R.string.live_short),
    Ready(R.string.ready_short),
    Locked(R.string.locked_short),
    Discovered(R.string.discovered_short)
}

enum class BulkStreamAction {
    Starting,
    Stopping
}

data class CameraNavItem(
    val streamKey: String,
    val title: String,
    val subtitle: String,
    val cameraIndex: Int?,
    val sourceType: CameraSourceType,
    val status: CameraUiStatus
)

data class BuiltInControlsUi(
    val encodeModeOptions: List<String>,
    val selectedEncodeModeIndex: Int,
    val actualEncoding: String,
    val autofocusSupported: Boolean,
    val focusDistance: Float,
    val focusDistanceMax: Float,
    val focusDistanceLabel: String,
    val autoExposureSupported: Boolean,
    val exposureCompensation: Float,
    val exposureCompMin: Float,
    val exposureCompMax: Float,
    val exposureCompSteps: Int,
    val exposureCompLabel: String,
    val exposureCompRangeText: String,
    val awbSupported: Boolean,
    val awbEnabled: Boolean,
    val zoomRatio: Float,
    val zoomMin: Float,
    val zoomMax: Float,
    val zoomLabel: String,
    val zoomRangeText: String,
    val torchSupported: Boolean,
    val torchEnabled: Boolean
)

data class CameraDetailUi(
    val streamKey: String,
    val title: String,
    val subtitle: String,
    val cameraIndex: Int?,
    val sourceType: CameraSourceType,
    val status: CameraUiStatus,
    val isStreaming: Boolean,
    val isTransitioning: Boolean,
    val isStopping: Boolean,
    val previewSupported: Boolean,
    val isPreviewEnabled: Boolean,
    val resolutionOptions: List<String>,
    val selectedResolutionIndex: Int,
    val resolutionText: String? = null,
    val fpsOptions: List<String>,
    val selectedFpsIndex: Int,
    val fpsText: String? = null,
    val builtinControls: BuiltInControlsUi? = null,
    val technicalFacts: List<Pair<String, String>>
)

data class SummaryMetric(
    @param:StringRes val labelRes: Int,
    val value: String,
    val icon: ImageVector
)

data class MainUiState(
    val currentDestination: Destination = Destination.Home,
    val cameraNavItems: List<CameraNavItem> = emptyList(),
    val cameraDetail: CameraDetailUi? = null,
    val isCameraDetailLoading: Boolean = false,
    val previewBitmap: Bitmap? = null,
    val bandwidthText: String = "0.0 Mbps",
    val avgFpsText: String = "0.0",
    val httpUrlText: String = "http://0.0.0.0:8080",
    val streamStatusText: String = "STREAMS: NONE",
    val currentPortText: String = "8080",
    val connectedCount: Int = 0,
    val streamingCount: Int = 0,
    val filterBuiltInCameras: Boolean = true,
    val allowBuiltInCustomProfiles: Boolean = false,
    val bulkStreamAction: BulkStreamAction? = null,
    val logLines: List<String> = emptyList()
) {
    val summaryMetrics: List<SummaryMetric>
        get() = listOf(
            SummaryMetric(R.string.connected_cameras, connectedCount.toString(), Icons.Rounded.Cameraswitch),
            SummaryMetric(R.string.active_streams, streamingCount.toString(), Icons.Rounded.PlayCircle),
            SummaryMetric(R.string.average_fps, avgFpsText, Icons.Rounded.Preview),
            SummaryMetric(R.string.bandwidth_metric, bandwidthText, Icons.Rounded.Lan)
        )

    val previewTitle: String
        get() = cameraDetail?.title ?: ""

    val previewSubtitle: String
        get() = cameraDetail?.subtitle ?: ""
}

data class MainUiCallbacks(
    val onOpenDrawer: () -> Unit,
    val onOpenAbout: () -> Unit,
    val onRefresh: () -> Unit,
    val onStartAllStreaming: () -> Unit,
    val onStopAllStreaming: () -> Unit,
    val onSelectHome: () -> Unit,
    val onSelectCamera: (String) -> Unit,
    val onApplyPort: (String) -> Unit,
    val onFilterBuiltInCamerasChanged: (Boolean) -> Unit,
    val onAllowBuiltInCustomProfilesChanged: (Boolean) -> Unit,
    val onTogglePreview: (Boolean) -> Unit,
    val onResolutionSelected: (Int) -> Unit,
    val onFpsSelected: (Int) -> Unit,
    val onToggleStreaming: (String?, String?) -> Unit,
    val onBuiltInEncodeModeSelected: (Int) -> Unit,
    val onBuiltInFocusDistanceChanged: (Float) -> Unit,
    val onBuiltInExposureCompChanged: (Float) -> Unit,
    val onBuiltInAwbChanged: (Boolean) -> Unit,
    val onBuiltInZoomChanged: (Float) -> Unit,
    val onBuiltInTorchChanged: (Boolean) -> Unit,
    val onClearLogs: () -> Unit
)
