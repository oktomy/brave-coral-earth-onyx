package tw.oktomy.jpspeed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class GeoAndRouteTest {

    private fun cam(
        id: String,
        lat: Double,
        lon: Double,
        status: String = "active",
        limitKph: Int? = 60,
        direction: String = "",
    ) = Camera(
        id = id,
        name = id,
        prefecture = "kagawa",
        city = "高松市",
        road = "測試路",
        kind = "fixed",
        limitKph = limitKph,
        lat = lat,
        lon = lon,
        status = status,
        direction = direction,
    )

    @Test
    fun haversineOneDegreeLat() {
        val m = haversineM(35.0, 139.0, 36.0, 139.0)
        assertTrue("Expected ~111km, got $m", m in 110_000.0..112_000.0)
    }

    @Test
    fun bearingAndAngleDeltaWrapCorrectly() {
        val bearingNorth = initialBearing(35.0, 139.0, 35.01, 139.0)
        assertTrue(bearingNorth < 1.0 || bearingNorth > 359.0)
        assertEquals(10.0, angleDelta(0.0, 10.0), 0.001)
        assertEquals(-10.0, angleDelta(0.0, 350.0), 0.001)
        assertEquals(10.0, angleDelta(355.0, 5.0), 0.001)
        assertEquals(-10.0, angleDelta(720.0, 350.0), 0.001)
    }

    @Test
    fun evaluatePrefersAheadCameraAndRespectsIncludeRemoved() {
        val ahead = cam("ahead", 35.005, 139.0)
        val behind = cam("behind", 34.998, 139.0)
        val removed = cam("removed", 35.002, 139.0, status = "maybe-removed")
        val far = cam("far", 43.0, 141.3)

        val res = evaluate(listOf(ahead, behind, removed, far), 35.0, 139.0, 0.0, 60.0, 800.0, true, false)
        assertEquals("ahead", res.primary?.camera?.id)
        assertEquals("behind", res.nearest?.camera?.id)
        assertFalse(res.around.any { it.camera.id == "removed" })

        val withRemoved = evaluate(listOf(ahead, behind, removed, far), 35.0, 139.0, 0.0, 60.0, 800.0, true, true)
        assertEquals("removed", withRemoved.primary?.camera?.id)
    }

    @Test
    fun evaluateFindsNearestEvenWhenFarAway() {
        val tokyo = cam("tokyo", 35.68, 139.76)
        val sapporo = cam("sapporo", 43.06, 141.35)
        // User in Taipei (far outside 1.5km prefilter)
        val res = evaluate(listOf(sapporo, tokyo), 25.03, 121.56, null, null, 800.0, true)
        assertNull(res.primary)
        assertEquals("tokyo", res.nearest?.camera?.id)
        assertTrue((res.nearest?.distanceM ?: 0.0) > 1_000_000.0)
    }

    @Test
    fun alertTrackerPreventsTrafficSpamAndResetsAfterLeaving() {
        val tracker = AlertTracker()
        val target = cam("c1", 35.0, 139.0)

        // Approaching: far -> mid -> near should each announce exactly once.
        assertTrue(tracker.shouldAnnounce(target, "far", 1_000L))
        assertFalse(tracker.shouldAnnounce(target, "far", 10_000L)) // stopped at red light
        assertTrue(tracker.shouldAnnounce(target, "mid", 15_000L))
        assertFalse(tracker.shouldAnnounce(target, "far", 16_000L)) // GPS jitter back to far
        assertFalse(tracker.shouldAnnounce(target, "mid", 25_000L))
        assertTrue(tracker.shouldAnnounce(target, "near", 30_000L))
        assertFalse(tracker.shouldAnnounce(target, "near", 40_000L))

        // Still within hysteresis radius -> should NOT reset.
        val nearby = offsetMeters(target.lat, target.lon, 0.0, 500.0)
        tracker.prune(nearby.first, nearby.second, 800.0, 45_000L)
        assertFalse(tracker.shouldAnnounce(target, "far", 46_000L))

        // Move > 1500m away -> resets so a future pass warns again.
        val farAway = offsetMeters(target.lat, target.lon, 0.0, 1800.0)
        tracker.prune(farAway.first, farAway.second, 800.0, 60_000L)
        assertTrue(tracker.shouldAnnounce(target, "far", 65_000L))
    }

    @Test
    fun routeIndexHandlesLongNorthSouthAccuracyAndLoopContinuity() {
        // Loop route: goes north 2000m, then returns south along almost the same line.
        val north = { m: Double -> LatLon(34.0 + m / 111_320.0, 134.0) }
        val loopLine = listOf(north(0.0), north(1000.0), north(2000.0), north(1000.0), north(0.0))
        val index = RouteIndex.build(loopLine)

        // Outbound near 800m with hint at 700m should stay on outbound leg (~800m), not return leg (~3200m).
        val outbound = index.project(north(800.0).lat, 134.0001, hintAlongM = 700.0)
        assertTrue("Expected ~800m, got ${outbound.alongM}", outbound.alongM in 700.0..900.0)

        // Return leg near 800m from origin (alongM ~3200m) with hint at 3000m should stay on return leg.
        val inbound = index.project(north(800.0).lat, 134.0001, hintAlongM = 3000.0)
        assertTrue("Expected ~3200m, got ${inbound.alongM}", inbound.alongM in 3100.0..3300.0)
    }

    @Test
    fun camerasAlongRouteFiltersCorridorAndRemoved() {
        val north = { m: Double -> LatLon(34.0 + m / 111_320.0, 134.0) }
        val line = listOf(north(0.0), north(2000.0))
        val near = cam("near", north(1000.0).lat, 134.001)
        val far = cam("far", north(500.0).lat, 134.01)
        val gone = cam("gone", north(1500.0).lat, 134.0, status = "maybe-removed")

        val hits = camerasAlongRoute(listOf(far, gone, near), line, 350.0, includeRemoved = false)
        assertEquals(listOf("near"), hits.map { it.camera.id })

        val hitsAll = camerasAlongRoute(listOf(far, gone, near), line, 350.0, includeRemoved = true)
        assertEquals(listOf("near", "gone"), hitsAll.map { it.camera.id })
    }

    @Test
    fun pickPlaceAndReadRouteValidatePayloads() {
        val jpJson = """{"features":[{"geometry":{"coordinates":[139.7,35.7]},"properties":{"name":"東京","countrycode":"JP","city":"千代田"}}]}"""
        val place = pickPlace(jpJson)
        assertNotNull(place)
        assertEquals("東京 · 千代田", place?.name)

        val frJson = """{"features":[{"geometry":{"coordinates":[2.3,48.8]},"properties":{"name":"Paris","countrycode":"FR"}}]}"""
        assertNull(pickPlace(frJson))

        val routeJson = """{"code":"Ok","routes":[{"distance":1500,"duration":120,"geometry":{"coordinates":[[134,34],[134.01,34.01]]}}]}"""
        val route = readRoute(routeJson)
        assertNotNull(route)
        assertEquals(1500.0, route!!.distanceM, 0.01)
        assertEquals(2, route.line.size)
    }

    @Test
    fun formatDistanceAndVoiceLineAreConsistentAcrossLocales() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            assertEquals("1.5 公里", formatDistance(1500.0))
        } finally {
            Locale.setDefault(prev)
        }
        assertTrue(voiceLine("far", 640.0, 60).contains("前方測速"))
        assertTrue(voiceLine("mid", 320.0, 60).contains("測速接近"))
        assertTrue(voiceLine("near", 120.0, 60).contains("即將通過"))
        assertFalse(voiceLine("near", 120.0, 60).contains("門檻"))
        assertEquals("", cam("a", 35.0, 139.0, direction = "未標示").directionLabel())
        assertEquals("上行", cam("a", 35.0, 139.0, direction = "上行").directionLabel())
    }
}
