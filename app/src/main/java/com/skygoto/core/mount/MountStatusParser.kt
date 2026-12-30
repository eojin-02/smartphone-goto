package com.skygoto.core.mount

import java.io.ByteArrayOutputStream

data class AxisStatus(
    val ratio: Double, val current: Double, val target: Double, val motorRpm: Double,
    val dirPlus: Int, val pulses: Long, val overruns: Long, val fault: Int,
)

data class MountStatus(
    val ra: AxisStatus, val dec: AxisStatus, val holding: Boolean, val gotoActive: Boolean,
) {
    val stationary get() = !gotoActive && listOf(ra, dec).all {
        it.current == 0.0 && it.target == 0.0 && it.motorRpm == 0.0 && it.fault == 0
    }
}

object MountStatusParser {
    private val axis = Regex(
        """(RA|DEC) ratio ([\d.]+):1, current ([+\d.-]+) / target ([+\d.-]+) output RPM, """ +
            """motor ([+\d.-]+) RPM, DIR\+=([01]), pulses=(-?\d+), overruns=(\d+), fault=(\d+)"""
    )
    private val errorLine = Regex(
        """(?im)^\s*(?:err(?:or)?\b|invalid\b|unknown command\b|failed\b|busy\b|fault\b|usage:|sync required\b).*"""
    )

    fun checked(reply: String): String {
        require(reply.isNotBlank()) { "Empty response" }
        errorLine.find(reply)?.let { error(it.value.trim()) }
        return reply
    }

    fun active(reply: String) = reply.lineSequence().any { it.trim() == "GOTO active." }

    fun parse(reply: String): MountStatus {
        val lines = checked(reply).lines().map { it.trim() }
        fun read(name: String): AxisStatus {
            val g = axis.matchEntire(lines.single { it.startsWith("$name ratio ") })
                ?.groupValues ?: error("Invalid $name status")
            fun rpm(i: Int) = g[i].toDouble().also { require(it.isFinite()) }
            return AxisStatus(
                rpm(2).also { require(it > 0) }, rpm(3), rpm(4), rpm(5),
                g[6].toInt(), g[7].toLong(), g[8].toLong(), g[9].toInt()
            )
        }
        val holding = lines.single { it.startsWith("Holding:") }.substringBefore(';')
        require(holding == "Holding: ON" || holding == "Holding: OFF")
        return MountStatus(read("RA"), read("DEC"), holding.endsWith("ON"), active(reply))
    }
}

// Match the ASCII prompt before decoding, including when a UTF-8 code point spans packets.
internal class ReplyBuffer {
    private val bytes = ByteArrayOutputStream()
    private val prompt = "mount>".encodeToByteArray()
    private var matched = 0

    fun feed(chunk: ByteArray): List<String> = buildList {
        for (b in chunk) {
            check(bytes.size() < 65536) { "Missing mount prompt" }
            bytes.write(b.toInt())
            matched = when (b) {
                prompt[matched] -> matched + 1
                prompt[0] -> 1
                else -> 0
            }
            if (matched == prompt.size) {
                add(bytes.toByteArray().decodeToString(0, bytes.size() - matched).trim())
                bytes.reset()
                matched = 0
            }
        }
    }
}
