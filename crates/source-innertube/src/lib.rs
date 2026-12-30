//! The only crate that knows about `innertube`.

use std::sync::{
    Arc, Mutex, PoisonError,
    atomic::{AtomicBool, Ordering},
};

use app_core::{Comment, Comments, Details, Feed, Page, Piece, PlaybackSession, SourceError, TrackKind, Video, VideoSource};
use innertube::{
    ClientConfig, Credentials, NSigSolver, Playback, PlaybackOptions, PoTokenProvider, Quality, SearchItem,
    SearchResults, SegmentTrack, SegmentVod, Session,
};

fn upstream(error: impl std::fmt::Display + std::fmt::Debug) -> SourceError {
    // The debug form keeps the variant and cause, which bug reports need.
    SourceError::Upstream(format!("{error}\n{error:?}"))
}

/// Feeds and searches share one response shape.
fn to_page(results: SearchResults) -> Page {
    Page { videos: to_videos(results.items), continuation: results.continuation }
}

fn to_videos(items: Vec<SearchItem>) -> Vec<Video> {
    items
        .into_iter()
        .filter_map(|item| match item {
            SearchItem::Video { id, title, channel, duration, live, members_only, .. } => {
                (!members_only).then_some(Video { id, title, channel, duration, live })
            }
            _ => None,
        })
        .collect()
}

pub struct InnertubeSource {
    session: Session,
    solver: NSigSolver,
    pot: Arc<dyn PoTokenProvider>,
}

impl InnertubeSource {
    /// `cookie` is the `Cookie` header of a signed-in YouTube session, if any.
    pub fn new(cookie: Option<&str>, language: &str, region: &str) -> Result<Self, SourceError> {
        // YouTube localises results from these, not only from the IP address.
        let mut config = ClientConfig::web();
        config.hl = language.to_owned();
        config.gl = region.to_owned();
        let session = match cookie {
            Some(header) => {
                let credentials = Credentials::from_cookie_header(header).map_err(upstream)?;
                Session::authenticated(config, credentials)
            }
            None => Session::new(config),
        };
        Ok(Self {
            session: session.map_err(upstream)?,
            solver: NSigSolver::new(),
            // Default backend runs BotGuard in-process.
            pot: innertube::pot_provider(Default::default(), innertube::WEB_USER_AGENT),
        })
    }
}

impl VideoSource for InnertubeSource {
    type Session = VodSession;

    async fn feed(&self, feed: Feed, continuation: Option<&str>) -> Result<Page, SourceError> {
        let results = match (continuation, feed) {
            (Some(token), _) => self.session.feed_continuation(token).await,
            (None, Feed::Home) => self.session.home().await,
            (None, Feed::Subscriptions) => self.session.subscriptions().await,
        }
        .map_err(upstream)?;
        Ok(to_page(results))
    }

    async fn details(&self, video_id: &str) -> Result<Details, SourceError> {
        let d = self.session.next(video_id).await.map_err(upstream)?;
        Ok(Details {
            title: d.title,
            channel_id: d.channel_id,
            channel: d.channel,
            subscriber_count: d.subscriber_count,
            view_count: d.view_count,
            published: d.published,
            like_count: d.like_count,
            description: d.description,
            comments_token: d.comments_continuation,
            related: to_videos(d.related),
        })
    }

    async fn comments(&self, token: &str) -> Result<Comments, SourceError> {
        let page = self.session.comments_page(token).await.map_err(upstream)?;
        let items = page
            .items
            .into_iter()
            .map(|c| Comment {
                author: c.author,
                text: c.text,
                published: c.published,
                like_count: c.like_count,
            })
            .collect();
        Ok(Comments { items, continuation: page.continuation })
    }

    async fn channel(
        &self,
        channel_id: &str,
        continuation: Option<&str>,
    ) -> Result<Page, SourceError> {
        let results = match continuation {
            Some(token) => self.session.channel_tab_continuation(token).await,
            None => self.session.channel_videos(channel_id).await,
        }
        .map_err(upstream)?;
        Ok(to_page(results))
    }

    async fn suggest(&self, query: &str) -> Result<Vec<String>, SourceError> {
        self.session.search_suggest(query).await.map_err(upstream)
    }

    async fn search(&self, query: &str, continuation: Option<&str>) -> Result<Page, SourceError> {
        let results = match continuation {
            Some(token) => self.session.search_continuation(token).await,
            None => self.session.search(query, None).await,
        }
        .map_err(upstream)?;

        Ok(to_page(results))
    }

    async fn recent(&self, query: &str) -> Result<Page, SourceError> {
        // YouTube's "uploaded this week" search filter.
        let results = self.session.search(query, Some("EgIIAw==")).await.map_err(upstream)?;
        Ok(to_page(results))
    }

