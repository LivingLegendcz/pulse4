@file:Suppress("MagicNumber") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

/** Kosti, na které je navázaný povrch těla. Pořadí odpovídá číslům v `body.bin`. */
internal object Rig {
    private val rest = Skeleton.solve(Pose.REST)
    private val bind: List<Bone> = bones(rest, rest.arms.mapIndexed { i, a -> Palm(rest.chest.r * -Skeleton.SIDES[i].second + a.forearm().f * 0.25, 0f) })
    val size: Int = bind.size

    /** Otočení a posun každé kosti proti klidové poloze jako duální kvaternion (8 čísel na kost) pro grafický čip. */
    fun write(s: Skeleton, palms: List<Palm>, out: FloatArray) = bones(s, palms).forEachIndexed { i, bone ->
        val from = bind[i]
        val turn = bone.basis * from.basis.inverse()
        val q = Quat.of(turn)
        val t = bone.at - turn * from.at
        val v = V3(q.x, q.y, q.z)
        val d = (t * q.w + (t cross v)) * 0.5
        floatArrayOf(q.x.toFloat(), q.y.toFloat(), q.z.toFloat(), q.w.toFloat(), d.x.toFloat(), d.y.toFloat(), d.z.toFloat(), (-0.5 * (t dot v)).toFloat()).copyInto(out, i * 8)
    }

    private fun Basis.inverse() = Basis(V3(f.x, u.x, r.x), V3(f.y, u.y, r.y), V3(f.z, u.z, r.z))

    private fun bones(s: Skeleton, palms: List<Palm>): List<Bone> {
        val chest = s.chest
        val trunk = listOf(
            Bone(s.pelvis, s.center),
            Bone(s.pelvis.towards(chest, 0.5), s.center + s.pelvis.u * 0.10),
            Bone(chest, s.waist),
            Bone(chest.towards(s.headBasis, 0.5), s.neck),
            Bone(s.headBasis, s.neck + s.headBasis.u * 0.10 + s.headBasis.f * 0.01),
        )
        return trunk + listOf(1, 0).flatMap { i -> arm(s, i, palms[i].normal) + leg(s, i) }
    }

    private fun arm(s: Skeleton, i: Int, palm: V3): List<Bone> {
        val a = s.arms[i]
        val sign = Skeleton.SIDES[i].second
        val chest = s.chest
        val collar = s.neck - chest.u * 0.03 + chest.r * (sign * 0.025)
        val full = Basis.along(-a.upper, a.bend)
        // Rameno se vytáčí méně než loket, jinak by se kůže na něm zkroutila.
        val hanging = chest * Basis.along(V3(0.0, 0.72, -sign * 0.69), V3.X)
        val swung = Basis.arc(-hanging.u, a.upper) * hanging
        val lower = a.forearm()
        val hand = Basis.along(-a.hand, palm)
        val straight = Basis.arc(-hand.u, a.lower) * hand
        return listOf(
            Bone(Basis.arc(chest * V3(0.0, -0.025, sign * 0.16), a.shoulder - collar) * chest, collar),
            Bone(swung.towards(full, 0.4), a.shoulder), Bone(full, a.shoulder),
            Bone(lower, a.elbow), Bone(lower.towards(straight, 0.62), a.elbow), Bone(hand, a.wrist),
        )
    }

    private fun leg(s: Skeleton, i: Int): List<Bone> {
        val l = s.legs[i]
        val thigh = (l.knee - l.hip).unit
        val shin = (l.ankle - l.knee).unit
        val full = Basis.along(-thigh, -l.bend)
        val swung = Basis.arc(-s.pelvis.u, thigh) * s.pelvis
        val toe = l.toe.unit
        val top = (-shin).off(toe).or({ full.f }, 0.05)
        val ball = l.ankle + toe * 0.115 - top * 0.045
        // Zvednutá pata: prsty zůstanou na zemi.
        val bent = toe.y < -0.12 && ball.y < 0.12
        val toes = if (bent) Basis.along(V3.Y, V3(toe.x, 0.0, toe.z)) else Basis.along(top, toe)
        return listOf(
            Bone(swung.towards(full, 0.45), l.hip), Bone(full, l.hip), Bone(Basis.along(-shin, -shin cross full.r), l.knee),
            Bone(Basis.along(top, toe), l.ankle), Bone(toes, ball),
        )
    }
}
