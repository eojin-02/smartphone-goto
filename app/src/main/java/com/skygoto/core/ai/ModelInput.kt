package com.skygoto.core.ai

import com.skygoto.core.vision.Packed
import com.skygoto.core.vision.Registrar
import com.skygoto.core.vision.Star
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/** 정렬이 끝난 지난 프레임. dx, dy는 세션 기준 프레임 대비 별의 이동량(px). */
class PastFrame(val pixels: FloatArray, val dx: Double, val dy: Double)

/** 최근 프레임과 그 위치. 별이 안 맞는 프레임(구름)은 직전 위치를 쓰고 기록에 넣지 않는다. */
class MedianHistory {
    private var reference: List<Star> = emptyList()
    private var offset = 0.0 to 0.0
    private var misses = 0
    private val past = ArrayDeque<PastFrame>()

    /** @return 현재 프레임의 위치와, 이 프레임을 넣기 전의 기록 */
    fun add(pixels: FloatArray, stars: List<Star>): Pair<Pair<Double, Double>, List<PastFrame>> {
        val step = Registrar.offset(reference.map { it.copy(x = it.x + offset.first, y = it.y + offset.second) }, stars)
        val usable = stars.size >= 3   // Registrar가 요구하는 최소 개수
        if (step != null) {
            offset = (offset.first + step.first) to (offset.second + step.second)
        } else if (usable && (reference.isEmpty() || ++misses >= ModelInput.MEDIAN_FRAMES)) {
            // 별은 보이는데 계속 안 맞는다 = 탐색 범위 밖으로 벗어났다 → 기준을 새로 잡는다
            reference = stars
            offset = 0.0 to 0.0
            past.clear()
        } else {
            return offset to past.toList()
        }
        misses = 0
        val history = past.toList()
        past.addLast(PastFrame(pixels, offset.first, offset.second))
        if (past.size > ModelInput.MEDIAN_FRAMES) past.removeFirst()
        return offset to history
    }
}

/**
 * AI-3 입력 만들기. ml/ai3/synth.py의 session_median(), normalize()와 같은 식이다.
 * 한쪽만 고치면 golden.json 테스트가 깨진다.
 */
object ModelInput {
    const val MEDIAN_FRAMES = 5
    private const val MIN_SIGMA = 1e-4f   // 화이트 레벨 = 1 기준

    /** 지난 프레임들을 현재 프레임에 정수 픽셀로 맞춘 뒤 픽셀별 중앙값과의 차이. 기록이 없는 픽셀은 0. */
    fun medianDiff(pixels: FloatArray, w: Int, h: Int, dx: Double, dy: Double, past: List<PastFrame>): FloatArray {
        val out = FloatArray(w * h)
        val sx = IntArray(past.size) { floor(past[it].dx - dx + 0.5).toInt() }
        val sy = IntArray(past.size) { floor(past[it].dy - dy + 0.5).toInt() }
        val buf = FloatArray(past.size)
        for (y in 0 until h) for (x in 0 until w) {
            var n = 0
            for (k in past.indices) {
                val px = x + sx[k]
                val py = y + sy[k]
                if (px < 0 || py < 0 || px >= w || py >= h) continue
                val v = past[k].pixels[py * w + px]
                var j = n++
                while (j > 0 && buf[j - 1] > v) { buf[j] = buf[j - 1]; j-- }
                buf[j] = v
            }
            if (n > 0) out[y * w + x] = pixels[y * w + x] - (buf[(n - 1) / 2] + buf[n / 2]) / 2
        }
        return out
    }

    /** 가로 이웃 차이의 MAD로 잰 노이즈. 비네팅·광해 같은 완만한 기울기에 흔들리지 않는다. */
    fun sigma(a: FloatArray, offset: Int, w: Int, h: Int): Float {
        val d = FloatArray((w - 1) * h)
        var n = 0
        for (y in 0 until h) for (x in 0 until w - 1) {
            val i = offset + y * w + x
            d[n++] = a[i + 1] - a[i]
        }
        val m = median(d.copyOf())
        for (i in d.indices) d[i] = abs(d[i] - m)
        return max(MIN_SIGMA, 1.4826f * median(d) / sqrt(2f))
    }

    /** 모델 입력 (5, H, W), CHW. 정규화는 타일이 아니라 프레임 전체 통계로 한다. */
    fun build(frame: Packed, diff: FloatArray): FloatArray {
        val n = frame.width * frame.height
        require(diff.size == n)
        val out = frame.values + diff
        for (c in 0 until 5) {
            val s = sigma(out, c * n, frame.width, frame.height)
            val m = median(out.copyOfRange(c * n, (c + 1) * n))
            for (i in c * n until (c + 1) * n) out[i] = (out[i] - m) / s
        }
        return out
    }

    /** numpy.median과 같은 정의(짝수면 가운데 둘의 평균). a의 순서를 바꾼다. */
    fun median(a: FloatArray): Float {
        val k = a.size / 2
        var lo = 0
        var hi = a.size - 1
        while (lo < hi) {                       // quickselect: 수백만 픽셀을 정렬하면 너무 느리다
            val p = a[(lo + hi) ushr 1]
            var i = lo
            var j = hi
            while (i <= j) {
                while (a[i] < p) i++
                while (a[j] > p) j--
                if (i <= j) { val t = a[i]; a[i] = a[j]; a[j] = t; i++; j-- }
            }
            if (k <= j) hi = j else if (k >= i) lo = i else break
        }
        if (a.size % 2 == 1) return a[k]
        var below = a[0]
        for (i in 1 until k) below = max(below, a[i])
        return (below + a[k]) / 2
    }
}
