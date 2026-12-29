//! Finds the video in text shared to the app.

const PREFIXES: [&str; 4] = ["youtu.be/", "youtube.com/watch?v=", "youtube.com/shorts/", "youtube.com/live/"];

/// The 11-character video ID of the first YouTube link in `text`.
pub fn video_id(text: &str) -> Option<String> {
    PREFIXES.iter().find_map(|prefix| {
        let (before, after) = text.split_once(prefix)?;
        // Reject look-alike hosts such as `evilyoutube.com`.
        if before.ends_with(|c: char| c.is_alphanumeric() || c == '-') {
            return None;
        }
        let id: String = after
            .chars()
            .take_while(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
            .collect();
        (id.len() == 11).then_some(id)
    })
}

#[cfg(test)]
mod tests {
    use super::video_id;

    #[test]
    fn reads_common_link_forms() {
        for link in [
            "https://youtu.be/dQw4w9WgXcQ?si=x",
            "Xem: https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1",
            "https://m.youtube.com/shorts/dQw4w9WgXcQ",
        ] {
            assert_eq!(video_id(link).as_deref(), Some("dQw4w9WgXcQ"), "{link}");
        }
    }

    #[test]
    fn rejects_other_hosts_and_bad_ids() {
        assert_eq!(video_id("https://evilyoutube.com/watch?v=dQw4w9WgXcQ"), None);
        assert_eq!(video_id("https://youtu.be/short"), None);
    }
}
