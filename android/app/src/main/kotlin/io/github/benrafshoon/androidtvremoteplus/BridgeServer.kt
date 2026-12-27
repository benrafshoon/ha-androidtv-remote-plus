package io.github.benrafshoon.androidtvremoteplus

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArraySet
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

class BridgeServer(
    private val sslContext: SSLContext,
    private val fingerprint: String,
    private val config: BridgeConfig,
    private val deviceNameProvider: () -> String,
    private val snapshotProvider: () -> BridgeSnapshot,
    private val artworkProvider: () -> ResolvedArtwork,
    private val appsProvider: () -> List<AppEntry>,
    private val appNameProvider: (String) -> String?,
    private val onCommand: (JSONObject) -> Boolean,
    private val onPairedChanged: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsClients = CopyOnWriteArraySet<WsClient>()
    private var serverSocket: SSLServerSocket? = null

    @Volatile
    var boundPort: Int = -1
        private set

    val connectedClientCount: Int
        get() = wsClients.size

    fun start(preferredPort: Int = DEFAULT_PORT): Int {
        val socket = bindServerSocket(preferredPort)
        serverSocket = socket
        boundPort = socket.localPort

        scope.launch {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                scope.launch { handleConnection(client) }
            }
        }
        return boundPort
    }

    fun stop() {
        wsClients.forEach { it.closeQuietly() }
        wsClients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        boundPort = -1
        scope.cancel()
    }

    fun broadcastState(snapshot: BridgeSnapshot) {
        broadcastText(snapshot.toJson().toString())
    }

    fun broadcastApps(apps: List<AppEntry>) {
        broadcastText(JSONObject().put("apps", appsToJsonArray(apps)).toString())
    }

    private fun broadcastText(payload: String) {
        if (wsClients.isEmpty()) return
        scope.launch {
            for (client in wsClients) {
                if (!client.sendText(payload)) {
                    wsClients.remove(client)
                    client.closeQuietly()
                }
            }
        }
    }

    private fun bindServerSocket(preferredPort: Int): SSLServerSocket {
        val factory = sslContext.serverSocketFactory
        for (port in preferredPort..(preferredPort + 10)) {
            try {
                val socket = factory.createServerSocket(port) as SSLServerSocket
                socket.reuseAddress = true
                return socket
            } catch (_: Exception) {
            }
        }
        return (factory.createServerSocket(0) as SSLServerSocket).apply {
            reuseAddress = true
        }
    }

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = HTTP_READ_TIMEOUT_MS
        var keepOpen = false
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val request = readHttpRequest(input) ?: return

            if (request.path == "/ws" && request.headers["upgrade"].equals("websocket", ignoreCase = true)) {
                val token = extractToken(request)
                if (!config.isAuthorized(token)) {
                    writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                    return
                }
                val wsKey = request.headers["sec-websocket-key"]
                if (wsKey.isNullOrEmpty()) {
                    writeJsonResponse(output, 400, "Bad Request", """{"error":"missing_ws_key"}""")
                    return
                }
                keepOpen = true
                handleWebSocket(socket, input, output, wsKey)
                return
            }

            routeHttp(request, output)
        } catch (_: Exception) {
        } finally {
            if (!keepOpen) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun routeHttp(request: HttpRequest, output: OutputStream) {
        when {
            request.method == "GET" && request.path == "/api/info" -> {
                val info = JSONObject().apply {
                    put("id", config.deviceId)
                    put("name", deviceNameProvider())
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                    put("api_version", API_VERSION)
                    put("paired", config.isPaired)
                    put("fingerprint", fingerprint)
                }
                writeJsonResponse(output, 200, "OK", info.toString())
            }

            request.method == "POST" && request.path == "/api/pair" -> {
                val code = try {
                    JSONObject(request.body).optString("code", "")
                } catch (_: Exception) {
                    ""
                }
                val token = config.pairWithCode(code)
                if (token == null) {
                    writeJsonResponse(output, 403, "Forbidden", """{"error":"invalid_code"}""")
                } else {
                    onPairedChanged()
                    val body = JSONObject().apply {
                        put("token", token)
                        put("id", config.deviceId)
                    }
                    writeJsonResponse(output, 200, "OK", body.toString())
                }
            }

            !config.isAuthorized(extractToken(request)) -> {
                writeJsonResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
            }

            request.method == "GET" && request.path == "/api/state" -> {
                writeJsonResponse(output, 200, "OK", snapshotProvider().toJson().toString())
            }

            request.method == "POST" && request.path == "/api/command" -> {
                val ok = try {
                    onCommand(JSONObject(request.body))
                } catch (_: Exception) {
                    false
                }
                writeJsonResponse(output, if (ok) 200 else 400, if (ok) "OK" else "Bad Request", """{"ok":$ok}""")
            }

            request.method == "GET" && request.path == "/api/apps" -> {
                writeJsonResponse(output, 200, "OK", appsToJsonArray(appsProvider()).toString())
            }

            request.method == "GET" && request.path == "/api/app_name" -> {
                val pkg = request.queryParams["package"].orEmpty()
                val name = if (pkg.isNotEmpty()) appNameProvider(pkg) else null
                if (name == null) {
                    writeJsonResponse(output, 404, "Not Found", """{"error":"not_found"}""")
                } else {
                    val body = JSONObject().apply {
                        put("package", pkg)
                        put("name", name)
                    }
                    writeJsonResponse(output, 200, "OK", body.toString())
                }
            }

            request.method == "GET" && request.path == "/api/art" -> {
                val art = artworkProvider()
                if (art.bytes.isEmpty()) {
                    writeJsonResponse(output, 404, "Not Found", """{"error":"no_artwork"}""")
                } else {
                    writeResponse(output, 200, "OK", art.contentType, art.bytes)
                }
            }

            else -> {
                writeJsonResponse(output, 404, "Not Found", """{"error":"not_found"}""")
            }
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        wsKey: String
    ) {
        socket.soTimeout = 0
        val acceptKey = WebSocketCodec.computeAcceptKey(wsKey)
        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(acceptKey).append("\r\n\r\n")
        }
        output.write(handshake.toByteArray(Charsets.US_ASCII))
        output.flush()

        val client = WsClient(socket, output)
        wsClients.add(client)
        try {
            client.sendText(snapshotProvider().toJson().toString())
            while (!socket.isClosed) {
                val frame = WebSocketCodec.readFrame(input) ?: break
                when (frame.opcode) {
                    WebSocketCodec.OPCODE_TEXT -> {
                        try {
                            val cmd = JSONObject(frame.text)
                            onCommand(cmd)
                        } catch (_: Exception) {
                        }
                    }
                    WebSocketCodec.OPCODE_PING -> client.sendPong(frame.payload)
                    WebSocketCodec.OPCODE_CLOSE -> {
                        client.sendClose()
                        break
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            wsClients.remove(client)
            client.closeQuietly()
        }
    }

    private fun extractToken(request: HttpRequest): String? {
        val auth = request.headers["authorization"]
        if (auth != null && auth.startsWith("Bearer ", ignoreCase = true)) {
            return auth.substring(7).trim()
        }
        return request.queryParams["token"]
    }

    private class WsClient(
        private val socket: Socket,
        private val output: OutputStream
    ) {
        private val writeLock = Any()

        fun sendText(text: String): Boolean =
            sendFrame(WebSocketCodec.OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

        fun sendPong(payload: ByteArray) {
            sendFrame(WebSocketCodec.OPCODE_PONG, payload)
        }

        fun sendClose() {
            sendFrame(WebSocketCodec.OPCODE_CLOSE, ByteArray(0))
        }

        private fun sendFrame(opcode: Int, payload: ByteArray): Boolean = synchronized(writeLock) {
            try {
                output.write(WebSocketCodec.encodeFrame(opcode, payload))
                output.flush()
                true
            } catch (_: Exception) {
                false
            }
        }

        fun closeQuietly() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val queryParams: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var state = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBytes.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null

        val lines = headerBytes.toString(Charsets.US_ASCII.name()).split("\r\n")
        val requestLine = lines.firstOrNull()?.split(" ") ?: return null
        if (requestLine.size < 2) return null

        val method = requestLine[0].uppercase()
        val rawTarget = requestLine[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryParams = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }

        return HttpRequest(method, path, queryParams, headers, bodyBytes.copyOf(readTotal).toString(Charsets.UTF_8))
    }

    private fun parseQuery(query: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun writeJsonResponse(output: OutputStream, status: Int, reason: String, json: String) =
        writeResponse(output, status, reason, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun writeResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        bytes: ByteArray
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun appsToJsonArray(apps: List<AppEntry>): JSONArray = JSONArray().apply {
        for (app in apps) {
            put(JSONObject().apply {
                put("package", app.packageName)
                put("name", app.name)
            })
        }
    }

    companion object {
        const val DEFAULT_PORT = 8099
        private const val API_VERSION = 1
        private const val HTTP_READ_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 64 * 1024
    }
}
