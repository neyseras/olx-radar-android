package ua.magerko.olxradar.service

import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import ua.magerko.olxradar.data.local.AppDatabase
import ua.magerko.olxradar.data.model.Finding
import ua.magerko.olxradar.data.model.MAX_RADARS
import ua.magerko.olxradar.data.model.Watch
import ua.magerko.olxradar.util.AppLog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

data class WebServerState(
    val isRunning: Boolean = false,
    val port: Int = RadarWebServer.DEFAULT_PORT,
    val url: String? = null,
    val token: String? = null,
    val error: String? = null
)

/**
 * Лёгкий встроенный HTTP-сервер для работы с приложением с ПК по локальной
 * сети: открывает веб-интерфейс (лента, очередь, архив, радары, статус
 * монитора) на порту телефона. Реализован на чистом ServerSocket без внешних
 * зависимостей. Все API-запросы требуют PIN-код (заголовок X-Radar-Token),
 * который генерируется один раз и показывается в настройках приложения.
 */
object RadarWebServer {

    const val DEFAULT_PORT = 8080

    private const val PREFS_NAME = "radar_web_server"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PORT = "port"
    private const val KEY_TOKEN = "token"

    private val _state = MutableStateFlow(WebServerState())
    val state: StateFlow<WebServerState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var appContext: Context? = null

