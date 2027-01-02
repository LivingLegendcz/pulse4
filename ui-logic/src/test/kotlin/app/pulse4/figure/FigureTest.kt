package app.pulse4.figure

import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.ui.MuscleSearch
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FigureTest {
    private fun demo(id: String) = Movements.all.getValue(id).let { Demo(it, it.load, Demo.Seat.NONE) }

    @Test
    fun everyExerciseHasADemonstrationWithMusclesAndAdvice() {
        val silent = ExerciseCatalog.entries.filter { e -> Movements.of(e)?.muscles.isNullOrEmpty() }.map { it.demo }
        assertEquals(listOf("CORPSE"), silent, "jen poloha k odpočinku žádný sval nezapojí")
        val used = ExerciseCatalog.entries.map { Movements.of(it)!!.movement.id }.toSet()
        assertEquals(emptySet(), Movements.all.keys - used)
        assertEquals(emptyList(), Movements.all.values.filter { listOf(it.title, it.howTo, it.watchOut).any(String::isBlank) }.map { it.id })
        // Na silovém cviku musí být vidět, co posiluje.
        val strength = setOf(ExerciseGroup.CHEST, ExerciseGroup.BACK, ExerciseGroup.ARMS)
        val idle = ExerciseCatalog.entries.filter { it.group in strength && it.common && Effect.STRENGTHENS !in Movements.of(it)!!.muscles.values }.map { it.key }
        assertEquals(emptyList(), idle)
    }

    @Test
    fun squatAlsoSteadiesTheCoreAndAWheelchairLeavesTheLegsOut() {
        val squat = demo("SQUAT")
        assertEquals(Effect.STRENGTHENS, squat.muscles[Muscle.QUADS])
        assertEquals(Effect.STEADIES, squat.muscles[Muscle.ABS])
        assertEquals(Effect.STRENGTHENS, squat.byEffect.first().first)
        assertTrue(Muscle.QUADS !in squat.copy(seat = Demo.Seat.WHEELCHAIR).muscles)
    }

    /** Paže jde mezi polohami obloukem; cestou se nesloží víc než v krajních polohách. */
    @Test
    fun armsDoNotFoldOnTheWay() {
        fun reach(f: Frame) = listOf(LIMBS to LIMBS + 2, LIMBS + 3 to LIMBS + 5).map { (shoulder, hand) -> (f.joints[hand] - f.joints[shoulder]).length }
        val folded = Movements.all.keys.map(::demo).filter { "close" !in it.place && "loop" !in it.place }.filter { demo ->
            val scene = FigureScene(demo)
            val least = demo.movement.poses.indices.map { reach(scene.pose(it)) }
            over(scene, 60).any { f -> reach(f).withIndex().any { (i, r) -> r < least.minOf { it[i] } - 0.1 } }
        }
        assertEquals(emptyList(), folded.map { it.movement.id })
    }

    /** Náčiní, které má cvik v názvu, figurína opravdu ukazuje. */
    @Test
    fun gearFromTheNameIsShown() {
        val shown = mapOf(
            "(?<!IT_|_IT)_BAND(?![A-Z])|(^|/)BAND(ED)?_|WITH_BAND" to "band|elastic|anklepull",
            "SUSPENDED|TRX_|(?<![A-Z])RING_(?!HANDSTAND)|^SUSPENSION/(?!.*HAMSTRING_STRETCH|STRETCH|LEG_LOWERING)" to "strap",
            "SWISS_BALL|MEDICINE_BALL|WITH_BALL(?!_BAND)|BOSU|ON_A_BALL" to "ball|bosu|med",
            "CABLE" to "cable|pullbar|anklepull", "FOAM_ROLLER" to "roll", "SLIDING|SLIDE_OUT" to "disc|slid", "TOWEL" to "towel|disc",
            "JUMP_ROPE|(DOUBLE|TRIPLE)_UNDER" to "jumprope", "KETTLEBELL_(?!LEG)" to "kettle|goblet", "BARBELL" to "bar", "WEIGHT_PLATE|PLATE_RAISE" to "plate",
            "^SANDBAG/(?!PLANK|BEAR_CRAWL)" to "bag", "AB_WHEEL" to "wheel",
        ).map { (name, gear) -> Regex(name) to Regex(gear) }
        val missing = ExerciseCatalog.entries.flatMap { e ->
            val demo = Movements.of(e)!!
            val seen = (demo.place.keys + demo.load).joinToString(" ")
            shown.filter { (name, gear) -> name.containsMatchIn(e.key) && !gear.containsMatchIn(seen) }.map { "${e.key} ${e.demo} ${it.first}" }
        }
        assertEquals("", missing.joinToString("\n"))
    }

    /** Překlep v názvu pomůcky by ji tiše vynechal. */
    @Test
    fun everyAidIsKnown() {
        val placed = Movements.all.values.flatMap { it.place.keys }.toSet()
        assertEquals(emptySet(), ExerciseCatalog.entries.flatMap { Movements.of(it)!!.aids.keys }.toSet() - Aids.known - placed)
    }

    /** Žádná končetina se mezi polohami neutrhne a celé tělo zůstane v záběru ze všech stran. */
    @Test
    fun movementsAreContinuousAndStayInViewAllTheWayRound() {
        val torn = Movements.all.values.mapNotNull { m ->
            val scene = FigureScene(demo(m.id))
            val steps = over(scene).map { it.joints }
            val jump = steps.zipWithNext { a, b -> a.indices.maxOf { (a[it] - b[it]).length } }.max()
            "${m.id} %.2f".format(jump).takeIf { jump > JUMP }
        }
        assertEquals(emptyList(), torn)
        val outside = Movements.all.values.flatMap { m ->
            val scene = FigureScene(demo(m.id))
            val joints = m.poses.indices.flatMap { scene.pose(it).joints }
            (0 until 360 step 45).filter { yaw -> scene.camera(yaw.toDouble(), ASPECT).matrix(ASPECT).let { view -> joints.any { !inside(view, it) } } }.map { "${m.id} $it" }
        }
        assertEquals(emptyList(), outside)
    }

    private fun over(scene: FigureScene, count: Int = (scene.seconds * 60).toInt()) = (0..count).map { scene.at(scene.seconds * it / count) }

    /** Kde je výdrž cílem cviku, tam figurína opravdu zůstane stát. */
    @Test
    fun holdsStopInThePosition() {
        fun rest(demo: Demo): Double {
            val frames = over(FigureScene(demo), 200).map { f -> f.joints.drop(LIMBS) }
            val still = frames.zipWithNext { a, b -> a.zip(b).all { (x, y) -> (x - y).length < 0.002 } }
            return still.fold(0 to 0) { (best, run), now -> (if (now) run + 1 else 0).let { maxOf(best, it) to it } }.first * FigureScene(demo).seconds / 200
        }
        val named = ExerciseCatalog.entries.filter { Regex("STATIC_(?!.*ALTERN)|ISOMETRIC|WALL_SIT|_HOLDS?$").containsMatchIn(it.name) && "WITH_STATIC" !in it.name && "KNEE_HOLD" !in it.name }.map { Movements.of(it)!! }
        assertEquals(emptyList(), named.filter { rest(it) < 2.5 }.map { it.movement.id })
        assertEquals(emptyList(), listOf("WALL_SQUAT", "PLANK", "SIDE_PLANK", "WARRIOR_2", "CALF_STRETCH").filter { rest(demo(it)) < 7 })
        assertTrue(rest(demo("SQUAT")) < 1.5)
    }

    /** Nic neprochází zemí ani bednou, ani u cviku s vlastním náčiním nebo vsedě. */
    @Test
    fun limbsStayAboveTheFloorAndOutOfBoxes() {
        val demos = ExerciseCatalog.entries.map { Movements.of(it)!! }.distinctBy { listOf(it.movement.id, it.load, it.seat, it.aids) }
        val wrong = demos.flatMap { demo ->
            val stairs = "stairs" in demo.movement.place
            over(FigureScene(demo), 30).flatMap { f ->
                val boxes = f.parts.filter { it.shape is Shape.Block && it.basis === Basis.WORLD && !stairs }
                f.joints.mapIndexedNotNull { i, p ->
                    val boxed = boxes.any { b -> (b.shape as Shape.Block).let { (p - b.at).run { abs(x) < it.x / 2 - DEEP && abs(y) < it.y / 2 - DEEP && abs(z) < it.z / 2 - DEEP } } }
                    "${demo.movement.id} ${demo.load} $i".takeIf { i >= LIMBS && (p.y < 0.0 || boxed) }
                }
            }.distinct()
        }
        assertEquals(emptyList(), wrong)
    }

    /** Kdykoli je švihadlo pod tělem, jsou nohy ve vzduchu nad ním. */
    @Test
    fun figureJumpsOverTheRopeEveryTime() {
        val passes = Movements.all.values.filter { it.load == "jumprope" }.associate { m ->
            val under = over(FigureScene(demo(m.id)), 600).map { f ->
                val feet = f.joints.drop(LEGS).chunked(3)
                val rope = f.parts.filter { r -> r.shape == f.parts.first().shape && abs(r.at.z) < 0.15 && r.at.y < 0.5 && feet.any { (_, ankle, toe) -> r.at.x in ankle.x - 0.05..toe.x } }.maxOfOrNull { it.at.y }
                if (rope != null) assertTrue(feet.all { (_, _, toe) -> toe.y - 0.02 > rope }, "${m.id} $rope")
                rope != null
            }
            m.id to under.zipWithNext().count { (a, b) -> !a && b }
        }
        assertEquals(listOf(1, 2, 3), listOf("ROPE_JUMP", "ROPE_DOUBLE", "ROPE_TRIPLE").map { passes[it] })
        assertTrue(passes.values.all { it > 0 })
    }

    /** Dva pohyby, které mají v aplikaci jiný název, vypadají jinak. */
    @Test
    fun everyMovementLooksDifferent() {
        val looks = Movements.all.values.groupBy { Triple(it.load, it.hold, it.place) }.values.flatMap { group ->
            val seen = group.map { m -> m.id to FigureScene(demo(m.id)).let { s -> over(s, 24).flatMap { f -> f.joints.flatMap { listOf(it.x, it.y, it.z) } } } }
            seen.flatMapIndexed { i, a -> seen.drop(i + 1).filter { b -> a.second.zip(b.second).all { (x, y) -> abs(x - y) < 0.06 } }.map { a.first + "=" + it.first } }
        }
        assertEquals(emptyList(), looks)
    }

    /** Zvednuté paže nenafouknou hrudník: vedle něj je ve výšce podpaží vzduch. */
    @Test
    fun raisedArmsDoNotInflateTheChest() {
        val scene = FigureScene(demo("JUMPING_JACK"))
        val top = over(scene).maxBy { it.joints[LIMBS + 2].y }
        val camera = scene.camera(FRONT, 1.0)
        fun hit(side: Double) = (V3(0.0, top.joints[1].y - 0.2, 0.0) + camera.right * side - camera.eye).unit.let { BodyMesh.body.muscleAt(camera.eye, it, top.bones) }
        assertEquals(listOf(Muscle.CHEST, null), listOf(hit(0.14), hit(0.225)))
    }

    private fun inside(m: FloatArray, p: V3): Boolean {
        fun row(i: Int) = m[i] * p.x + m[i + 4] * p.y + m[i + 8] * p.z + m[i + 12]
        return row(3) > 0 && abs(row(0)) < row(3) && abs(row(1)) < row(3)
    }

    @Test
    fun repetitionReturnsToItsStart() {
        val scene = FigureScene(demo("SQUAT"))
        val start = scene.at(0.0).bones
        assertTrue(start.zip(scene.at(scene.seconds).bones.toList()).all { (a, b) -> abs(a - b) < 1e-4 })
        assertTrue(start.zip(scene.at(scene.seconds / 2).bones.toList()).any { (a, b) -> abs(a - b) > 0.1 })
    }

    /** Klepnutí na figurínu zepředu a zezadu najde sval, na který člověk míří. */
    @Test
    fun tappingTheFigurePicksTheMuscleUnderTheFinger() {
        val scene = FigureScene(Demo(Movements.standing, "", Demo.Seat.NONE))
        val bones = scene.at(0.0).bones
        fun at(yaw: Double, height: Double, side: Double): Muscle? {
            val camera = scene.camera(yaw, 1.0)
            return BodyMesh.body.muscleAt(camera.eye, (V3(0.0, height, 0.0) + camera.right * side - camera.eye).unit, bones)
        }
        assertEquals(listOf(Muscle.CHEST, Muscle.ABS, Muscle.QUADS), listOf(at(FRONT, 1.30, 0.08), at(FRONT, 1.08, 0.03), at(FRONT, 0.68, 0.10)))
        assertEquals(listOf(Muscle.GLUTES, Muscle.HAMSTRINGS, Muscle.CALVES), listOf(at(-FRONT, 0.92, 0.08), at(-FRONT, 0.66, 0.10), at(-FRONT, 0.36, 0.13)))
        assertEquals(null, at(FRONT, 1.2, 0.9))
    }

    @Test
    fun smallBodyShowsEveryMuscleFromItsSide() {
        val map = BodyMap.standing
        fun lit(muscle: Muscle): Pair<Int, Int> {
            val colors = map.paint(1) { if (it == muscle) 2 else null }
            val (front, back) = colors.indices.filter { colors[it] == 2 }.partition { it % map.width < map.width / 2 }
            return front.size to back.size
        }
        Muscle.entries.forEach { muscle ->
            val (front, back) = lit(muscle)
            assertTrue(front + back > 40, "$muscle je na ikoně vidět: $front + $back")
        }
        assertEquals(0, lit(Muscle.CHEST).second, "prsní svaly zezadu")
        assertTrue(lit(Muscle.GLUTES).let { (front, back) -> front * 5 < back }, "hýždě jsou hlavně zezadu")
        assertEquals(0, map.paint(1) { null }.first(), "okolí postavy je průhledné")
    }

    @Test
    fun searchByMuscleStartsWithWhatStrengthensIt() {
        val glutes = MuscleSearch.find("", Muscle.GLUTES)
        assertEquals(Effect.entries.toList(), glutes.map { it.first })
        assertTrue(glutes.first().second.first().common)
        val squats = MuscleSearch.find("dřep", Muscle.QUADS).flatMap { it.second }
        assertTrue(squats.any { it.key == "SQUAT/SQUAT" } && squats.all { Muscle.QUADS in Movements.of(it)!!.muscles })
    }

    private companion object {
        const val ASPECT = 1.0
        const val LIMBS = 4
        const val LEGS = 10
        const val DEEP = 0.03
        const val JUMP = 0.22
        const val FRONT = -90.0
    }
}
