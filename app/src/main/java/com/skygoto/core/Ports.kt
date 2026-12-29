package com.skygoto.core

import com.skygoto.core.vision.Packed
import kotlinx.coroutines.flow.StateFlow

/**
 * 하드웨어 경계 (ADR-003). 세션 로직은 BLE인지 시뮬레이터인지 모른다.
 * 실기 구현(BtOnStepMount, Camera2Raw, AstapSolver)은 같은 인터페이스로 갈아끼운다.
 */

data class RaDec(val raDeg: Double, val decDeg: Double)

/** 축 각도 + 스텝 수 (ADR-004: 위상은 스텝 수와 홈 스위치로 계산). */
data class MountPosition(
    val pointing: RaDec,
    val raSteps: Long,
    val decSteps: Long,
    val homeRef: Boolean,
)

enum class MountState { Disconnected, Idle, Slewing, Tracking, Stopped }

interface MountPort {
    val state: StateFlow<MountState>
    suspend fun goto(target: RaDec): Result<Unit>
    suspend fun startTracking(): Result<Unit>

    /** 노출과 노출 사이에만 호출한다 (3.4). 한 번의 크기는 구현에서 상한을 둔다. */
    suspend fun correct(dRaArcsec: Double, dDecArcsec: Double): Result<Unit>
    suspend fun position(): Result<MountPosition>
    suspend fun stop()
}

/**
 * 한 프레임. pixels는 밝기 2D(행 우선), raw는 업로드할 바이트(DNG 또는 npy).
 * 실기에서는 packed를 채우고 pixels = packed.mean() 으로 둔다. 그래서 좌표와 px 단위는 packed(센서의 1/2) 해상도다.
 */
class Frame(
    val n: Int,
    val width: Int,
    val height: Int,
    val pixels: FloatArray,
    val raw: ByteArray,
    val expSec: Double,
    val iso: Int,
    val packed: Packed? = null,
) {
    init { require(packed == null || (packed.width == width && packed.height == height)) }

    operator fun get(x: Int, y: Int): Float = pixels[y * width + x]
}

interface CameraPort {
    suspend fun capture(n: Int, expSec: Double, iso: Int): Result<Frame>
}

data class SolveResult(val pointing: RaDec, val rollDeg: Double, val millis: Long)

interface SolverPort {
    /** 힌트 중심·반경은 AI-2가 준다 (4절). */
    suspend fun solve(frame: Frame, hint: RaDec?, hintRadiusDeg: Double): Result<SolveResult>
}

/** 단조 시계 + UTC를 같이 쓴다 (ADR-008). 테스트에서는 가짜 시계를 넣는다. */
interface SessionClock {
    fun monoMs(): Long
    fun utcMillis(): Long
    suspend fun sleep(millis: Long)
}
