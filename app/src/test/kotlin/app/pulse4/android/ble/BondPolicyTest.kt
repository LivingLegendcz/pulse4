package app.pulse4.android.ble

import android.bluetooth.BluetoothDevice
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BondPolicyTest {
    @Test fun `only a completed bond allows data exchange`() {
        assertNull(BondPolicy.violation(BluetoothDevice.BOND_BONDED))
        assertNotNull(BondPolicy.violation(BluetoothDevice.BOND_BONDING))
        assertNotNull(BondPolicy.violation(BluetoothDevice.BOND_NONE))
        assertNotNull(BondPolicy.violation(BluetoothDevice.ERROR))
        assertFailsWith<BleException> { BondPolicy.require(BluetoothDevice.BOND_BONDING) }
    }
}
