package com.amz.browser

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

object CrashReporter {

    private const val MaxReports = 3
    private const val MaxReportBytes = 64 * 1024

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val report = buildString {
                append("AMz Browser crash report\n")
                append("Thread: ").append(thread.name).append('\n')
                append("Time: ").append(System.currentTimeMillis()).append('\n')
                append(sw.toString())
            }
            runCatching { writeReport(appContext, report) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Crash dumps stay in app-private storage: no public Downloads, no permission. */
    private fun writeReport(context: Context, report: String) {
        val directory = File(context.filesDir, "crash-reports")
        if (!directory.isDirectory && !directory.mkdirs()) return
        val file = File(directory, "amz-crash-${System.currentTimeMillis()}.txt")
        file.writeText(report.take(MaxReportBytes), Charsets.UTF_8)

        directory.listFiles { candidate ->
            candidate.name.startsWith("amz-crash-") && candidate.name.endsWith(".txt")
        }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MaxReports)
            ?.forEach { it.delete() }
    }
}
