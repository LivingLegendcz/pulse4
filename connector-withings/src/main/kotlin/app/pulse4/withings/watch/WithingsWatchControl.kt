package app.pulse4.withings.watch

import java.nio.ByteBuffer

/**
 * Ovládání hodinek. Čísla a rozložení zpráv podle projektů withouthings a scanwatch-offline (oba MIT), viz
 * docs/withings-ble.md. Příkaz, který hodinky neznají, skončí [WppRejectedException].
 */
object WithingsWatchControl {
    /** Vibrace na tři vteřiny. Zastavit je předem nejde, delší zvonění se proto skládá opakováním. */
    suspend fun vibrate(session: WppSession) {
        val pattern = ByteBuffer.allocate(PATTERN_SIZE).putShort(ON_MS).putShort(OFF_MS).put(LOOPS).array()
        session.request(WppCmd.VIBRATE, WppItem(WppObj.VIBRATION, pattern))
    }

    /** Ukazují hodinky upozornění z telefonu? `null` = neřekly to. */
    suspend fun notifications(session: WppSession): Boolean? =
        session.request(WppCmd.NOTIFICATIONS_GET).item(WppObj.NOTIFICATIONS)?.read()?.u8()?.let { it != 0 }

    suspend fun setNotifications(session: WppSession, on: Boolean) {
        session.request(WppCmd.NOTIFICATIONS_SET, WppItem(WppObj.NOTIFICATIONS, byteArrayOf(if (on) 1 else 0)))
    }

    const val VIBRATION_MS = 3_000L
    private const val PATTERN_SIZE = 5
    private const val ON_MS: Short = 450
    private const val OFF_MS: Short = 300
    private const val LOOPS: Byte = 4
}
