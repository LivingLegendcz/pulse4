package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.withings.watch.WithingsNoticeGatt
import app.pulse4.withings.watch.WithingsNotices
import java.util.UUID

/**
 * Služba, ze které si hodinky Withings berou upozornění; protokol je ve [WithingsNotices]. Obsluhuje jen hodinky [watch],
 * a to po šifrovaném spojení: obsah zpráv nesmí dostat zařízení, které se za ně jen vydává.
 */
@SuppressLint("MissingPermission") // volá se až po ověření oprávnění, viz WithingsWatchCompanion
internal class WithingsNoticeServer(context: Context, private val watch: BluetoothDevice, private val notices: () -> WithingsNotices) {
    private val server: BluetoothGattServer = context.getSystemService(BluetoothManager::class.java)?.openGattServer(context, Callback())
        ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))

    init {
        val service = BluetoothGattService(WithingsNoticeGatt.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(
            BluetoothGattCharacteristic(WithingsNoticeGatt.REQUEST, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED),
        )
        listOf(WithingsNoticeGatt.EVENTS, WithingsNoticeGatt.CONTENT).forEach { id ->
            val c = BluetoothGattCharacteristic(id, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED)
            c.addDescriptor(
                BluetoothGattDescriptor(GarminGatt.CCCD, BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED),
            )
            service.addCharacteristic(c)
        }
        server.addService(service)
    }

    fun transmit(to: UUID, part: ByteArray): Boolean = runCatchingCancellable {
        val c = server.getService(WithingsNoticeGatt.SERVICE)?.getCharacteristic(to) ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(watch, c, false, part) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            c.value = part
            @Suppress("DEPRECATION")
            server.notifyCharacteristicChanged(watch, c, false)
        }
    }.getOrDefault(false)

    fun close() {
        runCatchingCancellable { server.close() }
        notices().disconnected()
    }

    private fun known(d: BluetoothDevice) = d.address == watch.address && d.bondState == BluetoothDevice.BOND_BONDED

    private inner class Callback : BluetoothGattServerCallback() {
        private fun respond(d: BluetoothDevice, request: Int, offset: Int, value: ByteArray? = null) {
            server.sendResponse(d, request, if (known(d)) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, value)
        }

        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (known(d) && newState == BluetoothProfile.STATE_DISCONNECTED) notices().disconnected()
        }

        override fun onMtuChanged(d: BluetoothDevice, mtu: Int) {
            if (known(d)) notices().mtu(mtu)
        }

        override fun onDescriptorReadRequest(d: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val on = known(d) && notices().wanted.value
            respond(d, requestId, offset, if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
        }

        override fun onDescriptorWriteRequest(
            d: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) respond(d, requestId, offset, value)
            if (known(d) && descriptor.characteristic.uuid == WithingsNoticeGatt.EVENTS) notices().subscribed(value.firstOrNull()?.toInt() == 1)
        }

        override fun onCharacteristicWriteRequest(
            d: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) respond(d, requestId, offset, value)
            if (known(d) && characteristic.uuid == WithingsNoticeGatt.REQUEST) notices().requested(value)
        }

        override fun onNotificationSent(d: BluetoothDevice, status: Int) {
            if (known(d)) notices().sent()
        }
    }
}
