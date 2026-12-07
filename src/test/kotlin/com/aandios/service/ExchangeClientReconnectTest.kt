/*
 * Copyright (C) 2026 Sergey Orlov
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package com.aandios.service

import com.aandios.config.ExchangeConfig
import com.aandios.exchange.ExchangeAdapter
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertTrue

class ExchangeClientReconnectTest {

    @Test
    fun `reconnects after silence timeout when peer ignores the close handshake`() = runBlocking {
        val tradeReceived = CompletableDeferred<Unit>()

        val server = RawWebSocketServer { connectionNo, socket ->
            if (connectionNo >= 2) {
                Thread.sleep(100)
                sendWebSocketText(
                    socket,
                    """{"e":"aggTrade","s":"BTCUSDT","p":"50000","q":"1","T":1,"m":false}"""
                )
            }
        }

        val url = "ws://127.0.0.1:${server.port}/ws"

        val node = JsonNodeFactory.instance.objectNode().put("e", "aggTrade")
        val adapter = mockk<ExchangeAdapter>(relaxed = true)
        every { adapter.supportsCombinedStream() } returns true
        every { adapter.getCombinedStreamUrl(any()) } returns url
        every { adapter.parseCombinedFrame(any()) } returns ("BTCUSDT" to node)
        every { adapter.isTradeMessageNode(any()) } returns true

        val processor = mockk<TradeProcessor>(relaxed = true)
        every {
            processor.process(any<JsonNode>(), any<String>(), any<String>())
        } answers {
            tradeReceived.complete(Unit)
        }

        val client = ExchangeClient(
            config = ExchangeConfig(
                name = "Test",
                symbols = listOf("btcusdt"),
                enabled = true,
                collectLiquidations = false
            ),
            processor = processor,
            adapter = adapter,
            combinedSilenceTimeoutMs = 300,
            watchdogCheckIntervalMs = 50,
            reconnectBaseDelayMs = 50
        )

        try {
            client.start()

            withTimeout(8_000) {
                tradeReceived.await()
            }

            assertTrue(server.connections.get() >= 2)
            assertTrue(client.isConnected())
        } finally {
            client.stop()
            server.close()
        }
    }
}

private class RawWebSocketServer(
    private val onConnection: (Int, Socket) -> Unit
) : AutoCloseable {

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val acceptThread: Thread

    val connections = AtomicInteger(0)
    val port: Int
        get() = serverSocket.localPort

    init {
        acceptThread = thread(name = "raw-websocket-server", isDaemon = true) {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (e: IOException) {
                    break
                }

                sockets += socket
                try {
                    performHandshake(socket)
                    onConnection(connections.incrementAndGet(), socket)
                } catch (e: Exception) {
                    println("TEST-SERVER: connection failed: ${e.message}")
                }
            }
        }
    }

    private fun performHandshake(socket: Socket) {
        val request = readHeaders(socket.getInputStream())
        val key = request.lineSequence()
            .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?: error("missing Sec-WebSocket-Key")

        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        )

        socket.getOutputStream().apply {
            write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    ).toByteArray()
            )
            flush()
        }
    }

    private fun readHeaders(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        var tail = 0
        while (true) {
            val byte = input.read()
            if (byte == -1) break
            buffer.write(byte)
            tail = (tail shl 8) or byte
            if (tail == 0x0D0A0D0A) break
        }
        return buffer.toString(Charsets.ISO_8859_1)
    }

    override fun close() {
        serverSocket.close()
        synchronized(sockets) {
            sockets.forEach { runCatching { it.close() } }
            sockets.clear()
        }
        acceptThread.join(1_000)
    }
}

private fun sendWebSocketText(socket: Socket, text: String) {
    val payload = text.toByteArray(Charsets.UTF_8)
    require(payload.size < 126) { "test frame is too large" }

    socket.getOutputStream().apply {
        write(0x81)
        write(payload.size)
        write(payload)
        flush()
    }
}
