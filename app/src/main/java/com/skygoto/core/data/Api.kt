package com.skygoto.core.data

import com.google.gson.Gson
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class Api(private val base: String) {
    class HttpError(val code: Int) : IOException("HTTP $code")

    private fun request(path: String, method: String = "GET", body: ByteArray? = null,
                        type: String = "application/json", hash: Boolean = false): String {
        val conn = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.requestMethod = method
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", type)
                if (hash) conn.setRequestProperty("X-SHA256",
                    MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) })
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            if (conn.responseCode !in 200..299) throw HttpError(conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun result(id: String) = request("/sessions/$id/result")

    fun upload(dir: File, id: String, target: String, ra: Double, dec: Double, count: Int) {
        val root = "/sessions/$id"
        val meta = mapOf("id" to id, "target" to target, "ra" to ra, "dec" to dec,
            "framesExpected" to count, "device" to "sim-or-device")
        request("/sessions", "POST", Gson().toJson(meta).toByteArray())
        for (n in 1..count) {
            val path = "$root/frames/$n"
            request(path, "PUT", File(dir, "$n.raw").readBytes(), "application/octet-stream", true)
            request("$path/weightmap", "PUT", File(dir, "$n.npy").readBytes(), "application/octet-stream", true)
        }
        val local = File(dir, "session.jsonl").readText()
        val remote = try { request("$root/log") } catch (e: HttpError) {
            if (e.code != 404) throw e
            ""
        }
        check(local.startsWith(remote)) { "Session log conflict" }
        if (local != remote) request("$root/log", "PUT", local.substring(remote.length).toByteArray(), "application/x-ndjson")
        if (com.google.gson.JsonParser.parseString(result(id)).asJsonObject["state"].asString == "none")
            request("$root/stack", "POST", byteArrayOf())
    }
}