    private var acceptJob: Job? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun currentPort(context: Context): Int =
        prefs(context).getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)

    fun currentToken(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing
        val token = generateToken()
        p.edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    /** Новый PIN-код доступа; веб-клиенты со старым кодом перестанут работать. */
    fun regenerateToken(context: Context): String {
        val token = generateToken()
        prefs(context).edit().putString(KEY_TOKEN, token).apply()
        if (_state.value.isRunning) {
            _state.value = _state.value.copy(token = token)
        }
        return token
    }

    private fun generateToken(): String =
        String.format("%08d", SecureRandom().nextInt(100_000_000))

    /** IP телефона в локальной сети или null, если сеть не найдена. */
    fun lanIpAddress(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun displayUrl(context: Context): String {
        val ip = lanIpAddress() ?: "IP телефона"
        return "http://$ip:${currentPort(context)}"
    }

    @Synchronized
    fun start(context: Context): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        if (serverSocket != null && _state.value.isRunning) return true

        val port = currentPort(ctx)
        val token = currentToken(ctx)
        val socket = try {
            ServerSocket(port)
        } catch (e: Exception) {
            AppLog.w("WebServer", "Не удалось открыть порт $port: ${e.message}", e)
            prefs(ctx).edit().putBoolean(KEY_ENABLED, false).apply()
            _state.value = WebServerState(isRunning = false, port = port, error = e.message)
            return false
        }

        serverSocket = socket
        prefs(ctx).edit().putBoolean(KEY_ENABLED, true).apply()
        _state.value = WebServerState(
            isRunning = true,
            port = port,
            url = displayUrl(ctx),
            token = token
        )
        AppLog.i("WebServer", "Веб-интерфейс запущен: ${_state.value.url}")

        acceptJob = scope.launch {
            while (true) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break // сокет закрыт через stop()
                }
                launch {
                    try {
                        handleClient(client)
                    } catch (e: Exception) {
                        AppLog.w("WebServer", "Ошибка обработки запроса: ${e.message}", e)
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            }
        }
        return true
    }

    fun startIfEnabled(context: Context) {
        if (isEnabled(context)) start(context)
    }

    @Synchronized
    fun stop(context: Context) {
        prefs(context).edit().putBoolean(KEY_ENABLED, false).apply()
        acceptJob?.cancel()
        acceptJob = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        _state.value = WebServerState(isRunning = false, port = currentPort(context))
        AppLog.i("WebServer", "Веб-интерфейс остановлен")
    }

    // ------------------------------------------------------------------
    // HTTP-обработка
    // ------------------------------------------------------------------

    private data class HttpRequest(
        val method: String,
        val rawPath: String,
        val headers: Map<String, String>,
        val body: String
    )

    private suspend fun handleClient(client: Socket) {
        client.use { socket ->
            val input = BufferedInputStream(socket.getInputStream())
            val request = readRequest(input) ?: return
            val output = socket.getOutputStream()

            val pathOnly = request.rawPath.substringBefore("?")
            val query = parseQuery(request.rawPath.substringAfter("?", ""))

            try {
                when {
                    pathOnly == "/" || pathOnly == "/index.html" -> {
                        respond(output, 200, "text/html; charset=utf-8", INDEX_HTML.toByteArray(Charsets.UTF_8))
                    }
                    pathOnly.startsWith("/api/") -> {
                        if (!isAuthorized(ctx(), request, query)) {
                            respondJson(output, 401, JSONObject().put("error", "unauthorized"))
                        } else {
                            routeApi(socket, request, pathOnly, query)
                        }
                    }
                    else -> respondJson(output, 404, JSONObject().put("error", "not_found"))
                }
            } catch (e: Exception) {
                AppLog.w("WebServer", "Ошибка маршрута ${request.method} $pathOnly: ${e.message}", e)
                respondJson(output, 500, JSONObject().put("error", e.message ?: "internal_error"))
            }
        }
    }

    private fun ctx(): Context = appContext ?: throw IllegalStateException("Сервер не запущен")

    private fun isAuthorized(context: Context, request: HttpRequest, query: Map<String, String>): Boolean {
        val expected = currentToken(context)
        val provided = request.headers["x-radar-token"] ?: query["token"]
        return provided != null && provided == expected
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        // Читаем заголовки до пустой строки (лимит 64 КБ)
        val headerBytes = ByteArrayOutputStream()
        var prevByte = -1
        var matched = 0 // сколько символов "\r\n\r\n" уже совпало в конце
        val endSeq = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (headerBytes.size() < 64 * 1024) {
            val b = input.read()
            if (b == -1) break
            headerBytes.write(b)
            matched = if (b == endSeq[matched].toInt()) matched + 1 else if (b == endSeq[0].toInt()) 1 else 0
            prevByte = b
            if (matched == 4) break
        }
        if (headerBytes.size() == 0) return null

        val headerText = headerBytes.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n")
        val firstLine = lines.firstOrNull()?.trim() ?: return null
        val parts = firstLine.split(" ")
        if (parts.size < 2) return null
        val method = parts[0]
        val rawPath = parts[1]

        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] =
                    line.substring(idx + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArrayOutputStream()
        if (contentLength > 0) {
            val buffer = ByteArray(8192)
            var remaining = contentLength
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (read == -1) break
                bodyBytes.write(buffer, 0, read)
                remaining -= read
            }
        }
        return HttpRequest(method, rawPath, headers, bodyBytes.toString(Charsets.UTF_8.name()))
    }

    private fun parseQuery(queryString: String): Map<String, String> {
        if (queryString.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in queryString.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                result[URLDecoder.decode(pair.substring(0, idx), "UTF-8")] =
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return result
    }

    private fun respond(output: java.io.OutputStream, code: Int, contentType: String, body: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun respondJson(output: java.io.OutputStream, code: Int, json: JSONObject) {
        respond(output, code, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    // ------------------------------------------------------------------
    // API
    // ------------------------------------------------------------------

    private suspend fun routeApi(
        socket: Socket,
        request: HttpRequest,
        path: String,
        query: Map<String, String>
    ) {
        val output = socket.getOutputStream()
        val context = ctx()
        val db = AppDatabase.getInstance(context)
        val findingDao = db.findingDao()
        val watchDao = db.watchDao()

        when {
            request.method == "GET" && path == "/api/health" -> {
                respondJson(output, 200, JSONObject().put("ok", true))
            }

            request.method == "GET" && path == "/api/counts" -> {
                respondJson(output, 200, JSONObject()
                    .put("matches", findingDao.getActiveFindingsCountFlow().first())
                    .put("queued", findingDao.getQueuedFindingsCountFlow().first())
                    .put("rejected", findingDao.getRejectedFindingsCountFlow().first())
                    .put("unread", findingDao.getUnreadCountFlow().first()))
            }

            request.method == "GET" && path == "/api/findings" -> {
                val tab = query["tab"] ?: "matches"
                val limit = (query["limit"]?.toIntOrNull() ?: 150).coerceIn(1, 500)
                val q = query["q"]?.trim().orEmpty()
                var list = when (tab) {
                    "queued" -> findingDao.getQueuedFindingsList(limit)
                    "rejected" -> findingDao.getRejectedFindings(limit)
                    else -> findingDao.getActiveFindings(limit)
                }
                if (q.isNotBlank()) {
                    list = list.filter {
                        it.title.contains(q, ignoreCase = true) ||
                            it.cityName.contains(q, ignoreCase = true)
                    }
                }
                val arr = JSONArray()
                list.forEach { arr.put(findingToJson(it)) }
                respondJson(output, 200, JSONObject().put("items", arr).put("tab", tab))
            }

            request.method == "POST" && path == "/api/findings/clear-rejected" -> {
                findingDao.clearRejectedFindings()
                respondJson(output, 200, JSONObject().put("ok", true))
            }

            request.method == "POST" && path.startsWith("/api/findings/") && path.endsWith("/favorite") -> {
                val id = path.removePrefix("/api/findings/").removeSuffix("/favorite").toLongOrNull()
                val body = runCatching { JSONObject(request.body) }.getOrElse { JSONObject() }
                val favorite = body.optBoolean("favorite", false)
                if (id != null) findingDao.setFavorite(id, favorite)
                respondJson(output, 200, JSONObject().put("ok", id != null))
            }

            request.method == "DELETE" && path.startsWith("/api/findings/") -> {
                val id = path.removePrefix("/api/findings/").toLongOrNull()
                if (id != null) findingDao.deleteFinding(id)
                respondJson(output, 200, JSONObject().put("ok", id != null))
            }

            request.method == "GET" && path == "/api/watches" -> {
                val arr = JSONArray()
                watchDao.getAllWatches().forEach { arr.put(watchToJson(it)) }
                respondJson(output, 200, JSONObject().put("items", arr))
            }

            request.method == "POST" && path == "/api/watches" -> {
                val body = JSONObject(request.body)
                val watch = Watch(
                    title = body.optString("title", "").ifBlank { body.optString("query", "Радар") },
                    query = body.optString("query", "").trim(),
                    priceFrom = body.optIntOrNull("price_from"),
                    priceTo = body.optIntOrNull("price_to"),
                    priceCurrency = body.optString("currency", "UAH").ifBlank { "UAH" },
                    cityName = body.optString("city_name", "").takeIf { it.isNotBlank() },
                    stopWords = body.optString("stop_words", ""),
                    mustWords = body.optString("must_words", ""),
                    aiWishes = body.optString("ai_wishes", ""),
                    isActive = body.optBoolean("is_active", true)
                )
                if (watch.query.isBlank()) {
                    respondJson(output, 400, JSONObject().put("error", "query_required"))
                } else if (watchDao.getWatchesCount() >= MAX_RADARS) {
                    respondJson(output, 400, JSONObject().put("error", "radars_limit").put("max", MAX_RADARS))
                } else {
                    val id = watchDao.insertWatch(watch)
                    respondJson(output, 200, JSONObject().put("ok", true).put("id", id))
                }
            }

            request.method == "PUT" && path.startsWith("/api/watches/") -> {
                val id = path.removePrefix("/api/watches/").toLongOrNull()
                val existing = id?.let { watchDao.getWatchById(it) }
                if (existing == null) {
                    respondJson(output, 404, JSONObject().put("error", "watch_not_found"))
                } else {
                    val body = JSONObject(request.body)
                    val updated = existing.copy(
                        title = body.optString("title", existing.title),
                        query = body.optString("query", existing.query),
                        priceFrom = if (body.has("price_from")) body.optIntOrNull("price_from") else existing.priceFrom,
                        priceTo = if (body.has("price_to")) body.optIntOrNull("price_to") else existing.priceTo,
                        priceCurrency = body.optString("currency", existing.priceCurrency),
                        cityName = if (body.has("city_name")) body.optString("city_name", "").takeIf { it.isNotBlank() } else existing.cityName,
                        stopWords = body.optString("stop_words", existing.stopWords),
                        mustWords = body.optString("must_words", existing.mustWords),
                        aiWishes = body.optString("ai_wishes", existing.aiWishes),
                        isActive = body.optBoolean("is_active", existing.isActive)
                    )
                    watchDao.updateWatch(updated)
                    respondJson(output, 200, JSONObject().put("ok", true))
                }
            }

            request.method == "DELETE" && path.startsWith("/api/watches/") -> {
                val id = path.removePrefix("/api/watches/").toLongOrNull()
                if (id != null) watchDao.deleteWatchCascade(id)
                respondJson(output, 200, JSONObject().put("ok", id != null))
            }

            request.method == "GET" && path == "/api/status" -> {
                val st = RadarState.status.value
                respondJson(output, 200, JSONObject()
                    .put("isRunning", st.isRunning)
                    .put("isPaused", st.isPaused)
                    .put("checksCount", st.checksCount)
                    .put("lastCheckedAt", st.lastCheckedAt ?: JSONObject.NULL)
                    .put("webUrl", _state.value.url ?: JSONObject.NULL))
            }

            request.method == "POST" && path.startsWith("/api/monitor/") -> {
                val action = path.removePrefix("/api/monitor/")
                val intent = Intent(context, MonitorService::class.java)
                when (action) {
                    "start" -> {
                        intent.action = MonitorService.ACTION_START
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            context.startForegroundService(intent)
                        } else {
                            context.startService(intent)
                        }
                    }
                    "pause" -> { intent.action = MonitorService.ACTION_PAUSE; context.startService(intent) }
                    "resume" -> { intent.action = MonitorService.ACTION_RESUME; context.startService(intent) }
                    "stop" -> { intent.action = MonitorService.ACTION_STOP; context.startService(intent) }
                    else -> {
                        respondJson(output, 404, JSONObject().put("error", "unknown_action"))
                        return
                    }
                }
                respondJson(output, 200, JSONObject().put("ok", true))
            }

            else -> respondJson(output, 404, JSONObject().put("error", "not_found"))
        }
    }

    private fun JSONObject.optIntOrNull(name: String): Int? =
        if (!has(name) || isNull(name)) null else optInt(name)

    private fun findingToJson(f: Finding): JSONObject = JSONObject().apply {
        put("id", f.id)
        put("listing_id", f.listingId)
        put("watch_id", f.watchId)
        put("title", f.title)
        put("price", f.price ?: JSONObject.NULL)
        put("currency", f.currency ?: JSONObject.NULL)
        put("city_name", f.cityName)
        put("url", f.url)
        put("photo_url", f.photoUrl ?: f.parsedPhotoUrls().firstOrNull() ?: JSONObject.NULL)
        put("ai_status", f.aiStatus ?: JSONObject.NULL)
        put("ai_score", f.aiScore ?: JSONObject.NULL)
        put("deal_score", f.dealScore ?: JSONObject.NULL)
        put("ai_reasons", f.aiReasons ?: JSONObject.NULL)
        put("ai_reject_reason", f.aiRejectReason ?: JSONObject.NULL)
        put("is_favorite", f.isFavorite)
        put("is_read", f.isRead)
        put("is_delivery", f.isDelivery)
        put("found_at", f.foundAt)
    }

    private fun watchToJson(w: Watch): JSONObject = JSONObject().apply {
        put("id", w.id)
        put("title", w.title)
        put("query", w.query)
        put("price_from", w.priceFrom ?: JSONObject.NULL)
        put("price_to", w.priceTo ?: JSONObject.NULL)
        put("currency", w.priceCurrency)
        put("city_name", w.cityName ?: JSONObject.NULL)
        put("stop_words", w.stopWords)
        put("must_words", w.mustWords)
        put("ai_wishes", w.aiWishes)
        put("is_active", w.isActive)
        put("initialized", w.initialized)
        put("last_error", w.lastError ?: JSONObject.NULL)
    }
}

private val INDEX_HTML = """
<!DOCTYPE html>
<html lang="ru">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>OLX Radar — веб-доступ</title>
<style>
  body { font-family: system-ui, sans-serif; margin: 0; background: #0b1326; color: #e7ecf6; }
  header { padding: 14px 16px; display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
  h1 { font-size: 18px; margin: 0; }
  .tabs { display: flex; gap: 6px; padding: 0 16px 10px; flex-wrap: wrap; }
  .tab { background: #16213c; color: #9aa7b8; border: 1px solid #26355c; border-radius: 20px; padding: 7px 14px; cursor: pointer; font-size: 13px; }
  .tab.active { color: #00e5ff; border-color: #00e5ff; }
  .tab .cnt { font-family: monospace; background: rgba(0,229,255,.15); border-radius: 10px; padding: 1px 6px; margin-left: 4px; }
  main { padding: 0 16px 24px; max-width: 1100px; margin: 0 auto; }
  .card { background: #111c36; border: 1px solid #22325c; border-radius: 14px; padding: 12px; margin-bottom: 10px; display: flex; gap: 12px; }
  .card img { width: 120px; height: 90px; object-fit: cover; border-radius: 10px; background: #0b1326; }
  .card h3 { margin: 0 0 4px; font-size: 14px; font-weight: 600; }
  .card a { color: #e7ecf6; text-decoration: none; }
  .card a:hover { color: #00e5ff; }
  .price { color: #00e5ff; font-family: monospace; font-size: 13px; }
  .meta { color: #9aa7b8; font-size: 12px; margin-top: 2px; }
  .reasons { color: #9aa7b8; font-size: 12px; margin-top: 4px; white-space: pre-wrap; }
  .badge { display: inline-block; font-size: 11px; border-radius: 8px; padding: 1px 7px; margin-left: 6px; background: #1d2c52; color: #7dd3fc; }
  .badge.rejected { background: #3d1d2e; color: #fda4af; }
  .badge.queued { background: #33300f; color: #fde68a; }
  button { background: #1d2c52; color: #e7ecf6; border: 1px solid #2b4476; border-radius: 10px; padding: 6px 12px; cursor: pointer; font-size: 12px; }
  button:hover { border-color: #00e5ff; }
  button.danger { background: #3d1d2e; border-color: #7f1d3a; color: #fda4af; }
  .actions { margin-top: 6px; display: flex; gap: 6px; flex-wrap: wrap; }
  input, textarea, select { background: #0b1326; color: #e7ecf6; border: 1px solid #2b4476; border-radius: 10px; padding: 8px 10px; font-size: 13px; width: 100%; box-sizing: border-box; margin-bottom: 8px; }
  label { font-size: 12px; color: #9aa7b8; display: block; margin-bottom: 3px; }
  .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 8px 12px; }
  .toolbar { display: flex; gap: 8px; align-items: center; margin-bottom: 10px; flex-wrap: wrap; }
  .toolbar input { margin-bottom: 0; max-width: 320px; }
  .muted { color: #9aa7b8; font-size: 12px; }
  .hidden { display: none; }
</style>
</head>
<body>
<header>
  <h1>OLX Radar</h1>
  <span class="muted" id="statusLine">загрузка…</span>
  <span style="flex:1"></span>
  <button onclick="setToken()">Код доступа</button>
  <button onclick="refreshAll()">Обновить</button>
</header>

<div class="tabs" id="tabs">
  <button class="tab active" data-tab="matches" onclick="switchTab('matches')">Подходящие<span class="cnt" id="cnt-matches">…</span></button>
  <button class="tab" data-tab="queued" onclick="switchTab('queued')">Очередь<span class="cnt" id="cnt-queued">…</span></button>
  <button class="tab" data-tab="rejected" onclick="switchTab('rejected')">Архив<span class="cnt" id="cnt-rejected">…</span></button>
  <button class="tab" data-tab="watches" onclick="switchTab('watches')">Радары</button>
  <button class="tab" data-tab="monitor" onclick="switchTab('monitor')">Монитор</button>
</div>

<main>
  <div id="view-findings">
    <div class="toolbar">
      <input id="search" placeholder="Поиск по заголовку или городу…" oninput="loadFindings()">
      <button id="clearArchiveBtn" class="danger hidden" onclick="clearArchive()">Очистить весь архив</button>
      <span class="muted" id="findingsNote"></span>
    </div>
    <div id="findingsList"></div>
  </div>

  <div id="view-watches" class="hidden">
    <div class="card" style="display:block">
      <h3 id="watchFormTitle">Новый радар</h3>
      <label>Название</label>
      <input id="w-title" placeholder="Например: iPhone 13 Pro">
      <label>Поисковый запрос OLX</label>
      <input id="w-query" placeholder="iphone 13 pro -max -чехол">
      <div class="grid">
        <div><label>Цена от</label><input id="w-from" type="number" placeholder="необязательно"></div>
        <div><label>Цена до</label><input id="w-to" type="number" placeholder="необязательно"></div>
      </div>
      <label>Город</label>
      <input id="w-city" placeholder="необязательно">
      <label>Пожелания для ИИ (что именно нужно найти)</label>
      <textarea id="w-wishes" rows="3" placeholder="Например: нужен именно 13 Pro, родной аккумулятор без замен, без ремонтов экрана; нужна полная комплектация с коробкой"></textarea>
      <label><input type="checkbox" id="w-active" checked style="width:auto"> Активен</label>
      <div class="actions">
        <button onclick="submitWatch()">Сохранить радар</button>
        <button onclick="resetWatchForm()">Сбросить</button>
      </div>
    </div>
    <div id="watchesList"></div>
  </div>

  <div id="view-monitor" class="hidden">
    <div class="card" style="display:block">
      <h3>Фоновый монитор</h3>
      <p class="muted" id="monitorText">…</p>
      <div class="actions">
        <button onclick="monitorAction('start')">Запустить</button>
        <button onclick="monitorAction('pause')">Пауза</button>
        <button onclick="monitorAction('resume')">Продолжить</button>
        <button class="danger" onclick="monitorAction('stop')">Стоп</button>
      </div>
    </div>
  </div>
</main>

<script>
var currentTab = 'matches';
var editingId = null;

function esc(s) {
  if (s === null || s === undefined) return '';
  return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}
function fmtCount(n) { return n > 99 ? '99+' : String(n); }
function getToken() { return localStorage.getItem('radar_token') || ''; }
function setToken() {
  var t = prompt('Код доступа (8 цифр, показывается в настройках приложения):', getToken());
  if (t) { localStorage.setItem('radar_token', t.trim()); refreshAll(); }
}
function api(path, options) {
  options = options || {};
  options.headers = options.headers || {};
  options.headers['X-Radar-Token'] = getToken();
  return fetch(path, options).then(function(r) {
    if (r.status === 401) { setToken(); throw new Error('unauthorized'); }
    return r.json();
  });
}
function priceText(f) {
  if (f.price === null || f.price === undefined) return 'Цена не указана';
  return f.price + ' ' + (f.currency || '');
}

function switchTab(tab) {
  currentTab = tab;
  var tabs = document.querySelectorAll('.tab');
  tabs.forEach(function(el) { el.classList.toggle('active', el.getAttribute('data-tab') === tab); });
  document.getElementById('view-findings').classList.toggle('hidden', tab === 'watches' || tab === 'monitor');
  document.getElementById('view-watches').classList.toggle('hidden', tab !== 'watches');
  document.getElementById('view-monitor').classList.toggle('hidden', tab !== 'monitor');
  if (tab === 'watches') loadWatches();
  else if (tab === 'monitor') loadStatus();
  else loadFindings();
}

function loadCounts() {
  return api('/api/counts').then(function(c) {
    document.getElementById('cnt-matches').textContent = fmtCount(c.matches);
    document.getElementById('cnt-queued').textContent = fmtCount(c.queued);
    document.getElementById('cnt-rejected').textContent = fmtCount(c.rejected);
    document.getElementById('statusLine').textContent = 'подходящих: ' + fmtCount(c.matches) + ' · архив: ' + fmtCount(c.rejected);
  }).catch(function() {});
}

function loadFindings() {
  var q = document.getElementById('search').value || '';
  var url = '/api/findings?tab=' + encodeURIComponent(currentTab) + '&limit=150&q=' + encodeURIComponent(q);
  return api(url).then(function(data) {
    var items = data.items || [];
    var box = document.getElementById('findingsList');
    document.getElementById('clearArchiveBtn').classList.toggle('hidden', currentTab !== 'rejected');
    document.getElementById('findingsNote').textContent = 'показано: ' + items.length;
    if (!items.length) { box.innerHTML = '<p class="muted">Пусто</p>'; return; }
    var html = '';
    items.forEach(function(f) {
      var badge = '';
      if (f.ai_status === 'rejected') badge = '<span class="badge rejected">отклонено ИИ</span>';
      else if (f.ai_status === 'queued') badge = '<span class="badge queued">в очереди</span>';
      if (f.ai_score !== null && f.ai_score !== undefined) badge += '<span class="badge">ИИ ' + f.ai_score + '</span>';
      if (f.deal_score !== null && f.deal_score !== undefined) badge += '<span class="badge">выгода ' + f.deal_score + '</span>';
      var reason = f.ai_reject_reason || f.ai_reasons || '';
      html += '<div class="card">';
      if (f.photo_url) html += '<img src="' + esc(f.photo_url) + '" alt="">';
      html += '<div><h3><a href="' + esc(f.url) + '" target="_blank" rel="noopener">' + esc(f.title) + '</a>' + badge + '</h3>';
      html += '<div class="price">' + esc(priceText(f)) + '</div>';
      html += '<div class="meta">' + esc(f.city_name || '') + '</div>';
      if (reason) html += '<div class="reasons">' + esc(reason) + '</div>';
      html += '<div class="actions">';
      html += '<button onclick="toggleFav(' + f.id + ',' + (f.is_favorite ? 'false' : 'true') + ')">' + (f.is_favorite ? '★ В избранном' : '☆ В избранное') + '</button>';
      html += '<button class="danger" onclick="deleteFinding(' + f.id + ')">Удалить</button>';
      html += '</div></div></div>';
    });
    box.innerHTML = html;
  }).catch(function() {});
}

function toggleFav(id, fav) {
  api('/api/findings/' + id + '/favorite', { method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({favorite: fav}) })
    .then(function() { loadFindings(); });
}
function deleteFinding(id) {
  if (!confirm('Удалить это объявление из ленты?')) return;
  api('/api/findings/' + id, { method: 'DELETE' }).then(function() { refreshAll(); });
}
function clearArchive() {
  if (!confirm('Удалить ВЕСЬ архив отклонённых объявлений? Подходящие находки это не затронет.')) return;
  api('/api/findings/clear-rejected', { method: 'POST' }).then(function() { refreshAll(); });
}

function loadWatches() {
  return api('/api/watches').then(function(data) {
    var items = data.items || [];
    var box = document.getElementById('watchesList');
    if (!items.length) { box.innerHTML = '<p class="muted">Радаров пока нет</p>'; return; }
    var html = '';
    items.forEach(function(w) {
      html += '<div class="card" style="display:block"><h3>' + esc(w.title) + '</h3>';
      html += '<div class="meta">Запрос: ' + esc(w.query) + '</div>';
      if (w.city_name) html += '<div class="meta">Город: ' + esc(w.city_name) + '</div>';
      if (w.ai_wishes) html += '<div class="reasons">Пожелания для ИИ: ' + esc(w.ai_wishes) + '</div>';
      html += '<div class="actions">';
      html += '<button onclick="toggleWatch(' + w.id + ',' + (!w.is_active) + ')">' + (w.is_active ? 'Выключить' : 'Включить') + '</button>';
      html += '<button onclick="editWatch(' + w.id + ')">Изменить</button>';
      html += '<button class="danger" onclick="deleteWatch(' + w.id + ')">Удалить</button>';
      html += '</div></div>';
    });
    box.innerHTML = html;
    window._watchesCache = items;
  }).catch(function() {});
}
function numOrNull(v) { var n = parseInt(v, 10); return isNaN(n) ? null : n; }
function submitWatch() {
  var body = {
    title: document.getElementById('w-title').value,
    query: document.getElementById('w-query').value,
    price_from: numOrNull(document.getElementById('w-from').value),
    price_to: numOrNull(document.getElementById('w-to').value),
    city_name: document.getElementById('w-city').value,
    ai_wishes: document.getElementById('w-wishes').value,
    is_active: document.getElementById('w-active').checked
  };
  if (!body.query.trim()) { alert('Укажите поисковый запрос'); return; }
  var opts = { method: editingId ? 'PUT' : 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body) };
  var url = editingId ? '/api/watches/' + editingId : '/api/watches';
  api(url, opts).then(function(r) {
    if (r.error) { alert('Ошибка: ' + (r.error === 'radars_limit' ? 'достигнут максимум 100 радаров' : r.error)); return; }
    resetWatchForm(); loadWatches();
  });
}
function editWatch(id) {
  var items = window._watchesCache || [];
  for (var i = 0; i < items.length; i++) {
    if (items[i].id === id) {
      var w = items[i];
      editingId = id;
      document.getElementById('watchFormTitle').textContent = 'Редактировать радар';
      document.getElementById('w-title').value = w.title || '';
      document.getElementById('w-query').value = w.query || '';
      document.getElementById('w-from').value = w.price_from || '';
      document.getElementById('w-to').value = w.price_to || '';
      document.getElementById('w-city').value = w.city_name || '';
      document.getElementById('w-wishes').value = w.ai_wishes || '';
      document.getElementById('w-active').checked = !!w.is_active;
      window.scrollTo(0, 0);
    }
  }
}
function resetWatchForm() {
  editingId = null;
  document.getElementById('watchFormTitle').textContent = 'Новый радар';
  ['w-title','w-query','w-from','w-to','w-city','w-wishes'].forEach(function(id) { document.getElementById(id).value = ''; });
  document.getElementById('w-active').checked = true;
}
function toggleWatch(id, active) {
  api('/api/watches/' + id, { method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({is_active: active}) })
    .then(function() { loadWatches(); });
}
function deleteWatch(id) {
  if (!confirm('Удалить радар вместе с его находками?')) return;
  api('/api/watches/' + id, { method: 'DELETE' }).then(function() { resetWatchForm(); loadWatches(); });
}

function loadStatus() {
  return api('/api/status').then(function(s) {
    var text = 'Монитор: ' + (s.isRunning ? (s.isPaused ? 'на паузе' : 'работает') : 'остановлен') + ' · проверок: ' + s.checksCount;
    document.getElementById('monitorText').textContent = text;
  }).catch(function() {});
}
function monitorAction(action) {
  api('/api/monitor/' + action, { method: 'POST' }).then(function() { loadStatus(); });
}

function refreshAll() { loadCounts(); loadFindings(); loadWatches(); loadStatus(); }

if (!getToken()) setToken();
refreshAll();
</script>
</body>
</html>
""".trimIndent()

