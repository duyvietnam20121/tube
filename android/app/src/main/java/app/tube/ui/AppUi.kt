package app.tube.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.ui.PlayerView
import app.tube.*
import coil.compose.AsyncImage
import uniffi.ffi.Channel
import uniffi.ffi.VideoItem

private val Accent = Color(0xFF00897B)

@Composable
fun AppUi(vm: AppViewModel, inPip: Boolean) {
    val dark = when (vm.theme) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dark) darkColorScheme(primary = Accent) else lightColorScheme(primary = Accent)
    MaterialTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize()) {
            val landscape =
                LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val watching = vm.screen == Screen.WATCH && vm.nowPlaying != null
            // Either the button or turning the phone sideways gives a full-screen player.
            val full = watching && (vm.fullscreen || landscape)
            SystemBars(hidden = full && !inPip)
            val activity = LocalContext.current as Activity
            LaunchedEffect(watching) {
                if (!watching) {
                    vm.fullscreen = false
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            val toggle = {
                vm.fullscreen = !full
                activity.requestedOrientation =
                    if (full) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            when {
                inPip -> Video(vm, Modifier.fillMaxSize(), controls = false)
                full -> {
                    BackHandler(onBack = toggle)
                    Video(vm, Modifier.fillMaxSize(), onFullscreen = toggle)
                }
                else -> Shell(vm, toggle)
            }
            vm.error?.let { ErrorDialog(it) { vm.error = null } }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Shell(vm: AppViewModel, onFullscreen: () -> Unit) {
    BackHandler(enabled = vm.screen != Screen.HOME) { vm.open(Screen.HOME) }
    Scaffold(
        topBar = {
            if (vm.screen != Screen.WATCH) TopAppBar(
                title = { Text("Tube") },
                actions = {
                    IconButton({ vm.open(Screen.SEARCH) }) { Icon(Icons.Default.Search, "Tìm kiếm") }
                    IconButton({ vm.open(Screen.SETTINGS) }) { Icon(Icons.Default.Settings, "Cài đặt") }
                },
            )
        },
        bottomBar = {
            Column {
                val title = vm.nowPlaying
                if (title != null && vm.screen != Screen.WATCH) MiniPlayer(vm, title)
                NavigationBar {
                    listOf(
                        Triple(Screen.HOME, Icons.Default.Home, "Trang chủ"),
                        Triple(Screen.SUBSCRIPTIONS, Icons.Default.Notifications, "Đăng ký"),
                        Triple(Screen.LIBRARY, Icons.Default.AccountCircle, "Thư viện"),
                    ).forEach { (screen, icon, label) ->
                        NavigationBarItem(
                            selected = vm.screen == screen,
                            onClick = {
                                // Tapping the open home tab again reloads it.
                                if (screen == Screen.HOME && vm.screen == screen) vm.home.refresh()
                                vm.open(screen)
                            },
                            icon = { Icon(icon, null) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            vm.downloadProgress?.let {
                LinearProgressIndicator(progress = { it / 100f }, modifier = Modifier.fillMaxWidth())
            }
            when (vm.screen) {
                Screen.HOME -> {
                    Topics(vm)
                    Feed(vm, vm.home, "Không tải được video. Chạm Trang chủ để thử lại.")
                }
                Screen.SUBSCRIPTIONS -> Subscriptions(vm)
                Screen.CHANNEL -> vm.channel?.let {
                    ChannelRow(vm, it)
                    Feed(vm, vm.channelVideos, "Kênh chưa có video.")
                }
                Screen.LIBRARY -> Library(vm)
                Screen.SEARCH -> Search(vm)
                Screen.SETTINGS -> Settings(vm)
                Screen.WATCH -> Watch(vm, onFullscreen)
            }
        }
    }
}

@Composable
private fun Topics(vm: AppViewModel) {
    val topics = listOf(null, "Âm nhạc", "Trò chơi", "Tin tức", "Phim", "Lập trình", "Bóng đá")
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(topics) { topic ->
            FilterChip(
                selected = vm.topic == topic,
                onClick = { vm.selectTopic(topic) },
                label = { Text(topic ?: "Tất cả") },
            )
        }
    }
}

@Composable
private fun ChannelRow(vm: AppViewModel, channel: Channel, subtitle: String = "") {
    ListItem(
        headlineContent = { Text(channel.name) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            val subscribed = vm.channels.any { it.id == channel.id }
            FilledTonalButton({ vm.toggleSubscription(channel) }) {
                Text(if (subscribed) "Đã đăng ký" else "Đăng ký")
            }
        },
        modifier = Modifier.clickable { vm.openChannel(channel) },
    )
}

@Composable
private fun Subscriptions(vm: AppViewModel) {
    if (vm.channels.isNotEmpty()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(vm.channels) { channel ->
                AssistChip(onClick = { vm.openChannel(channel) }, label = { Text(channel.name) })
            }
        }
    }
    when {
        vm.signedIn -> Feed(vm, vm.subscriptions, "Chưa có video mới.")
        vm.channels.isEmpty() -> Message("Mở một video rồi bấm Đăng ký để lưu kênh vào đây.")
        else -> Message("Chọn một kênh ở trên để xem video.")
    }
}

@Composable
private fun SystemBars(hidden: Boolean) {
    val window = (LocalContext.current as Activity).window
    LaunchedEffect(hidden) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val bars = WindowInsetsCompat.Type.systemBars()
        if (hidden) controller.hide(bars) else controller.show(bars)
    }
}

@Composable
private fun Message(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) { Text(text) }
}

@Composable
private fun Feed(vm: AppViewModel, list: Paged, empty: String) {
    if (list.videos.isEmpty() && !list.loading) {
        return Column(
            Modifier.fillMaxSize().padding(24.dp),
            Arrangement.Center,
            Alignment.CenterHorizontally,
        ) {
            Text(empty)
            Button({ list.refresh() }) { Text("Thử lại") }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(list.videos) { VideoCard(vm, it) }
        item {
            if (list.loading) {
                Box(Modifier.fillMaxWidth().padding(16.dp), Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            list.next?.let { token -> LaunchedEffect(token) { list.more() } }
        }
    }
}

@Composable
private fun Thumbnail(id: String, modifier: Modifier) {
    AsyncImage(
        model = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
        // A grey box keeps the layout visible while loading or if loading fails.
        placeholder = ColorPainter(Color.Gray),
        error = ColorPainter(Color.DarkGray),
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.aspectRatio(16f / 9f),
    )
}

@Composable
private fun VideoCard(vm: AppViewModel, video: VideoItem) {
    Column(Modifier.clickable(enabled = !video.live) { vm.play(video.id, video.title) }) {
        Box {
            Thumbnail(video.id, Modifier.fillMaxWidth())
            Surface(
                color = Color.Black.copy(alpha = 0.8f),
                contentColor = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
            ) {
                val badge = if (video.live) "Trực tiếp (chưa hỗ trợ)" else video.duration.orEmpty()
                Text(badge, Modifier.padding(horizontal = 4.dp))
            }
        }
        ListItem(
            headlineContent = { Text(video.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(video.channel.orEmpty()) },
            trailingContent = { if (!video.live) VideoMenu(vm, video) },
        )
    }
}

@Composable
private fun VideoMenu(vm: AppViewModel, video: VideoItem) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Default.MoreVert, "Tuỳ chọn") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("Lưu / bỏ lưu xem sau") },
                onClick = {
                    open = false
                    vm.toggleSaved(video.id, video.title)
                },
            )
            DropdownMenuItem(
                text = { Text("Tải xuống") },
                onClick = {
                    open = false
                    vm.download(video.id, video.title)
                },
            )
        }
    }
}

private fun LazyListScope.header(text: String) {
    item { Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium) }
}

@Composable
private fun VideoRow(id: String, title: String, onClick: () -> Unit, action: @Composable () -> Unit = {}) {
    ListItem(
        leadingContent = { Thumbnail(id, Modifier.width(112.dp)) },
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingContent = action,
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun Library(vm: AppViewModel) {
    LazyColumn(Modifier.fillMaxSize()) {
        header("Đã tải")
        items(vm.offline) { entry ->
            VideoRow(entry.videoId, entry.title, { vm.playOffline(entry) }) {
                TextButton({ vm.deleteDownload(entry.videoId) }) { Text("Xoá") }
            }
        }
        header("Xem sau")
        items(vm.saved) { entry ->
            VideoRow(entry.videoId, entry.title, { vm.play(entry.videoId, entry.title) }) {
                TextButton({ vm.toggleSaved(entry.videoId, entry.title) }) { Text("Bỏ") }
            }
        }
        header("Lịch sử")
        items(vm.history) { entry ->
            VideoRow(entry.videoId, entry.title, { vm.play(entry.videoId, entry.title) })
        }
    }
}

@Composable
private fun Search(vm: AppViewModel) {
    OutlinedTextField(
        value = vm.query,
        onValueChange = { vm.typeQuery(it) },
        label = { Text("Tìm kiếm") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { vm.search() }),
    )
    if (vm.query.isBlank() && vm.searches.isNotEmpty()) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(vm.searches) { past ->
                ListItem(
                    headlineContent = { Text(past) },
                    leadingContent = { Icon(Icons.Default.Refresh, null) },
                    modifier = Modifier.clickable { vm.search(past) },
                )
            }
            item { TextButton({ vm.clearSearches() }) { Text("Xoá lịch sử tìm kiếm") } }
        }
    } else if (vm.suggestions.isEmpty()) {
        Feed(vm, vm.results, "Nhập từ khoá rồi bấm tìm.")
    } else {
        LazyColumn(Modifier.fillMaxSize()) {
            items(vm.suggestions) { suggestion ->
                ListItem(
                    headlineContent = { Text(suggestion) },
                    leadingContent = { Icon(Icons.Default.Search, null) },
                    modifier = Modifier.clickable { vm.search(suggestion) },
                )
            }
        }
    }
}

@Composable
private fun Video(
    vm: AppViewModel,
    modifier: Modifier,
    controls: Boolean = true,
    onFullscreen: (() -> Unit)? = null,
) {
    AndroidView(
        factory = { PlayerView(it).apply { player = vm.player } },
        update = { view ->
            view.useController = controls
            onFullscreen?.let { action ->
                view.setFullscreenButtonClickListener { action() }
            }
        },
        onRelease = { it.player = null },
        modifier = modifier,
    )
}

@Composable
private fun Watch(vm: AppViewModel, onFullscreen: () -> Unit) {
    Video(vm, Modifier.fillMaxWidth().aspectRatio(16f / 9f), onFullscreen = onFullscreen)
    val title = vm.nowPlaying ?: return
    val info = vm.info
    if (vm.preparing) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("Đang chuẩn bị video…", Modifier.padding(horizontal = 16.dp))
    }
    var expanded by remember(vm.nowPlayingId) { mutableStateOf(false) }
    var showComments by remember(vm.nowPlayingId) { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            ListItem(
                headlineContent = { Text(title) },
                supportingContent = {
                    Text(listOfNotNull(info?.viewCount, info?.published).joinToString(" · "))
                },
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                info?.likeCount?.let { Text("👍 $it", Modifier.padding(12.dp)) }
                TextButton({ vm.toggleSaved(vm.nowPlayingId, title) }) {
                    Text(if (vm.saved.any { it.videoId == vm.nowPlayingId }) "Bỏ lưu" else "Lưu")
                }
                TextButton({ vm.download(vm.nowPlayingId, title) }) { Text("Tải") }
                val context = LocalContext.current
                TextButton({
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/${vm.nowPlayingId}")
                    context.startActivity(Intent.createChooser(send, null))
                }) { Text("Chia sẻ") }
                TextButton({ vm.cycleQuality() }) { Text("${vm.quality}p") }
                TextButton({ vm.cycleSleepTimer() }) {
                    Text(if (vm.sleepMinutes == 0) "Hẹn giờ" else "Tắt sau ${vm.sleepMinutes} phút")
                }
            }
            if (info != null) {
                HorizontalDivider()
                val id = info.channelId
                val name = info.channel
                if (id != null && name != null) {
                    ChannelRow(vm, Channel(id, name), info.subscriberCount.orEmpty())
                }
                info.description?.let {
                    Text(
                        it,
                        Modifier.clickable { expanded = !expanded }.padding(horizontal = 16.dp),
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(
                    {
                        showComments = !showComments
                        if (showComments && vm.comments.isEmpty()) vm.loadComments()
                    },
                    Modifier.padding(horizontal = 8.dp),
                ) { Text(if (showComments) "Ẩn bình luận" else "Xem bình luận") }
                HorizontalDivider()
            }
        }
        if (showComments) {
            items(vm.comments) { comment ->
                ListItem(
                    overlineContent = {
                        Text(listOfNotNull(comment.author, comment.published).joinToString(" · "))
                    },
                    headlineContent = { Text(comment.text) },
                    supportingContent = { comment.likeCount?.let { Text("👍 $it") } },
                )
            }
            if (vm.nextComments != null) {
                item { TextButton({ vm.loadComments() }) { Text("Thêm bình luận") } }
            }
        }
        items(info?.related.orEmpty()) { VideoCard(vm, it) }
    }
}

@Composable
private fun MiniPlayer(vm: AppViewModel, title: String) {
    Surface(tonalElevation = 4.dp, onClick = { vm.open(Screen.WATCH) }) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Thumbnail(vm.nowPlayingId, Modifier.width(80.dp).padding(end = 8.dp))
            Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton({ vm.togglePlay() }) { Text(if (vm.isPlaying) "Dừng" else "Phát") }
            IconButton({ vm.stop() }) { Icon(Icons.Default.Close, "Đóng") }
        }
    }
}

