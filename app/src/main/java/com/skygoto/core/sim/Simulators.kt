package com.skygoto.core.sim

import com.skygoto.core.CameraPort
import com.skygoto.core.Frame
import com.skygoto.core.MountPort
import com.skygoto.core.MountPosition
import com.skygoto.core.MountState
import com.skygoto.core.RaDec
import com.skygoto.core.SessionClock
import com.skygoto.core.SolveResult
import com.skygoto.core.SolverPort
import com.skygoto.core.data.Npy
import com.skygoto.core.session.CorrectionPolicy.Companion.ARCSEC_PER_PX
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** 마운트가 없는 동안 캡처 루프 전체를 돌리기 위한 구현 (ADR-003, 품질속성 2). */

class RealClock : SessionClock {
    private val t0 = System.nanoTime()
    override fun monoMs() = (System.nanoTime() - t0) / 1_000_000
    override fun utcMillis() = System.currentTimeMillis()
    override suspend fun sleep(millis: Long) = delay(millis)
}

/**
 * 추적 중 오차 = 선형 드리프트 + 감속기 주기 오차(위상은 스텝 수로 계산, ADR-004).
 * correct()는 그 오차를 깎는다. 보정이 틀리면 오차가 커지므로 테스트가 바로 잡아낸다.
 */
class SimMount(
    private val clock: SessionClock,
    private val driftArcsecPerMin: Double = 42.0,
    private val periodicAmpArcsec: Double = 10.0,
    private val periodicPeriodSec: Double = 90.0,
    private val gotoErrorArcsec: Double = 150.0,
    private val maxCorrectionArcsec: Double = 60.0,
    private val stepsPerRev: Long = 450 * 400 * 16L,   // 450:1 × 400스텝 × 16 마이크로스텝
    private val slewMs: Long = 1500,
) : MountPort {

    private val _state = MutableStateFlow(MountState.Idle)
    override val state: StateFlow<MountState> = _state

    private var target = RaDec(0.0, 0.0)
    private var trackStartMs = 0L
    private var corrRa = 0.0
    private var corrDec = 0.0
    private var openLoopRa = 0.0
    private var openLoopDec = 0.0

    override suspend fun goto(t: RaDec): Result<Unit> {
        _state.value = MountState.Slewing
        target = t
        clock.sleep(slewMs)
        openLoopRa = gotoErrorArcsec        // 슬루 직후엔 항상 틀어져 있다 → probe/solve가 잡는다
        openLoopDec = -gotoErrorArcsec * 0.4
        corrRa = 0.0
        corrDec = 0.0
        _state.value = MountState.Idle
        return Result.success(Unit)
    }

    override suspend fun startTracking(): Result<Unit> {
        trackStartMs = clock.monoMs()
        _state.value = MountState.Tracking
        return Result.success(Unit)
    }

    override suspend fun correct(dRaArcsec: Double, dDecArcsec: Double): Result<Unit> {
        if (_state.value != MountState.Tracking) return Result.failure(IllegalStateException("not tracking"))
        corrRa += dRaArcsec.coerceIn(-maxCorrectionArcsec, maxCorrectionArcsec)
        corrDec += dDecArcsec.coerceIn(-maxCorrectionArcsec, maxCorrectionArcsec)
        clock.sleep(120)                     // 펄스 가이드 왕복
        return Result.success(Unit)
    }

    override suspend fun position(): Result<MountPosition> {
        return Result.success(
            MountPosition(
                pointing = pointing(),
                raSteps = ((elapsedSec() / periodicPeriodSec) * stepsPerRev).toLong(),
                decSteps = (corrDec * 100).toLong(),
                homeRef = true,
            )
        )
    }

    override suspend fun stop() {
        _state.value = MountState.Stopped
    }

    /** 시뮬레이터 전용: 지금 실제로 향하고 있는 방향. */
    fun pointing(): RaDec {
        val (eRa, eDec) = errorArcsec()
        return RaDec(target.raDeg + eRa / 3600.0, target.decDeg + eDec / 3600.0)
    }

    /** 시뮬레이터 전용: 지금 실제로 얼마나 틀어져 있는지 (arcsec). */
    fun errorArcsec(): Pair<Double, Double> {
        val t = elapsedSec()
        val drift = driftArcsecPerMin * t / 60.0
        val periodic = periodicAmpArcsec * sin(2 * PI * t / periodicPeriodSec)
        return (openLoopRa + drift + periodic + corrRa) to (openLoopDec + drift * 0.25 + corrDec)
    }

    private fun elapsedSec() =
        if (_state.value == MountState.Tracking) (clock.monoMs() - trackStartMs) / 1000.0 else 0.0
}

