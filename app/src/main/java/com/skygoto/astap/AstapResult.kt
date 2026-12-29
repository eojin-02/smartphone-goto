package com.skygoto.astap

import com.skygoto.core.RaDec
import com.skygoto.core.SolveResult
import java.util.concurrent.TimeoutException
import kotlin.math.abs
import kotlin.math.atan2

private fun RaDec.validated(): RaDec {
    require(raDeg.isFinite() && raDeg >= 0 && raDeg < 360) { "Invalid RA: $raDeg" }
    require(decDeg.isFinite() && decDeg in -90.0..90.0) { "Invalid DEC: $decDeg" }
    return this
}

internal fun hintArgs(hint: RaDec?): List<String> {
    if (hint == null) return emptyList()
    hint.validated()
    return listOf("-ra", (hint.raDeg / 15).toString(), "-spd", (hint.decDeg + 90).toString())
}

// ASTAP default text WCS, not the optional binary FITS output.
internal fun parseHeader(text: String): Map<String, String> = buildMap {
    for (line in text.lineSequence()) {
        if (line.trim() == "END") break
        if ('=' !in line) continue
        val key = line.substringBefore('=').trim()
        if (key.isEmpty() || key.any { it.isWhitespace() }) continue
        val raw = line.substringAfter('=').trim()
        val value = if (key == "CMDLINE") raw else raw.substringBefore('/').trim().trim('\'').trim()
        require(put(key, value) == null) { "Duplicate $key" }
    }
}

private fun Map<String, String>.number(key: String): Double =
    requireNotNull(get(key)?.replace('D', 'E')?.toDoubleOrNull()?.takeIf { it.isFinite() }) {
        "Missing or invalid $key"
    }

fun AstapRun.toSolveResult(width: Int, height: Int): SolveResult {
    if (timedOut) throw TimeoutException("ASTAP timed out after $millis ms")
    check(exitCode == 0 && solved && wcs["PLTSOLVD"] == "T") { "Unsolved ASTAP exit=$exitCode" }
    require(width > 0 && height > 0 && millis >= 0)
    require(wcs["CTYPE1"] == "RA---TAN" && wcs["CTYPE2"] == "DEC--TAN") { "Expected RA/DEC TAN" }
    require(wcs["CUNIT1"] == "deg" && (wcs["CUNIT2"] ?: "deg") == "deg") { "Expected degrees" }
    require(wcs.number("EQUINOX") == 2000.0 &&
        (wcs["RADESYS"] ?: wcs["RADECSYS"] ?: "FK5") in setOf("FK5", "ICRS")) { "Unsupported frame" }

    fun matched(key: String): Double {
        val value = fields.number(key)
        require(abs(value - wcs.number(key)) <= 1e-8) { "INI/WCS mismatch: $key" }
        return value
    }
    // FITS pixel indices start at 1. Off-center TAN requires reprojection.
    require(abs(matched("CRPIX1") - (width + 1.0) / 2) < 1e-6 &&
        abs(matched("CRPIX2") - (height + 1.0) / 2) < 1e-6) { "Reference pixel is not image center" }
    val center = RaDec(matched("CRVAL1"), matched("CRVAL2")).validated()
    RaDec(wcs.number("CRVAL1"), wcs.number("CRVAL2")).validated()
    val a = matched("CD1_1")
    val b = matched("CD1_2")
    val c = matched("CD2_1")
    val d = matched("CD2_2")
    val det = a * d - b * c
    require(det.isFinite() && det != 0.0) { "Singular CD matrix" }
    // ASTAP sky-to-image angle from the X axis, accounting for parity.
    val roll = -Math.toDegrees(atan2(c, if (det > 0) a else -a))
    return SolveResult(center, roll, millis)
}
