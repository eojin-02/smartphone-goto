package com.skygoto

import com.skygoto.core.data.DngApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import kotlin.concurrent.thread

/** 카메라 RAW 업로드 → 합성 요청. 서버 응답만 흉내 낸다. */
class DngApiTest {
    private val id = "raw-00000000-0000-4000-8000-000000000001"

    private fun serve(state: String, stackCode: Int = 202, block: (DngApi) -> Unit): List<String> {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                while (true) {
                    val socket = try { server.accept() } catch (e: SocketException) { break }
                    socket.use { answer(it, state, stackCode, calls) }
                }
            }
            block(DngApi("http://127.0.0.1:${server.localPort}"))
        }
        return calls
    }

    private fun answer(socket: Socket, state: String, stackCode: Int, calls: MutableList<String>) {
        val input = socket.getInputStream().buffered()
        fun line() = buildString {
            while (true) { val c = input.read(); if (c < 0 || c == 10) break; if (c != 13) append(c.toChar()) }
        }
        val (method, path) = line().split(" ")
        val size = generateSequence { line().ifEmpty { null } }.toList()
            .firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(":")?.trim()?.toInt() ?: 0
        val body = ByteArray(size) { input.read().toByte() }
        calls += "$method ${path.removePrefix("/sessions")}"
        val sha = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        val reply = when {
            path.endsWith("/result") -> """{"state":"$state"}"""
            path.endsWith("/frames") -> "[]"
            "/frames/" in path -> """{"sha256":"$sha"}"""
            else -> "{}"
        }
        val code = if (path.endsWith("/stack")) stackCode else 200
        socket.getOutputStream().write(
            "HTTP/1.1 $code X\r\nContent-Length: ${reply.length}\r\nConnection: close\r\n\r\n$reply".toByteArray())
    }

    @Test
    fun uploadThenRequestStackOnce() {
        val calls = serve("none") { api ->
            api.upload(id, "test", 2, { n -> byteArrayOf(n.toByte()).inputStream() }, { false }) {}
            api.requestStack(id)
        }
        assertEquals(listOf("POST ", "GET /$id/frames", "PUT /$id/frames/1", "PUT /$id/frames/2",
            "GET /$id/result", "POST /$id/stack"), calls)
    }

    @Test
    fun retryDoesNotStackTwice() {
        for (state in listOf("queued", "running", "done"))
            assertEquals(state, listOf("GET /$id/result"), serve(state) { it.requestStack(id) })
        assertEquals("GET /$id/result, POST /$id/stack", serve("failed") { it.requestStack(id) }.joinToString())
    }

    /** 요청이 실패하면 예외가 나야 WorkManager가 다시 시도한다. */
    @Test
    fun stackFailureIsReported() {
        serve("none", stackCode = 503) { api ->
            assertEquals(503, assertThrows(DngApi.HttpError::class.java) { api.requestStack(id) }.code)
        }
    }
}
