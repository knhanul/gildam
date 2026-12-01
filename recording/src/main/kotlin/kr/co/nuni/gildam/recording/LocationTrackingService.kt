package kr.co.nuni.gildam.recording

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kr.co.nuni.gildam.auth.KeystoreTokenStore
import kr.co.nuni.gildam.data.diagnostics.RuntimeDiagnostics
import kr.co.nuni.gildam.data.elevation.ElevationAccumulator
import kr.co.nuni.gildam.data.gpx.GpxExporter
import kr.co.nuni.gildam.data.local.entity.TrackPointEntity
import kr.co.nuni.gildam.data.model.ActivityStatus
import kr.co.nuni.gildam.data.model.TransportType
import kr.co.nuni.gildam.data.prefs.RecordingPrefs
import kr.co.nuni.gildam.data.repository.GildamRepository
import kr.co.nuni.gildam.data.weather.LiveWeatherFetcher
import javax.inject.Inject

/**
 * 화면이 꺼져도 동작하는 location 타입 포그라운드 서비스.
 * - 목표 주기: 약 1초(1,000ms) 간격 수집 (터널/실내/Doze 환경에 따른 흔들림 및 정확도 필터 포함)
 * - Room Write-Ahead Logging 기반 배치 버퍼(5개 포인트 단위) + 일시정지/종료 시 즉시 Flush
 */
@AndroidEntryPoint
class LocationTrackingService : LifecycleService() {

    @Inject lateinit var repository: GildamRepository
    @Inject lateinit var recordingController: RecordingController
    @Inject lateinit var tokenStore: KeystoreTokenStore
    @Inject lateinit var recordingPrefs: RecordingPrefs
    @Inject lateinit var liveWeatherFetcher: LiveWeatherFetcher
    @Inject lateinit var lastKnownLocationProvider: LastKnownLocationProvider

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var sensorManager: SensorManager? = null
    private var pressureSensor: Sensor? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var pressureRegistered: Boolean = false
    private val elevationLock = Any()
    private var elevationAccumulator: ElevationAccumulator = ElevationAccumulator(hasBarometer = false)

    private var timerJob: Job? = null
    private var weatherJob: Job? = null
    private var flushJob: Job? = null
    private val dbMutex = Mutex()
    private var locationUpdatesRegistered: Boolean = false
    private var isStartingOrResuming: Boolean = false
    private var isStopping: Boolean = false

    private var activeActivityId: String? = null
    private var transportType: TransportType = TransportType.WALK
    private var isPaused: Boolean = false
    private var markNextPointAsPauseBoundary: Boolean = false

    private var startTimestampMs: Long = 0L
    private var accumulatedPauseMs: Long = 0L
    private var accumulatedGapMs: Long = 0L
    private var pauseStartedAtMs: Long = 0L
    private var movingDurationMs: Long = 0L

    private var lastMovementAtMs: Long = 0L
    private var autoStopCycleStartedAtMs: Long = 0L
    private var autoStopCyclePauseMs: Long = 0L
    private var warningShownAtMs: Long? = null
    private var warnedReason: StopReason? = null

    private var totalDistanceMeters: Double = 0.0
    private var maxSpeedMps: Float = 0f
    @Volatile private var elevationGainMeters: Float = 0f
    @Volatile private var elevationLossMeters: Float = 0f
    @Volatile private var currentlyMoving: Boolean = false
    private var pointSequence: Int = 0
    private var lastValidLocation: Location? = null

    private val pendingRoomBuffer = mutableListOf<TrackPointEntity>()

    /** 화면용 경로 (점이 들어올 때마다 조금씩 줄임, 원본 전체를 복사하지 않음) */
    private var liveTrack = LiveTrackSimplifier()

