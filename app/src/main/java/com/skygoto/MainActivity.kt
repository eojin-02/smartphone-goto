package com.skygoto

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.skygoto.core.data.Api
import com.skygoto.core.session.Progress
import com.skygoto.core.session.SessionState
import com.skygoto.core.session.Target
import com.skygoto.planner.Catalog
import com.skygoto.planner.Visible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface { Root() } // 야외용: 다크 고정
            }
        }
    }
}

@Composable
private fun Root() {
    val ctx = LocalContext.current
    var picked by remember { mutableStateOf<Target?>(null) }
    val progress by CaptureService.Holder.state.collectAsState()

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        ask.launch(
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        )
    }

    if (picked == null && progress.state == SessionState.Idle) {
        PlannerScreen { t ->
            picked = t
            CaptureService.start(ctx, t)
        }
    } else {
        SessionScreen(progress, picked?.name ?: "") { picked = null }
    }
}

@Composable
private fun PlannerScreen(onPick: (Target) -> Unit) {
    val ctx = LocalContext.current
    var minAlt by remember { mutableStateOf(20.0) }
    val (lat, lon) = remember { lastLocation(ctx) }
    // 목록은 상수 + 삼각함수뿐이라 오프라인에서 즉시 (US-1)
    val visible: List<Visible> = remember(minAlt, lat, lon) {
        Catalog.visible(lat, lon, System.currentTimeMillis(), minAlt)
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Button(onClick = {
            ctx.startActivity(android.content.Intent(ctx, RawCameraActivity::class.java))
        }) { Text("실제 카메라 · RAW 촬영") }
        Text("오늘 밤 볼 수 있는 대상", style = MaterialTheme.typography.headlineSmall)
        Text(
            "위치 %.3f, %.3f · 고도 %d° 이상 %d개".format(lat, lon, minAlt.toInt(), visible.size),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("고도 기준", Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodySmall)
            Slider(
                value = minAlt.toFloat(), onValueChange = { minAlt = it.toDouble() },
                valueRange = 10f..60f, steps = 4, modifier = Modifier.width(180.dp),
            )
        }
        if (visible.isEmpty()) {
            Text("기준 고도 위에 밝은 대상이 없다. 기준을 낮추거나 몇 시간 뒤에 다시 본다.")
        }
        LazyColumn(Modifier.weight(1f)) {
            items(visible) { v ->
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { onPick(v.dso.target()) }) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${v.dso.id} · ${v.dso.name}", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "고도 %.1f° · 방위 %.0f° · %.1f등급 · %s"
                                .format(v.altDeg, v.azDeg, v.dso.mag, v.dso.kind),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
        Text(
            "시뮬레이션 · 대상을 누르면 조준 → 보정 샷 → 10초 × 18장 촬영이 자동으로 진행된다.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SessionScreen(p: Progress, name: String, onBack: () -> Unit) {
    var result by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Text(name.ifEmpty { "세션" }, style = MaterialTheme.typography.headlineSmall)
        Text(p.sessionId, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(12.dp))

        Text(stateText(p.state), style = MaterialTheme.typography.titleLarge)
        LinearProgressIndicator(
            progress = { if (p.frames == 0) 0f else p.frame / p.frames.toFloat() },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        Text("프레임 ${p.frame} / ${p.frames}")
        Text("별 늘어짐 %.2f px (목표 1px 이하)".format(p.trailPx))
        Text("마지막 보정 %.1f″".format(p.correctionArcsec))
        Text("아티팩트 비율 %.1f%% (AI-3)".format(p.artifactRatio * 100))
        if (p.message.isNotEmpty()) Text(p.message, color = MaterialTheme.colorScheme.error)

        Spacer(Modifier.height(16.dp))
        Row {
            val m = CaptureService.Holder.machine
            if (p.state == SessionState.Paused) {
                Button(onClick = { m?.resume() }) { Text("계속") }
            } else {
                OutlinedButton(onClick = { m?.pause() }) { Text("일시정지") }
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { m?.cancel() }) { Text("중단") }
        }

        if (p.state == SessionState.Done || p.state == SessionState.Aborted) {
            Spacer(Modifier.height(16.dp))
            val scope = rememberCoroutineScope()
            Button(onClick = {
                scope.launch {
                    result = withContext(Dispatchers.IO) {
                        runCatching { Api(BuildConfig.API_BASE).result(p.sessionId) }
                            .getOrElse { "서버 응답 없음: ${it.message}" }
                    }
                }
            }) { Text("합성 결과 확인") }
            if (result.isNotEmpty()) {
                Text(result, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onBack) { Text("대상 목록으로") }
        }
    }
}

private fun stateText(s: SessionState) = when (s) {
    SessionState.Idle -> "준비"
    SessionState.Slewing -> "조준 중"
    SessionState.Solving -> "위치 판별 중 (ASTAP)"
    SessionState.Probing -> "보정 샷 촬영 중"
    SessionState.Capturing -> "촬영 중"
    SessionState.Finishing -> "마무리"
    SessionState.Done -> "완료 · 업로드 큐에 넣었다"
    SessionState.Paused -> "일시정지"
    SessionState.Aborted -> "중단"
}

/** 마지막으로 알려진 위치. 없으면 서울. 야외에서 GPS를 기다리며 목록을 막지 않는다. */
@SuppressLint("MissingPermission")
private fun lastLocation(ctx: Context): Pair<Double, Double> {
    val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    if (granted) {
        val lm = ctx.getSystemService(LocationManager::class.java)
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()?.let { return it.latitude to it.longitude }
        }
    }
    return 37.5665 to 126.9780
}
