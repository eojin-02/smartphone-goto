package com.skygoto.astap

import android.content.Context
import com.skygoto.core.RaDec
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

data class AstapRun(
    val exitCode: Int,
    val timedOut: Boolean,
    val directory: File,
    val stdout: File,
    val stderr: File,
    val fields: Map<String, String>,
    val wcs: Map<String, String>,
    val millis: Long
) {
    val solved get() = !timedOut && exitCode == 0 && fields["PLTSOLVD"] == "T"
}

class AstapRunner(context: Context) {
    private val app = context.applicationContext

    suspend fun installCatalog(asset: String): File = withContext(Dispatchers.IO) {
        val dir = File(app.noBackupFilesDir, "astap/catalog")
        check(dir.mkdirs() || dir.isDirectory)
        val destination = File(dir, asset.substringAfterLast('/'))
        val temp = File.createTempFile("catalog", ".tmp", dir)
        try {
            app.assets.open(asset).use { input ->
                temp.outputStream().use { input.copyTo(it) }
            }
            check(temp.length() > 0 && temp.renameTo(destination))
            dir
        } finally {
            temp.delete()
        }
    }

    suspend fun run(
        image: File, catalogDir: File, catalog: String,
        fovDeg: Double, radiusDeg: Double, timeoutMillis: Long, hint: RaDec? = null
    ): AstapRun = withContext(Dispatchers.IO) {
        require(image.isFile && catalogDir.isDirectory && catalog.isNotBlank())
        require(fovDeg in 0.0..180.0 && radiusDeg in 0.0..180.0 && timeoutMillis > 0)
        val binary = File(app.applicationInfo.nativeLibraryDir, "libastap_cli.so")
        check(binary.isFile && binary.canExecute()) { "Missing or non-executable: $binary" }
        // Unique output paths prevent a failed solve from reading stale coordinates.
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "astap-").toFile()
        val stdout = File(dir, "stdout.txt")
        val stderr = File(dir, "stderr.txt")
        val args = listOf(
            binary.absolutePath, "-f", image.absolutePath,
            "-d", catalogDir.absolutePath + "/", "-D", catalog,
            "-fov", fovDeg.toString(), "-r", radiusDeg.toString(),
            "-o", File(dir, "result").absolutePath, "-log"
        ) + hintArgs(hint)
        val builder = ProcessBuilder(args).directory(dir).redirectOutput(stdout).redirectError(stderr)
        val start = System.nanoTime()
        val process = builder.start()
        val finished = try {
            process.outputStream.close()
            runInterruptible { process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor()
            }
        }
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        fun header(name: String): Map<String, String> {
            val file = File(dir, name)
            return if (finished && file.isFile) parseHeader(file.readText()) else emptyMap()
        }
        AstapRun(process.exitValue(), !finished, dir, stdout, stderr,
            header("result.ini"), header("result.wcs"), millis)
    }
}
