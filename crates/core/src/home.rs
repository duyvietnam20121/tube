//! The home page: recommendations, with a search as the fallback.

use crate::{Feed, Page, SourceError, VideoSource};

const FALLBACK_QUERY: &str = "video thịnh hành Việt Nam";
/// Marks a continuation token that belongs to a search, not to the feed.
const SEPARATOR: char = '\u{1f}';

pub async fn load<S: VideoSource>(
    source: &S,
    topic: Option<&str>,
    continuation: Option<&str>,
) -> Result<Page, SourceError> {
    if let Some(token) = continuation {
        return match token.split_once(SEPARATOR) {
            Some((query, token)) => search(source, query, Some(token)).await,
            None => source.feed(Feed::Home, Some(token)).await,
        };
    }
    // YouTube often recommends nothing to a new or anonymous visitor.
    if topic.is_none()
        && let Ok(page) = source.feed(Feed::Home, None).await
        && !page.videos.is_empty()
    {
        return Ok(page);
    }
    search(source, topic.unwrap_or(FALLBACK_QUERY), None).await
}

async fn search<S: VideoSource>(
    source: &S,
    query: &str,
    token: Option<&str>,
) -> Result<Page, SourceError> {
    let mut page = source.search(query, token).await?;
    page.continuation = page.continuation.map(|next| format!("{query}{SEPARATOR}{next}"));
    Ok(page)
}

#[cfg(test)]
mod tests {
    use std::{
        future::Future,
        pin::pin,
        task::{Context, Poll, Waker},
    };

    use super::*;
    use crate::{Comments, Details, Piece, PlaybackSession, TrackKind, Video};

    /// Futures of the fake never wait, so one poll finishes them.
    fn run<T>(future: impl Future<Output = T>) -> T {
        match pin!(future).poll(&mut Context::from_waker(Waker::noop())) {
            Poll::Ready(value) => value,
            Poll::Pending => panic!("fake future must not wait"),
        }
    }

    struct NoSession;

    impl PlaybackSession for NoSession {
        fn duration_ms(&self) -> i64 {
            0
        }
        fn next_piece(&self, _: TrackKind) -> Result<Piece, SourceError> {
            Ok(Piece::End)
        }
        fn set_position(&self, _: i64) {}
        fn seek(&self, _: i64) {}
        fn set_quality(&self, _: i32) {}
        fn cancel(&self) {}
    }

    struct Fake {
        feed_has_videos: bool,
    }

    fn page(id: &str) -> Page {
        let video = Video {
            id: id.into(),
            title: String::new(),
            channel: None,
            duration: None,
            live: false,
        };
        Page { videos: vec![video], continuation: Some("next".into()) }
    }

    impl VideoSource for Fake {
        type Session = NoSession;

        async fn feed(&self, _: Feed, _: Option<&str>) -> Result<Page, SourceError> {
            let mut result = page("feed");
            if !self.feed_has_videos {
                result.videos.clear();
            }
            Ok(result)
        }
        async fn search(&self, query: &str, token: Option<&str>) -> Result<Page, SourceError> {
            Ok(page(&format!("{query}/{}", token.unwrap_or("first"))))
        }
        async fn details(&self, _: &str) -> Result<Details, SourceError> {
            Err(SourceError::Cancelled)
        }
        async fn comments(&self, _: &str) -> Result<Comments, SourceError> {
            Err(SourceError::Cancelled)
        }
        async fn channel(&self, _: &str, _: Option<&str>) -> Result<Page, SourceError> {
            Err(SourceError::Cancelled)
        }
        async fn suggest(&self, _: &str) -> Result<Vec<String>, SourceError> {
            Ok(Vec::new())
        }
        async fn open(&self, _: &str, _: Option<i32>, _: i64) -> Result<NoSession, SourceError> {
            Ok(NoSession)
        }
    }

    #[test]
    fn uses_the_feed_when_it_has_videos() {
        let page = run(load(&Fake { feed_has_videos: true }, None, None)).unwrap();
        assert_eq!(page.videos[0].id, "feed");
    }

    #[test]
    fn empty_feed_falls_back_to_search_and_keeps_paging_it() {
        let source = Fake { feed_has_videos: false };
        let first = run(load(&source, None, None)).unwrap();
        assert_eq!(first.videos[0].id, format!("{FALLBACK_QUERY}/first"));

        let second = run(load(&source, None, first.continuation.as_deref())).unwrap();
        assert_eq!(second.videos[0].id, format!("{FALLBACK_QUERY}/next"));
    }

    #[test]
    fn topic_searches_even_when_the_feed_has_videos() {
        let source = Fake { feed_has_videos: true };
        let page = run(load(&source, Some("nhạc"), None)).unwrap();
        assert_eq!(page.videos[0].id, "nhạc/first");
    }
}
