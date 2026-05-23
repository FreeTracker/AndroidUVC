package net.d7z.net.oss.uvc

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import net.d7z.net.oss.uvc.ui.theme.CameraComposeTheme

class SettingsActivity : AppCompatActivity() {
    private var service: UvcStreamingService? = null
    private var isBound = false
    private var uiState by mutableStateOf(SettingsUiState())

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as UvcStreamingService.LocalBinder).getService()
            isBound = true
            applySettingsToService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uiState = readSettings()
        setContent {
            CameraComposeTheme {
                SettingsScreen(
                    state = uiState,
                    onBack = ::finish,
                    onHttpPortChanged = { uiState = uiState.copy(httpPortText = it.filter(Char::isDigit).take(5)) },
                    onRtspPortChanged = { uiState = uiState.copy(rtspPortText = it.filter(Char::isDigit).take(5)) },
                    onApplyPorts = ::applyPorts,
                    onFilterBuiltInChanged = ::setFilterBuiltInCameras,
                    onAllowCustomChanged = ::setAllowBuiltInCustomProfiles
                )
            }
        }
        val intent = Intent(this, UvcStreamingService::class.java)
        startService(intent)
        bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        if (isBound) unbindService(serviceConnection)
        super.onDestroy()
    }

    private fun readSettings(): SettingsUiState {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return SettingsUiState(
            httpPortText = prefs.getInt("http_port", 8080).toString(),
            rtspPortText = prefs.getInt("rtsp_port", UvcStreamingService.RTSP_PORT).toString(),
            filterBuiltInCameras = prefs.getBoolean("filter_builtin_cameras", true),
            allowBuiltInCustomProfiles = prefs.getBoolean("allow_builtin_custom_profiles", false)
        )
    }

    private fun applyPorts() {
        val httpPort = uiState.httpPortText.toIntOrNull()
        val rtspPort = uiState.rtspPortText.toIntOrNull()
        if (httpPort == null || rtspPort == null || httpPort !in 1..65535 || rtspPort !in 1..65535) {
            Toast.makeText(this, R.string.invalid_port, Toast.LENGTH_SHORT).show()
            return
        }
        if (httpPort == rtspPort) {
            Toast.makeText(this, R.string.ports_must_be_unique, Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putInt("http_port", httpPort)
            putInt("rtsp_port", rtspPort)
        }
        service?.updateHttpPort(httpPort)
        service?.updateRtspPort(rtspPort)
        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
    }

    private fun setFilterBuiltInCameras(enabled: Boolean) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putBoolean("filter_builtin_cameras", enabled)
        }
        uiState = uiState.copy(filterBuiltInCameras = enabled)
        service?.setFilterBuiltInCameras(enabled)
    }

    private fun setAllowBuiltInCustomProfiles(enabled: Boolean) {
        if (uiState.filterBuiltInCameras) return
        val activeBuiltIn = service?.builtInSessions?.values?.any { it.isStreaming } == true
        if (!enabled && activeBuiltIn) {
            Toast.makeText(this, R.string.stop_stream_before_changing_settings, Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putBoolean("allow_builtin_custom_profiles", enabled)
        }
        service?.allowBuiltInCustomProfiles = enabled
        if (!enabled) {
            service?.builtInSessions?.values?.forEach { session ->
                if (!session.isStreaming) service?.resetBuiltInResolutionAndFps(session.key)
            }
        }
        uiState = uiState.copy(allowBuiltInCustomProfiles = enabled)
    }

    private fun applySettingsToService() {
        val settings = readSettings()
        service?.updateHttpPort(settings.httpPortText.toIntOrNull() ?: 8080)
        service?.updateRtspPort(settings.rtspPortText.toIntOrNull() ?: UvcStreamingService.RTSP_PORT)
        service?.setFilterBuiltInCameras(settings.filterBuiltInCameras)
        service?.allowBuiltInCustomProfiles = settings.allowBuiltInCustomProfiles
    }

    companion object {
        private const val PREFS_NAME = "uvc_prefs"
    }
}

private data class SettingsUiState(
    val httpPortText: String = "8080",
    val rtspPortText: String = "8554",
    val filterBuiltInCameras: Boolean = true,
    val allowBuiltInCustomProfiles: Boolean = false
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    state: SettingsUiState,
    onBack: () -> Unit,
    onHttpPortChanged: (String) -> Unit,
    onRtspPortChanged: (String) -> Unit,
    onApplyPorts: () -> Unit,
    onFilterBuiltInChanged: (Boolean) -> Unit,
    onAllowCustomChanged: (Boolean) -> Unit
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                    }
                },
                title = { Text(text = androidx.compose.ui.res.stringResource(R.string.settings)) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ListItem(
                        headlineContent = { Text(androidx.compose.ui.res.stringResource(R.string.network_endpoint)) },
                        supportingContent = {
                            Text(androidx.compose.ui.res.stringResource(R.string.network_endpoint_description))
                        },
                        leadingContent = { Icon(Icons.Rounded.Lan, contentDescription = null) }
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = state.httpPortText,
                            onValueChange = onHttpPortChanged,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text(androidx.compose.ui.res.stringResource(R.string.http_port)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                        OutlinedTextField(
                            value = state.rtspPortText,
                            onValueChange = onRtspPortChanged,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text(androidx.compose.ui.res.stringResource(R.string.rtsp_port)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                        )
                    }
                    FilledTonalButton(onClick = onApplyPorts, modifier = Modifier.fillMaxWidth()) {
                        Text(androidx.compose.ui.res.stringResource(R.string.apply))
                    }
                }
            }

            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    ListItem(
                        headlineContent = { Text(androidx.compose.ui.res.stringResource(R.string.filter_builtin_cameras)) },
                        supportingContent = {
                            Text(androidx.compose.ui.res.stringResource(R.string.filter_builtin_cameras_description))
                        },
                        leadingContent = { Icon(Icons.Rounded.PhotoCamera, contentDescription = null) },
                        trailingContent = {
                            Switch(
                                checked = state.filterBuiltInCameras,
                                onCheckedChange = onFilterBuiltInChanged
                            )
                        }
                    )
                    ListItem(
                        headlineContent = { Text(androidx.compose.ui.res.stringResource(R.string.allow_builtin_custom_profiles)) },
                        supportingContent = {
                            Text(androidx.compose.ui.res.stringResource(R.string.allow_builtin_custom_profiles_description))
                        },
                        trailingContent = {
                            Switch(
                                checked = state.allowBuiltInCustomProfiles,
                                onCheckedChange = onAllowCustomChanged,
                                enabled = !state.filterBuiltInCameras
                            )
                        }
                    )
                }
            }
        }
    }
}
