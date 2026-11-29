package com.freecaster.app

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Error log the user can copy from the menu and send for a bug report:
 * crashes (with the full stack trace) and non-fatal failures such as player or cast errors.
 * Kept in a file, so it survives the crash itself; trimmed to the newest entries.
 */
object CrashLog {
    private const val FILE = "error_log.txt"
    private const val PENDING = "crash_pending"
    private const val MAX_BYTES = 256 * 1024

    private lateinit var dir: File
    private var header = ""

    fun install(ctx: Context) {
        dir = ctx.filesDir
        header = "FreeCaster build ${Updater.currentBuild(ctx).toInt()} · Android ${Build.VERSION.RELEASE} " +
            "(API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                write("CRASH", "thread ${thread.name}", e)
                File(dir, PENDING).writeText("1")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, e)
        }
    }

    /** A non-fatal failure worth seeing in a bug report. */
    fun error(tag: String, message: String, e: Throwable? = null) {
        Log.w("FreeCaster", "$tag: $message", e)
        if (!::dir.isInitialized) return
        runCatching { write(tag, message, e) }
    }

    @Synchronized
    private fun write(tag: String, message: String, e: Throwable?) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val entry = buildString {
            append("=== ").append(time).append(" · ").append(tag).append('\n')
            append(header).append('\n')
            append(message).append('\n')
            if (e != null) {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                append(sw.toString().trimEnd()).append('\n')
            }
            append('\n')
        }
        val f = File(dir, FILE)
        f.appendText(entry)
        if (f.length() > MAX_BYTES) {
            // Keep the newest half, starting at an entry boundary
            val text = f.readText()
            val cut = text.indexOf("=== ", text.length - MAX_BYTES / 2).takeIf { it >= 0 } ?: (text.length - MAX_BYTES / 2)
            f.writeText(text.substring(cut))
        }
    }

    fun read(): String = runCatching { File(dir, FILE).readText() }.getOrDefault("")

    fun clear() {
        runCatching { File(dir, FILE).delete() }
        runCatching { File(dir, PENDING).delete() }
    }

    /** True once after the app crashed: the next start offers to copy the log. */
    fun takeCrashPending(): Boolean {
        val f = File(dir, PENDING)
        return f.exists().also { if (it) f.delete() }
    }
}
