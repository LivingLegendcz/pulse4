@file:Suppress("MagicNumber") // rozložení bajtů v body.bin a složek vektorů

package app.pulse4.figure

import java.io.DataInputStream

/**
 * Povrch těla v klidové poloze. Vznikl z otevřeného modelu MakeHuman (CC0), upraveného na figurínu v dresu a botách.
 * `body.bin` vyrábí skripty ze složky `cviky-figurina` mimo repozitář; čísla jsou po sloupcích, aby se dobře zabalila.
 */
class BodyMesh private constructor(
    val indices: ShortArray, private val open: FloatArray, private val fist: Map<Int, V3>,
    private val bones: ByteArray, private val muscles: ByteArray, private val marks: ByteArray,
) {
    private val count = open.size / 3

    private fun position(i: Int) = V3(open[i * 3].toDouble(), open[i * 3 + 1].toDouble(), open[i * 3 + 2].toDouble())

    /** Řádky vrcholů pro grafický čip: poloha, normála, 4 kosti, 4 váhy, vzdálenost k okraji 4 účinků, 4 údaje o povrchu. */
    fun vertices(effects: Map<Muscle, Effect>, palms: List<Palm>): FloatArray {
        val at = Array(count) { i -> fist[i]?.let { position(i) + it * palms[if (open[i * 3 + 2] > 0) 1 else 0].closed.toDouble() } ?: position(i) }
        val normals = Array(count) { V3(0.0, 0.0, 0.0) }
        for (t in indices.indices step 3) {
            val (a, b, c) = List(3) { indices[t + it].toInt() and 0xFFFF }
            val n = (at[b] - at[a]) cross (at[c] - at[a])
            normals[a] += n
            normals[b] += n
            normals[c] += n
        }
        val out = FloatArray(count * STRIDE)
        repeat(count) { i ->
            val n = normals[i].unit
            val o = i * STRIDE
            floatArrayOf(at[i].x.toFloat(), at[i].y.toFloat(), at[i].z.toFloat(), n.x.toFloat(), n.y.toFloat(), n.z.toFloat()).copyInto(out, o)
            for (k in 0 until 4) {
                out[o + 6 + k] = bones[k * 2 * count + i].toFloat()
                out[o + 10 + k] = (bones[(k * 2 + 1) * count + i].toInt() and 0xFF) / 255f
                out[o + 18 + k] = marks[k * count + i] / MARK_SCALE[k]
            }
            edges(i, effects).copyInto(out, o + 14)
        }
        return out
    }

    /** Jak hluboko uvnitř zvýrazněného svalu vrchol leží (v metrech, záporně vně), zvlášť pro každý účinek. */
    private fun edges(i: Int, effects: Map<Muscle, Effect>): FloatArray {
        val inside = FloatArray(Effect.entries.size) { FAR }
        var plain = FAR
        for (k in 0 until NEAREST) {
            val depth = muscles[(k * 2 + 1) * count + i] / SCALE
            val effect = effects[Muscle.entries[muscles[k * 2 * count + i].toInt()]]
            if (effect == null) plain = maxOf(plain, depth) else inside[effect.ordinal] = maxOf(inside[effect.ordinal], depth)
        }
        return FloatArray(inside.size) { e ->
            val rival = inside.filterIndexed { other, _ -> other != e }.fold(plain, ::maxOf)
            minOf(inside[e], (inside[e] - rival) / 2)
        }
    }

    /** Sval na povrchu u místa, kam paprsek z [eye] směrem [ray] dopadne na tělo v poloze [pose] (z [Rig.write]). */
    fun muscleAt(eye: V3, ray: V3, pose: FloatArray): Muscle? {
        var best: Int? = null
        var nearest = Double.MAX_VALUE
        repeat(count) { i ->
            val p = Skin.move(position(i), pose, bones, count, i) - eye
            val along = p dot ray
            val aside = p.off(ray).length
            // Blízko paprsku rozhoduje hloubka, aby se skrz tělo nevybral sval na zádech.
            if (aside < TOUCH && along + aside < nearest) { nearest = along + aside; best = i }
        }
        return best?.let(::muscle)
    }

    /** Sval, do kterého vrchol [i] patří. */
    fun muscle(i: Int): Muscle? = Muscle.entries[muscles[i].toInt()].takeIf { muscles[count + i] > 0 }

    /** Všechny vrcholy v poloze [pose] (z [Rig.write]). */
    fun posed(pose: FloatArray): List<V3> = List(count) { Skin.move(position(it), pose, bones, count, it) }

    inline fun triangles(each: (Int, Int, Int) -> Unit) {
        for (t in indices.indices step 3) each(indices[t].toInt() and 0xFFFF, indices[t + 1].toInt() and 0xFFFF, indices[t + 2].toInt() and 0xFFFF)
    }

    companion object {
        const val STRIDE = 22
        private const val NEAREST = 5
        private const val FAR = -0.04f
        private const val SCALE = 2500f
        private const val TOUCH = 0.025
        private val MARK_SCALE = floatArrayOf(SCALE, 1f, SCALE, 100f)
        private const val UNITS = 8000f

        val body: BodyMesh by lazy { DataInputStream(BodyMesh::class.java.getResourceAsStream("/app/pulse4/figure/body.bin")!!.buffered()).use(::read) }

        private fun read(data: DataInputStream): BodyMesh {
            fun bytes(n: Int) = ByteArray(n).also(data::readFully)
            fun shorts(n: Int): IntArray = bytes(n * 2).let { b -> IntArray(n) { (b[it].toInt() shl 8) or (b[n + it].toInt() and 0xFF) } }
            fun rising(n: Int) = shorts(n).also { for (i in 1 until n) it[i] = (it[i] + it[i - 1]).toShort().toInt() }
            val (vertices, corners, moving) = shorts(3)
            val axes = List(3) { rising(vertices) }
            val hands = rising(moving)
            val close = List(3) { shorts(moving) }
            return BodyMesh(
                open = FloatArray(vertices * 3) { axes[it % 3][it / 3] / UNITS },
                fist = hands.indices.associate { hands[it] to V3(close[0][it].toDouble(), close[1][it].toDouble(), close[2][it].toDouble()) * (1.0 / UNITS) },
                bones = bytes(vertices * 8), muscles = bytes(vertices * NEAREST * 2), marks = bytes(vertices * 4),
                indices = rising(corners and 0xFFFF).let { c -> ShortArray(c.size) { c[it].toShort() } },
            )
        }
    }
}

