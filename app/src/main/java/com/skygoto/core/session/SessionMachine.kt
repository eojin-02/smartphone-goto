package com.skygoto.core.session

import com.skygoto.core.CameraPort
import com.skygoto.core.Frame
import com.skygoto.core.MountPort
import com.skygoto.core.RaDec
import com.skygoto.core.SessionClock
import com.skygoto.core.SolverPort
import com.skygoto.core.ai.ArtifactSegmenter
import com.skygoto.core.ai.ModelInput
import com.skygoto.core.ai.MountErrorModel
import com.skygoto.core.ai.PastFrame
import com.skygoto.core.ai.SolveHintProvider
import com.skygoto.core.data.Npy
import com.skygoto.core.data.SessionLogger
import com.skygoto.core.data.SessionStore
import com.skygoto.core.vision.Registrar
import com.skygoto.core.vision.Star
import com.skygoto.core.vision.StarDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

enum class SessionState { Idle, Slewing, Solving, Probing, Capturing, Finishing, Done, Paused, Aborted }

data class Target(val name: String, val coords: RaDec, val id: String = name)

data class Progress(
    val state: SessionState = SessionState.Idle,
    val frame: Int = 0,
    val frames: Int = 0,
    val dxPx: Double = 0.0,
    val dyPx: Double = 0.0,
    val correctionArcsec: Double = 0.0,
    val artifactRatio: Double = 0.0,
    val sessionId: String = "",
    val message: String = "",
) {
    val trailPx: Double get() = hypot(dxPx, dyPx)
}

/**
 * 상태 머신 + 캡처 루프 (3.3, 3.4). 포그라운드 서비스 안에서 돌아 화면이 꺼져도 멈추지 않는다.
 * 하드웨어는 전부 Port 뒤에 있어 시뮬레이터로 루프 전체를 테스트한다 (ADR-003).
 *
 * 기준 프레임 처리: 절대 보정(ASTAP)을 보낸 직후에는 상대 기준이 무의미해지므로
 * 다음 프레임에서 기준을 다시 잡는다. 안 그러면 PI가 직전 절대 보정을 되돌리려 든다.
 */
