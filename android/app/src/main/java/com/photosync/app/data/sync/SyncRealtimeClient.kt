package com.photosync.app.data.sync

import com.photosync.app.data.remote.ApiClient
import com.photosync.app.data.repository.SyncRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * Phase 4 实时通知客户端：连接服务端 WebSocket（GET /api/v1/ws?token=...），
 * 订阅本设备所属空间。服务端推送的 revision 提示不再触发自动同步，
 * 同步仅在用户手动点击同步按钮时执行，这里仅维持长连接用于后续实时能力。
 *
 * 服务端只推送 revision 提示，不推事件数据。WS 断连自动指数退避重连；未登录时保持空闲。
 */
class SyncRealtimeClient(
    private val apiClient: ApiClient,
    private val repository: SyncRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
    private var job: Job? = null

    @Volatile
    private var active = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // 长连接不读超时
        .pingInterval(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun start() {
        if (active) return
        active = true
        job = scope.launch { runLoop() }
    }

    fun stop() {
        active = false
        job?.cancel()
        job = null
    }

    private suspend fun runLoop() {
        var backoff = 1000L
        while (active) {
            val deviceId = repository.currentDeviceId()
            val token = apiClient.accessToken()
            if (deviceId.isNullOrBlank() || token.isNullOrBlank()) {
                delay(5000)
                continue
            }
            val closedNormally = connect(deviceId, token)
            backoff = if (closedNormally) 1000L else (backoff * 2).coerceAtMost(60_000L)
            if (active) delay(backoff)
        }
    }

    private suspend fun connect(deviceId: String, token: String): Boolean {
        val base = apiClient.serverBaseUrl().trimEnd('/')
        val wsUrl = base
            .replaceFirst("http://", "ws://")
            .replaceFirst("https://", "wss://") +
            "/api/v1/ws?token=" + token
        val closed = CompletableDeferred<Boolean>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    for (spaceId in repository.spaceIds()) {
                        webSocket.send(
                            json.encodeToString(
                                WsCommand.serializer(),
                                WsCommand(type = "subscribe", spaceId = spaceId, deviceId = deviceId)
                            )
                        )
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.complete(true)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed.complete(false)
            }
        }
        val socket = client.newWebSocket(Request.Builder().url(wsUrl).build(), listener)
        return try {
            closed.await()
        } finally {
            runCatching { socket.close(1000, "reconnect") }
        }
    }

    @Serializable
    private data class WsCommand(
        val type: String,
        val spaceId: String,
        val deviceId: String
    )
}
