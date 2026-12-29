package com.skygoto.astap

import com.skygoto.core.Frame
import com.skygoto.core.RaDec
import com.skygoto.core.SolveResult
import com.skygoto.core.SolverPort
import java.io.File
import kotlinx.coroutines.CancellationException

/** The caller supplies a JPEG and optics associated with the exact frame. */
class AstapSolver(
    private val solver: CaptureSolver,
    private val catalogDir: File,
    private val timeoutMillis: Long,
    private val captureFor: suspend (Frame) -> AstapCapture
) : SolverPort {
    override suspend fun solve(frame: Frame, hint: RaDec?, hintRadiusDeg: Double): Result<SolveResult> =
        try {
            val result = solver.solve(captureFor(frame), catalogDir, hintRadiusDeg, timeoutMillis, hint)
            Result.success(result.toSolveResult())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
}