class SessionMachine(
    private val mount: MountPort,
    private val camera: CameraPort,
    private val solver: SolverPort,
    private val clock: SessionClock,
    private val store: SessionStore,
    private val config: Config = Config(),
    private val detector: StarDetector = StarDetector(),
    private val policy: CorrectionPolicy = CorrectionPolicy(),
    private val segmenter: ArtifactSegmenter = ArtifactSegmenter(),
    private val ai1: MountErrorModel = MountErrorModel(),
    private val hints: SolveHintProvider = SolveHintProvider(),
) {
    data class Config(
        val frames: Int = 18,
        val expSec: Double = 10.0,
        val iso: Int = 800,
        /** 3장마다 ASTAP (ADR-002). */
        val solveEvery: Int = 3,
        /** 같은 명령 3회 실패면 중단 (3.3). */
        val maxSameError: Int = 3,
        val arcsecPerPx: Double = CorrectionPolicy.ARCSEC_PER_PX,
        /** 이 이상 틀어져 있을 때만 절대 보정을 보낸다. */
        val solveDeadbandArcsec: Double = 15.0,
        val tempC: Double = 5.0,
    )

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress

    @Volatile private var paused = false
    @Volatile private var cancelled = false

    private val errorCounts = HashMap<String, Int>()
    private var reference: List<Star> = emptyList()
    private var needReference = true
    private var artifactRatio = 0.0

    /** AI-3 세션 중앙값용. 보정 기준(reference)은 solve마다 바뀌므로 첫 프레임에 고정한 기준을 따로 둔다. */
    private var medianReference: List<Star> = emptyList()
    private var medianOffset = 0.0 to 0.0
    private val past = ArrayDeque<PastFrame>()

    fun pause() { paused = true }
    fun resume() { paused = false }
    fun cancel() { cancelled = true }

    /** 끝까지 돌면 업로드할 세션 id, 중단이면 null. */
    suspend fun run(target: Target): String? = coroutineScope {
        val sessionId = SessionLogger.newSessionId(target.id, clock.utcMillis())
        val log = SessionLogger(sessionId, clock) { store.log(it) }
        _progress.value = Progress(SessionState.Idle, frames = config.frames, sessionId = sessionId)
        log.sessionStart(target.name, target.coords, "sim-or-device")

        val aiJobs = ArrayList<Job>()
        try {
            // 1) 조준
            set(SessionState.Slewing)
            val t0 = clock.monoMs()
            step("goto") { mount.goto(target.coords) }
            step("tracking") { mount.startTracking() }
            log.goto(target.coords, mount.position().getOrNull(), clock.monoMs() - t0)

            // 2) 위치 판별 → 슬루 오차를 한 번에 보낸다 (US-2: 화면 중심 5% 이내)
            set(SessionState.Solving)
            val first = step("capture") { camera.capture(0, config.expSec, config.iso) }
            solveAndCorrect(0, first, target, log)
            needReference = true

            // 3) 보정 샷 2장 → 프레임당 선형 드리프트 (3.4 4단계)
            set(SessionState.Probing)
            val p1 = step("capture") { camera.capture(-1, config.expSec, config.iso) }
            reference = detector.detect(p1)
            needReference = reference.isEmpty()
            val tProbe = clock.monoMs()
            log.probe(-1, 0.0, 0.0)

            val p2 = step("capture") { camera.capture(-2, config.expSec, config.iso) }
            val off2 = Registrar.offset(reference, detector.detect(p2)) ?: (0.0 to 0.0)
            log.probe(-2, off2.first, off2.second)
            val frameMs = (config.expSec * 1000).toLong()
            val dtMs = (clock.monoMs() - tProbe).coerceAtLeast(1)
            val drift = CorrectionPolicy.driftPerFrame(0.0, arcsec(off2.first), dtMs, frameMs) to
                CorrectionPolicy.driftPerFrame(0.0, arcsec(off2.second), dtMs, frameMs)

            // 4) 본 촬영
            set(SessionState.Capturing)
            for (n in 1..config.frames) {
                awaitResume()
                if (cancelled) throw Aborted("cancelled")   // 중단 처리는 catch 한 곳에서

                val frame = step("capture") { camera.capture(n, config.expSec, config.iso) }
                store.saveFrame(n, frame.raw)

                // 별 중심 비교 (매 프레임, ADR-002)
                val stars = detector.detect(frame)
                var dxPx = 0.0
                var dyPx = 0.0
                if (needReference || reference.isEmpty()) {
                    reference = stars
                    needReference = stars.isEmpty()
                } else {
                    val off = Registrar.offset(reference, stars)
                    if (off == null) count("no_stars", log) else {
                        dxPx = off.first
                        dyPx = off.second
                        errorCounts.remove("no_stars")
                    }
                }

                val pos = mount.position().getOrNull()

                // 3장마다 절대 위치 재확인, 성공하면 누적 오차를 버린다
                val solved = if (n % config.solveEvery == 0) {
                    solveAndCorrect(n, frame, target, log)?.also { needReference = true }
                } else null

                val corr = solved ?: run {
                    val ai = aiPrediction(pos, dxPx, drift.first, n)
                    val c = policy.next(
                        arcsec(dxPx), arcsec(dyPx), drift.first, drift.second, ai.first, ai.second
                    )
                    // 보정은 노출 사이에만 (노출 중에 보내면 그 프레임 별이 번진다)
                    step("correct") { mount.correct(c.ra.total, c.dec.total) }
                    c
                }

                log.frame(n, config.expSec, config.iso, target.coords, pos, dxPx, dyPx, corr, config.tempC, artifactRatio)
                _progress.value = _progress.value.copy(
                    state = SessionState.Capturing, frame = n, dxPx = dxPx, dyPx = dyPx,
                    correctionArcsec = corr.ra.total, artifactRatio = artifactRatio, message = "",
                )

                // 6) AI-3 추론은 다음 노출과 병렬 (3.4 6단계)
                val history = past.toList()
                val registered = registerForMedian(stars)
                val at = medianOffset
                if (registered) {
                    past.addLast(PastFrame(frame.pixels, at.first, at.second))
                    if (past.size > ModelInput.MEDIAN_FRAMES) past.removeFirst()
                }
                aiJobs += launch(Dispatchers.Default) {
                    val diff = ModelInput.medianDiff(frame.pixels, frame.width, frame.height, at.first, at.second, history)
                    val w = segmenter.infer(diff, frame.width, frame.height)
                    artifactRatio = w.artifactRatio
                    store.saveWeight(n, Npy.float32(w.values, w.height, w.width))
                    log.artifact(n, w.artifactRatio)
                }
            }

            set(SessionState.Finishing)
            aiJobs.forEach { it.join() }
            mount.stop()
            log.sessionEnd("done", config.frames)
            set(SessionState.Done)
            sessionId
        } catch (e: Aborted) {
            aiJobs.forEach { it.join() }   // 돌고 있는 AI-3 추론을 끝내고 나서 로그를 닫는다
            log.error("session", e.message ?: "aborted", fatal = true)
            abort(log, e.message ?: "aborted")
        }
    }

    // --- 내부 ---

    private class Aborted(message: String) : Exception(message)

    private suspend fun abort(log: SessionLogger, why: String): String? {
        log.sessionEnd("aborted", _progress.value.frame)
        runCatching { mount.stop() }
        _progress.value = _progress.value.copy(state = SessionState.Aborted, message = why)
        return null
    }

    /** 타임아웃 뒤 재시도, 같은 명령이 3회 실패하면 중단 (3.3, 3.5). */
    private suspend fun <T> step(key: String, block: suspend () -> Result<T>): T {
        var last = key
        repeat(config.maxSameError) { attempt ->
            val r = runCatching { block() }.getOrElse { Result.failure(it) }
            r.getOrNull()?.let { return it }
            last = r.exceptionOrNull()?.message ?: key
            _progress.value = _progress.value.copy(message = "$key 실패 ${attempt + 1}/${config.maxSameError}")
            clock.sleep(1000)
        }
        throw Aborted("$key x${config.maxSameError}: $last")
    }

    /** 측정 실패처럼 재시도할 수 없는 사건은 세기만 하고, 3회면 중단한다. */
    private fun count(key: String, log: SessionLogger) {
        val c = (errorCounts[key] ?: 0) + 1
        errorCounts[key] = c
        log.error(key, "count=$c")
        if (c >= config.maxSameError) throw Aborted("$key x$c")
    }

    private fun aiPrediction(
        pos: com.skygoto.core.MountPosition?, dxPx: Double, drift: Double, n: Int,
    ): Pair<Double, Double> = pos?.let {
        ai1.predict(
            ai1.features(
                it.raSteps, it.decSteps, STEPS_PER_REV, it.pointing.decDeg,
                if (dxPx >= 0) 1 else -1, config.tempC, n * config.expSec, drift,
            )
        )
    } ?: (0.0 to 0.0)

    /**
     * ASTAP으로 절대 위치를 재고 데드밴드를 넘으면 보정한다.
     * 보낸 보정을 돌려주고, 보내지 않았으면 null (그 프레임은 상대 보정으로 간다).
     */
    private suspend fun solveAndCorrect(
        n: Int, frame: Frame, target: Target, log: SessionLogger,
    ): Correction2? {
        val radius = hints.radiusDeg(_progress.value.trailPx * config.arcsecPerPx)
        val r = runCatching { solver.solve(frame, target.coords, radius) }.getOrNull()?.getOrNull()
        hints.onResult(r != null)
        log.solve(n, r?.pointing, r?.millis ?: 0, radius, r != null)
        if (r == null) {
            count("solve", log)
            return null
        }
        errorCounts.remove("solve")
        val errRa = (r.pointing.raDeg - target.coords.raDeg) * 3600
        val errDec = (r.pointing.decDeg - target.coords.decDeg) * 3600
        if (abs(errRa) < config.solveDeadbandArcsec && abs(errDec) < config.solveDeadbandArcsec) return null

        val c = policy.next(errRa, errDec)
        step("correct") { mount.correct(c.ra.total, c.dec.total) }
        log.correction(n, c)
        policy.resetIntegral()
        return c
    }

    private suspend fun awaitResume() {
        while (paused && !cancelled) {
            _progress.value = _progress.value.copy(state = SessionState.Paused)
            clock.sleep(200)
        }
        if (_progress.value.state == SessionState.Paused) set(SessionState.Capturing)
    }

    private fun set(s: SessionState) {
        _progress.value = _progress.value.copy(state = s)
    }

    private fun arcsec(px: Double) = CorrectionPolicy.pxToArcsec(px, config.arcsecPerPx)

    /**
     * 첫 프레임 대비 위치를 medianOffset에 갱신한다. 별이 안 맞으면 직전 위치를 그대로 쓰고 false
     * (구름에 덮인 프레임이라 중앙값 기록에도 넣지 않는다).
     */
    private fun registerForMedian(stars: List<Star>): Boolean {
        if (medianReference.isEmpty()) {
            medianReference = stars
            return stars.isNotEmpty()
        }
        val (dx, dy) = medianOffset
        val expected = medianReference.map { it.copy(x = it.x + dx, y = it.y + dy) }
        val step = Registrar.offset(expected, stars) ?: return false
        medianOffset = (dx + step.first) to (dy + step.second)
        return true
    }

    companion object {
        /** 450:1 × 400스텝 × 16 마이크로스텝 [확인 필요: 감속비 확정 후] */
        const val STEPS_PER_REV = 450 * 400 * 16L
    }
}
