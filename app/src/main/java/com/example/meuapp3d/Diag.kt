package com.example.meuapp3d

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny file-backed diagnostic log. Logcat on newer Android builds is noisy and
 * sometimes misses app lines, so every step of the USB/open/preview flow is also
 * appended to files/diag.txt inside the app's private storage. Pull it with:
 *   adb shell run-as com.example.meuapp3d cat files/diag.txt
 */
object Diag {
    private const val TAG = "StereoCamDiag"
    private var file: File? = null

    fun init(context: Context) {
        if (file == null) {
            file = File(context.filesDir, "diag.txt")
        }
    }

    @Synchronized
    fun log(message: String) {
        Log.d(TAG, message)
        val f = file ?: return
        try {
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("$ts $message\n")
        } catch (_: Exception) {
            // never let diagnostics break the app
        }
    }

    @Synchronized
    fun log(prefix: String, message: String) = log("[$prefix] $message")

    @Synchronized
    fun clear() {
        try { file?.writeText("") } catch (_: Exception) {}
    }

    fun describeThrowable(e: Throwable): String {
        val sw = java.io.StringWriter()
        e.printStackTrace(java.io.PrintWriter(sw))
        return sw.toString().lines().take(8).joinToString(" | ")
    }
}
