package com.skygoto.core.data

import android.content.Context
import androidx.work.*
import com.skygoto.BuildConfig
import java.io.File
import java.io.IOException

class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        val target = inputData.getString("target") ?: return Result.failure()
        val dir = File(applicationContext.filesDir, "sessions/$id")
        return try {
            Api(BuildConfig.API_BASE).upload(dir, id, target, inputData.getDouble("ra", 0.0),
                inputData.getDouble("dec", 0.0), inputData.getInt("count", 18))
            Result.success()
        } catch (e: Api.HttpError) {
            if (e.code >= 500 || e.code in listOf(408, 429)) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Result.retry()
        } catch (e: IllegalStateException) {
            Result.failure()
        }
    }

    companion object {
        fun enqueue(ctx: Context, id: String, target: String, ra: Double, dec: Double, count: Int) {
            val task = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf("id" to id, "target" to target, "ra" to ra, "dec" to dec, "count" to count))
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("upload-$id", ExistingWorkPolicy.KEEP, task)
        }
    }
}
