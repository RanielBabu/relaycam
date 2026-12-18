package com.relaycam

import android.util.Base64
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Phone-side OBS WebSocket v5 client. Tally is Unknown until a complete fresh snapshot arrives. */
class ObsTallyClient(
    private val http: OkHttpClient,
    private val onTally: (String) -> Unit
) {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var sourceName = ""
    @Volatile private var address = ""
    @Volatile private var password = ""
    @Volatile private var stopped = true
    private val handler = Handler(Looper.getMainLooper())
    private var reconnect: Runnable? = null
    private val pending = ConcurrentHashMap<String, (JSONObject?) -> Unit>()

    fun connect(address: String, password: String, source: String) {
        disconnect()
        stopped = false
        this.address = address
        this.password = password
        sourceName = source
        onTally("Unknown")
        openSocket()
    }

    private fun openSocket() {
        if (stopped) return
        val url = address.trim().let { if (it.startsWith("ws://") || it.startsWith("wss://")) it else "ws://$it" }
        socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {}
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = try { JSONObject(text) } catch (_: Exception) { return }
                when (message.optInt("op", -1)) {
                    0 -> identify(webSocket, message.optJSONObject("d") ?: JSONObject(), password)
                    2 -> refresh()
                    5 -> refresh()
                    7 -> {
                        val data = message.optJSONObject("d") ?: return
                        val callback = pending.remove(data.optString("requestId")) ?: return
                        val successful = data.optJSONObject("requestStatus")?.optBoolean("result") == true
                        callback(if (successful) data.optJSONObject("responseData") else null)
                    }
                    8 -> pending.remove(message.optJSONObject("d")?.optString("requestId"))?.invoke(null)
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                pending.clear(); onTally("Unknown"); scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                pending.clear(); onTally("Unknown"); scheduleReconnect()
            }
        })
    }

    private fun identify(ws: WebSocket, hello: JSONObject, password: String) {
        val auth = hello.optJSONObject("authentication")
        val data = JSONObject().put("rpcVersion", 1).put("eventSubscriptions", 132)
        if (auth != null) {
            val secret = Base64.encodeToString(sha256(password + auth.getString("salt")), Base64.NO_WRAP)
            data.put("authentication", Base64.encodeToString(sha256(secret + auth.getString("challenge")), Base64.NO_WRAP))
        }
        ws.send(JSONObject().put("op", 1).put("d", data).toString())
    }

    private fun refresh() {
        request("GetStudioModeEnabled") { studio ->
            if (studio == null) { onTally("Unknown"); return@request }
            val activeSource = sourceName
            request("GetSourceActive", JSONObject().put("sourceName", activeSource)) { active ->
                if (active == null) { onTally("Unknown"); return@request }
                if (active.optBoolean("videoActive")) {
                    onTally(ObsTallyState.resolve(videoActive = true, studioModeEnabled = true, sourceEnabledInPreview = null))
                    return@request
                }
                if (studio?.optBoolean("studioModeEnabled") != true) {
                    onTally(ObsTallyState.resolve(videoActive = false, studioModeEnabled = false, sourceEnabledInPreview = null))
                    return@request
                }
                request("GetCurrentPreviewScene") { scene ->
                    val sceneName = scene?.optJSONObject("currentPreviewScene")?.optString("sceneName")
                    if (sceneName.isNullOrBlank()) {
                        onTally(ObsTallyState.resolve(videoActive = false, studioModeEnabled = true, sourceEnabledInPreview = null))
                        return@request
                    }
                    request("GetSceneItemList", JSONObject().put("sceneName", sceneName)) { items ->
                        if (items == null) {
                            onTally(ObsTallyState.resolve(videoActive = false, studioModeEnabled = true, sourceEnabledInPreview = null))
                            return@request
                        }
                        val found = items.optJSONArray("sceneItems")
                        var enabled = false
                        if (found != null) for (i in 0 until found.length()) {
                            val item = found.optJSONObject(i) ?: continue
                            if (item.optString("sourceName") == activeSource && item.optBoolean("sceneItemEnabled")) enabled = true
                        }
                        onTally(ObsTallyState.resolve(videoActive = false, studioModeEnabled = true, sourceEnabledInPreview = enabled))
                    }
                }
            }
        }
    }

    private fun request(type: String, data: JSONObject = JSONObject(), callback: (JSONObject?) -> Unit) {
        val ws = socket ?: run { callback(null); return }
        val id = UUID.randomUUID().toString()
        pending[id] = callback
        handler.postDelayed({ pending.remove(id)?.invoke(null) }, 5000)
        ws.send(JSONObject().put("op", 6).put("d", JSONObject().put("requestType", type).put("requestId", id).put("requestData", data)).toString())
    }

    fun disconnect() {
        stopped = true
        reconnect?.let(handler::removeCallbacks); reconnect = null
        socket?.close(1000, "tally stopped"); socket = null
        pending.clear(); onTally("Unknown")
    }

    private fun scheduleReconnect() {
        if (stopped || reconnect != null) return
        reconnect = Runnable { reconnect = null; onTally("Unknown"); openSocket() }.also { handler.postDelayed(it, 5000) }
    }

    private fun sha256(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
}
