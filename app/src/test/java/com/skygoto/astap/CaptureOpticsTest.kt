package com.skygoto.astap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CaptureOpticsTest {
    private val optics = CaptureOptics(3.0, 8.0, 6.0, 1.0, 1.0, false)

    @Test fun sensorAndOutputAxes() {
        assertEquals(90.0, optics.verticalFov(4000, 3000), 1e-6)
        assertEquals(106.260205, optics.copy(axesSwapped = true).verticalFov(3000, 4000), 1e-5)
        assertEquals(73.739795, optics.verticalFov(1600, 900), 1e-5)
    }

    @Test fun cropAndFocalLength() {
        val cropped = optics.copy(cropWidthFraction = 0.5, cropHeightFraction = 0.5)
        assertEquals(53.130102, cropped.verticalFov(4, 3), 1e-5)
        assertEquals(cropped.verticalFov(4, 3), optics.copy(focalLengthMm = 6.0).verticalFov(4, 3), 1e-6)
    }

    @Test fun catalogBoundaries() {
        assertEquals(listOf("d80", "d50", "d50", "g05", "g05", "w08"),
            listOf(0.49, 0.5, 6.0, 6.01, 20.0, 20.01).map(::catalogForFov))
    }

    @Test fun rejectBadInput() {
        listOf(optics.copy(focalLengthMm = null), optics.copy(sensorHeightMm = Double.NaN),
            optics.copy(sensorWidthMm = -1.0), optics.copy(cropWidthFraction = 0.0),
            optics.copy(cropHeightFraction = 1.1), optics.copy(axesSwapped = null),
            optics.copy(focalLengthMm = Double.POSITIVE_INFINITY)).forEach {
            assertThrows(IllegalArgumentException::class.java) { it.verticalFov(4, 3) }
        }
        assertThrows(IllegalArgumentException::class.java) { optics.verticalFov(0, 3) }
        assertThrows(IllegalArgumentException::class.java) { catalogForFov(Double.NaN) }
    }
}