/** Stejný výpočet jako ve vertex shaderu, jen pro dotyk prstem. */
internal object Skin {
    fun move(p: V3, pose: FloatArray, bones: ByteArray, count: Int, i: Int): V3 {
        val sum = FloatArray(8)
        var straight = V3(0.0, 0.0, 0.0)
        for (k in 0 until 4) {
            val b = bones[k * 2 * count + i] * 8
            val first = bones[i] * 8
            val same = (0 until 4).sumOf { (pose[first + it] * pose[b + it]).toDouble() } >= 0
            val w = (bones[(k * 2 + 1) * count + i].toInt() and 0xFF) / 255f
            straight += moved(p) { pose[b + it].toDouble() } * w.toDouble()
            for (c in sum.indices) sum[c] += pose[b + c] * if (same) w else -w
        }
        return moved(p) { sum[it].toDouble() } * (1 - BLEND) + straight * BLEND
    }

    /** Bod posunutý duálním kvaternionem, jehož osm složek vrací [part]. */
    private fun moved(p: V3, part: (Int) -> Double): V3 {
        val q = Quat(part(3), part(0), part(1), part(2))
        val r = V3(q.x, q.y, q.z)
        val d = V3(part(4), part(5), part(6))
        return q.basis() * p + (d * q.w - r * part(7) + (r cross d)) * (2 / (q dot q))
    }

    /** Stejné číslo je v shaderu. */
    private const val BLEND = 0.8
}
