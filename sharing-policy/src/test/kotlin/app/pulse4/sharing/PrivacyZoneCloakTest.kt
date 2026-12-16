package app.pulse4.sharing

import app.pulse4.analytics.Geo
import app.pulse4.domain.TrackPoint
import java.util.Random as JavaRandom
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Zóna soukromí má před příjemcem, který vidí několik sdílených tras, utajit chráněné místo (typicky domov).
 * Nestačí, že žádný bod uvnitř zóny neopustí telefon: z míst, kde trasy začínají, se nesmí dát dopočítat střed.
 */
class PrivacyZoneCloakTest {
    private val homeLat = 50.0755
    private val homeLon = 14.4378
    private val mPerDegLat = 111_320.0
    private val mPerDegLon = 111_320.0 * cos(Math.toRadians(homeLat))

    /** Běh z domu směrem [bearingDeg], 2 km: bod každých 3–8 m s šumem polohy do ±4 m, jako skutečný záznam hodinek. */
    private fun runFromHome(bearingDeg: Double, rnd: Random): List<TrackPoint> {
        val b = Math.toRadians(bearingDeg)
        var d = 0.0
        val out = ArrayList<TrackPoint>()
        var i = 0
        while (d < 2_000.0) {
            val north = d * cos(b) + rnd.nextDouble(-4.0, 4.0)
            val east = d * sin(b) + rnd.nextDouble(-4.0, 4.0)
            out += TrackPoint(tMs = i++ * 2_000L, lat = homeLat + north / mPerDegLat, lon = homeLon + east / mPerDegLon)
            d += rnd.nextDouble(3.0, 8.0)
        }
        return out
    }

    private fun circumcenter(p: List<RoutePoint>): Pair<Double, Double> {
        val xy = p.map { (it.lon - homeLon) * mPerDegLon to (it.lat - homeLat) * mPerDegLat }
        val (ax, ay) = xy[0]; val (bx, by) = xy[1]; val (cx, cy) = xy[2]
        val d = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by))
        val ux = ((ax * ax + ay * ay) * (by - cy) + (bx * bx + by * by) * (cy - ay) + (cx * cx + cy * cy) * (ay - by)) / d
        val uy = ((ax * ax + ay * ay) * (cx - bx) + (bx * bx + by * by) * (ax - cx) + (cx * cx + cy * cy) * (bx - ax)) / d
        return (homeLat + uy / mPerDegLat) to (homeLon + ux / mPerDegLon)
    }

    @Test
    fun `three shared runs from home do not reveal the hidden home position`() {
        // Zóna tak, jak ji ukládá nastavení: se zvoleným tajným posunem. Zkouší se víc zón a víc trojic běhů.
        val errors = (1L..40L).map { seed ->
            val zone = PrivacyZone(homeLat, homeLon, 200.0).cloaked(JavaRandom(seed))
            val rnd = Random(seed)
            val firstVisible = listOf(15.0, 140.0, 260.0).mapIndexed { i, bearing ->
                val shared = ActivityProjector.sanitizedRoute(runFromHome(bearing + seed, rnd), listOf(zone), salt = "run-$seed-$i")
                assertTrue(shared.none { zone.contains(it.lat, it.lon) }, "a point inside the zone left the phone")
                shared.first()
            }
            val (lat, lon) = circumcenter(firstVisible)
            Geo.haversineM(homeLat, homeLon, lat, lon)
        }
        assertTrue(
            errors.min() > 40.0,
            "a recipient recovers the hidden home position to within ${"%.1f".format(errors.min())} m by fitting a circle " +
                "through the first visible point of three shared runs",
        )
    }

    @Test
    fun `the place the user entered always stays well inside the hidden area`() {
        for (seed in 1L..200L) {
            val zone = PrivacyZone(homeLat, homeLon, 200.0).cloaked(JavaRandom(seed))
            for (bearing in 0 until 360 step 15) {
                val b = Math.toRadians(bearing.toDouble())
                val lat = homeLat + 115.0 * cos(b) / mPerDegLat
                val lon = homeLon + 115.0 * sin(b) / mPerDegLon
                assertTrue(zone.contains(lat, lon), "a point 115 m from home is visible (seed $seed, bearing $bearing)")
            }
        }
    }

    @Test
    fun `the secret shift is chosen once and survives storage`() {
        val zone = PrivacyZone(homeLat, homeLon, 200.0)
        assertFalse(zone.isCloaked)
        val cloaked = zone.cloaked(JavaRandom(1))
        assertTrue(cloaked.isCloaked)
        assertEquals(cloaked, cloaked.cloaked(JavaRandom(2)), "choosing again would let repeated routes average the shift out")
        assertNotEquals(cloaked, zone.cloaked(JavaRandom(2)), "each zone gets its own shift")
        val stored = Projector.json.encodeToString(PrivacyZone.serializer(), cloaked)
        assertEquals(cloaked, Projector.json.decodeFromString(PrivacyZone.serializer(), stored))
        // Zóna uložená starší verzí aplikace se načte a skrývá dál aspoň původní kruh.
        val legacy = Projector.json.decodeFromString(PrivacyZone.serializer(), """{"lat":$homeLat,"lon":$homeLon,"radiusM":200.0}""")
        assertTrue(legacy.contains(homeLat, homeLon))
        assertEquals(listOf(cloaked), PrivacyZone.cloakAll(listOf(cloaked), JavaRandom(3)))
        assertTrue(PrivacyZone.cloakAll(listOf(zone, cloaked), JavaRandom(3)).all { it.isCloaked })
    }

    @Test
    fun `the same activity is always cut at the same place and different activities are not`() {
        val zone = PrivacyZone(homeLat, homeLon, 200.0).cloaked(JavaRandom(7))
        val track = runFromHome(80.0, Random(7))
        val first = ActivityProjector.sanitizedRoute(track, listOf(zone), salt = "a1")
        assertEquals(first, ActivityProjector.sanitizedRoute(track, listOf(zone), salt = "a1"), "a resend must not move the cut")
        val starts = (1..8).map { ActivityProjector.sanitizedRoute(track, listOf(zone), salt = "a$it").first() }.toSet()
        assertTrue(starts.size > 4, "the cut after the zone is the same for every activity")
    }

    @Test
    fun `a route that never touches a zone is shared whole`() {
        val zone = PrivacyZone(homeLat + 1.0, homeLon, 200.0).cloaked(JavaRandom(7))
        val track = runFromHome(80.0, Random(7)).take(100)
        assertEquals(100, ActivityProjector.sanitizedRoute(track, listOf(zone), salt = "a1").size)
    }
}
