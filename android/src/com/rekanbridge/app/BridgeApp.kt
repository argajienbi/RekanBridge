package com.rekanbridge.app

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Crash.install(this)
    }
}

/** Crash diagnostics: last stack trace to Android/data/com.rekanbridge.app/files/rekanbridge-crash.log */
object Crash {
    fun crashFile(ctx: Context): File {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(dir, "rekanbridge-crash.log")
    }

    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                crashFile(ctx).writeText(
                    "RekanBridge crash $time\nThread: ${thread.name}\n\n$sw",
                    Charsets.UTF_8
                )
            } catch (ignored: Exception) {
                // Never let the crash handler crash itself.
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
