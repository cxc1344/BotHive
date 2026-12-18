package app.opengrok

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build

/** Keep the platform crash handler. Store only stack locations, never messages or account data. */
internal object StartupHealth {
    var recovery = false
        private set
    @Volatile private var watching = false
    private const val KEY = "launch_failure"
    private const val PREFS = "boot_health"

    fun install(app: Application) {
        val prefs = app.getSharedPreferences(PREFS, 0)
        recovery = prefs.contains(KEY)
        val previous = Thread.getDefaultUncaughtExceptionHandler() ?: return
        val main = app.mainLooper.thread
        watching = true
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (watching && thread === main) runCatching {
                    val report = buildString {
                        appendLine("BotHive SDK ${Build.VERSION.SDK_INT} · ${Build.MODEL}")
                        generateSequence(error) { it.cause }.take(4).forEach { ex ->
                            appendLine(ex.javaClass.name)
                            ex.stackTrace.take(10).forEach { appendLine(it.toString()) }
                        }
                    }
                    prefs.edit().putString(KEY, report).commit()
                }
            } finally {
                previous.uncaughtException(thread, error)
            }
        }
    }

    fun observe(activity: Activity) {
        val root = activity.window.decorView
        root.postDelayed({ watching = false }, 8000L)
        if (!recovery) return
        root.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val prefs = activity.getSharedPreferences(PREFS, 0)
            val report = prefs.getString(KEY, null) ?: return@post
            AlertDialog.Builder(activity)
                .setTitle("已启用兼容模式")
                .setMessage("上次启动异常，已暂停壁纸和实时玻璃。诊断只保存在本机，包含机型、系统接口版本和异常位置。")
                .setPositiveButton("继续使用", null)
                .setNeutralButton("复制诊断") { _, _ ->
                    activity.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("BotHive", report))
                }
                .setNegativeButton("下次冷启动恢复特效") { _, _ -> prefs.edit().remove(KEY).apply() }
                .show()
        }
    }
}
