package com.skygoto.core.session

import kotlin.math.abs
import kotlin.math.sign

/** 로그에 pi / lin / ai 를 따로 남긴다 (3.7 corr_arcsec). */
data class Correction(val pi: Double, val lin: Double, val ai: Double) {
    val total: Double get() = pi + lin + ai
}

data class Correction2(val ra: Correction, val dec: Correction)

/**
 * 보정량 = PI(측정 오차) + 선형 드리프트 + AI-1 예측 (3.4 4단계).
 * 반응형 PI만으로는 항상 한 프레임 늦기 때문에 드리프트와 AI-1을 앞세운다.
 */
class CorrectionPolicy(
    private val kp: Double = 0.7,
    private val ki: Double = 0.15,
    /** 측정이 틀렸을 때 마운트를 크게 흔들지 못하게 한 번의 상한을 둔다 (3.5). */
    private val maxArcsec: Double = 60.0,
) {
    private var iRa = 0.0
    private var iDec = 0.0

    /** ASTAP으로 절대 위치를 다시 잡은 직후 누적분을 버린다 (ADR-002). */
    fun resetIntegral() {
        iRa = 0.0
        iDec = 0.0
    }

    /**
     * @param errRa  측정된 RA 오차(arcsec). + 면 대상이 + 방향으로 밀렸다.
     * @param driftRa 프레임당 예상 드리프트(arcsec), 보정 샷 2장에서 구한다.
     * @param aiRa   AI-1이 예측한 다음 프레임까지의 ΔRA(arcsec).
     */
    fun next(
        errRa: Double, errDec: Double,
        driftRa: Double = 0.0, driftDec: Double = 0.0,
        aiRa: Double = 0.0, aiDec: Double = 0.0,
    ): Correction2 {
        iRa += errRa
        iDec += errDec
        return Correction2(
            ra = clamp(Correction(-(kp * errRa + ki * iRa), -driftRa, -aiRa)),
            dec = clamp(Correction(-(kp * errDec + ki * iDec), -driftDec, -aiDec)),
        )
    }

    /** 세 항의 합이 상한을 넘으면 비율대로 줄인다. 항별 기록은 유지한다. */
    private fun clamp(c: Correction): Correction {
        val t = c.total
        if (abs(t) <= maxArcsec) return c
        val k = maxArcsec / abs(t)
        return Correction(c.pi * k, c.lin * k, c.ai * k).also {
            check(abs(it.total - maxArcsec * sign(t)) < 1e-6)
        }
    }

    companion object {
        /** 약 29″/px [확인 필요: 실측] */
        const val ARCSEC_PER_PX = 29.0

        fun pxToArcsec(px: Double, arcsecPerPx: Double = ARCSEC_PER_PX) = px * arcsecPerPx

        /** 보정 샷 2장(probe)에서 프레임당 선형 드리프트를 구한다. */
        fun driftPerFrame(err1: Double, err2: Double, dtMs: Long, frameIntervalMs: Long): Double =
            if (dtMs <= 0) 0.0 else (err2 - err1) / dtMs * frameIntervalMs
    }
}
