package tw.oktomy.jpspeed

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

data class WarnOptions(
    val radiusM: Double = 800.0,
    val aheadOnly: Boolean = true,
    val voiceEnabled: Boolean = true,
    val beepEnabled: Boolean = true,
    val includeRemoved: Boolean = false,
)

data class RouteState(
    val destination: Place,
    val route: DrivingRoute,
    val index: RouteIndex,
    val hits: List<RouteHit>,
    val progress: Along? = null,
)

data class Snap(
    val active: Boolean = false,
    val demo: Boolean = false,
    val overlayVisible: Boolean = false,
    val speedKph: Double? = null,
    val overLimit: Boolean = false,
    val accuracyM: Float? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val headline: String = "還沒開始",
    val detail: String = "尚未定位",
    val road: String = "",
    val hot: Boolean = false,
    val note: String = "尚未開始。資料在這支 App 裡。",
    val routeAheadCount: Int? = null,
)

class WarnService : Service() {
    inner class LocalBinder : Binder() {
        val service: WarnService get() = this@WarnService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val audio = Executors.newSingleThreadExecutor()
    private val listeners = LinkedHashSet<(Snap) -> Unit>()
    private val overlay by lazy { OverlayHud(this, onClose = { hideOverlay() }) }
    private val alertTracker = AlertTracker()
    private val utteranceSeq = AtomicInteger(0)

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady = false
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusReleaseTask: Runnable? = null

    private var wake: PowerManager.WakeLock? = null
    private var gps: LocationManager? = null
    private var gpsOn = false
    private var foreground = false
    private var demo = false
    private var demoTask: Runnable? = null

    private var options = WarnOptions()
    @Volatile
    var routeState: RouteState? = null
        private set

    private var lastFixLat: Double? = null
    private var lastFixLon: Double? = null
    private var lastFixMs: Long = 0L
    private var lastSnap = Snap()
    private var lastNotice = ""

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!demo) onGps(location)
        }

        override fun onProviderEnabled(provider: String) {}

        override fun onProviderDisabled(provider: String) {
            if (provider == LocationManager.GPS_PROVIDER && gpsOn && !demo) {
                publish(lastSnap.copy(note = "手機定位已關閉，請重新開啟 GPS。"))
            }
        }

        @Deprecated("Legacy location callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    override fun onCreate() {
        super.onCreate()
        options = loadOptions(this)
        Cameras.loadAsync(applicationContext)
        audioManager = getSystemService(AudioManager::class.java)

        val channelId = CHANNEL_ID
        val channel = NotificationChannel(channelId, "測速警示", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val navAudioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(navAudioAttrs)
            .setWillPauseWhenDucked(false)
            .build()

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.TAIWAN
                tts?.setAudioAttributes(navAudioAttrs)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        main.post { abandonAudioFocus() }
                    }

                    @Deprecated("Legacy TTS callback")
                    override fun onError(utteranceId: String?) {
                        main.post { abandonAudioFocus() }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        main.post { abandonAudioFocus() }
                    }
                })
                ttsReady = true
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_HIDE_OVERLAY -> {
                hideOverlay()
                return START_NOT_STICKY
            }
            ACTION_SHOW_OVERLAY -> {
                if (!foreground) {
                    ensureForegroundSafe("測速警示", "準備中")
                }
                if (!lastSnap.active) {
                    beginGps()
                }
                showOverlay()
                return START_NOT_STICKY
            }
            ACTION_START_DEMO -> {
                ensureForegroundSafe("測速警示", "試跑準備中")
                beginDemo()
                return START_NOT_STICKY
            }
            ACTION_START_GPS -> {
                if (!ensureForegroundSafe("測速警示", "定位準備中")) {
                    return START_NOT_STICKY
                }
                beginGps()
                return START_NOT_STICKY
            }
            else -> {
                val wantDemo = intent.getBooleanExtra("demo", false)
                if (wantDemo) {
                    ensureForegroundSafe("測速警示", "試跑準備中")
                    beginDemo()
                } else {
                    if (!ensureForegroundSafe("測速警示", "定位準備中")) {
                        return START_NOT_STICKY
                    }
                    beginGps()
                }
                return START_NOT_STICKY
            }
        }
    }

    fun snapshot(): Snap = lastSnap

    fun currentOptions(): WarnOptions = options

    fun listen(listener: (Snap) -> Unit) {
        listeners.add(listener)
        listener(lastSnap)
    }

    fun unlisten(listener: (Snap) -> Unit) {
        listeners.remove(listener)
    }

    fun applyOptions(next: WarnOptions) {
        val includeRemovedChanged = options.includeRemoved != next.includeRemoved
        options = next
        saveOptions(this, next)
        if (includeRemovedChanged) {
            routeState?.let { current ->
                val updatedHits = current.index.camerasAlong(Cameras.all, CORRIDOR_M, next.includeRemoved)
                routeState = current.copy(hits = updatedHits)
                val aheadCount = countRouteAhead(routeState)
                publish(lastSnap.copy(routeAheadCount = aheadCount))
            }
        }
    }

    fun setRoute(destination: Place, route: DrivingRoute): RouteState {
        val simpleLine = simplifyLine(route.line, 150.0)
        val simplified = route.copy(line = simpleLine)
        val index = RouteIndex.build(simpleLine)
        val hits = index.camerasAlong(Cameras.all, CORRIDOR_M, options.includeRemoved)
        val progress = if (lastSnap.lat != null && lastSnap.lon != null) {
            index.project(lastSnap.lat!!, lastSnap.lon!!, null)
        } else {
            null
        }
        val state = RouteState(destination, simplified, index, hits, progress)
        routeState = state
        publish(lastSnap.copy(routeAheadCount = countRouteAhead(state)))
        return state
    }

    fun clearRoute() {
        routeState = null
        publish(lastSnap.copy(routeAheadCount = null))
    }

    fun showOverlay() {
        if (!overlay.allowed()) return
        overlay.show()
        overlay.update(lastSnap.headline, lastSnap.detail, speedRoad(lastSnap), lastSnap.hot)
        publish(lastSnap.copy(overlayVisible = overlay.isShowing()))
    }

    fun startDemoBound() {
        beginDemo()
    }

    fun hideOverlay() {
        overlay.hide()
        publish(lastSnap.copy(overlayVisible = false))
    }

    fun shutdown() {
        stopDemoTicks()
        stopGps()
        alertTracker.reset()
        tts?.stop()
        abandonAudioFocus()
        overlay.hide()
        releaseWake()
        stopForegroundClean()
        publish(
            Snap(
                active = false,
                demo = false,
                overlayVisible = false,
                lat = lastSnap.lat,
                lon = lastSnap.lon,
                note = "已停止警示。",
                routeAheadCount = countRouteAhead(routeState),
            ),
        )
        stopSelf()
    }

    private fun beginGps() {
        stopDemoTicks()
        alertTracker.reset()
        lastFixLat = null
        lastFixLon = null
        lastFixMs = 0L

        if (!hasLocationPermission()) {
            stopForegroundClean()
            publish(lastSnap.copy(active = false, demo = false, note = "沒有定位權限。請允許精確定位後再按一次。"))
            return
        }
        val manager = getSystemService(LocationManager::class.java)
        gps = manager
        if (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            stopForegroundClean()
            publish(lastSnap.copy(active = false, demo = false, note = "請先開啟手機的定位（GPS）。"))
            return
        }
        holdWake()
        stopGps()
        try {
            manager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1000L,
                2f,
                listener,
                Looper.getMainLooper(),
            )
            gpsOn = true

            // Seed initial coordinates from a recent cached fix so route planning works immediately.
            val seed = bestLastKnownLocation(manager)
            val seedLat = seed?.latitude ?: lastSnap.lat
            val seedLon = seed?.longitude ?: lastSnap.lon
            publish(
                lastSnap.copy(
                    active = true,
                    demo = false,
                    overlayVisible = overlay.isShowing(),
                    lat = seedLat,
                    lon = seedLon,
                    note = "定位中。人在日本、開著這個警示才會在路上響。",
                ),
            )
            if (Cameras.all.isEmpty()) {
                Cameras.loadAsync(applicationContext)
            }
        } catch (_: SecurityException) {
            releaseWake()
            stopForegroundClean()
            publish(lastSnap.copy(active = false, demo = false, note = "定位被拒絕。"))
        }
    }

    private fun bestLastKnownLocation(manager: LocationManager): Location? {
        return try {
            val gpsLoc = manager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val netLoc = manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            val now = System.currentTimeMillis()
            val candidates = listOfNotNull(gpsLoc, netLoc).filter { now - it.time <= 10 * 60 * 1000L }
            candidates.maxByOrNull { it.time }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun beginDemo() {
        stopGps()
        stopDemoTicks()
        alertTracker.reset()
        lastFixLat = null
        lastFixLon = null
        lastFixMs = 0L

        if (Cameras.all.isEmpty()) {
            Cameras.load(applicationContext)
        }
        val camera = Cameras.byId("fixed-kitoku") ?: Cameras.all.firstOrNull()
        if (camera == null) {
            stopForegroundClean()
            publish(Snap(active = false, demo = false, note = "沒有測速資料。"))
            return
        }
        holdWake()
        val start = offsetMeters(camera.lat, camera.lon, 180.0, 760.0)
        var lat = start.first
        var lon = start.second
        var nearest = 760.0
        demo = true
        val demoNote = "試跑中：${camera.road.ifBlank { camera.name }}。由南往北，時速 90。不是你的定位。"
        publish(
            Snap(
                active = true,
                demo = true,
                overlayVisible = overlay.isShowing(),
                lat = lat,
                lon = lon,
                speedKph = 90.0,
                note = demoNote,
                routeAheadCount = countRouteAhead(routeState),
            ),
        )
        val task = object : Runnable {
            override fun run() {
                if (!demo) return
                onFix(lat, lon, 90.0, 0.0, 5f, true, demoNote)
                val step = (90.0 / 3.6) * 0.5
                val next = offsetMeters(lat, lon, 0.0, step)
                lat = next.first
                lon = next.second
                val away = haversineM(lat, lon, camera.lat, camera.lon)
                if (away < nearest) nearest = away
                if (nearest < 180.0 && away > nearest + 45.0) {
                    finishDemo()
                    return
                }
                main.postDelayed(this, 500L)
            }
        }
        demoTask = task
        main.post(task)
    }

    private fun finishDemo() {
        stopDemoTicks()
        releaseWake()
        stopForegroundClean()
        publish(
            lastSnap.copy(
                active = false,
                demo = false,
                hot = false,
                headline = "試跑結束",
                detail = "已通過測速點",
                note = "試跑已通過該測速點。可再試一次，或改按「開始警示」。",
            ),
        )
        if (!overlay.isShowing()) {
            stopSelf()
        }
    }

    private fun onGps(location: Location) {
        val accuracy = if (location.hasAccuracy()) location.accuracy else null
        // Ignore wild low-accuracy jumps (e.g. tunnel glitch or cell tower bounce).
        if (accuracy != null && accuracy > 60f) {
            publish(lastSnap.copy(accuracyM = accuracy, note = "GPS 訊號較弱（誤差約 ±${accuracy.roundToInt()} 公尺），等待定位穩定…"))
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        val prevLat = lastFixLat
        val prevLon = lastFixLon
        val prevMs = lastFixMs

        var speedKph = if (location.hasSpeed()) max(0.0, location.speed * 3.6) else null
        var heading = if (location.hasBearing() && (speedKph == null || speedKph >= 5.0)) {
            location.bearing.toDouble()
        } else {
            null
        }

        if (prevLat != null && prevLon != null && prevMs > 0L) {
            val dtSec = (nowMs - prevMs) / 1000.0
            if (dtSec in 0.5..15.0) {
                val moved = haversineM(prevLat, prevLon, location.latitude, location.longitude)
                val accuracyGate = max(8.0, (accuracy?.toDouble() ?: 10.0) * 0.8)
                if (speedKph == null && dtSec <= 10.0 && (accuracy == null || accuracy <= 25f)) {
                    speedKph = if (moved >= accuracyGate) (moved / dtSec) * 3.6 else 0.0
                }
                if (heading == null && moved >= max(10.0, accuracyGate)) {
                    heading = initialBearing(prevLat, prevLon, location.latitude, location.longitude)
                }
            }
        }
        // Clamp stationary jitter below 3 km/h to 0.
        if (speedKph != null && speedKph < 3.0) {
            speedKph = 0.0
        }

        lastFixLat = location.latitude
        lastFixLon = location.longitude
        lastFixMs = nowMs

        val gpsNote = if (accuracy != null) {
            "定位中，精度約 ±${accuracy.roundToInt()} 公尺。"
        } else {
            "定位中。人在日本、開著這個警示才會在路上響。"
        }
        onFix(location.latitude, location.longitude, speedKph, heading, accuracy, false, gpsNote)
    }

    private fun onFix(
        lat: Double,
        lon: Double,
        speedKph: Double?,
        heading: Double?,
        accuracyM: Float?,
        fromDemo: Boolean,
        statusNote: String,
    ) {
        val cameras = Cameras.all
        if (cameras.isEmpty()) return

        val nowMs = SystemClock.elapsedRealtime()
        alertTracker.prune(lat, lon, options.radiusM, nowMs)

        // Update planned route progress using precomputed index + continuity hint.
        var aheadRouteCount: Int? = null
        routeState?.let { current ->
            val hint = current.progress?.takeIf { it.offM <= 1500.0 }?.alongM
            val nextProgress = current.index.project(lat, lon, hint)
            val updated = current.copy(progress = nextProgress)
            routeState = updated
            aheadRouteCount = countRouteAhead(updated)
        }

        val result = evaluate(
            cameras = cameras,
            lat = lat,
            lon = lon,
            heading = heading,
            speedKph = speedKph,
            radiusM = options.radiusM,
            aheadOnly = options.aheadOnly,
            includeRemoved = options.includeRemoved,
        )
        val primary = result.primary
        val stage = if (primary != null) stageFor(primary.distanceM, options.radiusM) else null
        val far = result.nearest != null && result.nearest.distanceM > 80_000.0

        val snap = if (primary != null && stage != null) {
            val label = when (stage) {
                "near" -> "即將通過"
                "mid" -> "接近中"
                else -> "前方測速"
            }
            val overLimit = primary.camera.limitKph != null && speedKph != null && speedKph > primary.camera.limitKph
            val etaPart = primary.etaSec?.let { formatEta(it) } ?: ""
            val bits = listOf(
                primary.camera.road.ifBlank { primary.camera.name },
                primary.camera.directionLabel(),
                primary.camera.placeLabel(),
                primary.camera.kindLabel(),
                primary.camera.limitKph?.let { "公布限速 $it" } ?: "",
                etaPart,
            ).filter { it.isNotBlank() }

            if (alertTracker.shouldAnnounce(primary.camera, stage, nowMs)) {
                announce(stage, primary.distanceM, primary.camera.limitKph)
            }

            Snap(
                active = true,
                demo = fromDemo || demo,
                overlayVisible = overlay.isShowing(),
                speedKph = speedKph,
                overLimit = overLimit,
                accuracyM = accuracyM,
                lat = lat,
                lon = lon,
                headline = "$label · ${sideLabel(primary.deltaDeg)}",
                detail = formatDistance(primary.distanceM),
                road = bits.joinToString(" · "),
                hot = true,
                note = statusNote,
                routeAheadCount = aheadRouteCount,
            )
        } else {
            val nearest = result.nearest
            Snap(
                active = true,
                demo = fromDemo || demo,
                overlayVisible = overlay.isShowing(),
                speedKph = speedKph,
                overLimit = false,
                accuracyM = accuracyM,
                lat = lat,
                lon = lon,
                headline = if (nearest == null) "還沒開始" else if (far) "離測速點還很遠" else "前方淨空",
                detail = if (far && nearest != null) "最近 ${formatDistance(nearest.distanceM)}" else "監控中",
                road = nearest?.let {
                    it.camera.placeLabel() + " · " + it.camera.road.ifBlank { it.camera.name }
                } ?: "",
                hot = false,
                note = statusNote,
                routeAheadCount = aheadRouteCount,
            )
        }
        publish(snap)
    }

    private fun countRouteAhead(state: RouteState?): Int? {
        if (state == null) return null
        val progress = state.progress
        return state.hits.count { progress == null || it.alongM + 120.0 >= progress.alongM }
    }

    private fun announce(stage: String, distanceM: Double, limit: Int?) {
        val doBeep = options.beepEnabled
        val doVoice = options.voiceEnabled && ttsReady
        if (!doBeep && !doVoice) return

        val notes = when (stage) {
            "near" -> doubleArrayOf(880.0, 988.0, 1175.0)
            "mid" -> doubleArrayOf(740.0, 880.0)
            else -> doubleArrayOf(520.0, 660.0)
        }
        val spoken = if (doVoice) voiceLine(stage, distanceM, limit) else null

        audio.execute {
            requestAudioFocus()
            try {
                if (doBeep) {
                    playNotes(notes)
                }
                if (spoken != null && ttsReady) {
                    val utteranceId = "warn-${utteranceSeq.incrementAndGet()}"
                    val status = tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                    if (status == TextToSpeech.SUCCESS) {
                        scheduleFocusReleaseFallback()
                    } else {
                        main.post { abandonAudioFocus() }
                    }
                } else {
                    main.post { abandonAudioFocus() }
                }
            } catch (_: Exception) {
                main.post { abandonAudioFocus() }
            }
        }
    }

    private fun requestAudioFocus() {
        val req = focusRequest ?: return
        try {
            audioManager?.requestAudioFocus(req)
        } catch (_: Exception) {
        }
    }

    private fun scheduleFocusReleaseFallback() {
        main.post {
            focusReleaseTask?.let { main.removeCallbacks(it) }
            val task = Runnable { abandonAudioFocus() }
            focusReleaseTask = task
            main.postDelayed(task, 6500L)
        }
    }

    private fun abandonAudioFocus() {
        focusReleaseTask?.let { main.removeCallbacks(it) }
        focusReleaseTask = null
        val req = focusRequest ?: return
        try {
            audioManager?.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
        }
    }

    private fun playNotes(notes: DoubleArray) {
        val sampleRate = 22050
        val toneFrames = (sampleRate * 0.14).toInt()
        val gapFrames = (sampleRate * 0.04).toInt()
        val each = toneFrames + gapFrames
        val buf = ShortArray(each * notes.size)
        notes.forEachIndexed { index, freq ->
            val base = index * each
            for (i in 0 until toneFrames) {
                val env = if (i < toneFrames * 0.12) {
                    i / (toneFrames * 0.12)
                } else {
                    (1.0 - (i - toneFrames * 0.12) / (toneFrames * 0.88)).coerceAtLeast(0.0)
                }
                val sample = sin(2 * PI * freq * i / sampleRate) * env * 0.45
                buf[base + i] = (sample * 32767).toInt().toShort()
            }
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(buf.size * 2)
            .build()
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) return
            track.write(buf, 0, buf.size)
            track.play()
            SystemClock.sleep((notes.size * 180 + 120).toLong())
        } finally {
            try {
                track.stop()
            } catch (_: Exception) {
            }
            track.release()
        }
    }

    private fun publish(snap: Snap) {
        lastSnap = snap
        val notice = "${snap.headline}|${snap.detail}"
        if (foreground && notice != lastNotice) {
            lastNotice = notice
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(snap.headline, snap.detail))
            } catch (_: Exception) {
            }
        }
        if (overlay.isShowing()) {
            overlay.update(snap.headline, snap.detail, speedRoad(snap), snap.hot)
        }
        for (listener in listeners.toList()) listener(snap)
    }

    private fun speedRoad(snap: Snap): String {
        val speed = snap.speedKph?.let { "${it.roundToInt()} km/h" } ?: "— km/h"
        val routeBit = snap.routeAheadCount?.let { "路線前方 $it 處" } ?: ""
        return listOf(speed, snap.road, routeBit).filter { it.isNotBlank() }.joinToString(" · ")
    }

    private fun hasLocationPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureForegroundSafe(title: String, text: String): Boolean {
        if (foreground) return true
        val built = notification(title, text)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIFICATION_ID, built)
            }
            foreground = true
            true
        } catch (_: SecurityException) {
            publish(lastSnap.copy(active = false, demo = false, note = "缺少精確定位權限，無法在背景執行警示。"))
            false
        }
    }

    private fun stopForegroundClean() {
        if (!foreground) return
        foreground = false
        lastNotice = ""
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
    }

    private fun notification(title: String, text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .addAction(
            0,
            "停止警示",
            PendingIntent.getService(
                this,
                1,
                Intent(this, WarnService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .build()

    private fun holdWake() {
        if (wake?.isHeld == true) return
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jpspeed:warn")
        lock.setReferenceCounted(false)
        lock.acquire(6 * 60 * 60 * 1000L)
        wake = lock
    }

    private fun releaseWake() {
        try {
            if (wake?.isHeld == true) wake?.release()
        } catch (_: Exception) {
        }
    }

    private fun stopGps() {
        if (!gpsOn) return
        try {
            gps?.removeUpdates(listener)
        } catch (_: Exception) {
        }
        gpsOn = false
    }

    private fun stopDemoTicks() {
        demoTask?.let { main.removeCallbacks(it) }
        demoTask = null
        demo = false
    }

    override fun onDestroy() {
        stopDemoTicks()
        stopGps()
        overlay.hide()
        abandonAudioFocus()
        tts?.stop()
        tts?.shutdown()
        audio.shutdownNow()
        releaseWake()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "warn"
        private const val NOTIFICATION_ID = 1
        private const val PREFS_NAME = "warn-prefs"

        const val ACTION_START_GPS = "tw.oktomy.jpspeed.ACTION_START_GPS"
        const val ACTION_START_DEMO = "tw.oktomy.jpspeed.ACTION_START_DEMO"
        const val ACTION_SHOW_OVERLAY = "tw.oktomy.jpspeed.ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "tw.oktomy.jpspeed.ACTION_HIDE_OVERLAY"
        const val ACTION_STOP = "tw.oktomy.jpspeed.ACTION_STOP"

        fun loadOptions(context: Context): WarnOptions {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedRadius = prefs.getFloat("radiusM", 800f).toDouble()
            val radius = if (savedRadius == 400.0 || savedRadius == 800.0 || savedRadius == 1200.0) {
                savedRadius
            } else {
                800.0
            }
            return WarnOptions(
                radiusM = radius,
                aheadOnly = prefs.getBoolean("aheadOnly", true),
                voiceEnabled = prefs.getBoolean("voiceEnabled", true),
                beepEnabled = prefs.getBoolean("beepEnabled", true),
                includeRemoved = prefs.getBoolean("includeRemoved", false),
            )
        }

        fun saveOptions(context: Context, options: WarnOptions) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat("radiusM", options.radiusM.toFloat())
                .putBoolean("aheadOnly", options.aheadOnly)
                .putBoolean("voiceEnabled", options.voiceEnabled)
                .putBoolean("beepEnabled", options.beepEnabled)
                .putBoolean("includeRemoved", options.includeRemoved)
                .apply()
        }
    }
}
