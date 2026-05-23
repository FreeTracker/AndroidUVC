package net.d7z.net.oss.uvc

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import net.d7z.net.oss.uvc.ui.model.StartGateUiState
import net.d7z.net.oss.uvc.ui.screen.StartGateScreen
import net.d7z.net.oss.uvc.ui.theme.CameraComposeTheme

class StartActivity : AppCompatActivity() {

    private val REQUEST_CODE_PERMISSIONS = 1001
    private val ACTION_USB_PERMISSION = "net.d7z.net.oss.uvc.USB_PERMISSION"
    private var isRequestingUsb = false
    private var shouldShowUsbPermissionDialog = false
    private var uiState by mutableStateOf(StartGateUiState())

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                isRequestingUsb = false
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.d("StartActivity", "USB Permission result: $granted")
                refreshUiState()
                checkAllAndNavigate()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 1. 立即检查：如果权限都 OK，直接静默跳转，不加载 UI
        if (allPermissionsGranted() && isIgnoringBatteryOptimizations() && allUsbPermissionsGranted()) {
            startMainActivity()
            return
        }

        refreshUiState()
        setContent {
            CameraComposeTheme {
                StartGateScreen(
                    state = uiState,
                    onContinue = {
                        if (!allPermissionsGranted()) {
                            requestRuntimePermissions()
                        } else if (!isIgnoringBatteryOptimizations()) {
                            requestIgnoreBatteryOptimizations()
                        } else {
                            showUsbPermissionDialog()
                        }
                    },
                    onDismissUsbPermissionDialog = {
                        shouldShowUsbPermissionDialog = false
                        refreshUiState()
                    },
                    onConfirmUsbPermissionDialog = {
                        shouldShowUsbPermissionDialog = false
                        refreshUiState()
                        requestUsbPermissions()
                    }
                )
            }
        }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onResume() {
        super.onResume()
        refreshUiState()
        checkAllAndNavigate()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(usbReceiver)
        } catch (e: Exception) {
        }
    }

    private fun allPermissionsGranted(): Boolean {
        return getRequiredRuntimePermissions().all {
            // Some permissions might be platform-specific and return denied on others
            if (it == "horizonos.permission.USB_CAMERA" && !isQuestDevice()) return@all true
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isQuestDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER
        val model = Build.MODEL
        return manufacturer.contains("Oculus", ignoreCase = true) ||
                manufacturer.contains("Meta", ignoreCase = true) ||
                model.contains("Quest", ignoreCase = true)
    }

    private fun allUsbPermissionsGranted(): Boolean {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val uvcDevices = getUvcDevices()
        if (uvcDevices.isEmpty()) return true
        return uvcDevices.all { usbManager.hasPermission(it) }
    }

    private fun getRequiredRuntimePermissions(): Array<String> {
        val permissions = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

        if (isQuestDevice()) {
            permissions.add("horizonos.permission.USB_CAMERA")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun requestRuntimePermissions() {
        ActivityCompat.requestPermissions(this, getRequiredRuntimePermissions(), REQUEST_CODE_PERMISSIONS)
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (isIgnoringBatteryOptimizations()) {
            checkAllAndNavigate()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            checkAllAndNavigate()
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Log.w("StartActivity", "Battery optimization request failed, opening settings.", e)
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun requestUsbPermissions() {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val uvcDevices = getUvcDevices()
        val firstUnauthorized = uvcDevices.find { !usbManager.hasPermission(it) }

        if (firstUnauthorized != null) {
            if (isRequestingUsb) return
            isRequestingUsb = true
            refreshUiState()

            val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
            val flags =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)

            val permissionIntent = PendingIntent.getBroadcast(this, firstUnauthorized.deviceId, intent, flags)
            Log.d("StartActivity", "Requesting USB permission for: ${firstUnauthorized.deviceName}")
            usbManager.requestPermission(firstUnauthorized, permissionIntent)
        } else {
            // 没有待授权的 USB 设备，直接尝试跳转
            refreshUiState()
            checkAllAndNavigate()
        }
    }

    private fun getUvcDevices(): List<UsbDevice> {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.deviceList.values.filter { device ->
            (0 until device.interfaceCount).any { i ->
                val intf = device.getInterface(i)
                intf.interfaceClass == 14 // VIDEO
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            refreshUiState()
            if (allPermissionsGranted()) {
                if (!isIgnoringBatteryOptimizations()) {
                    requestIgnoreBatteryOptimizations()
                } else if (allUsbPermissionsGranted()) {
                    startMainActivity()
                } else {
                    showUsbPermissionDialog()
                }
            }
        }
    }

    private fun checkAllAndNavigate() {
        refreshUiState()
        if (allPermissionsGranted() && isIgnoringBatteryOptimizations() && allUsbPermissionsGranted()) {
            startMainActivity()
        }
    }

    private fun refreshUiState() {
        uiState = StartGateUiState(
            runtimePermissionsGranted = allPermissionsGranted(),
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(),
            usbPermissionsGranted = allUsbPermissionsGranted(),
            requestingUsb = isRequestingUsb,
            showUsbPermissionDialog = shouldShowUsbPermissionDialog
        )
    }

    private fun showUsbPermissionDialog() {
        if (allUsbPermissionsGranted()) {
            checkAllAndNavigate()
            return
        }
        shouldShowUsbPermissionDialog = true
        refreshUiState()
    }

    private fun startMainActivity() {
        Log.d("StartActivity", "Navigating to MainActivity")
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
