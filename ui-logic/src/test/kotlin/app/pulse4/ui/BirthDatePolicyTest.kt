package app.pulse4.ui

import app.pulse4.sharing.AgeState
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BirthDatePolicyTest {
    private val today = LocalDate.of(2026, 12, 16)

    @Test
    fun `an unfinished entry is not an error`() {
        assertEquals(BirthDateInput.Incomplete, BirthDatePolicy.parse("", "", "", today))
        assertEquals(BirthDateInput.Incomplete, BirthDatePolicy.parse("5", "", "2010", today))
        assertEquals(BirthDateInput.Incomplete, BirthDatePolicy.parse("5", "3", "201", today))
        assertEquals(BirthDateInput.Incomplete, BirthDatePolicy.parse(" ", "3", "2010", today))
    }

    @Test
    fun `a complete entry yields exactly the typed date`() {
        assertEquals(BirthDateInput.Valid(LocalDate.of(2012, 3, 5)), BirthDatePolicy.parse("5", "3", "2012", today))
        assertEquals(BirthDateInput.Valid(LocalDate.of(1984, 11, 30)), BirthDatePolicy.parse("30", "11", "1984", today))
        assertEquals(BirthDateInput.Valid(LocalDate.of(2024, 2, 29)), BirthDatePolicy.parse("29", "02", "2024", today))
        assertEquals(BirthDateInput.Valid(today), BirthDatePolicy.parse("16", "12", "2026", today))
    }

    @Test
    fun `dates that do not exist or make no sense are rejected`() {
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("31", "2", "2010", today))
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("29", "2", "2023", today))
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("1", "13", "2010", today))
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("0", "1", "2010", today))
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("17", "12", "2026", today), "tomorrow")
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("15", "12", "1906", today), "over 120 years ago")
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("1", "1", "0199", today))
        assertEquals(BirthDateInput.Invalid, BirthDatePolicy.parse("x", "1", "2010", today))
    }

    @Test
    fun `adulthood starts on the eighteenth birthday`() {
        assertEquals(AgeState.MINOR, BirthDatePolicy.ageState(LocalDate.of(2008, 12, 17), today), "18 tomorrow")
        assertEquals(AgeState.ADULT, BirthDatePolicy.ageState(LocalDate.of(2008, 12, 16), today), "18 today")
        assertEquals(AgeState.ADULT, BirthDatePolicy.ageState(LocalDate.of(1970, 1, 1), today))
        assertEquals(17, BirthDatePolicy.ageYears(LocalDate.of(2008, 12, 17), today))
        assertEquals(18, BirthDatePolicy.ageYears(LocalDate.of(2008, 12, 16), today))
    }

    @Test
    fun `every age under eighteen maps to the existing minor state`() {
        for (birth in listOf(LocalDate.of(2020, 6, 1), LocalDate.of(2014, 1, 1), LocalDate.of(2010, 12, 31), today)) {
            assertEquals(AgeState.MINOR, BirthDatePolicy.ageState(birth, today), birth.toString())
        }
    }

    @Test
    fun `a leap day birthday comes of age on the first of March in a common year`() {
        val birth = LocalDate.of(2008, 2, 29)
        assertEquals(AgeState.MINOR, BirthDatePolicy.ageState(birth, LocalDate.of(2026, 2, 28)))
        assertEquals(AgeState.ADULT, BirthDatePolicy.ageState(birth, LocalDate.of(2026, 3, 1)))
    }

    @Test
    fun `the date can be corrected once and only before a guardian confirmed the link`() {
        assertTrue(BirthDatePolicy.canCorrect(guardianLinkEverVerified = false, correctionsUsed = 0))
        assertFalse(BirthDatePolicy.canCorrect(guardianLinkEverVerified = false, correctionsUsed = 1))
        assertFalse(BirthDatePolicy.canCorrect(guardianLinkEverVerified = true, correctionsUsed = 0))
        assertFalse(BirthDatePolicy.canCorrect(guardianLinkEverVerified = null, correctionsUsed = 0), "not loaded yet")
        assertEquals(1, BirthDatePolicy.MAX_CORRECTIONS)
    }

    @Test
    fun `a used up correction is told apart from a guardian lock`() {
        assertTrue(BirthDatePolicy.correctionUsedUp(guardianLinkEverVerified = false, correctionsUsed = 1))
        assertFalse(BirthDatePolicy.correctionUsedUp(guardianLinkEverVerified = false, correctionsUsed = 0))
        assertFalse(BirthDatePolicy.correctionUsedUp(guardianLinkEverVerified = true, correctionsUsed = 3))
        assertFalse(BirthDatePolicy.correctionUsedUp(guardianLinkEverVerified = null, correctionsUsed = 3))
    }

    @Test
    fun `the stored date survives a round trip and garbage reads as nothing`() {
        val date = LocalDate.of(2012, 3, 5)
        assertEquals("2012-03-05", BirthDatePolicy.toStored(date))
        assertEquals(date, BirthDatePolicy.fromStored(BirthDatePolicy.toStored(date)))
        assertNull(BirthDatePolicy.fromStored(null))
        assertNull(BirthDatePolicy.fromStored(" "))
        assertNull(BirthDatePolicy.fromStored("5.3.2012"))
    }

    @Test
    fun `the Google code scanner runs only for a confirmed adult`() {
        assertTrue(MinorModePolicy.googleScannerAllowed(AgeState.ADULT))
        assertFalse(MinorModePolicy.googleScannerAllowed(AgeState.MINOR))
        assertFalse(MinorModePolicy.googleScannerAllowed(AgeState.UNKNOWN), "before the age is known nothing is sent to Google")
    }
}
