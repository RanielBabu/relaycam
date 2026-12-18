package com.relaycam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val http = OkHttpClient()
    private val peers = ConcurrentHashMap<String, PeerConnection>()
    private lateinit var status: TextView
    private lateinit var reconnectStatus: TextView
    private lateinit var tally: TextView
    private lateinit var address: EditText
    private lateinit var phoneId: EditText
    private lateinit var preview: SurfaceViewRenderer
    private lateinit var peakingOverlay: FocusPeakingOverlayView
    private var socket: WebSocket? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: NativeCameraCapturer? = null
    private var selectedCamera: String? = null
    private var activeProfileId: String? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var egl: EglBase? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var started = false
    private var manuallyStopped = false
    private var appInBackground = false
    private var recoveryFailed = false
    private var retryCount = 0
    private var retryWindowStartedAt = 0L
    private val retryHandler = Handler(Looper.getMainLooper())
    private var retryRunnable: Runnable? = null
    private var reminderRunnable: Runnable? = null
    private var failureDialog: AlertDialog? = null
    private val notificationId = 2020
    private var tallyClient: ObsTallyClient? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 24, 20, 16) }
        address = EditText(this).apply { hint = "Studio address (e.g. 192.168.1.20:8080)"; setSingleLine() }
        phoneId = EditText(this).apply { setText("phone-1"); hint = "Phone ID"; setSingleLine() }
        status = TextView(this).apply { text = "Offline"; textSize = 18f; gravity = Gravity.CENTER_VERTICAL }
        reconnectStatus = TextView(this).apply { text = ""; textSize = 14f; gravity = Gravity.CENTER_VERTICAL }
        tally = TextView(this).apply { text = "Tally: Unknown"; textSize = 18f; gravity = Gravity.CENTER_VERTICAL }
        preview = SurfaceViewRenderer(this)
        val previewFrame = FrameLayout(this)
        peakingOverlay = FocusPeakingOverlayView(this)
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        previewFrame.addView(peakingOverlay, FrameLayout.LayoutParams(-1, -1))
        layout.addView(address, ViewGroup.LayoutParams(-1, -2))
        layout.addView(phoneId, ViewGroup.LayoutParams(-1, -2))
        layout.addView(status, ViewGroup.LayoutParams(-1, 56))
        layout.addView(reconnectStatus, ViewGroup.LayoutParams(-1, 36))
        layout.addView(tally, ViewGroup.LayoutParams(-1, 48))
        layout.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        layout.addView(Button(this).apply {
            text = "Enable focus peaking"
            setOnClickListener {
                val enabled = peakingOverlay.toggle()
                text = if (enabled) "Disable focus peaking" else "Enable focus peaking"
                contentDescription = text
            }
        }, ViewGroup.LayoutParams(-1, -2))
        layout.addView(Button(this).apply { text = "Start feed"; setOnClickListener { if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startFeed() else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1) } }, ViewGroup.LayoutParams(-1, -2))
        layout.addView(Button(this).apply { text = "Stop feed"; setOnClickListener { stopFeed() } }, ViewGroup.LayoutParams(-1, -2))
        layout.addView(Button(this).apply { text = "Retry feed"; setOnClickListener { manualRetry() } }, ViewGroup.LayoutParams(-1, -2))
        setContentView(layout)
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 2) return
        if (requestCode == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startFeed()
        else status.text = "Camera permission denied"
    }

    private fun startFeed() {
        if (started) return
        val host = address.text.toString().trim().removePrefix("http://").removeSuffix("/")
        val id = phoneId.text.toString().trim()
        if (host.isBlank() || id.isBlank()) { status.text = "Enter Studio address and phone ID"; return }
        try {
            started = true
            manuallyStopped = false
            retryCount = 0
            retryWindowStartedAt = 0L
            clearFailureState()
            status.text = "Starting camera…"
            egl = EglBase.create()
            preview.init(egl!!.eglBaseContext, null)
            preview.setMirror(false)
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions())
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl!!.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl!!.eglBaseContext))
                .createPeerConnectionFactory()
            val camera = NativeCameraCapturer.defaultCameraId(this) ?: error("No camera is available")
            selectedCamera = camera
            capturer = NativeCameraCapturer(this)
            textureHelper = SurfaceTextureHelper.create("CaptureThread", egl!!.eglBaseContext)
            val source = factory!!.createVideoSource(false)
            videoSource = source
            capturer!!.initialize(textureHelper!!, this, source.capturerObserver)
            capturer!!.startCapture(1280, 720, 30)
            videoTrack = factory!!.createVideoTrack("relaycam-video", source).also { it.addSink(preview); it.addSink(peakingOverlay) }
            socket = http.newWebSocket(Request.Builder().url("ws://$host/?role=phone&id=$id").build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sendCameraCapabilities()
                    runOnUiThread { status.text = "Camera on · waiting for receiver" }
                }
                override fun onMessage(webSocket: WebSocket, text: String) { handleSignal(JSONObject(text)) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { runOnUiThread { if (socket === webSocket) { status.text = "Offline · ${t.message ?: "connection failed"}"; scheduleReconnect() } } }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { runOnUiThread { if (socket === webSocket && started && !manuallyStopped) { status.text = "Offline"; scheduleReconnect() } } }
            })
        } catch (e: Exception) {
            started = false
            stopMedia()
            status.text = "Could not start camera: ${e.message}"
        }
    }

    private fun sendCameraCapabilities() {
        val capabilities = capturer?.cameraCapabilities() ?: return
        capabilities.put("type", "camera-capabilities")
        socket?.send(capabilities.toString())
    }

    private fun handleCameraCommand(message: JSONObject) {
        val commandId = message.optString("commandId")
        val control = message.optString("control")
        val value = message.opt("value")
        val result: (NativeCameraCapturer.Result) -> Unit = { outcome ->
            val response = JSONObject().put("type", "camera-result").put("commandId", commandId)
                .put("status", outcome.status).put("control", control).put("confirmed", outcome.confirmed)
            if (message.has("value")) response.put("requested", message.get("value"))
            if (control == "tap-focus") response.put("requested", JSONObject().put("x", message.optDouble("x")).put("y", message.optDouble("y")))
            outcome.applied?.let { response.put("applied", it) }
            outcome.reason?.let { response.put("reason", it) }
            socket?.send(response.toString())
        }
        val activeCapturer = capturer
        if (activeCapturer == null) {
            result(NativeCameraCapturer.Result("failed", reason = "Camera is not running"))
            return
        }
        when (control) {
            "profile" -> if (value is String) activeCapturer.applyProfile(value) { captureResult ->
                if (captureResult.status != "applied") result(captureResult)
                else applyVideoProfile(value, result)
            } else result(NativeCameraCapturer.Result("failed", reason = "Profile ID must be a string"))
            "camera" -> if (value is String) activeCapturer.selectCamera(value) { selected ->
                if (selected.status == "applied") {
                    selectedCamera = value
                    sendCameraCapabilities()
                }
                result(selected)
            } else result(NativeCameraCapturer.Result("failed", reason = "Camera ID must be a string"))
            "zoom" -> activeCapturer.setZoom(message.optDouble("value", Double.NaN).toFloat(), result)
            "autofocus" -> activeCapturer.setAutofocus(result)
            "focus-lock" -> activeCapturer.lockFocus(result)
            "manual-focus" -> activeCapturer.setManualFocus(message.optDouble("value", Double.NaN).toFloat(), result)
            "auto-exposure" -> activeCapturer.setAutomaticExposure(result)
            "manual-exposure" -> message.optJSONObject("value")?.let { exposure ->
                activeCapturer.setManualExposure(exposure.optInt("iso", -1), exposure.optLong("exposureTimeNs", -1), result)
            } ?: result(NativeCameraCapturer.Result("failed", reason = "Manual exposure requires ISO and exposure time"))
            "auto-white-balance" -> activeCapturer.setAutomaticWhiteBalance(result)
            "manual-white-balance" -> activeCapturer.setManualWhiteBalance(message.optInt("value", -1), result)
            "tap-focus" -> activeCapturer.tapToFocus(message.optDouble("x", Double.NaN).toFloat(), message.optDouble("y", Double.NaN).toFloat(), result)
            else -> result(NativeCameraCapturer.Result("failed", reason = "Unsupported camera control: $control"))
        }
    }

    private fun handleSignal(message: JSONObject) {
        val type = message.optString("type")
        if (type == "video-received" && message.optString("viewer") == "obs" &&
            message.optInt("width") > 0 && message.optInt("height") > 0 && message.optDouble("mediaTime", -1.0) >= 0.0) {
            runOnUiThread {
                retryCount = 0
                retryWindowStartedAt = 0L
                clearFailureState()
                reconnectStatus.text = ""
                status.text = "Connected · receiving fresh video"
            }
            return
        }
        if (type == "obs-config") {
            tallyClient?.disconnect()
            tallyClient = ObsTallyClient(http) { state -> runOnUiThread { tally.text = "Tally: $state" } }
            tallyClient?.connect(message.getString("address"), message.optString("password"), message.getString("sourceName"))
            return
        }
        if (type == "video-metadata-request") {
            val metadata = capturer?.videoMetadata() ?: return
            val sender = peers["studio"] ?: peers.values.firstOrNull()
            if (sender == null) sendVideoMetadata(metadata, JSONObject.NULL) else sender.getStats { report ->
                val encoded = report.statsMap.values.firstOrNull { stat ->
                    stat.type == "outbound-rtp" && stat.members["kind"] == "video"
                }?.let { stat ->
                    val members = stat.members
                    val width = (members["frameWidth"] as? Number)?.toInt()
                    val height = (members["frameHeight"] as? Number)?.toInt()
                    if (width != null && height != null) JSONObject().put("width", width).put("height", height)
                        .put("fps", (members["framesPerSecond"] as? Number)?.toDouble()) else JSONObject.NULL
                } ?: JSONObject.NULL
                sendVideoMetadata(metadata, encoded)
            }
            return
        }
        if (type == "camera-capabilities-request") { sendCameraCapabilities(); return }
        if (type == "camera-command") { handleCameraCommand(message); return }
        val viewer = message.optString("viewer")
        if (type == "viewer-ready" && viewer in listOf("studio", "obs")) {
            peers.remove(viewer)?.close()
            createOffer(viewer)
            return
        }
        val peer = peers[viewer] ?: return
        when (type) {
            "answer" -> peer.setRemoteDescription(sdpObserver, SessionDescription(SessionDescription.Type.ANSWER, message.getString("sdp")))
            "ice" -> message.optJSONObject("candidate")?.let { peer.addIceCandidate(IceCandidate(it.getString("sdpMid"), it.getInt("sdpMLineIndex"), it.getString("candidate"))) }
        }
    }

    private fun sendVideoMetadata(metadata: JSONObject, encoded: Any) {
        metadata.put("type", "video-metadata").put("encoded", encoded).put("received", JSONObject.NULL)
        socket?.send(metadata.toString())
    }

    private data class EncodedProfile(val viewer: String, val width: Int, val height: Int, val fps: Double?)

    private fun applyVideoProfile(profileId: String, callback: (NativeCameraCapturer.Result) -> Unit) {
        val match = Regex("^(\\d+)x(\\d+)@(\\d+)$").matchEntire(profileId)
            ?: return callback(NativeCameraCapturer.Result("failed", reason = "Invalid profile ID"))
        val width = match.groupValues[1].toInt()
        val height = match.groupValues[2].toInt()
        val fps = match.groupValues[3].toInt()
        val activePeers = peers.entries.toList()
        if (activePeers.isEmpty()) {
            activeProfileId = profileId
            callback(NativeCameraCapturer.Result("accepted", JSONObject().put("capture", profileId).put("encoded", JSONObject.NULL), false))
            return
        }

        val configured = activePeers.all { (_, peer) ->
            val sender = peer.senders.firstOrNull { it.track()?.kind() == "video" } ?: return@all false
            configureVideoSender(sender, width, height, fps)
        }
        if (!configured) {
            callback(NativeCameraCapturer.Result("failed", reason = "WebRTC encoder rejected the selected stream profile"))
            return
        }
        activeProfileId = profileId

        val startedAt = System.currentTimeMillis()
        val completed = AtomicBoolean(false)
        val verify = object : Runnable {
            override fun run() {
                val outputs = mutableListOf<EncodedProfile>()
                val remaining = java.util.concurrent.atomic.AtomicInteger(activePeers.size)
                activePeers.forEach { (viewer, peer) ->
                    peer.getStats { report ->
                        val stat = report.statsMap.values.firstOrNull {
                            it.type == "outbound-rtp" && it.members["kind"] == "video"
                        }
                        val members = stat?.members
                        val outWidth = (members?.get("frameWidth") as? Number)?.toInt()
                        val outHeight = (members?.get("frameHeight") as? Number)?.toInt()
                        val outFps = (members?.get("framesPerSecond") as? Number)?.toDouble()
                        if (outWidth != null && outHeight != null) synchronized(outputs) {
                            outputs.add(EncodedProfile(viewer, outWidth, outHeight, outFps))
                        }
                        if (remaining.decrementAndGet() == 0) {
                            val result = synchronized(outputs) { outputs.toList() }
                            val timedOut = System.currentTimeMillis() - startedAt >= 5_000
                            val capture = capturer?.videoMetadata()?.optJSONObject("capture")
                            val captureFps = capture?.takeUnless { it.isNull("fps") }?.optDouble("fps")
                            val captureMatches = captureFps?.let { (it.roundToInt() - fps).absoluteValue <= 1 } == true
                            val measurementsComplete = captureFps?.isFinite() == true && result.size == activePeers.size &&
                                result.all { it.fps?.isFinite() == true }
                            val encodedMatches = result.size == activePeers.size && result.all { output ->
                                    val dimensionsMatch = (output.width == width && output.height == height) ||
                                        (output.width == height && output.height == width)
                                    val fpsMatch = output.fps?.let { (it.roundToInt() - fps).absoluteValue <= 1 } == true
                                    dimensionsMatch && fpsMatch
                                }
                            if (measurementsComplete && (timedOut || (captureMatches && encodedMatches))) {
                                if (completed.compareAndSet(false, true)) {
                                    val encoded = JSONArray().apply { result.forEach { output ->
                                        put(JSONObject().put("viewer", output.viewer).put("width", output.width)
                                            .put("height", output.height).put("fps", output.fps ?: JSONObject.NULL))
                                    } }
                                    val applied = JSONObject().put("capture", profileId)
                                        .put("captureMeasured", capture ?: JSONObject.NULL).put("encoded", encoded)
                                    val exact = captureMatches && encodedMatches
                                    callback(NativeCameraCapturer.Result(if (exact) "applied" else "adjusted", applied, true))
                                }
                            } else if (timedOut && completed.compareAndSet(false, true)) {
                                val encoded = JSONArray().apply { result.forEach { output ->
                                    put(JSONObject().put("viewer", output.viewer).put("width", output.width)
                                        .put("height", output.height).put("fps", output.fps ?: JSONObject.NULL))
                                } }
                                callback(NativeCameraCapturer.Result("accepted", JSONObject().put("capture", profileId)
                                    .put("captureMeasured", capture ?: JSONObject.NULL).put("encoded", encoded), false))
                            } else if (!completed.get()) retryHandler.postDelayed(this, 500)
                        }
                    }
                }
            }
        }
        retryHandler.postDelayed(verify, 1_000)
    }

    private fun configureVideoSender(sender: RtpSender, width: Int, height: Int, fps: Int): Boolean {
        val parameters = sender.parameters
        val encoding = parameters.encodings.firstOrNull() ?: return false
        val targetBitrate = (width.toLong() * height * fps / 18L).toInt().coerceIn(500_000, 8_000_000)
        encoding.maxBitrateBps = targetBitrate
        encoding.maxFramerate = fps
        encoding.scaleResolutionDownBy = 1.0
        parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        return sender.setParameters(parameters)
    }

    private fun createOffer(viewer: String) {
        if (peers.containsKey(viewer)) return
        val iceServers = listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                socket?.send(JSONObject().put("type", "ice").put("viewer", viewer).put("candidate", JSONObject().put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex).put("candidate", candidate.sdp)).toString())
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) { runOnUiThread { status.text = when (state) { PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> "Connected · sending to $viewer"; PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> { scheduleReconnect(); "Offline · receiver $state" }; PeerConnection.IceConnectionState.DISCONNECTED -> { scheduleReconnect(); "Reconnecting · receiver interrupted" }; else -> "Connecting · $state" } } }
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: org.webrtc.DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver, streams: Array<out MediaStream>) {}
            override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {}
        }
        val peer = factory!!.createPeerConnection(iceServers, observer) ?: return
        peers[viewer] = peer
        videoTrack?.let {
            val sender = peer.addTrack(it, listOf("relaycam"))
            activeProfileId?.let { profile ->
                Regex("^(\\d+)x(\\d+)@(\\d+)$").matchEntire(profile)?.let { match ->
                    configureVideoSender(sender, match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
                }
            }
        }
        peer.createOffer(object : SdpObserver by sdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                peer.setLocalDescription(sdpObserver, description)
                socket?.send(JSONObject().put("type", "offer").put("viewer", viewer).put("sdp", description.description).toString())
            }
        }, org.webrtc.MediaConstraints())
    }

    private val sdpObserver = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) { runOnUiThread { status.text = "WebRTC error: $error" } }
        override fun onSetFailure(error: String) { runOnUiThread { status.text = "WebRTC error: $error" } }
    }

    private fun stopFeed() {
        if (!started) return
        manuallyStopped = true
        clearFailureState()
        reconnectStatus.text = ""
        socket?.send(JSONObject().put("type", "stop").toString())
        started = false
        stopMedia()
        socket?.close(1000, "feed stopped")
        socket = null
        tallyClient?.disconnect(); tallyClient = null
        runOnUiThread { status.text = "Offline · feed stopped" }
    }

    private fun manualRetry() {
        manuallyStopped = false
        if (!started) {
            startFeed()
            return
        }
        clearFailureState()
        retryCount = 0
        retryWindowStartedAt = System.currentTimeMillis()
        retryHandler.post { reconnectFeed() }
    }

    private fun scheduleReconnect() {
        if (!started || manuallyStopped || retryRunnable != null || failureDialog?.isShowing == true) return
        if (retryWindowStartedAt == 0L) retryWindowStartedAt = System.currentTimeMillis()
        if (retryCount >= 2 || System.currentTimeMillis() - retryWindowStartedAt >= 60_000) {
            showRecoveryFailure()
            return
        }
        reconnectStatus.text = "Reconnecting · attempt ${retryCount + 1} of 2"
        retryRunnable = Runnable {
            retryRunnable = null
            if (!started || manuallyStopped) return@Runnable
            if (System.currentTimeMillis() - retryWindowStartedAt >= 60_000 || retryCount >= 2) {
                showRecoveryFailure()
                return@Runnable
            }
            retryCount++
            reconnectFeed()
        }.also { retryHandler.postDelayed(it, 5_000) }
    }

    private fun reconnectFeed() {
        if (!started || manuallyStopped) return
        reconnectStatus.text = "Reconnecting · attempt $retryCount of 2"
        val oldSocket = socket
        socket = null
        oldSocket?.close(1001, "reconnecting")
        val host = address.text.toString().trim().removePrefix("http://").removeSuffix("/")
        val id = phoneId.text.toString().trim()
        socket = http.newWebSocket(Request.Builder().url("ws://$host/?role=phone&id=$id").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendCameraCapabilities()
                runOnUiThread { scheduleReconnect() }
            }
            override fun onMessage(webSocket: WebSocket, text: String) { handleSignal(JSONObject(text)) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { runOnUiThread { if (socket === webSocket) scheduleReconnect() } }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { runOnUiThread { if (socket === webSocket && started && !manuallyStopped) scheduleReconnect() } }
        })
        peers.values.forEach { it.close() }
        peers.clear()
    }

    private fun showRecoveryFailure() {
        recoveryFailed = true
        retryRunnable?.let(retryHandler::removeCallbacks)
        retryRunnable = null
        reconnectStatus.text = "Feed offline · retry needed"
        if (appInBackground) showSystemNotification()
        if (!appInBackground) showFailureDialog()
        scheduleReminder()
    }

    private fun showFailureDialog() {
        if (!recoveryFailed || failureDialog?.isShowing == true) return
        failureDialog?.dismiss()
        failureDialog = AlertDialog.Builder(this)
            .setTitle("Feed connection lost")
            .setMessage("RelayCam could not restore this phone feed. Retry when the network is available.")
            .setCancelable(true)
            .setPositiveButton("Retry") { _, _ -> manualRetry() }
            .setNegativeButton("Dismiss", null)
            .create().also { it.show() }
    }

    private fun scheduleReminder() {
        if (!started || manuallyStopped || reminderRunnable != null) return
        reminderRunnable = Runnable {
            reminderRunnable = null
            if (!started || manuallyStopped) return@Runnable
            if (appInBackground) showSystemNotification() else showRecoveryFailure()
            scheduleReminder()
        }.also { retryHandler.postDelayed(it, 120_000) }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("feed-recovery", "Feed recovery", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun showSystemNotification() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
            return
        }
        val intent = PendingIntent.getActivity(this, 0, android.content.Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) android.app.Notification.Builder(this, "feed-recovery") else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
        getSystemService(NotificationManager::class.java).notify(notificationId, notification.setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle("RelayCam feed offline").setContentText("Tap to retry phone feed ${phoneId.text}").setContentIntent(intent).setAutoCancel(true).build())
    }

    private fun clearFailureState() {
        recoveryFailed = false
        retryRunnable?.let(retryHandler::removeCallbacks)
        reminderRunnable?.let(retryHandler::removeCallbacks)
        retryRunnable = null
        reminderRunnable = null
        failureDialog?.dismiss()
        failureDialog = null
        getSystemService(NotificationManager::class.java).cancel(notificationId)
    }

    override fun onStop() { appInBackground = true; super.onStop() }
    override fun onResume() { super.onResume(); appInBackground = false; if (recoveryFailed) showFailureDialog() }

    private fun stopMedia() {
        peers.values.forEach { it.close() }; peers.clear()
        try { capturer?.stopCapture() } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        capturer?.dispose(); capturer = null
        selectedCamera = null
        videoTrack?.removeSink(peakingOverlay); videoTrack?.dispose(); videoTrack = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        factory?.dispose(); factory = null
        preview.release()
        egl?.release(); egl = null
    }

    override fun onDestroy() { stopFeed(); tallyClient?.disconnect(); super.onDestroy() }
}
