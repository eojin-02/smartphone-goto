package com.skygoto.core.data

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import androidx.work.*
import javax.net.ssl.SSLException
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

class DngUploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        val ids = inputData.getLongArray("photos") ?: return Result.failure()
        val prefs = prefs(applicationContext)
        fun status(message: String) { prefs.edit().putString(id, message).apply() }
        var done = 0
        return try {
            status("서버 연결 중 · ${ids.size}장")
            val base = inputData.getString("destination") ?: UploadServer.LOCAL
            UploadServer.client(applicationContext, base).upload(id, Build.MODEL, ids.size, { n ->
                val collection = if (inputData.getBoolean("downloads", false))
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val uri = ContentUris.withAppendedId(collection, ids[n - 1])
                applicationContext.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
            }, { isStopped }) {
                done = it
                status("전송 확인 $done/${ids.size}장")
            }
            status("업로드 완료 · $done/${ids.size}장")
            Result.success()
        } catch (e: Exception) {
            val retryable = when (e) {
                is FileNotFoundException, is SSLException -> false
                is DngApi.HttpError -> e.code >= 500 || e.code == 408 || e.code == 429
                is IOException -> true
                else -> false
            }
            val retry = retryable && runAttemptCount < 6
            val reason = when (e) {
                is FileNotFoundException -> "원본 파일을 찾을 수 없습니다"
                is DngApi.HttpError -> "HTTP ${e.code}"
                is SSLException -> "서버 인증서와 주소 확인"
                is IOException -> "네트워크와 서버 연결 확인"
                else -> e.message ?: e.javaClass.simpleName
            }
            status("${if (retry) "재시도 대기" else "전송 실패"} · $done/${ids.size}장 · $reason")
            if (retry) Result.retry() else Result.failure()
        }
    }

    companion object {
        fun prefs(ctx: Context) = ctx.getSharedPreferences("raw_upload_v1", Context.MODE_PRIVATE)

        fun enqueue(ctx: Context, photos: LongArray, id: String = "raw-${UUID.randomUUID()}", downloads: Boolean = false, destination: String = UploadServer.current(ctx)) {
            require(photos.size in 1..100)
            val p = prefs(ctx)
            val last = p.getString("last", null)
            val base = if (last == id) p.getString("server:$id", null) ?: UploadServer.LOCAL
                else destination
            val fromDownloads = if (last == id) p.getBoolean("downloads", false) else downloads
            val edit = p.edit()
            if (last != id) {
                edit.putString("server:$id", base).putBoolean("downloads", fromDownloads).putString("last", id).putString("photos", photos.joinToString(","))
                    .putString(id, "전송 대기 · ${photos.size}장")
            }
            edit.apply()
            // adb reverse works on loopback even when the phone has no Wi-Fi.
            val request = OneTimeWorkRequestBuilder<DngUploadWorker>()
                .setInputData(workDataOf("id" to id, "photos" to photos, "downloads" to fromDownloads, "destination" to base)).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("upload-$id", ExistingWorkPolicy.KEEP, request)
        }
    }
}
