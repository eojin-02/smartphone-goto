package com.skygoto.core.vision

import java.nio.ShortBuffer

/** Bayer를 2x2로 묶은 4채널. values는 [R, G1, G2, B] 순서의 CHW, 블랙 0 · 화이트 1. G1은 R과 같은 행의 G. */
class Packed(val width: Int, val height: Int, val values: FloatArray) {
    init { require(values.size == 4 * width * height) }

    /** 별 검출과 5번째 채널이 쓰는 밝기(mean4). */
    fun mean(): FloatArray {
        val n = width * height
        return FloatArray(n) { (values[it] + values[n + it] + values[2 * n + it] + values[3 * n + it]) / 4 }
    }
}

object Bayer {
    /** 인덱스 = SENSOR_INFO_COLOR_FILTER_ARRANGEMENT 값. 원소는 [R, G1, G2, B]의 2x2 안 위치(행*2+열). */
    private val POSITIONS = arrayOf(
        intArrayOf(0, 1, 2, 3),   // 0 RGGB
        intArrayOf(1, 0, 3, 2),   // 1 GRBG
        intArrayOf(2, 3, 0, 1),   // 2 GBRG
        intArrayOf(3, 2, 1, 0),   // 3 BGGR
    )

    /**
     * @param rowStride 한 행의 short 개수(패딩 포함)
     * @param black 2x2 안 위치(행*2+열)별 블랙 레벨
     */
    fun pack(raw: ShortBuffer, width: Int, height: Int, rowStride: Int, cfa: Int, black: IntArray, white: Int): Packed {
        require(cfa in POSITIONS.indices) { "Bayer가 아닌 CFA: $cfa" }
        require(black.size == 4 && black.all { it < white }) { "블랙/화이트 레벨 오류" }
        require(rowStride >= width && width >= 2 && height >= 2)
        val w = width / 2
        val h = height / 2
        val out = FloatArray(4 * w * h)
        for (c in 0 until 4) {
            val pos = POSITIONS[cfa][c]
            val scale = 1f / (white - black[pos])
            var o = c * w * h
            for (y in 0 until h) {
                var i = (2 * y + pos / 2) * rowStride + pos % 2
                for (x in 0 until w) {
                    // 0에서 자르지 않는다: 자르면 어두운 하늘의 노이즈 추정이 틀어진다
                    out[o++] = ((raw.get(i).toInt() and 0xFFFF) - black[pos]) * scale
                    i += 2
                }
            }
        }
        return Packed(w, h, out)
    }
}
