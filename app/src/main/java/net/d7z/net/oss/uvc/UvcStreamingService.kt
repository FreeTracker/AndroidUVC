package net.d7z.net.oss.uvc

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import fi.iki.elonen.NanoHTTPD
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

class UvcStreamingService : Service() {
    private val logTag = "UVC_SERVICE"

    enum class SessionState {
        IDLE,
        STARTING,
        STREAMING,
        STOPPING,
        RELEASING
    }

    enum class BuiltInFacing {
        BACK,
        FRONT,
        UNKNOWN
    }

    enum class BuiltInVideoCodec(val label: String, val mimeType: String, val tsStreamType: Int) {
        HEVC("HEVC", MediaFormat.MIMETYPE_VIDEO_HEVC, 0x24),
        AV1("AV1", "video/av01", 0xD2),
        H264("H.264", MediaFormat.MIMETYPE_VIDEO_AVC, 0x1B)
    }

    enum class BuiltInEncodeMode(val label: String, val videoCodec: BuiltInVideoCodec?) {
        HIGH_SPEED_AUTO("High Speed Auto", null),
        HIGH_SPEED_HEVC("High Speed HEVC", BuiltInVideoCodec.HEVC),
        HIGH_SPEED_AV1("High Speed AV1", BuiltInVideoCodec.AV1),
        HIGH_SPEED_H264("High Speed H.264", BuiltInVideoCodec.H264)
    }

    data class BuiltInSettings(
        val width: Int,
        val height: Int,
        val fps: Int,
        val fpsRangeLower: Int = fps,
        val fpsRangeUpper: Int = fps,
        val encodeMode: BuiltInEncodeMode = BuiltInEncodeMode.HIGH_SPEED_AUTO,
        val focusDistance: Float = 0f,
        val exposureCompensation: Int = 0,
        val awbEnabled: Boolean = true,
        val zoomRatio: Float = 1f,
        val torchEnabled: Boolean = false
    )

    data class BuiltInCapabilities(
        val autofocusSupported: Boolean,
        val autoExposureSupported: Boolean,
        val awbSupported: Boolean,
        val torchSupported: Boolean,
        val exposureCompensationRange: IntRange,
        val maxFocusDistance: Float,
        val maxZoom: Float
    )

    data class BuiltInFpsOption(
        val range: Range<Int>
    ) {
        val fps: Int = range.upper
        val label: String = range.upper.toString()
    }

    data class BuiltInProfile(
        val mode: BuiltInEncodeMode,
        val size: Size,
        val fpsRange: Range<Int>,
        val constrainedHighSpeed: Boolean = false,
        val videoCodec: BuiltInVideoCodec? = mode.videoCodec
    ) {
        val fps: Int = fpsRange.upper
        val fpsLabel: String = fpsRange.upper.toString()
        val streamExtension: String = "ts"
        val streamMimeType: String = "video/mp2t"
    }

    private data class BuiltInEncoderSupport(
        val codec: BuiltInVideoCodec,
        val capabilities: MediaCodecInfo.CodecCapabilities
    )

    class FrameSnapshot(
        val id: Long,
        val bytes: ByteArray
    )

    class EncodedChunkSnapshot(
        val id: Long,
        val bytes: ByteArray,
        val isKeyFrame: Boolean
    )

    class EncodedAccessUnitSnapshot(
        val id: Long,
        val codec: BuiltInVideoCodec,
        val bytes: ByteArray,
        val ptsUs: Long,
        val isKeyFrame: Boolean,
        val width: Int,
        val height: Int
    )

    class VideoAccessUnit(
        val bytes: ByteArray,
        val isKeyFrame: Boolean
    )

    class UvcRawFrame(
        val bytes: ByteArray,
        val format: String,
        val width: Int,
        val height: Int,
        val ptsUs: Long
    )

    class MjpegFrameHub {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = Object()
        private var frameId = 0L
        private var jpegBytes = ByteArray(0)

        fun publish(bytes: ByteArray) {
            synchronized(lock) {
                jpegBytes = bytes
                frameId += 1
                lock.notifyAll()
            }
        }

