//! The API exposed to Kotlin.

use std::{
    path::Path,
    sync::{
        Arc, Mutex, PoisonError,
        atomic::{AtomicBool, Ordering},
    },
};

use app_core::{Feed, Page, Piece, PlaybackSession, TrackKind, VideoSource, downloads, home, link};
use source_innertube::{InnertubeSource, VodSession};
use storage::Storage;
use tokio::runtime::{Builder, Runtime};

uniffi::setup_scaffolding!();

/// Logcat tag `TubeRust`. Without this, a stalled request leaves no trace.
#[cfg(target_os = "android")]
fn init_logging() {
    use tracing_subscriber::{filter::Targets, layer::SubscriberExt, util::SubscriberInitExt};
    use tracing::Level;

    // Library debug logs cost time on old phones, so release builds skip them.
    let library = if cfg!(debug_assertions) { Level::DEBUG } else { Level::INFO };
    let filter = Targets::new()
        .with_default(Level::INFO)
        .with_target("innertube", library)
        .with_target("innertube_js", library)
        .with_target("innertube_sabr", library)
        .with_target("innertube_pot", library);
    if let Ok(layer) = tracing_android::layer("TubeRust") {
        // Fails on the second call (after signing in), which is harmless.
        let _ = tracing_subscriber::registry().with(filter).with(layer).try_init();
    }
}

#[cfg(not(target_os = "android"))]
fn init_logging() {}

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum AppError {
    #[error("{0}")]
    Failed(String),
}

fn fail(error: impl std::fmt::Display) -> AppError {
    AppError::Failed(error.to_string())
}

#[derive(uniffi::Record)]
pub struct SkipSegment {
    pub start_ms: i64,
    pub end_ms: i64,
}

#[derive(uniffi::Record)]
pub struct VideoItem {
    pub id: String,
    pub title: String,
    pub channel: Option<String>,
    pub duration: Option<String>,
    pub live: bool,
}

#[derive(uniffi::Record)]
pub struct SearchPage {
    pub videos: Vec<VideoItem>,
    pub continuation: Option<String>,
}

#[derive(uniffi::Record)]
pub struct HistoryItem {
    pub video_id: String,
    pub title: String,
    pub position_ms: i64,
}

#[derive(uniffi::Record)]
pub struct SavedVideo {
    pub video_id: String,
    pub title: String,
}

#[derive(uniffi::Record)]
pub struct VideoInfo {
    pub title: Option<String>,
    pub channel_id: Option<String>,
    pub channel: Option<String>,
    pub subscriber_count: Option<String>,
    pub view_count: Option<String>,
    pub published: Option<String>,
    pub like_count: Option<String>,
    pub description: Option<String>,
    pub comments_token: Option<String>,
    pub related: Vec<VideoItem>,
}

#[derive(uniffi::Record)]
pub struct CommentItem {
    pub author: String,
    pub text: String,
    pub published: Option<String>,
    pub like_count: Option<String>,
}

#[derive(uniffi::Record)]
pub struct CommentPage {
    pub items: Vec<CommentItem>,
    pub continuation: Option<String>,
}

#[derive(uniffi::Record)]
pub struct Channel {
    pub id: String,
    pub name: String,
}

#[derive(uniffi::Enum)]
pub enum MediaPiece {
    Data { start_ms: i64, bytes: Vec<u8> },
    Interrupted,
    End,
}

fn to_search_page(page: Page) -> SearchPage {
    let videos = page.videos.into_iter().map(to_item).collect();
    SearchPage { videos, continuation: page.continuation }
}

fn to_item(v: app_core::Video) -> VideoItem {
    VideoItem { id: v.id, title: v.title, channel: v.channel, duration: v.duration, live: v.live }
}

#[uniffi::export]
pub fn video_id_from_text(text: String) -> Option<String> {
    link::video_id(&text)
}

/// Implemented in Kotlin to show download progress.
#[uniffi::export(with_foreign)]
pub trait DownloadListener: Send + Sync {
    fn on_progress(&self, percent: u32);
}

/// Stops the blocking download when Kotlin cancels the call.
struct CancelOnDrop(Arc<AtomicBool>);

impl Drop for CancelOnDrop {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Relaxed);
    }
}

