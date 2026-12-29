package com.skygoto.astap

import java.io.File
import kotlin.math.atan
import kotlin.math.min

data class AstapCapture(val jpeg: File, val optics: CaptureOptics)

// Crop fractions are relative to the physical sensor, before output aspect fitting.
data class CaptureOptics(
    val focalLengthMm: Double?,
    val sensorWidthMm: Double?,
    val sensorHeightMm: Double?,
    val cropWidthFraction: Double?,
    val cropHeightFraction: Double?,
    val axesSwapped: Boolean?
) {
    fun verticalFov(widthPx: Int, heightPx: Int): Double {
        require(widthPx > 0 && heightPx > 0) { "Invalid JPEG dimensions" }
        val focal = positive("focalLengthMm", focalLengthMm)
        val width = positive("sensorWidthMm", sensorWidthMm) * fraction("cropWidthFraction", cropWidthFraction)
        val height = positive("sensorHeightMm", sensorHeightMm) * fraction("cropHeightFraction", cropHeightFraction)
        val swapped = requireNotNull(axesSwapped) { "Missing axesSwapped" }
        val outputWidth = if (swapped) height else width
        val outputHeight = if (swapped) width else height
        val visibleHeight = min(outputHeight, outputWidth * heightPx / widthPx)
        return Math.toDegrees(2 * atan(visibleHeight / (2 * focal))).also {
            require(it > 0 && it < 180) { "Invalid vertical FOV" }
        }
    }

    private fun positive(name: String, value: Double?): Double {
        require(value != null && value.isFinite() && value > 0) { "Missing or invalid $name" }
        return value
    }

    private fun fraction(name: String, value: Double?): Double =
        positive(name, value).also { require(it <= 1) { "Invalid $name" } }
}

fun catalogForFov(degrees: Double): String {
    require(degrees > 0 && degrees < 180) { "Invalid vertical FOV" }
    return when {
        degrees > 20 -> "w08"
        degrees > 6 -> "g05"
        degrees < 0.5 -> "d80"
        else -> "d50"
    }
}
