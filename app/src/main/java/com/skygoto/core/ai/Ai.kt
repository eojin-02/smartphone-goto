package com.skygoto.core.ai

import com.skygoto.core.Frame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 픽셀별 가중치(0~1). 합성 워커가 그대로 받아 쓴다 (ADR-005). */
class WeightMap(val width: Int, val height: Int, val values: FloatArray) {
    /** 아티팩트로 깎인 비율 — 로그의 artifact_ratio (3.7). */
    val artifactRatio: Double get() = 1.0 - values.average()
}

/**
 * AI-3 아티팩트 분할 (1순위). 실제 추론은 LiteRT에서 MobileNetV3 + LR-ASPP.
 * ponytail: 지금은 타일 통계 기반 대체 구현. .tflite + model_card 가 준비되면 infer() 안쪽만 바꾼다.
 */
class ArtifactSegmenter(
    private val tile: Int = 16,
    /** 세션 중앙값 대비 이만큼(배경 잡음 단위) 밝으면 아티팩트로 본다. */
    private val sigma: Double = 4.0,
) {
    /** 모델과 앱의 계약. 맞지 않으면 모델을 올리지 않는다 (4절). */
    data class ModelCard(val inputShape: List<Int>, val normalization: String, val classes: List<String>)

    companion object {
        val EXPECTED = ModelCard(
            inputShape = listOf(1, 256, 256, 5),      // RAW 4채널 + 세션 중앙값 차이 1채널
            normalization = "per_channel_median_mad",
            classes = listOf("ok", "cloud", "trail", "hotpixel", "bloom"),
        )

        fun accepts(card: ModelCard): Boolean = card == EXPECTED
    }

    /**
     * 프레임 하나 → 타일 가중치 맵. 다음 노출과 병렬로 돌린다 (3.4 6단계).
     * 타일 중앙값이 들려 있으면 구름/번짐으로 본다. 별은 몇 픽셀이라 중앙값을 못 올린다.
     * ponytail: 위성 궤적과 핫픽셀은 이 통계로 안 잡힌다 — 그게 AI-3 모델이 필요한 이유다.
     */
    fun infer(frame: Frame, sessionMedian: Float): WeightMap {
        val tw = (frame.width + tile - 1) / tile
        val th = (frame.height + tile - 1) / tile
        val out = FloatArray(tw * th)
        val noise = backgroundNoise(frame.pixels, sessionMedian)
        val buf = FloatArray(tile * tile)
        for (ty in 0 until th) for (tx in 0 until tw) {
            var n = 0
            for (y in ty * tile until min((ty + 1) * tile, frame.height)) {
                for (x in tx * tile until min((tx + 1) * tile, frame.width)) {
                    buf[n++] = frame[x, y] - sessionMedian
                }
            }
            val excess = if (n == 0) 0.0 else medianOf(buf, n) / noise
            out[ty * tw + tx] = (1.0 - ((excess - sigma) / sigma).coerceIn(0.0, 1.0)).toFloat()
        }
        return WeightMap(tw, th, out)
    }

    private fun medianOf(buf: FloatArray, n: Int): Double {
        val c = buf.copyOf(n)
        c.sort()
        return c[n / 2].toDouble()
    }

    /** 배경 잡음만 보려면 MAD. 제곱평균은 별 몇 개에 끌려간다. */
    private fun backgroundNoise(p: FloatArray, median: Float): Double {
        val n = (p.size / 16).coerceAtLeast(16)
        val s = FloatArray(n) { abs(p[it * 16] - median) }
        s.sort()
        return max(1e-3, 1.4826 * s[n / 2])
    }
}

/**
 * AI-1 마운트 오차 학습 (2순위). 서버에서 학습한 선형/MLP 가중치를 내려받아 예측만 한다.
 * 가중치가 없으면 0을 돌려주고, 보정은 PI + 선형 드리프트로만 돈다.
 */
class MountErrorModel(private var weights: Weights = Weights.zero()) {

    data class Weights(val ra: DoubleArray, val dec: DoubleArray, val version: String) {
        companion object {
            fun zero() = Weights(DoubleArray(FEATURES), DoubleArray(FEATURES), "none")
        }
    }

    /** 스텝 수로 계산한 감속기 단별 위상 + 축 각도 + 방향 + 온도 + 경과 + 당일 드리프트 (4절). */
    fun features(
        raSteps: Long, decSteps: Long, stepsPerRev: Long,
        axisRaDeg: Double, dirRa: Int, tempC: Double, elapsedSec: Double, driftArcsec: Double,
    ): DoubleArray {
        val phase = 2 * PI * (raSteps.mod(stepsPerRev).toDouble() / stepsPerRev)
        val phase2 = 2 * phase
        return doubleArrayOf(
            1.0, sin(phase), cos(phase), sin(phase2), cos(phase2),
            axisRaDeg / 90.0, dirRa.toDouble(), tempC / 10.0, elapsedSec / 180.0, driftArcsec,
            decSteps.mod(stepsPerRev).toDouble() / stepsPerRev,
        )
    }

    /** 다음 프레임까지의 ΔRA, ΔDec (arcsec). */
    fun predict(f: DoubleArray): Pair<Double, Double> =
        dot(weights.ra, f) to dot(weights.dec, f)

    fun version(): String = weights.version

    fun load(json: String): Boolean {
        val w = parse(json) ?: return false
        weights = w
        return true
    }

    private fun dot(w: DoubleArray, f: DoubleArray): Double {
        var s = 0.0
        for (i in 0 until min(w.size, f.size)) s += w[i] * f[i]
        return s
    }

    companion object {
        const val FEATURES = 11

        /** {"version":"ai1-3","ra":[...],"dec":[...]} 만 읽는다. */
        fun parse(json: String): Weights? {
            fun arr(key: String): DoubleArray? = Regex("\"$key\"\\s*:\\s*\\[([^]]*)]")
                .find(json)?.groupValues?.get(1)
                ?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }?.toDoubleArray()
            val ra = arr("ra") ?: return null
            val dec = arr("dec") ?: return null
            if (ra.size != FEATURES || dec.size != FEATURES) return null
            val v = Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1) ?: "unknown"
            return Weights(ra, dec, v)
        }
    }
}

/** AI-2 solving 힌트 (3순위). 별도 모델 없이 AI-1 예측 + 불확실성으로 반경을 좁힌다. */
class SolveHintProvider(private val minRadiusDeg: Double = 1.5, private val maxRadiusDeg: Double = 15.0) {
    private var failures = 0

    fun radiusDeg(residualArcsec: Double): Double {
        val fromResidual = hypot(residualArcsec, 60.0) / 3600.0 * 6
        return (fromResidual * (1 shl failures)).coerceIn(minRadiusDeg, maxRadiusDeg)
    }

    fun onResult(ok: Boolean) {
        failures = if (ok) 0 else min(failures + 1, 3)
    }
}
