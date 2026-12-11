package com.example

import android.app.Application
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/** Captures the actual process-cold Application initialization point for P01 diagnostics. */
class OrbDemoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        processCreatedAtNs = SystemClock.elapsedRealtimeNanos()
        Log.i(
            P01_LOG_TAG,
            JSONObject()
                .put("schema", "orb-glyph-p01-application-event/1.0")
                .put("event", "APPLICATION_CREATE")
                .put("timestampElapsedRealtimeNs", processCreatedAtNs)
                .put("processId", Process.myPid())
                .toString(),
        )
    }

    companion object {
        const val P01_LOG_TAG = "OrbGlyphP01App"

        @Volatile
        var processCreatedAtNs: Long = 0L
            private set
    }
}
