package app.pulse4.android

import android.os.Bundle
import android.os.StrictMode
import androidx.test.runner.AndroidJUnitRunner
import app.pulse4.android.data.AppDatabase

/**
 * Runner instrumentovaných testů: ještě před `Application.onCreate` zakáže Room dotazy na hlavním
 * vlákně (pád místo tichého zamrznutí UI) a zapne StrictMode pro disk na hlavním vlákně s logem.
 */
class Pulse4TestRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        AppDatabase.mainThreadQueriesAllowed = false
        super.onCreate(arguments)
    }

    override fun callApplicationOnCreate(app: android.app.Application?) {
        super.callApplicationOnCreate(app)
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .penaltyLog()
                .build()
        )
    }
}
