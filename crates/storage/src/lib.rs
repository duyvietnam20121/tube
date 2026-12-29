//! Local data: history and subscriptions.

mod backup;

use std::path::Path;

use rusqlite::{Connection, Result, params};

const SCHEMA_V1: &str = "
BEGIN;
CREATE TABLE subscription (
    channel_id TEXT PRIMARY KEY,
    name       TEXT NOT NULL,
    added_at   INTEGER NOT NULL DEFAULT (unixepoch())
);
CREATE TABLE history (
    video_id    TEXT PRIMARY KEY,
    title       TEXT NOT NULL,
    position_ms INTEGER NOT NULL DEFAULT 0,
    watched_at  INTEGER NOT NULL
);
CREATE INDEX history_watched_at ON history(watched_at);
PRAGMA user_version = 1;
COMMIT;";

const SCHEMA_V2: &str = "
BEGIN;
CREATE TABLE watch_later (
    video_id TEXT PRIMARY KEY,
    title    TEXT NOT NULL
);
PRAGMA user_version = 2;
COMMIT;";

const SCHEMA_V3: &str = "
BEGIN;
CREATE TABLE search_history (query TEXT PRIMARY KEY);
PRAGMA user_version = 3;
COMMIT;";

pub struct HistoryEntry {
    pub video_id: String,
    pub title: String,
    pub position_ms: i64,
}

pub struct Storage(Connection);

impl Storage {
    pub fn open(path: &Path) -> Result<Self> {
        let db = Connection::open(path)?;
        // The position is saved often: WAL avoids a full sync on every write.
        db.execute_batch("PRAGMA journal_mode = WAL; PRAGMA synchronous = NORMAL;")?;
        let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
        if version < 1 {
            db.execute_batch(SCHEMA_V1)?;
        }
        if version < 2 {
            db.execute_batch(SCHEMA_V2)?;
        }
        if version < 3 {
            db.execute_batch(SCHEMA_V3)?;
        }
        Ok(Self(db))
    }

    pub fn save_position(&self, video_id: &str, title: &str, position_ms: i64) -> Result<()> {
        self.0.execute(
            "INSERT INTO history VALUES (?1, ?2, ?3, unixepoch())
             ON CONFLICT(video_id) DO UPDATE SET
                 title = ?2, position_ms = ?3, watched_at = unixepoch()",
            params![video_id, title, position_ms],
        )?;
        Ok(())
    }

    pub fn history(&self, limit: u32) -> Result<Vec<HistoryEntry>> {
        let mut statement = self.0.prepare(
            "SELECT video_id, title, position_ms FROM history
             ORDER BY watched_at DESC LIMIT ?1",
        )?;
        statement
            .query_map([limit], |row| {
                Ok(HistoryEntry {
                    video_id: row.get(0)?,
                    title: row.get(1)?,
                    position_ms: row.get(2)?,
                })
            })?
            .collect()
    }

    /// Adds the video, or removes it when it is already saved.
    pub fn toggle_watch_later(&self, video_id: &str, title: &str) -> Result<()> {
        let removed = self.0.execute("DELETE FROM watch_later WHERE video_id = ?1", [video_id])?;
        if removed == 0 {
            self.0.execute("INSERT INTO watch_later VALUES (?1, ?2)", [video_id, title])?;
        }
        Ok(())
    }

    /// `(video_id, title)`, newest first.
    pub fn watch_later(&self) -> Result<Vec<(String, String)>> {
        let mut statement = self
            .0
            .prepare("SELECT video_id, title FROM watch_later ORDER BY rowid DESC")?;
        statement.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?.collect()
    }

    /// REPLACE gives a repeated query a new rowid, which moves it to the top.
    pub fn add_search(&self, query: &str) -> Result<()> {
        self.0.execute("INSERT OR REPLACE INTO search_history VALUES (?1)", [query])?;
        Ok(())
    }

    pub fn searches(&self, limit: u32) -> Result<Vec<String>> {
        let mut statement = self
            .0
            .prepare("SELECT query FROM search_history ORDER BY rowid DESC LIMIT ?1")?;
        statement.query_map([limit], |row| row.get(0))?.collect()
    }

    pub fn clear_searches(&self) -> Result<()> {
        self.0.execute("DELETE FROM search_history", [])?;
        Ok(())
    }

    /// Where the video was left, or 0.
    pub fn position(&self, video_id: &str) -> Result<i64> {
        self.0.query_row(
            "SELECT IFNULL((SELECT position_ms FROM history WHERE video_id = ?1), 0)",
            [video_id],
            |row| row.get(0),
        )
    }

    pub fn clear_history(&self) -> Result<()> {
        self.0.execute("DELETE FROM history", [])?;
        Ok(())
    }

    pub fn subscribe(&self, channel_id: &str, name: &str) -> Result<()> {
        self.0.execute(
            "INSERT INTO subscription (channel_id, name) VALUES (?1, ?2)
             ON CONFLICT(channel_id) DO UPDATE SET name = ?2",
            params![channel_id, name],
        )?;
        Ok(())
    }

    /// `(channel_id, name)`, sorted by name.
    pub fn subscriptions(&self) -> Result<Vec<(String, String)>> {
        let mut statement = self
            .0
            .prepare("SELECT channel_id, name FROM subscription ORDER BY name")?;
        statement.query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?.collect()
    }

    pub fn unsubscribe(&self, channel_id: &str) -> Result<()> {
        self.0.execute("DELETE FROM subscription WHERE channel_id = ?1", [channel_id])?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn memory() -> Storage {
        Storage::open(Path::new(":memory:")).unwrap()
    }

    #[test]
    fn saving_again_updates_the_position() {
        let storage = memory();
        storage.save_position("a", "A", 1).unwrap();
        storage.save_position("a", "A", 9).unwrap();

        let history = storage.history(10).unwrap();
        assert_eq!(history.len(), 1);
        assert_eq!(history[0].position_ms, 9);
        storage.clear_history().unwrap();
        assert!(storage.history(10).unwrap().is_empty());
    }

    #[test]
    fn repeated_search_moves_to_the_top() {
        let storage = memory();
        for query in ["a", "b", "a"] {
            storage.add_search(query).unwrap();
        }
        assert_eq!(storage.searches(10).unwrap(), ["a", "b"]);
        storage.clear_searches().unwrap();
        assert!(storage.searches(10).unwrap().is_empty());
    }

    #[test]
    fn watch_later_toggles() {
        let storage = memory();
        storage.toggle_watch_later("a", "A").unwrap();
        assert_eq!(storage.watch_later().unwrap().len(), 1);
        storage.toggle_watch_later("a", "A").unwrap();
        assert!(storage.watch_later().unwrap().is_empty());
    }

    #[test]
    fn subscriptions_survive_reopening() {
        let path = std::env::temp_dir().join(format!("tube-db-{}", std::process::id()));
        let _ = std::fs::remove_file(&path);
        Storage::open(&path).unwrap().subscribe("UC1", "Kênh").unwrap();

        let storage = Storage::open(&path).unwrap();
        assert_eq!(storage.subscriptions().unwrap(), [("UC1".into(), "Kênh".into())]);
        storage.unsubscribe("UC1").unwrap();
        assert!(storage.subscriptions().unwrap().is_empty());
        std::fs::remove_file(path).unwrap();
    }
}
