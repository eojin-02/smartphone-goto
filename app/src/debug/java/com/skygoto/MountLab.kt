package com.skygoto

import android.Manifest.permission.*
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.skygoto.core.mount.*
import kotlinx.coroutines.*

class MountLab : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Lab() } }
    }

    @SuppressLint("MissingPermission")
    @Composable
    private fun Lab() {
        val scope = rememberCoroutineScope()
        val devices = remember { mutableStateMapOf<String, Pair<BluetoothDevice, String?>>() }
        var selected by remember { mutableStateOf<BluetoothDevice?>(null) }
        var link by remember { mutableStateOf<BluetoothTransport?>(null) }
        var mount by remember { mutableStateOf<BleMount?>(null) }
        var task by remember { mutableStateOf<Job?>(null) }
        var busy by remember { mutableStateOf(false) }
        var logs by remember { mutableStateOf("") }
        val ready = link?.connected?.collectAsState()?.value == true
        val permissions = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT)
        } else arrayOf(ACCESS_FINE_LOCATION)

        fun log(line: String) {
            scope.launch(Dispatchers.Main) { logs = ("$line\n" + logs).take(16000) }
        }

        fun runTask(block: suspend () -> Unit) {
            if (busy) return
            busy = true
            task = scope.launch {
                try {
                    check(permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                        "검색 권한을 확인하세요"
                    }
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("오류 $e")
                } finally {
                    busy = false
                }
            }
        }

        fun scan() = runTask {
            devices.clear()
            selected = null
            log("10초 검색 시작")
            withTimeoutOrNull(10000) {
                BluetoothTransport.scan(applicationContext).collect { (device, name) ->
                    devices[device.address] = device to (name ?: devices[device.address]?.second)
                }
            }
            log("검색 종료 · ${devices.size}개")
        }

        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (permissions.all { p -> it[p] == true }) scan() else log("권한 거부 · 설정에서 권한을 확인하세요")
        }
        DisposableEffect(Unit) { onDispose { link?.close() } }

        Scaffold { padding ->
            Column(Modifier.padding(padding).padding(12.dp)) {
                Text("BLE 마운트 · " + when {
                    ready -> "연결됨"
                    busy -> "작업 중"
                    else -> "미연결"
                })
                Text("연결 해제는 모터 정지를 보장하지 않습니다.")
                Text(selected?.address ?: "검색 후 장치를 선택하세요")
                Row {
                    Button({ ask.launch(permissions) }, enabled = !busy && !ready) { Text("검색") }
                    Button({
                        val device = selected ?: return@Button
                        runTask {
                            link?.close()
                            val transport = BluetoothTransport(applicationContext, ::log)
                            link = transport
                            transport.connect(device)
                            mount = BleMount(transport, scope)
                        }
                    }, enabled = !busy && !ready && selected != null) { Text("연결") }
                    OutlinedButton({
                        task?.cancel()
                        link?.close()
                        link = null
                        mount = null
                    }) { Text("취소/해제") }
                }
                Row {
                    for (command in listOf(MountProtocol.HELP, MountProtocol.STATUS, MountProtocol.STOP)) {
                        Button({
                            runTask {
                                val client = checkNotNull(link)
                                if (command == MountProtocol.STOP) {
                                    checkNotNull(mount).stop()
                                    log("펌웨어 보고 RPM 0 · 물리 정지 미검증")
                                } else {
                                    val reply = client.request(command)
                                    if (command == MountProtocol.STATUS) {
                                        val s = MountStatusParser.parse(reply)
                                        log("fault RA=${s.ra.fault} DEC=${s.dec.fault} · GOTO active 표시=${s.gotoActive}")
                                    }
                                }
                            }
                        }, enabled = ready && !busy) { Text(command) }
                    }
                }
                if (!ready) {
                    LazyColumn(Modifier.weight(1f)) {
                        items(devices.keys.sorted()) { address ->
                            val entry = devices.getValue(address)
                            TextButton({ selected = entry.first }) {
                                Text("${entry.second ?: "이름 없음"} · $address")
                            }
                        }
                    }
                }
                LazyColumn(Modifier.weight(1f)) { item { Text(logs) } }
            }
        }
    }
}
