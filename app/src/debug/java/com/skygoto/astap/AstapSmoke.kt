package com.skygoto.astap

import android.app.Activity
import com.skygoto.core.RaDec
import android.app.Instrumentation
import android.os.Bundle
import android.os.Process
import java.io.File
import kotlinx.coroutines.runBlocking

class AstapSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) = start()

    override fun onStart() {
        val report = Bundle()
        val app = targetContext
        report.putString("identity", "uid=${Process.myUid()} native=${app.applicationInfo.nativeLibraryDir}")
        val result = try {
            runBlocking {
                val runner = AstapRunner(app)
                val db = runner.installCatalog("astap/w08_0101.001")
                val image = File(app.cacheDir, "astap-test.jpg")
                app.assets.open("astap/test.jpg").use { input ->
                    image.outputStream().use { input.copyTo(it) }
                }
                val solver = CaptureSolver(runner)
                // Synthetic geometry for the existing portrait fixture, not measured EXIF.
                val capture = AstapCapture(image, CaptureOptics(4.0, 6.03, 4.5225, 1.0, 1.0, true))
                val missing = runCatching {
                    solver.solve(capture.copy(jpeg = File(app.cacheDir, "absent.jpg")), db, 180.0, 60000)
                }.exceptionOrNull()
                check(missing is IllegalArgumentException)
                val narrow = capture.copy(optics = capture.optics.copy(focalLengthMm = 30.0))
                val unavailable = runCatching {
                    solver.solve(narrow, image, 180.0, 60000)
                }.exceptionOrNull()
                check(unavailable is IllegalStateException && unavailable.message.orEmpty().contains("g05"))
                val timeout = solver.solve(capture, db, 180.0, 1)
                check(timeout.run.timedOut)
                check(runCatching { timeout.toSolveResult() }.exceptionOrNull() is java.util.concurrent.TimeoutException)
                report.putString("timeoutTest", "passed after ${timeout.run.millis}ms")
                val solution = solver.solve(capture, db, 5.0, 60000, RaDec(112.5, 37.0))
                report.putString("geometry", "fov=${solution.fovDeg} db=${solution.catalog}")
                check(solution.catalog == "w08" && solution.fovDeg in 73.9..74.1)
                val run = solution.run
                report.putString("status", "exit=${run.exitCode} timeout=${run.timedOut} dir=${run.directory}")
                report.putString("stdout", run.stdout.readText().takeLast(2000))
                report.putString("stderr", run.stderr.readText().takeLast(2000))
                report.putString("ini", run.fields.toString())
                val parsed = solution.toSolveResult()
                report.putString("parsed", "$parsed crota2=${run.wcs["CROTA2"]}")
                check(parsed.millis > 0)
                check(run.fields.getValue("CMDLINE").contains("-ra 7.5 -spd 127.0"))
                check(run.solved && File(run.directory, "result.wcs").length() > 0)
                check(run.fields["CRVAL1"]?.toDoubleOrNull()?.let { it in 0.0..360.0 } == true)
                check(run.fields["CRVAL2"]?.toDoubleOrNull()?.let { it in -90.0..90.0 } == true)
            }
            Activity.RESULT_OK
        } catch (e: Exception) {
            report.putString("failure", e.stackTraceToString().take(2000))
            Activity.RESULT_CANCELED
        }
        finish(result, report)
    }
}