/**
 * 저장된 DNG 재생 대신 별자리를 그려 쓴다. 마운트 오차가 그대로 별 위치로 나타나므로
 * 보정 로직이 틀리면 별이 흘러간다.
 */
class FakeCamera(
    private val clock: SessionClock,
    private val errorArcsec: () -> Pair<Double, Double>,
    val width: Int = 256,
    val height: Int = 192,
    private val arcsecPerPx: Double = ARCSEC_PER_PX,
    /** 이 간격마다 구름이 낀 프레임을 만든다 (AI-3 가중치 맵이 깎아야 하는 프레임). */
    private val cloudEvery: Int = 5,
    private val trailFrame: Int = 7,
    seed: Int = 42,
) : CameraPort {

    private val rnd = Random(seed)
    private val stars = List(40) {
        Triple(rnd.nextDouble(8.0, width - 8.0), rnd.nextDouble(8.0, height - 8.0), rnd.nextDouble(600.0, 4000.0))
    }

    override suspend fun capture(n: Int, expSec: Double, iso: Int): Result<Frame> {
        clock.sleep((expSec * 1000).toLong())
        val (eRa, eDec) = errorArcsec()
        val dx = eRa / arcsecPerPx
        val dy = eDec / arcsecPerPx
        val px = FloatArray(width * height) { 100f + rnd.nextDouble(-8.0, 8.0).toFloat() }

        for ((sx, sy, flux) in stars) {
            val cx = sx + dx
            val cy = sy + dy
            for (y in max(0, (cy - 3).toInt())..min(height - 1, (cy + 3).toInt())) {
                for (x in max(0, (cx - 3).toInt())..min(width - 1, (cx + 3).toInt())) {
                    val r2 = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                    px[y * width + x] += (flux * exp(-r2 / 1.6)).toFloat()   // FWHM ~2px
                }
            }
        }
        if (cloudEvery > 0 && n % cloudEvery == 3) {                      // 얇은 구름 띠
            for (y in height / 3 until height * 2 / 3) for (x in 0 until width) {
                px[y * width + x] += 90f + 40f * sin(x / 18.0).toFloat()
            }
        }
        if (n == trailFrame) {                                            // 위성 궤적
            for (x in 0 until width) {
                val y = (height * 0.25 + x * 0.35).roundToInt()
                if (y in 0 until height) px[y * width + x] += 2500f
            }
        }
        return Result.success(Frame(n, width, height, px, Npy.float32(px, height, width), expSec, iso))
    }
}

/** ASTAP 자리. 힌트 반경이 좁으면 빨리 푼다는 AI-2 가정을 흉내낸다. */
class FakeSolver(
    private val clock: SessionClock,
    private val truth: () -> RaDec,
    private val noiseArcsec: Double = 6.0,
    seed: Int = 7,
) : SolverPort {
    private val rnd = Random(seed)

    override suspend fun solve(frame: Frame, hint: RaDec?, hintRadiusDeg: Double): Result<SolveResult> {
        val ms = (250 + 120 * abs(hintRadiusDeg)).toLong()
        clock.sleep(ms)
        val t = truth()
        return Result.success(
            SolveResult(
                RaDec(
                    t.raDeg + rnd.nextDouble(-noiseArcsec, noiseArcsec) / 3600.0,
                    t.decDeg + rnd.nextDouble(-noiseArcsec, noiseArcsec) / 3600.0,
                ),
                rollDeg = 0.0, millis = ms,
            )
        )
    }
}
