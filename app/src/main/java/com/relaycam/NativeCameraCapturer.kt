package com.relaycam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Camera2 capture source with request/result control tied to the same session as the WebRTC feed. */
class NativeCameraCapturer(private val context: Context) : VideoCapturer {
    data class Result(val status: String, val applied: Any? = null, val confirmed: Boolean = false, val reason: String? = null)

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val lock = Any()
    private var observer: CapturerObserver? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private var cameraId: String? = null
    private var width = 1280
    private var height = 720
    private var fps = 30
    private var zoomRatio = 1f
    private var manualFocusDistance: Float? = null
    private var afMode = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
    private var focusRegion: MeteringPoint? = null
    private var captureStarted = false
    private val stopping = AtomicBoolean(false)
    private val captureFrameTimestamps = ArrayDeque<Long>()
    private val captureFrameLock = Any()
    private var lastCaptureObservedAtNanos = 0L

    private data class MeteringPoint(val x: Float, val y: Float)

    override fun initialize(surfaceTextureHelper: SurfaceTextureHelper, context: Context, capturerObserver: CapturerObserver) {
        textureHelper = surfaceTextureHelper
        observer = capturerObserver
        surfaceTextureHelper.startListening { frame: VideoFrame ->
            synchronized(captureFrameLock) {
                val timestamp = frame.timestampNs
                if (captureFrameTimestamps.isNotEmpty() && timestamp <= captureFrameTimestamps.last()) captureFrameTimestamps.clear()
                captureFrameTimestamps.addLast(timestamp)
                lastCaptureObservedAtNanos = SystemClock.elapsedRealtimeNanos()
                val cutoff = timestamp - 3_000_000_000L
                while (captureFrameTimestamps.size > 2 && captureFrameTimestamps.first() < cutoff) captureFrameTimestamps.removeFirst()
            }
            capturerObserver.onFrameCaptured(frame)
        }
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (camera != null || thread != null) return
        this.width = width
        this.height = height
        this.fps = framerate
        stopping.set(false)
        val cameraThread = HandlerThread("RelayCamCamera2").apply { start() }
        thread = cameraThread
        handler = Handler(cameraThread.looper)
        val initialCamera = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.firstOrNull()
        if (initialCamera == null) { observer?.onCapturerStarted(false); stopCapture(); return }
        openCamera(initialCamera)
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        val characteristics = cameraId?.let { cameraManager.getCameraCharacteristics(it) } ?: return
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map?.getOutputSizes(SurfaceTexture::class.java)?.none { it.width == width && it.height == height } == true) return
        this.width = width; this.height = height; this.fps = framerate
        textureHelper?.setTextureSize(width, height)
        handler?.post {
            val activeCamera = camera ?: return@post
            session?.close(); session = null
            surface?.release(); surface = null
            createPreviewSession(activeCamera, null)
        }
    }

    fun applyProfile(id: String, callback: (Result) -> Unit) {
        val selectedId = cameraId ?: return callback(Result("failed", reason = "Camera is not running"))
        val characteristics = cameraManager.getCameraCharacteristics(selectedId)
        val profile = supportedProfiles(selectedId).firstOrNull { it.optString("id") == id }
            ?: return callback(Result("failed", reason = "Profile is not supported by this camera"))
        val targetWidth = profile.getInt("width"); val targetHeight = profile.getInt("height"); val targetFps = profile.getInt("fps")
        val activeCamera = camera ?: return callback(Result("failed", reason = "Camera is not running"))
        val previousWidth = width; val previousHeight = height; val previousFps = fps
        synchronized(captureFrameLock) {
            captureFrameTimestamps.clear()
            lastCaptureObservedAtNanos = 0L
        }
        width = targetWidth; height = targetHeight; fps = targetFps
        textureHelper?.setTextureSize(targetWidth, targetHeight)
        val currentHandler = handler ?: return callback(Result("failed", reason = "Camera is not running"))
        currentHandler.post {
            session?.close(); session = null
            surface?.release(); surface = null
            createPreviewSession(activeCamera) { configured ->
                if (configured) callback(Result("applied", id, true))
                else {
                    width = previousWidth; height = previousHeight; fps = previousFps
                    textureHelper?.setTextureSize(previousWidth, previousHeight)
                    createPreviewSession(activeCamera) {
                        callback(Result("failed", reason = "Camera could not configure profile $id"))
                    }
                }
            }
        }
    }

    private fun supportedProfiles(id: String): List<JSONObject> {
        val c = cameraManager.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return emptyList()
        val rates = (c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()).map { it.upper }.distinct()
        return sizes.filter { it.width <= 1920 && it.height <= 1080 }.flatMap { size ->
            val minFrameDuration = runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, size) }.getOrDefault(0L)
            val maxOutputFps = if (minFrameDuration > 0L) (1_000_000_000L / minFrameDuration).toInt() else Int.MAX_VALUE
            rates.filter { it <= maxOutputFps }.map { fps ->
            JSONObject().put("id", "${size.width}x${size.height}@$fps").put("width", size.width).put("height", size.height).put("fps", fps)
            }
        }.distinctBy { it.getString("id") }
    }

    fun videoMetadata(): JSONObject {
        val measuredFps = synchronized(captureFrameLock) {
            val sampleIsFresh = lastCaptureObservedAtNanos > 0L &&
                SystemClock.elapsedRealtimeNanos() - lastCaptureObservedAtNanos <= 2_000_000_000L
            if (!sampleIsFresh || captureFrameTimestamps.size < 2) null else {
                val elapsed = captureFrameTimestamps.last() - captureFrameTimestamps.first()
                if (elapsed <= 0L) null else (captureFrameTimestamps.size - 1) * 1_000_000_000.0 / elapsed
            }
        }
        val profile = JSONObject().put("width", width).put("height", height)
            .put("fps", measuredFps ?: JSONObject.NULL).put("requestedFps", fps)
        return JSONObject().put("capture", profile)
    }

    private fun openCamera(id: String, onReady: ((Boolean) -> Unit)? = null) {
        val currentHandler = handler ?: run { onReady?.invoke(false); return }
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            observer?.onCapturerStarted(false)
            onReady?.invoke(false)
            return
        }
        try {
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    cameraId = id
                    createPreviewSession(device, onReady)
                }
                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (camera === device) camera = null
                    observer?.onCapturerStarted(false)
                }
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (camera === device) camera = null
                    observer?.onCapturerStarted(false)
                    onReady?.invoke(false)
                }
            }, currentHandler)
        } catch (error: Exception) {
            observer?.onCapturerStarted(false)
            onReady?.invoke(false)
        }
    }

    private fun createPreviewSession(device: CameraDevice, onReady: ((Boolean) -> Unit)?) {
        val helper = textureHelper ?: run { onReady?.invoke(false); return }
        try {
            val characteristics = cameraManager.getCameraCharacteristics(device.id)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val requested = map?.getOutputSizes(SurfaceTexture::class.java)?.minByOrNull { size ->
                abs(size.width - width) + abs(size.height - height)
            } ?: Size(width, height)
            helper.setTextureSize(requested.width, requested.height)
            helper.setFrameRotation(characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            val output = Surface(helper.surfaceTexture)
            surface = output
            device.createCaptureSession(listOf(output), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(captureSession: CameraCaptureSession) {
                    if (stopping.get()) { captureSession.close(); return }
                    session = captureSession
                    try {
                        requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(output)
                            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)))
                            val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
                            afMode = when {
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in modes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                CaptureRequest.CONTROL_AF_MODE_AUTO in modes -> CaptureRequest.CONTROL_AF_MODE_AUTO
                                else -> CaptureRequest.CONTROL_AF_MODE_OFF
                            }
                            set(CaptureRequest.CONTROL_AF_MODE, afMode)
                            applyZoom(this, characteristics, zoomRatio)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        }
                        updateRepeating { result ->
                            if (result != null && !captureStarted) {
                                captureStarted = true
                                observer?.onCapturerStarted(true)
                            }
                            onReady?.invoke(result != null)
                        }
                    } catch (error: Exception) {
                        if (!captureStarted) observer?.onCapturerStarted(false)
                        onReady?.invoke(false)
                    }
                }
                override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                    captureSession.close()
                    if (!captureStarted) observer?.onCapturerStarted(false)
                    onReady?.invoke(false)
                }
            }, handler)
        } catch (error: Exception) {
            if (!captureStarted) observer?.onCapturerStarted(false)
            onReady?.invoke(false)
        }
    }

    private fun fpsRange(ranges: Array<Range<Int>>?): Range<Int>? = ranges
        ?.filter { it.upper == fps }
        ?.minByOrNull { it.upper - it.lower }

    private fun updateRepeating(onResult: ((TotalCaptureResult?) -> Unit)? = null) {
        val captureSession = session ?: return onResult?.invoke(null) ?: Unit
        val request = requestBuilder?.build() ?: return onResult?.invoke(null) ?: Unit
        try {
            captureSession.setRepeatingRequest(request, object : CameraCaptureSession.CaptureCallback() {
                private var reported = false
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    if (!reported && onResult != null) { reported = true; onResult(result) }
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
                    if (!reported && onResult != null) { reported = true; onResult(null) }
                }
            }, handler)
        } catch (_: Exception) { onResult?.invoke(null) }
    }

    fun cameraCapabilities(): JSONObject {
        val cameras = JSONArray()
        cameraManager.cameraIdList.forEach { id ->
            val c = cameraManager.getCameraCharacteristics(id)
            val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val focalLengths = JSONArray((c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: floatArrayOf()).map { it.toDouble() })
            val zoomRange = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            val maxZoom = zoomRange?.upper ?: (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
            val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val sensitivityRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val aeModes = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
            val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            val profiles = JSONArray().apply { supportedProfiles(id).forEach { put(it) } }
            cameras.put(JSONObject()
                .put("id", id)
                .put("facing", if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) "front" else "back")
                .put("focalLengthsMm", focalLengths)
                .put("physicalLenses", JSONArray().apply { c.physicalCameraIds.forEach { put(it) } })
                .put("physicalLensSelectionAvailable", false)
                .put("zoom", JSONObject().put("available", maxZoom > 1f).put("min", zoomRange?.lower ?: 1f).put("max", maxZoom).put("type", if (c.physicalCameraIds.size > 1) "unknown" else "sensor"))
                .put("autofocus", afModes.any { it != CaptureRequest.CONTROL_AF_MODE_OFF })
                .put("focusLock", CaptureRequest.CONTROL_AF_MODE_AUTO in afModes)
                .put("manualFocus", minFocus > 0f)
                .put("minFocusDistanceDiopters", minFocus)
                .put("tapToFocus", (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0)
                .put("exposure", JSONObject()
                    .put("available", sensitivityRange != null && exposureRange != null && CaptureRequest.CONTROL_AE_MODE_OFF in aeModes)
                    .put("auto", CaptureRequest.CONTROL_AE_MODE_ON in aeModes)
                    .put("isoMin", sensitivityRange?.lower ?: JSONObject.NULL)
                    .put("isoMax", sensitivityRange?.upper ?: JSONObject.NULL)
                    .put("exposureTimeMinNs", exposureRange?.lower ?: JSONObject.NULL)
                    .put("exposureTimeMaxNs", exposureRange?.upper ?: JSONObject.NULL)
                    .put("manual", sensitivityRange != null && exposureRange != null && CaptureRequest.CONTROL_AE_MODE_OFF in aeModes))
                .put("whiteBalance", JSONObject()
                    .put("auto", CaptureRequest.CONTROL_AWB_MODE_AUTO in awbModes)
                    .put("manual", CaptureRequest.CONTROL_AWB_MODE_OFF in awbModes)
                    .put("temperatureMin", if (CaptureRequest.CONTROL_AWB_MODE_OFF in awbModes) 2000 else JSONObject.NULL)
                    .put("temperatureMax", if (CaptureRequest.CONTROL_AWB_MODE_OFF in awbModes) 9000 else JSONObject.NULL))
                .put("profiles", profiles)
                .put("activeProfile", "${width}x${height}@$fps"))
        }
        return JSONObject().put("cameras", cameras).put("selectedCamera", cameraId)
    }

    fun selectCamera(id: String, callback: (Result) -> Unit) {
        val currentHandler = handler ?: return callback(Result("failed", reason = "Camera is not running"))
        currentHandler.post {
            if (id !in cameraManager.cameraIdList) return@post callback(Result("failed", reason = "Camera is unavailable"))
            if (id == cameraId) return@post callback(Result("applied", id, true))
            val nextSession = session
            val nextCamera = camera
            nextSession?.close(); nextCamera?.close(); surface?.release()
            session = null; camera = null; surface = null; requestBuilder = null
            openCamera(id) { configured ->
                callback(if (configured && cameraId == id && session != null) Result("applied", id, true) else Result("failed", reason = "Camera could not be opened"))
            }
        }
    }

    fun setZoom(value: Float, callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        if (!value.isFinite()) return@withCamera Result("failed", reason = "Zoom must be a finite number")
        val range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val maxZoom = range?.upper ?: (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
        val minZoom = range?.lower ?: 1f
        if (maxZoom <= 1f) return@withCamera Result("failed", reason = "Zoom is unsupported")
        val actual = value.coerceIn(minZoom, maxZoom)
        applyZoom(requestBuilder!!, characteristics, actual)
        zoomRatio = actual
        updateRepeating { result ->
            val reported = result?.get(CaptureResult.CONTROL_ZOOM_RATIO)
                ?: result?.get(CaptureResult.SCALER_CROP_REGION)?.let { crop ->
                    val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (active == null || crop.width() == 0) null else active.width().toFloat() / crop.width()
                }
            callback(Result("applied", reported ?: actual, reported != null))
        }
        null
    }

    fun setAutomaticExposure(callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
        if (CaptureRequest.CONTROL_AE_MODE_ON !in modes) return@withCamera Result("failed", reason = "Automatic exposure is unsupported")
        requestBuilder!!.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        requestBuilder!!.set(CaptureRequest.SENSOR_SENSITIVITY, null)
        requestBuilder!!.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null)
        updateRepeating { result -> callback(Result("applied", "auto", result?.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_ON)) }
        null
    }

    fun setManualExposure(iso: Int, exposureTimeNs: Long, callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val timeRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
        if (isoRange == null || timeRange == null || CaptureRequest.CONTROL_AE_MODE_OFF !in modes)
            return@withCamera Result("failed", reason = "Manual exposure is unsupported")
        if (iso <= 0 || exposureTimeNs <= 0) return@withCamera Result("failed", reason = "ISO and exposure time must be positive")
        val actualIso = iso.coerceIn(isoRange.lower, isoRange.upper)
        val actualTime = exposureTimeNs.coerceIn(timeRange.lower, timeRange.upper)
        requestBuilder!!.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        requestBuilder!!.set(CaptureRequest.SENSOR_SENSITIVITY, actualIso)
        requestBuilder!!.set(CaptureRequest.SENSOR_EXPOSURE_TIME, actualTime)
        updateRepeating { result ->
            val appliedIso = result?.get(CaptureResult.SENSOR_SENSITIVITY)
            val appliedTime = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val confirmed = appliedIso != null && appliedTime != null
            val applied = if (confirmed) JSONObject().put("iso", appliedIso).put("exposureTimeNs", appliedTime) else null
            callback(Result("applied", applied, confirmed))
        }
        null
    }

    fun setAutomaticWhiteBalance(callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        if (CaptureRequest.CONTROL_AWB_MODE_AUTO !in modes) return@withCamera Result("failed", reason = "Automatic white balance is unsupported")
        requestBuilder!!.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        requestBuilder!!.set(CaptureRequest.COLOR_CORRECTION_GAINS, null)
        requestBuilder!!.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
        updateRepeating { result -> callback(Result("applied", "auto", result?.get(CaptureResult.CONTROL_AWB_MODE) == CaptureResult.CONTROL_AWB_MODE_AUTO)) }
        null
    }

    fun setManualWhiteBalance(temperature: Int, callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        if (CaptureRequest.CONTROL_AWB_MODE_OFF !in modes) return@withCamera Result("failed", reason = "Manual white balance is unsupported")
        if (temperature !in 2000..9000) return@withCamera Result("failed", reason = "White balance temperature must be between 2000 and 9000 K")
        val red = (temperature / 6500f).coerceIn(0.5f, 2.5f)
        val blue = (6500f / temperature).coerceIn(0.5f, 2.5f)
        val gains = android.hardware.camera2.params.RggbChannelVector(red, 1f, 1f, blue)
        requestBuilder!!.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        requestBuilder!!.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        requestBuilder!!.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
        updateRepeating { result ->
            val applied = result?.get(CaptureResult.COLOR_CORRECTION_GAINS)
            callback(Result("applied", applied?.let { JSONObject().put("red", it.red).put("greenEven", it.greenEven).put("greenOdd", it.greenOdd).put("blue", it.blue) }, applied != null))
        }
        null
    }

    fun setAutofocus(callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val mode = when {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in modes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            CaptureRequest.CONTROL_AF_MODE_AUTO in modes -> CaptureRequest.CONTROL_AF_MODE_AUTO
            else -> return@withCamera Result("failed", reason = "Autofocus is unsupported")
        }
        afMode = mode; manualFocusDistance = null
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_MODE, mode)
        requestBuilder!!.set(CaptureRequest.LENS_FOCUS_DISTANCE, null)
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
        updateRepeating { result ->
            val appliedMode = result?.get(CaptureResult.CONTROL_AF_MODE)
            callback(Result("applied", "autofocus", appliedMode == mode))
        }
        null
    }

    fun lockFocus(callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        if (CaptureRequest.CONTROL_AF_MODE_AUTO !in modes) return@withCamera Result("failed", reason = "Focus lock is unsupported")
        afMode = CaptureRequest.CONTROL_AF_MODE_AUTO
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        captureOnce(callback) { result ->
            val state = result?.get(CaptureResult.CONTROL_AF_STATE)
            callback(if (result == null) Result("failed", reason = "No camera result received") else Result("applied", afStateName(state), state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
        }
        null
    }

    fun setManualFocus(distance: Float, callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        if (!distance.isFinite()) return@withCamera Result("failed", reason = "Focus distance must be a finite number")
        val maxDistance = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (maxDistance <= 0f || CaptureRequest.CONTROL_AF_MODE_OFF !in (characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()))
            return@withCamera Result("failed", reason = "Manual focus is unsupported")
        val actual = distance.coerceIn(0f, maxDistance)
        afMode = CaptureRequest.CONTROL_AF_MODE_OFF
        manualFocusDistance = actual
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        requestBuilder!!.set(CaptureRequest.LENS_FOCUS_DISTANCE, actual)
        updateRepeating { result ->
            val applied = result?.get(CaptureResult.LENS_FOCUS_DISTANCE)
            callback(Result("applied", applied ?: actual, applied != null))
        }
        null
    }

    fun tapToFocus(x: Float, y: Float, callback: (Result) -> Unit) = withCamera(callback) { characteristics ->
        if (!x.isFinite() || !y.isFinite()) return@withCamera Result("failed", reason = "Focus point must contain finite coordinates")
        val regions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (regions <= 0 || active == null || CaptureRequest.CONTROL_AF_MODE_AUTO !in modes)
            return@withCamera Result("failed", reason = "Tap-to-focus is unsupported")
        val (px, py) = when ((characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) % 360) {
            90 -> y.coerceIn(0f, 1f) to (1f - x.coerceIn(0f, 1f))
            180 -> (1f - x.coerceIn(0f, 1f)) to (1f - y.coerceIn(0f, 1f))
            270 -> (1f - y.coerceIn(0f, 1f)) to x.coerceIn(0f, 1f)
            else -> x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
        }
        val zoomCropWidth = (active.width() / zoomRatio).toInt()
        val zoomCropHeight = (active.height() / zoomRatio).toInt()
        val cropLeft = active.left + (active.width() - zoomCropWidth) / 2
        val cropTop = active.top + (active.height() - zoomCropHeight) / 2
        val cx = (cropLeft + px * zoomCropWidth).toInt(); val cy = (cropTop + py * zoomCropHeight).toInt()
        val half = max(1, min(zoomCropWidth, zoomCropHeight) / 12)
        val rect = Rect(max(active.left, cx - half), max(active.top, cy - half), min(active.right, cx + half), min(active.bottom, cy + half))
        afMode = CaptureRequest.CONTROL_AF_MODE_AUTO
        focusRegion = MeteringPoint(px, py)
        manualFocusDistance = null
        requestBuilder!!.set(CaptureRequest.LENS_FOCUS_DISTANCE, null)
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(android.hardware.camera2.params.MeteringRectangle(rect, 1000)))
        requestBuilder!!.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        captureOnce(callback) { result ->
            val state = result?.get(CaptureResult.CONTROL_AF_STATE)
            callback(if (result == null) Result("failed", reason = "No camera result received") else Result("applied", JSONObject().put("x", px).put("y", py).put("state", afStateName(state)), state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
        }
        null
    }

    private fun afStateName(state: Int?): String = when (state) {
        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "focused"
        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "not-focused"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "focused"
        CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "not-focused"
        else -> "unknown"
    }

    private fun applyZoom(builder: CaptureRequest.Builder, characteristics: CameraCharacteristics, value: Float) {
        if (android.os.Build.VERSION.SDK_INT >= 30 && characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, value)
        else {
            val active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val ratio = value.coerceAtLeast(1f)
            val cropWidth = (active.width() / ratio).toInt(); val cropHeight = (active.height() / ratio).toInt()
            val left = active.left + (active.width() - cropWidth) / 2; val top = active.top + (active.height() - cropHeight) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropWidth, top + cropHeight))
        }
    }

    private fun withCamera(callback: (Result) -> Unit, action: (CameraCharacteristics) -> Result?) {
        val currentHandler = handler ?: return callback(Result("failed", reason = "Camera is not running"))
        currentHandler.post {
            val id = cameraId ?: return@post callback(Result("failed", reason = "Camera is not ready"))
            try {
                val result = action(cameraManager.getCameraCharacteristics(id))
                if (result != null) callback(result)
            } catch (error: Exception) { callback(Result("failed", reason = error.message ?: "Camera command failed")) }
        }
    }

    private fun captureOnce(callback: (Result) -> Unit, complete: (TotalCaptureResult?) -> Unit) {
        val captureSession = session ?: return callback(Result("failed", reason = "Camera is not ready"))
        try {
            val request = requestBuilder!!.build()
            captureSession.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) = complete(result)
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) = callback(Result("failed", reason = failure.reason.toString()))
            }, handler)
            requestBuilder!!.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            updateRepeating()
        } catch (error: Exception) { callback(Result("failed", reason = error.message ?: "Camera command failed")) }
    }

    override fun stopCapture() {
        stopping.set(true)
        val done = java.util.concurrent.CountDownLatch(1)
        handler?.post {
            try { session?.stopRepeating() } catch (_: Exception) {}
            session?.close(); session = null
            camera?.close(); camera = null
            surface?.release(); surface = null
            requestBuilder = null
            if (captureStarted) observer?.onCapturerStopped()
            captureStarted = false
            done.countDown()
        }
        if (thread != null) {
            try { done.await(2, java.util.concurrent.TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            thread?.quitSafely(); thread = null; handler = null
        }
    }

    override fun dispose() { stopCapture(); textureHelper?.stopListening(); textureHelper = null; observer = null }
    override fun isScreencast() = false

    companion object {
        fun defaultCameraId(context: Context): String? {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: manager.cameraIdList.firstOrNull()
        }
    }
}