#[derive(uniffi::Object)]
pub struct App {
    incognito: AtomicBool,
    language: String,
    runtime: Runtime,
    source: Arc<InnertubeSource>,
    storage: Mutex<Storage>,
}

#[uniffi::export]
impl App {
    #[uniffi::constructor]
    pub fn new(
        database_path: String,
        cookie: Option<String>,
        language: String,
        region: String,
    ) -> Result<Arc<Self>, AppError> {
        init_logging();
        // Built first: `language` is moved into the struct below.
        let source = InnertubeSource::new(cookie.as_deref(), &language, &region).map_err(fail)?;
        Ok(Arc::new(Self {
            language,
            incognito: AtomicBool::new(false),
            // QuickJS recurses deeply while solving YouTube's player script, which
            // can overflow the small default stack and kill the whole process.
            runtime: Builder::new_multi_thread()
                // The work is network bound; fewer threads means less stack memory.
                .worker_threads(2)
                .thread_stack_size(8 * 1024 * 1024)
                .enable_all()
                .build()
                .map_err(fail)?,
            source: Arc::new(source),
            storage: Mutex::new(Storage::open(Path::new(&database_path)).map_err(fail)?),
        }))
    }

    /// The home feed, or the signed-in subscriptions feed.
    pub async fn feed(
        &self,
        subscriptions: bool,
        continuation: Option<String>,
    ) -> Result<SearchPage, AppError> {
        let source = Arc::clone(&self.source);
        let feed = if subscriptions { Feed::Subscriptions } else { Feed::Home };
        let page = self
            .runtime
            .spawn(async move { source.feed(feed, continuation.as_deref()).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        Ok(to_search_page(page))
    }

    pub fn add_search(&self, query: String) -> Result<(), AppError> {
        if self.incognito.load(Ordering::Relaxed) {
            return Ok(());
        }
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.add_search(query.trim()).map_err(fail)
    }

    pub fn searches(&self) -> Result<Vec<String>, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.searches(15).map_err(fail)
    }

    pub fn clear_searches(&self) -> Result<(), AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.clear_searches().map_err(fail)
    }

    pub async fn skip_segments(&self, video_id: String) -> Result<Vec<SkipSegment>, AppError> {
        let found = self
            .runtime
            .spawn(async move { sponsorblock::segments(&video_id).await })
            .await
            .map_err(fail)?;
        Ok(found.into_iter().map(|(start_ms, end_ms)| SkipSegment { start_ms, end_ms }).collect())
    }

