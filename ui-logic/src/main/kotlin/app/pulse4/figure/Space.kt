package app.pulse4.figure

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Bod nebo směr. Figurína stojí čelem k ose x, osa y míří nahoru a z k její pravé ruce; jednotka je metr. */
data class V3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: V3) = V3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: V3) = V3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = V3(x * k, y * k, z * k)
    operator fun unaryMinus() = V3(-x, -y, -z)
    infix fun dot(o: V3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: V3) = V3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length: Double get() = sqrt(this dot this)
    val unit: V3 get() = length.let { if (it > TINY) this * (1 / it) else this }

    /** Složka kolmá na jednotkový směr [axis]. */
    fun off(axis: V3) = this - axis * (this dot axis)
    fun or(other: () -> V3, atLeast: Double) = if (length > atLeast) unit else other().unit

    companion object {
        val X = V3(1.0, 0.0, 0.0)
        val Y = V3(0.0, 1.0, 0.0)
        val Z = V3(0.0, 0.0, 1.0)
        private const val TINY = 1e-9
    }
}

internal fun rad(degrees: Double) = degrees * PI / 180

/** Natočení části těla: dopředu, nahoru a doprava. */
class Basis(val f: V3, val u: V3, val r: V3) {
    fun pitch(deg: Double) = turn(deg) { c, s -> Basis(f * c - u * s, u * c + f * s, r) }
    fun roll(deg: Double) = turn(deg) { c, s -> Basis(f, u * c + r * s, r * c - u * s) }
    fun twist(deg: Double) = turn(deg) { c, s -> Basis(f * c + r * s, u, r * c - f * s) }
    operator fun times(v: V3) = f * v.x + u * v.y + r * v.z
    operator fun times(o: Basis) = Basis(this * o.f, this * o.u, this * o.r)

    /** Na půl cesty (podle [t]) k natočení [o]. */
    fun towards(o: Basis, t: Double): Basis {
        val a = Quat.of(this)
        val b = Quat.of(o)
        return (a * (1 - t) + b * (if (a dot b < 0) -t else t)).basis()
    }

    private inline fun turn(deg: Double, make: (Double, Double) -> Basis) = make(cos(rad(deg)), sin(rad(deg)))

    companion object {
        val WORLD = Basis(V3.X, V3.Y, V3.Z)

        /** Osa kosti [up] je přesná, [front] se k ní srovná do pravého úhlu. */
        fun along(up: V3, front: V3): Basis {
            val u = up.unit
            val f = front.off(u).unit
            return Basis(f, u, f cross u)
        }

        /** Nejkratší otočení ze směru [a] do směru [b]. */
        fun arc(a: V3, b: V3): Basis {
            val from = a.unit
            val to = b.unit
            val c = from dot to
            if (c < OPPOSITE) return WORLD
            val q = from cross to
            return Quat(1 + c, q.x, q.y, q.z).basis()
        }

        private const val OPPOSITE = -0.9999
    }
}

class Quat(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Quat) = Quat(w + o.w, x + o.x, y + o.y, z + o.z)
    operator fun times(k: Double) = Quat(w * k, x * k, y * k, z * k)
    infix fun dot(o: Quat) = w * o.w + x * o.x + y * o.y + z * o.z

    fun basis(): Basis {
        val n = this * (1 / sqrt(this dot this))
        return with(n) {
            Basis(
                V3(1 - 2 * (y * y + z * z), 2 * (x * y + z * w), 2 * (x * z - y * w)),
                V3(2 * (x * y - z * w), 1 - 2 * (x * x + z * z), 2 * (y * z + x * w)),
                V3(2 * (x * z + y * w), 2 * (y * z - x * w), 1 - 2 * (x * x + y * y)),
            )
        }
    }

    companion object {
        fun of(b: Basis): Quat {
            val (xx, yx, zx) = b.f
            val (xy, yy, zy) = b.u
            val (xz, yz, zz) = b.r
            // Největší složka se počítá přímo, ostatní z ní, aby se nedělilo číslem blízkým nule.
            val parts = listOf(1 + xx + yy + zz, 1 + xx - yy - zz, 1 - xx + yy - zz, 1 - xx - yy + zz)
            val s = sqrt(max(parts.max(), 0.0)) * 2
            return when (parts.indexOf(parts.max())) {
                0 -> Quat(s / 4, (zy - yz) / s, (xz - zx) / s, (yx - xy) / s)
                1 -> Quat((zy - yz) / s, s / 4, (xy + yx) / s, (xz + zx) / s)
                2 -> Quat((xz - zx) / s, (xy + yx) / s, s / 4, (yz + zy) / s)
                else -> Quat((yx - xy) / s, (xz + zx) / s, (yz + zy) / s, s / 4)
            }
        }
    }
}

/** Kost v prostoru: natočení a počátek. */
class Bone(val basis: Basis, val at: V3)

internal fun near(a: Double, b: Double) = abs(a - b) < 1e-6
