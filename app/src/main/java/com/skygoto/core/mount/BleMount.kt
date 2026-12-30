package com.skygoto.core.mount

import com.skygoto.core.MountPort
import com.skygoto.core.MountPosition
import com.skygoto.core.MountState
import com.skygoto.core.RaDec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// A link belongs to exactly one GATT connection. Never reuse it after disconnect.
interface MountLink {
    val connected: StateFlow<Boolean>
    suspend fun request(command: String): String
}

interface FirmwareChecks {
    fun synced(reply: String): Boolean
    fun tracking(reply: String): Boolean
    suspend fun awaitSkyCompletion(link: MountLink, reply: String): Boolean
}

class BleMount(
    private val link: MountLink,
    scope: CoroutineScope,
    private val checks: FirmwareChecks? = null,
) : MountPort {
    private val lock = Mutex()
    private val current = MutableStateFlow(MountState.Disconnected)
    override val state = current.asStateFlow()
    @Volatile private var reference = false
    private var slew: Any? = null

    init {
        require(link.connected.value) { "Connect before creating BleMount" }
        scope.launch {
            link.connected.first { !it }
            reference = false
            current.value = MountState.Disconnected
        }
    }

    val synchronizedToSky get() = reference && link.connected.value

    private suspend fun execute(block: suspend () -> Unit): Result<Unit> = lock.withLock {
        if (slew != null) return@withLock Result.failure(IllegalStateException("Slew pending"))
        try {
            check(link.connected.value) { "BLE disconnected" }
            block()
            check(link.connected.value)
            Result.success(Unit)
        } catch (e: Exception) {
            slew = null
            reference = false
            current.value = MountState.Disconnected
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    private suspend fun send(command: String) = MountStatusParser.checked(link.request(command))

    suspend fun sync(point: RaDec) = execute {
        reference = false
        val reply = send(MountProtocol.sync(point))
        check(checks?.synced(reply) == true) { "Unverified sync: $reply" }
        reference = true
        current.value = MountState.Idle
    }

    override suspend fun goto(target: RaDec): Result<Unit> {
        val token = Any()
        var reply = ""
        val started = execute {
            check(synchronizedToSky) { "Confirmed sync required" }
            reply = send(MountProtocol.sky(target))
            slew = token
            current.value = MountState.Slewing
        }
        if (started.isFailure) return started

        // Release the command lock while waiting so stop can invalidate this slew.
        var completed = false
        try {
            completed = checkNotNull(checks).awaitSkyCompletion(link, reply)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return Result.failure(e)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                lock.withLock {
                    completed = completed && slew === token && link.connected.value
                    if (slew === token) {
                        slew = null
                        if (!completed) reference = false
                        current.value = if (completed) MountState.Tracking else MountState.Disconnected
                    }
                }
            }
        }
        return if (completed) Result.success(Unit)
        else Result.failure(IllegalStateException("Sky completion unconfirmed"))
    }

    override suspend fun startTracking() = execute {
        if (current.value != MountState.Tracking) {
            val reply = send(MountProtocol.TRACK)
            check(checks?.tracking(reply) == true) { "Unverified tracking: $reply" }
            current.value = MountState.Tracking
        }
    }

    override suspend fun correct(dRaArcsec: Double, dDecArcsec: Double) = execute {
        // Provisional software ceiling only. Never transmit uncalibrated sky offsets.
        MountProtocol.correction(dRaArcsec, dDecArcsec, limitArcsec = 60.0)
        error("Axis signs, relative slew completion and tracking restart unverified")
    }

    override suspend fun position(): Result<MountPosition> =
        Result.failure(UnsupportedOperationException("No absolute coordinates or home reference"))

    // Do not queue stop behind a long-running slew verifier.
    override suspend fun stop() = lock.withLock {
        slew = null
        reference = false
        current.value = MountState.Disconnected
        send(MountProtocol.STOP)
        check(MountStatusParser.parse(send(MountProtocol.STATUS)).stationary) {
            "Motor stop unconfirmed"
        }
        current.value = if (link.connected.value) MountState.Stopped else MountState.Disconnected
    }
}
