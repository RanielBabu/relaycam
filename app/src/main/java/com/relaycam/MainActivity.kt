package com.relaycam

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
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
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {
    private val http = OkHttpClient()
    private val peers = ConcurrentHashMap<String, PeerConnection>()
    private lateinit var status: TextView
    private lateinit var tally: TextView
    private lateinit var address: EditText
    private lateinit var phoneId: EditText
    private lateinit var preview: SurfaceViewRenderer
    private lateinit var peakingOverlay: FocusPeakingOverlayView
    private var socket: WebSocket? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: NativeCameraCapturer? = null
    private var selectedCamera: String? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var egl: EglBase? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var started = false
    private var tallyClient: ObsTallyClient? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 24, 20, 16) }
        address = EditText(this).apply { hint = "Studio address (e.g. 192.168.1.20:8080)"; setSingleLine() }
        phoneId = EditText(this).apply { setText("phone-1"); hint = "Phone ID"; setSingleLine() }
        status = TextView(this).apply { text = "Offline"; textSize = 18f; gravity = Gravity.CENTER_VERTICAL }
        tally = TextView(this).apply { text = "Tally: Unknown"; textSize = 18f; gravity = Gravity.CENTER_VERTICAL }
        preview = SurfaceViewRenderer(this)
        val previewFrame = FrameLayout(this)
        peakingOverlay = FocusPeakingOverlayView(this)
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        previewFrame.addView(peakingOverlay, FrameLayout.LayoutParams(-1, -1))
        layout.addView(address, ViewGroup.LayoutParams(-1, -2))
        layout.addView(phoneId, ViewGroup.LayoutParams(-1, -2))
        layout.addView(status, ViewGroup.LayoutParams(-1, 56))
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
        setContentView(layout)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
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
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { runOnUiThread { status.text = "Offline · ${t.message ?: "connection failed"}" } }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { runOnUiThread { status.text = "Offline" } }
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
            "profile" -> if (value is String) activeCapturer.applyProfile(value, result)
                else result(NativeCameraCapturer.Result("failed", reason = "Profile ID must be a string"))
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

    private fun createOffer(viewer: String) {
        if (peers.containsKey(viewer)) return
        val iceServers = listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                socket?.send(JSONObject().put("type", "ice").put("viewer", viewer).put("candidate", JSONObject().put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex).put("candidate", candidate.sdp)).toString())
            }
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) { runOnUiThread { status.text = when (state) { PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> "Connected · sending to $viewer"; PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> "Offline · receiver $state"; else -> "Connecting · $state" } } }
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
        videoTrack?.let { peer.addTrack(it, listOf("relaycam")) }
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
        socket?.send(JSONObject().put("type", "stop").toString())
        started = false
        stopMedia()
        socket?.close(1000, "feed stopped")
        socket = null
        tallyClient?.disconnect(); tallyClient = null
        runOnUiThread { status.text = "Offline · feed stopped" }
    }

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