        fun awaitNextFrame(lastSeenId: Long, timeoutMs: Long): FrameSnapshot? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            synchronized(lock) {
                while (frameId <= lastSeenId) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) return null
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
                return FrameSnapshot(frameId, jpegBytes)
            }
        }
    }

    inner class EncodedVideoHub {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = Object()
        private var chunkId = 0L
        private var accessUnitId = 0L
        private var parameterSetsAnnexB = ByteArray(0)
        private val chunks = ArrayDeque<EncodedChunkSnapshot>()
        private val accessUnits = ArrayDeque<EncodedAccessUnitSnapshot>()

        fun publishCodecConfig(codec: BuiltInVideoCodec, bytes: ByteArray) {
            synchronized(lock) {
                val parameterSets = extractParameterSetsAnnexB(codec, bytes) ?: return
                parameterSetsAnnexB = parameterSets
                lock.notifyAll()
            }
        }

        fun publishOutputFormat(codec: BuiltInVideoCodec, format: MediaFormat) {
            synchronized(lock) {
                val parameterSets = extractParameterSetsAnnexB(codec, format) ?: return
                parameterSetsAnnexB = parameterSets
                lock.notifyAll()
            }
        }

        fun prepareAccessUnit(codec: BuiltInVideoCodec, bytes: ByteArray, keyFrameHint: Boolean): VideoAccessUnit? {
            val sample = normalizeVideoAccessUnit(codec, bytes, keyFrameHint) ?: return null
            synchronized(lock) {
                val chunkBytes = if (sample.isKeyFrame && parameterSetsAnnexB.isNotEmpty() && !containsParameterSets(
                        codec,
                        sample.bytes
                    )
                ) {
                    parameterSetsAnnexB + sample.bytes
                } else {
                    sample.bytes
                }
                return VideoAccessUnit(chunkBytes, sample.isKeyFrame)
            }
        }

        fun publishMuxedChunk(bytes: ByteArray, isKeyFrame: Boolean) {
            if (bytes.isEmpty()) return
            synchronized(lock) {
                chunkId += 1
                chunks.addLast(EncodedChunkSnapshot(chunkId, bytes, isKeyFrame))
                while (chunks.size > 720) {
                    chunks.removeFirst()
                }
                lock.notifyAll()
            }
        }

        fun publishAccessUnit(
            codec: BuiltInVideoCodec,
            bytes: ByteArray,
            ptsUs: Long,
            isKeyFrame: Boolean,
            width: Int,
            height: Int
        ) {
            if (bytes.isEmpty() || codec == BuiltInVideoCodec.AV1) return
            synchronized(lock) {
                accessUnitId += 1
                accessUnits.addLast(
                    EncodedAccessUnitSnapshot(
                        accessUnitId,
                        codec,
                        bytes,
                        ptsUs,
                        isKeyFrame,
                        width,
                        height
                    )
                )
                while (accessUnits.size > RTP_HISTORY_MAX_FRAMES) {
                    accessUnits.removeFirst()
                }
                lock.notifyAll()
            }
        }

        fun initialChunkCursor(): Long = synchronized(lock) {
            chunks.lastOrNull { it.isKeyFrame }?.let { return@synchronized it.id - 1L }
            chunks.firstOrNull()?.let { return@synchronized it.id - 1L }
            -1L
        }

        fun initialAccessUnitCursor(): Long = synchronized(lock) {
            accessUnits.lastOrNull { it.isKeyFrame }?.let { return@synchronized it.id - 1L }
            accessUnits.lastOrNull()?.let { return@synchronized it.id - 1L }
            accessUnitId
        }

        fun parameterSets(): ByteArray = synchronized(lock) { parameterSetsAnnexB }

        fun reset() {
            synchronized(lock) {
                chunkId = 0L
                accessUnitId = 0L
                parameterSetsAnnexB = ByteArray(0)
                chunks.clear()
                accessUnits.clear()
                lock.notifyAll()
            }
        }

        fun awaitNextChunk(lastSeenId: Long, timeoutMs: Long): EncodedChunkSnapshot? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            synchronized(lock) {
                while (true) {
                    chunks.firstOrNull { it.id > lastSeenId }?.let { return it }
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) return null
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        }

        fun awaitNextAccessUnit(lastSeenId: Long, timeoutMs: Long): EncodedAccessUnitSnapshot? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            synchronized(lock) {
                while (true) {
                    accessUnits.firstOrNull { it.id > lastSeenId }?.let { return it }
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) return null
                    try {
                        lock.wait(remaining)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null
                    }
                }
            }
        }
    }

    inner class MpegTsMuxer(private val codec: BuiltInVideoCodec) {
        private val continuityCounters = HashMap<Int, Int>()
        private var firstPtsUs = Long.MIN_VALUE
        private var wroteTables = false

        fun mux(sample: ByteArray, ptsUs: Long, isKeyFrame: Boolean): ByteArray {
            if (sample.isEmpty()) return ByteArray(0)
            if (firstPtsUs == Long.MIN_VALUE) firstPtsUs = ptsUs
            val normalizedPtsUs = max(0L, ptsUs - firstPtsUs)
            val pts90k = normalizedPtsUs * 90_000L / 1_000_000L
            val output = ByteArrayOutputStream(sample.size + 1024)
            if (!wroteTables || isKeyFrame) {
                output.write(buildPsiPacket(PAT_PID, buildPatSection()))
                output.write(buildPsiPacket(PMT_PID, buildPmtSection()))
                wroteTables = true
            }
            writePesPackets(output, sample, pts90k)
            return output.toByteArray()
        }

        private fun buildPatSection(): ByteArray {
            val payload = ByteArrayOutputStream(32)
            writeUInt16(payload, 0x0001)
            payload.write(0xC1)
            payload.write(0x00)
            payload.write(0x00)
            writeUInt16(payload, 0x0001)
            writeUInt16(payload, 0xE000 or PMT_PID)
            return buildPsiSection(0x00, payload.toByteArray())
        }

        private fun buildPmtSection(): ByteArray {
            val payload = ByteArrayOutputStream(32)
            writeUInt16(payload, 0x0001)
            payload.write(0xC1)
            payload.write(0x00)
            payload.write(0x00)
            writeUInt16(payload, 0xE000 or VIDEO_PID)
            writeUInt16(payload, 0xF000)
            payload.write(codec.tsStreamType)
            writeUInt16(payload, 0xE000 or VIDEO_PID)
            writeUInt16(payload, 0xF000)
            return buildPsiSection(0x02, payload.toByteArray())
        }

        private fun buildPsiSection(tableId: Int, payload: ByteArray): ByteArray {
            val sectionLength = payload.size + 4
            val section = ByteArrayOutputStream(payload.size + 8)
            section.write(tableId)
            writeUInt16(section, 0xB000 or sectionLength)
            section.write(payload)
            writeUInt32(section, mpegTsCrc32(section.toByteArray()))
            return section.toByteArray()
        }

        private fun buildPsiPacket(pid: Int, section: ByteArray): ByteArray {
            val packet = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
            packet[0] = 0x47
            packet[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = (pid and 0xFF).toByte()
            packet[3] = (0x10 or nextContinuityCounter(pid)).toByte()
            packet[4] = 0x00
            System.arraycopy(section, 0, packet, 5, min(section.size, TS_PACKET_SIZE - 5))
            return packet
        }

        private fun writePesPackets(output: ByteArrayOutputStream, accessUnit: ByteArray, pts90k: Long) {
            val pesHeader = buildPesHeader(pts90k)
            val payload = ByteArray(pesHeader.size + accessUnit.size)
            System.arraycopy(pesHeader, 0, payload, 0, pesHeader.size)
            System.arraycopy(accessUnit, 0, payload, pesHeader.size, accessUnit.size)

            var offset = 0
            var firstPacket = true
            while (offset < payload.size) {
                val payloadCapacity = min(184, payload.size - offset)
                val stuffing = 184 - payloadCapacity
                val packet = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
                packet[0] = 0x47
                packet[1] = (((if (firstPacket) 0x40 else 0x00) or ((VIDEO_PID ushr 8) and 0x1F))).toByte()
                packet[2] = (VIDEO_PID and 0xFF).toByte()
                packet[3] = (((if (stuffing > 0) 0x30 else 0x10) or nextContinuityCounter(VIDEO_PID))).toByte()

                var cursor = 4
                if (stuffing > 0) {
                    packet[cursor] = (stuffing - 1).toByte()
                    cursor += 1
                    if (stuffing > 1) {
                        packet[cursor] = 0x00
                        cursor += 1
                        repeat(stuffing - 2) { packet[cursor + it] = 0xFF.toByte() }
                        cursor += stuffing - 2
                    }
                }

                System.arraycopy(payload, offset, packet, cursor, payloadCapacity)
                output.write(packet)
                offset += payloadCapacity
                firstPacket = false
            }
        }

        private fun buildPesHeader(pts90k: Long): ByteArray {
            val output = ByteArrayOutputStream(32)
            output.write(byteArrayOf(0x00, 0x00, 0x01))
            output.write(0xE0)
            writeUInt16(output, 0x0000)
            output.write(0x80)
            output.write(0x80)
            output.write(0x05)
            writePts(output, pts90k)
            return output.toByteArray()
        }

        private fun writePts(output: ByteArrayOutputStream, pts90k: Long) {
            val pts = pts90k and 0x1FFFFFFFFL
            output.write((((pts ushr 29) and 0x0E) or 0x21).toInt())
            output.write((pts ushr 22).toInt() and 0xFF)
            output.write((((pts ushr 14) and 0xFE) or 0x01).toInt())
            output.write((pts ushr 7).toInt() and 0xFF)
            output.write((((pts shl 1) and 0xFE) or 0x01).toInt())
        }

        private fun nextContinuityCounter(pid: Int): Int {
            val value = continuityCounters[pid] ?: 0
            continuityCounters[pid] = (value + 1) and 0x0F
            return value
        }

        private fun mpegTsCrc32(bytes: ByteArray): Int {
            var crc = -0x1
            bytes.forEach { byte ->
                crc = crc xor ((byte.toInt() and 0xFF) shl 24)
                repeat(8) {
                    crc = if (crc and Int.MIN_VALUE != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
                }
            }
            return crc
        }
    }

    inner class CameraSession(
        val index: Int,
        val fd: Int,
        val device: UsbDevice,
        val connection: UsbDeviceConnection
    ) {
        val buffer: ByteBuffer = ByteBuffer.allocateDirect(FRAME_BUFFER_SIZE_BYTES)
        val frameHub = MjpegFrameHub()
        val encodedVideoHub = EncodedVideoHub()
        val rawFrameQueue = ArrayBlockingQueue<UvcRawFrame>(1)
        val frameCount = AtomicLong(0)
        val stateLock = Any()

        @Volatile
        var state: SessionState = SessionState.IDLE
        var supportedFormats: String = ""
        var streamFormat: String = "MJPG"
        var actualEncoding: String = "Idle"
        var actualVideoCodec: BuiltInVideoCodec? = null
        var rawEncoder: UvcRawEncoder? = null
        var selectedResPos: Int = 0
        var selectedFpsPos: Int = 0
        var isPreviewEnabled: Boolean = false
        val attachedAtMs: Long = SystemClock.elapsedRealtime()

        val isStreaming: Boolean
            get() = state == SessionState.STREAMING
    }

    inner class UvcRawEncoder(
        private val session: CameraSession,
        private val width: Int,
        private val height: Int,
        private val fps: Int,
        private val codec: BuiltInVideoCodec
    ) {
        @Volatile
        private var running = false
        private var mediaCodec: MediaCodec? = null
        private var worker: Thread? = null

        fun start(): Boolean {
            return try {
                val encoder = MediaCodec.createEncoderByType(codec.mimeType)
                val colorFormat = selectYuvColorFormat(codec) ?: return false
                val format = MediaFormat.createVideoFormat(codec.mimeType, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, recommendedUvcVideoBitRate(width, height, fps, codec))
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                mediaCodec = encoder
                running = true
                worker = Thread({ encodeLoop(encoder, colorFormat) }, "uvc-encoder-${session.index}").apply { start() }
                true
            } catch (e: Exception) {
                log("Cam ${session.index} encoder setup failed: ${e.message}")
                stop()
                false
            }
        }

        fun stop() {
            running = false
            worker?.interrupt()
            runCatching { mediaCodec?.stop() }
            runCatching { mediaCodec?.release() }
            mediaCodec = null
            worker = null
            session.rawFrameQueue.clear()
        }

        private fun encodeLoop(encoder: MediaCodec, colorFormat: Int) {
            val bufferInfo = MediaCodec.BufferInfo()
            while (running) {
                try {
                    val frame = session.rawFrameQueue.take()
                    val inputIndex = encoder.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = encoder.getInputBuffer(inputIndex)
                        input?.clear()
                        input?.put(convertRawFrameToEncoderYuv(frame, colorFormat))
                        encoder.queueInputBuffer(inputIndex, 0, input?.position() ?: 0, frame.ptsUs, 0)
                    }
                    drainEncoder(encoder, bufferInfo)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (e: Exception) {
                    if (running) log("Cam ${session.index} encoder failed: ${e.message}")
                }
            }
            runCatching { drainEncoder(encoder, bufferInfo) }
        }

        private fun drainEncoder(encoder: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
            while (true) {
                val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    session.encodedVideoHub.publishOutputFormat(codec, encoder.outputFormat)
                    continue
                }
                if (outputIndex < 0) continue
                try {
                    val output = encoder.getOutputBuffer(outputIndex)
                    if (output != null && bufferInfo.size > 0) {
                        output.position(bufferInfo.offset)
                        output.limit(bufferInfo.offset + bufferInfo.size)
                        val bytes = ByteArray(bufferInfo.size)
                        output.get(bytes)
                        val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKeyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (isConfig) {
                            session.encodedVideoHub.publishCodecConfig(codec, bytes)
                        } else {
                            val accessUnit = session.encodedVideoHub.prepareAccessUnit(codec, bytes, isKeyFrame)
                            if (accessUnit != null) {
                                session.encodedVideoHub.publishAccessUnit(
                                    codec,
                                    accessUnit.bytes,
                                    bufferInfo.presentationTimeUs,
                                    accessUnit.isKeyFrame,
                                    width,
                                    height
                                )
                                session.frameCount.incrementAndGet()
                            }
                        }
                    }
                } finally {
                    encoder.releaseOutputBuffer(outputIndex, false)
                }
            }
        }
    }

    inner class BuiltInCameraSession(
        val key: String,
        val index: Int,
        val displayName: String,
        val cameraId: String,
        val facing: BuiltInFacing,
        val profiles: List<BuiltInProfile>,
        val capabilities: BuiltInCapabilities
    ) {
        val encodedVideoHub = EncodedVideoHub()
        val frameCount = AtomicLong(0)
        val stateLock = Any()

        @Volatile
        var state: SessionState = SessionState.IDLE

        @Volatile
        var settings: BuiltInSettings = defaultSettings(profiles)

        @Volatile
        var actualEncoding: String = "Idle"

        @Volatile
        var actualProfile: BuiltInProfile? = null

        @Volatile
        var actualOutputWidth: Int = 0

        @Volatile
        var actualOutputHeight: Int = 0

        @Volatile
        var actualOutputFps: Double = 0.0

        private var outputStatsFirstPtsUs = Long.MIN_VALUE
        private var outputStatsLastPtsUs = Long.MIN_VALUE
        private var outputStatsFrameCount = 0L
        private val outputStatsLock = Any()

        var selectedResPos: Int =
            supportedSizes().indexOfFirst { it.width == settings.width && it.height == settings.height }
                .coerceAtLeast(0)
        var selectedFpsPos: Int = supportedFpsOptions()
            .indexOfFirst { it.range.lower == settings.fpsRangeLower && it.range.upper == settings.fpsRangeUpper }
            .takeIf { it >= 0 }
            ?: supportedFpsOptions().indexOfFirst { it.fps == settings.fps }.coerceAtLeast(0)
        var cameraThread: HandlerThread? = null
        var cameraHandler: Handler? = null
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var videoCodec: MediaCodec? = null
        var codecInputSurface: Surface? = null
        var highSpeedPreviewTexture: SurfaceTexture? = null
        var highSpeedPreviewSurface: Surface? = null
        var tsMuxer: MpegTsMuxer? = null
        val isStreaming: Boolean
            get() = state == SessionState.STREAMING

        fun resetActualOutputStats(width: Int = 0, height: Int = 0) {
            synchronized(outputStatsLock) {
                actualOutputWidth = width
                actualOutputHeight = height
                actualOutputFps = 0.0
                outputStatsFirstPtsUs = Long.MIN_VALUE
                outputStatsLastPtsUs = Long.MIN_VALUE
                outputStatsFrameCount = 0L
            }
        }

        fun updateActualOutputStats(ptsUs: Long, width: Int, height: Int) {
            synchronized(outputStatsLock) {
                if (width > 0) actualOutputWidth = width
                if (height > 0) actualOutputHeight = height
                if (ptsUs < 0) return
                if (outputStatsFirstPtsUs == Long.MIN_VALUE || ptsUs < outputStatsFirstPtsUs) {
                    outputStatsFirstPtsUs = ptsUs
                    outputStatsLastPtsUs = ptsUs
                    outputStatsFrameCount = 1L
                    actualOutputFps = 0.0
                    return
                }
                if (ptsUs <= outputStatsLastPtsUs) return
                outputStatsLastPtsUs = ptsUs
                outputStatsFrameCount += 1
                val durationUs = outputStatsLastPtsUs - outputStatsFirstPtsUs
                if (durationUs > 0 && outputStatsFrameCount > 1) {
                    actualOutputFps = (outputStatsFrameCount - 1) * 1_000_000.0 / durationUs
                }
            }
        }

        fun availableModes(): List<BuiltInEncodeMode> = profiles.map { it.mode }.distinct()

        fun supportedSizes(): List<Size> = profiles
            .asSequence()
            .filter { it.mode == settings.encodeMode }
            .map { it.size }
            .distinctBy { sizeKey(it) }
            .sortedWith(compareBy<Size> { it.width.toLong() * it.height }.thenBy { it.width }.thenBy { it.height })
            .toList()

        fun supportedFpsOptions(): List<BuiltInFpsOption> =
            profiles
                .asSequence()
                .filter { it.mode == settings.encodeMode && it.size == Size(settings.width, settings.height) }
                .map { BuiltInFpsOption(it.fpsRange) }
                .distinctBy { "${it.range.lower}-${it.range.upper}" }
                .sortedWith(
                    compareByDescending<BuiltInFpsOption> { it.fps }
                        .thenBy { if (it.range.lower == it.range.upper) 0 else 1 }
                        .thenByDescending { it.range.lower }
                )
                .distinctBy { it.fps }
                .toList()

        fun selectedProfile(settingsOverride: BuiltInSettings = settings): BuiltInProfile? {
            val mode = settingsOverride.encodeMode
            return profiles.firstOrNull {
                it.mode == mode &&
                        it.size.width == settingsOverride.width &&
                        it.size.height == settingsOverride.height &&
                        it.fpsRange.lower == settingsOverride.fpsRangeLower &&
                        it.fpsRange.upper == settingsOverride.fpsRangeUpper
            }
        }

        fun selectedOrFallbackProfile(settingsOverride: BuiltInSettings = settings): BuiltInProfile? {
            val modeProfiles = profiles.filter { it.mode == settingsOverride.encodeMode }
            val exact = selectedProfile(settingsOverride)
            if (exact != null) return exact
            val sizeMatch = modeProfiles.filter {
                it.size.width == settingsOverride.width && it.size.height == settingsOverride.height
            }
            return sizeMatch.firstOrNull { it.fpsRange.upper == settingsOverride.fps }
                ?: sizeMatch.firstOrNull()
                ?: modeProfiles.firstOrNull()
        }

    }

    val sessionsByIndex = ConcurrentHashMap<Int, CameraSession>()
    val sessionsByFd = ConcurrentHashMap<Int, CameraSession>()
    val builtInSessions = ConcurrentHashMap<String, BuiltInCameraSession>()

    @Volatile
    var allowBuiltInCustomProfiles: Boolean = false
    private var server: CameraHttpServer? = null
    private var rtspServer: RtspServer? = null

    @Volatile
    var rtspPort: Int = RTSP_PORT
        private set
    val totalSentBytes = AtomicLong(0)
    private val initializingDevices = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var isForeground = false

    @Volatile
    private var filterBuiltInCameras = true
    private val indexLock = Any()
    private val reservedIndices = mutableSetOf<Int>()

    private val serviceHandler = Handler(Looper.getMainLooper())
    private var lastSentBytes: Long = 0
    private var lastCheckTime = System.currentTimeMillis()
    private val lastServiceFrameCounts = mutableMapOf<String, Long>()

    var onUvcFrameUpdateListener: ((fd: Int, jpegBytes: ByteArray) -> Unit)? = null
    var onSessionCreatedListener: ((CameraSession) -> Unit)? = null
    var onSessionsChangedListener: (() -> Unit)? = null
    var onLogMessage: ((String) -> Unit)? = null

    companion object {
        const val FRAME_BUFFER_SIZE_BYTES = 16 * 1024 * 1024
        private const val DEVICE_SETTLE_MS = 800L
        private const val FIRST_FRAME_TIMEOUT_MS = 1500L
        private const val MAX_START_ATTEMPTS = 3
        private const val MIN_BUILT_IN_WIDTH = 640
        private const val MIN_BUILT_IN_HEIGHT = 360
        private const val DEFAULT_BUILT_IN_WIDTH = 640
        private const val DEFAULT_BUILT_IN_HEIGHT = 480
        private const val PREFS_NAME = "uvc_prefs"
        private const val BUILT_IN_SETTINGS_PREFIX = "builtin_settings_"
        private const val BOUNDARY = "--boundary"
        const val RTSP_PORT = 8554
        private const val RTP_PAYLOAD_TYPE = 96
        private const val RTP_CLOCK_RATE = 90_000L
        private const val RTP_MTU_BYTES = 1200
        private const val RTP_HISTORY_MAX_FRAMES = 120
        private const val TS_PACKET_SIZE = 188
        private const val PAT_PID = 0x0000
        private const val PMT_PID = 0x1000
        private const val VIDEO_PID = 0x0100

        init {
            System.loadLibrary("native-lib")
        }
    }

    private val notificationUpdater = object : Runnable {
        override fun run() {
            if (isForeground) {
                updateStatsAndNotification()
                serviceHandler.postDelayed(this, 1000)
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): UvcStreamingService = this@UvcStreamingService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        attachServiceCallback()
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        filterBuiltInCameras = prefs.getBoolean("filter_builtin_cameras", true)
        allowBuiltInCustomProfiles = prefs.getBoolean("allow_builtin_custom_profiles", false)
        if (!filterBuiltInCameras) discoverBuiltInCameras()
        startHttpServer(prefs.getInt("http_port", 8080))
        startRtspServer(prefs.getInt("rtsp_port", RTSP_PORT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        sessionsByFd.keys.toList().forEach { releaseCamera(it) }
        builtInSessions.keys.toList().forEach { stopBuiltInCamera(it) }
        server?.stop()
        rtspServer?.stop()
        detachServiceCallback()
        serviceHandler.removeCallbacks(notificationUpdater)
        super.onDestroy()
    }

    private fun log(msg: String) {
        Log.i(logTag, msg)
        onLogMessage?.invoke(msg)
    }

    private fun startHttpServer(port: Int) {
        log("Starting HTTP server on port $port")
        server = CameraHttpServer(port)
        try {
            server?.start()
        } catch (e: Exception) {
            log("HTTP Server Error: ${e.message}")
        }
    }

    private fun startRtspServer(port: Int) {
        rtspPort = port
        log("Starting RTSP server on port $port")
        rtspServer = RtspServer(port).also { server ->
            try {
                server.start()
            } catch (e: Exception) {
                log("RTSP Server Error: ${e.message}")
            }
        }
    }

    fun updateRtspPort(port: Int) {
        if (rtspPort == port) return
        log("Restarting RTSP server on new port: $port")
        rtspServer?.stop()
        startRtspServer(port)
    }

    fun updateHttpPort(port: Int) {
        if (server?.listeningPort == port) return
        log("Restarting HTTP server on new port: $port")
        server?.stop()
        startHttpServer(port)
    }

    fun setFilterBuiltInCameras(enabled: Boolean) {
        if (filterBuiltInCameras == enabled) return
        filterBuiltInCameras = enabled
        if (enabled) {
            builtInSessions.keys.toList().forEach { stopBuiltInCamera(it) }
            builtInSessions.clear()
            log("Built-in cameras filtered")
        } else {
            discoverBuiltInCameras()
        }
        updateStatsAndNotificationAsync()
        onSessionsChangedListener?.invoke()
    }

    fun stopIfIdle() {
        sessionsByFd.values.filter { !isCameraActive(it.state) }.forEach { releaseCamera(it.fd) }
        builtInSessions.values.filter { !isCameraActive(it.state) }.forEach { stopBuiltInCamera(it.key) }
        if (sessionsByFd.isEmpty() && builtInSessions.values.none { isCameraActive(it.state) }) {
            stopAllAndExit()
        }
    }

    private fun stopAllAndExit() {
        sessionsByFd.keys.toList().forEach { releaseCamera(it) }
        builtInSessions.keys.toList().forEach { stopBuiltInCamera(it) }
        server?.stop()
        if (isForeground) {
            stopForegroundIfRunning()
            isForeground = false
        }
        stopSelf()
        sendBroadcast(Intent("net.d7z.net.oss.uvc.EXIT"))
    }

    var currentBandwidthMbps: Double = 0.0
        private set
    var currentAvgFps: Double = 0.0
        private set

    private fun updateStatsAndNotificationAsync() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateStatsAndNotification()
        } else {
            serviceHandler.post { updateStatsAndNotification() }
        }
    }

    private fun isCameraActive(state: SessionState): Boolean {
        return state == SessionState.STARTING || state == SessionState.STREAMING || state == SessionState.STOPPING
    }

    private fun updateStatsAndNotification() {
        val activeUvc = sessionsByFd.values.filter { isCameraActive(it.state) }
        val activeBuiltIn = builtInSessions.values.filter { isCameraActive(it.state) }
        val activeCount = activeUvc.size + activeBuiltIn.size

        if (activeCount == 0) {
            if (isForeground) {
                stopForegroundIfRunning()
                isForeground = false
                serviceHandler.removeCallbacks(notificationUpdater)
            }
            currentBandwidthMbps = 0.0
            currentAvgFps = 0.0
            return
        }

        val now = System.currentTimeMillis()
        val deltaSec = (now - lastCheckTime) / 1000.0
        val currentBytes = totalSentBytes.get()
        val diffBytes = currentBytes - lastSentBytes
        lastSentBytes = currentBytes
        lastCheckTime = now
        currentBandwidthMbps = if (deltaSec > 0) (diffBytes * 8.0 / 1_000_000.0 / deltaSec) else 0.0

        var fpsDiff = 0L
        activeUvc.forEach { session ->
            fpsDiff += frameDiff("uvc:${session.fd}", session.frameCount.get())
        }
        activeBuiltIn.forEach { session ->
            fpsDiff += frameDiff("builtin:${session.key}", session.frameCount.get())
        }
        currentAvgFps = if (activeCount > 0 && deltaSec > 0) (fpsDiff / deltaSec) / activeCount else 0.0

        val statusText = if (activeCount > 0) {
            String.format(
                Locale.US,
                "Streaming: %d | Avg FPS: %.1f | BW: %.2f Mbps",
                activeCount,
                currentAvgFps,
                currentBandwidthMbps
            )
        } else {
            "Android Camera: Idle"
        }

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "uvc_channel")
            .setContentTitle("Android Camera Active")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        try {
            if (!isForeground) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val hasUvcStream = sessionsByFd.values.any { it.isStreaming }
                    val hasBuiltInStream = builtInSessions.values.any { it.isStreaming }
                    var type = 0
                    if (hasUvcStream) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasBuiltInStream) {
                        type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    }
                    if (type == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    }
                    startForeground(1, notification, type)
                } else {
                    startForeground(1, notification)
                }
                isForeground = true
                serviceHandler.postDelayed(notificationUpdater, 1000)
            } else {
                getSystemService(NotificationManager::class.java).notify(1, notification)
            }
        } catch (e: Exception) {
            log("Foreground service error: ${e.message}")
        }
    }

    private fun frameDiff(key: String, current: Long): Long {
        val last = lastServiceFrameCounts[key] ?: current
        lastServiceFrameCounts[key] = current
        return current - last
    }

    private fun stopForegroundIfRunning() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(
                    NotificationChannel(
                        "uvc_channel",
                        "Camera Streaming",
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
        }
    }

    fun initCamera(device: UsbDevice, connection: UsbDeviceConnection) {
        if (!initializingDevices.add(device.deviceName)) {
            connection.close()
            return
        }
        log("USB device opening: ${describeUsbDevice(device)}")
        Thread {
            try {
                createSession(device, connection)
            } finally {
                initializingDevices.remove(device.deviceName)
            }
        }.start()
    }

    fun startStreaming(
        fd: Int,
        width: Int,
        height: Int,
        fps: Int,
        format: String = "MJPG",
        onComplete: (() -> Unit)? = null
    ) {
        Thread {
            val session = sessionsByFd[fd] ?: return@Thread
            val shouldStart = synchronized(session.stateLock) {
                if (session.state == SessionState.IDLE) {
                    session.state = SessionState.STARTING
                    true
                } else {
                    false
                }
            }
            if (!shouldStart) {
                onComplete?.invoke()
                return@Thread
            }

            onSessionsChangedListener?.invoke()
            updateStatsAndNotificationAsync()
            val (activeSession, started) = startStreamingWithRecovery(session, width, height, fps, format)
            synchronized(activeSession.stateLock) {
                if (activeSession.state == SessionState.STARTING) {
                    activeSession.state = if (started) SessionState.STREAMING else SessionState.IDLE
                }
            }
            if (activeSession !== session) {
                synchronized(session.stateLock) {
                    if (session.state == SessionState.STARTING) session.state = SessionState.IDLE
                }
            }
            updateStatsAndNotificationAsync()
            log(if (started) "Cam ${activeSession.index} streaming started." else "FAIL: Cam ${activeSession.index} failed to start streaming.")
            onSessionsChangedListener?.invoke()
            onComplete?.invoke()
        }.start()
    }

    private fun startStreamingWithRecovery(
        initialSession: CameraSession,
        width: Int,
        height: Int,
        fps: Int,
        format: String
    ): Pair<CameraSession, Boolean> {
        var activeSession = initialSession
        repeat(MAX_START_ATTEMPTS) { attempt ->
            waitForDeviceSettle(activeSession)
            log("Cam ${activeSession.index} start requested: $format ${width}x$height@$fps, attempt=${attempt + 1}/$MAX_START_ATTEMPTS")
            if (!prepareUvcTransport(activeSession, format, width, height, fps)) return activeSession to false
            val started = startUVC(activeSession.fd, activeSession.buffer, width, height, fps, format)
            val firstFrameReceived = if (format == "MJPG") {
                activeSession.frameHub.awaitNextFrame(-1, FIRST_FRAME_TIMEOUT_MS) != null
            } else {
                waitForEncodedUvcFrame(activeSession)
            }
            if (started && firstFrameReceived) {
                return activeSession to true
            }
            if (started) stopUVC(activeSession.fd)
            stopUvcTransport(activeSession)
            if (attempt == MAX_START_ATTEMPTS - 1) return activeSession to false
            activeSession = recoverSessionForStreaming(activeSession) ?: return activeSession to false
        }
        return activeSession to false
    }

    private fun prepareUvcTransport(
        session: CameraSession,
        format: String,
        width: Int,
        height: Int,
        fps: Int
    ): Boolean {
        stopUvcTransport(session)
        session.streamFormat = format
        if (format != "MJPG") session.isPreviewEnabled = false
        session.encodedVideoHub.reset()
        session.actualVideoCodec = null
        session.actualEncoding = when (format) {
            "H264" -> {
                session.actualVideoCodec = BuiltInVideoCodec.H264
                "USB Camera H.264 RTSP"
            }

            "HEVC" -> {
                session.actualVideoCodec = BuiltInVideoCodec.HEVC
                "USB Camera HEVC RTSP"
            }

            "YUYV", "NV12" -> {
                val codec = preferredUvcEncodeCodec(width, height, fps) ?: return false
                val encoder = UvcRawEncoder(session, width, height, fps, codec)
                if (!encoder.start()) return false
                session.rawEncoder = encoder
                session.actualVideoCodec = codec
                "USB Camera $format -> ${codec.label} RTSP"
            }

            else -> "MJPEG HTTP"
        }
        return true
    }

    private fun stopUvcTransport(session: CameraSession) {
        session.rawEncoder?.stop()
        session.rawEncoder = null
        session.rawFrameQueue.clear()
    }

    private fun waitForEncodedUvcFrame(session: CameraSession): Boolean {
        return session.encodedVideoHub.awaitNextAccessUnit(-1, FIRST_FRAME_TIMEOUT_MS) != null
    }

    private fun waitForDeviceSettle(session: CameraSession) {
        val remaining = session.attachedAtMs + DEVICE_SETTLE_MS - SystemClock.elapsedRealtime()
        if (remaining > 0) Thread.sleep(remaining)
    }

    fun stopStreaming(fd: Int, onComplete: (() -> Unit)? = null) {
        Thread {
            val session = sessionsByFd[fd] ?: return@Thread
            val didStop = synchronized(session.stateLock) {
                when (session.state) {
                    SessionState.STREAMING, SessionState.STARTING -> {
                        session.state = SessionState.STOPPING
                        true
                    }

                    else -> false
                }
            }
            if (!didStop) {
                onComplete?.invoke()
                return@Thread
            }
            onSessionsChangedListener?.invoke()
            val needsCleanup = synchronized(session.stateLock) {
                if (session.state == SessionState.STOPPING) {
                    stopUVC(fd)
                    stopUvcTransport(session)
                    session.state = SessionState.IDLE
                    true
                } else {
                    false
                }
            }
            if (needsCleanup) {
                updateStatsAndNotificationAsync()
                log("Cam ${session.index} stopped.")
            }
            onSessionsChangedListener?.invoke()
            onComplete?.invoke()
        }.start()
    }

    fun releaseCamera(fd: Int) {
        val session = sessionsByFd[fd] ?: return
        val shouldRelease = synchronized(session.stateLock) {
            if (session.state == SessionState.RELEASING) false else {
                session.state = SessionState.RELEASING
                true
            }
        }
        if (shouldRelease) releaseSession(session, releaseIndex = true, notify = true)
    }

    private fun createSession(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        fixedIndex: Int? = null,
        selectedResPos: Int = 0,
        selectedFpsPos: Int = 0
    ): CameraSession? {
        val fd = connection.fileDescriptor
        val formatStr = getDeviceSupportedFormats(fd)
        if (formatStr.isEmpty()) {
            connection.close()
            log("FAIL: Could not load formats for ${device.productName}.")
            return null
        }

        val index = fixedIndex ?: allocateCameraIndex()
        val session = CameraSession(index, fd, device, connection).apply {
            supportedFormats = formatStr
            this.selectedResPos = selectedResPos
            this.selectedFpsPos = selectedFpsPos
        }
        sessionsByFd[fd] = session
        sessionsByIndex[index] = session
        updateStatsAndNotificationAsync()
        log("USB Camera $index ready: ${device.productName}.")
        onSessionCreatedListener?.invoke(session)
        onSessionsChangedListener?.invoke()
        return session
    }

    private fun recoverSessionForStreaming(session: CameraSession): CameraSession? {
        log("Cam ${session.index} start failed, rebuilding native session for ${session.device.deviceName}")
        releaseSession(session, releaseIndex = false, notify = false)
        val reopenedConnection = (getSystemService(USB_SERVICE) as UsbManager).openDevice(session.device)
        if (reopenedConnection == null) {
            releaseCameraIndex(session.index)
            return null
        }
        val replacement = createSession(
            session.device,
            reopenedConnection,
            session.index,
            session.selectedResPos,
            session.selectedFpsPos
        )
        if (replacement == null) {
            releaseCameraIndex(session.index)
            return null
        }
        synchronized(replacement.stateLock) { replacement.state = SessionState.STARTING }
        return replacement
    }

    private fun releaseSession(session: CameraSession, releaseIndex: Boolean, notify: Boolean) {
        log("Cam ${session.index} releasing: state=${session.state}, fd=${session.fd}, device=${session.device.deviceName}")
        releaseUVC(session.fd)
        stopUvcTransport(session)
        sessionsByFd.remove(session.fd)
        if (sessionsByIndex[session.index]?.fd == session.fd) sessionsByIndex.remove(session.index)
        if (releaseIndex) releaseCameraIndex(session.index)
        lastServiceFrameCounts.remove("uvc:${session.fd}")
        session.connection.close()
        updateStatsAndNotificationAsync()
        if (notify) onSessionsChangedListener?.invoke()
    }

    @Suppress("unused")
    fun onFrameReady(fd: Int, size: Int, format: String, width: Int, height: Int) {
        val session = sessionsByFd[fd] ?: return
        val isValid = synchronized(session.stateLock) {
            session.state != SessionState.RELEASING && session.state != SessionState.IDLE
        }
        if (!isValid) return
        if (size <= 0 || size > session.buffer.capacity()) return
        if (!lockBuffer(fd)) return
        val data = ByteArray(size)
        try {
            session.buffer.rewind()
            session.buffer.get(data, 0, size)
        } finally {
            unlockBuffer(fd)
        }
        when (format) {
            "MJPG" -> {
                session.frameCount.incrementAndGet()
                session.frameHub.publish(data)
                onUvcFrameUpdateListener?.invoke(fd, data)
            }

            "H264", "HEVC" -> {
                val codec = if (format == "HEVC") BuiltInVideoCodec.HEVC else BuiltInVideoCodec.H264
                val accessUnit = session.encodedVideoHub.prepareAccessUnit(codec, data, false) ?: return
                session.encodedVideoHub.publishAccessUnit(
                    codec,
                    accessUnit.bytes,
                    SystemClock.elapsedRealtimeNanos() / 1000L,
                    accessUnit.isKeyFrame,
                    width,
                    height
                )
                session.frameCount.incrementAndGet()
            }

            "YUYV", "NV12" -> {
                val frame = UvcRawFrame(data, format, width, height, SystemClock.elapsedRealtimeNanos() / 1000L)
                session.rawFrameQueue.poll()
                session.rawFrameQueue.offer(frame)
            }
        }
    }

    private fun allocateCameraIndex(): Int {
        synchronized(indexLock) {
            var candidate = 0
            while (candidate in reservedIndices || sessionsByIndex.containsKey(candidate)) candidate++
            reservedIndices.add(candidate)
            return candidate
        }
    }

    private fun releaseCameraIndex(index: Int) {
        synchronized(indexLock) {
            reservedIndices.remove(index)
        }
    }

    private fun describeUsbDevice(device: UsbDevice): String {
        return "name=${device.deviceName}, product=${device.productName}, vid=0x${device.vendorId.toString(16)}, pid=0x${
            device.productId.toString(
                16
            )
        }"
    }

    fun startBuiltInCamera(key: String, onComplete: (() -> Unit)? = null) {
        val session = builtInSessions[key] ?: return
        if (builtInSessions.values.any { it.key != key && it.isStreaming }) {
            log("Built-in ${session.displayName} start rejected: another built-in camera is already streaming.")
            onComplete?.invoke()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("FAIL: Camera permission is not granted for $key.")
            onComplete?.invoke()
            return
        }
        val shouldStart = synchronized(session.stateLock) {
            if (session.state == SessionState.IDLE) {
                session.state = SessionState.STARTING
                true
            } else false
        }
        if (!shouldStart) {
            onComplete?.invoke()
            return
        }
        onSessionsChangedListener?.invoke()
        updateStatsAndNotificationAsync()
        val profiles = startProfilesFor(session)
        val profile = profiles.firstOrNull()
        if (profile == null) {
            finishBuiltInFailure(session, onComplete)
            return
        }
        openBuiltInCamera(session, profile, onComplete, profiles.drop(1))
    }

    fun stopBuiltInCamera(key: String, onComplete: (() -> Unit)? = null) {
        val session = builtInSessions[key] ?: return
        synchronized(session.stateLock) {
            if (session.state == SessionState.IDLE || session.state == SessionState.STOPPING) {
                onComplete?.invoke()
                return
            }
            session.state = SessionState.STOPPING
        }
        closeBuiltInSession(session)
        synchronized(session.stateLock) { session.state = SessionState.IDLE }
        session.actualEncoding = "Idle"
        session.actualProfile = null
        updateStatsAndNotificationAsync()
        onSessionsChangedListener?.invoke()
        onComplete?.invoke()
    }

    fun updateBuiltInSettings(key: String, settings: BuiltInSettings) {
        val session = builtInSessions[key] ?: return
        val previousProfile = session.selectedOrFallbackProfile()
        applyBuiltInSettings(session, settings)
        if (session.isStreaming) {
            val nextProfile = session.selectedOrFallbackProfile()
            val activeProfile = session.actualProfile
            val needsRestart = nextProfile == null ||
                    activeProfile == null ||
                    activeProfile.mode != nextProfile.mode ||
                    activeProfile.size != nextProfile.size ||
                    activeProfile.fpsRange != nextProfile.fpsRange
            if (needsRestart) {
                synchronized(session.stateLock) { session.state = SessionState.STARTING }
                updateStatsAndNotificationAsync()
                Thread {
                    if (nextProfile == null) {
                        finishBuiltInFailure(session, null)
                    } else {
                        openBuiltInCamera(session, nextProfile, null, emptyList())
                    }
                }.start()
            } else if (previousProfile != null) {
                session.cameraHandler?.post { updateBuiltInRepeatingRequest(session) }
            }
        }
        onSessionsChangedListener?.invoke()
    }

    fun resetBuiltInResolutionAndFps(key: String) {
        val session = builtInSessions[key] ?: return
        val defaults = defaultSettings(session.profiles)
        updateBuiltInSettings(
            key,
            session.settings.copy(
                width = defaults.width,
                height = defaults.height,
                fps = defaults.fps,
                fpsRangeLower = defaults.fpsRangeLower,
                fpsRangeUpper = defaults.fpsRangeUpper
            )
        )
    }

    fun persistBuiltInSettings(key: String) {
        val settings = builtInSessions[key]?.settings ?: return
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putInt(builtInSettingKey(key, "width"), settings.width)
            putInt(builtInSettingKey(key, "height"), settings.height)
            putInt(builtInSettingKey(key, "fps"), settings.fps)
            putInt(builtInSettingKey(key, "fps_range_lower"), settings.fpsRangeLower)
            putInt(builtInSettingKey(key, "fps_range_upper"), settings.fpsRangeUpper)
            putString(builtInSettingKey(key, "encode_mode"), settings.encodeMode.name)
            putFloat(builtInSettingKey(key, "focus_distance"), settings.focusDistance)
            putInt(builtInSettingKey(key, "exposure_compensation"), settings.exposureCompensation)
            putBoolean(builtInSettingKey(key, "awb_enabled"), settings.awbEnabled)
            putFloat(builtInSettingKey(key, "zoom_ratio"), settings.zoomRatio)
            putBoolean(builtInSettingKey(key, "torch_enabled"), settings.torchEnabled)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startProfilesFor(session: BuiltInCameraSession): List<BuiltInProfile> {
        val settings = session.settings
        val size = Size(settings.width, settings.height)
        val baseProfiles = session.profiles.filter {
            it.mode == settings.encodeMode &&
                    it.size.width == size.width &&
                    it.size.height == size.height
        }
        val fpsRanges = if (allowBuiltInCustomProfiles) {
            listOf(Range(settings.fps, settings.fps))
        } else {
            buildList {
                baseProfiles.firstOrNull {
                    it.fpsRange.lower == settings.fpsRangeLower &&
                            it.fpsRange.upper == settings.fpsRangeUpper
                }?.fpsRange?.let(::add)
                baseProfiles.firstOrNull { it.fps == settings.fps }?.fpsRange?.let(::add)
                add(Range(settings.fps, settings.fps))
            }.distinctBy { "${it.lower}-${it.upper}" }
        }

        val encoderProfiles = fpsRanges.flatMap { fpsRange ->
            listOf(true, false).flatMap { highSpeed ->
                if (!allowBuiltInCustomProfiles && baseProfiles.none { it.constrainedHighSpeed == highSpeed && it.fpsRange == fpsRange }) {
                    emptyList()
                } else {
                    builtInProfilesFor(
                        encoders = supportedBuiltInEncoders(),
                        size = size,
                        fpsRange = fpsRange,
                        constrainedHighSpeed = highSpeed
                    ).filter { it.mode == settings.encodeMode }
                }
            }
        }

        val fallback = if (allowBuiltInCustomProfiles) {
            emptyList()
        } else {
            session.selectedOrFallbackProfile()?.let(::listOf).orEmpty()
        }
        return (encoderProfiles + fallback)
            .distinctBy {
                "${it.mode.name}:${sizeKey(it.size)}:${it.fpsRange.lower}-${it.fpsRange.upper}:${it.constrainedHighSpeed}:${it.videoCodec?.name}"
            }
    }

    @SuppressLint("MissingPermission")
    private fun openBuiltInCamera(
        session: BuiltInCameraSession,
        profile: BuiltInProfile,
        onComplete: (() -> Unit)?,
        fallbackProfiles: List<BuiltInProfile> = emptyList()
    ) {
        closeBuiltInSession(session)
        val thread = HandlerThread("builtin-${session.key}").apply { start() }
        val handler = Handler(thread.looper)

        session.cameraThread = thread
        session.cameraHandler = handler

        val activeVideoCodec = resolveBuiltInVideoCodec(profile) ?: run {
            log("Built-in ${session.displayName} has no encoder for ${profile.mode.label}.")
            retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
            return
        }
        val codec = try {
            MediaCodec.createEncoderByType(activeVideoCodec.mimeType)
        } catch (e: Exception) {
            log("Built-in ${session.displayName} encoder create failed: ${e.message}")
            retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
            return
        }
        session.resetActualOutputStats(profile.size.width, profile.size.height)
        val format = MediaFormat.createVideoFormat(
            activeVideoCodec.mimeType,
            profile.size.width,
            profile.size.height
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, recommendedVideoBitRate(profile, activeVideoCodec))
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                try {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        val isCodecConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (isCodecConfig) {
                            session.encodedVideoHub.publishCodecConfig(activeVideoCodec, bytes)
                        } else {
                            val accessUnit =
                                session.encodedVideoHub.prepareAccessUnit(activeVideoCodec, bytes, isKeyFrame)
                            val muxer = session.tsMuxer
                            if (accessUnit != null && muxer != null) {
                                val outputWidth =
                                    session.actualOutputWidth.takeIf { it > 0 } ?: profile.size.width
                                val outputHeight =
                                    session.actualOutputHeight.takeIf { it > 0 } ?: profile.size.height
                                session.updateActualOutputStats(
                                    ptsUs = info.presentationTimeUs,
                                    width = outputWidth,
                                    height = outputHeight
                                )
                                session.encodedVideoHub.publishAccessUnit(
                                    codec = activeVideoCodec,
                                    bytes = accessUnit.bytes,
                                    ptsUs = info.presentationTimeUs,
                                    isKeyFrame = accessUnit.isKeyFrame,
                                    width = outputWidth,
                                    height = outputHeight
                                )
                                val muxed = muxer.mux(
                                    sample = accessUnit.bytes,
                                    ptsUs = info.presentationTimeUs,
                                    isKeyFrame = accessUnit.isKeyFrame
                                )
                                if (muxed.isNotEmpty()) {
                                    session.frameCount.incrementAndGet()
                                    session.encodedVideoHub.publishMuxedChunk(muxed, accessUnit.isKeyFrame)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    log("Built-in ${session.displayName} encoder output failed: ${e.message}")
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                log("Built-in ${session.displayName} encoder error: ${e.message}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                val outputWidth = runCatching {
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                }.getOrDefault(0)
                val outputHeight = runCatching {
                    if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                }.getOrDefault(0)
                if (outputWidth > 0 || outputHeight > 0) {
                    session.updateActualOutputStats(
                        ptsUs = -1L,
                        width = outputWidth.takeIf { it > 0 } ?: session.actualOutputWidth,
                        height = outputHeight.takeIf { it > 0 } ?: session.actualOutputHeight
                    )
                }
                session.encodedVideoHub.publishOutputFormat(activeVideoCodec, format)
                log("Built-in ${session.displayName} encoder format: $format")
            }
        }, handler)
        val outputs = try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            val previewTexture = SurfaceTexture(0).apply {
                setDefaultBufferSize(profile.size.width, profile.size.height)
            }
            val previewSurface = Surface(previewTexture)
            codec.start()
            session.videoCodec = codec
            session.codecInputSurface = surface
            session.highSpeedPreviewTexture = previewTexture
            session.highSpeedPreviewSurface = previewSurface
            session.tsMuxer = MpegTsMuxer(activeVideoCodec)
            listOf(previewSurface, surface)
        } catch (e: Exception) {
            log("Built-in ${session.displayName} encoder setup failed: ${e.message}")
            try {
                codec.stop()
            } catch (_: Exception) {
            }
            session.highSpeedPreviewSurface?.release()
            session.highSpeedPreviewSurface = null
            session.highSpeedPreviewTexture?.release()
            session.highSpeedPreviewTexture = null
            codec.release()
            retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
            return
        }
        session.actualEncoding =
            activeVideoCodec.let {
                val streamMode = if (profile.constrainedHighSpeed) "High Speed" else "Hardware"
                "$streamMode HTTP MPEG-TS(${it.label}) @ ${profile.fpsLabel}fps"
            }
        session.actualProfile = profile

        val manager = getSystemService(CameraManager::class.java)
        try {
            manager.openCamera(session.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    session.cameraDevice = camera
                    val callback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(captureSession: CameraCaptureSession) {
                            session.captureSession = captureSession
                            if (updateBuiltInRepeatingRequest(session)) {
                                synchronized(session.stateLock) { session.state = SessionState.STREAMING }
                                updateStatsAndNotificationAsync()
                                log("Built-in ${session.displayName} started with ${session.actualEncoding}.")
                            } else {
                                retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
                            }
                            onSessionsChangedListener?.invoke()
                            if (session.isStreaming) onComplete?.invoke()
                        }

                        override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                            captureSession.close()
                            retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
                        }
                    }
                    try {
                        if (profile.constrainedHighSpeed) {
                            @Suppress("DEPRECATION")
                            camera.createConstrainedHighSpeedCaptureSession(outputs, callback, handler)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val sessionConfig = SessionConfiguration(
                                SessionConfiguration.SESSION_REGULAR,
                                outputs.map { OutputConfiguration(it) },
                                { command -> handler.post(command) },
                                callback
                            )
                            camera.createCaptureSession(sessionConfig)
                        } else {
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(outputs, callback, handler)
                        }
                    } catch (e: Exception) {
                        log("Built-in ${session.displayName} session create failed: ${e.message}")
                        camera.close()
                        retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    session.cameraDevice = null
                    camera.close()
                    closeBuiltInSession(session)
                    synchronized(session.stateLock) { session.state = SessionState.IDLE }
                    session.actualEncoding = "Idle"
                    session.actualProfile = null
                    updateStatsAndNotificationAsync()
                    onSessionsChangedListener?.invoke()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    session.cameraDevice = null
                    camera.close()
                    retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
                }
            }, handler)
        } catch (e: Exception) {
            log("Built-in ${session.displayName} open failed: ${e.message}")
            retryOrFinishBuiltInFailure(session, onComplete, fallbackProfiles)
        }
    }

    private fun retryOrFinishBuiltInFailure(
        session: BuiltInCameraSession,
        onComplete: (() -> Unit)?,
        fallbackProfiles: List<BuiltInProfile>
    ) {
        val nextProfile = fallbackProfiles.firstOrNull()
        if (nextProfile == null) {
            finishBuiltInFailure(session, onComplete)
            return
        }
        log("Built-in ${session.displayName} failed; retrying with ${if (nextProfile.constrainedHighSpeed) "high speed" else "hardware"} ${nextProfile.fpsLabel}fps.")
        openBuiltInCamera(session, nextProfile, onComplete, fallbackProfiles.drop(1))
    }

    private fun finishBuiltInFailure(session: BuiltInCameraSession, onComplete: (() -> Unit)?) {
        closeBuiltInSession(session)
        synchronized(session.stateLock) { session.state = SessionState.IDLE }
        session.actualEncoding = "Failed"
        session.actualProfile = null
        updateStatsAndNotificationAsync()
        onSessionsChangedListener?.invoke()
        onComplete?.invoke()
    }

    private fun updateBuiltInRepeatingRequest(session: BuiltInCameraSession): Boolean {
        val device = session.cameraDevice ?: return false
        val captureSession = session.captureSession ?: return false
        return try {
            val profile = session.actualProfile ?: session.selectedOrFallbackProfile() ?: return false
            val surfaces = listOfNotNull(session.highSpeedPreviewSurface, session.codecInputSurface)
            if (surfaces.isEmpty()) return false
            val request = buildBuiltInCaptureRequest(device, session, profile, surfaces)
            if (profile.constrainedHighSpeed) {
                val highSpeedSession = captureSession as? CameraConstrainedHighSpeedCaptureSession ?: return false
                val requestList = highSpeedSession.createHighSpeedRequestList(request)
                highSpeedSession.setRepeatingBurst(requestList, null, session.cameraHandler)
            } else {
                captureSession.setRepeatingRequest(request, null, session.cameraHandler)
            }
            true
        } catch (e: Exception) {
            log("Built-in ${session.displayName} request failed: ${e.message}")
            false
        }
    }

    private fun buildBuiltInCaptureRequest(
        device: CameraDevice,
        session: BuiltInCameraSession,
        profile: BuiltInProfile,
        surfaces: List<Surface>
    ): CaptureRequest {
        return device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            surfaces.forEach(::addTarget)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, profile.fpsRange)
            applyBuiltInControls(this, session)
        }.build()
    }

    private fun applyBuiltInControls(builder: CaptureRequest.Builder, session: BuiltInCameraSession) {
        val settings = session.settings
        val caps = session.capabilities
        if (caps.autofocusSupported) {
            if (settings.focusDistance <= 0f || caps.maxFocusDistance <= 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    settings.focusDistance.coerceIn(0f, caps.maxFocusDistance)
                )
            }
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.exposureCompensation)
        if (caps.awbSupported) {
            builder.set(
                CaptureRequest.CONTROL_AWB_MODE,
                if (settings.awbEnabled) CaptureRequest.CONTROL_AWB_MODE_AUTO else CaptureRequest.CONTROL_AWB_MODE_OFF
            )
        }
        if (caps.torchSupported) {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (settings.torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        }
        buildZoomRect(session)?.let { builder.set(CaptureRequest.SCALER_CROP_REGION, it) }
    }

    private fun buildZoomRect(session: BuiltInCameraSession): Rect? {
        val characteristics = getSystemService(CameraManager::class.java).getCameraCharacteristics(session.cameraId)
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val zoom = session.settings.zoomRatio.coerceIn(1f, session.capabilities.maxZoom)
        val cropWidth = (active.width() / zoom).toInt()
        val cropHeight = (active.height() / zoom).toInt()
        val left = active.left + (active.width() - cropWidth) / 2
        val top = active.top + (active.height() - cropHeight) / 2
        return Rect(left, top, left + cropWidth, top + cropHeight)
    }

    private fun closeBuiltInSession(session: BuiltInCameraSession) {
        try {
            session.captureSession?.close()
            session.cameraDevice?.close()
            session.highSpeedPreviewSurface?.release()
            session.highSpeedPreviewTexture?.release()
            session.codecInputSurface?.release()
            session.videoCodec?.stop()
            session.videoCodec?.release()
        } catch (_: Exception) {
        }
        session.tsMuxer = null
        session.captureSession = null
        session.cameraDevice = null
        session.highSpeedPreviewSurface = null
        session.highSpeedPreviewTexture = null
        session.codecInputSurface = null
        session.videoCodec = null
        session.cameraThread?.quitSafely()
        session.cameraThread = null
        session.cameraHandler = null
        session.encodedVideoHub.reset()
        session.resetActualOutputStats()
    }

    private fun discoverBuiltInCameras() {
        if (filterBuiltInCameras) return
        val manager = getSystemService(CameraManager::class.java)
        val discovered = manager.cameraIdList
            .sortedWith(compareBy<String> { it.toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it })
            .mapNotNull { cameraId ->
                val characteristics = manager.getCameraCharacteristics(cameraId)
                val facing = when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> BuiltInFacing.BACK
                    CameraCharacteristics.LENS_FACING_FRONT -> BuiltInFacing.FRONT
                    else -> BuiltInFacing.UNKNOWN
                }
                if (facing == BuiltInFacing.UNKNOWN) return@mapNotNull null
                val map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@mapNotNull null
                val profiles = discoverHardwareEncodeProfiles(characteristics, map)
                if (profiles.isEmpty()) return@mapNotNull null
                BuiltInDiscovery(
                    cameraId,
                    facing,
                    profiles,
                    builtInCapabilities(characteristics)
                )
            }

        listOf(
            Triple("camera0", 0, discovered.firstOrNull { it.facing == BuiltInFacing.BACK }),
            Triple("camera1", 1, discovered.firstOrNull { it.facing == BuiltInFacing.FRONT })
        ).forEach { (key, index, info) ->
            if (info != null) {
                val newSession = BuiltInCameraSession(
                    key = key,
                    index = index,
                    displayName = "camera[$index]",
                    cameraId = info.cameraId,
                    facing = info.facing,
                    profiles = info.profiles,
                    capabilities = info.capabilities
                )
                if (builtInSessions.putIfAbsent(key, newSession) == null) {
                    restoreBuiltInSettings(newSession)
                }
            }
        }
        log("Built-in cameras discovered: ${builtInSessions.keys.sorted().joinToString()}")
    }

    private data class BuiltInDiscovery(
        val cameraId: String,
        val facing: BuiltInFacing,
        val profiles: List<BuiltInProfile>,
        val capabilities: BuiltInCapabilities
    )

    private fun defaultSettings(profiles: List<BuiltInProfile>): BuiltInSettings {
        val preferredProfile = profiles
            .sortedWith(
                compareBy<BuiltInProfile> { defaultModeRank(it.mode) }
                    .thenBy { it.size.width.toLong() * it.size.height }
                    .thenByDescending { it.fps }
            )
            .firstOrNull { it.size.width >= DEFAULT_BUILT_IN_WIDTH && it.size.height >= DEFAULT_BUILT_IN_HEIGHT }
            ?: profiles.firstOrNull()
        return BuiltInSettings(
            width = preferredProfile?.size?.width ?: DEFAULT_BUILT_IN_WIDTH,
            height = preferredProfile?.size?.height ?: DEFAULT_BUILT_IN_HEIGHT,
            fps = preferredProfile?.fps ?: 30,
            fpsRangeLower = preferredProfile?.fpsRange?.lower ?: 30,
            fpsRangeUpper = preferredProfile?.fpsRange?.upper ?: 30,
            encodeMode = preferredProfile?.mode ?: BuiltInEncodeMode.HIGH_SPEED_AUTO
        )
    }

    private fun regularFpsRanges(characteristics: CameraCharacteristics): List<Range<Int>> {
        return characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            .orEmpty()
            .filter { it.upper >= 30 }
            .distinctBy { "${it.lower}-${it.upper}" }
            .sortedWith(compareByDescending<Range<Int>> { it.upper }.thenByDescending { it.lower })
    }

    private fun discoverHardwareEncodeProfiles(
        characteristics: CameraCharacteristics,
        map: StreamConfigurationMap
    ): List<BuiltInProfile> {
        val encoders = supportedBuiltInEncoders()
        if (encoders.isEmpty()) return emptyList()
        val mediaCodecSizes: List<Size> = map.getOutputSizes(MediaCodec::class.java)
            .orEmpty()
            .toList()
            .filter { it.width >= MIN_BUILT_IN_WIDTH && it.height >= MIN_BUILT_IN_HEIGHT }
            .distinctBy { sizeKey(it) }
        if (mediaCodecSizes.isEmpty()) return emptyList()
        val constrainedSizes: List<Size> = if (supportsConstrainedHighSpeed(characteristics)) {
            map.highSpeedVideoSizes
                .orEmpty()
                .toList()
                .filter { highSpeedSize -> mediaCodecSizes.any { it == highSpeedSize } }
        } else {
            emptyList()
        }
        return (mediaCodecSizes + constrainedSizes)
            .distinctBy { sizeKey(it) }
            .sortedWith(compareBy<Size> { it.width.toLong() * it.height }.thenBy { it.width }.thenBy { it.height })
            .flatMap { size ->
                val supportsRegular = mediaCodecSizes.any { it == size }
                val constrainedRanges = if (constrainedSizes.any { it == size }) {
                    map.getHighSpeedVideoFpsRangesFor(size)
                        .orEmpty()
                        .filter { it.upper > 30 }
                        .distinctBy { "${it.lower}-${it.upper}" }
                        .sortedWith(compareByDescending<Range<Int>> { it.upper }.thenByDescending { it.lower })
                } else {
                    emptyList()
                }
                val constrainedKeys = constrainedRanges.map { "${it.lower}-${it.upper}" }.toSet()
                val regularRanges = if (supportsRegular) {
                    val regularMaxFps = runCatching {
                        maxFpsForTiming(map.getOutputMinFrameDuration(MediaCodec::class.java, size))
                    }.getOrDefault(Long.MAX_VALUE)
                    regularFpsRanges(characteristics)
                        .filter { it.upper.toLong() <= regularMaxFps }
                        .filter { "${it.lower}-${it.upper}" !in constrainedKeys }
                } else {
                    emptyList()
                }
                (regularRanges.map { it to false } + constrainedRanges.map { it to true })
                    .distinctBy { "${it.first.lower}-${it.first.upper}" }
                    .flatMap { (fpsRange, constrainedHighSpeed) ->
                        builtInProfilesFor(
                            encoders = encoders,
                            size = size,
                            fpsRange = fpsRange,
                            constrainedHighSpeed = constrainedHighSpeed
                        )
                    }
            }
    }

    private fun supportsConstrainedHighSpeed(characteristics: CameraCharacteristics): Boolean {
        val capabilities = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        return capabilities.any { it == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO }
    }

    private fun builtInProfilesFor(
        encoders: List<BuiltInEncoderSupport>,
        size: Size,
        fpsRange: Range<Int>,
        constrainedHighSpeed: Boolean
    ): List<BuiltInProfile> {
        val supportedEncoders = encoders.filter { encoderSupportsProfile(it, size, fpsRange.upper) }
        val autoCodec = preferredBuiltInCodec(supportedEncoders)
        val autoProfile = autoCodec?.let {
            BuiltInProfile(
                BuiltInEncodeMode.HIGH_SPEED_AUTO,
                size,
                fpsRange,
                constrainedHighSpeed,
                it
            )
        }
        val explicitProfiles = supportedEncoders.mapNotNull { encoder ->
            encodeModeFor(encoder.codec)?.let { mode ->
                BuiltInProfile(mode, size, fpsRange, constrainedHighSpeed, encoder.codec)
            }
        }
        return listOfNotNull(autoProfile) + explicitProfiles
    }

    private fun maxFpsForTiming(minFrameNs: Long): Long {
        return if (minFrameNs > 0L) 1_000_000_000L / minFrameNs else Long.MAX_VALUE
    }

    private fun defaultModeRank(mode: BuiltInEncodeMode): Int = when (mode) {
        BuiltInEncodeMode.HIGH_SPEED_AUTO -> 0
        BuiltInEncodeMode.HIGH_SPEED_HEVC -> 1
        BuiltInEncodeMode.HIGH_SPEED_AV1 -> 2
        BuiltInEncodeMode.HIGH_SPEED_H264 -> 3
    }

    private fun resolveBuiltInVideoCodec(profile: BuiltInProfile): BuiltInVideoCodec? {
        return profile.videoCodec?.takeIf {
            encoderSupportsProfile(it, profile.size, profile.fps)
        }
    }

    private fun supportedBuiltInEncoders(): List<BuiltInEncoderSupport> {
        return listOf(BuiltInVideoCodec.HEVC, BuiltInVideoCodec.AV1, BuiltInVideoCodec.H264)
            .mapNotNull { codec ->
                encoderCapabilities(codec)?.let { BuiltInEncoderSupport(codec, it) }
            }
    }

    private fun preferredBuiltInCodec(encoders: List<BuiltInEncoderSupport>): BuiltInVideoCodec? {
        val supported = encoders.map { it.codec }.toSet()
        return listOf(BuiltInVideoCodec.HEVC, BuiltInVideoCodec.AV1, BuiltInVideoCodec.H264)
            .firstOrNull { it in supported }
    }

    private fun encodeModeFor(codec: BuiltInVideoCodec): BuiltInEncodeMode? = when (codec) {
        BuiltInVideoCodec.HEVC -> BuiltInEncodeMode.HIGH_SPEED_HEVC
        BuiltInVideoCodec.AV1 -> BuiltInEncodeMode.HIGH_SPEED_AV1
        BuiltInVideoCodec.H264 -> BuiltInEncodeMode.HIGH_SPEED_H264
    }

    private fun encoderSupportsProfile(encoder: BuiltInEncoderSupport, size: Size, fps: Int): Boolean {
        return runCatching {
            encoder.capabilities.videoCapabilities?.areSizeAndRateSupported(
                size.width,
                size.height,
                fps.toDouble()
            ) == true
        }.getOrDefault(false)
    }

    private fun encoderSupportsProfile(codec: BuiltInVideoCodec, size: Size, fps: Int): Boolean {
        return encoderCapabilities(codec)?.let {
            encoderSupportsProfile(BuiltInEncoderSupport(codec, it), size, fps)
        } == true
    }

    private fun encoderCapabilities(codec: BuiltInVideoCodec): MediaCodecInfo.CodecCapabilities? {
        if (codec == BuiltInVideoCodec.AV1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .asSequence()
                .filter { info -> info.isEncoder && isHardwareEncoder(info) }
                .filter { info -> info.supportedTypes.any { it.equals(codec.mimeType, ignoreCase = true) } }
                .map { info -> info.getCapabilitiesForType(codec.mimeType) }
                .firstOrNull { capabilities ->
                    capabilities.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun selectYuvColorFormat(codec: BuiltInVideoCodec): Int? {
        val preferred = listOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        )
        return encoderCapabilities(codec)?.colorFormats?.let { formats ->
            preferred.firstOrNull { it in formats }
        }
    }

    private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return !info.isSoftwareOnly && !info.isAlias
        val name = info.name.lowercase()
        return !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
    }

    private fun recommendedVideoBitRate(profile: BuiltInProfile, codec: BuiltInVideoCodec): Int {
        val pixelsPerSecond = profile.size.width.toLong() * profile.size.height * profile.fps.coerceAtLeast(30)
        val divisor = if (codec == BuiltInVideoCodec.H264) 4 else 6
        return max(3_000_000L, pixelsPerSecond / divisor).coerceAtMost(48_000_000L).toInt()
    }

    private fun recommendedUvcVideoBitRate(width: Int, height: Int, fps: Int, codec: BuiltInVideoCodec): Int {
        val pixelsPerSecond = width.toLong() * height * fps.coerceAtLeast(30)
        val divisor = if (codec == BuiltInVideoCodec.H264) 4 else 6
        return max(3_000_000L, pixelsPerSecond / divisor).coerceAtMost(48_000_000L).toInt()
    }

    private fun preferredUvcEncodeCodec(width: Int, height: Int, fps: Int): BuiltInVideoCodec? {
        return listOf(BuiltInVideoCodec.HEVC, BuiltInVideoCodec.H264)
            .firstOrNull { codec ->
                encoderSupportsProfile(codec, Size(width, height), fps) && selectYuvColorFormat(codec) != null
            }
    }

    private fun sizeKey(size: Size): String = "${size.width}x${size.height}"

    private fun builtInCapabilities(characteristics: CameraCharacteristics): BuiltInCapabilities {
        val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        val aeRange = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val maxFocusDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val maxZoom = characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        return BuiltInCapabilities(
            autofocusSupported = afModes.any { it == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO || it == CaptureRequest.CONTROL_AF_MODE_AUTO },
            autoExposureSupported = true,
            awbSupported = awbModes.any { it == CaptureRequest.CONTROL_AWB_MODE_AUTO },
            torchSupported = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            exposureCompensationRange = aeRange.lower..aeRange.upper,
            maxFocusDistance = max(0f, maxFocusDistance),
            maxZoom = max(1f, maxZoom)
        )
    }

    private fun clampBuiltInSettings(session: BuiltInCameraSession, settings: BuiltInSettings): BuiltInSettings {
        val mode = settings.encodeMode.takeIf { it in session.availableModes() } ?: session.availableModes().first()
        val sizes = session.profiles
            .asSequence()
            .filter { it.mode == mode }
            .map { it.size }
            .distinctBy { sizeKey(it) }
            .sortedWith(compareBy<Size> { it.width.toLong() * it.height }.thenBy { it.width }.thenBy { it.height })
            .toList()
        val size = if (allowBuiltInCustomProfiles) {
            Size(settings.width.coerceAtLeast(1), settings.height.coerceAtLeast(1))
        } else {
            sizes.firstOrNull { it.width == settings.width && it.height == settings.height } ?: sizes.first()
        }
        val fpsOptions = session.profiles
            .asSequence()
            .filter { it.mode == mode && it.size == size }
            .map { BuiltInFpsOption(it.fpsRange) }
            .distinctBy { "${it.range.lower}-${it.range.upper}" }
            .sortedWith(compareByDescending<BuiltInFpsOption> { it.fps }.thenByDescending { it.range.lower })
            .toList()
        val requestedFps = settings.fps.coerceAtLeast(1)
        val exactFpsOption = fpsOptions.firstOrNull {
            it.range.lower == settings.fpsRangeLower && it.range.upper == settings.fpsRangeUpper
        }
        val fpsOption = if (allowBuiltInCustomProfiles) {
            exactFpsOption
        } else {
            exactFpsOption ?: fpsOptions.firstOrNull { it.range.upper == requestedFps }
        }
        val fps = fpsOption?.fps ?: requestedFps
        return settings.copy(
            encodeMode = mode,
            width = size.width,
            height = size.height,
            fps = fps,
            fpsRangeLower = fpsOption?.range?.lower ?: fps,
            fpsRangeUpper = fpsOption?.range?.upper ?: fps,
            exposureCompensation = settings.exposureCompensation.coerceIn(
                session.capabilities.exposureCompensationRange.first,
                session.capabilities.exposureCompensationRange.last
            ),
            focusDistance = if (settings.focusDistance <= 0f) {
                0f
            } else {
                settings.focusDistance.coerceIn(0f, session.capabilities.maxFocusDistance)
            },
            zoomRatio = settings.zoomRatio.coerceIn(1f, session.capabilities.maxZoom),
            torchEnabled = settings.torchEnabled && session.capabilities.torchSupported
        )
    }

    private fun restoreBuiltInSettings(session: BuiltInCameraSession) {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (!prefs.contains(builtInSettingKey(session.key, "width"))) return
        val mode = prefs.getString(builtInSettingKey(session.key, "encode_mode"), null)
            ?.let { runCatching { BuiltInEncodeMode.valueOf(it) }.getOrNull() }
            ?: session.settings.encodeMode
        applyBuiltInSettings(
            session,
            BuiltInSettings(
                width = prefs.getInt(builtInSettingKey(session.key, "width"), session.settings.width),
                height = prefs.getInt(builtInSettingKey(session.key, "height"), session.settings.height),
                fps = prefs.getInt(builtInSettingKey(session.key, "fps"), session.settings.fps),
                fpsRangeLower = prefs.getInt(
                    builtInSettingKey(session.key, "fps_range_lower"),
                    session.settings.fpsRangeLower
                ),
                fpsRangeUpper = prefs.getInt(
                    builtInSettingKey(session.key, "fps_range_upper"),
                    session.settings.fpsRangeUpper
                ),
                encodeMode = mode,
                focusDistance = prefs.getFloat(
                    builtInSettingKey(session.key, "focus_distance"),
                    session.settings.focusDistance
                ),
                exposureCompensation = prefs.getInt(
                    builtInSettingKey(session.key, "exposure_compensation"),
                    session.settings.exposureCompensation
                ),
                awbEnabled = prefs.getBoolean(
                    builtInSettingKey(session.key, "awb_enabled"),
                    session.settings.awbEnabled
                ),
                zoomRatio = prefs.getFloat(builtInSettingKey(session.key, "zoom_ratio"), session.settings.zoomRatio),
                torchEnabled = prefs.getBoolean(
                    builtInSettingKey(session.key, "torch_enabled"),
                    session.settings.torchEnabled
                )
            )
        )
    }

    private fun applyBuiltInSettings(session: BuiltInCameraSession, settings: BuiltInSettings) {
        session.settings = clampBuiltInSettings(session, settings)
        val sizes = session.supportedSizes()
        val fpsOptions = session.supportedFpsOptions()
        session.selectedResPos = sizes.indexOfFirst {
            it.width == session.settings.width && it.height == session.settings.height
        }.coerceAtLeast(0)
        session.selectedFpsPos = fpsOptions.indexOfFirst {
            it.range.lower == session.settings.fpsRangeLower && it.range.upper == session.settings.fpsRangeUpper
        }.takeIf { it >= 0 } ?: fpsOptions.indexOfFirst {
            it.fps == session.settings.fps
        }.coerceAtLeast(0)
    }

    private fun builtInSettingKey(cameraKey: String, setting: String): String =
        "$BUILT_IN_SETTINGS_PREFIX${cameraKey}_$setting"

    private data class RtspRequest(
        val method: String,
        val uri: String,
        val headers: Map<String, String>
    )

    private class RtpPayload(
        val bytes: ByteArray,
        val marker: Boolean
    )

    private class RtspSource(
        val displayName: String,
        val hub: EncodedVideoHub,
        val codec: BuiltInVideoCodec?,
        val width: Int,
        val height: Int,
        val isStreaming: Boolean
    )

    private inner class RtspClientSession(
        val id: String,
        val streamKey: String,
        val controlSocket: Socket,
        val clientAddress: java.net.InetAddress,
        val clientRtpPort: Int?,
        val rtpSocket: DatagramSocket?,
        val rtcpSocket: DatagramSocket?,
        val tcpOutput: OutputStream?,
        val tcpChannel: Int,
        val ssrc: Int
    ) {
        @Volatile
        var active = true
        var sequenceNumber: Int = (SystemClock.elapsedRealtimeNanos() and 0xFFFF).toInt()
        var lastAccessUnitId: Long = rtspSource(streamKey)?.hub?.initialAccessUnitCursor() ?: -1L
        var senderThread: Thread? = null

        fun close() {
            active = false
            rtpSocket?.close()
            rtcpSocket?.close()
            senderThread?.interrupt()
        }
    }

    private inner class RtspServer(private val port: Int) {
        @Volatile
        private var running = false
        private var serverSocket: ServerSocket? = null
        private val clientSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
        private val clientSessions = ConcurrentHashMap<String, RtspClientSession>()

        fun start() {
            if (running) return
            running = true
            serverSocket = ServerSocket(port).also { socket ->
                Thread({ acceptLoop(socket) }, "rtsp-accept").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        fun stop() {
            running = false
            runCatching { serverSocket?.close() }
            clientSessions.values.forEach { it.close() }
            clientSessions.clear()
            clientSockets.forEach { runCatching { it.close() } }
            clientSockets.clear()
        }

        private fun acceptLoop(socket: ServerSocket) {
            while (running) {
                try {
                    val client = socket.accept()
                    client.soTimeout = 30_000
                    clientSockets += client
                    Thread({ handleClient(client) }, "rtsp-client").apply {
                        isDaemon = true
                        start()
                    }
                } catch (_: SocketException) {
                    if (running) log("RTSP accept socket closed unexpectedly")
                } catch (e: Exception) {
                    if (running) log("RTSP accept failed: ${e.message}")
                }
            }
        }

        private fun handleClient(socket: Socket) {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val output = socket.getOutputStream()
            try {
                while (running && !socket.isClosed) {
                    val request = readRtspRequest(reader) ?: break
                    val cSeq = request.headers["cseq"] ?: "1"
                    when (request.method.uppercase(Locale.US)) {
                        "OPTIONS" -> respond(
                            output,
                            cSeq,
                            extraHeaders = listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN")
                        )

                        "DESCRIBE" -> handleDescribe(output, cSeq, request)
                        "SETUP" -> handleSetup(output, cSeq, request, socket)
                        "PLAY" -> handlePlay(output, cSeq, request)
                        "TEARDOWN" -> {
                            val sessionId = request.sessionId()
                            if (sessionId != null) {
                                val session = clientSessions.remove(sessionId)
                                session?.close()
                                session?.senderThread?.join(500)
                            }
                            respond(output, cSeq)
                            break
                        }

                        else -> respond(output, cSeq, status = "405 Method Not Allowed")
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) log("RTSP client failed: ${e.message}")
            } finally {
                clientSessions.values
                    .filter { it.controlSocket == socket }
                    .forEach { session -> clientSessions.remove(session.id)?.close() }
                clientSockets -= socket
                runCatching { socket.close() }
            }
        }

        private fun readRtspRequest(reader: BufferedReader): RtspRequest? {
            val requestLine = reader.readLine() ?: return null
            if (requestLine.isBlank()) return null
            val parts = requestLine.split(' ', limit = 3)
            if (parts.size < 2) return null
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: return null
                if (line.isBlank()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    headers[line.substring(0, separator).trim().lowercase(Locale.US)] =
                        line.substring(separator + 1).trim()
                }
            }
            return RtspRequest(parts[0], parts[1], headers)
        }

        private fun handleDescribe(output: OutputStream, cSeq: String, request: RtspRequest) {
            val streamRef = streamRefFromRtspUri(request.uri) ?: return respond(output, cSeq, "404 Not Found")
            val source = rtspSource(streamRef) ?: return respond(output, cSeq, "404 Not Found")
            if (!source.isStreaming) return respond(output, cSeq, "409 Conflict")
            val codec = source.codec ?: return respond(output, cSeq, "409 Conflict")
            if (codec == BuiltInVideoCodec.AV1) return respond(output, cSeq, "415 Unsupported Media Type")
            val baseUrl = rtspBaseUrl(request.uri, streamRef)
            val sdp = buildSdp(source, codec)
            respond(
                output,
                cSeq,
                extraHeaders = listOf(
                    "Content-Type: application/sdp",
                    "Content-Base: $baseUrl/"
                ),
                body = sdp
            )
        }

        private fun handleSetup(output: OutputStream, cSeq: String, request: RtspRequest, socket: Socket) {
            val streamRef = streamRefFromRtspUri(request.uri) ?: return respond(output, cSeq, "404 Not Found")
            val source = rtspSource(streamRef) ?: return respond(output, cSeq, "404 Not Found")
            if (!source.isStreaming) return respond(output, cSeq, "409 Conflict")
            val codec = source.codec ?: return respond(output, cSeq, "409 Conflict")
            if (codec == BuiltInVideoCodec.AV1) return respond(output, cSeq, "415 Unsupported Media Type")
            val transportHeader = request.headers["transport"]
            val clientPorts = parseClientPorts(transportHeader)
            val tcpChannels = parseInterleavedChannels(transportHeader)
            if (clientPorts == null && tcpChannels == null) {
                return respond(output, cSeq, "461 Unsupported Transport")
            }
            val rtpSocket = if (clientPorts != null) DatagramSocket() else null
            val rtcpSocket = if (clientPorts != null) DatagramSocket() else null
            val sessionId = UUID.randomUUID().toString().replace("-", "")
            val rtspSession = RtspClientSession(
                id = sessionId,
                streamKey = streamRef,
                controlSocket = socket,
                clientAddress = socket.inetAddress,
                clientRtpPort = clientPorts?.first,
                rtpSocket = rtpSocket,
                rtcpSocket = rtcpSocket,
                tcpOutput = if (tcpChannels != null) output else null,
                tcpChannel = tcpChannels?.first ?: 0,
                ssrc = sessionId.hashCode()
            )
            clientSessions[sessionId] = rtspSession
            val ssrcHex = Integer.toHexString(rtspSession.ssrc).uppercase(Locale.US)
            val transport = if (tcpChannels != null) {
                "RTP/AVP/TCP;unicast;interleaved=${tcpChannels.first}-${tcpChannels.second};ssrc=$ssrcHex"
            } else {
                "RTP/AVP;unicast;client_port=${clientPorts!!.first}-${clientPorts.second};" +
                        "server_port=${rtpSocket!!.localPort}-${rtcpSocket!!.localPort};ssrc=$ssrcHex"
            }
            respond(output, cSeq, extraHeaders = listOf("Transport: $transport", "Session: $sessionId"))
        }

        private fun handlePlay(output: OutputStream, cSeq: String, request: RtspRequest) {
            val sessionId = request.sessionId() ?: return respond(output, cSeq, "454 Session Not Found")
            val session = clientSessions[sessionId] ?: return respond(output, cSeq, "454 Session Not Found")
            startRtpSender(session)
            respond(output, cSeq, extraHeaders = listOf("Session: $sessionId"))
        }

        private fun startRtpSender(session: RtspClientSession) {
            if (session.senderThread?.isAlive == true) return
            session.senderThread = Thread({
                try {
                    while (session.active && running) {
                        val source = rtspSource(session.streamKey)
                        if (source?.isStreaming != true) break
                        val accessUnit =
                            source.hub.awaitNextAccessUnit(session.lastAccessUnitId, 1000) ?: continue
                        session.lastAccessUnitId = accessUnit.id
                        val payloads = packetizeRtp(accessUnit)
                        payloads.forEach { payload ->
                            if (!session.active || !running) return@forEach
                            val packet = buildRtpPacket(
                                payload = payload.bytes,
                                marker = payload.marker,
                                sequenceNumber = session.sequenceNumber,
                                timestamp = accessUnit.ptsUs * RTP_CLOCK_RATE / 1_000_000L,
                                ssrc = session.ssrc
                            )
                            session.sequenceNumber = (session.sequenceNumber + 1) and 0xFFFF
                            sendRtpPacket(session, packet)
                            totalSentBytes.addAndGet(packet.size.toLong())
                        }
                    }
                } catch (_: java.net.SocketException) {
                    // Client disconnected; end this RTSP session without crashing the service.
                } catch (e: java.io.IOException) {
                    // A failed client connection must not crash the streaming service.
                    android.util.Log.w("UvcStreamingService", "RTSP client disconnected", e)
                } finally {
                    session.close()
                    clientSessions.remove(session.id, session)
                }
            }, "rtsp-rtp-${session.streamKey}").apply {
                isDaemon = true
                start()
            }
        }

        private fun respond(
            output: OutputStream,
            cSeq: String,
            status: String = "200 OK",
            extraHeaders: List<String> = emptyList(),
            body: String = ""
        ) {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val response = buildString {
                append("RTSP/1.0 $status\r\n")
                append("CSeq: $cSeq\r\n")
                append("Server: Android Camera\r\n")
                extraHeaders.forEach { append(it).append("\r\n") }
                append("Content-Length: ${bodyBytes.size}\r\n")
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)
            synchronized(output) {
                output.write(response)
                if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
                output.flush()
            }
        }

        private fun RtspRequest.sessionId(): String? = headers["session"]?.substringBefore(';')?.trim()
    }

    private fun streamRefFromRtspUri(uri: String): String? {
        val path = uri.substringAfter("://", uri).substringAfter('/', missingDelimiterValue = "")
        return path.substringBefore('?')
            .substringBefore("/trackID=")
            .trimEnd('/')
            .takeIf { it.startsWith("builtin/") || it.startsWith("uvc/camera/") }
    }

    private fun rtspBaseUrl(uri: String, streamRef: String): String {
        val prefix = uri.substringBefore("/$streamRef", missingDelimiterValue = "")
        return if (prefix.startsWith("rtsp://")) "$prefix/$streamRef" else "rtsp://0.0.0.0:$rtspPort/$streamRef"
    }

    private fun rtspSource(streamRef: String): RtspSource? {
        if (streamRef.startsWith("builtin/")) {
            val key = streamRef.removePrefix("builtin/")
            val session = builtInSessions[key] ?: return null
            val profile = session.actualProfile ?: session.selectedOrFallbackProfile()
            return RtspSource(
                displayName = session.displayName,
                hub = session.encodedVideoHub,
                codec = profile?.videoCodec,
                width = session.actualOutputWidth.takeIf { it > 0 } ?: profile?.size?.width ?: session.settings.width,
                height = session.actualOutputHeight.takeIf { it > 0 } ?: profile?.size?.height
                ?: session.settings.height,
                isStreaming = session.isStreaming
            )
        }
        val index = streamRef.removePrefix("uvc/camera/").toIntOrNull() ?: return null
        val session = sessionsByIndex[index] ?: return null
        val size = displayResolutionFromFormat(session.supportedFormats, session.selectedResPos)
        return RtspSource(
            displayName = "USB Camera $index",
            hub = session.encodedVideoHub,
            codec = session.actualVideoCodec,
            width = size?.first ?: 0,
            height = size?.second ?: 0,
            isStreaming = session.isStreaming && session.actualVideoCodec != null
        )
    }

    private fun displayResolutionFromFormat(formatString: String, selectedIndex: Int): Pair<Int, Int>? {
        val entry = formatString.split(";").filter { it.isNotBlank() }.getOrNull(selectedIndex) ?: return null
        val resolution = entry.substringBefore(':').substringAfter('|')
        val parts = resolution.split('x')
        val width = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val height = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return width to height
    }

    private fun parseClientPorts(transport: String?): Pair<Int, Int>? {
        if (transport == null || !transport.contains("RTP/AVP", ignoreCase = true)) return null
        if (transport.contains("interleaved", ignoreCase = true)) return null
        val ports = Regex("""client_port=(\d+)(?:-(\d+))?""", RegexOption.IGNORE_CASE)
            .find(transport)
            ?: return null
        val rtpPort = ports.groupValues[1].toIntOrNull() ?: return null
        val rtcpPort = ports.groupValues.getOrNull(2)?.toIntOrNull() ?: (rtpPort + 1)
        return if (rtpPort in 1..65535 && rtcpPort in 1..65535) rtpPort to rtcpPort else null
    }

    private fun parseInterleavedChannels(transport: String?): Pair<Int, Int>? {
        if (transport == null || !transport.contains("RTP/AVP/TCP", ignoreCase = true)) return null
        val channels = Regex("""interleaved=(\d+)(?:-(\d+))?""", RegexOption.IGNORE_CASE)
            .find(transport)
        val rtpChannel = channels?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val rtcpChannel = channels?.groupValues?.getOrNull(2)?.toIntOrNull() ?: (rtpChannel + 1)
        return if (rtpChannel in 0..255 && rtcpChannel in 0..255) rtpChannel to rtcpChannel else null
    }

    private fun sendRtpPacket(session: RtspClientSession, packet: ByteArray) {
        val tcpOutput = session.tcpOutput
        if (tcpOutput != null) {
            synchronized(tcpOutput) {
                tcpOutput.write('$'.code)
                tcpOutput.write(session.tcpChannel)
                tcpOutput.write(packet.size ushr 8 and 0xFF)
                tcpOutput.write(packet.size and 0xFF)
                tcpOutput.write(packet)
                tcpOutput.flush()
            }
            return
        }
        val socket = session.rtpSocket ?: return
        val port = session.clientRtpPort ?: return
        socket.send(DatagramPacket(packet, packet.size, session.clientAddress, port))
    }

    private fun buildSdp(source: RtspSource, codec: BuiltInVideoCodec): String {
        val codecLine = when (codec) {
            BuiltInVideoCodec.H264 -> "a=rtpmap:$RTP_PAYLOAD_TYPE H264/$RTP_CLOCK_RATE"
            BuiltInVideoCodec.HEVC -> "a=rtpmap:$RTP_PAYLOAD_TYPE H265/$RTP_CLOCK_RATE"
            BuiltInVideoCodec.AV1 -> "a=rtpmap:$RTP_PAYLOAD_TYPE AV1/$RTP_CLOCK_RATE"
        }
        val fmtp = buildSdpFmtp(codec, source.hub.parameterSets())
        return buildString {
            append("v=0\r\n")
            append("o=- 0 0 IN IP4 0.0.0.0\r\n")
            append("s=Android Camera ${source.displayName}\r\n")
            append("t=0 0\r\n")
            append("a=control:*\r\n")
            append("a=range:npt=0-\r\n")
            append("a=framesize:$RTP_PAYLOAD_TYPE ${source.width}-${source.height}\r\n")
            append("m=video 0 RTP/AVP $RTP_PAYLOAD_TYPE\r\n")
            append("$codecLine\r\n")
            if (fmtp != null) append(fmtp).append("\r\n")
            append("a=control:trackID=0\r\n")
        }
    }

    private fun buildSdpFmtp(codec: BuiltInVideoCodec, parameterSets: ByteArray): String? {
        val nalus = splitAnnexBNalus(parameterSets)
        return when (codec) {
            BuiltInVideoCodec.H264 -> {
                val sps = nalus.firstOrNull { h264NaluType(it) == 7 } ?: return null
                val pps = nalus.firstOrNull { h264NaluType(it) == 8 } ?: return null
                "a=fmtp:$RTP_PAYLOAD_TYPE packetization-mode=1;sprop-parameter-sets=${
                    base64NoWrap(sps)
                },${base64NoWrap(pps)}"
            }

            BuiltInVideoCodec.HEVC -> {
                val vps = nalus.firstOrNull { hevcNaluType(it) == 32 } ?: return null
                val sps = nalus.firstOrNull { hevcNaluType(it) == 33 } ?: return null
                val pps = nalus.firstOrNull { hevcNaluType(it) == 34 } ?: return null
                "a=fmtp:$RTP_PAYLOAD_TYPE sprop-vps=${base64NoWrap(vps)};sprop-sps=${base64NoWrap(sps)};sprop-pps=${
                    base64NoWrap(pps)
                }"
            }

            BuiltInVideoCodec.AV1 -> null
        }
    }

    private fun base64NoWrap(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    @Suppress("DEPRECATION")
    private fun convertRawFrameToEncoderYuv(frame: UvcRawFrame, colorFormat: Int): ByteArray {
        return when (frame.format) {
            "NV12" -> if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
                frame.bytes
            } else {
                nv12ToI420(frame.bytes, frame.width, frame.height)
            }

            "YUYV" -> if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
                yuyvToNv12(frame.bytes, frame.width, frame.height)
            } else {
                yuyvToI420(frame.bytes, frame.width, frame.height)
            }

            else -> ByteArray(0)
        }
    }

    private fun yuyvToI420(input: ByteArray, width: Int, height: Int): ByteArray {
        val frameSize = width * height
        val output = ByteArray(frameSize + frameSize / 2)
        var yIndex = 0
        var uIndex = frameSize
        var vIndex = frameSize + frameSize / 4
        for (row in 0 until height) {
            var source = row * width * 2
            repeat(width / 2) {
                val y0 = input.getOrElse(source) { 0 }
                val u = input.getOrElse(source + 1) { 0 }
                val y1 = input.getOrElse(source + 2) { 0 }
                val v = input.getOrElse(source + 3) { 0 }
                output[yIndex++] = y0
                output[yIndex++] = y1
                if (row % 2 == 0) {
                    output[uIndex++] = u
                    output[vIndex++] = v
                }
                source += 4
            }
        }
        return output
    }

    private fun yuyvToNv12(input: ByteArray, width: Int, height: Int): ByteArray {
        val frameSize = width * height
        val output = ByteArray(frameSize + frameSize / 2)
        var yIndex = 0
        var uvIndex = frameSize
        for (row in 0 until height) {
            var source = row * width * 2
            repeat(width / 2) {
                val y0 = input.getOrElse(source) { 0 }
                val u = input.getOrElse(source + 1) { 0 }
                val y1 = input.getOrElse(source + 2) { 0 }
                val v = input.getOrElse(source + 3) { 0 }
                output[yIndex++] = y0
                output[yIndex++] = y1
                if (row % 2 == 0) {
                    output[uvIndex++] = u
                    output[uvIndex++] = v
                }
                source += 4
            }
        }
        return output
    }

    private fun nv12ToI420(input: ByteArray, width: Int, height: Int): ByteArray {
        val frameSize = width * height
        val output = ByteArray(frameSize + frameSize / 2)
        System.arraycopy(input, 0, output, 0, min(frameSize, input.size))
        var uIndex = frameSize
        var vIndex = frameSize + frameSize / 4
        var source = frameSize
        while (source + 1 < input.size && vIndex < output.size) {
            output[uIndex++] = input[source]
            output[vIndex++] = input[source + 1]
            source += 2
        }
        return output
    }

    private fun packetizeRtp(accessUnit: EncodedAccessUnitSnapshot): List<RtpPayload> {
        val nalus = splitAnnexBNalus(accessUnit.bytes).filter { it.isNotEmpty() }
        return when (accessUnit.codec) {
            BuiltInVideoCodec.H264 -> packetizeH264(nalus)
            BuiltInVideoCodec.HEVC -> packetizeHevc(nalus)
            BuiltInVideoCodec.AV1 -> emptyList()
        }
    }

    private fun packetizeH264(nalus: List<ByteArray>): List<RtpPayload> {
        val payloads = mutableListOf<RtpPayload>()
        nalus.forEachIndexed { naluIndex, nalu ->
            val isLastNalu = naluIndex == nalus.lastIndex
            if (nalu.size <= RTP_MTU_BYTES) {
                payloads += RtpPayload(nalu, isLastNalu)
                return@forEachIndexed
            }
            var offset = 1
            val fragmentSize = RTP_MTU_BYTES - 2
            while (offset < nalu.size) {
                val size = min(fragmentSize, nalu.size - offset)
                val isStart = offset == 1
                val isEnd = offset + size >= nalu.size
                val payload = ByteArray(size + 2)
                payload[0] = ((nalu[0].toInt() and 0xE0) or 28).toByte()
                payload[1] =
                    ((if (isStart) 0x80 else 0) or (if (isEnd) 0x40 else 0) or (nalu[0].toInt() and 0x1F)).toByte()
                System.arraycopy(nalu, offset, payload, 2, size)
                payloads += RtpPayload(payload, isLastNalu && isEnd)
                offset += size
            }
        }
        return payloads
    }

    private fun packetizeHevc(nalus: List<ByteArray>): List<RtpPayload> {
        val payloads = mutableListOf<RtpPayload>()
        nalus.forEachIndexed { naluIndex, nalu ->
            if (nalu.size < 3) return@forEachIndexed
            val isLastNalu = naluIndex == nalus.lastIndex
            if (nalu.size <= RTP_MTU_BYTES) {
                payloads += RtpPayload(nalu, isLastNalu)
                return@forEachIndexed
            }
            val naluType = hevcNaluType(nalu)
            var offset = 2
            val fragmentSize = RTP_MTU_BYTES - 3
            while (offset < nalu.size) {
                val size = min(fragmentSize, nalu.size - offset)
                val isStart = offset == 2
                val isEnd = offset + size >= nalu.size
                val payload = ByteArray(size + 3)
                payload[0] = ((nalu[0].toInt() and 0x81) or (49 shl 1)).toByte()
                payload[1] = nalu[1]
                payload[2] = ((if (isStart) 0x80 else 0) or (if (isEnd) 0x40 else 0) or naluType).toByte()
                System.arraycopy(nalu, offset, payload, 3, size)
                payloads += RtpPayload(payload, isLastNalu && isEnd)
                offset += size
            }
        }
        return payloads
    }

    private fun buildRtpPacket(
        payload: ByteArray,
        marker: Boolean,
        sequenceNumber: Int,
        timestamp: Long,
        ssrc: Int
    ): ByteArray {
        val output = ByteArrayOutputStream(payload.size + 12)
        output.write(0x80)
        output.write((if (marker) 0x80 else 0) or RTP_PAYLOAD_TYPE)
        writeUInt16(output, sequenceNumber and 0xFFFF)
        writeUInt32(output, timestamp.toInt())
        writeUInt32(output, ssrc)
        output.write(payload)
        return output.toByteArray()
    }

    private inner class CameraHttpServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.trimEnd('/').ifEmpty { "/" }
            return when {
                uri == "/" || uri == "/index.html" -> html(rootPage())
                uri == "/uvc" -> html(uvcListPage())
                uri.startsWith("/uvc/camera/") && uri.endsWith(".mjpg") -> serveUvcStream(
                    uri.substringAfter("/uvc/camera/").removeSuffix(".mjpg").toIntOrNull()
                )

                uri.startsWith("/uvc/camera/") -> html(uvcPreviewPage(uri.substringAfter("/uvc/camera/").toIntOrNull()))
                uri == "/builtin" -> html(builtInListPage())
                uri.startsWith("/builtin/") && uri.endsWith(".ts") -> serveBuiltInStream(
                    uri.substringAfter("/builtin/").removeSuffix(".ts")
                )

                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
            }
        }
    }

    private fun serveUvcStream(index: Int?): NanoHTTPD.Response {
        val session = index?.let { sessionsByIndex[it] } ?: return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.NOT_FOUND,
            NanoHTTPD.MIME_PLAINTEXT,
            "USB camera not found"
        )
        if (!session.isStreaming) return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.CONFLICT,
            NanoHTTPD.MIME_PLAINTEXT,
            "USB camera is not streaming"
        )
        if (session.streamFormat != "MJPG") return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.CONFLICT,
            NanoHTTPD.MIME_PLAINTEXT,
            "Current USB camera stream is not MJPEG"
        )
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "multipart/x-mixed-replace; boundary=$BOUNDARY",
            MjpegInputStream(session.frameHub) { session.isStreaming },
            -1
        )
    }

    private fun serveBuiltInStream(key: String): NanoHTTPD.Response {
        val session = builtInSessions[key] ?: return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.NOT_FOUND,
            NanoHTTPD.MIME_PLAINTEXT,
            "Built-in camera not found"
        )
        if (!session.isStreaming) return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.CONFLICT,
            NanoHTTPD.MIME_PLAINTEXT,
            "Built-in camera is not streaming"
        )
        val profile = session.actualProfile ?: session.selectedOrFallbackProfile()
        ?: return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.CONFLICT,
            NanoHTTPD.MIME_PLAINTEXT,
            "Built-in camera profile is unavailable"
        )
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            profile.streamMimeType,
            MpegTsInputStream(session.encodedVideoHub) { session.isStreaming },
            -1
        )
    }

    private inner class MjpegInputStream(
        val frameHub: MjpegFrameHub,
        val isActive: () -> Boolean
    ) : InputStream() {
        private var frameSnapshot: ByteArray? = null
        private var headerBytes: ByteArray? = null
        private var headerPointer = 0
        private var dataPointer = 0
        private var isFirst = true
        private var isClosed = false
        private var lastReadFrameId = -1L

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isClosed || !isActive()) return -1
            if (frameSnapshot == null || (headerBytes == null && dataPointer >= frameSnapshot!!.size)) {
                val snapshot = frameHub.awaitNextFrame(lastReadFrameId, 1000) ?: return -1
                lastReadFrameId = snapshot.id
                frameSnapshot = snapshot.bytes
                headerBytes =
                    "${if (isFirst) "" else "\r\n"}$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${snapshot.bytes.size}\r\n\r\n".toByteArray()
                isFirst = false
                headerPointer = 0
                dataPointer = 0
            }

            var totalRead = 0
            headerBytes?.let { header ->
                val toRead = min(len, header.size - headerPointer)
                System.arraycopy(header, headerPointer, b, off, toRead)
                headerPointer += toRead
                totalRead += toRead
                if (headerPointer >= header.size) headerBytes = null
            }
            frameSnapshot?.let { frame ->
                if (totalRead < len) {
                    val toRead = min(len - totalRead, frame.size - dataPointer)
                    System.arraycopy(frame, dataPointer, b, off + totalRead, toRead)
                    dataPointer += toRead
                    totalRead += toRead
                    totalSentBytes.addAndGet(toRead.toLong())
                }
            }
            return if (totalRead == 0) -1 else totalRead
        }

        override fun close() {
            isClosed = true
            super.close()
        }
    }

    private inner class MpegTsInputStream(
        private val videoHub: EncodedVideoHub,
        private val isActive: () -> Boolean
    ) : InputStream() {
        private var pendingBytes: ByteArray? = null
        private var pendingOffset = 0
        private var isClosed = false
        private var lastReadChunkId = videoHub.initialChunkCursor()

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isClosed || !isActive()) return -1
            if (pendingBytes == null || pendingOffset >= pendingBytes!!.size) {
                pendingBytes = run {
                    while (isActive() && !isClosed) {
                        val chunk = videoHub.awaitNextChunk(lastReadChunkId, 1000) ?: continue
                        lastReadChunkId = chunk.id
                        if (chunk.bytes.isNotEmpty()) {
                            return@run chunk.bytes
                        }
                    }
                    null
                }
                if (pendingBytes == null) return -1
                pendingOffset = 0
            }
            val data = pendingBytes ?: return -1
            val toRead = min(len, data.size - pendingOffset)
            System.arraycopy(data, pendingOffset, b, off, toRead)
            pendingOffset += toRead
            totalSentBytes.addAndGet(toRead.toLong())
            if (pendingOffset >= data.size) pendingBytes = null
            return toRead
        }

        override fun close() {
            isClosed = true
            super.close()
        }
    }

    private fun extractParameterSetsAnnexB(codec: BuiltInVideoCodec, format: MediaFormat): ByteArray? {
        return when (codec) {
            BuiltInVideoCodec.H264 -> {
                val sps = format.getByteBuffer("csd-0")?.toByteArray()?.let(::extractCodecParameterSet) ?: return null
                val pps = format.getByteBuffer("csd-1")?.toByteArray()?.let(::extractCodecParameterSet) ?: return null
                annexBJoin(listOf(sps, pps))
            }

            BuiltInVideoCodec.HEVC -> format.getByteBuffer("csd-0")?.toByteArray()
                ?.let(::extractHevcParameterSetsAnnexB)

            BuiltInVideoCodec.AV1 -> null
        }
    }

    private fun extractParameterSetsAnnexB(codec: BuiltInVideoCodec, codecConfig: ByteArray): ByteArray? {
        if (codecConfig.isEmpty()) return null
        return when (codec) {
            BuiltInVideoCodec.H264 -> extractAvcParameterSetsAnnexB(codecConfig)
            BuiltInVideoCodec.HEVC -> extractHevcParameterSetsAnnexB(codecConfig)
            BuiltInVideoCodec.AV1 -> null
        }
    }

    private fun extractAvcParameterSetsAnnexB(codecConfig: ByteArray): ByteArray? {
        val nalus = if (looksLikeAvcConfigurationRecord(codecConfig)) {
            extractAvcConfigurationNalus(codecConfig)
        } else {
            splitAnnexBNalus(codecConfig)
        }
        val sps = nalus.firstOrNull { h264NaluType(it) == 7 } ?: return null
        val pps = nalus.firstOrNull { h264NaluType(it) == 8 } ?: return null
        return annexBJoin(listOf(sps, pps))
    }

    private fun extractHevcParameterSetsAnnexB(codecConfig: ByteArray): ByteArray? {
        val nalus = if (containsAnnexBStartCode(codecConfig)) {
            splitAnnexBNalus(codecConfig)
        } else {
            extractHevcConfigurationNalus(codecConfig)
        }
        val parameterSets = nalus.filter { hevcNaluType(it) in 32..34 }
        return if (parameterSets.isNotEmpty()) annexBJoin(parameterSets) else null
    }

    private fun normalizeVideoAccessUnit(
        codec: BuiltInVideoCodec,
        bytes: ByteArray,
        keyFrameHint: Boolean
    ): VideoAccessUnit? {
        if (bytes.isEmpty()) return null
        if (codec == BuiltInVideoCodec.AV1) return VideoAccessUnit(bytes, keyFrameHint)

        val nalus = when {
            containsAnnexBStartCode(bytes) -> splitAnnexBNalus(bytes)
            looksLikeLengthPrefixedSample(bytes) -> splitLengthPrefixedNalus(bytes)
            else -> listOf(bytes)
        }
        if (nalus.isEmpty()) return null
        return VideoAccessUnit(
            bytes = annexBJoin(nalus),
            isKeyFrame = keyFrameHint || nalus.any { isKeyFrameNalu(codec, it) }
        )
    }

    private fun splitAnnexBNalus(bytes: ByteArray): List<ByteArray> {
        val nalus = mutableListOf<ByteArray>()
        var index = 0
        while (index < bytes.size) {
            val startCodeSize = annexBStartCodeSize(bytes, index)
            if (startCodeSize == 0) {
                index += 1
                continue
            }
            val naluStart = index + startCodeSize
            var nextStart = naluStart
            while (nextStart < bytes.size && annexBStartCodeSize(bytes, nextStart) == 0) {
                nextStart += 1
            }
            if (naluStart < nextStart) {
                nalus += bytes.copyOfRange(naluStart, nextStart)
            }
            index = nextStart
        }
        return nalus
    }

    private fun extractCodecParameterSet(bytes: ByteArray): ByteArray {
        val nalus = splitAnnexBNalus(bytes)
        return if (nalus.isNotEmpty()) nalus.first() else bytes
    }

    private fun containsAnnexBStartCode(bytes: ByteArray): Boolean {
        var index = 0
        while (index < bytes.size) {
            if (annexBStartCodeSize(bytes, index) > 0) return true
            index += 1
        }
        return false
    }

    private fun looksLikeAvcConfigurationRecord(bytes: ByteArray): Boolean {
        return bytes.size >= 7 && bytes[0] == 0x01.toByte()
    }

    private fun looksLikeLengthPrefixedSample(bytes: ByteArray): Boolean {
        if (bytes.size < 5) return false
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val naluSize = readUInt32(bytes, offset)
            offset += 4
            if (naluSize <= 0 || offset + naluSize > bytes.size) return false
            offset += naluSize
            if (offset == bytes.size) return true
        }
        return false
    }

    private fun h264NaluType(nalu: ByteArray): Int = if (nalu.isNotEmpty()) nalu[0].toInt() and 0x1F else -1

    private fun hevcNaluType(nalu: ByteArray): Int = if (nalu.size >= 2) (nalu[0].toInt() ushr 1) and 0x3F else -1

    private fun isKeyFrameNalu(codec: BuiltInVideoCodec, nalu: ByteArray): Boolean {
        return when (codec) {
            BuiltInVideoCodec.H264 -> h264NaluType(nalu) == 5
            BuiltInVideoCodec.HEVC -> hevcNaluType(nalu) in 19..21
            BuiltInVideoCodec.AV1 -> false
        }
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val duplicate = duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun annexBStartCodeSize(bytes: ByteArray, index: Int): Int {
        if (index + 3 >= bytes.size) return 0
        return when {
            bytes[index] == 0.toByte() &&
                    bytes[index + 1] == 0.toByte() &&
                    bytes[index + 2] == 0.toByte() &&
                    bytes[index + 3] == 1.toByte() -> 4

            bytes[index] == 0.toByte() &&
                    bytes[index + 1] == 0.toByte() &&
                    bytes[index + 2] == 1.toByte() -> 3

            else -> 0
        }
    }

    private fun writeUInt16(output: ByteArrayOutputStream, value: Int) {
        output.write(value ushr 8 and 0xFF)
        output.write(value and 0xFF)
    }

    private fun writeUInt32(output: ByteArrayOutputStream, value: Int) {
        output.write(value ushr 24 and 0xFF)
        output.write(value ushr 16 and 0xFF)
        output.write(value ushr 8 and 0xFF)
        output.write(value and 0xFF)
    }

    private fun readUInt16(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }

    private fun readUInt32(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun splitLengthPrefixedNalus(bytes: ByteArray): List<ByteArray> {
        val nalus = mutableListOf<ByteArray>()
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val naluSize = readUInt32(bytes, offset)
            offset += 4
            if (naluSize <= 0 || offset + naluSize > bytes.size) return emptyList()
            nalus += bytes.copyOfRange(offset, offset + naluSize)
            offset += naluSize
        }
        return if (offset == bytes.size) nalus else emptyList()
    }

    private fun extractAvcConfigurationNalus(bytes: ByteArray): List<ByteArray> {
        if (!looksLikeAvcConfigurationRecord(bytes) || bytes.size < 7) return emptyList()
        var offset = 5
        val spsCount = bytes[offset].toInt() and 0x1F
        offset += 1
        val nalus = mutableListOf<ByteArray>()
        val sps = readTwoByteLengthNalus(bytes, offset, spsCount) ?: return emptyList()
        nalus += sps.first
        offset = sps.second
        if (offset >= bytes.size) return emptyList()
        val ppsCount = bytes[offset].toInt() and 0xFF
        offset += 1
        val pps = readTwoByteLengthNalus(bytes, offset, ppsCount) ?: return emptyList()
        nalus += pps.first
        return nalus
    }

    private fun extractHevcConfigurationNalus(bytes: ByteArray): List<ByteArray> {
        if (bytes.size < 23 || bytes[0] != 0x01.toByte()) return emptyList()
        var offset = 22
        val arrayCount = bytes[21].toInt() and 0xFF
        val nalus = mutableListOf<ByteArray>()
        repeat(arrayCount) {
            if (offset + 3 > bytes.size) return emptyList()
            offset += 1
            val naluCount = readUInt16(bytes, offset)
            offset += 2
            val arrayNalus = readTwoByteLengthNalus(bytes, offset, naluCount) ?: return emptyList()
            nalus += arrayNalus.first
            offset = arrayNalus.second
        }
        return nalus
    }

    private fun readTwoByteLengthNalus(bytes: ByteArray, startOffset: Int, count: Int): Pair<List<ByteArray>, Int>? {
        var offset = startOffset
        val nalus = mutableListOf<ByteArray>()
        repeat(count) {
            if (offset + 2 > bytes.size) return null
            val length = readUInt16(bytes, offset)
            offset += 2
            if (offset + length > bytes.size) return null
            nalus += bytes.copyOfRange(offset, offset + length)
            offset += length
        }
        return nalus to offset
    }

    private fun annexBJoin(nalus: List<ByteArray>): ByteArray {
        val output = ByteArrayOutputStream(nalus.sumOf { it.size + 4 })
        nalus.forEach { nalu ->
            output.write(byteArrayOf(0x00, 0x00, 0x00, 0x01))
            output.write(nalu)
        }
        return output.toByteArray()
    }

    private fun containsParameterSets(codec: BuiltInVideoCodec, bytes: ByteArray): Boolean {
        return splitAnnexBNalus(bytes).any {
            when (codec) {
                BuiltInVideoCodec.H264 -> h264NaluType(it) == 7 || h264NaluType(it) == 8
                BuiltInVideoCodec.HEVC -> hevcNaluType(it) in 32..34
                BuiltInVideoCodec.AV1 -> false
            }
        }
    }


    private fun html(body: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, NanoHTTPD.MIME_HTML, body)

    private fun page(title: String, content: String): String {
        return """
            <html><head><title>$title</title><meta name='viewport' content='width=device-width, initial-scale=1'>
            <style>
            body{font-family:system-ui,-apple-system,sans-serif;max-width:920px;margin:0 auto;padding:2rem;background:#f4eee6;color:#1d2939}
            .card{background:#fffbf6;padding:1.2rem;border-radius:16px;margin:1rem 0;box-shadow:0 2px 12px #0001}
            a{color:#0e5a52;font-weight:700;text-decoration:none}.pill{display:inline-block;padding:.25rem .6rem;border-radius:999px;background:#d9f0ea}
            img{max-width:100%;border-radius:14px;background:#111}
            </style></head><body><h1>$title</h1>$content</body></html>
        """.trimIndent()
    }

    private fun rootPage(): String = page(
        "Android Camera",
        "<div class='card'><a href='/uvc'>USB cameras</a></div><div class='card'><a href='/builtin'>Built-in cameras</a></div>"
    )

    private fun uvcListPage(): String {
        val items = sessionsByIndex.keys().toList().sorted().joinToString("") { idx ->
            val session = sessionsByIndex[idx] ?: return@joinToString ""
            val status = if (session.isStreaming) "LIVE" else "IDLE"
            val format = currentUvcDisplayFormat(session)
            val links = if (format == "MJPG") {
                "<a href='/uvc/camera/$idx'>Preview</a> · <a href='/uvc/camera/$idx.mjpg'>MJPEG</a>"
            } else {
                "RTSP: <code>rtsp://HOST:$rtspPort/uvc/camera/$idx</code>"
            }
            "<div class='card'><h2>USB Camera $idx <span class='pill'>$status</span></h2><p>${session.device.productName ?: session.device.deviceName} · $format</p>$links</div>"
        }.ifBlank { "<div class='card'>No USB camera sessions. Start a camera in the app.</div>" }
        return page("USB Cameras", items)
    }

    private fun uvcPreviewPage(index: Int?): String {
        val session =
            index?.let { sessionsByIndex[it] } ?: return page("USB Camera", "<div class='card'>Camera not found.</div>")
        if (currentUvcDisplayFormat(session) != "MJPG") {
            return page("USB Camera $index", "<div class='card'>Current stream does not support MJPEG preview.</div>")
        }
        val stream = "/uvc/camera/$index.mjpg"
        val preview = if (session.isStreaming) "<img src='$stream'>" else "<p>Stream is idle. Start it in the app.</p>"
        return page(
            "USB Camera $index",
            "<div class='card'>$preview<p>Direct MJPEG: <a href='$stream'>$stream</a></p></div>"
        )
    }

    private fun builtInListPage(): String {
        val items = builtInSessions.values.sortedBy { it.index }.joinToString("") { session ->
            val status = if (session.isStreaming) "LIVE" else "IDLE"
            val profile = session.actualProfile ?: session.selectedOrFallbackProfile()
            val streamPath =
                profile?.let { "/builtin/${session.key}.${it.streamExtension}" } ?: "/builtin/${session.key}.ts"
            val displayWidth = session.actualOutputWidth.takeIf { it > 0 } ?: session.actualProfile?.size?.width
            ?: session.settings.width
            val displayHeight =
                session.actualOutputHeight.takeIf { it > 0 } ?: session.actualProfile?.size?.height
                ?: session.settings.height
            "<div class='card'><h2>${builtInHttpName(session)} <span class='pill'>$status</span></h2><p>${displayWidth}x$displayHeight@${
                builtInFpsLabel(
                    session
                )
            }, ${builtInEncodingLabel(session)}</p><a href='$streamPath'>Direct Stream</a></div>"
        }.ifBlank { "<div class='card'>No built-in cameras are exposed by Camera2.</div>" }
        return page("Built-in Cameras", items)
    }

    private fun builtInEncodingLabel(session: BuiltInCameraSession): String {
        val profile = session.actualProfile ?: return session.actualEncoding
        val codec = profile.videoCodec?.label ?: return session.actualEncoding
        val streamMode = if (profile.constrainedHighSpeed) "High Speed" else "Hardware"
        return "$streamMode HTTP MPEG-TS($codec) @ ${builtInFpsLabel(session)}fps"
    }

    private fun currentUvcDisplayFormat(session: CameraSession): String {
        if (session.isStreaming) return session.streamFormat
        val entry = session.supportedFormats.split(";")
            .filter { it.isNotBlank() }
            .getOrNull(session.selectedResPos)
            ?: return "MJPG"
        return entry.substringBefore(':').substringBefore('|')
    }

    private fun builtInFpsLabel(session: BuiltInCameraSession): String {
        val actualFps = session.actualOutputFps
        if (session.isStreaming && actualFps > 0.05) {
            val rounded = kotlin.math.round(actualFps).toInt()
            return if (kotlin.math.abs(actualFps - rounded) < 0.05) {
                rounded.toString()
            } else {
                String.format(Locale.US, "%.1f", actualFps)
            }
        }
        return session.actualProfile?.fpsLabel ?: session.settings.fps.toString()
    }

    private fun builtInHttpName(session: BuiltInCameraSession): String {
        return when (session.facing) {
            BuiltInFacing.BACK -> "Back Camera"
            BuiltInFacing.FRONT -> "Front Camera"
            BuiltInFacing.UNKNOWN -> session.displayName
        }
    }

    external fun lockBuffer(fd: Int): Boolean
    external fun unlockBuffer(fd: Int)
    external fun attachServiceCallback()
    external fun detachServiceCallback()
    external fun getDeviceSupportedFormats(fd: Int): String
    external fun startUVC(fd: Int, buffer: ByteBuffer, width: Int, height: Int, fps: Int, format: String): Boolean
    external fun stopUVC(fd: Int)
    external fun releaseUVC(fd: Int)
}
