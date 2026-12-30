package com.skygoto.core.mount

import com.skygoto.core.RaDec
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MountTest {
    private val status = """
        Holding: ON; no encoder, no homing/limit switches.
        RA ratio 30.227272727:1, current 0.500000000 / target 0.500000000 output RPM, motor 15.113636 RPM, DIR+=1, pulses=35489, overruns=93, fault=0
        DEC ratio 4.000000000:1, current 0.000000000 / target 0.000000000 output RPM, motor 0.000000 RPM, DIR+=1, pulses=382, overruns=0, fault=0
        mount>
    """.trimIndent()

    @Test fun commands() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("sync 5.5 20", MountProtocol.sync(RaDec(82.5, 20.0)))
            assertEquals("sky 5.6 22", MountProtocol.sky(RaDec(84.0, 22.0)))
            assertEquals("goto 5 -2", MountProtocol.relative(5.0, -2.0))
            assertEquals("goto 0.01 -0.005", MountProtocol.correction(36.0, -18.0, 36.0))
            assertEquals("ra 0.05", MountProtocol.ra(.05))
            assertEquals("dec 0.05", MountProtocol.dec(.05))
            assertArrayEquals("eq\n".encodeToByteArray(), MountProtocol.encode(MountProtocol.TRACK))
        } finally {
            Locale.setDefault(old)
        }
    }

    @Test fun invalidInputs() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, -361.0, 360.0)) {
            assertThrows(IllegalArgumentException::class.java) { MountProtocol.hours(bad) }
            assertThrows(IllegalArgumentException::class.java) { MountProtocol.sync(RaDec(0.0, bad)) }
            assertThrows(IllegalArgumentException::class.java) { MountProtocol.correction(0.0, bad, 60.0) }
        }
        assertThrows(IllegalArgumentException::class.java) { MountProtocol.encode("help\nstop") }
    }

    @Test fun motorReport() {
        val s = MountStatusParser.parse(status)
        assertTrue(s.holding)
        assertFalse(s.gotoActive)
        assertFalse(s.stationary)
        assertEquals(AxisStatus(30.227272727, .5, .5, 15.113636, 1, 35489, 93, 0), s.ra)
        assertEquals(AxisStatus(4.0, .0, .0, .0, 1, 382, 0, 0), s.dec)
        val active = MountStatusParser.parse("GOTO active.\n" + status.replace("35489", "5000000000"))
        assertTrue(active.gotoActive)
        assertEquals(5000000000L, active.ra.pulses)
    }

    @Test fun arbitraryPacketBoundaries() {
        val bytes = ("안녕mount>" + status + " nextmount>").encodeToByteArray()
        for (cut in 0..bytes.size) {
            val buffer = ReplyBuffer()
            val frames = buffer.feed(bytes.copyOfRange(0, cut)) + buffer.feed(bytes.copyOfRange(cut, bytes.size))
            assertEquals(listOf("안녕", status.substringBefore("mount>").trim(), "next"), frames)
        }
    }

    @Test fun errors() {
        assertThrows(IllegalStateException::class.java) { MountStatusParser.checked("ERR: no sync") }
        assertThrows(IllegalStateException::class.java) { MountStatusParser.checked("Unknown command") }
        assertThrows(IllegalArgumentException::class.java) { MountStatusParser.checked("") }
        assertTrue(runCatching { MountStatusParser.parse("GOTO active.") }.isFailure)
    }

    @Test fun timeout() = runTest {
        val result = runCatching { bounded(10) { delay(11); "late" } }
        assertTrue(result.exceptionOrNull() is IOException)
    }

    private class FakeLink(var reply: String) : MountLink {
        override val connected = MutableStateFlow(true)
        val commands = mutableListOf<String>()
        override suspend fun request(command: String): String {
            commands.add(command)
            return reply
        }
    }

    @Test fun noInventedPositionOrMotion() = runTest {
        val link = FakeLink("OK")
        val mount = BleMount(link, backgroundScope)
        val point = RaDec(82.5, 20.0)
        assertTrue(mount.sync(point).isFailure)
        assertTrue(mount.goto(point).isFailure)
        assertTrue(mount.correct(1.0, 2.0).isFailure)
        assertTrue(mount.position().isFailure)
        assertEquals(listOf("sync 5.5 20"), link.commands)
        assertTrue(mount.startTracking().isFailure)
    }

    @Test fun stopRequiresStationaryReport() = runTest {
        val link = FakeLink(status)
        val mount = BleMount(link, backgroundScope)
        assertTrue(runCatching { mount.stop() }.isFailure)
        assertEquals(listOf("stop", "status"), link.commands)
        link.reply = status.replace("0.500000000", "0.000000000").replace("15.113636", "0.000000")
        mount.stop()
        assertTrue(runCatching {
            link.reply = link.reply.replace("fault=0", "fault=1")
            mount.stop()
        }.isFailure)
    }

    @Test fun disconnectInvalidatesReference() = runTest {
        val link = FakeLink("confirmed")
        val verifier = object : FirmwareChecks {
            override fun synced(reply: String) = reply == "confirmed"
            override fun tracking(reply: String) = false
            override suspend fun awaitSkyCompletion(link: MountLink, reply: String) = false
        }
        val mount = BleMount(link, backgroundScope, verifier)
        val target = RaDec(84.0, 22.0)
        assertTrue(mount.sync(target).isSuccess)
        link.reply = "Slew RA +100.0000 deg, DEC +10.0000 deg. Use stop to cancel."
        assertTrue(mount.goto(target).isFailure)
        assertEquals("sky 5.6 22", link.commands.last())
        link.reply = "confirmed"
        assertTrue(mount.sync(target).isSuccess)
        link.connected.value = false
        kotlinx.coroutines.yield()
        assertFalse(mount.synchronizedToSky)
        assertEquals(com.skygoto.core.MountState.Disconnected, mount.state.value)
    }
}
