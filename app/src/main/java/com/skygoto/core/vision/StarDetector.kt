package com.skygoto.core.vision

import com.skygoto.core.Frame
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

data class Star(val x: Double, val y: Double, val flux: Double, val pixels: Int)

/**
 * 별 검출 + 중심점. 매 프레임 도는 쪽이라 가볍게 유지한다 (ADR-002, 목표 3초 이하).
 * 임계값은 중앙값 + k*MAD, blob은 8이웃 확장.
 */
class StarDetector(
    private val k: Double = 6.0,
    private val maxBlobPx: Int = 400,
    private val maxStars: Int = 60,
) {
    fun detect(frame: Frame): List<Star> {
        val p = frame.pixels
        val w = frame.width
        val h = frame.height
        val med = median(p)
        val mad = median(FloatArray(p.size) { abs(p[it] - med) }).coerceAtLeast(1e-6f)
        val threshold = med + (k * 1.4826 * mad).toFloat()

        val seen = BooleanArray(p.size)
        val stack = IntArray(maxBlobPx)
        val stars = ArrayList<Star>()

        for (i in p.indices) {
            if (seen[i] || p[i] < threshold) continue
            var top = 0
            stack[top++] = i
            seen[i] = true
            var sum = 0.0
            var sx = 0.0
            var sy = 0.0
            var count = 0
            var overflow = false
            while (top > 0) {
                val idx = stack[--top]
                val x = idx % w
                val y = idx / w
                val v = (p[idx] - med).toDouble()
                sum += v
                sx += x * v
                sy += y * v
                count++
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val n = ny * w + nx
                    if (seen[n] || p[n] < threshold) continue
                    if (top >= stack.size) { overflow = true; continue }  // 구름처럼 큰 덩어리는 별이 아니다
                    seen[n] = true
                    stack[top++] = n
                }
            }
            if (!overflow && count in 2..maxBlobPx && sum > 0) {
                stars.add(Star(sx / sum, sy / sum, sum, count))
            }
        }
        return stars.sortedByDescending { it.flux }.take(maxStars)
    }

    private fun median(a: FloatArray): Float {
        val c = a.copyOf()
        c.sort()
        return c[c.size / 2]
    }
}

/** 기준 프레임 대비 Δx, Δy. 가장 가까운 별끼리 짝지어 중앙값을 쓴다(궤적·구름에 덜 흔들린다). */
object Registrar {
    fun offset(reference: List<Star>, current: List<Star>, searchPx: Double = 12.0): Pair<Double, Double>? {
        if (reference.isEmpty() || current.isEmpty()) return null
        val dxs = ArrayList<Double>()
        val dys = ArrayList<Double>()
        for (r in reference.take(min(reference.size, 30))) {
            var best: Star? = null
            var bestD = searchPx
            for (c in current) {
                val d = hypot(c.x - r.x, c.y - r.y)
                if (d < bestD) { bestD = d; best = c }
            }
            best?.let { dxs.add(it.x - r.x); dys.add(it.y - r.y) }
        }
        if (dxs.size < 3) return null
        return median(dxs) to median(dys)
    }

    private fun median(v: MutableList<Double>): Double {
        v.sort()
        return if (v.size % 2 == 1) v[v.size / 2] else (v[v.size / 2 - 1] + v[v.size / 2]) / 2
    }
}
