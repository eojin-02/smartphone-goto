package com.skygoto.core.vision

import com.skygoto.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Optional diagnostic only. Coordinates are in unrotated RAW sensor pixels. */
internal class RawStarProbe {
    private val detector = StarDetector()
    private var reference: List<Star>? = null

    fun inspect(n: Int, data: ByteBuffer, width: Int, height: Int, rowStride: Int,
                pixelStride: Int, seconds: Double, iso: Int): String {
        require(width >= 4 && height >= 4 && pixelStride >= 2)
        val input = data.duplicate().order(ByteOrder.nativeOrder())
        val base = input.position()
        val w = width / 4
        val h = height / 4
        val pixels = FloatArray(w * h)
        // Average complete Bayer cells. Drop one maximum to suppress isolated hot pixels.
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0
            var peak = 0
            val origin = base + y * 4 * rowStride + x * 4 * pixelStride
            for (j in 0..3) for (i in 0..3) {
                val value = input.getShort(origin + j * rowStride + i * pixelStride).toInt() and 65535
                sum += value
                peak = maxOf(peak, value)
            }
            pixels[y * w + x] = (sum - peak) / 15f
        }
        val stars = detector.detect(Frame(n, w, h, pixels, byteArrayOf(), seconds, iso))
        fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)
        val ref = reference
        val shift = when {
            stars.size < 3 -> "후보 부족"
            ref == null -> {
                reference = stars
                "기준 프레임 $n"
            }
            else -> Registrar.offset(ref, stars)?.let { (dx, dy) ->
                "Δx ${fmt(dx * 4)} · Δy ${fmt(dy * 4)} px"
            } ?: "대응점 부족"
        }
        val top = stars.firstOrNull()?.let {
            " · 최상위 후보 (${fmt(it.x * 4 + 1.5)}, ${fmt(it.y * 4 + 1.5)})"
        }.orEmpty()
        return "별 후보 ${stars.size}개 · $shift$top"
    }
}
