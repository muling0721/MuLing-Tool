package com.ncmdump.app

import android.app.Application
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        installCrashLogger()

        // 测试版默认关闭自动更新（避免测试包反复提示升级）
        val prefs = getSharedPreferences("ncmdump", MODE_PRIVATE)
        if (BuildConfig.DEBUG && !prefs.getBoolean("debug_auto_update_defaulted", false)) {
            prefs.edit()
                .putBoolean("auto_update", false)
                .putBoolean("debug_auto_update_defaulted", true)
                .apply()
        }
    }

    /** 崩溃栈写到 filesDir/last_crash.txt，方便定位闪退 */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val text = buildString {
                    appendLine(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                    appendLine("thread: ${thread.name}")
                    appendLine(Log.getStackTraceString(throwable))
                }
                File(filesDir, "last_crash.txt").writeText(text)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }
}
