package net.d7z.net.oss.uvc.ui.screen

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import net.d7z.net.oss.uvc.R
import net.d7z.net.oss.uvc.ui.component.EventLogPanel
import net.d7z.net.oss.uvc.ui.component.rememberStatusTone
import net.d7z.net.oss.uvc.ui.component.StatusChip
import net.d7z.net.oss.uvc.ui.model.BuiltInControlsUi
import net.d7z.net.oss.uvc.ui.model.CameraDetailUi
import net.d7z.net.oss.uvc.ui.model.CameraSourceType
import net.d7z.net.oss.uvc.ui.model.MainUiCallbacks
import net.d7z.net.oss.uvc.ui.model.MainUiState
import kotlin.time.Duration.Companion.milliseconds

private const val MIN_CAMERA_DETAIL_SKELETON_MS = 400L

@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CameraDetailScreen(
    selectedName: String?,
    state: MainUiState,
    callbacks: MainUiCallbacks,
    modifier: Modifier = Modifier,
    previewContent: @Composable (() -> Unit)? = null
) {
    val loadedDetail = state.cameraDetail?.takeIf { it.streamKey == selectedName }
    val skeletonStartedAtMillis = remember(selectedName) { SystemClock.elapsedRealtime() }
    var showLoadedContent by remember(selectedName) { mutableStateOf(false) }
    LaunchedEffect(selectedName, loadedDetail?.streamKey) {
        if (loadedDetail == null) {
            showLoadedContent = false
        } else {
            val elapsed = SystemClock.elapsedRealtime() - skeletonStartedAtMillis
            val remaining = (MIN_CAMERA_DETAIL_SKELETON_MS - elapsed).coerceAtLeast(0L)
            if (remaining > 0L) delay(remaining.milliseconds)
            showLoadedContent = true
        }
    }
    val displayDetail = loadedDetail.takeIf { showLoadedContent }
    AnimatedContent(
        targetState = displayDetail != null,
        transitionSpec = {
            if (targetState) {
                fadeIn(animationSpec = tween(durationMillis = 180)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 90))
            } else {
                fadeIn(animationSpec = tween(durationMillis = 0)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 0))
            }
        },
        label = "camera-detail-loaded"
    ) { loaded ->
        if (loaded && displayDetail != null) {
            CameraDetailLoadedContent(
                detail = displayDetail,
                state = state,
                callbacks = callbacks,
                modifier = modifier,
                previewContent = previewContent
            )
        } else {
            CameraDetailSkeletonScreen(modifier = modifier)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun CameraDetailLoadedContent(
    detail: CameraDetailUi,
    state: MainUiState,
    callbacks: MainUiCallbacks,
    modifier: Modifier = Modifier,
    previewContent: @Composable (() -> Unit)? = null
) {
    val resolutionMenuExpanded = remember { mutableStateOf(false) }
    val fpsMenuExpanded = remember { mutableStateOf(false) }
    val statusTone = rememberStatusTone(detail.status)
    val canChangeFps = !detail.isStreaming && !detail.isTransitioning
    val isBuiltIn = detail.sourceType == CameraSourceType.BuiltIn
    val useCustomBuiltInProfile = isBuiltIn && state.allowBuiltInCustomProfiles
    val resolutionDraft = remember(detail.streamKey, detail.resolutionText) {
        mutableStateOf(detail.resolutionText.orEmpty())
    }
    val fpsDraft = remember(detail.streamKey, detail.fpsText) {
        mutableStateOf(detail.fpsText.orEmpty())
    }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        previewContent?.invoke()

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            detail.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontFamily = FontFamily.Serif,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            detail.subtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    StatusChip(
                        text = stringResource(detail.status.labelRes),
                        containerColor = statusTone.containerColor,
                        contentColor = statusTone.contentColor
                    )
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    maxItemsInEachRow = 2
                ) {
                    if (useCustomBuiltInProfile) {
                        OutlinedTextField(
                            value = resolutionDraft.value,
                            onValueChange = { value -> resolutionDraft.value = value },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.resolution_hint)) },
                            supportingText = { Text("WIDTHxHEIGHT") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                            enabled = !detail.isStreaming && !detail.isTransitioning
                        )
                    } else {
                        ExposedDropdownMenuBox(
                            expanded = resolutionMenuExpanded.value,
                            onExpandedChange = {
                                if (!detail.isStreaming && !detail.isTransitioning) {
                                    resolutionMenuExpanded.value = !resolutionMenuExpanded.value
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedTextField(
                                value = detail.resolutionOptions.getOrNull(detail.selectedResolutionIndex).orEmpty(),
                                onValueChange = {},
                                modifier = Modifier
                                    .menuAnchor(
                                        ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                        enabled = !detail.isStreaming && !detail.isTransitioning
                                    )
                                    .fillMaxWidth(),
                                label = { Text(stringResource(R.string.resolution_hint)) },
                                trailingIcon = {
                                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = resolutionMenuExpanded.value)
                                },
                                readOnly = true,
                                enabled = !detail.isStreaming && !detail.isTransitioning
                            )
                            DropdownMenu(
                                expanded = resolutionMenuExpanded.value,
                                onDismissRequest = { resolutionMenuExpanded.value = false }
                            ) {
                                detail.resolutionOptions.forEachIndexed { index, label ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            callbacks.onResolutionSelected(index)
                                            resolutionMenuExpanded.value = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (useCustomBuiltInProfile) {
                        OutlinedTextField(
                            value = fpsDraft.value,
                            onValueChange = { value -> fpsDraft.value = value },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.fps_hint)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            enabled = canChangeFps
                        )
                    } else {
                        ExposedDropdownMenuBox(
                            expanded = fpsMenuExpanded.value,
                            onExpandedChange = {
                                if (canChangeFps) {
                                    fpsMenuExpanded.value = !fpsMenuExpanded.value
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedTextField(
                                value = detail.fpsOptions.getOrNull(detail.selectedFpsIndex).orEmpty(),
                                onValueChange = {},
                                modifier = Modifier
                                    .menuAnchor(
                                        ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                        enabled = canChangeFps
                                    )
                                    .fillMaxWidth(),
                                label = { Text(stringResource(R.string.fps_hint)) },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                trailingIcon = {
                                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = fpsMenuExpanded.value)
                                },
                                readOnly = true,
                                enabled = canChangeFps
                            )
                            DropdownMenu(
                                expanded = fpsMenuExpanded.value,
                                onDismissRequest = { fpsMenuExpanded.value = false }
                            ) {
                                detail.fpsOptions.forEachIndexed { index, label ->
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            callbacks.onFpsSelected(index)
                                            fpsMenuExpanded.value = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                if (useCustomBuiltInProfile) {
                    Text(
                        text = stringResource(R.string.builtin_custom_fps_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = {
                            callbacks.onToggleStreaming(
                                resolutionDraft.value.takeIf { useCustomBuiltInProfile },
                                fpsDraft.value.takeIf { useCustomBuiltInProfile }
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !detail.isTransitioning
                    ) {
                        if (detail.isTransitioning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text(if (detail.isStreaming) stringResource(R.string.stop_stream) else stringResource(R.string.start_stream))
                        }
                    }
                }

                Text(
                    stringResource(R.string.preview_control_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        detail.builtinControls?.let { controls ->
            BuiltInControlsCard(controls = controls, detailIsStreaming = detail.isStreaming, callbacks = callbacks)
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.technical_profile),
                    style = MaterialTheme.typography.titleLarge,
                    fontFamily = FontFamily.Serif
                )
                detail.technicalFacts.forEach { (label, value) ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            text = value,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }

        EventLogPanel(logLines = state.logLines, onClearLogs = callbacks.onClearLogs)
    }
}

@Composable
private fun CameraDetailSkeletonScreen(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "camera-detail-prefill")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "camera-detail-placeholder-pulse"
    )
    val blockColor = lerp(
        MaterialTheme.colorScheme.surfaceVariant,
        MaterialTheme.colorScheme.surfaceContainerHighest,
        pulse
    )

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 7.4f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(blockColor)
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SkeletonBlock(blockColor, Modifier.fillMaxWidth(0.52f).height(24.dp))
                        SkeletonBlock(blockColor, Modifier.fillMaxWidth(0.76f).height(16.dp))
                    }
                    SkeletonBlock(blockColor, Modifier.padding(start = 12.dp).height(34.dp).fillMaxWidth(0.22f))
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    maxItemsInEachRow = 2
                ) {
                    SkeletonBlock(blockColor, Modifier.weight(1f).height(62.dp))
                    SkeletonBlock(blockColor, Modifier.weight(1f).height(62.dp))
                }

                SkeletonBlock(blockColor, Modifier.fillMaxWidth().height(48.dp))
                SkeletonBlock(blockColor, Modifier.fillMaxWidth(0.68f).height(14.dp))
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SkeletonBlock(blockColor, Modifier.fillMaxWidth(0.46f).height(24.dp))
                repeat(4) {
                    SkeletonBlock(blockColor, Modifier.fillMaxWidth().height(16.dp))
                    SkeletonBlock(blockColor, Modifier.fillMaxWidth(0.72f).height(14.dp))
                }
            }
        }
    }
}

@Composable
private fun SkeletonBlock(blockColor: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(blockColor)
    )
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BuiltInControlsCard(
    controls: BuiltInControlsUi,
    detailIsStreaming: Boolean,
    callbacks: MainUiCallbacks
) {
    val encodeMenuExpanded = remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(R.string.builtin_controls),
                style = MaterialTheme.typography.titleLarge,
                fontFamily = FontFamily.Serif
            )
            Text(
                text = stringResource(R.string.actual_encoding_format, controls.actualEncoding),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                maxItemsInEachRow = 2
            ) {
                ExposedDropdownMenuBox(
                    expanded = encodeMenuExpanded.value,
                    onExpandedChange = { if (!detailIsStreaming) encodeMenuExpanded.value = !encodeMenuExpanded.value },
                    modifier = Modifier
                        .fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = controls.encodeModeOptions.getOrNull(controls.selectedEncodeModeIndex).orEmpty(),
                        onValueChange = {},
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = !detailIsStreaming)
                            .fillMaxWidth(),
                        label = { Text(stringResource(R.string.hardware_acceleration_mode)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = encodeMenuExpanded.value) },
                        readOnly = true,
                        enabled = !detailIsStreaming
                    )
                    DropdownMenu(
                        expanded = encodeMenuExpanded.value,
                        onDismissRequest = { encodeMenuExpanded.value = false }) {
                        controls.encodeModeOptions.forEachIndexed { index, label ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    callbacks.onBuiltInEncodeModeSelected(index)
                                    encodeMenuExpanded.value = false
                                }
                            )
                        }
                    }
                }

            }

            HorizontalDivider()

            BuiltInSliderRow(
                title = stringResource(R.string.focus_distance_format, controls.focusDistanceLabel),
                value = controls.focusDistance.coerceIn(0f, controls.focusDistanceMax.coerceAtLeast(0f)),
                valueRange = 0f..controls.focusDistanceMax.coerceAtLeast(1f),
                enabled = controls.autofocusSupported,
                steps = 0,
                onValueChange = callbacks.onBuiltInFocusDistanceChanged
            )

            BuiltInSliderRow(
                title = stringResource(R.string.exposure_compensation_format, controls.exposureCompLabel),
                value = if (controls.exposureCompMin < controls.exposureCompMax) {
                    controls.exposureCompensation.coerceIn(controls.exposureCompMin, controls.exposureCompMax)
                } else {
                    controls.exposureCompMin
                },
                valueRange = controls.exposureCompMin..(if (controls.exposureCompMax > controls.exposureCompMin) {
                    controls.exposureCompMax
                } else {
                    controls.exposureCompMin + 1f
                }),
                enabled = controls.autoExposureSupported && controls.exposureCompMin < controls.exposureCompMax,
                steps = controls.exposureCompSteps,
                onValueChange = callbacks.onBuiltInExposureCompChanged,
                supportingText = stringResource(R.string.exposure_range_format, controls.exposureCompRangeText)
            )
            BuiltInSwitchRow(
                title = stringResource(R.string.auto_white_balance),
                checked = controls.awbEnabled,
                enabled = controls.awbSupported,
                onCheckedChange = callbacks.onBuiltInAwbChanged
            )
            BuiltInSliderRow(
                title = stringResource(R.string.zoom_ratio_format, controls.zoomLabel),
                value = if (controls.zoomMin < controls.zoomMax) {
                    controls.zoomRatio.coerceIn(controls.zoomMin, controls.zoomMax)
                } else {
                    controls.zoomMin
                },
                valueRange = controls.zoomMin..(if (controls.zoomMax > controls.zoomMin) {
                    controls.zoomMax
                } else {
                    controls.zoomMin + 1f
                }),
                enabled = controls.zoomMax > controls.zoomMin,
                steps = 0,
                onValueChange = callbacks.onBuiltInZoomChanged,
                supportingText = stringResource(R.string.zoom_range_format, controls.zoomRangeText)
            )
            BuiltInSwitchRow(
                title = stringResource(R.string.torch),
                checked = controls.torchEnabled,
                enabled = controls.torchSupported,
                onCheckedChange = callbacks.onBuiltInTorchChanged
            )
        }
    }
}

@Composable
private fun BuiltInSliderRow(
    title: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    steps: Int,
    onValueChange: (Float) -> Unit,
    supportingText: String? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        supportingText?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BuiltInSwitchRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}
