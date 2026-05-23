# Android Camera

Android Camera is an Android app for streaming USB UVC cameras and, when enabled, built-in Camera2 cameras over HTTP.

The app focuses on practical camera control: select a camera, choose a supported resolution and frame rate, start streaming, and open the exposed HTTP endpoint from another device on the same network.

## Features

- USB UVC camera streaming through the native `libusb` + `libuvc` stack.
- Built-in Camera2 camera streaming through hardware video encoders.
- UVC streams are exposed as MJPEG.
- Built-in camera streams are exposed as MPEG-TS using HEVC, AV1, or H.264, with HEVC preferred when supported.
- Per-camera controls for supported resolution, FPS, codec, focus, exposure, white balance, zoom, and torch.
- Built-in camera settings are persisted per camera only when starting or stopping that camera stream.
- Built-in cameras can be filtered from the app by default, which avoids initializing them unless the filter is disabled.
- Custom HTTP port configuration from the home screen.
- Meta Quest compatible for DIY eye-tracking camera experiments, currently tested only on Quest 3.
- Material 3 Compose UI with localized strings for English, Simplified Chinese, Japanese, and Korean.
- In-app open source notices for bundled native components and Gradle dependencies.

## Requirements

- Android 6.0 or newer, API 23+.
- Android device with USB OTG support for UVC cameras.
- UVC-compliant USB camera for USB streaming.
- Camera permission for built-in camera streaming.
- Network access between the Android device and the client opening the stream.

## Build

```bash
git clone https://github.com/FreeTracker/AndroidUVC.git
cd AndroidUVC
./gradlew :app:assembleDebug
```

The app uses CMake for the native UVC stack. Android Studio with the Android SDK, NDK, and CMake installed is recommended.

Release signing is optional and configured through environment variables:

```bash
KEYSTORE_FILE=/path/to/keystore.jks
KEY_STORE_PASSWORD=...
ALIAS=...
KEY_PASSWORD=...
```

## Usage

1. Install and open the app.
2. Grant runtime permissions and USB permission when prompted.
3. Connect a UVC camera, or disable the built-in camera filter if you want to expose internal cameras.
4. Select a camera from the drawer.
5. Choose resolution, FPS, and available controls.
6. Start the stream.
7. Open the network endpoint shown on the home screen from a browser or compatible client on the same network.

Built-in cameras are intentionally limited to one active built-in stream at a time. If one built-in camera is already streaming, stop it before starting another built-in camera.

## HTTP Endpoints

Assuming the device is reachable at `http://<device-ip>:<port>`:

- `/` shows the HTTP landing page.
- `/uvc` lists USB UVC cameras.
- `/uvc/camera/{id}` shows a simple preview page for a UVC camera.
- `/uvc/camera/{id}.mjpg` serves a UVC MJPEG stream.
- `/builtin` lists exposed built-in cameras.
- `/builtin/{cameraKey}.ts` serves a built-in camera MPEG-TS stream.

Example:

```text
http://192.168.1.20:8080/uvc/camera/0.mjpg
http://192.168.1.20:8080/builtin/camera0.ts
```

## Architecture

- Native layer: `libusb` and `libuvc` capture USB camera frames.
- Service layer: `UvcStreamingService` owns camera lifecycle, stream state, HTTP server, statistics, and built-in Camera2 sessions.
- Encoding layer: built-in cameras use Android hardware codecs and MPEG-TS muxing.
- HTTP layer: `NanoHTTPD` serves the landing pages and stream endpoints.
- UI layer: Jetpack Compose screens for permissions, home status, camera details, controls, and notices.

## Notes

- UVC streaming depends on the frame formats reported by the connected USB camera.
- Built-in camera resolution and FPS options come from Camera2 stream configuration and high-speed video capabilities.
- Some Android devices expose unusual FPS ranges, so the app uses the actual supported values instead of inventing common frame rates.
- Local preview is only available where the current camera source and profile support it.
- Meta Quest support is intended for DIY eye-tracking setups using compatible UVC camera hardware; it is not an official Meta feature or certification. Quest compatibility has currently been tested only on Quest 3.
- If you run into usage issues or security bugs on Pico or Quest devices, please open an issue with the device model, Android/system version, camera hardware, and reproduction steps.

## License

This project is licensed under GPL-3.0-or-later.

Bundled third-party components, including `libusb` and `libuvc`, remain under their respective original licenses. See `LICENSE` and the in-app open source notices for details.
