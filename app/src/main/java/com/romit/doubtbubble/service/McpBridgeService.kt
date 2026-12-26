package com.romit.doubtbubble.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.McpBridgePrefs
import com.romit.doubtbubble.ui.SettingsActivity
import java.util.concurrent.CopyOnWriteArrayList

class McpBridgeService : Service() {

    enum class State {
        STOPPED,
        STARTING,
        RUNNING,
        ERROR
    }

    private val serviceLock = Any()
    private var httpServer: McpHttpServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        McpBridgePrefs.getOrCreateToken(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServer(clearError = true)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val foregroundOk = startForegroundCompat()
        if (!foregroundOk) {
            val message = lastError ?: "Could not start MCP Bridge foreground service"
            updateState(State.ERROR, error = message, running = false)
            Toast.makeText(this, "MCP Bridge failed to start: $message", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        synchronized(serviceLock) {
            val existing = httpServer
            if (existing != null && existing.isListening) {
                updateState(State.RUNNING, error = null, running = true)
                return START_STICKY
            }
            if (existing != null) {
                runCatching { existing.stop() }
                httpServer = null
            }

            updateState(State.STARTING, error = null, running = false)
            try {
                val server = McpHttpServer(
                    context = this,
                    host = McpHttpServer.DEFAULT_HOST,
                    port = McpHttpServer.DEFAULT_PORT,
                    onUnexpectedStop = { reason -> handleUnexpectedServerStop(reason) }
                )
                server.start()
                if (!server.isListening) {
                    val err = server.lastError
                        ?: "Server did not enter listening state on ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}"
                    runCatching { server.stop() }
                    throw IllegalStateException(err)
                }
                httpServer = server
                updateState(State.RUNNING, error = null, running = true)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start MCP Bridge server", e)
                val message = e.message?.takeIf { it.isNotBlank() }
                    ?: McpSocketServer.formatBindError(e, McpHttpServer.DEFAULT_HOST, McpHttpServer.DEFAULT_PORT)
                updateState(State.ERROR, error = message, running = false)
                Toast.makeText(
                    this,
                    "MCP Bridge failed to start: $message",
                    Toast.LENGTH_LONG
                ).show()
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val preserveError = currentState == State.ERROR
        stopServer(clearError = !preserveError)
        super.onDestroy()
    }

    private fun handleUnexpectedServerStop(reason: String) {
        synchronized(serviceLock) {
            httpServer = null
            updateState(State.ERROR, error = reason, running = false)
        }
        mainHandler.post {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun stopServer(clearError: Boolean) {
        synchronized(serviceLock) {
            val server = httpServer
            httpServer = null
            if (server != null) {
                runCatching { server.stop() }
            }
            if (clearError) {
                updateState(State.STOPPED, error = null, running = false)
            } else {
                updateState(currentState, error = lastError, running = false)
            }
        }
    }

    private fun startForegroundCompat(): Boolean {
        return try {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.mcp_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)

            val openSettingsIntent = PendingIntent.getActivity(
                this,
                101,
                SettingsActivity.createIntent(this).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val stopPendingIntent = PendingIntent.getService(
                this,
                102,
                stopIntent(this),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_bubble)
                .setContentTitle(getString(R.string.mcp_notification_title))
                .setContentText(getString(R.string.mcp_notification_text))
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openSettingsIntent)
                .addAction(R.drawable.ic_close, getString(R.string.action_stop), stopPendingIntent)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground mode for MCP Bridge", e)
            lastError = e.message?.takeIf { it.isNotBlank() } ?: "Foreground notification denied by system"
            false
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    companion object {
        private const val TAG = "McpBridgeService"
        private const val CHANNEL_ID = "mcp_bridge_channel"
        private const val NOTIFICATION_ID = 2042
        const val ACTION_START = "com.romit.doubtbubble.action.MCP_START"
        const val ACTION_STOP = "com.romit.doubtbubble.action.MCP_STOP"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val runningListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
        private val stateListeners = CopyOnWriteArrayList<(State, String?) -> Unit>()

        @Volatile
        var currentState: State = State.STOPPED
            private set

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var lastError: String? = null
            private set

        fun startIntent(context: Context): Intent =
            Intent(context, McpBridgeService::class.java).apply { action = ACTION_START }

        fun stopIntent(context: Context): Intent =
            Intent(context, McpBridgeService::class.java).apply { action = ACTION_STOP }

        fun addRunningListener(listener: (Boolean) -> Unit) {
            runningListeners.addIfAbsent(listener)
        }

        fun removeRunningListener(listener: (Boolean) -> Unit) {
            runningListeners.remove(listener)
        }

        fun addStateListener(listener: (State, String?) -> Unit) {
            stateListeners.addIfAbsent(listener)
        }

        fun removeStateListener(listener: (State, String?) -> Unit) {
            stateListeners.remove(listener)
        }

        fun clearErrorIfStopped() {
            if (!isRunning && currentState == State.ERROR) {
                updateState(State.STOPPED, error = null, running = false)
            }
        }

        private fun updateState(newState: State, error: String?, running: Boolean) {
            currentState = newState
            lastError = error
            isRunning = running
            mainHandler.post {
                for (listener in runningListeners) {
                    listener(running)
                }
                for (listener in stateListeners) {
                    listener(newState, error)
                }
            }
        }
    }
}