    pub fn position_of(&self, video_id: String) -> Result<i64, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.position(&video_id).map_err(fail)
    }

    pub fn export_backup(&self) -> Result<String, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.export().map_err(fail)
    }

    pub fn import_backup(&self, json: String) -> Result<(), AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.import(&json).map_err(fail)
    }

    pub fn clear_history(&self) -> Result<(), AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.clear_history().map_err(fail)
    }

    pub async fn details(&self, video_id: String) -> Result<VideoInfo, AppError> {
        let source = Arc::clone(&self.source);
        let d = self
            .runtime
            .spawn(async move { source.details(&video_id).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        Ok(VideoInfo {
            title: d.title,
            channel_id: d.channel_id,
            channel: d.channel,
            subscriber_count: d.subscriber_count,
            view_count: d.view_count,
            published: d.published,
            like_count: d.like_count,
            description: d.description,
            comments_token: d.comments_token,
            related: d.related.into_iter().map(to_item).collect(),
        })
    }

    pub async fn comments(&self, token: String) -> Result<CommentPage, AppError> {
        let source = Arc::clone(&self.source);
        let page = self
            .runtime
            .spawn(async move { source.comments(&token).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        let items = page
            .items
            .into_iter()
            .map(|c| CommentItem {
                author: c.author,
                text: c.text,
                published: c.published,
                like_count: c.like_count,
            })
            .collect();
        Ok(CommentPage { items, continuation: page.continuation })
    }

    pub async fn channel(
        &self,
        channel_id: String,
        continuation: Option<String>,
    ) -> Result<SearchPage, AppError> {
        let source = Arc::clone(&self.source);
        let page = self
            .runtime
            .spawn(async move { source.channel(&channel_id, continuation.as_deref()).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        Ok(to_search_page(page))
    }

    pub fn local_subscriptions(&self) -> Result<Vec<Channel>, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        let rows = storage.subscriptions().map_err(fail)?;
        Ok(rows.into_iter().map(|(id, name)| Channel { id, name }).collect())
    }

    /// Subscriptions are kept on this device; the YouTube account is not changed.
    pub fn set_subscribed(&self, channel: Channel, subscribed: bool) -> Result<(), AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        if subscribed {
            storage.subscribe(&channel.id, &channel.name)
        } else {
            storage.unsubscribe(&channel.id)
        }
        .map_err(fail)
    }

    pub async fn suggest(&self, query: String) -> Result<Vec<String>, AppError> {
        let source = Arc::clone(&self.source);
        self.runtime
            .spawn(async move { source.suggest(&query).await })
            .await
            .map_err(fail)?
            .map_err(fail)
    }

    pub async fn search(
        &self,
        query: String,
        continuation: Option<String>,
    ) -> Result<SearchPage, AppError> {
        let source = Arc::clone(&self.source);
        let page = self
            .runtime
            .spawn(async move { source.search(&query, continuation.as_deref()).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        Ok(to_search_page(page))
    }

    pub async fn prewarm(&self) {
        let source = Arc::clone(&self.source);
        let started = std::time::Instant::now();
        // Nothing to report: on failure the first video just pays the cost itself.
        let _ = self.runtime.spawn(async move { source.prewarm().await }).await;
        tracing::info!("prewarm took {:?}", started.elapsed());
    }

    pub async fn open(
        &self,
        video_id: String,
        max_height: Option<i32>,
        start_ms: i64,
    ) -> Result<Arc<Player>, AppError> {
        let source = Arc::clone(&self.source);
        tracing::info!("open {video_id}: start");
        let started = std::time::Instant::now();
        let result = self
            .runtime
            .spawn(async move { source.open(&video_id, max_height, start_ms).await })
            .await
            .map_err(fail)?;
        match &result {
            Ok(_) => tracing::info!("open: ready after {:?}", started.elapsed()),
            Err(error) => tracing::error!("open: failed after {:?}: {error}", started.elapsed()),
        }
        Ok(Arc::new(Player(result.map_err(fail)?)))
    }

    pub fn history(&self, limit: u32) -> Result<Vec<HistoryItem>, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        let entries = storage.history(limit).map_err(fail)?;
        Ok(entries
            .into_iter()
            .map(|e| HistoryItem {
                video_id: e.video_id,
                title: e.title,
                position_ms: e.position_ms,
            })
            .collect())
    }

    pub fn toggle_watch_later(&self, video_id: String, title: String) -> Result<(), AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.toggle_watch_later(&video_id, &title).map_err(fail)
    }

    pub fn watch_later(&self) -> Result<Vec<SavedVideo>, AppError> {
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        let rows = storage.watch_later().map_err(fail)?;
        Ok(rows
            .into_iter()
            .map(|(video_id, title)| SavedVideo { video_id, title })
            .collect())
    }

    pub fn set_incognito(&self, enabled: bool) {
        self.incognito.store(enabled, Ordering::Relaxed);
    }

    pub async fn home(
        &self,
        topic: Option<String>,
        continuation: Option<String>,
    ) -> Result<SearchPage, AppError> {
        let source = Arc::clone(&self.source);
        let language = self.language.clone();
        let page = self
            .runtime
            .spawn(async move {
                home::load(source.as_ref(), &language, topic.as_deref(), continuation.as_deref()).await
            })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        Ok(to_search_page(page))
    }

    pub async fn download(
        &self,
        video_id: String,
        title: String,
        max_height: i32,
        root: String,
        listener: Arc<dyn DownloadListener>,
    ) -> Result<(), AppError> {
        let source = Arc::clone(&self.source);
        let dir = Path::new(&root).join(&video_id);
        let session = self
            .runtime
            .spawn(async move { source.open(&video_id, Some(max_height), 0).await })
            .await
            .map_err(fail)?
            .map_err(fail)?;
        let cancelled = Arc::new(AtomicBool::new(false));
        let _guard = CancelOnDrop(Arc::clone(&cancelled));
        self.runtime
            .spawn_blocking(move || {
                downloads::save(&session, &dir, &title, &cancelled, |percent| {
                    listener.on_progress(percent)
                })
            })
            .await
            .map_err(fail)?
            .map_err(fail)
    }

    pub fn downloads(&self, root: String) -> Vec<SavedVideo> {
        downloads::list(Path::new(&root))
            .into_iter()
            .map(|e| SavedVideo { video_id: e.id, title: e.title })
            .collect()
    }

    pub fn delete_download(&self, root: String, video_id: String) -> Result<(), AppError> {
        downloads::delete(Path::new(&root), &video_id).map_err(fail)
    }

    pub fn save_position(
        &self,
        video_id: String,
        title: String,
        position_ms: i64,
    ) -> Result<(), AppError> {
        if self.incognito.load(Ordering::Relaxed) {
            return Ok(());
        }
        let storage = self.storage.lock().unwrap_or_else(PoisonError::into_inner);
        storage.save_position(&video_id, &title, position_ms).map_err(fail)
    }
}

#[derive(uniffi::Object)]
pub struct Player(VodSession);

#[uniffi::export]
impl Player {
    pub fn duration_ms(&self) -> i64 {
        self.0.duration_ms()
    }

    /// Blocking: call from `Dispatchers.IO`.
    pub fn next_piece(&self, video: bool) -> Result<MediaPiece, AppError> {
        let kind = if video { TrackKind::Video } else { TrackKind::Audio };
        Ok(match self.0.next_piece(kind).map_err(fail)? {
            Piece::Data { start_ms, bytes } => MediaPiece::Data { start_ms, bytes },
            Piece::Interrupted => MediaPiece::Interrupted,
            Piece::End => MediaPiece::End,
        })
    }

    pub fn set_position(&self, ms: i64) {
        self.0.set_position(ms);
    }

    pub fn seek(&self, ms: i64) {
        self.0.seek(ms);
    }

    pub fn seek_track(&self, video: bool, ms: i64) {
        let kind = if video { TrackKind::Video } else { TrackKind::Audio };
        self.0.seek_track(kind, ms);
    }

    pub fn set_quality(&self, height: i32) {
        self.0.set_quality(height);
    }

    pub fn cancel(&self) {
        self.0.cancel();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A fresh anonymous app; nothing here touches the network.
    fn app(name: &str) -> (Arc<App>, std::path::PathBuf) {
        let root = std::env::temp_dir().join(format!("tube-ffi-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let database = root.join("db").into_os_string().into_string().unwrap();
        (App::new(database, None, "vi".into(), "VN".into()).unwrap(), root)
    }

    #[test]
    fn incognito_saves_no_history() {
        let (app, root) = app("incognito");
        app.set_incognito(true);
        app.save_position("a".into(), "A".into(), 1).unwrap();
        assert!(app.history(10).unwrap().is_empty());

        app.set_incognito(false);
        app.save_position("a".into(), "A".into(), 1).unwrap();
        assert_eq!(app.history(10).unwrap().len(), 1);
        app.clear_history().unwrap();
        assert!(app.history(10).unwrap().is_empty());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn keeps_library_entries() {
        let (app, root) = app("library");
        app.toggle_watch_later("a".into(), "A".into()).unwrap();
        assert_eq!(app.watch_later().unwrap()[0].video_id, "a");

        let channel = || Channel { id: "UC1".into(), name: "N".into() };
        app.set_subscribed(channel(), true).unwrap();
        assert_eq!(app.local_subscriptions().unwrap().len(), 1);
        app.set_subscribed(channel(), false).unwrap();
        assert!(app.local_subscriptions().unwrap().is_empty());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn lists_and_deletes_downloads() {
        let (app, root) = app("downloads");
        let folder = root.join("videos");
        std::fs::create_dir_all(folder.join("done")).unwrap();
        std::fs::create_dir_all(folder.join("partial")).unwrap();
        std::fs::write(folder.join("done/title"), "Xong").unwrap();
        let path = folder.to_str().unwrap().to_string();

        let found = app.downloads(path.clone());
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].title, "Xong");
        app.delete_download(path.clone(), "done".into()).unwrap();
        assert!(app.downloads(path).is_empty());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn dropping_the_guard_cancels_the_download() {
        let flag = Arc::new(AtomicBool::new(false));
        drop(CancelOnDrop(Arc::clone(&flag)));
        assert!(flag.load(Ordering::Relaxed));
    }
}
