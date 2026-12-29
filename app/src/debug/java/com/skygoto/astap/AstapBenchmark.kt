package com.skygoto.astap

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.skygoto.core.Frame
import com.skygoto.core.RaDec
import com.skygoto.core.SolverPort
import java.io.File
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.*

class AstapBenchmark : Instrumentation() {
    override fun onCreate(arguments: Bundle?) = start()

    override fun onStart() {
        val report = Bundle()
        val code = try {
            runBlocking { benchmark(report) }
            Activity.RESULT_OK
        } catch (e: Exception) {
            report.putString("failure", e.stackTraceToString().take(1500))
            Activity.RESULT_CANCELED
        }
        finish(code, report)
    }

    private suspend fun benchmark(report: Bundle) = coroutineScope {
        val app = targetContext
        val runner = AstapRunner(app)
        val db = runner.installCatalog("astap/w08_0101.001")
        val jpeg = File(app.cacheDir, "benchmark.jpg")
        app.assets.open("astap/test.jpg").use { input ->
            jpeg.outputStream().use { input.copyTo(it) }
        }
        val capture = AstapCapture(jpeg, CaptureOptics(4.0, 6.03, 4.5225, 1.0, 1.0, true))
        // Frame acts only as a lookup key. The provider owns the actual JPEG.
        val frame = Frame(1, 4284, 5712, FloatArray(0), ByteArray(0), 1.0, 100)
        fun port(source: AstapCapture = capture, timeout: Long = 60000): SolverPort =
            AstapSolver(CaptureSolver(runner), db, timeout) {
                check(it === frame)
                source
            }
        val solver = port()
        fun outputs() = app.cacheDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("astap-") }.toSet()
        val rows = mutableListOf<String>()
        val seconds = Regex("""Solved in ([0-9.]+) sec""")
        // Alternate conditions to limit the effect of drift. No warm-up.
        var passed = 0
        repeat(5) { round ->
            for (blind in listOf(true, false)) {
                val before = outputs()
                val hint = if (blind) null else RaDec(112.5, 37.0)
                val result = solver.solve(frame, hint, if (blind) 180.0 else 5.0)
                val value = result.getOrNull()
                val dir = (outputs() - before).singleOrNull()
                val log = dir?.resolve("stdout.txt")?.takeIf { it.isFile }?.readText().orEmpty()
                val sec = seconds.find(log)?.groupValues?.get(1)
                val ini = dir?.resolve("result.ini")?.takeIf { it.isFile }?.readText().orEmpty()
                val fov = Regex("""-fov ([0-9.]+)""").find(ini)?.groupValues?.get(1)
                val id = (if (blind) "A" else "B") + (round + 1)
                val row = listOf(id, result.isSuccess, value?.pointing?.raDeg, value?.pointing?.decDeg,
                    fov, sec, value?.millis, result.exceptionOrNull()?.message.orEmpty()).joinToString(",")
                rows.add(row)
                report.putString(id, row)
                if (value != null && fov != null && sec != null) passed++
            }
        }
        File(app.filesDir, "astap-benchmark.csv").writeText(
            "id,success,ra,dec,fov,astapSec,processMs,error\n" + rows.joinToString("\n"))
        val missing = port(capture.copy(jpeg = File(jpeg, "missing.jpg")))
        check(missing.solve(frame, null, 180.0).exceptionOrNull() is IllegalArgumentException)
        check(solver.solve(frame, RaDec(360.0, 0.0), 5.0).exceptionOrNull() is IllegalArgumentException)
        check(port(timeout = 1).solve(frame, null, 180.0).exceptionOrNull() is TimeoutException)
        report.putString("negative", "missing, invalid hint, timeout passed")
        val before = outputs()
        val job = async { solver.solve(frame, null, 180.0) }
        withTimeout(15000) {
            while ((outputs() - before).none { it.resolve("stdout.txt").exists() }) delay(10)
        }
        check(job.isActive)
        job.cancelAndJoin()
        check(job.isCancelled)
        report.putString("cancel", "cancelled after stdout creation")
        check(passed == 10) { "Complete rows: $passed" }
    }
}
