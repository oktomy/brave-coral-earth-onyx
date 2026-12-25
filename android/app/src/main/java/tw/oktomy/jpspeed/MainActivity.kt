package tw.oktomy.jpspeed

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.net.HttpURLConnection
import java.net.URL
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private enum class PendingAction { START_GPS, START_DEMO, SHOW_OVERLAY }

    private var warn: WarnService? = null
    private var bound = false
    private val io = Executors.newSingleThreadExecutor()
    private val planSeq = AtomicInteger(0)
    private var options = WarnOptions()
    private var pendingAction: PendingAction? = null
    private var wantOverlayAfterSettings = false
    private var askedNotificationsOnce = false
    private var fallbackDestination: Place? = null

    private val onSnap: (Snap) -> Unit = { snap -> runOnUiThread { showSnap(snap) } }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as WarnService.LocalBinder).service
            warn = service
            bound = true
            options = service.currentOptions()
            paintOptions()
            service.listen(onSnap)
            renderRoute(service.routeState)
            if (wantOverlayAfterSettings && canOverlay()) {
                wantOverlayAfterSettings = false
                launchShowOverlay()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            warn = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        options = WarnService.loadOptions(this)
        Cameras.loadAsync(applicationContext) { list ->
            ui {
                val formatted = NumberFormat.getNumberInstance(Locale.US).format(list.size)
                findViewById<TextView>(R.id.camera_count).text = "日本全國・$formatted 處"
            }
        }

        listOf(
            R.id.start,
            R.id.demo,
            R.id.overlay,
            R.id.plan,
            R.id.maps,
            R.id.r400,
            R.id.r800,
            R.id.r1200,
            R.id.ahead,
            R.id.voice,
            R.id.beep,
        )
            .map { findViewById<Button>(it) }
            .forEach {
                it.backgroundTintList = null
                it.stateListAnimator = null
            }

        findViewById<Button>(R.id.start).setOnClickListener {
            val snap = warn?.snapshot()
            if (snap?.active == true && !snap.demo) {
                warn?.shutdown()
            } else {
                launchStartGps()
            }
        }

        findViewById<Button>(R.id.demo).setOnClickListener {
            if (warn?.snapshot()?.demo == true) {
                warn?.shutdown()
            } else {
                launchStartDemo()
            }
        }

        findViewById<Button>(R.id.overlay).setOnClickListener {
            if (warn?.snapshot()?.overlayVisible == true) {
                warn?.hideOverlay()
            } else {
                askOverlay()
            }
        }

        findViewById<EditText>(R.id.dest).setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                planRoute()
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.plan).setOnClickListener { planRoute() }
        findViewById<Button>(R.id.maps).setOnClickListener { openMaps() }
        findViewById<Button>(R.id.r400).setOnClickListener { updateOptions(options.copy(radiusM = 400.0)) }
        findViewById<Button>(R.id.r800).setOnClickListener { updateOptions(options.copy(radiusM = 800.0)) }
        findViewById<Button>(R.id.r1200).setOnClickListener { updateOptions(options.copy(radiusM = 1200.0)) }
        findViewById<Button>(R.id.ahead).setOnClickListener {
            updateOptions(options.copy(aheadOnly = !options.aheadOnly))
        }
        findViewById<Button>(R.id.voice).setOnClickListener {
            updateOptions(options.copy(voiceEnabled = !options.voiceEnabled))
        }
        findViewById<Button>(R.id.beep).setOnClickListener {
            updateOptions(options.copy(beepEnabled = !options.beepEnabled))
        }

        paintOptions()
    }

    override fun onStart() {
        super.onStart()
        if (!bound) {
            bindService(Intent(this, WarnService::class.java), connection, BIND_AUTO_CREATE)
        }
    }

    override fun onResume() {
        super.onResume()
        if (wantOverlayAfterSettings && canOverlay()) {
            wantOverlayAfterSettings = false
            launchShowOverlay()
        }
    }

    override fun onStop() {
        warn?.unlisten(onSnap)
        if (bound) {
            unbindService(connection)
            bound = false
            warn = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        val action = pendingAction ?: return
        pendingAction = null

        if (!hasLocationPermission()) {
            findViewById<TextView>(R.id.status).text = "未取得精確定位權限，無法開始定位警示。可先按「試跑警示」測試。"
            return
        }
        when (action) {
            PendingAction.START_GPS -> startForegroundService(
                Intent(this, WarnService::class.java).setAction(WarnService.ACTION_START_GPS),
            )
            PendingAction.START_DEMO -> startForegroundService(
                Intent(this, WarnService::class.java).setAction(WarnService.ACTION_START_DEMO),
            )
            PendingAction.SHOW_OVERLAY -> launchShowOverlay()
        }
    }

    private fun hasLocationPermission(): Boolean {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureLocationAndNotificationPermission(action: PendingAction): Boolean {
        val need = ArrayList<String>()
        if (!hasLocationPermission()) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            !askedNotificationsOnce &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
            askedNotificationsOnce = true
        }
        if (need.isEmpty()) return true
        pendingAction = action
        requestPermissions(need.toTypedArray(), REQ_PERMISSIONS)
        findViewById<TextView>(R.id.status).text = "請允許精確定位和通知，授權後會自動開始。"
        return false
    }

    private fun launchStartGps() {
        if (!ensureLocationAndNotificationPermission(PendingAction.START_GPS)) return
        startForegroundService(Intent(this, WarnService::class.java).setAction(WarnService.ACTION_START_GPS))
    }

    private fun launchStartDemo() {
        if (hasLocationPermission()) {
            startForegroundService(Intent(this, WarnService::class.java).setAction(WarnService.ACTION_START_DEMO))
        } else {
            // Allow testing demo immediately without forcing location permission first.
            val service = warn
            if (service != null) {
                service.startDemoBound()
            } else {
                ensureLocationAndNotificationPermission(PendingAction.START_DEMO)
            }
        }
    }

    private fun askOverlay() {
        if (!canOverlay()) {
            wantOverlayAfterSettings = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            findViewById<TextView>(R.id.plan_note).text = "請允許「顯示在其他應用程式上層」，回到這裡會自動打開浮動小窗。"
            return
        }
        launchShowOverlay()
    }

    private fun launchShowOverlay() {
        if (!canOverlay()) return
        val service = warn
        if (service?.snapshot()?.active == true) {
            // Keep existing GPS or Demo session running and just show the floating HUD.
            service.showOverlay()
            return
        }
        if (!ensureLocationAndNotificationPermission(PendingAction.SHOW_OVERLAY)) return
        startForegroundService(Intent(this, WarnService::class.java).setAction(WarnService.ACTION_SHOW_OVERLAY))
    }

    private fun canOverlay(): Boolean = Settings.canDrawOverlays(this)

    private fun updateOptions(next: WarnOptions) {
        options = next
        WarnService.saveOptions(this, next)
        warn?.applyOptions(next)
        paintOptions()
    }

    private fun paintOptions() {
        paintButton(findViewById(R.id.r400), options.radiusM == 400.0)
        paintButton(findViewById(R.id.r800), options.radiusM == 800.0)
        paintButton(findViewById(R.id.r1200), options.radiusM == 1200.0)

        val aheadBtn = findViewById<Button>(R.id.ahead)
        aheadBtn.text = if (options.aheadOnly) "只報前方" else "四周都報"
        paintButton(aheadBtn, options.aheadOnly)

        val voiceBtn = findViewById<Button>(R.id.voice)
        voiceBtn.text = if (options.voiceEnabled) "語音開" else "語音關"
        paintButton(voiceBtn, options.voiceEnabled)

        val beepBtn = findViewById<Button>(R.id.beep)
        beepBtn.text = if (options.beepEnabled) "提示音開" else "提示音關"
        paintButton(beepBtn, options.beepEnabled)
    }

    private fun planRoute() {
        val query = findViewById<EditText>(R.id.dest).text.toString().trim()
        val note = findViewById<TextView>(R.id.plan_note)
        if (query.isEmpty()) {
            note.text = "先輸入目的地。"
            return
        }
        val snap = warn?.snapshot()
        val lat = snap?.lat
        val lon = snap?.lon
        if (lat == null || lon == null) {
            note.text = "先按開始警示或試跑，才能從目前位置算出沿途測速。沒有位置時，仍可用目的地文字打開 Google 地圖。"
            return
        }
        val reqId = planSeq.incrementAndGet()
        findViewById<Button>(R.id.plan).isEnabled = false
        note.text = "正在找目的地…"
        io.execute {
            try {
                if (Cameras.all.isEmpty()) Cameras.load(applicationContext)
                val place = pickPlace(httpGet(photonUrl(query)))
                if (planSeq.get() != reqId) return@execute
                if (place == null) {
                    ui {
                        fallbackDestination = null
                        warn?.clearRoute()
                        note.text = "找不到日本的這個地點。加上市町村再試，例如「香川 金刀比羅宮」。"
                        renderRoute(null)
                        finishPlan(reqId)
                    }
                    return@execute
                }
                ui {
                    if (planSeq.get() == reqId) note.text = "正在計算路線…"
                }
                val route = readRoute(httpGet(osrmUrl(lat, lon, place.lat, place.lon)))
                if (planSeq.get() != reqId) return@execute
                if (route == null) {
                    ui {
                        fallbackDestination = place
                        warn?.clearRoute()
                        note.text = "這段開車路線沒有算出來。仍可按「用 Google 地圖導航」。"
                        renderRoute(null)
                        finishPlan(reqId)
                    }
                    return@execute
                }
                ui {
                    if (planSeq.get() != reqId) return@ui
                    fallbackDestination = place
                    val state = warn?.setRoute(place, route)
                    note.text = ""
                    renderRoute(state)
                    finishPlan(reqId)
                }
            } catch (_: Exception) {
                ui {
                    if (planSeq.get() != reqId) return@ui
                    note.text = "路線服務沒有回應。警示仍會依你的前方繼續響。"
                    finishPlan(reqId)
                }
            }
        }
    }

    private fun finishPlan(reqId: Int) {
        if (planSeq.get() != reqId) return
        findViewById<Button>(R.id.plan).isEnabled = true
    }

    private fun openMaps() {
        val place = warn?.routeState?.destination ?: fallbackDestination
        val query = findViewById<EditText>(R.id.dest).text.toString().trim()
        if (place == null && query.isEmpty()) {
            findViewById<TextView>(R.id.plan_note).text = "先輸入目的地。"
            return
        }
        val navUri = if (place != null) {
            Uri.parse("google.navigation:q=${place.lat},${place.lon}&mode=d")
        } else {
            Uri.parse("google.navigation:q=${Uri.encode(query)}&mode=d")
        }
        val nav = Intent(Intent.ACTION_VIEW, navUri).setPackage("com.google.android.apps.maps")
        try {
            startActivity(nav)
        } catch (_: Exception) {
            val web = if (place != null) {
                "https://www.google.com/maps/dir/?api=1&destination=${place.lat},${place.lon}&travelmode=driving&dir_action=navigate"
            } else {
                "https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(query)}&travelmode=driving&dir_action=navigate"
            }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(web)))
            } catch (_: Exception) {
                findViewById<TextView>(R.id.plan_note).text = "找不到可開啟 Google 地圖的應用程式。"
            }
        }
    }

    private fun showSnap(snap: Snap) {
        findViewById<TextView>(R.id.status).text = snap.note
        findViewById<TextView>(R.id.alert_title).text = snap.headline
        findViewById<TextView>(R.id.alert_detail).text = snap.detail
        val speedText = if (snap.speedKph == null) {
            "— 公里／時"
        } else if (snap.overLimit) {
            "${snap.speedKph.roundToInt()} 公里／時（高於公布限速）"
        } else {
            "${snap.speedKph.roundToInt()} 公里／時"
        }
        findViewById<TextView>(R.id.speed).text = speedText
        findViewById<TextView>(R.id.alert_road).text = snap.road

        val card = findViewById<LinearLayout>(R.id.alert_card)
        paintCard(card, snap.hot)
        val ink = Color.parseColor(if (snap.hot) "#2A1D05" else "#F4F0E6")
        val sub = Color.parseColor(if (snap.hot) "#2A1D05" else "#A7B0BC")
        findViewById<TextView>(R.id.alert_title).setTextColor(ink)
        findViewById<TextView>(R.id.alert_detail).setTextColor(ink)
        findViewById<TextView>(R.id.alert_road).setTextColor(ink)
        findViewById<TextView>(R.id.speed).setTextColor(sub)

        findViewById<Button>(R.id.start).text = if (snap.active && !snap.demo) "停止警示" else "開始警示"
        findViewById<Button>(R.id.demo).text = if (snap.demo) "停止試跑" else "試跑警示"
        findViewById<Button>(R.id.overlay).text = if (snap.overlayVisible) "隱藏浮動小窗" else "浮在 Google 地圖上"

        warn?.routeState?.let { renderRoute(it) }
    }

    private fun renderRoute(state: RouteState?) {
        val summary = findViewById<TextView>(R.id.route_summary)
        val list = findViewById<LinearLayout>(R.id.route_list)
        list.removeAllViews()
        if (state == null) {
            summary.text = ""
            return
        }
        val progress = state.progress
        val aheadHits = state.hits.filter { progress == null || it.alongM + 120.0 >= progress.alongM }
        val off = if (progress != null && progress.offM > 1500.0) {
            " 你已離開這條線約 ${formatDistance(progress.offM)}，可再規劃一次。"
        } else {
            ""
        }
        summary.text =
            "到 ${state.destination.name} · ${formatDistance(state.route.distanceM)} · ${formatTrip(state.route.durationS)}\n沿途 ${state.hits.size} 處，前方還有 ${aheadHits.size} 處。$off"

        val density = resources.displayMetrics.density
        for (hit in aheadHits.take(8)) {
            val remain = if (progress != null) max(0.0, hit.alongM - progress.alongM) else hit.alongM
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = getDrawable(R.drawable.card)
                val pad = (12 * density).toInt()
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = (8 * density).toInt()
                }
            }
            box.addView(text((hit.camera.road.ifBlank { hit.camera.name }) + "  ·  " + formatDistance(remain), "#F4F0E6", 15f))
            val meta = listOf(
                hit.camera.placeLabel(),
                hit.camera.kindLabel(),
                hit.camera.directionLabel(),
                hit.camera.limitKph?.let { "公布 $it" } ?: "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            box.addView(text(meta, "#A7B0BC", 13f))
            list.addView(box)
        }
        if (aheadHits.size > 8) {
            list.addView(text("還有 ${aheadHits.size - 8} 處，開近了會在上面響。", "#A7B0BC", 13f))
        }
    }

    private fun text(value: String, color: String, size: Float): TextView {
        return TextView(this).apply {
            text = value
            setTextColor(Color.parseColor(color))
            textSize = size
        }
    }

    private fun paintCard(view: View, hot: Boolean) {
        val density = resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            cornerRadius = 16 * density
            setColor(Color.parseColor(if (hot) "#E6A322" else "#1C2129"))
            if (!hot) setStroke(density.toInt().coerceAtLeast(1), Color.parseColor("#3A4350"))
        }
    }

    private fun paintButton(button: Button, on: Boolean) {
        button.backgroundTintList = null
        button.setBackgroundResource(if (on) R.drawable.btn_amber else R.drawable.btn_surface)
        button.setTextColor(Color.parseColor(if (on) "#2A1D05" else "#F4F0E6"))
    }

    private fun ui(block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("User-Agent", "JpSpeedNav/1.2")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("http $code")
            return body
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 10
    }
}
