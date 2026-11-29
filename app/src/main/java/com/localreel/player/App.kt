package com.localreel.player

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把未捕获的异常写一份到 filesDir/last_crash.txt。
 *
 * 这个 App 是自用的，崩溃后没有 logcat 可看，装完只能靠「又闪退了」这种描述。
 * 有了这份文件，书架「⋮」里的「上次崩溃日志」就能直接把堆栈读出来。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { writeCrash(thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun writeCrash(thread: Thread, error: Throwable, where: String? = null) {
        val detail = StringWriter()
        error.printStackTrace(PrintWriter(detail))
        val text = buildString {
            append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            if (where != null) append("\nwhere: ").append(where)
            append("\nthread: ").append(thread.name)
            append("\n\n").append(detail)
        }
        crashFile().writeText(text)
    }

    companion object {
        private lateinit var instance: App

        fun crashFile(): File = File(instance.filesDir, "last_crash.txt")

        /** 被 try/catch 兜住的异常也记一份：不闪退，但能在日志里看到是哪一步。 */
        fun logCrash(where: String, error: Throwable) {
            runCatching {
                instance.writeCrash(Thread.currentThread(), error, where)
            }
        }

        fun crashLog(): String? =
            crashFile().takeIf { it.isFile && it.length() > 0 }
                ?.let { runCatching { it.readText() }.getOrNull() }

        fun clearCrashLog() {
            runCatching { crashFile().delete() }
        }
    }
}
