package com.skygoto

import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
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
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF95D7FF), surface = Color(0xFF091422), surfaceVariant = Color(0xFF192D43))) {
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

    var history by remember { mutableStateOf(false) }
    if (picked == null && progress.state == SessionState.Idle) {
        Scaffold(containerColor = MaterialTheme.colorScheme.surface, bottomBar = {
            NavigationBar(containerColor = Color(0xFF112136)) {
                NavigationBarItem(!history, { history = false }, { Text("✧") }, label = { Text("관측") })
                NavigationBarItem(false, {
                    ctx.startActivity(android.content.Intent(ctx, RawCameraActivity::class.java))
                }, { Text("◉") }, label = { Text("카메라") })
                if (BuildConfig.DEBUG) {
                    NavigationBarItem(false, {
                        ctx.startActivity(android.content.Intent().setClassName(ctx, "com.skygoto.MountLab"))
                    }, { Text("BLE") }, label = { Text("마운트") })
                }
                NavigationBarItem(history, { history = true }, { Text("▤") }, label = { Text("촬영 기록") })
            }
        }) { padding ->
            Box(Modifier.padding(padding)) {
                if (history) History()
                else PlannerScreen { t, config ->
                    picked = t
                    CaptureService.start(ctx, t, config)
                }
            }
        }
    } else {
        fun back() {
            CaptureService.Holder.progress.value = Progress()
            picked = null
        }
        androidx.activity.compose.BackHandler {
            if (progress.state in listOf(SessionState.Done, SessionState.Aborted)) back()
            else CaptureService.Holder.machine?.pause()
        }
        SessionScreen(progress, picked?.name ?: "") { back() }
    }
}

@Composable
private fun PlannerScreen(onPick: (Target, ShotSettings) -> Unit) {
    val ctx = LocalContext.current
    var minAlt by remember { mutableStateOf(20.0) }
    val (lat, lon) = remember { lastLocation(ctx) }
    // 목록은 상수 + 삼각함수뿐이라 오프라인에서 즉시 (US-1)
    val visible: List<Visible> = remember(minAlt, lat, lon) {
        Catalog.visible(lat, lon, System.currentTimeMillis(), minAlt)
    }

    var config by remember { mutableStateOf(ShotSettings()) }
    var selected by remember { mutableStateOf<Visible?>(null) }
    selected?.let { v ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("${v.dso.id} · ${v.dso.name}") },
            text = { Text("${v.dso.kind} · ${v.dso.mag}등급\n적경 ${v.dso.raDeg}° · 적위 ${v.dso.decDeg}°\n" +
                "고도 %.1f° · 방위 %.1f°\n\n가상 촬영\n".format(v.altDeg, v.azDeg) + config.summary(true) +
                "\n\n배율·해상도·화이트밸런스·초점은 실기 전용입니다.") },
            confirmButton = { Button(onClick = { selected = null; onPick(v.dso.target(), config) }) { Text("시뮬레이션 시작") } },
            dismissButton = { TextButton(onClick = { selected = null }) { Text("닫기") } })
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("SkyGoTo", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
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
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { config = ShotSettings.read(ctx) ?: ShotSettings(); selected = v }) {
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
            "대상을 선택하면 상세 정보와 가상 촬영 설정을 확인할 수 있어요.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun SessionScreen(p: Progress, name: String, onBack: () -> Unit) {
    val finished = p.state == SessionState.Done || p.state == SessionState.Aborted

    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text(name.ifEmpty { "세션" }, style = MaterialTheme.typography.headlineSmall)
        Text(p.sessionId, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(12.dp))

        Text(stateText(p.state), style = MaterialTheme.typography.titleLarge)
        LinearProgressIndicator(
            progress = { if (p.frames == 0) 0f else p.frame / p.frames.toFloat() },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
        Text("프레임 ${p.frame} / ${p.frames}   ·   ${100 * p.frame / p.frames.coerceAtLeast(1)}%",
            style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(p.frames.coerceIn(0, 36)) { i ->
                Surface(color = if (i < p.frame) Color(0xFF61DECB) else Color(0xFF2F4156),
                    modifier = Modifier.weight(1f).height(20.dp), shape = MaterialTheme.shapes.small) {}
            }
        }
        Text("별 늘어짐 %.2f px (목표 1px 이하)".format(p.trailPx))
        Text("마지막 보정 %.1f″".format(p.correctionArcsec))
        Text("아티팩트 비율 %.1f%% (AI-3)".format(p.artifactRatio * 100))
        if (p.message.isNotEmpty()) Text(p.message, color = if (p.state == SessionState.Idle)
            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)

        Spacer(Modifier.height(16.dp))
        if (!finished) Row {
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
            if (p.state == SessionState.Done) ResultPanel(p.sessionId)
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


@Composable
private fun History() {
    val ctx = LocalContext.current
    var ids by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { ids = withContext(Dispatchers.IO) { Results.sessions(ctx) } }
    androidx.activity.compose.BackHandler(selected != null) { selected = null }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("촬영 기록", style = MaterialTheme.typography.headlineMedium) }
        if (ids?.isEmpty() == true) item { Text("저장된 가상 촬영이 없습니다.") }
        items(ids.orEmpty(), key = { it }) { id ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(id.substringBeforeLast("-"), style = MaterialTheme.typography.titleLarge)
                    Text(id.substringAfterLast("-").toLongOrNull()?.let {
                        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))
                    } ?: id)
                    TextButton(onClick = { selected = if (selected == id) null else id }) {
                        Text(if (selected == id) "접기" else "합성 사진 보기")
                    }
                    if (selected == id) ResultPanel(id)
                }
            }
        }
    }
}

@Composable
private fun ResultPanel(id: String) {
    val ctx = LocalContext.current
    var refresh by remember(id) { mutableIntStateOf(0) }
    var photo by remember(id) { mutableStateOf<Pair<java.io.File, android.graphics.Bitmap>?>(null) }
    var message by remember(id) { mutableStateOf("합성 상태 확인 중") }
    var saving by remember(id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, refresh) {
        for (i in 0..60) {
            try {
                val state = withContext(Dispatchers.IO) {
                    com.google.gson.JsonParser.parseString(Api(BuildConfig.API_BASE).result(id)).asJsonObject["state"].asString
                }
                message = when (state) {
                    "done" -> {
                        photo = withContext(Dispatchers.IO) {
                            val file = Results.download(ctx, BuildConfig.API_BASE, id)
                            file to Results.preview(file)
                        }
                        "합성 완료"
                    }
                    "queued" -> "서버에서 합성 대기 중"
                    "running" -> "사진 합성 중"
                    "failed" -> "합성 실패 · 서버 작업을 확인하세요."
                    else -> "업로드 및 작업 등록 대기 중"
                }
                if (state == "done" || state == "failed") break
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { message = "결과 조회 실패 · ${e.message}"; break }
            kotlinx.coroutines.delay(5000)
        }
    }
    Text(message, color = MaterialTheme.colorScheme.primary)
    val current = photo
    if (current == null) TextButton(onClick = { refresh++ }) { Text("다시 확인") }
    else {
        Image(current.second.asImageBitmap(), "합성 사진", Modifier.fillMaxWidth().height(250.dp))
        Button(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { Results.save(ctx, current.first) }
                    message = "Pictures/SkyGoTo에 저장 완료"
                } catch (e: Exception) { message = "저장 실패 · ${e.message}" }
                finally { saving = false }
            }
        }) { Text("합성 PNG 저장") }
    }
}