@Composable
private fun Setting(title: String, value: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(value) },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun Settings(vm: AppViewModel) {
    val context = LocalContext.current
    fun onOff(value: Boolean) = if (value) "Bật" else "Tắt"
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Setting("Tài khoản YouTube", if (vm.signedIn) "Đăng xuất" else "Đăng nhập") {
            if (vm.signedIn) vm.signOut()
            else context.startActivity(Intent(context, LoginActivity::class.java))
        }
        Setting("Chất lượng tối đa", "${vm.quality}p") { vm.cycleQuality() }
        Setting("Tự vào cửa sổ nổi", onOff(vm.autoPip)) { vm.toggleAutoPip() }
        Setting("Giao diện", vm.theme.label) { vm.cycleTheme() }
        Setting("Tự phát video kế", onOff(vm.autoplay)) { vm.toggleAutoplay() }
        Setting("SponsorBlock (bỏ qua quảng cáo trong video)", onOff(vm.sponsorBlock)) {
            vm.toggleSponsorBlock()
        }
        val export = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri -> uri?.let { vm.exportBackup(it) } }
        val restore = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument(),
        ) { uri -> uri?.let { vm.importBackup(it) } }
        Setting("Sao lưu", vm.notice ?: "Lịch sử, xem sau, đăng ký") {
            export.launch("tube-backup.json")
        }
        Setting("Khôi phục", "Từ tệp sao lưu") { restore.launch(arrayOf("*/*")) }
        val saveLog = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/plain"),
        ) { uri -> uri?.let { vm.saveLog(it) } }
        Setting("Chép log", vm.notice ?: "Để dán khi báo lỗi") { vm.copyLog() }
        Setting("Lưu log ra tệp", "tube-log.txt") { saveLog.launch("tube-log.txt") }
        Setting("Chế độ ẩn danh", onOff(vm.incognito)) { vm.toggleIncognito() }
        Setting("Xoá lịch sử tìm kiếm", "${vm.searches.size} mục") { vm.clearSearches() }
        Setting("Xoá lịch sử xem", "Không thể hoàn tác") { vm.clearHistory() }
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        Setting("Phiên bản", version.orEmpty()) {}
    }
}

@Composable
private fun ErrorDialog(message: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Lỗi") },
        text = {
            SelectionContainer { Text(message, Modifier.verticalScroll(rememberScrollState())) }
        },
        confirmButton = {
            TextButton({
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("error", message))
            }) { Text("Chép") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Đóng") } },
    )
}
