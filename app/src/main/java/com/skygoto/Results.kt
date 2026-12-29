package com.skygoto

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.provider.MediaStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal object Results {
    fun sessions(ctx: Context) = File(ctx.filesDir, "sessions").listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith("pending-") && File(it, "session.jsonl").isFile }
        .sortedByDescending { it.lastModified() }.map { it.name }

    fun download(ctx: Context, base: String, id: String): File {
        require(id.matches(Regex("[a-zA-Z0-9_.-]+")))
        val target = File(ctx.cacheDir, "$id.png")
        if (target.isFile) return target
        val conn = URL("$base/sessions/$id/result/file").openConnection() as HttpURLConnection
        val tmp = File.createTempFile("sky", ".png", ctx.cacheDir)
        try {
            conn.connectTimeout = 5000
            conn.readTimeout = 30000
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, opts)
            check(opts.outWidth > 0 && opts.outHeight > 0) { "이미지를 읽을 수 없습니다" }
            check(tmp.renameTo(target))
            return target
        } finally { conn.disconnect(); tmp.delete() }
    }

    fun preview(file: File): android.graphics.Bitmap {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, opts)
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > 1600)
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
        opts.inJustDecodeBounds = false
        return checkNotNull(BitmapFactory.decodeFile(file.path, opts))
    }

    fun save(ctx: Context, file: File) {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SkyGoTo")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            file.inputStream().use { input -> checkNotNull(resolver.openOutputStream(uri)).use { input.copyTo(it) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
