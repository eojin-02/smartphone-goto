package com.skygoto.astap

import android.graphics.BitmapFactory
import com.skygoto.core.RaDec
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CaptureSolution(val fovDeg: Double, val catalog: String, val run: AstapRun, val width: Int, val height: Int) {
    fun toSolveResult() = run.toSolveResult(width, height)
}

class CaptureSolver(private val runner: AstapRunner) {
    suspend fun solve(
        capture: AstapCapture, catalogDir: File, radiusDeg: Double, timeoutMillis: Long,
        hint: RaDec? = null
    ): CaptureSolution = withContext(Dispatchers.IO) {
        val image = capture.jpeg
        require(image.isFile && image.canRead() && image.length() > 0) { "Missing or empty JPEG" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(image.absolutePath, bounds)
        require(bounds.outMimeType == "image/jpeg") { "Expected JPEG" }
        val fov = capture.optics.verticalFov(bounds.outWidth, bounds.outHeight)
        val catalog = catalogForFov(fov)
        check(catalogDir.listFiles()?.any {
            it.name.startsWith("${catalog}_", ignoreCase = true) && it.extension == "001" &&
                it.isFile && it.canRead() && it.length() > 0
        } == true) { "Missing catalog $catalog for vertical FOV $fov" }
        val run = runner.run(image, catalogDir, catalog, fov, radiusDeg, timeoutMillis, hint)
        CaptureSolution(fov, catalog, run, bounds.outWidth, bounds.outHeight)
    }
}
