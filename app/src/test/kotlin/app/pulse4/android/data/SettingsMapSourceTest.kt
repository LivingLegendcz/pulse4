package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsMapSourceTest {
    @Test
    fun aFreshInstallDrawsRoutesWithoutAMapUntilTheUserChooses() = withJdbcRoomDb { db ->
        val s = Settings(db)
        assertEquals(MapProvider.OFFLINE_CANVAS, s.mapProvider)
        assertFalse(s.mapProvider.online)
        assertFalse(s.mapChoiceFlow.value.chosen)
        assertFalse(s.mapChoiceFlow.value.retired)
    }

    @Test
    fun confirmingNoMapCountsAsAChoiceEvenThoughTheSourceStaysTheSame() = withJdbcRoomDb { db ->
        val s = Settings(db)
        assertEquals(MapProvider.OFFLINE_CANVAS, s.mapProvider)
        s.mapProvider = MapProvider.OFFLINE_CANVAS
        assertTrue(s.mapChoiceFlow.value.chosen)
        assertEquals(MapProvider.OFFLINE_CANVAS, s.mapProviderFlow.value)
        assertTrue(Settings(db).also { it.mapProvider }.mapChoiceFlow.value.chosen)
    }

    @Test
    fun aSourceStoredByAnOlderVersionIsKeptAndWrittenBackUnderTheSameName() = withJdbcRoomDb { db ->
        val s = Settings(db)
        s.put("mapProvider", "CARTO_VOYAGER") // CyclOSM as older versions stored it
        assertEquals(MapProvider.CYCLOSM, s.mapProvider)
        assertTrue(s.mapChoiceFlow.value.chosen)
        s.mapProvider = MapProvider.OSM_STANDARD
        s.mapProvider = MapProvider.CYCLOSM
        assertEquals("CARTO_VOYAGER", s.getRaw("mapProvider"))
        assertEquals(MapProvider.CYCLOSM, s.mapProviderFlow.value)
    }

    @Test
    fun aRetiredEsriChoiceBecomesNoMapAndIsReportedSoTheUserCanChooseAgain() = withJdbcRoomDb { db ->
        for (legacy in listOf("CARTO_DARK", "ESRI_SATELLITE")) {
            val s = Settings(db)
            s.put("mapProvider", legacy)
            assertEquals(MapProvider.OFFLINE_CANVAS, s.mapProvider)
            assertEquals(MapProvider.OFFLINE_CANVAS, s.mapProviderFlow.value)
            assertFalse(s.mapChoiceFlow.value.chosen)
            assertTrue(s.mapChoiceFlow.value.retired)
        }
    }
}
