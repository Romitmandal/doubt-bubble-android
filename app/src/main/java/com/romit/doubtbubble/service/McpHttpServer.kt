package com.romit.doubtbubble.service

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.McpBridgePrefs
import com.romit.doubtbubble.data.RepoLock
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class McpHttpServer(
    context: Context,
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT
) {
    private val appContext = context.applicationContext
    private val doubtRepo = DoubtRepository.getInstance(appContext)
    private val vaultRepo = VaultRepository.getInstance(appContext)

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null
    @Volatile
    private var workerPool: ExecutorService? = null

    val isRunning: Boolean
        get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        var socket: ServerSocket? = null
        try {
            val bindAddress = InetAddress.getByName(host)
            socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddress, port), 50)
            }
            serverSocket = socket
            val pool = ThreadPoolExecutor(
                CORE_WORKERS,
                MAX_WORKERS,
                WORKER_KEEP_ALIVE_SECONDS,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUED_REQUESTS),
                { runnable -> Thread(runnable, "McpBridgeWorker").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy()
            )
            workerPool = pool

            val thread = Thread({
                acceptLoop(socket, pool)
            }, "McpBridgeAccept").apply { isDaemon = true }
            acceptThread = thread
            thread.start()
            Log.i(TAG, "MCP Bridge HTTP server listening on $host:$port")
        } catch (e: Exception) {
            running.set(false)
            runCatching { socket?.close() }
            serverSocket = null
            workerPool?.shutdownNow()
            workerPool = null
            acceptThread = null
            throw e
        }
    }

    fun stop() {
        running.set(false)
        val socket = serverSocket
        serverSocket = null
        if (socket != null) {
            runCatching { socket.close() }
        }
        acceptThread?.interrupt()
        acceptThread = null
        workerPool?.shutdownNow()
        workerPool = null
        Log.i(TAG, "MCP Bridge HTTP server stopped")
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) {
                    Log.w(TAG, "Accept loop error: ${e.message}")
                }
                break
            }

            try {
                pool.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    private data class RequestHead(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>
    )

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    private data class HttpResponse(
        val statusCode: Int,
        val reason: String,
        val body: JSONObject
    )

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            runCatching { s.soTimeout = SOCKET_TIMEOUT_MS }
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()

            val response = try {
                val head = parseRequestHead(input)
                if (head == null) {
                    errorResponse(400, "Bad Request", "Malformed HTTP request")
                } else {
                    val isHealthCheck = head.method == "GET" && head.path == "/api/health"
                    if (!isHealthCheck && !isAuthorized(head.headers)) {
                        errorResponse(401, "Unauthorized", "Missing or invalid bearer token")
                    } else {
                        val bodyBytes = readRequestBody(input, head.headers)
                        val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
                        route(
                            HttpRequest(
                                method = head.method,
                                path = head.path,
                                query = head.query,
                                headers = head.headers,
                                body = bodyText
                            )
                        )
                    }
                }
            } catch (e: HttpProtocolException) {
                errorResponse(e.statusCode, e.reason, e.message ?: e.reason)
            } catch (e: JSONException) {
                errorResponse(400, "Bad Request", "Invalid JSON payload: ${e.message}")
            } catch (e: IllegalArgumentException) {
                errorResponse(400, "Bad Request", e.message ?: "Invalid request")
            } catch (e: Exception) {
                Log.e(TAG, "Unhandled request error", e)
                errorResponse(500, "Internal Server Error", "Internal server error")
            }

            runCatching { writeResponse(output, response) }
        }
    }

    private class HttpProtocolException(
        val statusCode: Int,
        val reason: String,
        message: String
    ) : Exception(message)

    private fun parseRequestHead(input: BufferedInputStream): RequestHead? {
        val headerBytes = readHeaderBlock(input) ?: return null
        if (headerBytes.isEmpty()) return null

        val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n", "\n")
        val requestLine = lines.firstOrNull()?.trim().orEmpty()
        if (requestLine.isEmpty()) return null

        val parts = requestLine.split(' ')
        if (parts.size < 3) return null

        val method = parts[0].trim().uppercase(Locale.ROOT)
        val rawTarget = parts[1].trim()
        val queryIdx = rawTarget.indexOf('?')
        val rawPath = if (queryIdx >= 0) rawTarget.substring(0, queryIdx) else rawTarget
        val rawQuery = if (queryIdx >= 0) rawTarget.substring(queryIdx + 1) else ""

        val normalizedPath = normalizePath(rawPath)
        val queryParams = parseQueryParams(rawQuery)

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val name = line.substring(0, colonIdx).trim().lowercase(Locale.ROOT)
            val value = line.substring(colonIdx + 1).trim()
            headers[name] = value
        }

        return RequestHead(
            method = method,
            path = normalizedPath,
            query = queryParams,
            headers = headers
        )
    }

    private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            if (out.size() > MAX_HEADER_BYTES) {
                throw HttpProtocolException(431, "Request Header Fields Too Large", "Headers exceed limit")
            }
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                state == 0 && b == '\n'.code -> 4
                state == 4 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                b == '\n'.code -> 4
                else -> 0
            }
        }
    }

    private fun readRequestBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT).orEmpty()
        if (transferEncoding.contains("chunked")) {
            return readChunkedBody(input)
        }
        val lengthHeader = headers["content-length"] ?: return ByteArray(0)
        val contentLength = lengthHeader.toIntOrNull()
            ?: throw HttpProtocolException(400, "Bad Request", "Invalid Content-Length header")
        if (contentLength < 0) {
            throw HttpProtocolException(400, "Bad Request", "Negative Content-Length")
        }
        if (contentLength > MAX_BODY_BYTES) {
            throw HttpProtocolException(413, "Payload Too Large", "Request body exceeds ${MAX_BODY_BYTES / (1024 * 1024)} MB limit")
        }
        if (contentLength == 0) return ByteArray(0)

        val buffer = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(buffer, offset, contentLength - offset)
            if (read < 0) {
                throw HttpProtocolException(400, "Bad Request", "Incomplete request body")
            }
            offset += read
        }
        return buffer
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        var chunkCount = 0
        while (true) {
            val sizeLine = readAsciiLine(input)
                ?: throw HttpProtocolException(400, "Bad Request", "Malformed chunked encoding")
            val hexPart = sizeLine.substringBefore(';').trim()
            val chunkSize = hexPart.toIntOrNull(16)
                ?: throw HttpProtocolException(400, "Bad Request", "Invalid chunk size")
            if (chunkSize < 0) {
                throw HttpProtocolException(400, "Bad Request", "Negative chunk size")
            }
            if (chunkSize == 0) {
                // Consume trailing CRLF/headers until blank line
                var trailerLines = 0
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                    if (++trailerLines > MAX_TRAILER_LINES) {
                        throw HttpProtocolException(431, "Request Header Fields Too Large", "Too many chunk trailers")
                    }
                }
                break
            }
            if (++chunkCount > MAX_CHUNKS) {
                throw HttpProtocolException(413, "Payload Too Large", "Too many chunks in request body")
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) {
                throw HttpProtocolException(413, "Payload Too Large", "Chunked request body exceeds limit")
            }
            var remaining = chunkSize
            val buf = ByteArray(minOf(chunkSize, 8192))
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(remaining, buf.size))
                if (read < 0) {
                    throw HttpProtocolException(400, "Bad Request", "Incomplete chunk data")
                }
                out.write(buf, 0, read)
                remaining -= read
            }
            // Consume CRLF after chunk payload
            readAsciiLine(input)
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else String(out.toByteArray(), StandardCharsets.ISO_8859_1)
            if (b == '\n'.code) {
                val arr = out.toByteArray()
                val len = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, len, StandardCharsets.ISO_8859_1)
            }
            if (out.size() > 8192) {
                throw HttpProtocolException(400, "Bad Request", "Line too long in chunked body")
            }
            out.write(b)
        }
    }

    private fun normalizePath(rawPath: String): String {
        val clean = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        return if (clean.length > 1 && clean.endsWith("/")) clean.dropLast(1) else clean
    }

    private fun decodePathSegment(segment: String): String {
        // Preserve literal '+' characters in path segments (URLDecoder treats '+' as space).
        return runCatching {
            URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(segment)
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val key = runCatching { URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name()) }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name()) }.getOrDefault(rawVal)
            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun writeResponse(output: OutputStream, response: HttpResponse) {
        val bodyBytes = response.body.toString().toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ${response.statusCode} ${response.reason}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)

        output.write(headers)
        output.write(bodyBytes)
        output.flush()
    }

    private fun route(req: HttpRequest): HttpResponse {
        val method = req.method
        val path = req.path

        // Public health check endpoint (no auth required)
        if (method == "GET" && path == "/api/health") {
            return okResponse(
                JSONObject().apply {
                    put("ok", true)
                    put("app", "DoubtBubble")
                    put("version", resolveAppVersion())
                }
            )
        }

        // Authenticate every other endpoint
        if (!isAuthorized(req.headers)) {
            return errorResponse(401, "Unauthorized", "Missing or invalid bearer token")
        }

        // Fail closed on mutating API requests when either repository is read-only.
        if (method != "GET" && (doubtRepo.isReadOnly || vaultRepo.isReadOnly)) {
            return errorResponse(
                503,
                "Service Unavailable",
                "Storage is read-only due to a previous data load error"
            )
        }

        val segments = path.split('/').filter { it.isNotEmpty() }

        // /api/folders
        if (segments.size == 2 && segments[0] == "api" && segments[1] == "folders") {
            return when (method) {
                "GET" -> handleGetFolders()
                "POST" -> handleCreateFolder(req.body)
                else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
            }
        }

        // /api/folders/{id}
        if (segments.size == 3 && segments[0] == "api" && segments[1] == "folders") {
            val id = decodePathSegment(segments[2])
            if (id.isNotBlank()) {
                return when (method) {
                    "PATCH" -> handleUpdateFolder(id, req.body)
                    else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
                }
            }
        }

        // /api/items
        if (segments.size == 2 && segments[0] == "api" && segments[1] == "items") {
            return when (method) {
                "GET" -> handleListItems(req.query)
                "POST" -> handleCreateItem(req.body)
                else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
            }
        }

        // /api/items/move (matched BEFORE /api/items/{id})
        if (segments.size == 3 && segments[0] == "api" && segments[1] == "items" && segments[2] == "move") {
            return when (method) {
                "POST" -> handleMoveItems(req.body)
                else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
            }
        }

        // /api/items/copy (matched BEFORE /api/items/{id})
        if (segments.size == 3 && segments[0] == "api" && segments[1] == "items" && segments[2] == "copy") {
            return when (method) {
                "POST" -> handleCopyItems(req.body)
                else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
            }
        }

        // /api/items/{id}/restore
        if (segments.size == 4 && segments[0] == "api" && segments[1] == "items" && segments[3] == "restore") {
            val id = decodePathSegment(segments[2])
            if (id.isNotBlank()) {
                return when (method) {
                    "POST" -> handleRestoreItem(id)
                    else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
                }
            }
        }

        // /api/items/{id}
        if (segments.size == 3 && segments[0] == "api" && segments[1] == "items") {
            val id = decodePathSegment(segments[2])
            if (id.isNotBlank()) {
                return when (method) {
                    "GET" -> handleGetItem(id)
                    "PATCH" -> handleUpdateItem(id, req.body)
                    "DELETE" -> handleSoftDeleteItem(id)
                    else -> errorResponse(405, "Method Not Allowed", "Method $method not allowed for $path")
                }
            }
        }

        return errorResponse(404, "Not Found", "Endpoint not found: $method $path")
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val authHeader = headers["authorization"]
        val bearerToken = if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            null
        }
        if (!bearerToken.isNullOrBlank() && McpBridgePrefs.isValidToken(appContext, bearerToken)) {
            return true
        }
        val customHeader = headers["x-doubtbubble-token"]
        return !customHeader.isNullOrBlank() && McpBridgePrefs.isValidToken(appContext, customHeader)
    }

    // --- Folder Handlers ---

    private fun handleGetFolders(): HttpResponse {
        val tree = synchronized(RepoLock.LOCK) {
            val subjects = vaultRepo.getSubjects()
            val allDoubts = doubtRepo.getAllDoubts(includeTrashed = false)
            val arr = JSONArray()
            for (subject in subjects) {
                arr.put(buildSubjectFolderJsonLocked(subject, allDoubts))
            }
            arr
        }
        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("folders", tree)
            }
        )
    }

    private fun buildSubjectFolderJsonLocked(
        subject: VaultSubject,
        activeDoubts: List<DoubtItem>
    ): JSONObject {
        val childChapters = vaultRepo.getChildChapters(subject.id, parentChapterId = null)
        val childrenArr = JSONArray()
        for (ch in childChapters) {
            childrenArr.put(buildChapterFolderJsonLocked(subject.id, ch, activeDoubts))
        }
        val directCount = activeDoubts.count {
            it.isVaulted && it.vaultSubjectId == subject.id && it.vaultChapterId.isNullOrBlank()
        }
        val subjectItems = activeDoubts.filter {
            it.isVaulted && it.vaultSubjectId == subject.id
        }
        val totalCount = DoubtRepository.deduplicateAggregatedItems(subjectItems).size
        return JSONObject().apply {
            put("id", subject.id)
            put("name", subject.name)
            put("parentId", JSONObject.NULL)
            put("subjectId", subject.id)
            put("kind", "subject")
            put("colorHex", subject.colorHex)
            put("directItemCount", directCount)
            put("itemCount", totalCount)
            put("children", childrenArr)
        }
    }

    private fun buildChapterFolderJsonLocked(
        subjectId: String,
        chapter: VaultChapter,
        activeDoubts: List<DoubtItem>
    ): JSONObject {
        val childChapters = vaultRepo.getChildChapters(subjectId, chapter.id)
        val childrenArr = JSONArray()
        for (kid in childChapters) {
            childrenArr.put(buildChapterFolderJsonLocked(subjectId, kid, activeDoubts))
        }
        val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
        val directCount = activeDoubts.count {
            it.isVaulted && it.vaultChapterId == chapter.id
        }
        val subtreeItems = activeDoubts.filter {
            it.isVaulted && it.vaultChapterId != null && it.vaultChapterId in subtreeIds
        }
        val totalCount = if (subtreeIds.size > 1) {
            DoubtRepository.deduplicateAggregatedItems(subtreeItems).size
        } else {
            subtreeItems.size
        }
        val effParent = vaultRepo.getEffectiveParentId(chapter.id) ?: subjectId
        return JSONObject().apply {
            put("id", chapter.id)
            put("name", chapter.name)
            put("parentId", effParent)
            put("subjectId", subjectId)
            put("kind", "folder")
            put("directItemCount", directCount)
            put("itemCount", totalCount)
            put("children", childrenArr)
        }
    }

    private fun handleCreateFolder(rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)
        val rawName = optNullableString(json, "name")?.trim().orEmpty()
        if (rawName.isEmpty()) {
            return errorResponse(400, "Bad Request", "Folder name cannot be empty")
        }
        val parentId = optNullableString(json, "parentId")?.takeIf { it.isNotBlank() }
        val colorHex = optNullableString(json, "colorHex")

        if (parentId == null) {
            val created = vaultRepo.addSubject(
                name = rawName,
                colorHex = colorHex ?: VaultRepository.SUBJECT_COLORS.first()
            )
            val folderJson = JSONObject().apply {
                put("id", created.id)
                put("name", created.name)
                put("parentId", JSONObject.NULL)
                put("subjectId", created.id)
                put("kind", "subject")
                put("colorHex", created.colorHex)
                put("directItemCount", 0)
                put("itemCount", 0)
                put("children", JSONArray())
            }
            return createdResponse(JSONObject().apply {
                put("ok", true)
                put("folder", folderJson)
            })
        }

        val createdChapter = synchronized(RepoLock.LOCK) {
            val parentSubject = vaultRepo.getSubjectById(parentId)
            val parentChapter = if (parentSubject == null) vaultRepo.getChapterById(parentId) else null
            when {
                parentSubject != null -> vaultRepo.addChapter(
                    subjectId = parentSubject.id,
                    name = rawName,
                    parentChapterId = null
                )
                parentChapter != null -> vaultRepo.addChapter(
                    subjectId = parentChapter.subjectId,
                    name = rawName,
                    parentChapterId = parentChapter.id
                )
                else -> null
            }
        } ?: return errorResponse(404, "Not Found", "Parent folder not found")

        val effParent = createdChapter.parentChapterId ?: createdChapter.subjectId
        val folderJson = JSONObject().apply {
            put("id", createdChapter.id)
            put("name", createdChapter.name)
            put("parentId", effParent)
            put("subjectId", createdChapter.subjectId)
            put("kind", "folder")
            put("directItemCount", 0)
            put("itemCount", 0)
            put("children", JSONArray())
        }
        return createdResponse(JSONObject().apply {
            put("ok", true)
            put("folder", folderJson)
        })
    }

    private fun handleUpdateFolder(id: String, rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)
        val hasName = json.has("name") && !json.isNull("name")
        val rawName = if (hasName) json.optString("name", "").trim() else null
        if (hasName && rawName.isNullOrEmpty()) {
            return errorResponse(400, "Bad Request", "Folder name cannot be empty")
        }
        val hasParent = json.has("parentId")
        val newParentId = if (hasParent) optNullableString(json, "parentId") else null
        val newColorHex = optNullableString(json, "colorHex")

        synchronized(RepoLock.LOCK) {
            val subject = vaultRepo.getSubjectById(id)
            if (subject != null) {
                if (hasParent && !newParentId.isNullOrBlank()) {
                    return errorResponse(400, "Bad Request", "Cannot move a top-level subject inside another folder")
                }
                if (rawName != null || newColorHex != null) {
                    vaultRepo.renameSubject(
                        id = subject.id,
                        newName = rawName ?: subject.name,
                        newColorHex = newColorHex
                    )
                }
                val updated = vaultRepo.getSubjectById(subject.id) ?: return errorResponse(404, "Not Found", "Folder not found")
                val activeDoubts = doubtRepo.getAllDoubts(includeTrashed = false)
                return okResponse(JSONObject().apply {
                    put("ok", true)
                    put("folder", buildSubjectFolderJsonLocked(updated, activeDoubts))
                })
            }

            val result = vaultRepo.updateChapter(
                id = id,
                newName = rawName,
                updateParent = hasParent,
                newParentId = newParentId
            )
            return when (result) {
                VaultRepository.ChapterUpdateResult.NotFound ->
                    errorResponse(404, "Not Found", "Folder not found")
                VaultRepository.ChapterUpdateResult.ParentNotFound ->
                    errorResponse(404, "Not Found", "Target parent folder not found")
                is VaultRepository.ChapterUpdateResult.InvalidRequest ->
                    errorResponse(400, "Bad Request", result.message)
                is VaultRepository.ChapterUpdateResult.Success -> {
                    if (result.movedCrossSubjectIds.isNotEmpty()) {
                        doubtRepo.reassignSubjectForChapters(
                            chapterIds = result.movedCrossSubjectIds,
                            newSubjectId = result.chapter.subjectId
                        )
                    }
                    val activeDoubts = doubtRepo.getAllDoubts(includeTrashed = false)
                    okResponse(JSONObject().apply {
                        put("ok", true)
                        put("folder", buildChapterFolderJsonLocked(result.chapter.subjectId, result.chapter, activeDoubts))
                    })
                }
            }
        }
    }

    // --- Item Handlers ---

    private fun handleListItems(query: Map<String, String>): HttpResponse {
        val includeTrashed = query["includeTrashed"].equals("true", ignoreCase = true)
        val trashedOnly = query["trashedOnly"].equals("true", ignoreCase = true)
        val folderIdFilter = query["folderId"]?.trim()?.takeIf { it.isNotEmpty() }
        val tagFilter = query["tag"]?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        val searchQ = query["q"]?.trim()?.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        val solvedParam = query["solved"]?.trim()?.lowercase(Locale.ROOT)
        val solvedFilter: Boolean? = when (solvedParam) {
            "true", "1" -> true
            "false", "0" -> false
            null, "" -> null
            else -> return errorResponse(400, "Bad Request", "Invalid 'solved' parameter; use true or false")
        }

        val resultArr = synchronized(RepoLock.LOCK) {
            var items = doubtRepo.getAllDoubts(includeTrashed = includeTrashed || trashedOnly)

            items = when {
                trashedOnly -> items.filter { it.trashed }
                includeTrashed -> items
                else -> items.filterNot { it.trashed }
            }

            if (folderIdFilter != null) {
                items = if (
                    folderIdFilter.equals("recent", ignoreCase = true) ||
                    folderIdFilter.equals("unfiled", ignoreCase = true)
                ) {
                    items.filter { !it.isVaulted }
                } else {
                    val isChapter = vaultRepo.getChapterById(folderIdFilter) != null
                    val isSubject = !isChapter && vaultRepo.getSubjectById(folderIdFilter) != null
                    when {
                        isChapter -> items.filter { it.isVaulted && it.vaultChapterId == folderIdFilter }
                        isSubject -> items.filter { it.isVaulted && it.vaultSubjectId == folderIdFilter }
                        else -> emptyList()
                    }
                }
            }

            if (tagFilter != null) {
                items = items.filter { item ->
                    item.tags.any { it.lowercase(Locale.ROOT) == tagFilter }
                }
            }

            if (solvedFilter != null) {
                items = items.filter { it.isEffectivelySolved == solvedFilter }
            }

            if (searchQ != null) {
                items = items.filter { item ->
                    val breadcrumb = vaultRepo.formatBreadcrumbPath(item.vaultSubjectId, item.vaultChapterId)
                    item.shortCode.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.title.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.content.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.solutionText.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.ocrText.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.subject.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.questionLabel.orEmpty().lowercase(Locale.ROOT).contains(searchQ) ||
                        item.sessionLabel.lowercase(Locale.ROOT).contains(searchQ) ||
                        item.tags.any { it.lowercase(Locale.ROOT).contains(searchQ) } ||
                        breadcrumb.lowercase(Locale.ROOT).contains(searchQ)
                }
            }

            val arr = JSONArray()
            for (item in items.sortedByDescending { it.createdAtMillis }) {
                arr.put(itemToJson(item))
            }
            arr
        }

        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("count", resultArr.length())
                put("items", resultArr)
            }
        )
    }

    private fun handleGetItem(id: String): HttpResponse {
        val item = doubtRepo.findDoubtByIdOrShortCode(id)
            ?: return errorResponse(404, "Not Found", "Item not found")
        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("item", itemToJson(item))
            }
        )
    }

    private fun handleCreateItem(rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)
        val title = optNullableString(json, "title")?.trim().orEmpty()
        val doubtText = (optNullableString(json, "doubtText") ?: optNullableString(json, "content"))?.trim().orEmpty()
        val solutionText = optNullableString(json, "solutionText")?.trim().orEmpty()
        if (title.isEmpty() && doubtText.isEmpty() && solutionText.isEmpty()) {
            return errorResponse(400, "Bad Request", "Provide at least 'title', 'doubtText', or 'solutionText'")
        }

        val rawType = optNullableString(json, "type") ?: optNullableString(json, "category")
        val category = parseCategory(rawType) ?: return errorResponse(
            400,
            "Bad Request",
            "Invalid type '$rawType'. Expected NOTE, DOUBT, or SKIPPED_OR"
        )
        val tags = parseTagsField(json)
        val solved = when {
            json.has("solved") -> json.optBoolean("solved", false)
            json.has("isSolved") -> json.optBoolean("isSolved", false)
            else -> false
        }
        val sessionLabel = optNullableString(json, "sessionLabel")?.trim().orEmpty()
        val subjectField = optNullableString(json, "subject")?.trim().orEmpty()
        val rawFolderId = optNullableString(json, "folderId")?.trim()

        val created = synchronized(RepoLock.LOCK) {
            var targetSubjectId: String? = null
            var targetChapterId: String? = null
            var resolvedSubjectName = subjectField

            if (!rawFolderId.isNullOrEmpty() &&
                !rawFolderId.equals("recent", ignoreCase = true) &&
                !rawFolderId.equals("unfiled", ignoreCase = true)
            ) {
                val targetSubject = vaultRepo.getSubjectById(rawFolderId)
                val targetChapter = if (targetSubject == null) vaultRepo.getChapterById(rawFolderId) else null
                when {
                    targetSubject != null -> {
                        targetSubjectId = targetSubject.id
                        targetChapterId = null
                        if (resolvedSubjectName.isEmpty()) resolvedSubjectName = targetSubject.name
                    }
                    targetChapter != null -> {
                        targetSubjectId = targetChapter.subjectId
                        targetChapterId = targetChapter.id
                        if (resolvedSubjectName.isEmpty()) {
                            resolvedSubjectName = vaultRepo.getSubjectById(targetChapter.subjectId)?.name.orEmpty()
                        }
                    }
                    else -> return errorResponse(404, "Not Found", "Target folder not found")
                }
            }

            doubtRepo.addApiDoubt(
                rawTitle = title,
                content = doubtText,
                subject = resolvedSubjectName,
                category = category,
                tags = tags,
                solved = solved,
                sessionLabel = sessionLabel,
                vaultSubjectId = targetSubjectId,
                vaultChapterId = targetChapterId,
                solutionText = solutionText
            )
        }

        return createdResponse(
            JSONObject().apply {
                put("ok", true)
                put("item", itemToJson(created))
            }
        )
    }

    private fun handleMoveItems(rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)
        val idsArr = json.optJSONArray("itemIds")
            ?: return errorResponse(400, "Bad Request", "Missing 'itemIds' array")
        val ids = mutableListOf<String>()
        for (i in 0 until idsArr.length()) {
            val id = idsArr.optString(i, "").trim()
            if (id.isNotEmpty()) ids.add(id)
        }
        if (ids.isEmpty()) {
            return errorResponse(400, "Bad Request", "'itemIds' array cannot be empty")
        }

        val rawTarget = optNullableString(json, "targetFolderId")?.trim()
        val moveResult = synchronized(RepoLock.LOCK) {
            var targetSubjectId: String? = null
            var targetChapterId: String? = null
            if (!rawTarget.isNullOrEmpty() &&
                !rawTarget.equals("recent", ignoreCase = true) &&
                !rawTarget.equals("unfiled", ignoreCase = true)
            ) {
                val targetSubject = vaultRepo.getSubjectById(rawTarget)
                val targetChapter = if (targetSubject == null) vaultRepo.getChapterById(rawTarget) else null
                when {
                    targetSubject != null -> {
                        targetSubjectId = targetSubject.id
                        targetChapterId = null
                    }
                    targetChapter != null -> {
                        targetSubjectId = targetChapter.subjectId
                        targetChapterId = targetChapter.id
                    }
                    else -> return errorResponse(404, "Not Found", "Target folder not found")
                }
            }
            doubtRepo.moveItemsToFolder(ids, targetSubjectId, targetChapterId)
        }

        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("movedCount", moveResult.movedCount)
                put("missingIds", JSONArray(moveResult.missingIds))
            }
        )
    }

    private fun handleCopyItems(rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)
        val idsArr = json.optJSONArray("itemIds")
            ?: return errorResponse(400, "Bad Request", "Missing 'itemIds' array")
        val ids = mutableListOf<String>()
        for (i in 0 until idsArr.length()) {
            val id = idsArr.optString(i, "").trim()
            if (id.isNotEmpty()) ids.add(id)
        }
        if (ids.isEmpty()) {
            return errorResponse(400, "Bad Request", "'itemIds' array cannot be empty")
        }

        val rawTarget = optNullableString(json, "targetFolderId")?.trim()
        val copyResult = synchronized(RepoLock.LOCK) {
            var targetSubjectId: String? = null
            var targetChapterId: String? = null
            var targetSubjectName = ""
            if (!rawTarget.isNullOrEmpty() &&
                !rawTarget.equals("recent", ignoreCase = true) &&
                !rawTarget.equals("unfiled", ignoreCase = true)
            ) {
                val targetSubject = vaultRepo.getSubjectById(rawTarget)
                val targetChapter = if (targetSubject == null) vaultRepo.getChapterById(rawTarget) else null
                when {
                    targetSubject != null -> {
                        targetSubjectId = targetSubject.id
                        targetChapterId = null
                        targetSubjectName = targetSubject.name
                    }
                    targetChapter != null -> {
                        targetSubjectId = targetChapter.subjectId
                        targetChapterId = targetChapter.id
                        targetSubjectName = vaultRepo.getSubjectById(targetChapter.subjectId)?.name.orEmpty()
                    }
                    else -> return errorResponse(404, "Not Found", "Target folder not found")
                }
            }
            doubtRepo.copyItemsToFolder(ids, targetSubjectId, targetChapterId, targetSubjectName)
        }

        val copiedArr = JSONArray()
        for (item in copyResult.copiedItems) {
            copiedArr.put(itemToJson(item))
        }
        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("copiedCount", copyResult.copiedCount)
                put("missingIds", JSONArray(copyResult.missingIds))
                put("items", copiedArr)
            }
        )
    }

    private fun handleUpdateItem(id: String, rawBody: String): HttpResponse {
        val json = parseJsonBody(rawBody)

        val title = if (json.has("title") && !json.isNull("title")) json.optString("title") else null
        val content = when {
            json.has("doubtText") && !json.isNull("doubtText") -> json.optString("doubtText")
            json.has("content") && !json.isNull("content") -> json.optString("content")
            else -> null
        }
        val solutionText = if (json.has("solutionText")) {
            if (json.isNull("solutionText")) "" else json.optString("solutionText")
        } else {
            null
        }
        val tags = if (json.has("tags")) {
            if (json.isNull("tags")) emptyList() else parseTagsField(json)
        } else {
            null
        }
        val solved: Boolean? = when {
            json.has("solved") && !json.isNull("solved") -> json.optBoolean("solved")
            json.has("isSolved") && !json.isNull("isSolved") -> json.optBoolean("isSolved")
            else -> null
        }
        val rawType = optNullableString(json, "type") ?: optNullableString(json, "category")
        val category = if (rawType != null) {
            parseCategory(rawType) ?: return errorResponse(
                400,
                "Bad Request",
                "Invalid type '$rawType'. Expected NOTE, DOUBT, or SKIPPED_OR"
            )
        } else {
            null
        }
        val subject = if (json.has("subject") && !json.isNull("subject")) json.optString("subject") else null
        val hasFolder = json.has("folderId")
        val rawFolderId = if (hasFolder) optNullableString(json, "folderId")?.trim() else null

        val updated = synchronized(RepoLock.LOCK) {
            if (doubtRepo.findDoubtByIdOrShortCode(id) == null) {
                return errorResponse(404, "Not Found", "Item not found")
            }

            var targetSubjectId: String? = null
            var targetChapterId: String? = null
            if (hasFolder && !rawFolderId.isNullOrEmpty() &&
                !rawFolderId.equals("recent", ignoreCase = true) &&
                !rawFolderId.equals("unfiled", ignoreCase = true)
            ) {
                val targetSubject = vaultRepo.getSubjectById(rawFolderId)
                val targetChapter = if (targetSubject == null) vaultRepo.getChapterById(rawFolderId) else null
                when {
                    targetSubject != null -> {
                        targetSubjectId = targetSubject.id
                        targetChapterId = null
                    }
                    targetChapter != null -> {
                        targetSubjectId = targetChapter.subjectId
                        targetChapterId = targetChapter.id
                    }
                    else -> return errorResponse(404, "Not Found", "Target folder not found")
                }
            }

            doubtRepo.patchDoubt(
                id = id,
                title = title,
                content = content,
                tags = tags,
                solved = solved,
                category = category,
                subject = subject,
                updateFolder = hasFolder,
                targetVaultSubjectId = targetSubjectId,
                targetVaultChapterId = targetChapterId,
                solutionText = solutionText
            )
        } ?: return errorResponse(404, "Not Found", "Item not found")

        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("item", itemToJson(updated))
            }
        )
    }

    private fun handleSoftDeleteItem(id: String): HttpResponse {
        val trashed = doubtRepo.softDeleteDoubt(id)
            ?: return errorResponse(404, "Not Found", "Item not found")
        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("item", itemToJson(trashed))
            }
        )
    }

    private fun handleRestoreItem(id: String): HttpResponse {
        val restored = doubtRepo.restoreDoubt(id)
            ?: return errorResponse(404, "Not Found", "Item not found")
        return okResponse(
            JSONObject().apply {
                put("ok", true)
                put("item", itemToJson(restored))
            }
        )
    }

    // --- Helpers ---

    private fun itemToJson(item: DoubtItem): JSONObject {
        val folderId = if (item.isVaulted) {
            item.vaultChapterId?.takeIf { it.isNotBlank() } ?: item.vaultSubjectId
        } else {
            null
        }
        return JSONObject().apply {
            put("id", item.id)
            put("shortCode", item.shortCode)
            put("title", item.title)
            put("doubtText", item.content)
            put("solutionText", item.solutionText)
            put("ocrText", item.ocrText)
            put("folderId", folderId ?: JSONObject.NULL)
            put("subjectId", if (item.isVaulted) item.vaultSubjectId ?: JSONObject.NULL else JSONObject.NULL)
            put("subject", item.subject)
            put("tags", JSONArray(item.tags))
            put("type", item.category)
            put("solved", item.isEffectivelySolved)
            put("trashed", item.trashed)
            put("trashedAt", item.trashedAt ?: JSONObject.NULL)
            put("createdAt", item.createdAtMillis)
            put("sessionLabel", item.sessionLabel)
            put("sessionId", item.sessionId ?: JSONObject.NULL)
            put("dateIso", item.dateIso)
            put("isVaulted", item.isVaulted)
            put("questionLabel", item.questionLabel ?: JSONObject.NULL)
            put("imagePath", item.imagePath ?: JSONObject.NULL)
        }
    }

    private fun parseJsonBody(rawBody: String): JSONObject {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return JSONObject()
        return JSONObject(trimmed)
    }

    private fun optNullableString(json: JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.optString(key)
    }

    private fun parseTagsField(json: JSONObject): List<String> {
        val arr = json.optJSONArray("tags") ?: return emptyList()
        val raw = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val tag = arr.optString(i, "")
            if (tag.isNotBlank()) raw.add(tag)
        }
        return DoubtItem.normalizeTags(raw)
    }

    private fun parseCategory(raw: String?): String? {
        if (raw.isNullOrBlank()) return DoubtItem.CATEGORY_NOTE
        return when (raw.trim().uppercase(Locale.ROOT)) {
            "NOTE" -> DoubtItem.CATEGORY_NOTE
            "DOUBT" -> DoubtItem.CATEGORY_DOUBT
            "SKIPPED_OR", "OR" -> DoubtItem.CATEGORY_SKIPPED_OR
            else -> null
        }
    }

    private fun resolveAppVersion(): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    appContext.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            }
            info.versionName?.takeIf { it.isNotBlank() } ?: FALLBACK_VERSION
        } catch (_: Exception) {
            FALLBACK_VERSION
        }
    }

    private fun okResponse(body: JSONObject) = HttpResponse(200, "OK", body)

    private fun createdResponse(body: JSONObject) = HttpResponse(201, "Created", body)

    private fun errorResponse(statusCode: Int, reason: String, message: String) =
        HttpResponse(
            statusCode,
            reason,
            JSONObject().apply {
                put("ok", false)
                put("error", message)
            }
        )

    companion object {
        private const val TAG = "McpHttpServer"
        const val DEFAULT_HOST = "127.0.0.1"
        const val DEFAULT_PORT = 8765
        private const val CORE_WORKERS = 2
        private const val MAX_WORKERS = 4
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
        private const val MAX_QUEUED_REQUESTS = 32
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 5 * 1024 * 1024
        private const val MAX_CHUNKS = 2048
        private const val MAX_TRAILER_LINES = 64
        private const val FALLBACK_VERSION = "3.1.2"
    }
}
