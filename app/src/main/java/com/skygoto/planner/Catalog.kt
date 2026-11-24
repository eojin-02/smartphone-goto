package com.skygoto.planner

import com.skygoto.core.RaDec
import com.skygoto.core.session.Target
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * US-1: 앱을 켜면 오늘 밤 볼 수 있는 천체 목록. GPS·시각 기준 고도 20° 이상만, 오프라인 1초 안에.
 * ponytail: Room 대신 상수 목록. 29°×22° 화각에서 의미 있는 밝은 대상은 이 정도다.
 * 목록을 수백 개로 늘릴 때 Room으로 옮긴다.
 */
data class Dso(
    val id: String,
    val name: String,
    val raDeg: Double,
    val decDeg: Double,
    val mag: Double,
    val kind: String,
) {
    fun target() = Target(name, RaDec(raDeg, decDeg), id)
}

data class Visible(val dso: Dso, val altDeg: Double, val azDeg: Double)

object Catalog {
    val all = listOf(
        Dso("M42", "오리온 대성운", 83.822, -5.391, 4.0, "성운"),
        Dso("M43", "드 메랑 성운", 83.880, -5.270, 9.0, "성운"),
        Dso("M78", "M78", 86.690, 0.079, 8.3, "성운"),
        Dso("M45", "플레이아데스", 56.750, 24.117, 1.6, "산개성단"),
        Dso("M31", "안드로메다 은하", 10.685, 41.269, 3.4, "은하"),
        Dso("M33", "삼각형자리 은하", 23.462, 30.660, 5.7, "은하"),
        Dso("M81", "보데 은하", 148.888, 69.065, 6.9, "은하"),
        Dso("M101", "바람개비 은하", 210.802, 54.349, 7.9, "은하"),
        Dso("M51", "부자 은하", 202.470, 47.195, 8.4, "은하"),
        Dso("M13", "헤르쿨레스 구상성단", 250.423, 36.461, 5.8, "구상성단"),
        Dso("M22", "M22", 279.100, -23.905, 5.1, "구상성단"),
        Dso("M8", "라군 성운", 270.904, -24.387, 6.0, "성운"),
        Dso("M20", "삼렬 성운", 270.675, -22.972, 6.3, "성운"),
        Dso("M27", "아령 성운", 299.902, 22.721, 7.4, "행성상성운"),
        Dso("M57", "고리 성운", 283.396, 33.029, 8.8, "행성상성운"),
        Dso("M44", "프레세페", 130.100, 19.667, 3.7, "산개성단"),
        Dso("M35", "M35", 92.225, 24.336, 5.3, "산개성단"),
        Dso("M37", "M37", 88.075, 32.553, 6.2, "산개성단"),
        Dso("NGC869", "이중성단", 34.740, 57.133, 5.3, "산개성단"),
        Dso("NGC7000", "북아메리카 성운", 314.700, 44.533, 4.0, "성운"),
    )

    /** 고도 minAltDeg 이상인 대상을 고도 높은 순으로. */
    fun visible(
        latDeg: Double, lonDeg: Double, utcMillis: Long,
        minAltDeg: Double = 20.0,
    ): List<Visible> = all
        .map { val (alt, az) = altAz(it.raDeg, it.decDeg, latDeg, lonDeg, utcMillis); Visible(it, alt, az) }
        .filter { it.altDeg >= minAltDeg }
        .sortedByDescending { it.altDeg }

    /** 고도·방위 (도). 대기 굴절은 무시 — 20° 기준 판정에는 영향 없다. */
    fun altAz(
        raDeg: Double, decDeg: Double, latDeg: Double, lonDeg: Double, utcMillis: Long,
    ): Pair<Double, Double> {
        val h = Math.toRadians(hourAngleDeg(raDeg, lonDeg, utcMillis))
        val dec = Math.toRadians(decDeg)
        val lat = Math.toRadians(latDeg)
        val alt = asin(sin(dec) * sin(lat) + cos(dec) * cos(lat) * cos(h))
        val az = atan2(-sin(h) * cos(dec), sin(dec) - sin(lat) * sin(alt))
        return Math.toDegrees(alt) to (Math.toDegrees(az) + 360) % 360
    }

    fun hourAngleDeg(raDeg: Double, lonDeg: Double, utcMillis: Long): Double =
        normalize(lstDeg(lonDeg, utcMillis) - raDeg)

    /** 지방 평균 항성시 (도). */
    fun lstDeg(lonDeg: Double, utcMillis: Long): Double {
        val jd = utcMillis / 86_400_000.0 + 2_440_587.5
        val gmst = 280.46061837 + 360.98564736629 * (jd - 2_451_545.0)
        return normalize(gmst + lonDeg)
    }

    private fun normalize(deg: Double) = ((deg % 360) + 540) % 360 - 180
}
