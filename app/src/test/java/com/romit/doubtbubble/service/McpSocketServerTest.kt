package com.romit.doubtbubble.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.BindException
import java.net.Socket
import java.nio.charset.StandardCharsets

class McpSocketServerTest {

    private fun createHealthServer(port: Int): McpSocketServer {
        return McpSocketServer(
            host = "127.0.0.1",
            port = port,
            onClient = { socket ->
                socket.use { s ->
                    val out = s.getOutputStream()
                    val body = """{"ok":true}""".toByteArray(StandardCharsets.UTF_8)
                    val response = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(StandardCharsets.ISO_8859_1)
                    out.write(response)
                    out.write(body)
                    out.flush()
                }
            }
        )
    }

    private fun sendHealthGet(port: Int): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            socket.getOutputStream().write(
                "GET /api/health HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.ISO_8859_1)
            )
            socket.getOutputStream().flush()
            return BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readText()
        }
    }

    @Test
    fun startServeAndStop_tracksActualListeningStateAndReleasesPort() {
        val server = createHealthServer(port = 0)
        assertEquals(McpSocketServer.State.STOPPED, server.state)
        assertFalse(server.isListening)
        assertNull(server.lastError)

        try {
            server.start()
            val boundPort = server.localPort
            assertTrue(boundPort > 0)
            assertEquals(McpSocketServer.State.RUNNING, server.state)
            assertTrue(server.isListening)
            assertNull(server.lastError)

            val response = sendHealthGet(boundPort)
            assertTrue(response.contains("200 OK"))
            assertTrue(response.contains(""""ok":true"""))

            // Stopping releases the port so a fresh server can immediately bind it.
            server.stop()
            assertEquals(McpSocketServer.State.STOPPED, server.state)
            assertFalse(server.isListening)

            val rebound = createHealthServer(port = boundPort)
            try {
                rebound.start()
                assertTrue(rebound.isListening)
                assertEquals(boundPort, rebound.localPort)
            } finally {
                rebound.stop()
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun portConflict_reportsErrorWithoutDisturbingRunningServer() {
        val first = createHealthServer(port = 0)
        try {
            first.start()
            val occupiedPort = first.localPort
            val second = createHealthServer(port = occupiedPort)

            var caughtBind = false
            try {
                second.start()
            } catch (_: BindException) {
                caughtBind = true
            }

            assertTrue(caughtBind)
            assertEquals(McpSocketServer.State.ERROR, second.state)
            assertFalse(second.isListening)
            assertNotNull(second.lastError)
            assertTrue(second.lastError!!.contains("already in use"))

            // First server remains completely healthy.
            assertEquals(McpSocketServer.State.RUNNING, first.state)
            assertTrue(first.isListening)
            assertTrue(sendHealthGet(occupiedPort).contains("200 OK"))
        } finally {
            first.stop()
        }
    }

    @Test
    fun repeatedStartAndStop_areIdempotentAndSafe() {
        val server = createHealthServer(port = 0)
        try {
            server.start()
            val port = server.localPort
            server.start()
            assertTrue(server.isListening)
            assertEquals(port, server.localPort)

            server.stop()
            server.stop()
            assertFalse(server.isListening)
            assertEquals(McpSocketServer.State.STOPPED, server.state)

            // Restart after stop works cleanly.
            server.start()
            assertTrue(server.isListening)
            assertEquals(McpSocketServer.State.RUNNING, server.state)
        } finally {
            server.stop()
        }
    }
}