    /** 알림은 내용이 바뀌고 최소 간격이 지났을 때만 다시 올림 */
    private var lastNotificationKey: String? = null
    private var lastNotificationAtMs: Long = 0L

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (location in result.locations) {
                onNewLocationReceived(location)
            }
        }
    }

    private val pressureListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_PRESSURE || event.values.isEmpty()) return
            if (isPaused || activeActivityId == null) return
            val hpa = event.values[0]
            if (!hpa.isFinite() || hpa <= 0f) return
            val altM = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hpa)
            val movingNow = currentlyMoving && (System.currentTimeMillis() - lastMovementAtMs) <= RECENT_MOVEMENT_WINDOW_MS
            var changed = false
            var newGain = 0f
            var newLoss = 0f
            synchronized(elevationLock) {
                val prevG = elevationAccumulator.gainM
                val prevL = elevationAccumulator.lossM
                elevationAccumulator.onBarometerAltitude(altM, moving = movingNow)
                newGain = elevationAccumulator.gainM
                newLoss = elevationAccumulator.lossM
                if (newGain != prevG || newLoss != prevL) {
                    elevationGainMeters = newGain
                    elevationLossMeters = newLoss
                    changed = true
                }
            }
            if (changed) {
                recordingController.updateState { it.copy(elevationGainM = newGain, elevationLossM = newLoss) }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        sensorManager = getSystemService(SensorManager::class.java)
        pressureSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PRESSURE)
        createNotificationChannel()
    }

    override fun onDestroy() {
        removeLocationUpdatesIfNeeded()
        timerJob?.cancel()
        timerJob = null
        weatherJob?.cancel()
        weatherJob = null
        flushJob?.cancel()
        flushJob = null
        unregisterPressureSensor()
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        RuntimeDiagnostics.setLocationServiceState("DESTROYED")
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) {
            // START_STICKY 로 OS가 서비스를 재시작한 경우: 진행 중인 RECORDING 만 복구하고 아니면 종료
            if (activeActivityId == null && !isStartingOrResuming && !isStopping) {
                lifecycleScope.launch {
                    val active = repository.getActiveRecording()
                    if (active != null && active.status == ActivityStatus.RECORDING) {
                        resumeExistingTracking(active.id)
                    } else {
                        stopSelf()
                    }
                }
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START -> {
                val typeName = intent.getStringExtra(EXTRA_TRANSPORT_TYPE) ?: TransportType.WALK.name
                val title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.rec_default_title)
                startTracking(TransportType.valueOf(typeName), title)
            }
            ACTION_RESUME_EXISTING -> {
                val activityId = intent.getStringExtra(EXTRA_ACTIVITY_ID)
                if (!activityId.isNullOrBlank()) {
                    resumeExistingTracking(activityId)
                }
            }
            ACTION_PAUSE -> pauseTracking()
            ACTION_RESUME -> resumeTracking()
            ACTION_CONTINUE_RECORDING -> continueRecordingAfterWarning()
            ACTION_STOP -> {
                val reasonName = intent.getStringExtra(EXTRA_STOP_REASON)
                val reason = StopReason.entries.firstOrNull { it.name == reasonName } ?: StopReason.MANUAL
                stopTracking(reason)
            }
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startTracking(type: TransportType, title: String) {
        if (activeActivityId != null || isStartingOrResuming || isStopping) return
        isStartingOrResuming = true
        val now = System.currentTimeMillis()
        transportType = type
        isPaused = false
        startTimestampMs = now
        accumulatedPauseMs = 0L
        accumulatedGapMs = 0L
        pauseStartedAtMs = 0L
        movingDurationMs = 0L
        lastMovementAtMs = now
        autoStopCycleStartedAtMs = now
        autoStopCyclePauseMs = 0L
        warningShownAtMs = null
        warnedReason = null
        totalDistanceMeters = 0.0
        maxSpeedMps = 0f
        elevationGainMeters = 0f
        elevationLossMeters = 0f
        currentlyMoving = false
        synchronized(elevationLock) {
            elevationAccumulator = ElevationAccumulator(hasBarometer = pressureSensor != null)
        }
        pointSequence = 0
        lastValidLocation = null
        liveTrack = LiveTrackSimplifier()
        cancelAutoStopAlertNotification()

        val notification = buildOngoingNotification(distanceKm = 0.0, elapsedSec = 0L, paused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        lifecycleScope.launch {
            try {
                val activity = dbMutex.withLock {
                    repository.createNewRecording(
                        title = title,
                        transportType = type,
                        currentUserId = tokenStore.getNuniUserId()
                    )
                }
                activeActivityId = activity.id
                val initialWeather = liveWeatherFetcher.recentCached()?.let { (w, atMs) ->
                    LiveWeatherState(weather = w, fetchedAtEpochMs = atMs)
                } ?: LiveWeatherState()
                recordingController.updateState {
                    LiveRecordingState(
                        isRecording = true,
                        isPaused = false,
                        activeActivityId = activity.id,
                        transportType = type,
                        liveWeather = initialWeather
                    )
                }
                registerPressureSensor()
                requestLocationUpdatesIfNeeded()
                RuntimeDiagnostics.setLocationServiceState("RECORDING")
                startTimerLoop()
                startWeatherLoop()
            } finally {
                isStartingOrResuming = false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun resumeExistingTracking(activityId: String) {
        if (activeActivityId != null || isStartingOrResuming || isStopping) return
        isStartingOrResuming = true
        cancelAutoStopAlertNotification()

        val initialNotification = buildOngoingNotification(distanceKm = 0.0, elapsedSec = 0L, paused = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        lifecycleScope.launch {
            try {
                val activity = dbMutex.withLock { repository.getActivityById(activityId) } ?: run {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return@launch
                }
            val savedPoints = repository.getTrackPoints(activityId)
            val maxSeq = repository.getMaxTrackPointSeq(activityId)
            // 화면용 경로는 백그라운드에서 줄여 둠 (기록 id 를 정하기 전이라 그동안 들어온 위치는 무시됨)
            val restoredTrack = withContext(Dispatchers.Default) {
                LiveTrackSimplifier().apply {
                    savedPoints.forEach { pt ->
                        add(LatLonPoint(pt.latitude, pt.longitude, pt.altitudeMeters, pt.isPauseBoundary))
                    }
                }
            }
            val restoredLast = savedPoints.lastOrNull()?.let { LatLonPoint(it.latitude, it.longitude, it.altitudeMeters, it.isPauseBoundary) }
            val restoredEle = withContext(Dispatchers.Default) {
                val initialLoss = activity.elevationLossMeters?.takeIf { it >= 0f }
                    ?: ElevationAccumulator.computeFromTrackPoints(savedPoints)?.second
                    ?: 0f
                activity.elevationGainMeters to initialLoss
            }
            val now = System.currentTimeMillis()

            liveTrack = restoredTrack
            activeActivityId = activity.id
            transportType = activity.transportType
            isPaused = false
            pauseStartedAtMs = 0L
            startTimestampMs = activity.startedAtEpochMs
            pointSequence = maxSeq
            totalDistanceMeters = activity.distanceMeters
            movingDurationMs = activity.movingDurationMs
            maxSpeedMps = activity.maxSpeedMps
            elevationGainMeters = restoredEle.first
            elevationLossMeters = restoredEle.second
            currentlyMoving = false
            synchronized(elevationLock) {
                elevationAccumulator = ElevationAccumulator(
                    hasBarometer = pressureSensor != null,
                    initialGainM = elevationGainMeters,
                    initialLossM = elevationLossMeters
                ).also { it.resetSegment() }
            }

            val lastPt = savedPoints.lastOrNull()
            lastValidLocation = lastPt?.let { pt ->
                Location("room_restored").apply {
                    latitude = pt.latitude
                    longitude = pt.longitude
                    time = pt.recordedAtEpochMs
                    pt.altitudeMeters?.let { altitude = it.toDouble() }
                }
            }

            val lastRecordedAt = lastPt?.recordedAtEpochMs ?: activity.updatedAtEpochMs
            val priorPauseMs = ((lastRecordedAt - activity.startedAtEpochMs) - activity.totalDurationMs).coerceAtLeast(0L)
            accumulatedPauseMs = priorPauseMs
            accumulatedGapMs = (now - lastRecordedAt).coerceAtLeast(0L)

            // 재개 후 첫 점에 구간 경계를 표시해 끊긴 구간이 직선으로 이어지지 않게 함
            markNextPointAsPauseBoundary = true

            lastMovementAtMs = now
            autoStopCycleStartedAtMs = now
            autoStopCyclePauseMs = 0L
            warningShownAtMs = null
            warnedReason = null

            val activeElapsed = (now - startTimestampMs - accumulatedPauseMs - accumulatedGapMs).coerceAtLeast(0L)

            val initialWeather = liveWeatherFetcher.recentCached()?.let { (w, atMs) ->
                LiveWeatherState(weather = w, fetchedAtEpochMs = atMs)
            } ?: LiveWeatherState()

            recordingController.updateState {
                LiveRecordingState(
                    isRecording = true,
                    isPaused = false,
                    activeActivityId = activity.id,
                    transportType = activity.transportType,
                    elapsedTotalMs = activeElapsed,
                    elapsedMovingMs = movingDurationMs,
                    distanceMeters = totalDistanceMeters,
                    currentSpeedMps = 0f,
                    movingAvgSpeedMps = activity.movingAvgSpeedMps,
                    maxSpeedMps = maxSpeedMps,
                    elevationGainM = elevationGainMeters,
                    elevationLossM = elevationLossMeters,
                    liveWeather = initialWeather,
                    currentLocation = restoredLast,
                    liveTrackPoints = restoredTrack.snapshot(),
                    liveTrackPointCount = restoredTrack.rawCount,
                    isGpsSignalWeak = false
                )
            }
                registerPressureSensor()
                requestLocationUpdatesIfNeeded()
                RuntimeDiagnostics.setLocationServiceState("RECORDING")
                dbMutex.withLock { persistProgress(ActivityStatus.RECORDING) }
                updateNotification(force = true)
                startTimerLoop()
                startWeatherLoop()
            } finally {
                isStartingOrResuming = false
            }
        }
    }

    private fun pauseTracking() {
        if (isPaused || activeActivityId == null || isStopping) return
        isPaused = true
        currentlyMoving = false
        pauseStartedAtMs = System.currentTimeMillis()
        markNextPointAsPauseBoundary = true
        // 일시정지 중에는 불필요한 1초 고정밀 GPS 폴링을 중단해 배터리·CPU 소모를 줄임
        removeLocationUpdatesIfNeeded()
        RuntimeDiagnostics.setLocationServiceState("PAUSED")
        unregisterPressureSensor()
        synchronized(elevationLock) {
            // resetSegment 가 남은 오르막·내리막을 마무리한 뒤 필터를 비움
            elevationAccumulator.resetSegment()
            elevationGainMeters = elevationAccumulator.gainM
            elevationLossMeters = elevationAccumulator.lossM
        }

        lifecycleScope.launch {
            dbMutex.withLock {
                flushPointBufferToRoom()
                persistProgress(ActivityStatus.PAUSED)
            }
        }
        recordingController.updateState { it.copy(isPaused = true, currentSpeedMps = 0f) }
        updateNotification(force = true)
    }

    private fun resumeTracking() {
        if (!isPaused || activeActivityId == null || isStopping) return
        val now = System.currentTimeMillis()
        isPaused = false
        currentlyMoving = false
        if (pauseStartedAtMs > 0L) {
            val pausedDelta = (now - pauseStartedAtMs).coerceAtLeast(0L)
            accumulatedPauseMs += pausedDelta
            autoStopCyclePauseMs += pausedDelta
            pauseStartedAtMs = 0L
        }
        // 재개 직후 오래 멈춤 경고가 즉시 뜨지 않도록 현재 시각으로 갱신
        lastMovementAtMs = now
        synchronized(elevationLock) { elevationAccumulator.resetSegment() }
        registerPressureSensor()
        requestLocationUpdatesIfNeeded()
        RuntimeDiagnostics.setLocationServiceState("RECORDING")
        recordingController.updateState { it.copy(isPaused = false) }
        updateNotification(force = true)
    }

    private fun continueRecordingAfterWarning() {
        if (activeActivityId == null) return
        val now = System.currentTimeMillis()
        warningShownAtMs = null
        warnedReason = null
        lastMovementAtMs = now
        autoStopCycleStartedAtMs = now
        autoStopCyclePauseMs = 0L
        cancelAutoStopAlertNotification()
    }

    private fun stopTracking(reason: StopReason = StopReason.MANUAL) {
        if (isStopping) return
        val finishingId = activeActivityId ?: run {
            stopSelf()
            return
        }
        isStopping = true
        RuntimeDiagnostics.setLocationServiceState("STOPPING")
        removeLocationUpdatesIfNeeded()
        unregisterPressureSensor()
        timerJob?.cancel()
        timerJob = null
        weatherJob?.cancel()
        weatherJob = null
        cancelAutoStopAlertNotification()

        lifecycleScope.launch {
            try {
                dbMutex.withLock {
                    if (reason == StopReason.IDLE) {
                        val cutoffMs = lastMovementAtMs + AutoStopPolicy.LAST_MOVEMENT_TAIL_MS
                        synchronized(pendingRoomBuffer) {
                            pendingRoomBuffer.removeAll { it.recordedAtEpochMs > cutoffMs }
                        }
                        flushPointBufferToRoom()
                        repository.deleteTrackPointsAfter(finishingId, cutoffMs)
                        val remainingPoints = repository.getTrackPoints(finishingId)
                        val stats = StopTruncation.truncateForIdleStop(
                            points = remainingPoints,
                            startedAtMs = startTimestampMs,
                            accumulatedPauseMs = accumulatedPauseMs + accumulatedGapMs,
                            lastMovementAtMs = lastMovementAtMs
                        )
                        totalDistanceMeters = stats.distanceMeters
                        movingDurationMs = stats.movingDurationMs
                        maxSpeedMps = stats.maxSpeedMps
                        elevationGainMeters = stats.elevationGainMeters
                        elevationLossMeters = stats.elevationLossMeters ?: elevationLossMeters
                        repository.updateRecordingProgress(
                            activityId = finishingId,
                            status = ActivityStatus.COMPLETED,
                            totalDurationMs = stats.totalDurationMs,
                            movingDurationMs = stats.movingDurationMs,
                            distanceMeters = stats.distanceMeters,
                            avgSpeedMps = stats.avgSpeedMps,
                            movingAvgSpeedMps = stats.movingAvgSpeedMps,
                            maxSpeedMps = stats.maxSpeedMps,
                            elevationGainMeters = elevationGainMeters,
                            elevationLossMeters = elevationLossMeters,
                            endedAtEpochMs = stats.endedAtEpochMs
                        )
                    } else {
                        synchronized(elevationLock) {
                            elevationAccumulator.finish()
                            elevationGainMeters = elevationAccumulator.gainM
                            elevationLossMeters = elevationAccumulator.lossM
                        }
                        flushPointBufferToRoom()
                        persistProgress(ActivityStatus.COMPLETED)
                    }
                }
                activeActivityId = null
                recordingController.finishState()
                runCatching { repository.resolveActivityPlaces(finishingId) }
            } finally {
                isStopping = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun onNewLocationReceived(location: Location) {
        val currentActivityId = activeActivityId ?: return
        if (isPaused) return

        // 수평 정확도가 30m보다 나쁜 경우(터널 진입 직후 등) 신호 미약 배너만 켜고 노이즈 좌표는 스킵
        if (location.hasAccuracy() && location.accuracy > 30f) {
            recordingController.updateState { it.copy(isGpsSignalWeak = true) }
            return
        }

        val prev = lastValidLocation
        var deltaMeters = 0.0
        var computedSpeedMps = if (location.hasSpeed()) location.speed else 0f

        if (prev != null && !markNextPointAsPauseBoundary) {
            deltaMeters = GpxExporter.haversineMeters(
                prev.latitude, prev.longitude,
                location.latitude, location.longitude
            )
            val deltaSec = ((location.time - prev.time).coerceAtLeast(500L)) / 1000.0
            val impliedSpeed = (deltaMeters / deltaSec).toFloat()

            // 비현실적인 GPS 점프(스파이더웹 드리프트) 필터링
            if (impliedSpeed > transportType.maxRealisticSpeedMps) {
                return
            }
            if (!location.hasSpeed()) {
                computedSpeedMps = impliedSpeed
            }

            // 정지 드리프트 방지: 0.8m 이상 실제 이동했을 때만 거리 누적
            if (deltaMeters >= AutoStopPolicy.MIN_MOVEMENT_METERS) {
                totalDistanceMeters += deltaMeters
                movingDurationMs += (location.time - prev.time).coerceIn(0L, 5000L)
                lastMovementAtMs = location.time
                if (warnedReason == StopReason.IDLE) {
                    warningShownAtMs = null
                    warnedReason = null
                    cancelAutoStopAlertNotification()
                }
            } else {
                if (computedSpeedMps >= AutoStopPolicy.IDLE_SPEED_MPS) {
                    lastMovementAtMs = location.time
                }
                computedSpeedMps = 0f
            }
        }

        val isMovingNow = computedSpeedMps >= ElevationAccumulator.MIN_MOVING_SPEED_MPS ||
            (prev != null && !markNextPointAsPauseBoundary && deltaMeters >= AutoStopPolicy.MIN_MOVEMENT_METERS)
        currentlyMoving = isMovingNow

        synchronized(elevationLock) {
            if (markNextPointAsPauseBoundary) {
                elevationAccumulator.resetSegment()
            }
            elevationAccumulator.updateMoving(isMovingNow)
            if (location.hasAltitude()) {
                val vertAcc = if (location.hasVerticalAccuracy()) location.verticalAccuracyMeters else null
                elevationAccumulator.onGpsAltitude(location.altitude, vertAcc, moving = isMovingNow)
            }
            elevationGainMeters = elevationAccumulator.gainM
            elevationLossMeters = elevationAccumulator.lossM
        }

        lastValidLocation = location
        if (computedSpeedMps > maxSpeedMps) {
            maxSpeedMps = computedSpeedMps
        }

        val movingAvgMps = if (movingDurationMs > 1000L) {
            (totalDistanceMeters / (movingDurationMs / 1000.0)).toFloat()
        } else {
            0f
        }

        pointSequence += 1
        val entity = TrackPointEntity(
            activityId = currentActivityId,
            seq = pointSequence,
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeMeters = if (location.hasAltitude()) location.altitude.toFloat() else null,
            speedMps = computedSpeedMps,
            bearing = if (location.hasBearing()) location.bearing else null,
            horizontalAccuracyMeters = location.accuracy,
            recordedAtEpochMs = location.time,
            isPauseBoundary = markNextPointAsPauseBoundary
        )
        markNextPointAsPauseBoundary = false

        val shouldFlush = synchronized(pendingRoomBuffer) {
            pendingRoomBuffer.add(entity)
            pendingRoomBuffer.size >= 5
        }
        if (shouldFlush && flushJob?.isActive != true) {
            flushJob = lifecycleScope.launch {
                dbMutex.withLock {
                    flushPointBufferToRoom()
                    persistProgress(ActivityStatus.RECORDING)
                }
            }
        }

        val newLatLon = LatLonPoint(
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeMeters = entity.altitudeMeters,
            isPauseBoundary = entity.isPauseBoundary
        )
        val movementBearing: Float? = when {
            location.hasBearing() -> ((location.bearing % 360f) + 360f) % 360f
            prev != null && deltaMeters >= 0.8 -> ((prev.bearingTo(location) % 360f) + 360f) % 360f
            else -> null
        }
        // 원본 전체를 복사하지 않고 화면용 경로에 점 하나만 더함 (꼬리만 가끔 줄임)
        liveTrack.add(newLatLon)
        val displayTrack = liveTrack.snapshot()
        val rawCount = liveTrack.rawCount
        recordingController.updateState { state ->
            state.copy(
                distanceMeters = totalDistanceMeters,
                currentSpeedMps = computedSpeedMps,
                movingAvgSpeedMps = movingAvgMps,
                maxSpeedMps = maxSpeedMps,
                elevationGainM = elevationGainMeters,
                elevationLossM = elevationLossMeters,
                currentBearingDeg = movementBearing ?: state.currentBearingDeg,
                currentLocation = newLatLon,
                liveTrackPoints = displayTrack,
                liveTrackPointCount = rawCount,
                isGpsSignalWeak = false
            )
        }
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive && activeActivityId != null) {
                if (!isPaused) {
                    val now = System.currentTimeMillis()
                    val activeElapsed = (now - startTimestampMs - accumulatedPauseMs - accumulatedGapMs).coerceAtLeast(0L)
                    recordingController.updateState {
                        it.copy(
                            elapsedTotalMs = activeElapsed,
                            elapsedMovingMs = movingDurationMs
                        )
                    }
                    updateNotification()

                    val maxDurationMs = recordingPrefs.maxDurationMs.first()
                    val idleLimitMs = recordingPrefs.idleLimitMs.first()
                    val graceMs = recordingPrefs.graceMs.first()
                    val decision = AutoStopPolicy.decide(
                        AutoStopInput(
                            nowMs = now,
                            startedAtMs = autoStopCycleStartedAtMs,
                            accumulatedPauseMs = autoStopCyclePauseMs,
                            lastMovementAtMs = lastMovementAtMs,
                            isPaused = isPaused,
                            maxDurationMs = maxDurationMs,
                            idleLimitMs = idleLimitMs,
                            graceMs = graceMs,
                            warningShownAtMs = warningShownAtMs
                        )
                    )
                    when (decision) {
                        is AutoStopDecision.None -> Unit
                        is AutoStopDecision.Warn -> {
                            if (warningShownAtMs == null) {
                                warningShownAtMs = now
                                warnedReason = decision.reason
                                showAutoStopAlertNotification(
                                    reason = decision.reason,
                                    maxDurationMs = maxDurationMs,
                                    idleLimitMs = idleLimitMs,
                                    graceMs = graceMs
                                )
                            }
                        }
                        is AutoStopDecision.Stop -> {
                            stopTracking(decision.reason)
                            break
                        }
                    }
                }
                delay(1000L)
            }
        }
    }

    /** 기압 센서 등록 (전용 백그라운드 HandlerThread, SENSOR_DELAY_NORMAL). 센서가 없는 기기는 조용히 건너뜀. */
    @SuppressLint("MissingPermission")
    private fun requestLocationUpdatesIfNeeded() {
        if (locationUpdatesRegistered) return
        // 약 1초 주기 고정밀 위치 요청 (현실적 배터리·스케줄링 허용폭 800ms ~ 2500ms 설정)
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(800L)
            .setMaxUpdateDelayMillis(2500L)
            .setWaitForAccurateLocation(false)
            .build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )
        locationUpdatesRegistered = true
        RuntimeDiagnostics.setGpsCallbackState(true)
    }

    private fun removeLocationUpdatesIfNeeded() {
        if (!locationUpdatesRegistered) return
        fusedLocationClient.removeLocationUpdates(locationCallback)
        locationUpdatesRegistered = false
        RuntimeDiagnostics.setGpsCallbackState(false)
    }

    private fun registerPressureSensor() {
        val mgr = sensorManager ?: return
        val sensor = pressureSensor ?: return
        if (pressureRegistered) return
        val handler = sensorHandler ?: run {
            val thread = HandlerThread("gildam-barometer").apply { start() }
            sensorThread = thread
            Handler(thread.looper).also { sensorHandler = it }
        }
        pressureRegistered = mgr.registerListener(
            pressureListener,
            sensor,
            SensorManager.SENSOR_DELAY_NORMAL,
            handler
        )
    }

    private fun unregisterPressureSensor() {
        if (!pressureRegistered) return
        sensorManager?.unregisterListener(pressureListener)
        pressureRegistered = false
    }

    /**
     * 기록 중 날씨 조회 루프:
     * - 시작 시 1회, 이후 30분마다 백그라운드(IO)에서 /gildam-api/v1/weather/now 호출.
     * - 실패·오프라인·미로그인 시 조용히 백오프 재시도(최대 다음 주기 30분까지)하며 로그에 좌표를 남기지 않음.
     */
    private fun startWeatherLoop() {
        weatherJob?.cancel()
        weatherJob = lifecycleScope.launch(Dispatchers.IO) {
            var consecutiveFailures = 0
            while (isActive && activeActivityId != null) {
                val targetLoc = resolveLiveWeatherLocation()
                if (targetLoc == null) {
                    // 첫 GPS 좌표가 잡힐 때까지 짧게 대기
                    delay(5_000L)
                    continue
                }
                val fetched = runCatching {
                    liveWeatherFetcher.fetchLive(targetLoc.latitude, targetLoc.longitude)
                }.getOrNull()

                if (fetched != null) {
                    consecutiveFailures = 0
                    val (weather, atMs) = fetched
                    recordingController.updateState {
                        it.copy(liveWeather = LiveWeatherState(weather = weather, fetchedAtEpochMs = atMs))
                    }
                    activeActivityId?.let { actId ->
                        runCatching { repository.saveWeatherSnapshotIfAbsent(actId, weather) }
                    }
                    delay(LiveWeatherPollScheduler.nextDelayAfterSuccessMs())
                } else {
                    consecutiveFailures += 1
                    delay(LiveWeatherPollScheduler.nextDelayAfterFailureMs(consecutiveFailures))
                }
            }
        }
    }

    private suspend fun resolveLiveWeatherLocation(): LatLonPoint? {
        val state = recordingController.liveState.value
        state.currentLocation?.let { return it }
        lastValidLocation?.let { return LatLonPoint(it.latitude, it.longitude) }
        state.lastFinishedLocation?.let { return it }
        return runCatching { lastKnownLocationProvider.lastLocation() }.getOrNull()
    }

    private suspend fun flushPointBufferToRoom() {
        val batch = synchronized(pendingRoomBuffer) {
            if (pendingRoomBuffer.isEmpty()) return
            val copy = pendingRoomBuffer.toList()
            pendingRoomBuffer.clear()
            copy
        }
        repository.insertTrackPointsBatch(batch)
    }

    private suspend fun persistProgress(status: ActivityStatus) {
        val id = activeActivityId ?: return
        val state = recordingController.liveState.value
        val avgSpeed = if (state.elapsedTotalMs > 1000L) {
            (totalDistanceMeters / (state.elapsedTotalMs / 1000.0)).toFloat()
        } else 0f

        repository.updateRecordingProgress(
            activityId = id,
            status = status,
            totalDurationMs = state.elapsedTotalMs,
            movingDurationMs = movingDurationMs,
            distanceMeters = totalDistanceMeters,
            avgSpeedMps = avgSpeed,
            movingAvgSpeedMps = state.movingAvgSpeedMps,
            maxSpeedMps = maxSpeedMps,
            elevationGainMeters = elevationGainMeters,
            elevationLossMeters = elevationLossMeters
        )
    }

    /**
     * 진행 알림 갱신. 표시 내용(거리·시간·일시정지)이 바뀌었고 마지막 갱신 뒤 [NOTIFICATION_MIN_INTERVAL_MS] 가 지났을 때만 올림.
     * 일시정지·재개처럼 상태가 바뀐 순간은 [force] 로 바로 올림.
     */
    private fun updateNotification(force: Boolean = false) {
        val state = recordingController.liveState.value
        val distanceKm = state.distanceMeters / 1000.0
        val elapsedSec = state.elapsedTotalMs / 1000L
        val key = String.format(java.util.Locale.ROOT, "%.2f|%d|%b", distanceKm, elapsedSec, isPaused)
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && (key == lastNotificationKey || now - lastNotificationAtMs < NOTIFICATION_MIN_INTERVAL_MS)) return
        lastNotificationKey = key
        lastNotificationAtMs = now
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(
            NOTIFICATION_ID,
            buildOngoingNotification(
                distanceKm = distanceKm,
                elapsedSec = elapsedSec,
                paused = isPaused
            )
        )
    }

    private fun buildOngoingNotification(
        distanceKm: Double,
        elapsedSec: Long,
        paused: Boolean
    ): Notification {
        val hours = elapsedSec / 3600
        val minutes = (elapsedSec % 3600) / 60
        val seconds = elapsedSec % 60
        val timeText = String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
        val distText = String.format(java.util.Locale.ROOT, "%.2f km", distanceKm)
        val statusPrefix = getString(if (paused) R.string.rec_notif_paused else R.string.rec_notif_recording)

        val toggleIntent = Intent(this, LocationTrackingService::class.java).apply {
            action = if (paused) ACTION_RESUME else ACTION_PAUSE
        }
        val togglePendingIntent = PendingIntent.getService(
            this,
            101,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(getString(R.string.rec_notif_title, statusPrefix, distText))
            .setContentText(getString(R.string.rec_notif_text, timeText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(if (paused) R.string.rec_action_resume else R.string.rec_action_pause),
                togglePendingIntent
            )
            .build()
    }

    private fun showAutoStopAlertNotification(
        reason: StopReason,
        maxDurationMs: Long?,
        idleLimitMs: Long?,
        graceMs: Long
    ) {
        val graceMinutes = (graceMs / AutoStopPolicy.MINUTE_MS).coerceAtLeast(1L)
        val contentText = when (reason) {
            StopReason.IDLE -> {
                val idleMinutes = ((idleLimitMs ?: AutoStopPolicy.DEFAULT_IDLE_LIMIT_MS) / AutoStopPolicy.MINUTE_MS).coerceAtLeast(1L)
                getString(R.string.rec_alert_idle, minutesText(idleMinutes), minutesText(graceMinutes))
            }
            StopReason.MAX_DURATION -> {
                val maxHours = ((maxDurationMs ?: AutoStopPolicy.DEFAULT_MAX_DURATION_MS) / AutoStopPolicy.HOUR_MS).coerceAtLeast(1L)
                getString(R.string.rec_alert_max, resources.getQuantityString(R.plurals.rec_hours, maxHours.toInt(), maxHours.toInt()), minutesText(graceMinutes))
            }
            StopReason.MANUAL -> return
        }

        val continueIntent = Intent(this, LocationTrackingService::class.java).apply {
            action = ACTION_CONTINUE_RECORDING
        }
        val continuePendingIntent = PendingIntent.getService(
            this,
            102,
            continueIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, LocationTrackingService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_STOP_REASON, reason.name)
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            103,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alertNotification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.rec_alert_title))
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_media_play, getString(R.string.rec_alert_continue), continuePendingIntent)
            .addAction(android.R.drawable.ic_delete, getString(R.string.rec_alert_stop), stopPendingIntent)
            .build()

        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(ALERT_NOTIFICATION_ID, alertNotification)
    }

    private fun minutesText(m: Long): String = resources.getQuantityString(R.plurals.rec_minutes, m.toInt(), m.toInt())

    private fun cancelAutoStopAlertNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(ALERT_NOTIFICATION_ID)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.rec_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.rec_channel_desc)
            }
            manager.createNotificationChannel(channel)

            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.rec_alert_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.rec_alert_channel_desc)
            }
            manager.createNotificationChannel(alertChannel)
        }
    }

    companion object {
        const val CHANNEL_ID = "gildam_location_recording_channel"
        const val ALERT_CHANNEL_ID = "gildam_recording_alert_channel"
        const val NOTIFICATION_ID = 4100
        /** 진행 알림 최소 갱신 간격 */
        const val NOTIFICATION_MIN_INTERVAL_MS = 5_000L
        const val ALERT_NOTIFICATION_ID = 4101

        const val ACTION_START = "kr.co.nuni.gildam.recording.ACTION_START"
        const val ACTION_RESUME_EXISTING = "kr.co.nuni.gildam.recording.ACTION_RESUME_EXISTING"
        const val ACTION_PAUSE = "kr.co.nuni.gildam.recording.ACTION_PAUSE"
        const val ACTION_RESUME = "kr.co.nuni.gildam.recording.ACTION_RESUME"
        const val ACTION_STOP = "kr.co.nuni.gildam.recording.ACTION_STOP"
        const val ACTION_CONTINUE_RECORDING = "kr.co.nuni.gildam.recording.ACTION_CONTINUE_RECORDING"

        const val EXTRA_TRANSPORT_TYPE = "extra_transport_type"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_ACTIVITY_ID = "extra_activity_id"
        const val EXTRA_STOP_REASON = "extra_stop_reason"
        private const val RECENT_MOVEMENT_WINDOW_MS = 6_000L
    }
}
