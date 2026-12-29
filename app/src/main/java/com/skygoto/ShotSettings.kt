package com.skygoto

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson

internal data class ShotSettings(
    val seconds: Double = 10.0,
    val iso: Int = 800,
    val frames: Int = 18,
    val timer: Int = 0,
    val options: List<String> = emptyList()
) {
    fun valid() = seconds.isFinite() && seconds > 0 && seconds <= 3600 &&
        iso > 0 && frames in 1..100 && timer in listOf(0, 2, 3, 5, 10, 30)

    fun estimate(sim: Boolean): Long = timer + kotlin.math.ceil(
        seconds * (frames + if (sim) 3 else 0)).toLong()

    fun summary(sim: Boolean): String {
        val t = estimate(sim)
        val extra = if (sim) "위치 확인·보정 3장 포함" else "첫 장에만 타이머 적용"
        return "${seconds}초 × ${frames}장 · ISO $iso · 타이머 ${timer}초\n" +
            "예상 ${t / 60}분 ${t % 60}초 이상 · $extra\n조준·저장·전송 시간 제외"
    }

    fun json(): String = Gson().toJson(this)
    fun save(ctx: Context) {
        require(valid())
        prefs(ctx).edit().putString("settings", json()).apply()
    }

    companion object {
        fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("capture_v1", Context.MODE_PRIVATE)
        fun decode(json: String?): ShotSettings? = runCatching {
            Gson().fromJson(json, ShotSettings::class.java)?.takeIf { it.valid() }
        }.getOrNull()
        fun read(ctx: Context) = decode(prefs(ctx).getString("settings", null))
    }
}
