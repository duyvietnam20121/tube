//! Export and import of everything the user saved. Login data is never included.

use rusqlite::{Result, params};
use serde::{Deserialize, Serialize};

use crate::Storage;

#[derive(Serialize, Deserialize)]
struct Backup {
    version: u32,
    history: Vec<(String, String, i64, i64)>,
    watch_later: Vec<(String, String)>,
    subscriptions: Vec<(String, String)>,
}

impl Storage {
    pub fn export(&self) -> Result<String> {
        let mut statement =
            self.0.prepare("SELECT video_id, title, position_ms, watched_at FROM history")?;
        let history = statement
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))?
            .collect::<Result<_>>()?;
        let backup = Backup {
            version: 1,
            history,
            watch_later: self.watch_later()?,
            subscriptions: self.subscriptions()?,
        };
        serde_json::to_string(&backup)
            .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))
    }

    /// Merges a backup into the current data, all or nothing.
    pub fn import(&self, json: &str) -> std::result::Result<(), String> {
        let backup: Backup = serde_json::from_str(json).map_err(|e| e.to_string())?;
        if backup.version != 1 {
            return Err(format!("không hỗ trợ bản sao lưu phiên bản {}", backup.version));
        }
        self.merge(backup).map_err(|e| e.to_string())
    }

    fn merge(&self, backup: Backup) -> Result<()> {
        let transaction = self.0.unchecked_transaction()?;
        for (id, title, position, watched_at) in backup.history {
            transaction.execute(
                "INSERT OR REPLACE INTO history VALUES (?1, ?2, ?3, ?4)",
                params![id, title, position, watched_at],
            )?;
        }
        // Reversed, so the newest saved video stays newest.
        for (id, title) in backup.watch_later.iter().rev() {
            transaction.execute("INSERT OR IGNORE INTO watch_later VALUES (?1, ?2)", [id, title])?;
        }
        for (id, name) in backup.subscriptions {
            self.subscribe(&id, &name)?;
        }
        transaction.commit()
    }
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    use crate::Storage;

    #[test]
    fn round_trips_into_an_empty_database() {
        let open = || Storage::open(Path::new(":memory:")).unwrap();
        let source = open();
        source.save_position("a", "A", 7).unwrap();
        source.subscribe("UC1", "N").unwrap();

        let target = open();
        target.import(&source.export().unwrap()).unwrap();
        assert_eq!(target.position("a").unwrap(), 7);
        assert_eq!(target.subscriptions().unwrap().len(), 1);
        assert!(target.import("{}").is_err());
    }
}
