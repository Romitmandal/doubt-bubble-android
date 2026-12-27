package com.romit.doubtbubble.service

import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin loopback socket lifecycle wrapper (zero Android dependencies) backing [McpHttpServer].
 * Ensures honest listening status, clean port release on stop, idempotent start/stop,
 * clear port-conflict errors, and unexpected accept-loop exit reporting.
 */
internal class McpSocketServer(
    private val host: String,
    private val port: Int,
    private val coreWorkers: Int = 2,
    private val maxWorkers: Int = 4,
    private val workerKeepAliveSeconds: Long = 30L,
    private val maxQueuedRequests: Int = 32,
    private val onClient: (Socket) -> Unit,
    private val onLogInfo: (String) -> Unit = {},
    private val onLogWarn: (String) -> Unit = {},
    private val onUnexpectedStop: (String) -> Unit = {}
) {
    enum class State {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR
    }

    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    val isRunning: Boolean
        get() = running.get()

    val isListening: Boolean
        get() {
            val socket = serverSocket
            val thread = acceptThread
            return running.get() &&
                socket != null &&
                socket.isBound &&
                !socket.isClosed &&
                thread != null &&
                thread.isAlive
        }

    val localPort: Int
        get() = serverSocket?.localPort?.takeIf { it > 0 } ?: port

    @Throws(IOException::class)
    fun start() {
        synchronized(lifecycleLock) {
            if (isListening) return
            if (running.get() || serverSocket != null || acceptThread != null || workerPool != null) {
                stopLocked(targetState = State.STOPPED, errorMessage = null)
            }

            state = State.STARTING
            lastError = null
            running.set(true)

            var socket: ServerSocket? = null
            var pool: ExecutorService? = null
            try {
                val bindAddress = InetAddress.getByName(host)
                socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddress, port), 50)
                }
                pool = ThreadPoolExecutor(
                    coreWorkers,
                    maxWorkers,
                    workerKeepAliveSeconds,
                    TimeUnit.SECONDS,
                    ArrayBlockingQueue(maxQueuedRequests),
                    { runnable -> Thread(runnable, "McpBridgeWorker").apply { isDaemon = true } },
                    ThreadPoolExecutor.AbortPolicy()
                )
                serverSocket = socket
                workerPool = pool

                val boundSocket = socket
                val boundPool = pool
                val thread = Thread({
                    acceptLoop(boundSocket, boundPool)
                }, "McpBridgeAccept").apply { isDaemon = true }
                acceptThread = thread
                thread.start()

                state = State.RUNNING
                lastError = null
                onLogInfo("MCP Bridge HTTP server listening on $host:${boundSocket.localPort}")
            } catch (e: Exception) {
                val message = formatBindError(e, host, port)
                running.set(false)
                runCatching { socket?.close() }
                runCatching { pool?.shutdownNow() }
                serverSocket = null
                workerPool = null
                acceptThread = null
                state = State.ERROR
                lastError = message
                if (e is BindException) {
                    throw BindException(message).apply { initCause(e) }
                }
                if (e is IOException) throw IOException(message, e)
                throw IOException(message, e)
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            stopLocked(targetState = State.STOPPED, errorMessage = null)
        }
    }

    private fun stopLocked(targetState: State, errorMessage: String?) {
        val hadResources = running.get() || serverSocket != null || acceptThread != null || workerPool != null
        running.set(false)

        val socket = serverSocket
        serverSocket = null
        if (socket != null) {
            runCatching { socket.close() }
        }

        val thread = acceptThread
        acceptThread = null
        if (thread != null) {
            thread.interrupt()
        }

        val pool = workerPool
        workerPool = null
        if (pool != null) {
            runCatching { pool.shutdownNow() }
        }

        if ((thread != null && Thread.currentThread() !== thread) || pool != null) {
            Thread({
                if (thread != null && Thread.currentThread() !== thread) {
                    runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
                }
                if (pool != null) {
                    runCatching { pool.awaitTermination(STOP_JOIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                }
            }, "McpServerStop").apply {
                isDaemon = true
                start()
            }
        }

        state = targetState
        lastError = errorMessage
        if (hadResources) {
            onLogInfo("MCP Bridge HTTP server stopped")
        }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        var unexpectedError: String? = null
        try {
            while (running.get() && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: SocketException) {
                    if (running.get()) {
                        unexpectedError = e.message?.takeIf { it.isNotBlank() }
                            ?: "Server socket closed unexpectedly"
                    }
                    break
                } catch (e: IOException) {
                    if (running.get()) {
                        unexpectedError = e.message?.takeIf { it.isNotBlank() }
                            ?: "Server accept error"
                        onLogWarn("Accept loop error: $unexpectedError")
                    }
                    break
                }

                try {
                    pool.execute { onClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                } catch (_: Exception) {
                    runCatching { client.close() }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                unexpectedError = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            }
        }

        val shouldNotifyUnexpected = synchronized(lifecycleLock) {
            // Only flip state if this thread still owns the active socket/session.
            if (serverSocket === socket && unexpectedError != null && running.get()) {
                running.set(false)
                serverSocket = null
                acceptThread = null
                runCatching { socket.close() }
                val activePool = workerPool
                workerPool = null
                runCatching { activePool?.shutdownNow() }
                state = State.ERROR
                lastError = unexpectedError
                true
            } else {
                false
            }
        }

        val notifyError = unexpectedError
        if (shouldNotifyUnexpected && notifyError != null) {
            onUnexpectedStop(notifyError)
        }
    }

    companion object {
        private const val STOP_JOIN_TIMEOUT_MS = 500L

        internal fun formatBindError(error: Throwable, host: String, port: Int): String {
            val raw = error.message.orEmpty()
            val isAddressInUse = error is BindException ||
                raw.contains("EADDRINUSE", ignoreCase = true) ||
                raw.contains("Address already in use", ignoreCase = true)
            return if (isAddressInUse) {
                "Port $port is already in use on $host — stop the other DoubtBubble MCP Bridge and retry"
            } else {
                raw.takeIf { it.isNotBlank() } ?: "Could not bind $host:$port"
            }
        }
    }
}
