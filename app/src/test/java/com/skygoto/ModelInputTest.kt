package com.skygoto

import com.google.gson.Gson
import com.skygoto.core.ai.ArtifactSegmenter
import com.skygoto.core.ai.MedianHistory
import com.skygoto.core.ai.ModelInput
import com.skygoto.core.ai.PastFrame
import com.skygoto.core.vision.Bayer
import com.skygoto.core.vision.Packed
import com.skygoto.core.vision.Star
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ShortBuffer
import java.util.Random

class ModelInputTest {
    private val ml = File("../ml/ai3")

    /** 패턴이 달라도 같은 장면이면 같은 [R, G1, G2, B]가 나온다. 행 패딩과 채널별 블랙 레벨 포함. */
    @Test
    fun packsAllCfaPatternsInTheSameOrder() {
        val w = 6
        val h = 4
        val stride = 8
        val patterns = listOf("RGGB", "GRBG", "GBRG", "BGGR")
        for ((cfa, p) in patterns.withIndex()) {
            val black = intArrayOf(60, 61, 62, 63)
            val raw = ShortArray(stride * h) { -1 }
            for (y in 0 until h) for (x in 0 until w) {
                val pos = y % 2 * 2 + x % 2
                val c = when (p[pos]) {
                    'R' -> 0
                    'B' -> 3
                    else -> if ('R' in p.substring(y % 2 * 2, y % 2 * 2 + 2)) 1 else 2
                }
                // 화소 값 = (채널+1)*0.1 + 셀 번호*0.01, 화이트 40000으로 부호 비트까지 확인
                val v = (c + 1) * 0.2 + (y / 2 * 3 + x / 2) * 0.01
                raw[y * stride + x] = Math.round(black[pos] + v * (40000 - black[pos])).toInt().toShort()
            }
            val out = Bayer.pack(ShortBuffer.wrap(raw), w, h, stride, cfa, black, 40000)
            assertEquals(3 to 2, out.width to out.height)
            assertArrayEquals(p, FloatArray(24) { (it / 6 + 1) * 0.2f + it % 6 * 0.01f }, out.values, 1e-4f)
        }
    }

    @Test
    fun appContractMatchesTraining() {
        val json = File(ml, "contract.json").readText()
        val card = Gson().fromJson(json, ArtifactSegmenter.ModelCard::class.java)
        assertEquals(ArtifactSegmenter.EXPECTED, card)
        assertTrue(ArtifactSegmenter.accepts(card))
        assertFalse(ArtifactSegmenter.accepts(card.copy(normalization = "per_channel_median_mad")))
    }

    private class Past(val pixels: FloatArray, val dx: Double, val dy: Double)
    private class Golden(val width: Int, val height: Int, val packed: FloatArray, val dx: Double, val dy: Double,
                         val past: List<Past>, val input: FloatArray)

    /** synth.py가 만든 입력과 숫자까지 같아야 한다. */
    @Test
    fun matchesPythonGolden() {
        val g = Gson().fromJson(File(ml, "golden.json").readText(), Golden::class.java)
        val p = Packed(g.width, g.height, g.packed)
        val diff = ModelInput.medianDiff(p.mean(), g.width, g.height, g.dx, g.dy, g.past.map { PastFrame(it.pixels, it.dx, it.dy) })
        assertArrayEquals(g.input, ModelInput.build(p, diff), 2e-3f)
    }

    @Test
    fun sigmaIgnoresVignettingAndFirstFrameIsZero() {
        val w = 200
        val rnd = Random(1)
        val a = FloatArray(w * w) {
            val r2 = ((it % w - 100) * (it % w - 100) + (it / w - 100) * (it / w - 100)) / 20000f
            0.2f * (1 - 0.7f * r2) + 0.003f * rnd.nextGaussian().toFloat()
        }
        assertEquals(0.003f, ModelInput.sigma(a, 0, w, w), 0.0003f)
        assertTrue(ModelInput.medianDiff(a, w, w, 0.0, 0.0, emptyList()).all { it == 0f })
    }

    @Test
    fun medianMatchesSort() {
        val rnd = Random(2)
        for (n in 1..60) {
            val a = FloatArray(n) { rnd.nextInt(8).toFloat() }
            val s = a.sortedArray()
            assertEquals((s[(n - 1) / 2] + s[n / 2]) / 2, ModelInput.median(a), 0f)
        }
    }

    @Test
    fun medianHistoryRecoversFromCloudyStartAndLargeJump() {
        val px = FloatArray(1)
        fun stars(dx: Double, n: Int = 4) = List(n) { Star(40.0 * it + dx, 40.0 * it, 1.0, 5) }
        val h = MedianHistory()
        assertEquals(0, h.add(px, stars(0.0, 1)).second.size)   // 구름 낀 시작: 별 1개로는 기준을 안 잡는다
        h.add(px, stars(0.0))
        val (at, past) = h.add(px, stars(2.0))
        assertEquals(2.0, at.first, 1e-9)
        assertEquals(1, past.size)
        repeat(ModelInput.MEDIAN_FRAMES - 1) { assertEquals(2, h.add(px, stars(20.0)).second.size) }
        assertEquals(0, h.add(px, stars(20.0)).second.size)     // 기준을 새로 잡고 기록을 비운다
        assertEquals(1, h.add(px, stars(20.0)).second.size)
    }
}
