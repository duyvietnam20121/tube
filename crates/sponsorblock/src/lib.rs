//! Skippable segments from sponsor.ajay.app. Only a hash prefix of the video ID is sent.

use std::time::Duration;

use serde::Deserialize;
use sha2::{Digest, Sha256};

#[derive(Deserialize)]
struct Entry {
    #[serde(rename = "videoID")]
    video_id: String,
    segments: Vec<Segment>,
}

#[derive(Deserialize)]
struct Segment {
    segment: [f64; 2],
}

/// `(start_ms, end_ms)` pairs. Any failure means "nothing to skip".
pub async fn segments(video_id: &str) -> Vec<(i64, i64)> {
    fetch(video_id).await.map(|body| parse(&body, video_id)).unwrap_or_default()
}

async fn fetch(video_id: &str) -> Option<Vec<u8>> {
    let hash = Sha256::digest(video_id.as_bytes());
    let url = format!(
        "https://sponsor.ajay.app/api/skipSegments/{:02x}{:02x}\
         ?categories=%5B%22sponsor%22%2C%22selfpromo%22%2C%22interaction%22%5D",
        hash[0], hash[1]
    );
    let client = reqwest::Client::builder().timeout(Duration::from_secs(4)).build().ok()?;
    let response = client.get(url).send().await.ok()?.error_for_status().ok()?;
    Some(response.bytes().await.ok()?.to_vec())
}

fn parse(body: &[u8], video_id: &str) -> Vec<(i64, i64)> {
    serde_json::from_slice::<Vec<Entry>>(body)
        .unwrap_or_default()
        .into_iter()
        .filter(|entry| entry.video_id == video_id)
        .flat_map(|entry| entry.segments)
        .map(|s| ((s.segment[0] * 1000.0) as i64, (s.segment[1] * 1000.0) as i64))
        .filter(|(start, end)| end > start)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::parse;

    #[test]
    fn keeps_only_the_requested_video() {
        let body = br#"[{"videoID":"other","segments":[{"segment":[1,2]}]},
                        {"videoID":"mine","segments":[{"segment":[3.5,9]},{"segment":[5,5]}]}]"#;
        assert_eq!(parse(body, "mine"), [(3500, 9000)]);
        assert!(parse(b"Not Found", "mine").is_empty());
    }
}
