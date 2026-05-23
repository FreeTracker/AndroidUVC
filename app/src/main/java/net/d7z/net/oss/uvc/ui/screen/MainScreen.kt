package net.d7z.net.oss.uvc.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import net.d7z.net.oss.uvc.R
import net.d7z.net.oss.uvc.ui.component.DrawerCameraItem
import net.d7z.net.oss.uvc.ui.component.PreviewHeroCard
import net.d7z.net.oss.uvc.ui.model.CameraUiStatus
import net.d7z.net.oss.uvc.ui.model.Destination
import net.d7z.net.oss.uvc.ui.model.MainUiCallbacks
import net.d7z.net.oss.uvc.ui.model.MainUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: MainUiState,
    callbacks: MainUiCallbacks
) {
    val drawerState = rememberDrawerState(initialValue = androidx.compose.material3.DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val selectedName = (state.currentDestination as? Destination.Camera)?.streamKey
    val cameraDetail = state.cameraDetail
    val selectedCameraItem = state.cameraNavItems.firstOrNull { it.streamKey == selectedName }

    val (heroTitle, heroSubtitle) = when {
        cameraDetail == null -> (selectedCameraItem?.title ?: stringResource(R.string.camera_pending)) to
                (selectedCameraItem?.subtitle ?: stringResource(R.string.camera_pending_description))
        !cameraDetail.isStreaming -> stringResource(R.string.preview_state_stream_stopped) to
                stringResource(R.string.preview_state_stream_stopped_body)
        !cameraDetail.previewSupported -> stringResource(R.string.preview_not_supported) to
                stringResource(R.string.preview_not_supported_body)
        !cameraDetail.isPreviewEnabled -> stringResource(R.string.preview_state_disabled) to
                stringResource(R.string.preview_state_disabled_body)
        state.previewBitmap == null -> stringResource(R.string.preview_state_waiting) to
                stringResource(R.string.preview_state_waiting_body)
        else -> cameraDetail.title to cameraDetail.subtitle
    }
    val previewStatus = when {
        cameraDetail == null -> selectedCameraItem?.status ?: CameraUiStatus.Discovered
        cameraDetail.isStreaming -> CameraUiStatus.Streaming
        else -> cameraDetail.status
    }
    val toolbarTitle = if (state.currentDestination == Destination.Home) {
        stringResource(R.string.home)
    } else {
        cameraDetail?.takeIf { it.streamKey == selectedName }?.title
            ?: selectedCameraItem?.title
            ?: stringResource(R.string.camera_generic)
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.padding(end = 24.dp),
                drawerContainerColor = MaterialTheme.colorScheme.surface
            ) {
                DrawerPanel(
                    state = state,
                    onHomeSelected = {
                        scope.launch {
                            drawerState.close()
                            callbacks.onSelectHome()
                        }
                    },
                    onCameraSelected = { streamKey ->
                        scope.launch {
                            drawerState.close()
                            callbacks.onSelectCamera(streamKey)
                        }
                    },
                    onSettingsSelected = {
                        scope.launch {
                            drawerState.close()
                            callbacks.onOpenSettings()
                        }
                    },
                    onAboutSelected = {
                        scope.launch {
                            drawerState.close()
                            callbacks.onOpenAbout()
                        }
                    }
                )
            }
        }
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                        navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                        actionIconContentColor = MaterialTheme.colorScheme.onSurface
                    ),
                    navigationIcon = {
                        IconButton(onClick = {
                            callbacks.onOpenDrawer()
                            scope.launch { drawerState.open() }
                        }) {
                            Icon(Icons.Rounded.Menu, contentDescription = stringResource(R.string.open_cameras))
                        }
                    },
                    title = {
                        Text(
                            text = toolbarTitle,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    actions = {
                        IconButton(onClick = callbacks.onRefresh) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.refresh))
                        }
                    }
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when (state.currentDestination) {
                        Destination.Home -> HomeOverviewScreen(
                            state = state,
                            callbacks = callbacks,
                            modifier = Modifier.fillMaxSize()
                        )

                        is Destination.Camera -> CameraDetailScreen(
                            selectedName = selectedName,
                            state = state,
                            callbacks = callbacks,
                            modifier = Modifier.fillMaxSize(),
                            previewContent = {
                                PreviewHeroCard(
                                    bitmap = state.previewBitmap,
                                    cardTitle = cameraDetail?.title ?: selectedCameraItem?.title.orEmpty(),
                                    cardSubtitle = cameraDetail?.subtitle ?: selectedCameraItem?.subtitle.orEmpty(),
                                    heroTitle = heroTitle,
                                    heroSubtitle = heroSubtitle,
                                    status = previewStatus,
                                    previewEnabled = state.cameraDetail?.isPreviewEnabled == true,
                                    showPreviewControl = state.cameraDetail?.previewSupported == true,
                                    onTogglePreview = {
                                        state.cameraDetail?.let { callbacks.onTogglePreview(!it.isPreviewEnabled) }
                                    }
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerPanel(
    state: MainUiState,
    onHomeSelected: () -> Unit,
    onCameraSelected: (String) -> Unit,
    onSettingsSelected: () -> Unit,
    onAboutSelected: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        NavigationDrawerItem(
            label = { Text(stringResource(R.string.home)) },
            selected = state.currentDestination == Destination.Home,
            onClick = onHomeSelected,
            icon = { Icon(Icons.Rounded.Dashboard, contentDescription = null) }
        )

        Text(
            stringResource(R.string.connected_cameras_section),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 6.dp, start = 6.dp)
        )

        if (state.cameraNavItems.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Text(
                    stringResource(R.string.no_uvc_cameras_detected),
                    modifier = Modifier.padding(18.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(state.cameraNavItems, key = { it.streamKey }) { item ->
                    DrawerCameraItem(
                        item = item,
                        selected = state.currentDestination == Destination.Camera(item.streamKey),
                        onClick = { onCameraSelected(item.streamKey) }
                    )
                }
            }
        }

        HorizontalDivider()

        NavigationDrawerItem(
            label = { Text(stringResource(R.string.settings)) },
            selected = false,
            onClick = onSettingsSelected,
            icon = { Icon(Icons.Rounded.Settings, contentDescription = null) }
        )

        NavigationDrawerItem(
            label = { Text(stringResource(R.string.about)) },
            selected = false,
            onClick = onAboutSelected,
            icon = { Icon(Icons.Rounded.Info, contentDescription = null) }
        )
    }
}
