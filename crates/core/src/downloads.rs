//! Offline videos: one folder each, holding `video`, `audio` and `title`.

use std::{
    fs::{self, File},
    io::{self, BufWriter, Write},
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
};

use crate::{Piece, PlaybackSession, SourceError, TrackKind};

pub struct Entry {
    pub id: String,
    pub title: String,
}

/// Completed downloads; a folder without a title file is unfinished.
pub fn list(root: &Path) -> Vec<Entry> {
    let Ok(folders) = fs::read_dir(root) else {
        return Vec::new();
    };
    folders
        .flatten()
        .filter_map(|folder| {
            let title = fs::read_to_string(folder.path().join("title")).ok()?;
            Some(Entry { id: folder.file_name().into_string().ok()?, title })
        })
        .collect()
}

pub fn delete(root: &Path, id: &str) -> io::Result<()> {
    fs::remove_dir_all(root.join(id))
}

/// Downloads both tracks into `dir`, removing it again on any failure.
pub fn save(
    session: &impl PlaybackSession,
    dir: &Path,
    title: &str,
    cancelled: &AtomicBool,
    on_progress: impl FnMut(u32),
) -> Result<(), SourceError> {
    fs::create_dir_all(dir)?;
    let result = write_tracks(session, dir, cancelled, on_progress)
        // Written last: it marks the download as complete.
        .and_then(|()| Ok(fs::write(dir.join("title"), title)?));
    if result.is_err() {
        // Best effort; the original error matters more.
        let _ = fs::remove_dir_all(dir);
    }
    result
}

struct Track {
    kind: TrackKind,
    file: BufWriter<File>,
    reached_ms: i64,
}

fn write_tracks(
    session: &impl PlaybackSession,
    dir: &Path,
    cancelled: &AtomicBool,
    mut on_progress: impl FnMut(u32),
) -> Result<(), SourceError> {
    let create = |kind, name| -> io::Result<Track> {
        let file = BufWriter::new(File::create(dir.join(name))?);
        Ok(Track { kind, file, reached_ms: 0 })
    };
    let mut pending = vec![create(TrackKind::Video, "video")?, create(TrackKind::Audio, "audio")?];
    let duration = session.duration_ms().max(1);
    let mut shown = 0;

    // Always advance the track that is behind, so fetching stays close to both.
    while let Some(index) = (0..pending.len()).min_by_key(|&i| pending[i].reached_ms) {
        if cancelled.load(Ordering::Relaxed) {
            return Err(SourceError::Cancelled);
        }
        let track = &mut pending[index];
        session.set_position(track.reached_ms);
        match session.next_piece(track.kind)? {
            Piece::Data { start_ms, bytes } => {
                track.file.write_all(&bytes)?;
                track.reached_ms = start_ms;
                // The tracks report in turn, so only forward movement is shown.
                let percent = (start_ms * 100 / duration).clamp(0, 100) as u32;
                if percent > shown {
                    shown = percent;
                    on_progress(percent);
                }
            }
            Piece::End => {
                track.file.flush()?;
                pending.remove(index);
            }
            Piece::Interrupted => return Err(SourceError::Cancelled),
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use std::{collections::VecDeque, sync::Mutex};

    use super::*;

    /// Replays scripted pieces for the video and audio tracks.
    struct Fake([Mutex<VecDeque<Piece>>; 2]);

    impl Fake {
        fn new(video: Vec<Piece>, audio: Vec<Piece>) -> Self {
            Self([Mutex::new(video.into()), Mutex::new(audio.into())])
        }
    }

    impl PlaybackSession for Fake {
        fn duration_ms(&self) -> i64 {
            2_000
        }
        fn next_piece(&self, track: TrackKind) -> Result<Piece, SourceError> {
            let queue = &self.0[matches!(track, TrackKind::Audio) as usize];
            Ok(queue.lock().unwrap().pop_front().unwrap_or(Piece::End))
        }
        fn set_position(&self, _: i64) {}
        fn seek(&self, _: i64) {}
        fn set_quality(&self, _: i32) {}
        fn cancel(&self) {}
    }

    fn data(start_ms: i64, text: &str) -> Piece {
        Piece::Data { start_ms, bytes: text.into() }
    }

    fn temp_root(name: &str) -> std::path::PathBuf {
        let root = std::env::temp_dir().join(format!("tube-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        root
    }

    #[test]
    fn saves_both_tracks_then_lists_and_deletes() {
        let root = temp_root("save");
        let session = Fake::new(vec![data(0, "v1"), data(1_000, "v2")], vec![data(0, "a1")]);
        let mut progress = Vec::new();

        let cancelled = AtomicBool::new(false);
        save(&session, &root.join("abc"), "Tên", &cancelled, |p| progress.push(p)).unwrap();

        assert_eq!(fs::read(root.join("abc/video")).unwrap(), b"v1v2");
        assert_eq!(fs::read(root.join("abc/audio")).unwrap(), b"a1");
        assert_eq!(progress, [50]);
        assert_eq!(list(&root)[0].title, "Tên");
        delete(&root, "abc").unwrap();
        assert!(list(&root).is_empty());
        fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn interrupted_or_cancelled_download_leaves_nothing() {
        for (interrupted, name) in [(true, "interrupted"), (false, "cancelled")] {
            let root = temp_root(name);
            let video = if interrupted { vec![Piece::Interrupted] } else { vec![data(0, "v")] };
            let cancelled = AtomicBool::new(!interrupted);

            let result =
                save(&Fake::new(video, vec![]), &root.join("abc"), "t", &cancelled, |_| {});

            assert!(matches!(result, Err(SourceError::Cancelled)));
            assert!(!root.join("abc").exists());
            let _ = fs::remove_dir_all(root);
        }
    }
}
