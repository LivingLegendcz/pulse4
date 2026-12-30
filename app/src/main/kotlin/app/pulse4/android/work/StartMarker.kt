package app.pulse4.android.work

import android.content.Context
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.io.File

/**
 * Stopa „služba má běžet“, čitelná synchronně bez šifrované databáze. [BootReceiver] podle ní rozhoduje přímo
 * v `onReceive`, dokud platí výjimka Androidu pro start služby po startu telefonu; bez stopy se nespustí nic.
 */
internal class StartMarker(private val fileName: String) {
    private fun file(context: Context) = File(context.noBackupFilesDir, fileName)

    fun isSet(context: Context): Boolean = runCatchingCancellable { file(context).exists() }.getOrDefault(false)

    fun set(context: Context, on: Boolean) {
        runCatchingCancellable { if (on) file(context).createNewFile() else file(context).delete() }
            .onFailure { PLog.w("StartMarker", it) { "Cannot update the marker $fileName" } }
    }
}
