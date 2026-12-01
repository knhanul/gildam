package kr.co.nuni.gildam.data.diagnostics

import android.os.Debug
import android.os.Process
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 앱 실행 중 주요 상태(화면, 포그라운드/백그라운드, 위치 서비스, GPS 콜백, 지도, 동기화, CPU/메모리)를
 * 가볍게 추적해 비정상 종료(SIGKILL/크래시) 시 원인 파악에 활용합니다.
 * - 위치 좌표·인증 토큰 등 개인정보는 절대 저장하지 않습니다.
 * - 링 버퍼와 최대 크기 제한으로 메모리·디스크 사용을 제한합니다.
 */
object RuntimeDiagnostics {
    private const val MAX_TRANSITIONS = 15
    private const val MAX_EVENTS = 20
    private const val MAX_SNAPSHOT_CHARS = 8 * 1024

    private val lock = Any()
    private val transitions = ArrayDeque<String>(MAX_TRANSITIONS)
    private val lifecycleEvents = ArrayDeque<String>(MAX_EVENTS)

    @Volatile private var snapshotFile: File? = null
    @Volatile private var previousSnapshot: String = ""

    @Volatile private var lastScreen: String = "none"
    @Volatile private var foregroundState: String = "unknown"
    @Volatile private var locationServiceState: String = "STOPPED"
    @Volatile private var gpsCallbackState: String = "UNREGISTERED"
    @Volatile private var mapState: String = "NONE"
    @Volatile private var syncState: String = "IDLE"
    @Volatile private var lastPersistAtMs: Long = 0L

    fun init(storageDir: File) {
        val file = File(storageDir, "runtime_state.snap")
        synchronized(lock) {
            previousSnapshot = if (file.exists()) {
                runCatching { file.readText().take(MAX_SNAPSHOT_CHARS) }.getOrDefault("")
            } else {
                ""
            }
            snapshotFile = file
        }
        recordEvent("APP_INIT")
    }

    fun consumePreviousSnapshot(): String = synchronized(lock) {
        previousSnapshot
    }

    fun setActiveScreen(screen: String) {
        val clean = sanitize(screen)
        if (lastScreen == clean) return
        lastScreen = clean
        recordEvent("SCREEN:$clean")
    }

    fun recordForegroundTransition(isForeground: Boolean) {
        val next = if (isForeground) "FOREGROUND" else "BACKGROUND"
        synchronized(lock) {
            if (foregroundState == next) return
            foregroundState = next
            pushLimited(transitions, MAX_TRANSITIONS, "${timeStr()} $next")
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} APP_$next")
        }
        persistNow(force = true)
    }

    fun setLocationServiceState(state: String) {
        val clean = sanitize(state)
        synchronized(lock) {
            if (locationServiceState == clean) return
            locationServiceState = clean
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} LOC_SVC:$clean")
        }
        persistNow(force = true)
    }

    fun setGpsCallbackState(registered: Boolean) {
        val next = if (registered) "REGISTERED" else "UNREGISTERED"
        synchronized(lock) {
            if (gpsCallbackState == next) return
            gpsCallbackState = next
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} GPS_CB:$next")
        }
        persistNow(force = false)
    }

    fun setMapState(state: String) {
        val clean = sanitize(state)
        synchronized(lock) {
            if (mapState == clean) return
            mapState = clean
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} MAP:$clean")
        }
        persistNow(force = false)
    }

    fun setSyncState(state: String) {
        val clean = sanitize(state)
        synchronized(lock) {
            if (syncState == clean) return
            syncState = clean
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} SYNC:$clean")
        }
        persistNow(force = false)
    }

    fun recordEvent(event: String) {
        val clean = sanitize(event)
        synchronized(lock) {
            pushLimited(lifecycleEvents, MAX_EVENTS, "${timeStr()} $clean")
        }
        persistNow(force = false)
    }

    fun formatCurrentSnapshot(): String {
        val cpuMs = runCatching { Process.getElapsedCpuTime() }.getOrDefault(-1L)
        val rt = Runtime.getRuntime()
        val javaUsedKb = (rt.totalMemory() - rt.freeMemory()) / 1024L
        val javaMaxKb = rt.maxMemory() / 1024L
        val nativeKb = runCatching { Debug.getNativeHeapAllocatedSize() / 1024L }.getOrDefault(-1L)

        val text = synchronized(lock) {
            buildString {
                appendLine("last_screen: $lastScreen")
                appendLine("app_state: $foregroundState")
                appendLine("location_service: $locationServiceState")
                appendLine("gps_callback: $gpsCallbackState")
                appendLine("map_state: $mapState")
                appendLine("sync_state: $syncState")
                appendLine("cpu_elapsed_ms: $cpuMs")
                appendLine("java_heap_kb: $javaUsedKb/$javaMaxKb")
                appendLine("native_heap_kb: $nativeKb")
                appendLine("fg_bg_transitions:")
                if (transitions.isEmpty()) appendLine("  (none)")
                else transitions.forEach { appendLine("  - $it") }
                appendLine("recent_lifecycle_events:")
                if (lifecycleEvents.isEmpty()) appendLine("  (none)")
                else lifecycleEvents.forEach { appendLine("  - $it") }
            }
        }
        return CoordinateScrubber.scrub(text).take(MAX_SNAPSHOT_CHARS)
    }

    private fun persistNow(force: Boolean) {
        val file = snapshotFile ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistAtMs < 2_000L) return
        lastPersistAtMs = now
        val content = formatCurrentSnapshot()
        runCatching { file.writeText(content) }
    }

    private fun pushLimited(deque: ArrayDeque<String>, max: Int, item: String) {
        while (deque.size >= max) deque.removeFirst()
        deque.addLast(item)
    }

    private fun timeStr(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun sanitize(raw: String): String =
        CoordinateScrubber.scrub(raw).replace('\n', ' ').take(80)
}
