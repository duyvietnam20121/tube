package app.tube

import android.app.Application
import android.system.Os
import android.telephony.TelephonyManager
import java.util.Locale
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import uniffi.ffi.App

/** Process-wide objects shared by the activity and the playback service. */
class TubeApp : Application() {
    private var cachedCore: App? = null
    private val crashFile by lazy { java.io.File(filesDir, "last_crash.txt") }

    override fun onCreate() {
        super.onCreate()
        // Android has no writable default cache directory for native code. Without this
        // the solved player script is thrown away and solved again on every launch.
        Os.setenv("XDG_CACHE_HOME", cacheDir.path, true)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { crashFile.writeText(error.stackTraceToString()) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The stack trace of the last Java crash, returned once. */
    fun takeCrashReport(): String? {
        if (!crashFile.exists()) return null
        return crashFile.readText().also { crashFile.delete() }
    }
    private val account by lazy { SecretStore(getSharedPreferences("account", MODE_PRIVATE)) }

    val signedIn get() = account.isPresent

    val core: App
        @Synchronized get() = cachedCore ?: run {
            val database = getDatabasePath("tube.db").also { it.parentFile?.mkdirs() }
            val locale = Locale.getDefault()
            // The mobile network's country follows the user when travelling.
            val network = getSystemService(TelephonyManager::class.java)?.networkCountryIso
            val region = network?.takeIf { it.isNotEmpty() } ?: locale.country.ifEmpty { "US" }
            val cookie = account.read()
            App(database.path, cookie, locale.language, region.uppercase())
                .also { cachedCore = it }
        }

    /** Pass `null` to sign out. The next use of [core] picks up the change. */
    @Synchronized
    fun signIn(cookie: String?) {
        account.write(cookie)
        cachedCore = null
    }

    val player by lazy {
        val audio = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        // A deeper buffer rides out slow segment fetches. Playback still starts early.
        val buffers = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 4_000,
            )
            .build()
        ExoPlayer.Builder(this)
            .setLoadControl(buffers)
            .setAudioAttributes(audio, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
    }
}
