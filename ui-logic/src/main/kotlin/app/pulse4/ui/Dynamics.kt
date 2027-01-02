package app.pulse4.ui

import app.pulse4.training.ExerciseCatalog

/** Cviky rychlou silou: výskoky, švihadlo, hody, švihy a vzpěračské cviky. Poznají se podle pohybu, který figurína předvádí. */
internal val EXPLOSIVE = (
    "JUMP_SQUAT JUMP_SQUAT_HOLD JUMP_STAR LUNGE_JUMP SPLIT_JACK BOX_JUMP BOX_JUMP_OVER DEPTH_JUMP JUMPING_JACK SKATER SHUFFLE SPRINT " +
        "ROPE_JUMP ROPE_DOUBLE ROPE_TRIPLE ROPE_CROSS ROPE_JOG BURPEE BURPEE_BOX BURPEE_PULL_UP BURPEE_OVER SQUAT_THRUST PLANK_JACK PLANK_HOP PUSH_UP_JUMP PUSH_UP_JUMP_HOLD " +
        "WALL_BALL SLAM THROW CHEST_PASS SWING SWING_ONE SWING_OVER CLEAN CLEAN_HANG CLEAN_SQUAT CLEAN_JERK SNATCH SNATCH_HANG SNATCH_SQUAT SNATCH_ONE JERK HIGH_PULL_HANG " +
        "PUSH_PRESS PUSH_PRESS_ONE BATTLE_ROPE_JACK HAMMER MUSCLE_UP TIRE_FLIP"
    ).split(' ').toSet()

/** Cviky, kterým figurína ukazuje klidnější základní pohyb, ale samy jsou se skokem nebo švihem. */
private val QUICK = Regex("JUMP|KIPPING|PLYOMETRIC")

val ExerciseCatalog.Entry.dynamic: Boolean get() = demo.substringBefore(':') in EXPLOSIVE || QUICK.containsMatchIn(name)
