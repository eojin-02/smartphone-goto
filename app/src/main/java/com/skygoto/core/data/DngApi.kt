package com.skygoto.core.data

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Camera sessions have no simulated coordinates, weight maps or stack jobs. */
internal class DngApi(base: String, private val configure: (HttpURLConnection) -> Unit = {}) {
    class HttpError(val code: Int) : IOException("HTTP $code")
    private val sessions = base.trimEnd('/') + "/sessions"

    private fun send(path: String, method: String, size: Long = 0, hash: String? = null,
                     write: ((OutputStream) -> Unit)? = null): String {
        val conn = URL(sessions + path).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.requestMethod = method
            configure(conn)
            if (write != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(size)
                conn.setRequestProperty("Content-Type", if (hash == null) "application/json" else "application/octet-stream")
                if (hash != null) conn.setRequestProperty("X-SHA256", hash)
                conn.outputStream.use(write)
            }
            if (conn.responseCode !in 200..299) throw HttpError(conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    fun checkServer(): String {
        val result = send("/s_smoke_1798698441/result", "GET")
        return JsonParser.parseString(result).asJsonObject["state"].asString
    }

    fun upload(id: String, device: String, count: Int, open: (Int) -> InputStream,
               cancelled: () -> Boolean, progress: (Int) -> Unit) {
        require(id.matches(Regex("raw-[a-f0-9-]{36}")) && count in 1..100)
        val body = Gson().toJson(mapOf("id" to id, "device" to device, "target" to "실촬영",
            "framesExpected" to count)).toByteArray()
        send("", "POST", body.size.toLong()) { it.write(body) }
        val remote = JsonParser.parseString(send("/$id/frames", "GET")).asJsonArray.associate {
            val row = it.asJsonObject
            row["n"].asInt to row["sha256"].asString
        }
        val buffer = ByteArray(65536)
        for (n in 1..count) {
            if (cancelled()) throw IOException("전송 중단")
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            open(n).use { input ->
                while (true) {
                    val len = input.read(buffer)
                    if (len < 0) break
                    digest.update(buffer, 0, len)
                    size += len
                }
            }
            check(size > 0) { "빈 DNG 파일" }
            val sha = digest.digest().joinToString("") { "%02x".format(it) }
            if (n in remote) {
                check(remote[n] == sha) { "$n 번 원본과 서버 파일 불일치" }
            } else {
                val reply = send("/$id/frames/$n", "PUT", size, sha) { out ->
                    open(n).use { input ->
                        while (true) {
                            if (cancelled()) throw IOException("전송 중단")
                            val len = input.read(buffer)
                            if (len < 0) break
                            out.write(buffer, 0, len)
                        }
                    }
                }
                check(JsonParser.parseString(reply).asJsonObject["sha256"].asString == sha) { "서버 검증 실패" }
            }
            progress(n)
        }
    }
}
