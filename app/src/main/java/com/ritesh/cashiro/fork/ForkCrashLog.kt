package com.ritesh.cashiro.fork

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime

/**
 * Keeps the last crash on the phone (no network): stack trace, app version, Android version. Money flow shows it
 * with a "Copy details" button so it can be pasted to whoever fixes it. Holds no SMS text or amounts.
 */
object ForkCrashLog {
    private const val FILE = "last-crash.txt"
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull()
                File(app.filesDir, FILE).writeText(
                    "Cashiro K crash ${LocalDateTime.now()}\napp ${version ?: "?"} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · " +
                        "${Build.MANUFACTURER} ${Build.MODEL}\nthread ${thread.name}\n\n" + trace.take(12_000)
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** On the next start: a notification with the top of the stack trace, so a screenshot is enough to report it. */
    fun notifyIfAny(context: Context) {
        val text = read(context) ?: return
        val app = context.applicationContext
        if (androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel("fork_crash", "Crash reports", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val top = text.lineSequence().filter { it.isNotBlank() }.take(18).joinToString("\n")
        val n = androidx.core.app.NotificationCompat.Builder(app, "fork_crash")
            .setSmallIcon(com.ritesh.cashiro.R.mipmap.ic_launcher)
            .setContentTitle("Cashiro K crashed last time")
            .setContentText("Expand and screenshot this, or Money flow › Copy details")
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(top))
            .build()
        androidx.core.app.NotificationManagerCompat.from(app).notify(7002, n)
    }

    fun read(context: Context): String? = File(context.filesDir, FILE).takeIf { it.exists() }?.readText()

    fun clear(context: Context) { File(context.filesDir, FILE).delete() }
}
