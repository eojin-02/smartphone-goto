package com.skygoto

import com.skygoto.core.CameraPort
import com.skygoto.core.Frame
import com.skygoto.core.RaDec
import com.skygoto.core.SessionClock
import com.skygoto.core.SolveResult
import com.skygoto.core.SolverPort
import com.skygoto.core.data.SessionStore
import com.skygoto.core.session.SessionMachine
import com.skygoto.core.session.SessionState
import com.skygoto.core.session.Target
import com.skygoto.core.sim.FakeCamera
import com.skygoto.core.sim.FakeSolver
import com.skygoto.core.sim.SimMount
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 가상 시계. 노출 10초 × 18장을 즉시 돌린다. */
class TestClock : SessionClock {
    var t = 0L
    override fun monoMs() = t
    override fun utcMillis() = 1_765_000_000_000L + t
    override suspend fun sleep(millis: Long) { t += millis }
}

class MemoryStore : SessionStore {
    val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
    val frames = mutableMapOf<Int, ByteArray>()
    val weights = mutableMapOf<Int, ByteArray>()
    override fun saveFrame(n: Int, bytes: ByteArray) { frames[n] = bytes }
    override fun saveWeight(n: Int, bytes: ByteArray) { weights[n] = bytes }
    override fun log(line: String) { lines.add(line) }
}

private val M42 = Target("M42", RaDec(83.822, -5.391))

private fun machine(
    clock: TestClock,
    store: MemoryStore,
    frames: Int = 18,
    camera: ((CameraPort) -> CameraPort)? = null,
    solver: SolverPort? = null,
): Pair<SessionMachine, SimMount> {
    val mount = SimMount(clock)
    val cam = FakeCamera(clock, mount::errorArcsec).let { camera?.invoke(it) ?: it }
    val solve = solver ?: FakeSolver(clock, mount::pointing)
    return SessionMachine(
        mount, cam, solve, clock, store, SessionMachine.Config(frames = frames)
    ) to mount
}

class SessionMachineTest {

    /** 마운트·카메라 없이 3분 세션 전체가 돌고, 추적 오차가 1px 수준으로 수렴한다 (US-3). */
    @Test
    fun fullSessionConvergesAndLogsEveryFrame() = runBlocking {
        val clock = TestClock()
        val store = MemoryStore()
        val (m, _) = machine(clock, store)

        val id = m.run(M42)

        assertNotNull("세션이 끝까지 돌아야 한다: ${m.progress.value.message}", id)
        assertEquals(SessionState.Done, m.progress.value.state)
        assertEquals(18, store.frames.size)
        assertEquals(18, store.weights.size)

        val events = store.lines.map { Regex("\"type\":\"(\\w+)\"").find(it)!!.groupValues[1] }
        assertEquals(1, events.count { it == "session_start" })
        assertEquals(1, events.count { it == "session_end" })
        assertEquals(18, events.count { it == "frame" })
        assertEquals(2, events.count { it == "probe" })
        assertTrue("3장마다 solve: ${events.count { it == "solve" }}", events.count { it == "solve" } >= 6)

        // 로그는 한 줄에 이벤트 하나, 단조 시계와 UTC가 같이 있어야 한다 (ADR-008)
        assertTrue(store.lines.all { it.contains("\"t_mono_ms\":") && it.contains("\"t_utc\":") })

        val trails = store.lines.filter { it.contains("\"type\":\"frame\"") }.map { trailPx(it) }
        val tail = trails.takeLast(8)
        assertTrue("후반 별 늘어짐이 커졌다: $tail", tail.all { it < 2.0 })
    }

    /** AI-3 가중치 맵이 구름·궤적 프레임에서만 깎인다. */
    @Test
    fun artifactRatioRisesOnCloudFrames() = runBlocking {
        val clock = TestClock()
        val store = MemoryStore()
        val (m, _) = machine(clock, store, frames = 9)
        m.run(M42)

        val ratios = store.lines.filter { it.contains("\"type\":\"frame\"") }
            .map { Regex("\"artifact_ratio\":([-+\\d.Ee]+)").find(it)!!.groupValues[1].toDouble() }
        assertTrue("아티팩트가 하나도 안 잡혔다: $ratios", ratios.any { it > 0.03 })
        assertTrue("깨끗한 프레임도 다 깎였다: $ratios", ratios.any { it < 0.02 })
    }

    /** 사용자 중단은 어느 상태에서든 Aborted로 간다 (3.3). */
    @Test
    fun cancelAborts() = runBlocking {
        val clock = TestClock()
        val store = MemoryStore()
        lateinit var machineRef: SessionMachine
        val (m, _) = machine(clock, store, frames = 18, camera = { inner ->
            object : CameraPort {
                override suspend fun capture(n: Int, expSec: Double, iso: Int): Result<Frame> {
                    if (n == 3) machineRef.cancel()
                    return inner.capture(n, expSec, iso)
                }
            }
        })
        machineRef = m

        assertNull(m.run(M42))
        assertEquals(SessionState.Aborted, m.progress.value.state)
        assertTrue(store.lines.last().contains("\"state\":\"aborted\""))
    }

    /** 같은 오류 3회면 중단한다 (3.3). */
    @Test
    fun threeSolveFailuresAbort() = runBlocking {
        val clock = TestClock()
        val store = MemoryStore()
        val dead = object : SolverPort {
            override suspend fun solve(frame: Frame, hint: RaDec?, hintRadiusDeg: Double): Result<SolveResult> =
                Result.failure(IllegalStateException("astap not installed"))
        }
        val (m, _) = machine(clock, store, frames = 18, solver = dead)

        assertNull(m.run(M42))
        assertEquals(SessionState.Aborted, m.progress.value.state)
        assertTrue(m.progress.value.message.contains("solve"))
    }

    private fun trailPx(line: String): Double {
        val dx = Regex("\"dx_px\":([-+\\d.Ee]+)").find(line)!!.groupValues[1].toDouble()
        val dy = Regex("\"dy_px\":([-+\\d.Ee]+)").find(line)!!.groupValues[1].toDouble()
        return Math.hypot(dx, dy)
    }
}
