//! Domain model and the boundary between the app and any YouTube library.

pub mod downloads;
pub mod home;
pub mod link;

use std::future::Future;

#[derive(Debug, thiserror::Error)]
pub enum SourceError {
    #[error("lỗi nguồn video: {0}")]
    Upstream(String),
    #[error("chưa hỗ trợ: {0}")]
    Unsupported(&'static str),
    #[error("lỗi tệp: {0}")]
    Io(#[from] std::io::Error),
    #[error("đã huỷ")]
    Cancelled,
}

#[derive(Debug, Clone)]
pub struct Video {
    pub id: String,
    pub title: String,
    pub channel: Option<String>,
    pub duration: Option<String>,
    pub live: bool,
}

#[derive(Debug)]
pub struct Page {
    pub videos: Vec<Video>,
    pub continuation: Option<String>,
}

#[derive(Debug)]
pub struct Details {
    pub title: Option<String>,
    pub channel_id: Option<String>,
    pub channel: Option<String>,
    pub subscriber_count: Option<String>,
    pub view_count: Option<String>,
    pub published: Option<String>,
    pub like_count: Option<String>,
    pub description: Option<String>,
    pub comments_token: Option<String>,
    pub related: Vec<Video>,
}

#[derive(Debug)]
pub struct Comment {
    pub author: String,
    pub text: String,
    pub published: Option<String>,
    pub like_count: Option<String>,
}

#[derive(Debug)]
pub struct Comments {
    pub items: Vec<Comment>,
    pub continuation: Option<String>,
}

#[derive(Debug, Clone, Copy)]
pub enum Feed {
    Home,
    /// Requires a signed-in session.
    Subscriptions,
}

#[derive(Debug, Clone, Copy)]
pub enum TrackKind {
    Video,
    Audio,
}

#[derive(Debug)]
pub enum Piece {
    /// Media bytes, preceded by the init segment when the format changes.
    Data { start_ms: i64, bytes: Vec<u8> },
    /// A seek or cancel woke the reader; ask again if still playing.
    Interrupted,
    End,
}

pub trait PlaybackSession: Send + Sync {
    fn duration_ms(&self) -> i64;
    /// Blocks until data is available; call off the UI thread.
    fn next_piece(&self, track: TrackKind) -> Result<Piece, SourceError>;
    /// Reports the playhead so that fetching follows it.
    fn set_position(&self, ms: i64);
    fn seek(&self, ms: i64);
    fn set_quality(&self, height: i32);
    /// Restarts one track; the next piece begins with its init segment.
    fn seek_track(&self, _track: TrackKind, _ms: i64) {}
    fn cancel(&self);
}

pub trait VideoSource: Send + Sync {
    type Session: PlaybackSession;

    fn feed(
        &self,
        feed: Feed,
        continuation: Option<&str>,
    ) -> impl Future<Output = Result<Page, SourceError>> + Send;

    fn details(&self, video_id: &str) -> impl Future<Output = Result<Details, SourceError>> + Send;

    fn comments(&self, token: &str) -> impl Future<Output = Result<Comments, SourceError>> + Send;

    fn channel(
        &self,
        channel_id: &str,
        continuation: Option<&str>,
    ) -> impl Future<Output = Result<Page, SourceError>> + Send;

    fn suggest(
        &self,
        query: &str,
    ) -> impl Future<Output = Result<Vec<String>, SourceError>> + Send;

    fn search(
        &self,
        query: &str,
        continuation: Option<&str>,
    ) -> impl Future<Output = Result<Page, SourceError>> + Send;

    /// Videos uploaded recently; sources without such a filter use a plain search.
    fn recent(&self, query: &str) -> impl Future<Output = Result<Page, SourceError>> + Send {
        self.search(query, None)
    }

    /// Does the slow, video-independent setup ahead of the first video. Best effort.
    fn prewarm(&self) -> impl Future<Output = ()> + Send {
        async {}
    }

    fn open(
        &self,
        video_id: &str,
        max_height: Option<i32>,
        start_ms: i64,
    ) -> impl Future<Output = Result<Self::Session, SourceError>> + Send;
}
