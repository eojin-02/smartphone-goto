package com.skygoto.astap

import com.skygoto.core.RaDec
import java.io.File
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class AstapResultTest {
    private val values = parseHeader("""
        PLTSOLVD=T
        CRVAL1=1.125D+02
        CRVAL2=-37
        CRPIX1=2.5
        CRPIX2=1.5
        CD1_1=-0.5
        CD1_2=-0.5
        CD2_1=-0.5
        CD2_2=0.5
    """.trimIndent())
    private val header = parseHeader("""
        CTYPE1 = 'RA---TAN' / axis
        CTYPE2 = 'DEC--TAN'
        CUNIT1 = 'deg    '
        EQUINOX = 2000
        END
    """.trimIndent())
    private val f = File(".")
    private val ok = AstapRun(0, false, f, f, f, values, values + header, 123)
    private fun AstapRun.parse() = toSolveResult(4, 2)
    private fun changed(key: String, value: String) = ok.copy(
        fields = values + (key to value), wcs = ok.wcs + (key to value)
    )

    @Test fun centerAndRotation() {
        val result = ok.parse()
        assertEquals(RaDec(112.5, -37.0), result.pointing)
        assertEquals(45.0, result.rollDeg, 1e-9)
        assertEquals(123L, result.millis)
        val mirrored = changed("CD1_1", "0.5")
        assertEquals(-45.0, mirrored.copy(fields = mirrored.fields + ("CD2_1" to "0.5"),
            wcs = mirrored.wcs + ("CD2_1" to "0.5")).parse().rollDeg, 1e-9)
    }

    @Test fun failedOrTimedOut() {
        listOf(ok.copy(exitCode = 1), changed("PLTSOLVD", "F"), ok.copy(wcs = emptyMap())).forEach {
            assertThrows(IllegalStateException::class.java) { it.parse() }
        }
        assertThrows(TimeoutException::class.java) { ok.copy(timedOut = true, exitCode = 137).parse() }
    }

    @Test fun invalidCoordinates() {
        for (value in listOf("-1", "360", "NaN", "Infinity"))
            assertThrows(IllegalArgumentException::class.java) { changed("CRVAL1", value).parse() }
        for (value in listOf("-91", "90.1", "NaN", "oops"))
            assertThrows(IllegalArgumentException::class.java) { changed("CRVAL2", value).parse() }
    }

    @Test fun malformedOrInconsistent() {
        listOf(ok.copy(fields = values - "CRVAL2"), ok.copy(wcs = ok.wcs - "CD2_2"),
            ok.copy(wcs = ok.wcs + ("CRVAL1" to "120")), changed("CRPIX1", "2"),
            changed("CD1_1", "0.5"), changed("CTYPE1", "GLON-TAN"),
            changed("CUNIT2", "rad"), changed("RADESYS", "FK4"), changed("EQUINOX", "1950")).forEach {
            assertThrows(IllegalArgumentException::class.java) { it.parse() }
        }
    }

    @Test fun hintUnits() {
        assertTrue(hintArgs(null).isEmpty())
        assertEquals(listOf("-ra", "7.5", "-spd", "53.0"), hintArgs(RaDec(112.5, -37.0)))
        assertEquals("0.0", hintArgs(RaDec(0.0, -90.0)).last())
        assertEquals("180.0", hintArgs(RaDec(0.0, 90.0)).last())
        assertThrows(IllegalArgumentException::class.java) { hintArgs(RaDec(Double.NaN, 0.0)) }
    }
}
