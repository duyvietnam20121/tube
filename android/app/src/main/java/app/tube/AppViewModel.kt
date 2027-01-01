package app.tube

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import java.io.File
import kotlinx.coroutines.*
import uniffi.ffi.Channel
import uniffi.ffi.CommentItem
import uniffi.ffi.DownloadListener
import uniffi.ffi.HistoryItem
import uniffi.ffi.VideoInfo
import uniffi.ffi.SavedVideo
import uniffi.ffi.SearchPage
import uniffi.ffi.SkipSegment
import uniffi.ffi.VideoItem
import uniffi.ffi.videoIdFromText
import uniffi.ffi.Player as Session

enum class Screen { HOME, SUBSCRIPTIONS, LIBRARY, SEARCH, SETTINGS, WATCH, CHANNEL }

enum class ThemeMode(val label: String) { SYSTEM("Theo hệ thống"), LIGHT("Sáng"), DARK("Tối") }

/** An endlessly scrolling list of videos. */
class Paged(
    private val scope: CoroutineScope,
    private val onError: (Exception) -> Unit,
    private val load: suspend (String?) -> SearchPage,
) {
    var videos by mutableStateOf(emptyList<VideoItem>())
        private set
    var next by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun refresh() {
        job?.cancel()
        videos = emptyList()
        next = null
        fetch(null)
    }

    fun more() {
        if (!loading) next?.let(::fetch)
    }

    private fun fetch(token: String?) {
        loading = true
        job = scope.launch {
            try {
                val page = load(token)
                videos = videos + page.videos
                next = page.continuation
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Stops the list from retrying forever.
                next = null
                onError(e)
            }
            loading = false
        }
    }
}

