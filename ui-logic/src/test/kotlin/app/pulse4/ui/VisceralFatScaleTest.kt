package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VisceralFatScaleTest {
    @Test
    fun `visceral fat index up to five is normal as the vendor classifies it`() {
        // Dříve tři různé škály (3,0 / 4,5 / 12); hodnoty 3,5 a 4,8 byly v jednom místě „zvýšené“, v jiném „zdravé“.
        for (v in listOf(0.0, 1.5, 3.5, 4.8, 5.0)) assertTrue(VisceralFatScale.isNormal(v), "index $v")
        for (v in listOf(5.1, 9.0, 12.0, 20.0)) assertFalse(VisceralFatScale.isNormal(v), "index $v")
    }
}