    /// Fetches and solves YouTube's player script before the user picks a video.
    async fn prewarm(&self) {
        innertube::prewarm_session(&self.session, &self.solver).await;
    }

    async fn open(
        &self,
        video_id: &str,
        max_height: Option<i32>,
        start_ms: i64,
    ) -> Result<VodSession, SourceError> {
        let options = PlaybackOptions {
            quality: max_height.map_or_else(Quality::default, Quality::Height),
            vod_start_ms: start_ms,
            ..Default::default()
        };
        let pot = Arc::clone(&self.pot);
        match Playback::open(&self.session, &self.solver, pot, video_id, &options)
            .await
            .map_err(upstream)?
        {
            Playback::Vod(vod) => Ok(VodSession::new(vod, start_ms)),
            Playback::Live(_) => Err(SourceError::Unsupported("phát trực tiếp")),
        }
    }
}

struct Track {
    reader: Mutex<SegmentTrack>,
    interrupt: Arc<AtomicBool>,
}

impl Track {
    fn new(reader: SegmentTrack) -> Self {
        let interrupt = reader.interrupt_handle();
        Self { reader: Mutex::new(reader), interrupt }
    }

    fn wake(&self) {
        self.interrupt.store(true, Ordering::Relaxed);
    }

    fn reposition(&self, ms: i64) {
        self.wake();
        let mut reader = self.reader.lock().unwrap_or_else(PoisonError::into_inner);
        // Clear a flag that no blocked reader consumed.
        self.interrupt.store(false, Ordering::Relaxed);
        reader.reposition(ms);
    }
}

pub struct VodSession {
    vod: SegmentVod,
    video: Track,
    audio: Track,
}

impl VodSession {
    fn new(vod: SegmentVod, start_ms: i64) -> Self {
        let video = Track::new(vod.track(true, start_ms));
        let audio = Track::new(vod.track(false, start_ms));
        Self { vod, video, audio }
    }
}

impl PlaybackSession for VodSession {
    fn duration_ms(&self) -> i64 {
        self.vod.duration_ms()
    }

    fn next_piece(&self, kind: TrackKind) -> Result<Piece, SourceError> {
        let track = match kind {
            TrackKind::Video => &self.video,
            TrackKind::Audio => &self.audio,
        };
        let mut reader = track.reader.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(piece) = reader.next_piece() {
            return Ok(Piece::Data { start_ms: piece.start_ms, bytes: piece.bytes });
        }
        if let Some(error) = self.vod.failure() {
            return Err(upstream(error));
        }
        // Same end tolerance as the library.
        let ended = reader.cursor_ms() >= self.vod.duration_ms() - 1_500;
        Ok(if ended { Piece::End } else { Piece::Interrupted })
    }

    fn set_position(&self, ms: i64) {
        self.vod.set_playhead_ms(ms);
    }

    fn seek(&self, ms: i64) {
        self.vod.set_playhead_ms(ms);
        self.video.reposition(ms);
        self.audio.reposition(ms);
    }

    fn seek_track(&self, kind: TrackKind, ms: i64) {
        match kind {
            TrackKind::Video => self.video.reposition(ms),
            TrackKind::Audio => self.audio.reposition(ms),
        }
    }

    fn set_quality(&self, height: i32) {
        self.vod.pin_height(height);
    }

    fn cancel(&self) {
        self.video.wake();
        self.audio.wake();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn video(id: &str, members_only: bool) -> SearchItem {
        SearchItem::Video {
            id: id.into(),
            title: "T".into(),
            channel: Some("C".into()),
            channel_id: None,
            channel_avatar: None,
            views: None,
            published: None,
            duration: Some("1:00".into()),
            live: false,
            members_only,
            moving_thumbnail: None,
            preview_player_params: None,
        }
    }

    #[test]
    fn hides_members_only_videos_and_non_videos() {
        let items = vec![
            video("open", false),
            video("locked", true),
            SearchItem::ShortsShelf { title: String::new(), items: Vec::new() },
        ];
        let videos = to_videos(items);

        assert_eq!(videos.len(), 1);
        assert_eq!(videos[0].id, "open");
        assert_eq!(videos[0].duration.as_deref(), Some("1:00"));
    }

    #[test]
    fn rejects_a_cookie_without_a_login() {
        assert!(InnertubeSource::new(Some("PREF=1"), "vi", "VN").is_err());
        assert!(InnertubeSource::new(Some("SAPISID=abc"), "vi", "VN").is_ok());
        assert!(InnertubeSource::new(None, "vi", "VN").is_ok());
    }
}
