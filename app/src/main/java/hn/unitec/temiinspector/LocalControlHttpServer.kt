package hn.unitec.temiinspector

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Lightweight LAN HTTP control server running on Temi (default port 8088).
 * Allows the laptop Python orchestrator to remotely query status/IMU/lux and trigger
 * static or continuous captures even while Temi Launcher is in the foreground driving.
 */
class LocalControlHttpServer(
    private val port: Int = 8088,
    private val handler: RequestHandler
) {

    interface RequestHandler {
        fun onGetStatus(): JSONObject
        fun onStartSession(name: String?, lux: String?): JSONObject
        fun onSetWaypoint(name: String, x: Float?, y: Float?, thetaRad: Float?): JSONObject
        fun onLockAeAwb(): JSONObject
        fun onZeroYaw(): JSONObject
        fun onCapture(waypoint: String?, count: Int, spacingMs: Long, mode: String): JSONObject
        fun onAutoPatrol(enable: Boolean): JSONObject
        fun onContinuous(enable: Boolean, intervalMs: Long?, label: String?): JSONObject
        fun onSyncClock(): JSONObject
    }

    companion object {
        private const val TAG = "TemiControlHttp"
    }

    private val executor = Executors.newCachedThreadPool()
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        executor.execute {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                Log.i(TAG, "HTTP control server listening on port $port")
                while (running) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running) Log.e(TAG, "HTTP control server stopped with error", e)
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val requestLine = reader.readLine() ?: return
            // Drain headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeJsonResponse(s, 400, JSONObject().put("error", "Malformed request"))
                return
            }

            val method = parts[0].uppercase()
            val fullTarget = parts[1]
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) parseQuery(fullTarget.substring(qIdx + 1)) else emptyMap()

            val (code, body) = try {
                route(method, path, query)
            } catch (e: Exception) {
                500 to JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            }
            writeJsonResponse(s, code, body)
        }
    }

    private fun route(method: String, path: String, q: Map<String, String>): Pair<Int, JSONObject> {
        return when {
            path == "/status" -> 200 to handler.onGetStatus()
            path == "/session" && (method == "POST" || method == "GET") ->
                200 to handler.onStartSession(q["name"], q["lux"])
            path == "/waypoint" && (method == "POST" || method == "GET") -> {
                val name = q["name"] ?: return 400 to JSONObject().put("error", "Missing 'name'")
                200 to handler.onSetWaypoint(
                    name = name,
                    x = q["x"]?.toFloatOrNull(),
                    y = q["y"]?.toFloatOrNull(),
                    thetaRad = q["theta"]?.toFloatOrNull()
                )
            }
            path == "/lock_ae_awb" -> 200 to handler.onLockAeAwb()
            path == "/zero_yaw" -> 200 to handler.onZeroYaw()
            path == "/capture" -> {
                val count = (q["count"]?.toIntOrNull() ?: 3).coerceIn(1, 20)
                val spacing = (q["spacing_ms"]?.toLongOrNull() ?: 400L).coerceIn(100L, 5000L)
                val mode = q["mode"] ?: "STATIC_REMOTE"
                200 to handler.onCapture(q["waypoint"], count, spacing, mode)
            }
            path == "/auto_patrol/start" -> 200 to handler.onAutoPatrol(true)
            path == "/auto_patrol/stop" -> 200 to handler.onAutoPatrol(false)
            path == "/continuous/start" ->
                200 to handler.onContinuous(true, q["interval_ms"]?.toLongOrNull(), q["label"])
            path == "/continuous/stop" -> 200 to handler.onContinuous(false, null, null)
            path == "/sync_clock" -> 200 to handler.onSyncClock()
            else -> 404 to JSONObject()
                .put("error", "Unknown endpoint: $method $path")
                .put(
                    "endpoints",
                    "/status, /session, /waypoint, /lock_ae_awb, /zero_yaw, /capture, /auto_patrol/start|stop, /continuous/start|stop, /sync_clock"
                )
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun writeJsonResponse(socket: Socket, statusCode: Int, json: JSONObject) {
        val payload = json.toString()
        val statusText = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Internal Server Error"
        }
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $statusCode $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = socket.getOutputStream()
        OutputStreamWriter(out, Charsets.UTF_8).apply {
            write(header)
            flush()
        }
        out.write(bytes)
        out.flush()
    }
}
