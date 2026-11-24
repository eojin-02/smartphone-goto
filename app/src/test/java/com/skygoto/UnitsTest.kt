package com.skygoto

import com.skygoto.core.ai.MountErrorModel
import com.skygoto.core.data.Npy
import com.skygoto.core.session.CorrectionPolicy
import com.skygoto.planner.Catalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CorrectionPolicyTest {

    /** 보정은 측정 오차의 반대 방향, 한 번의 크기는 상한(60″)을 넘지 않는다 (3.5). */
    @Test
    fun opposesErrorAndClamps() {
        val p = CorrectionPolicy()
        val c = p.next(errRa = 30.0, errDec = -10.0)
        assertTrue("RA 보정이 같은 방향이다: ${c.ra.total}", c.ra.total < 0)
        assertTrue("Dec 보정이 같은 방향이다: ${c.dec.total}", c.dec.total > 0)

        val big = CorrectionPolicy().next(errRa = 5000.0, errDec = -5000.0)
        assertEquals(-60.0, big.ra.total, 1e-6)
        assertEquals(60.0, big.dec.total, 1e-6)
    }

    /** 드리프트와 AI-1 예측은 선반영(feed-forward)이라 측정 오차가 0이어도 보정이 나간다. */
    @Test
    fun feedsForwardDriftAndAi() {
        val c = CorrectionPolicy().next(0.0, 0.0, driftRa = 7.0, aiRa = 2.0)
        assertEquals(0.0, c.ra.pi, 1e-9)
        assertEquals(-7.0, c.ra.lin, 1e-9)
        assertEquals(-2.0, c.ra.ai, 1e-9)
    }

    /** solve 직후 적분항을 버린다 (ADR-002). */
    @Test
    fun resetIntegralDropsAccumulation() {
        val p = CorrectionPolicy()
        repeat(5) { p.next(10.0, 0.0) }
        val withI = p.next(10.0, 0.0).ra.pi
        p.resetIntegral()
        val afterReset = p.next(10.0, 0.0).ra.pi
        assertTrue("적분항이 안 지워졌다: $withI vs $afterReset", abs(afterReset) < abs(withI))
    }

    @Test
    fun driftPerFrameScalesToExposure() {
        // 20초 동안 10″ 밀렸으면 10초 프레임당 5″
        assertEquals(5.0, CorrectionPolicy.driftPerFrame(0.0, 10.0, 20_000, 10_000), 1e-9)
        assertEquals(0.0, CorrectionPolicy.driftPerFrame(0.0, 10.0, 0, 10_000), 1e-9)
    }
}

class CatalogTest {

    /** 천정에 있는 대상의 고도는 90°. (LST = RA, 위도 = 적위) */
    @Test
    fun zenithIsNinetyDegrees() {
        val now = 1_765_000_000_000L
        val lon = 126.978
        val lst = Catalog.lstDeg(lon, now)
        val (alt, _) = Catalog.altAz(lst, 37.5665, 37.5665, lon, now)
        assertEquals(90.0, alt, 0.05)
    }

    /** 반대편(지평 아래)은 음수 고도이고 목록에서 빠진다 (US-1). */
    @Test
    fun belowHorizonIsFiltered() {
        val now = 1_765_000_000_000L
        val lon = 126.978
        val lat = 37.5665
        val (alt, _) = Catalog.altAz(Catalog.lstDeg(lon, now) + 180, -lat, lat, lon, now)
        assertTrue("지평 아래여야 한다: $alt", alt < 0)

        val visible = Catalog.visible(lat, lon, now, minAltDeg = 20.0)
        assertTrue(visible.all { it.altDeg >= 20.0 })
        assertEquals(visible.map { it.altDeg }.sortedDescending(), visible.map { it.altDeg })
    }

    /** 항성시는 하루에 약 361° 돈다 (태양시보다 4분 빠르다). */
    @Test
    fun siderealTimeAdvances() {
        val t = 1_765_000_000_000L
        val a = Catalog.lstDeg(0.0, t)
        val b = Catalog.lstDeg(0.0, t + 86_400_000)
        assertEquals(0.986, ((b - a) + 540) % 360 - 180, 0.01)
    }
}

class ModelAndNpyTest {

    /** AI-1 가중치는 길이가 맞아야 받아들인다 (model_card 계약, 4절). */
    @Test
    fun rejectsWrongShapedWeights() {
        val m = MountErrorModel()
        assertNull(MountErrorModel.parse("""{"version":"x","ra":[1,2],"dec":[1,2]}"""))
        val ok = """{"version":"ai1-3","ra":[${(1..11).joinToString { "0.5" }}],""" +
            """"dec":[${(1..11).joinToString { "0.25" }}]}"""
        assertNotNull(MountErrorModel.parse(ok))
        assertTrue(m.load(ok))
        assertEquals("ai1-3", m.version())
        val (ra, dec) = m.predict(DoubleArray(MountErrorModel.FEATURES) { 1.0 })
        assertEquals(5.5, ra, 1e-9)
        assertEquals(2.75, dec, 1e-9)
    }

    /** npy 헤더는 64바이트 정렬, 본문은 float32 — numpy가 읽어야 한다. */
    @Test
    fun npyLayout() {
        val bytes = Npy.float32(FloatArray(6) { it.toFloat() }, 2, 3)
        assertEquals(0x93.toByte(), bytes[0])
        assertEquals("NUMPY", String(bytes, 1, 5))
        val headerLen = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        assertEquals(0, (10 + headerLen) % 64)
        assertEquals(10 + headerLen + 6 * 4, bytes.size)
    }
}
