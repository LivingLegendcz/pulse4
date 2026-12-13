package app.pulse4.physio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HeartRateMeasurementParserTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun `uint8 heart rate without optional fields`() {
        val m = HeartRateMeasurementParser.parse(bytes(0x00, 72))!!
        assertEquals(72, m.bpm)
        assertEquals(SensorContact.NOT_SUPPORTED, m.sensorContact)
        assertNull(m.energyExpendedKj)
        assertEquals(emptyList(), m.rrIntervalsMs)
    }

    @Test fun `uint16 heart rate is little endian`() {
        val m = HeartRateMeasurementParser.parse(bytes(0x01, 0x2C, 0x01))!!
        assertEquals(300, m.bpm)
    }

    @Test fun `sensor contact bits`() {
        assertEquals(SensorContact.DETECTED, HeartRateMeasurementParser.parse(bytes(0x06, 60))!!.sensorContact)
        assertEquals(SensorContact.NOT_DETECTED, HeartRateMeasurementParser.parse(bytes(0x04, 60))!!.sensorContact)
        // Bit 1 bez bitu 2 = funkce nepodporována.
        assertEquals(SensorContact.NOT_SUPPORTED, HeartRateMeasurementParser.parse(bytes(0x02, 60))!!.sensorContact)
    }

    @Test fun `rr intervals in 1 per 1024 s are converted to ms`() {
        // Polar H10 typicky: flags 0x16 (kontakt + RR), tep 62, RR 1024 (=1000 ms) a 973 (=950.2 ms).
        val m = HeartRateMeasurementParser.parse(bytes(0x16, 62, 0x00, 0x04, 0xCD, 0x03))!!
        assertEquals(62, m.bpm)
        assertEquals(SensorContact.DETECTED, m.sensorContact)
        assertEquals(2, m.rrIntervalsMs.size)
        assertEquals(1000.0, m.rrIntervalsMs[0], 1e-9)
        assertEquals(973 * 1000.0 / 1024, m.rrIntervalsMs[1], 1e-9)
    }

    @Test fun `energy expended precedes rr intervals`() {
        val m = HeartRateMeasurementParser.parse(bytes(0x19, 0x50, 0x00, 0x34, 0x12, 0x00, 0x04))!!
        assertEquals(80, m.bpm)
        assertEquals(0x1234, m.energyExpendedKj)
        assertEquals(listOf(1000.0), m.rrIntervalsMs)
    }

    @Test fun `truncated trailing rr byte is ignored and zero rr dropped`() {
        val m = HeartRateMeasurementParser.parse(bytes(0x10, 60, 0x00, 0x00, 0x00, 0x04, 0x01))!!
        assertEquals(listOf(1000.0), m.rrIntervalsMs)
    }

    @Test fun `malformed messages return null`() {
        assertNull(HeartRateMeasurementParser.parse(ByteArray(0)))
        assertNull(HeartRateMeasurementParser.parse(bytes(0x00)))
        assertNull(HeartRateMeasurementParser.parse(bytes(0x01, 0x40)))
        assertNull(HeartRateMeasurementParser.parse(bytes(0x08, 60, 0x01)))
    }

    @Test fun `standard uuids`() {
        assertEquals("0000180d-0000-1000-8000-00805f9b34fb", HeartRateGatt.SERVICE.toString())
        assertEquals("00002a37-0000-1000-8000-00805f9b34fb", HeartRateGatt.MEASUREMENT.toString())
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", HeartRateGatt.CCCD.toString())
    }
}
