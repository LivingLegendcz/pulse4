package app.pulse4.android.ui

import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.AgeState
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The neutral date-of-birth entry mapped onto the existing age lock (real Settings and AgeProfileManager). */
class BirthDateEntryTest {
    private val today = LocalDate.of(2026, 12, 16)
    private val adultBirth = LocalDate.of(1984, 11, 30)
    private val childBirth = LocalDate.of(2014, 3, 5)

    private fun Settings.declare(): (AgeState) -> Boolean = { target -> ageProfileManager.declare(target, 1_000L) != null }

    private fun Settings.enter(date: LocalDate, correction: Boolean = false) =
        applyBirthDate(this, declare(), date, correction, today)

    @Test
    fun anAdultDateOfBirthOpensTheAppAndStaysInLocalSettings() = withJdbcRoomDb { db ->
        val s = Settings(db)
        assertEquals(BirthDateOutcome.SAVED, s.enter(adultBirth))
        assertEquals(AgeState.ADULT, s.ageState)
        assertEquals("1984-11-30", s.getRaw(KEY_BIRTH_DATE))
        assertTrue(s.isWelcomePending())
        assertEquals(0, s.birthDateCorrections())
    }

    @Test
    fun aMinorDateOfBirthLeadsToTheExistingMinorState() = withJdbcRoomDb { db ->
        val s = Settings(db)
        assertEquals(BirthDateOutcome.SAVED, s.enter(childBirth))
        assertEquals(AgeState.MINOR, s.ageState)
        assertEquals("2014-03-05", s.getRaw(KEY_BIRTH_DATE))
    }

    @Test
    fun aMistypedDateCanBeCorrectedOnceBeforeAGuardianConfirms() = withJdbcRoomDb { db ->
        val s = Settings(db)
        s.enter(childBirth)
        assertEquals(BirthDateOutcome.SAVED, s.enter(adultBirth, correction = true))
        assertEquals(AgeState.ADULT, s.ageState)
        assertEquals("1984-11-30", s.getRaw(KEY_BIRTH_DATE))
        assertEquals(1, s.birthDateCorrections())
    }

    @Test
    fun aSecondCorrectionIsRefusedSoTheGateCannotBeRetriedUntilItOpens() = withJdbcRoomDb { db ->
        val s = Settings(db)
        s.enter(childBirth)
        val otherChildBirth = LocalDate.of(2013, 3, 5)
        assertEquals(BirthDateOutcome.SAVED, s.enter(otherChildBirth, correction = true))
        assertEquals(AgeState.MINOR, s.ageState)
        assertEquals(BirthDateOutcome.REJECTED, s.enter(adultBirth, correction = true))
        assertEquals(AgeState.MINOR, s.ageState)
        assertEquals("2013-03-05", s.getRaw(KEY_BIRTH_DATE))
        assertEquals(1, s.birthDateCorrections())
    }

    @Test
    fun noCorrectionOnceAGuardianLinkWasVerified() = withJdbcRoomDb { db ->
        val s = Settings(db)
        s.enter(childBirth)
        s.ageProfileManager.markGuardianLinkVerified()
        assertEquals(BirthDateOutcome.REJECTED, s.enter(adultBirth, correction = true))
        assertEquals(AgeState.MINOR, s.ageState)
        assertEquals("2014-03-05", s.getRaw(KEY_BIRTH_DATE))
        assertEquals(0, s.birthDateCorrections(), "a refused correction is not counted")
    }

    @Test
    fun aRefusedFirstEntryLeavesNoDateAndNoWelcomeBehind() = withJdbcRoomDb { db ->
        val s = Settings(db)
        val outcome = applyBirthDate(s, { false }, adultBirth, correction = false, today = today)
        assertEquals(BirthDateOutcome.REJECTED, outcome)
        assertNull(s.getRaw(KEY_BIRTH_DATE))
        assertFalse(s.isWelcomePending())
        assertEquals(AgeState.UNKNOWN, s.ageState)
    }
}