private const val SHARED_TITLE = "Video được chia sẻ"

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val tube = application as TubeApp
    private val prefs = application.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val downloadRoot = File(application.filesDir, "downloads")
    val player get() = tube.player

    var screen by mutableStateOf(Screen.HOME)
    var fullscreen by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var signedIn by mutableStateOf(tube.signedIn)
        private set
    var query by mutableStateOf("")

    var quality by mutableStateOf(prefs.getInt("quality", 480))
        private set
    var incognito by mutableStateOf(prefs.getBoolean("incognito", false))
        private set
    var autoPip by mutableStateOf(prefs.getBoolean("autoPip", true))
        private set
    var theme by mutableStateOf(ThemeMode.entries[prefs.getInt("theme", 0)])
        private set

    /** The selected home chip; `null` is the recommendation feed. */
    var topic by mutableStateOf<String?>(null)
        private set
    val home = paged { core().home(topic, it) }
    val subscriptions = paged { core().feed(true, it) }
    val results = paged { core().search(query, it) }
    var channel by mutableStateOf<Channel?>(null)
        private set
    val channelVideos = paged { core().channel(channel?.id.orEmpty(), it) }
    var channels by mutableStateOf(emptyList<Channel>())
        private set

    var history by mutableStateOf(emptyList<HistoryItem>())
        private set
    var saved by mutableStateOf(emptyList<SavedVideo>())
        private set
    var offline by mutableStateOf(emptyList<SavedVideo>())
        private set
    var downloadProgress by mutableStateOf<Int?>(null)
        private set

    var nowPlaying by mutableStateOf<String?>(null)
        private set
    var nowPlayingId by mutableStateOf("")
        private set
    var suggestions by mutableStateOf(emptyList<String>())
        private set
    private var suggestJob: Job? = null
    var info by mutableStateOf<VideoInfo?>(null)
        private set
    var comments by mutableStateOf(emptyList<CommentItem>())
        private set
    var nextComments by mutableStateOf<String?>(null)
        private set
    private var infoJob: Job? = null
    private var commentsJob: Job? = null
    var isPlaying by mutableStateOf(false)
        private set
    var searches by mutableStateOf(emptyList<String>())
        private set
    var autoplay by mutableStateOf(prefs.getBoolean("autoplay", true))
        private set
    // Stops autoplay from bouncing between two videos that recommend each other.
    private val watched = mutableSetOf<String>()
    var preparing by mutableStateOf(false)
        private set
    var sleepMinutes by mutableStateOf(0)
        private set
    private var session: Session? = null
    private var stream: SabrStream? = null
    private var online = false
    private var openedAt = 0L
    var sponsorBlock by mutableStateOf(prefs.getBoolean("sponsorBlock", true))
        private set
    var notice by mutableStateOf<String?>(null)
    private var playJob: Job? = null
    private var sleepJob: Job? = null

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            // 1 idle, 2 buffering, 3 ready, 4 ended
            Log.i(
                "Tube",
                "state $state at ${tube.player.currentPosition} ms, " +
                    "buffered ${tube.player.totalBufferedDuration} ms",
            )
            if (state == Player.STATE_READY && openedAt != 0L) {
                Log.i("Tube", "playing after ${SystemClock.elapsedRealtime() - openedAt} ms")
                openedAt = 0
            }
            if (state != Player.STATE_ENDED || !autoplay) return
            info?.related?.firstOrNull { !it.live && it.id !in watched }
                ?.let { play(it.id, it.title) }
        }

        // Every seek opens a new session at the target; see restart().
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (!online || reason != Player.DISCONTINUITY_REASON_SEEK) return
            Log.i("Tube", "seek ${oldPosition.positionMs} -> ${newPosition.positionMs}, reopening")
            restart(newPosition.positionMs)
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onPlayerError(error: PlaybackException) {
            this@AppViewModel.error = "${error.errorCodeName}\n${error.stackTraceToString()}"
        }
    }

    init {
        player.addListener(listener)
        // Every message shown in the error dialog also goes to logcat under "Tube".
        viewModelScope.launch {
            snapshotFlow { error }.collect { message -> message?.let { Log.e("Tube", it) } }
        }
        tube.takeCrashReport()?.let { error = "Lần trước app bị văng:\n$it" }
        home.refresh()
        launchReporting { refreshLibrary() }
        launchReporting { core().prewarm() }
    }

    fun selectTopic(value: String?) {
        topic = value
        home.refresh()
    }

    private fun paged(load: suspend (String?) -> SearchPage) =
        Paged(viewModelScope, { error = it.message }, load)

    // Creating the core opens the database and HTTP client, so keep it off the UI thread.
    private suspend fun core() = withContext(Dispatchers.IO) {
        // Set on every access because signing in creates a new core.
        tube.core.also { it.setIncognito(incognito) }
    }

    private fun launchReporting(
        block: suspend CoroutineScope.() -> Unit,
    ): Job = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            preparing = false
            error = e.message ?: e.toString()
        }
    }

    fun open(target: Screen) {
        screen = target
        when (target) {
            Screen.SUBSCRIPTIONS -> {
                if (signedIn && subscriptions.videos.isEmpty()) subscriptions.refresh()
                launchReporting { refreshLibrary() }
            }
            Screen.LIBRARY -> launchReporting { refreshLibrary() }
            else -> Unit
        }
    }

    fun typeQuery(text: String) {
        query = text
        suggestJob?.cancel()
        if (text.isBlank()) {
            suggestions = emptyList()
            return
        }
        suggestJob = viewModelScope.launch {
            delay(300)
            // Suggestions are optional, so a failure just shows none.
            suggestions = try {
                core().suggest(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }
    }

    fun openChannel(target: Channel) {
        channel = target
        screen = Screen.CHANNEL
        channelVideos.refresh()
    }

    fun toggleSubscription(target: Channel) {
        val subscribed = channels.none { it.id == target.id }
        launchReporting {
            val core = core()
            withContext(Dispatchers.IO) { core.setSubscribed(target, subscribed) }
            refreshLibrary()
        }
    }

    fun search(text: String = query) {
        query = text
        suggestJob?.cancel()
        suggestions = emptyList()
        if (query.isBlank()) return
        results.refresh()
        launchReporting {
            val core = core()
            searches = withContext(Dispatchers.IO) {
                core.addSearch(text)
                core.searches()
            }
        }
    }

    fun play(id: String, title: String) {
        stop()
        nowPlaying = title
        nowPlayingId = id
        watched += id
        screen = Screen.WATCH
        // Loaded apart from playback: a missing description must not stop the video.
        infoJob = launchReporting {
            val loaded = core().details(id)
            info = loaded
            // A shared link has no title until the details arrive.
            if (title == SHARED_TITLE) loaded.title?.let { nowPlaying = it }
            nextComments = loaded.commentsToken
        }
        online = true
        startPlayback(id, title, startAt = null)
    }

    /**
     * Opens a fresh session at the target. Seeking inside an existing one stalls: after a
     * jump the library delivers one segment and then nothing more.
     */
    private fun restart(ms: Long) {
        playJob?.cancel()
        session?.cancel()
        session = null
        stream = null
        // Keeps the media item, so the seek bar stays at the target while reopening.
        player.stop()
        startPlayback(nowPlayingId, nowPlaying.orEmpty(), startAt = ms)
    }

    private fun startPlayback(id: String, title: String, startAt: Long?) {
        playJob = launchReporting {
            preparing = true
            openedAt = SystemClock.elapsedRealtime()
            Log.i("Tube", "open $id at ${quality}p")
            // A stuck request must end in a message instead of an endless black screen.
            val library = core()
            var start = startAt ?: withContext(Dispatchers.IO) { library.positionOf(id) }
            val opened = withTimeoutOrNull(120_000) { library.open(id, quality, start) }
            preparing = false
            if (opened == null) {
                error = "Quá 120 giây vẫn chưa mở được video. Hãy lấy log thẻ TubeRust."
                return@launchReporting
            }
            Log.i("Tube", "session ready")
            session = opened
            val source = SabrStream(opened)
            // A finished video starts again from the beginning.
            if (startAt == null && start > opened.durationMs() - 15_000) {
                start = 0
                opened.seek(0)
            }
            stream = source
            player.setMediaSource(source.mediaSource(title), start)
            player.prepare()
            player.play()
            withContext(Dispatchers.IO) { library.savePosition(id, title, start) }
            var segments = emptyList<SkipSegment>()
            if (sponsorBlock) launch { segments = library.skipSegments(id) }
            var stalledMs = 0
            while (isActive) {
                val position = player.currentPosition
                opened.setPosition(position)
                if (player.isPlaying) {
                    val current = core()
                    withContext(Dispatchers.IO) { current.savePosition(id, title, position) }
                }
                segments.firstOrNull { position >= it.startMs && position < it.endMs - 1_000 }
                    ?.let {
                        // Skipped once, so seeking back into it plays it.
                        segments = segments - it
                        player.seekTo(it.endMs)
                    }
                delay(500)
                val waiting = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
                stalledMs = if (waiting) stalledMs + 500 else 0
                if (stalledMs >= 15_000) {
                    // A new session unsticks it.
                    Log.w("Tube", "stalled at ${player.currentPosition} ms, reopening")
                    restart(player.currentPosition)
                }
            }
        }
    }

    fun playOffline(entry: SavedVideo) {
        stop()
        nowPlaying = entry.title
        nowPlayingId = entry.videoId
        screen = Screen.WATCH
        player.setMediaSource(offlineMediaSource(File(downloadRoot, entry.videoId)))
        player.prepare()
        player.play()
    }

    fun stop() {
        online = false
        playJob?.cancel()
        session?.cancel()
        session = null
        stream = null
        player.stop()
        player.clearMediaItems()
        preparing = false
        nowPlaying = null
        infoJob?.cancel()
        commentsJob?.cancel()
        info = null
        comments = emptyList()
        nextComments = null
    }

    fun loadComments() {
        val token = nextComments ?: return
        if (commentsJob?.isActive == true) return
        commentsJob = launchReporting {
            val page = core().comments(token)
            comments = comments + page.items
            nextComments = page.continuation
        }
    }

    fun openShared(text: String) {
        val id = videoIdFromText(text)
        if (id == null) error = "Không tìm thấy link video YouTube." else play(id, SHARED_TITLE)
    }

    fun toggleAutoplay() {
        autoplay = !autoplay
        prefs.edit().putBoolean("autoplay", autoplay).apply()
    }

    fun clearSearches() {
        launchReporting {
            val core = core()
            withContext(Dispatchers.IO) { core.clearSearches() }
            searches = emptyList()
        }
    }

    fun toggleSponsorBlock() {
        sponsorBlock = !sponsorBlock
        prefs.edit().putBoolean("sponsorBlock", sponsorBlock).apply()
    }

    fun exportBackup(uri: Uri) = launchReporting {
        val core = core()
        withContext(Dispatchers.IO) {
            val json = core.exportBackup()
            checkNotNull(tube.contentResolver.openOutputStream(uri, "wt"))
                .use { it.write(json.toByteArray()) }
        }
        notice = "Đã sao lưu"
    }

    fun importBackup(uri: Uri) = launchReporting {
        val core = core()
        withContext(Dispatchers.IO) {
            val json = checkNotNull(tube.contentResolver.openInputStream(uri))
                .use { it.readBytes().decodeToString() }
            core.importBackup(json)
        }
        refreshLibrary()
        notice = "Đã khôi phục"
    }

    fun saveLog(uri: Uri) = launchReporting {
        withContext(Dispatchers.IO) {
            checkNotNull(tube.contentResolver.openOutputStream(uri, "wt"))
                .use { it.write(AppLog.read().toByteArray()) }
        }
        notice = "Đã lưu log"
    }

    fun copyLog() = launchReporting {
        // The clipboard has a size limit, so keep the most recent part.
        val log = withContext(Dispatchers.IO) { AppLog.read() }.takeLast(100_000)
        tube.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("log", log))
        notice = "Đã chép log"
    }

    fun togglePlay() = if (player.isPlaying) player.pause() else player.play()

    fun cycleSleepTimer() {
        sleepMinutes = when (sleepMinutes) { 0 -> 15; 15 -> 30; 30 -> 60; else -> 0 }
        sleepJob?.cancel()
        if (sleepMinutes == 0) return
        sleepJob = viewModelScope.launch {
            delay(sleepMinutes * 60_000L)
            player.pause()
            sleepMinutes = 0
        }
    }

    private suspend fun refreshLibrary() {
        val core = core()
        history = withContext(Dispatchers.IO) { core.history(50u) }
        saved = withContext(Dispatchers.IO) { core.watchLater() }
        channels = withContext(Dispatchers.IO) { core.localSubscriptions() }
        searches = withContext(Dispatchers.IO) { core.searches() }
        offline = withContext(Dispatchers.IO) { core.downloads(downloadRoot.path) }
    }

    fun toggleSaved(id: String, title: String) {
        launchReporting {
            val core = core()
            withContext(Dispatchers.IO) { core.toggleWatchLater(id, title) }
            refreshLibrary()
        }
    }

    fun download(id: String, title: String) {
        if (downloadProgress != null) return
        downloadProgress = 0
        viewModelScope.launch {
            try {
                val listener = object : DownloadListener {
                    // Called from a Rust thread; Compose state accepts that.
                    override fun onProgress(percent: UInt) {
                        downloadProgress = percent.toInt()
                    }
                }
                core().download(id, title, quality, downloadRoot.path, listener)
                refreshLibrary()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                downloadProgress = null
            }
        }
    }

    fun deleteDownload(id: String) {
        launchReporting {
            val core = core()
            withContext(Dispatchers.IO) { core.deleteDownload(downloadRoot.path, id) }
            refreshLibrary()
        }
    }

    fun clearHistory() {
        launchReporting {
            val core = core()
            withContext(Dispatchers.IO) { core.clearHistory() }
            refreshLibrary()
        }
    }

    fun cycleQuality() {
        quality = when (quality) { 360 -> 480; 480 -> 720; 720 -> 1080; else -> 360 }
        prefs.edit().putInt("quality", quality).apply()
    }

    fun toggleIncognito() {
        incognito = !incognito
        prefs.edit().putBoolean("incognito", incognito).apply()
    }

    fun toggleAutoPip() {
        autoPip = !autoPip
        prefs.edit().putBoolean("autoPip", autoPip).apply()
    }

    fun cycleTheme() {
        theme = ThemeMode.entries[(theme.ordinal + 1) % ThemeMode.entries.size]
        prefs.edit().putInt("theme", theme.ordinal).apply()
    }

    fun signOut() {
        stop()
        tube.signIn(null)
        CookieManager.getInstance().removeAllCookies(null)
        syncAccount()
    }

    /** Reloads the feeds after signing in or out. */
    fun syncAccount() {
        if (signedIn == tube.signedIn) return
        signedIn = tube.signedIn
        stop()
        home.refresh()
        subscriptions.refresh()
        launchReporting { core().prewarm() }
    }

    override fun onCleared() {
        stop()
        player.removeListener(listener)
    }
}
