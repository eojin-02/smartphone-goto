package com.skygoto.core.data

import com.google.gson.Gson
import com.skygoto.core.MountPosition
import com.skygoto.core.RaDec
import com.skygoto.core.SessionClock
import com.skygoto.core.session.Correction2
import java.time.Instant

class SessionLogger(private val id: String, private val clock: SessionClock, private val write: (String) -> Unit) {
    companion object {
        fun newSessionId(target: String, utc: Long) =
            target.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(32) + "-" + utc
    }

    private val gson = Gson()
    @Synchronized private fun event(type: String, vararg fields: Pair<String, Any?>) {
        write(gson.toJson(linkedMapOf("type" to type, "session" to id,
            "t_mono_ms" to clock.monoMs(), "t_utc" to Instant.ofEpochMilli(clock.utcMillis()).toString(), *fields)))
    }

    fun sessionStart(name: String, target: RaDec, device: String, settings: Map<String, Any> = emptyMap()) =
        event("session_start", "target" to name, "coords" to target, "device" to device, "settings" to settings)
    fun goto(target: RaDec, pos: MountPosition?, ms: Long) =
        event("goto", "target" to target, "position" to pos, "ms" to ms)
    fun probe(n: Int, dx: Double, dy: Double) = event("probe", "n" to n, "dx_px" to dx, "dy_px" to dy)
    fun frame(n: Int, sec: Double, iso: Int, target: RaDec, pos: MountPosition?, dx: Double, dy: Double,
              corr: Correction2, temp: Double, ratio: Double) =
        event("frame", "n" to n, "exp_s" to sec, "iso" to iso, "target" to target, "position" to pos,
            "centroid" to mapOf("dx_px" to dx, "dy_px" to dy), "corr_arcsec" to corr,
            "temp_c" to temp, "artifact_ratio" to ratio)
    fun artifact(n: Int, ratio: Double) = event("artifact", "n" to n, "artifact_ratio" to ratio)
    fun solve(n: Int, pos: RaDec?, ms: Long, radius: Double, ok: Boolean) =
        event("solve", "n" to n, "pointing" to pos, "ms" to ms, "radius_deg" to radius, "ok" to ok)
    fun correction(n: Int, c: Correction2) = event("correction", "n" to n, "corr_arcsec" to c)
    fun error(key: String, message: String, fatal: Boolean = false) =
        event("error", "key" to key, "message" to message, "fatal" to fatal)
    fun sessionEnd(state: String, count: Int) = event("session_end", "state" to state, "frames" to count)
}

