use crate::ao3::models::UserSession;
use crate::reader::pace::ReadingSpeed;
use crate::reader::theme::{ReaderThemeType, Rgb, ThemePalette};
use crate::reader::typography::TypographySettings;
use directories::ProjectDirs;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;

fn default_true() -> bool {
    true
}

fn one() -> f32 {
    1.0
}

fn default_light() -> ReaderThemeType {
    ReaderThemeType::Linen
}

fn default_dark() -> ReaderThemeType {
    ReaderThemeType::Dark
}

fn default_custom_bg() -> u32 {
    0xFAF4E6
}

fn default_custom_text() -> u32 {
    0x282420
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct PairedPeer {
    pub device_id: String,
    pub device_name: String,
    pub last_addr: String,
    pub pair_secret_b64: String,
    pub last_synced: Option<chrono::DateTime<chrono::Utc>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct SyncConfig {
    pub device_id: String,
    pub device_name: String,
    pub include_settings: bool,
    pub include_books_lan: bool,
    pub lan_auto_sync: bool,
    pub paired_peers: Vec<PairedPeer>,
    pub webdav_url: String,
    pub webdav_user: String,
    pub webdav_pass: String,
    pub webdav_auto_sync: bool,
    pub last_synced: Option<chrono::DateTime<chrono::Utc>>,
    pub last_sync_summary: String,
}

impl Default for SyncConfig {
    fn default() -> Self {
        Self {
            device_id: String::new(),
            device_name: "My Device".into(),
            include_settings: true,
            include_books_lan: true,
            lan_auto_sync: true,
            paired_peers: Vec::new(),
            webdav_url: String::new(),
            webdav_user: String::new(),
            webdav_pass: String::new(),
            webdav_auto_sync: false,
            last_synced: None,
            last_sync_summary: String::new(),
        }
    }
}

impl SyncConfig {
    pub fn upsert_paired_peer(
        &mut self,
        device_id: &str,
        device_name: &str,
        last_addr: &str,
        pair_secret_b64: &str,
        last_synced: Option<chrono::DateTime<chrono::Utc>>,
    ) {
        if device_id.trim().is_empty() || pair_secret_b64.trim().is_empty() {
            return;
        }
        if let Some(p) = self.paired_peers.iter_mut().find(|p| p.device_id == device_id) {
            if !device_name.trim().is_empty() {
                p.device_name = device_name.trim().to_string();
            }
            if !last_addr.trim().is_empty() {
                p.last_addr = last_addr.trim().to_string();
            }
            p.pair_secret_b64 = pair_secret_b64.to_string();
            if last_synced.is_some() {
                p.last_synced = last_synced;
            }
        } else {
            self.paired_peers.push(PairedPeer {
                device_id: device_id.to_string(),
                device_name: device_name.trim().to_string(),
                last_addr: last_addr.trim().to_string(),
                pair_secret_b64: pair_secret_b64.to_string(),
                last_synced,
            });
        }
    }

    pub fn remove_paired_peer(&mut self, device_id: &str) -> bool {
        let before = self.paired_peers.len();
        self.paired_peers.retain(|p| p.device_id != device_id);
        self.paired_peers.len() != before
    }

    pub fn find_paired_peer(&self, device_id: &str) -> Option<&PairedPeer> {
        self.paired_peers.iter().find(|p| p.device_id == device_id)
    }
}

fn rgb(c: u32) -> Rgb {
    Rgb((c >> 16) as u8, (c >> 8) as u8, c as u8)
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct MutedFilters {
    pub tags: Vec<String>,
    pub authors: Vec<String>,
    pub works: Vec<String>,
    pub updated_at: Option<chrono::DateTime<chrono::Utc>>,
}

impl MutedFilters {
    pub fn is_empty(&self) -> bool {
        self.tags.is_empty() && self.authors.is_empty() && self.works.is_empty()
    }

    pub fn add(&mut self, kind: &str, value: &str) -> bool {
        let v = value.trim();
        if v.is_empty() {
            return false;
        }
        let target = match kind {
            "author" => &mut self.authors,
            "work" => &mut self.works,
            _ => &mut self.tags,
        };
        if target.iter().any(|x| x.eq_ignore_ascii_case(v)) {
            return false;
        }
        target.push(v.to_string());
        self.updated_at = Some(chrono::Utc::now());
        true
    }

    pub fn remove(&mut self, kind: &str, value: &str) -> bool {
        let v = value.trim();
        let target = match kind {
            "author" => &mut self.authors,
            "work" => &mut self.works,
            _ => &mut self.tags,
        };
        let before = target.len();
        target.retain(|x| !x.eq_ignore_ascii_case(v));
        if target.len() != before {
            self.updated_at = Some(chrono::Utc::now());
            true
        } else {
            false
        }
    }

    /// Returns a human-readable mute reason if `meta` matches any muted work, author, or tag.
    pub fn match_reason(&self, meta: &crate::ao3::models::WorkMeta) -> Option<String> {
        if self.works.iter().any(|w| w.trim() == meta.id) {
            return Some("Hidden work".to_string());
        }
        for muted_author in &self.authors {
            let needle = muted_author.trim();
            if !needle.is_empty() && meta.authors.iter().any(|a| a.eq_ignore_ascii_case(needle)) {
                return Some(format!("Muted author: {needle}"));
            }
        }
        for muted_tag in &self.tags {
            let needle = muted_tag.trim();
            if needle.is_empty() {
                continue;
            }
            let hit = meta
                .fandoms
                .iter()
                .chain(meta.relationships.iter())
                .chain(meta.characters.iter())
                .chain(meta.warnings.iter())
                .chain(meta.freeform_tags.iter())
                .any(|t| t.eq_ignore_ascii_case(needle));
            if hit {
                return Some(format!("Muted tag: {needle}"));
            }
        }
        None
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct SavedSearch {
    pub id: String,
    pub name: String,
    pub query: crate::ao3::search::SearchQuery,
    pub created_at: chrono::DateTime<chrono::Utc>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppConfig {
    pub theme: ReaderThemeType,
    pub typography: TypographySettings,
    pub session: UserSession,
    /// Reading speed set by hand; used when `auto_reading_speed` is off or nothing is measured yet.
    pub words_per_minute: u32,
    /// Work out the reading speed from the user's own reading.
    #[serde(default = "default_true")]
    pub auto_reading_speed: bool,
    /// Reading measured so far, for the automatic speed.
    #[serde(default)]
    pub reading_speed: ReadingSpeed,
    pub auto_save_progress: bool,
    pub auto_next_chapter: bool,
    pub confirm_adult_content: bool,
    pub custom_download_dir: Option<PathBuf>,
    #[serde(default = "default_true")]
    pub check_updates_on_startup: bool,
    /// Page-turn and interface animations.
    #[serde(default = "default_true")]
    pub animations: bool,
    /// Interface size: 1.0 is the system's own size. Only ever changed by the user.
    #[serde(default = "one")]
    pub ui_scale: f32,
    /// Follow the system's light or dark mode (and its high-contrast setting).
    #[serde(default)]
    pub follow_system: bool,
    /// Themes used for the system's light and dark modes when following it.
    #[serde(default = "default_light")]
    pub light_theme: ReaderThemeType,
    #[serde(default = "default_dark")]
    pub dark_theme: ReaderThemeType,
    /// Page and text colours of the "Your colours" theme (0xRRGGBB).
    #[serde(default = "default_custom_bg")]
    pub custom_bg: u32,
    #[serde(default = "default_custom_text")]
    pub custom_text: u32,
    /// Android: bigger buttons with more room between them (48 dp touch targets).
    #[serde(default)]
    pub larger_targets: bool,
    /// Read-aloud speed: 1.0 is the voice's normal pace.
    #[serde(default = "one")]
    pub speech_rate: f32,
    /// Catalogs the reader added (Project Gutenberg is always there).
    #[serde(default)]
    pub catalogs: Vec<crate::sources::Catalog>,
    /// Sign-ins to the story forums (SpaceBattles, Sufficient Velocity): the forum's own
    /// "remember me" cookies, never a password.
    #[serde(default)]
    pub forum_accounts: Vec<crate::sources::accounts::ForumAccount>,
    /// Windows: where the window was last (left, top, right, bottom in screen pixels) and whether
    /// it was maximised.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub window: Option<([i32; 4], bool)>,
    /// Cross-device sync preferences and WebDAV settings.
    #[serde(default)]
    pub sync: SyncConfig,
    /// Global muted tags, authors, and work IDs.
    #[serde(default)]
    pub muted: MutedFilters,
    /// Saved AO3 search presets (usable from Search and Following).
    #[serde(default)]
    pub saved_searches: Vec<SavedSearch>,
    /// Tombstones for deleted saved searches so sync doesn't resurrect them.
    #[serde(default)]
    pub deleted_saved_searches: std::collections::HashMap<String, chrono::DateTime<chrono::Utc>>,
    /// Show kudos-to-hits percentage badge on AO3 blurbs.
    #[serde(default)]
    pub show_kudos_ratio: bool,
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            theme: ReaderThemeType::Linen,
            typography: TypographySettings::default(),
            session: UserSession::default(),
            words_per_minute: 230,
            auto_reading_speed: true,
            reading_speed: ReadingSpeed::default(),
            auto_save_progress: true,
            auto_next_chapter: true,
            confirm_adult_content: true,
            custom_download_dir: None,
            check_updates_on_startup: true,
            animations: true,
            ui_scale: 1.0,
            // New installs match the system (settings saved before this keep their own theme).
            follow_system: true,
            light_theme: default_light(),
            dark_theme: default_dark(),
            custom_bg: default_custom_bg(),
            custom_text: default_custom_text(),
            larger_targets: false,
            speech_rate: 1.0,
            catalogs: Vec::new(),
            forum_accounts: Vec::new(),
            window: None,
            sync: SyncConfig::default(),
            muted: MutedFilters::default(),
            saved_searches: Vec::new(),
            deleted_saved_searches: std::collections::HashMap::new(),
            show_kudos_ratio: false,
        }
    }
}

impl AppConfig {
    /// Colours of the current theme ("Your colours" comes from `custom_bg` and `custom_text`).
    pub fn palette(&self) -> ThemePalette {
        match self.theme {
            ReaderThemeType::Custom => ThemePalette::custom(rgb(self.custom_bg), rgb(self.custom_text)),
            t => t.palette(),
        }
    }

    /// Palette of any theme, with "Your colours" taken from these settings.
    pub fn palette_of(&self, t: ReaderThemeType) -> ThemePalette {
        match t {
            ReaderThemeType::Custom => ThemePalette::custom(rgb(self.custom_bg), rgb(self.custom_text)),
            t => t.palette(),
        }
    }

    /// The theme to use given the system's dark mode and high-contrast setting, when following
    /// the system; otherwise the chosen theme.
    pub fn system_theme(&self, dark: bool, high_contrast: bool) -> ReaderThemeType {
        if !self.follow_system {
            self.theme
        } else if high_contrast {
            ReaderThemeType::HighContrast
        } else if dark {
            self.dark_theme
        } else {
            self.light_theme
        }
    }

    /// The reading speed used for "time left": measured when allowed and known, else the
    /// one set by hand.
    pub fn wpm(&self) -> u32 {
        match self.reading_speed.wpm() {
            Some(w) if self.auto_reading_speed => w,
            _ => self.words_per_minute,
        }
    }

    pub fn get_app_dir() -> PathBuf {
        // A separate data folder (portable installs, demos, testing) without touching the real one.
        if let Some(dir) = std::env::var_os("AO3READER_DATA_DIR").filter(|d| !d.is_empty()) {
            let path = PathBuf::from(dir);
            let _ = fs::create_dir_all(&path);
            return path;
        }
        if let Some(dirs) = ProjectDirs::from("org", "ao3reader", "ao3reader") {
            let path = dirs.data_dir().to_path_buf();
            let _ = fs::create_dir_all(&path);
            path
        } else {
            let path = PathBuf::from("./ao3reader_data");
            let _ = fs::create_dir_all(&path);
            path
        }
    }

    pub fn config_path() -> PathBuf {
        Self::get_app_dir().join("config.json")
    }

    pub fn load() -> Self {
        // A settings file that can't be read is set aside (not overwritten) before the defaults
        // are saved in its place.
        if let Some(config) = crate::storage::safe::load_json(&Self::config_path(), true) {
            return config;
        }
        let default = Self::default();
        let _ = default.save();
        default
    }

    pub fn save(&self) -> Result<(), String> {
        let path = Self::config_path();
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let json = serde_json::to_string_pretty(self).map_err(|e| e.to_string())?;
        crate::storage::safe::write_atomic(&path, json.as_bytes()).map_err(|e| e.to_string())
    }
}
