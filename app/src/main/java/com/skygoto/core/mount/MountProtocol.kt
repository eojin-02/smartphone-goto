package com.skygoto.core.mount

import com.skygoto.core.RaDec
import java.math.BigDecimal
import java.util.UUID
import kotlin.math.abs

object MountProtocol {
    val SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val HELP = "help"
    const val STATUS = "status"
    const val TRACK = "eq"
    const val STOP = "stop"

    fun encode(command: String): ByteArray {
        require(command.isNotBlank() && command.all { it in ' '..'~' })
        return "$command\n".encodeToByteArray()
    }

    private fun number(value: Double): String {
        require(value.isFinite())
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }

    fun hours(degrees: Double): Double {
        require(degrees >= 0 && degrees < 360)
        return degrees / 15
    }

    fun degrees(arcsec: Double): Double {
        require(arcsec.isFinite())
        return arcsec / 3600
    }

    private fun coordinates(point: RaDec): String {
        require(point.decDeg in -90.0..90.0)
        return number(hours(point.raDeg)) + " " + number(point.decDeg)
    }

    fun sync(point: RaDec) = "sync " + coordinates(point)
    fun sky(point: RaDec) = "sky " + coordinates(point)
    fun ra(rpm: Double) = "ra " + number(rpm)
    fun dec(rpm: Double) = "dec " + number(rpm)

    // Physical angles only. Sky RA sign must be calibrated separately.
    fun relative(axisRaDeg: Double, axisDecDeg: Double) =
        "goto " + number(axisRaDeg) + " " + number(axisDecDeg)

    fun correction(axisRaArcsec: Double, axisDecArcsec: Double, limitArcsec: Double): String {
        require(limitArcsec.isFinite() && limitArcsec > 0)
        require(abs(axisRaArcsec) <= limitArcsec && abs(axisDecArcsec) <= limitArcsec)
        return relative(degrees(axisRaArcsec), degrees(axisDecArcsec))
    }
}
