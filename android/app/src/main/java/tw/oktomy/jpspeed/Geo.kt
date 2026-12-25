package tw.oktomy.jpspeed

import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val AHEAD_CONE = 55.0

fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val radius = 6_371_000.0
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val sinLat = sin(dLat / 2)
    val sinLon = sin(dLon / 2)
    val h = sinLat * sinLat + cos(p1) * cos(p2) * sinLon * sinLon
    return 2 * radius * asin(min(1.0, sqrt(h)))
}

fun initialBearing(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dLon = Math.toRadians(lon2 - lon1)
    val y = sin(dLon) * cos(p2)
    val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dLon)
    return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
}

fun angleDelta(headingDeg: Double, bearingDeg: Double): Double {
    return ((((bearingDeg - headingDeg) % 360.0) + 540.0) % 360.0) - 180.0
}

fun offsetMeters(lat: Double, lon: Double, bearingDeg: Double, dist: Double): Pair<Double, Double> {
    val r = Math.toRadians(bearingDeg)
    val lat2 = lat + (dist * cos(r)) / 111_320.0
    val lon2 = lon + (dist * sin(r)) / (111_320.0 * cos(Math.toRadians(lat)).coerceAtLeast(0.2))
    return lat2 to lon2
}

data class Approach(
    val camera: Camera,
    val distanceM: Double,
    val bearingDeg: Double,
    val deltaDeg: Double?,
    val ahead: Boolean,
    val etaSec: Double?,
)

data class Eval(val primary: Approach?, val nearest: Approach?, val around: List<Approach>)

fun stageFor(distanceM: Double, radiusM: Double): String? {
    if (distanceM > radiusM) return null
    if (distanceM <= 160.0) return "near"
    if (distanceM <= max(280.0, radiusM * 0.45)) return "mid"
    return "far"
}

private fun stageRank(stage: String): Int = when (stage) {
    "far" -> 1
    "mid" -> 2
    "near" -> 3
    else -> 0
}

/**
 * Tracks announced warning stages per camera so drivers get monotonic progression
 * (far -> mid -> near) without repeated chatter while stopped in traffic or during
 * brief GPS/heading jitter, and resets once the vehicle leaves the camera's vicinity.
 */
class AlertTracker(
    private val expireMs: Long = 10 * 60 * 1000L,
) {
    private data class Entry(
        var maxRank: Int,
        var lastSeenMs: Long,
        var lat: Double,
        var lon: Double,
    )

    private val entries = HashMap<String, Entry>()

    fun reset() {
        entries.clear()
    }

    /**
     * Prunes cameras that the vehicle has moved well away from (with hysteresis)
     * or that have expired, so returning on the same road later will warn again.
     */
    fun prune(lat: Double, lon: Double, radiusM: Double, nowMs: Long) {
        if (entries.isEmpty()) return
        val resetRadiusM = max(radiusM + 350.0, 1500.0)
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            val expired = nowMs - entry.lastSeenMs > expireMs
            val farAway = haversineM(lat, lon, entry.lat, entry.lon) > resetRadiusM
            if (expired || farAway) {
                it.remove()
            }
        }
    }

    /**
     * Returns true if this camera+stage should be announced right now.
     */
    fun shouldAnnounce(camera: Camera, stage: String, nowMs: Long): Boolean {
        val rank = stageRank(stage)
        if (rank <= 0) return false
        val existing = entries[camera.id]
        if (existing == null) {
            entries[camera.id] = Entry(rank, nowMs, camera.lat, camera.lon)
            return true
        }
        existing.lastSeenMs = nowMs
        if (rank > existing.maxRank) {
            existing.maxRank = rank
            return true
        }
        return false
    }
}

