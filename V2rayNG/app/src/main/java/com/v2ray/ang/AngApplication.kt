package com.v2ray.ang

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkManager
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.compose.ThemeManager
import com.v2ray.ang.xposed.PrivilegeSettingsClient
import java.util.Locale

/** Debug-only stage accounting; clock is injectable so the formatting is JVM-testable. */
internal class StartupStageTimings(private val clock: () -> Long) {
    private val startNanos = clock()
    private var previousNanos = startNanos
    private val stages = ArrayList<Pair<String, Long>>(8)

    fun mark(stage: String) {
        val now = clock()
        stages += stage to (now - previousNanos).coerceAtLeast(0L)
        previousNanos = now
    }

    fun finish(): String {
        val totalNanos = (clock() - startNanos).coerceAtLeast(0L)
        return buildString {
            append("total=").appendMillis(totalNanos)
            stages.forEach { (stage, duration) ->
                append(", ").append(stage).append('=').appendMillis(duration)
            }
        }
    }

    private fun StringBuilder.appendMillis(nanos: Long) {
        append(String.format(Locale.US, "%.3f", nanos / 1_000_000.0)).append("ms")
    }
}

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication
        private const val TAG_STARTUP = "AngStartup"
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        // AppCompat reads the system locale from this context on Android 12 and earlier.
        super.attachBaseContext(base)
        application = this
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()
        val timings = if (BuildConfig.DEBUG) {
            StartupStageTimings(SystemClock::elapsedRealtimeNanos)
        } else {
            null
        }

        Trace.beginSection("AngApplication.onCreate")
        try {
            traceStartupStage(timings, "MMKV") { MmkvManager.initialize(this) }

            traceStartupStage(timings, "Locale") { AppLocaleManager.initialize(this) }

            // BootReceiver, profile editors and the subscription worker can enqueue work
            // before the first frame. Keep the multiprocess configuration ready synchronously.
            traceStartupStage(timings, "WorkManager") {
                WorkManager.initialize(this, workManagerConfiguration)
            }

            // First-run defaults and one-shot migrations must be durable before UI/core reads.
            traceStartupStage(timings, "Settings") { SettingsManager.initApp(this) }

            // Load theme state once, synchronously, so the first Compose frame has no flash.
            traceStartupStage(timings, "Theme") { ThemeManager.initialize() }

            // Register hidevpn settings bridge (no-op if LSPosed module inactive)
            // Binder round-trips belong on the client's serial worker, not in Application.onCreate.
            traceStartupStage(timings, "HideVpn") {
                runCatching { PrivilegeSettingsClient.registerAsync(this) }
                    .onFailure { com.v2ray.ang.util.LogUtil.w(AppConfig.TAG, "hidevpn register failed: ${it.message}") }
            }
        } finally {
            Trace.endSection()
            if (timings != null) {
                Log.d(TAG_STARTUP, "onCreate ${timings.finish()}")
            }
        }
    }

    private inline fun traceStartupStage(
        timings: StartupStageTimings?,
        stage: String,
        block: () -> Unit,
    ) {
        Trace.beginSection("Startup.$stage")
        try {
            block()
        } finally {
            Trace.endSection()
            timings?.mark(stage)
        }
    }
}
