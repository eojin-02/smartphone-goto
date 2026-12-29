package com.skygoto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.skygoto.core.RaDec
import com.skygoto.core.data.FileSessionStore
import com.skygoto.core.data.UploadWorker
import com.skygoto.core.session.Progress
import com.skygoto.core.session.SessionMachine
import com.skygoto.core.session.SessionState
import com.skygoto.core.session.Target
import com.skygoto.core.sim.FakeCamera
import com.skygoto.core.sim.FakeSolver
import com.skygoto.core.sim.RealClock
import com.skygoto.core.sim.SimMount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** 화면이 꺼져도 촬영이 멈추지 않게 포그라운드 서비스 안에서 상태 머신을 돌린다 (3.3). */
class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob())
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val name = intent?.getStringExtra(EXTRA_NAME) ?: return START_NOT_STICKY
        val target = Target(
            name,
            RaDec(intent.getDoubleExtra(EXTRA_RA, 0.0), intent.getDoubleExtra(EXTRA_DEC, 0.0)),
            intent.getStringExtra(EXTRA_ID) ?: name,
        )
        startForeground(1, notification("촬영 중", name))
        if (job?.isActive == true) return START_STICKY

        // ponytail: 마운트·카메라가 붙기 전까지 시뮬레이터. 실기 구현도 같은 Port라 여기 한 줄만 바뀐다.
        val clock = RealClock()
        val mount = SimMount(clock)
        val camera = FakeCamera(clock, mount::errorArcsec)
        val solver = FakeSolver(clock, mount::pointing)
        val dir = File(filesDir, "sessions/pending-${java.util.UUID.randomUUID()}")
        val settings = ShotSettings.decode(intent.getStringExtra("settings")) ?: ShotSettings()
        val config = SessionMachine.Config(frames = settings.frames, expSec = settings.seconds,
            iso = settings.iso, timerSeconds = settings.timer, requestedOptions = settings.options)
        val machine = SessionMachine(mount, camera, solver, clock, FileSessionStore(dir), config)
        Holder.machine = machine

        job = scope.launch {
            launch { machine.progress.collect { Holder.progress.value = it } }
            val id = machine.run(target)
            if (id != null) {
                // 세션 디렉터리를 id로 확정하고 업로드 큐에 넣는다
                val finalDir = File(filesDir, "sessions/$id")
                if (!dir.renameTo(finalDir)) {
                    Holder.progress.value = machine.progress.value.copy(
                        state = SessionState.Aborted, message = "촬영 폴더 이동 실패: ${dir.name}"
                    )
                    stopSelf()
                    return@launch
                }
                UploadWorker.enqueue(applicationContext, id, name, target.coords.raDeg, target.coords.decDeg, settings.frames)
            }
            Holder.progress.value = Holder.progress.value.copy(
                state = if (id != null) SessionState.Done else SessionState.Aborted
            )
            stopSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        Holder.machine = null
        super.onDestroy()
    }

    private fun notification(title: String, text: String): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "촬영 세션", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(title).setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true).build()
    }

    /** 화면과 서비스가 같은 세션을 보게 하는 최소 연결. 세션은 동시에 하나뿐이다. */
    object Holder {
        val progress = MutableStateFlow(Progress())
        var machine: SessionMachine? = null
        val state: StateFlow<Progress> get() = progress
    }

    companion object {
        private const val CHANNEL = "goto_capture"
        const val EXTRA_NAME = "name"
        const val EXTRA_ID = "id"
        const val EXTRA_RA = "ra"
        const val EXTRA_DEC = "dec"

        internal fun start(ctx: Context, target: Target, settings: ShotSettings) {
            ctx.startForegroundService(
                Intent(ctx, CaptureService::class.java)
                    .putExtra("settings", settings.json())
                    .putExtra(EXTRA_NAME, target.name)
                    .putExtra(EXTRA_ID, target.id)
                    .putExtra(EXTRA_RA, target.coords.raDeg)
                    .putExtra(EXTRA_DEC, target.coords.decDeg)
            )
        }
    }
}