fun evaluate(
    cameras: List<Camera>,
    lat: Double,
    lon: Double,
    heading: Double?,
    speedKph: Double?,
    radiusM: Double,
    aheadOnly: Boolean,
    includeRemoved: Boolean = false,
): Eval {
    val listRadius = max(radiusM, 1500.0)
    val cosLat = cos(Math.toRadians(lat)).coerceAtLeast(0.2)
    // Add generous margin for degree-to-meter bounding-box prefilter.
    val padLat = (listRadius + 150.0) / 111_000.0
    val padLon = padLat / cosLat

    var best: Approach? = null
    var nearestCam: Camera? = null
    var nearestApproxSq = Double.POSITIVE_INFINITY
    val around = ArrayList<Approach>()

    for (camera in cameras) {
        if (!includeRemoved && camera.status == "maybe-removed") continue
        val dLat = camera.lat - lat
        val dLon = camera.lon - lon
        val dx = dLon * cosLat
        val approxSq = dLat * dLat + dx * dx
        if (approxSq < nearestApproxSq) {
            nearestApproxSq = approxSq
            nearestCam = camera
        }
        if (abs(dLat) > padLat || abs(dLon) > padLon) continue

        val meters = haversineM(lat, lon, camera.lat, camera.lon)
        if (meters > listRadius) continue

        val bearing = initialBearing(lat, lon, camera.lat, camera.lon)
        val delta = if (heading == null) null else angleDelta(heading, bearing)
        val ahead = delta == null || abs(delta) <= AHEAD_CONE
        val eta = if (ahead && speedKph != null && speedKph >= 8.0) meters / (speedKph / 3.6) else null
        val item = Approach(camera, meters, bearing, delta, ahead, eta)
        around.add(item)
        val ok = meters <= radiusM && (!aheadOnly || heading == null || ahead)
        if (ok && (best == null || meters < best.distanceM)) best = item
    }

    around.sortBy { it.distanceM }
    val nearest = when {
        around.isNotEmpty() -> around.first()
        nearestCam != null -> {
            val meters = haversineM(lat, lon, nearestCam.lat, nearestCam.lon)
            val bearing = initialBearing(lat, lon, nearestCam.lat, nearestCam.lon)
            val delta = if (heading == null) null else angleDelta(heading, bearing)
            val ahead = delta == null || abs(delta) <= AHEAD_CONE
            Approach(nearestCam, meters, bearing, delta, ahead, null)
        }
        else -> null
    }
    return Eval(best, nearest, around.take(5))
}

fun formatDistance(meters: Double): String {
    if (meters < 1000) return "${meters.roundToInt()} 公尺"
    val km = meters / 1000.0
    return if (km < 10) String.format(Locale.US, "%.1f 公里", km) else "${km.roundToInt()} 公里"
}

fun formatEta(seconds: Double): String {
    if (seconds < 90) return "約 ${max(1, seconds.roundToInt())} 秒"
    val minutes = (seconds / 60.0).roundToInt()
    return "約 $minutes 分鐘"
}

fun formatTrip(seconds: Double): String {
    val minutes = max(1, (seconds / 60.0).roundToInt())
    if (minutes < 60) return "約 $minutes 分鐘"
    val hours = minutes / 60
    val rest = minutes % 60
    return if (rest == 0) "約 $hours 小時" else "約 $hours 小時 $rest 分"
}

fun sideLabel(deltaDeg: Double?): String {
    if (deltaDeg == null) return "方位不明"
    val absVal = abs(deltaDeg)
    if (absVal <= 15.0) return "正前方"
    if (absVal >= 150.0) return "後方"
    if (deltaDeg > 0 && deltaDeg < 90) return "右前方"
    if (deltaDeg < 0 && deltaDeg > -90) return "左前方"
    if (deltaDeg > 0) return "右側"
    return "左側"
}

fun voiceLine(stage: String, distanceM: Double, limit: Int?): String {
    val rounded = max(50, ((distanceM / 50.0).roundToInt()) * 50)
    val limitPart = if (limit != null) "，公布限速$limit" else ""
    return when (stage) {
        "near" -> "即將通過測速點$limitPart"
        "mid" -> "測速接近，還有約${rounded}公尺$limitPart"
        else -> "前方測速，大約${rounded}公尺$limitPart"
    }
}
