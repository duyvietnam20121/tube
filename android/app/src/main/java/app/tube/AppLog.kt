package app.tube

import android.os.Build

/** This app's own logcat lines. Android lets an app read them without any permission. */
object AppLog {
    // Query strings of media URLs carry the IP address and access tokens.
    private val urlQuery = Regex("""(https?://[^\s?"]+)\?[^\s"]+""")

    /** Blocking: call off the main thread. */
    fun read(): String {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "time",
            "Tube:V", "TubeRust:V", "AndroidRuntime:E", "DEBUG:F", "*:S",
        ).redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        val header = "Tube ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n"
        return header + urlQuery.replace(lines, "$1?…")
    }
}
