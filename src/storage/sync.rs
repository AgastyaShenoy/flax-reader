//! Zero-account cross-device sync: deterministic two-way merge for library entries,
//! reading progress, bookmarks, highlights, collections, followed feeds, reading speed,
//! and appearance/reading settings. Supports three transports:
//! 1. Local Wi-Fi (built-in HTTP/1.1 LAN host + client with 6-digit PIN)
//! 2. WebDAV cloud folder (`flax-sync.json.gz` over HTTPS/HTTP with Basic auth)
//! 3. Sync file export/import (`.flaxsync` gzipped JSON)

use crate::ao3::models::{Bookmark, Highlight, LibraryEntry, ReadingProgress, ShelfStatus, Work, WorkMeta};
use crate::ao3::search::Feed;
use crate::reader::pace::ReadingSpeed;
use crate::reader::theme::ReaderThemeType;
use crate::reader::typography::TypographySettings;
use crate::storage::config::{AppConfig, MutedFilters, PairedPeer, SavedSearch};
use crate::storage::export::base64;
use crate::storage::follows::FollowStore;
use crate::storage::library::{Collection, LibraryManager};
use chrono::{DateTime, Utc};
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, CHACHA20_POLY1305};
use ring::agreement::{agree_ephemeral, EphemeralPrivateKey, UnparsedPublicKey, X25519};
use ring::hkdf::{KeyType, Salt, HKDF_SHA256};
use ring::hmac::{sign as hmac_sign, verify as hmac_verify, Key as HmacKey, HMAC_SHA256};
use ring::rand::{SecureRandom, SystemRandom};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use ureq::Agent;

const PAYLOAD_VERSION: u32 = 1;
const MAX_SYNC_BYTES: usize = 32 * 1024 * 1024;
const MAX_BOOK_BYTES: usize = 128 * 1024 * 1024;
const MAX_HEADER_BYTES: usize = 16 * 1024;
const MAX_HEADERS: usize = 32;
const DEFAULT_LAN_PORT: u16 = 47391;
pub const DISCOVERY_PORT: u16 = 47392;
const LAN_TTL_SECS: u64 = 600;
const PAIR_TTL_SECS: u64 = 60;
const MAX_PIN_FAILURES_PER_IP: u32 = 5;
const MAX_PIN_FAILURES_GLOBAL: u32 = 15;
const MAX_CONCURRENT_CONNS: usize = 8;
const AUTH_WINDOW_SECS: i64 = 120;

/// Synced library metadata & reading state for one work (never sends `local_file_exists`).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncEntry {
    pub meta: WorkMeta,
    pub shelf: ShelfStatus,
    pub is_favorite: bool,
    pub progress: ReadingProgress,
    #[serde(default)]
    pub bookmarks: Vec<Bookmark>,
    #[serde(default)]
    pub highlights: Vec<Highlight>,
    pub downloaded_at: DateTime<Utc>,
    #[serde(default)]
    pub personal_notes: String,
}

/// Appearance & reading preferences safe to share across devices (never cookies or passwords).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncSettings {
    pub theme: ReaderThemeType,
    pub follow_system: bool,
    pub light_theme: ReaderThemeType,
    pub dark_theme: ReaderThemeType,
    pub custom_bg: u32,
    pub custom_text: u32,
    pub typography: TypographySettings,
    pub words_per_minute: u32,
    pub auto_reading_speed: bool,
    pub animations: bool,
    pub larger_targets: bool,
    pub speech_rate: f32,
    #[serde(default)]
    pub show_kudos_ratio: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct SyncPayload {
    pub version: u32,
    pub device_id: String,
    pub device_name: String,
    pub exported_at: DateTime<Utc>,
    #[serde(default)]
    pub entries: HashMap<String, SyncEntry>,
    #[serde(default)]
    pub deleted_works: HashMap<String, DateTime<Utc>>,
    #[serde(default)]
    pub collections: Vec<Collection>,
    #[serde(default)]
    pub follows: Vec<Feed>,
    #[serde(default)]
    pub reading_speed: ReadingSpeed,
    #[serde(default)]
    pub settings: Option<SyncSettings>,
    #[serde(default)]
    pub muted: Option<MutedFilters>,
    #[serde(default)]
    pub saved_searches: Vec<SavedSearch>,
    #[serde(default)]
    pub deleted_saved_searches: HashMap<String, DateTime<Utc>>,
    #[serde(default)]
    pub kudosed_works: HashMap<String, DateTime<Utc>>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct SyncReport {
    pub works_added: usize,
    pub works_updated: usize,
    pub works_deleted: usize,
    pub bookmarks_added: usize,
    pub highlights_added: usize,
    pub collections_merged: usize,
    pub follows_added: usize,
    pub books_copied: usize,
    pub settings_applied: bool,
    pub summary: String,
}

impl SyncReport {
    pub fn refresh_summary(&mut self) {
        let mut parts = Vec::new();
        if self.works_added > 0 {
            parts.push(format!("{} new", self.works_added));
        }
        if self.works_updated > 0 {
            parts.push(format!("{} updated", self.works_updated));
        }
        if self.works_deleted > 0 {
            parts.push(format!("{} removed", self.works_deleted));
        }
        if self.bookmarks_added > 0 {
            parts.push(format!("{} bookmarks", self.bookmarks_added));
        }
        if self.highlights_added > 0 {
            parts.push(format!("{} highlights", self.highlights_added));
        }
        if self.collections_merged > 0 {
            parts.push(format!("{} collections", self.collections_merged));
        }
        if self.follows_added > 0 {
            parts.push(format!("{} follows", self.follows_added));
        }
        if self.books_copied > 0 {
            parts.push(format!("{} books copied", self.books_copied));
        }
        if self.settings_applied {
            parts.push("settings synced".to_string());
        }
        self.summary = if parts.is_empty() {
            "Everything is already up to date".to_string()
        } else {
            parts.join(" · ")
        };
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BookBundle {
    pub work: Work,
    /// Resource files (`name`, base64-encoded bytes), e.g., EPUB images or `book.pdf`.
    #[serde(default)]
    pub resources: Vec<(String, String)>,
}

/// Ensures `config.sync.device_id` is populated with a stable random hex identifier.
pub fn ensure_device_id(config: &mut AppConfig) -> String {
    if config.sync.device_id.trim().is_empty() {
        let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |d| d.as_nanos());
        let stack_addr = (&config as *const _ as usize) as u128;
        let pid = std::process::id() as u128;
        let mix = nanos ^ (stack_addr.rotate_left(19)) ^ (pid.rotate_left(41));
        config.sync.device_id = format!("{:016x}", mix as u64);
        let _ = config.save();
    }
    config.sync.device_id.clone()
}

/// Builds a sync snapshot from local config, library, and follows.
pub fn build_payload(config: &AppConfig, library: &LibraryManager, follows: &FollowStore, include_settings: bool) -> SyncPayload {
    let entries = library
        .entries()
        .iter()
        .map(|(id, e)| {
            (
                id.clone(),
                SyncEntry {
                    meta: e.meta.clone(),
                    shelf: e.shelf,
                    is_favorite: e.is_favorite,
                    progress: e.progress.clone(),
                    bookmarks: e.bookmarks.clone(),
                    highlights: e.highlights.clone(),
                    downloaded_at: e.downloaded_at,
                    personal_notes: e.personal_notes.clone(),
                },
            )
        })
        .collect();

    let settings = include_settings.then(|| {
        let mut typo = config.typography.clone();
        // File paths are device-local; keep font_family/custom_font_name only.
        typo.custom_font_path = None;
        SyncSettings {
            theme: config.theme,
            follow_system: config.follow_system,
            light_theme: config.light_theme,
            dark_theme: config.dark_theme,
            custom_bg: config.custom_bg,
            custom_text: config.custom_text,
            typography: typo,
            words_per_minute: config.words_per_minute,
            auto_reading_speed: config.auto_reading_speed,
            animations: config.animations,
            larger_targets: config.larger_targets,
            speech_rate: config.speech_rate,
            show_kudos_ratio: config.show_kudos_ratio,
        }
    });

    SyncPayload {
        version: PAYLOAD_VERSION,
        device_id: config.sync.device_id.clone(),
        device_name: config.sync.device_name.clone(),
        exported_at: Utc::now(),
        entries,
        deleted_works: library.data().deleted_works.clone(),
        collections: library.collections().to_vec(),
        follows: follows.list().iter().map(|f| f.feed.clone()).collect(),
        reading_speed: config.reading_speed,
        settings,
        muted: Some(config.muted.clone()),
        saved_searches: config.saved_searches.clone(),
        deleted_saved_searches: config.deleted_saved_searches.clone(),
        kudosed_works: library.data().kudosed_works.clone(),
    }
}

fn entry_activity(progress: &ReadingProgress, downloaded_at: DateTime<Utc>) -> DateTime<Utc> {
    progress.last_read.max(downloaded_at)
}

fn progress_newer(incoming: &ReadingProgress, local: &ReadingProgress) -> bool {
    if incoming.last_read != local.last_read {
        return incoming.last_read > local.last_read;
    }
    if incoming.completed != local.completed {
        return incoming.completed;
    }
    incoming.percentage > local.percentage + 0.01
}

/// Deterministically merges `incoming` into local state and persists library, follows, and config.
pub fn merge_payload(
    incoming: &SyncPayload,
    config: &mut AppConfig,
    library: &mut LibraryManager,
    follows: &mut FollowStore,
    apply_settings: bool,
) -> Result<SyncReport, String> {
    ensure_device_id(config);
    if incoming.version > PAYLOAD_VERSION {
        return Err(format!("This sync file uses a newer format (v{}). Please update Flax Reader first.", incoming.version));
    }
    let mut report = SyncReport::default();

    // 1. Merge deletion tombstones & remove locally superseded works.
    for (id, &rem_del) in &incoming.deleted_works {
        let replace_tomb = library.data().deleted_works.get(id).is_none_or(|&loc_del| rem_del > loc_del);
        if replace_tomb {
            library.data_mut().deleted_works.insert(id.clone(), rem_del);
        }
        let should_delete = library
            .get_entry(id)
            .is_some_and(|e| rem_del > entry_activity(&e.progress, e.downloaded_at));
        if should_delete {
            library.delete_work(id);
            // Keep the incoming tombstone timestamp rather than bumping it unnecessarily.
            library.data_mut().deleted_works.insert(id.clone(), rem_del);
            report.works_deleted += 1;
        }
    }

    // 2. Merge library entries (progress, shelf, bookmarks, highlights, metadata).
    for (id, inc) in &incoming.entries {
        let inc_act = entry_activity(&inc.progress, inc.downloaded_at);
        if library.data().deleted_works.get(id).is_some_and(|&del_at| del_at >= inc_act) {
            continue;
        }
        library.data_mut().deleted_works.remove(id);

        if let Some(loc) = library.data_mut().entries.get_mut(id) {
            let mut changed = false;
            let inc_prog_wins = progress_newer(&inc.progress, &loc.progress);
            let inc_strictly_newer = inc.progress.last_read > loc.progress.last_read;
            if inc_prog_wins {
                loc.progress = inc.progress.clone();
                if inc_strictly_newer {
                    loc.shelf = inc.shelf;
                    loc.is_favorite = inc.is_favorite;
                    loc.personal_notes = inc.personal_notes.clone();
                } else {
                    if loc.shelf != inc.shelf {
                        loc.shelf = inc.shelf;
                    }
                    if inc.is_favorite && !loc.is_favorite {
                        loc.is_favorite = true;
                    }
                    if !inc.personal_notes.trim().is_empty() && loc.personal_notes != inc.personal_notes {
                        loc.personal_notes = inc.personal_notes.clone();
                    }
                }
                changed = true;
            } else if inc.is_favorite && !loc.is_favorite {
                loc.is_favorite = true;
                changed = true;
            } else if loc.personal_notes.trim().is_empty() && !inc.personal_notes.trim().is_empty() {
                loc.personal_notes = inc.personal_notes.clone();
                changed = true;
            }

            // Update work metadata if incoming has newer chapter counts or fills missing details.
            if inc.meta.stats.chapters_published > loc.meta.stats.chapters_published {
                let was = loc.meta.stats.chapters_published;
                loc.meta = inc.meta.clone();
                if was > 0 && inc.meta.stats.chapters_published > was && loc.progress.completed && !inc.progress.completed {
                    loc.progress.completed = false;
                    if loc.shelf == ShelfStatus::Completed {
                        loc.shelf = ShelfStatus::Reading;
                    }
                }
                changed = true;
            } else if loc.meta.summary_text.is_empty() && !inc.meta.summary_text.is_empty() {
                loc.meta.summary_text = inc.meta.summary_text.clone();
                changed = true;
            }

            // Union bookmarks by ID.
            for bm in &inc.bookmarks {
                if !loc.bookmarks.iter().any(|b| b.id == bm.id) {
                    loc.bookmarks.push(bm.clone());
                    report.bookmarks_added += 1;
                }
            }
            loc.bookmarks.sort_by_key(|b| (b.chapter_index, b.paragraph_index));

            // Union highlights by ID (keep richer note on collision).
            for hl in &inc.highlights {
                match loc.highlights.iter_mut().find(|h| h.id == hl.id) {
                    Some(existing) => {
                        if existing.note.is_empty() && !hl.note.is_empty() {
                            existing.note = hl.note.clone();
                            changed = true;
                        }
                    }
                    None => {
                        loc.highlights.push(hl.clone());
                        report.highlights_added += 1;
                    }
                }
            }
            loc.highlights.sort_by_key(|h| (h.chapter, h.start));

            if changed {
                report.works_updated += 1;
            }
        } else {
            let mut new_entry = LibraryEntry {
                meta: inc.meta.clone(),
                shelf: inc.shelf,
                is_favorite: inc.is_favorite,
                progress: inc.progress.clone(),
                bookmarks: inc.bookmarks.clone(),
                highlights: inc.highlights.clone(),
                downloaded_at: inc.downloaded_at,
                // File bytes live on the peer device; AO3/forum works auto-fetch on open,
                // and local EPUB/PDFs can be transferred over LAN sync.
                local_file_exists: false,
                personal_notes: inc.personal_notes.clone(),
            };
            new_entry.bookmarks.sort_by_key(|b| (b.chapter_index, b.paragraph_index));
            new_entry.highlights.sort_by_key(|h| (h.chapter, h.start));
            report.bookmarks_added += new_entry.bookmarks.len();
            report.highlights_added += new_entry.highlights.len();
            library.data_mut().entries.insert(id.clone(), new_entry);
            library.touch_history(id);
            report.works_added += 1;
        }
    }

    // 3. Merge collections by case-insensitive name.
    for inc_col in &incoming.collections {
        let valid_works: Vec<String> = inc_col
            .works
            .iter()
            .filter(|wid| library.get_entry(wid).is_some())
            .cloned()
            .collect();
        if let Some(cid) = library.create_collection(&inc_col.name) {
            if let Some(col) = library.data_mut().collections.iter_mut().find(|c| c.id == cid) {
                let mut added_any = false;
                for wid in valid_works {
                    if !col.works.contains(&wid) {
                        col.works.push(wid);
                        added_any = true;
                    }
                }
                if added_any {
                    report.collections_merged += 1;
                }
            }
        }
    }

    // 4. Merge followed feeds.
    for feed in &incoming.follows {
        if follows.add_if_missing(feed.clone()) {
            report.follows_added += 1;
        }
    }

    // 5. Merge measured reading speed.
    if (config.reading_speed.secs <= 0.0 && incoming.reading_speed.secs > 0.0)
        || (incoming.reading_speed.secs >= 180.0 && incoming.reading_speed.secs > config.reading_speed.secs * 1.5)
    {
        config.reading_speed = incoming.reading_speed;
    }

    // 6. Optionally apply appearance & reading preferences.
    if apply_settings {
        if let Some(s) = &incoming.settings {
            let local_font_path = config.typography.custom_font_path.clone();
            let local_font_name = config.typography.custom_font_name.clone();
            config.theme = s.theme;
            config.follow_system = s.follow_system;
            config.light_theme = s.light_theme;
            config.dark_theme = s.dark_theme;
            config.custom_bg = s.custom_bg;
            config.custom_text = s.custom_text;
            config.typography = s.typography.clone();
            // Keep device-local font file path if the selected custom font matches one installed here.
            if config.typography.custom_font_name == local_font_name {
                if let Some(p) = local_font_path.filter(|p| p.exists()) {
                    config.typography.custom_font_path = Some(p);
                }
            }
            config.words_per_minute = s.words_per_minute;
            config.auto_reading_speed = s.auto_reading_speed;
            config.animations = s.animations;
            config.larger_targets = s.larger_targets;
            config.speech_rate = s.speech_rate;
            config.show_kudos_ratio = s.show_kudos_ratio;
            report.settings_applied = true;
        }
    }

    // 7. Merge kudosed works (union, latest timestamp wins).
    for (id, &ts) in &incoming.kudosed_works {
        let replace = library.data().kudosed_works.get(id).is_none_or(|&loc| ts > loc);
        if replace {
            library.data_mut().kudosed_works.insert(id.clone(), ts);
        }
    }

    // 8. Merge global muted filters (latest update wins, or union when timestamps tie/absent).
    if let Some(inc_muted) = &incoming.muted {
        let union_case_insensitive = |dst: &mut Vec<String>, src: &[String]| {
            for item in src {
                let v = item.trim();
                if !v.is_empty() && !dst.iter().any(|x| x.eq_ignore_ascii_case(v)) {
                    dst.push(v.to_string());
                }
            }
        };
        match (config.muted.updated_at, inc_muted.updated_at) {
            (Some(loc_t), Some(inc_t)) if inc_t > loc_t => {
                config.muted = inc_muted.clone();
            }
            (None, Some(_)) => {
                let mut merged = inc_muted.clone();
                union_case_insensitive(&mut merged.tags, &config.muted.tags);
                union_case_insensitive(&mut merged.authors, &config.muted.authors);
                union_case_insensitive(&mut merged.works, &config.muted.works);
                config.muted = merged;
            }
            (Some(loc_t), Some(inc_t)) if inc_t < loc_t => {}
            _ => {
                union_case_insensitive(&mut config.muted.tags, &inc_muted.tags);
                union_case_insensitive(&mut config.muted.authors, &inc_muted.authors);
                union_case_insensitive(&mut config.muted.works, &inc_muted.works);
            }
        }
    }

    // 9. Merge saved searches & tombstones.
    for (id, &rem_del) in &incoming.deleted_saved_searches {
        let replace = config.deleted_saved_searches.get(id).is_none_or(|&loc| rem_del > loc);
        if replace {
            config.deleted_saved_searches.insert(id.clone(), rem_del);
        }
        config.saved_searches.retain(|s| s.id != *id || s.created_at > rem_del);
    }
    for inc_s in &incoming.saved_searches {
        if config.deleted_saved_searches.get(&inc_s.id).is_some_and(|&del_at| del_at >= inc_s.created_at) {
            continue;
        }
        config.deleted_saved_searches.remove(&inc_s.id);
        match config.saved_searches.iter_mut().find(|s| s.id == inc_s.id) {
            Some(loc) => {
                if inc_s.created_at > loc.created_at {
                    *loc = inc_s.clone();
                }
            }
            None => config.saved_searches.push(inc_s.clone()),
        }
    }

    report.refresh_summary();
    config.sync.last_synced = Some(Utc::now());
    config.sync.last_sync_summary = report.summary.clone();
    library.save()?;
    follows.save()?;
    config.save()?;
    Ok(report)
}

/// Encodes `payload` as gzip-compressed JSON.
pub fn encode_gzip(payload: &SyncPayload) -> Result<Vec<u8>, String> {
    let json = serde_json::to_vec(payload).map_err(|e| format!("Couldn't encode sync data: {e}"))?;
    let mut enc = GzEncoder::new(Vec::new(), Compression::default());
    enc.write_all(&json).map_err(|e| format!("Couldn't compress sync data: {e}"))?;
    enc.finish().map_err(|e| format!("Couldn't finish sync data: {e}"))
}

/// Decodes either gzip-compressed or plain UTF-8 JSON sync payload.
pub fn decode_bytes(bytes: &[u8]) -> Result<SyncPayload, String> {
    if bytes.len() > MAX_SYNC_BYTES {
        return Err("Sync file is too large.".to_string());
    }
    let decoded = if bytes.len() >= 2 && bytes[0] == 0x1F && bytes[1] == 0x8B {
        let mut gz = GzDecoder::new(bytes);
        let mut out = Vec::new();
        gz.by_ref()
            .take((MAX_SYNC_BYTES + 1) as u64)
            .read_to_end(&mut out)
            .map_err(|e| format!("Couldn't read compressed sync file: {e}"))?;
        if out.len() > MAX_SYNC_BYTES {
            return Err("Decompressed sync file is too large.".to_string());
        }
        out
    } else {
        bytes.to_vec()
    };
    serde_json::from_slice(&decoded).map_err(|e| format!("Not a valid Flax sync file: {e}"))
}

// ---- Sideloaded book transfer helpers (for Local Wi-Fi sync) -----------------------------

fn is_safe_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 128 && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
}

fn is_safe_filename(name: &str) -> bool {
    !name.is_empty() && !name.contains("..") && !name.contains('/') && !name.contains('\\') && !name.contains('\0')
}

/// Non-AO3, non-forum works (EPUBs, PDFs, imported HTML/JSON, OPDS books) that exist locally.
pub fn local_book_ids(library: &LibraryManager) -> Vec<String> {
    library
        .entries()
        .iter()
        .filter(|(id, e)| e.local_file_exists && !e.meta.is_ao3() && crate::sources::forum::url_of_id(id).is_none())
        .map(|(id, _)| id.clone())
        .collect()
}

pub fn export_book_bundle(library: &LibraryManager, work_id: &str) -> Result<BookBundle, String> {
    if !is_safe_id(work_id) {
        return Err("Invalid work id.".to_string());
    }
    let mut work = library.load_work(work_id).ok_or_else(|| "Book file is not on disk.".to_string())?;
    for c in &mut work.chapters {
        c.raw_html = String::new();
    }
    let mut resources = Vec::new();
    let res_dir = library.resource_dir_pub(work_id);
    if res_dir.is_dir() {
        if let Ok(read_dir) = fs::read_dir(&res_dir) {
            for ent in read_dir.flatten() {
                let p = ent.path();
                if p.is_file() {
                    if let Some(name) = p.file_name().and_then(|s| s.to_str()).filter(|n| is_safe_filename(n)) {
                        if let Ok(bytes) = fs::read(&p) {
                            resources.push((name.to_string(), base64(&bytes)));
                        }
                    }
                }
            }
        }
    }
    Ok(BookBundle { work, resources })
}

pub fn import_book_bundle(library: &mut LibraryManager, mut bundle: BookBundle) -> Result<(), String> {
    if !is_safe_id(&bundle.work.meta.id) {
        return Err("Invalid book bundle id.".to_string());
    }
    let mut decoded_res = Vec::with_capacity(bundle.resources.len());
    for (name, b64) in &bundle.resources {
        if !is_safe_filename(name) {
            continue;
        }
        let bytes = base64_decode(b64).ok_or_else(|| format!("Invalid resource data for {name}"))?;
        decoded_res.push((name.clone(), bytes));
    }
    bundle.work.resources = decoded_res;
    // Preserve shelf/completed state if entry was already merged.
    let prev = library.get_entry(&bundle.work.meta.id).map(|e| (e.shelf, e.progress.clone(), e.is_favorite));
    library.save_work(&bundle.work)?;
    if let Some((shelf, progress, fav)) = prev {
        if let Some(e) = library.data_mut().entries.get_mut(&bundle.work.meta.id) {
            e.shelf = shelf;
            e.progress = progress;
            e.is_favorite = fav;
        }
        library.save()?;
    }
    Ok(())
}

fn base64_decode(s: &str) -> Option<Vec<u8>> {
    fn val(b: u8) -> Option<u8> {
        match b {
            b'A'..=b'Z' => Some(b - b'A'),
            b'a'..=b'z' => Some(b - b'a' + 26),
            b'0'..=b'9' => Some(b - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let bytes: Vec<u8> = s.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    if bytes.len() % 4 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 4 * 3);
    for chunk in bytes.chunks_exact(4) {
        let a = val(chunk[0])?;
        let b = val(chunk[1])?;
        out.push((a << 2) | (b >> 4));
        if chunk[2] != b'=' {
            let c = val(chunk[2])?;
            out.push((b << 4) | (c >> 2));
            if chunk[3] != b'=' {
                let d = val(chunk[3])?;
                out.push((c << 6) | d);
            }
        }
    }
    Some(out)
}

// ---- WebDAV Cloud Sync -------------------------------------------------------------------

fn webdav_agent() -> Agent {
    Agent::config_builder()
        .user_agent(crate::sources::user_agent())
        .max_redirects(5)
        .http_status_as_error(false)
        .timeout_connect(Some(Duration::from_secs(15)))
        .timeout_recv_response(Some(Duration::from_secs(45)))
        .build()
        .into()
}

fn basic_auth(user: &str, pass: &str) -> Option<String> {
    if user.is_empty() && pass.is_empty() {
        None
    } else {
        Some(format!("Basic {}", base64(format!("{user}:{pass}").as_bytes())))
    }
}

fn is_private_or_local_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    if h == "localhost" || h.ends_with(".local") {
        return true;
    }
    if let Ok(ip) = h.parse::<IpAddr>() {
        return match ip {
            IpAddr::V4(v4) => v4.is_loopback() || v4.is_private() || v4.is_link_local(),
            IpAddr::V6(v6) => {
                v6.is_loopback()
                    || (v6.segments()[0] & 0xfe00) == 0xfc00
                    || (v6.segments()[0] & 0xffc0) == 0xfe80
            }
        };
    }
    false
}

fn validate_webdav_url(url: &str, has_creds: bool) -> Result<String, String> {
    let base = url.trim().trim_end_matches('/');
    if !(base.starts_with("https://") || base.starts_with("http://")) {
        return Err("WebDAV URL must start with https:// or http://".to_string());
    }
    if base.starts_with("http://") && has_creds {
        let host = base
            .trim_start_matches("http://")
            .split(['/', ':', '?'])
            .next()
            .unwrap_or("")
            .trim_matches(['[', ']']);
        if !is_private_or_local_host(host) {
            return Err("Refusing to send WebDAV password over plain http:// to a public host. Use https://.".to_string());
        }
    }
    Ok(base.to_string())
}

/// Fetches the remote `flax-sync.json.gz` from WebDAV (if present), leaving state lock free.
pub fn webdav_fetch(url: &str, user: &str, pass: &str) -> Result<Option<SyncPayload>, String> {
    let base = validate_webdav_url(url, !user.is_empty() || !pass.is_empty())?;
    let target = format!("{base}/flax-sync.json.gz");
    let agent = webdav_agent();
    let mut req = agent.get(&target);
    if let Some(auth) = basic_auth(user, pass) {
        req = req.header("Authorization", &auth);
    }
    let mut resp = req.call().map_err(|e| format!("Couldn't reach WebDAV server: {e}"))?;
    match resp.status().as_u16() {
        200..=299 => {
            let bytes = resp
                .body_mut()
                .with_config()
                .limit(MAX_SYNC_BYTES as u64)
                .read_to_vec()
                .map_err(|e| format!("Couldn't read WebDAV sync file: {e}"))?;
            Ok(Some(decode_bytes(&bytes)?))
        }
        404 => Ok(None),
        401 | 403 => Err("WebDAV rejected your username or password.".to_string()),
        s => Err(format!("WebDAV server returned HTTP {s} while reading sync file.")),
    }
}

/// Uploads the freshly merged `payload` to WebDAV as `flax-sync.json.gz` (creating folder via
/// `MKCOL` once if needed).
pub fn webdav_push(url: &str, user: &str, pass: &str, payload: &SyncPayload) -> Result<(), String> {
    let base = validate_webdav_url(url, !user.is_empty() || !pass.is_empty())?;
    let target = format!("{base}/flax-sync.json.gz");
    let gz = encode_gzip(payload)?;
    let agent = webdav_agent();

    let put_once = || -> Result<u16, String> {
        let mut req = agent.put(&target).header("Content-Type", "application/gzip");
        if let Some(auth) = basic_auth(user, pass) {
            req = req.header("Authorization", &auth);
        }
        let resp = req.send(&gz[..]).map_err(|e| format!("Couldn't upload to WebDAV: {e}"))?;
        Ok(resp.status().as_u16())
    };

    let mut status = put_once()?;
    if status == 404 || status == 409 {
        if let Ok(method) = ureq::http::Method::from_bytes(b"MKCOL") {
            let mut builder = ureq::http::Request::builder().method(method).uri(format!("{base}/"));
            if let Some(auth) = basic_auth(user, pass) {
                builder = builder.header("Authorization", auth);
            }
            if let Ok(req) = builder.body(()) {
                let _ = agent.run(req);
            }
        }
        status = put_once()?;
    }
    match status {
        200..=299 => Ok(()),
        401 | 403 => Err("WebDAV rejected your username or password.".to_string()),
        s => Err(format!("WebDAV server returned HTTP {s} while saving sync file.")),
    }
}

// ---- Crypto & Auth Helpers ----------------------------------------------------------------

struct Key32;
impl KeyType for Key32 {
    fn len(&self) -> usize {
        32
    }
}

fn random_bytes<const N: usize>() -> Result<[u8; N], String> {
    let rng = SystemRandom::new();
    let mut buf = [0u8; N];
    rng.fill(&mut buf).map_err(|_| "OS random generator unavailable.".to_string())?;
    Ok(buf)
}

fn generate_pin() -> String {
    let rng = SystemRandom::new();
    let mut buf = [0u8; 4];
    // Rejection sampling prevents modulo bias across 000000..=999999.
    loop {
        if rng.fill(&mut buf).is_err() {
            let fallback = SystemTime::now().duration_since(UNIX_EPOCH).map_or(123456, |d| d.subsec_nanos());
            return format!("{:06}", fallback % 1_000_000);
        }
        let n = u32::from_le_bytes(buf);
        if n < 4_294_000_000 {
            return format!("{:06}", n % 1_000_000);
        }
    }
}

pub fn decode_secret_b64(b64: &str) -> Result<[u8; 32], String> {
    let bytes = base64_decode(b64).ok_or_else(|| "Invalid pairing secret.".to_string())?;
    bytes.try_into().map_err(|_| "Invalid pairing secret length.".to_string())
}

fn aead_seal(key_bytes: &[u8; 32], aad: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, String> {
    let nonce_bytes = random_bytes::<12>()?;
    let unbound = UnboundKey::new(&CHACHA20_POLY1305, key_bytes).map_err(|_| "Cipher init failed.".to_string())?;
    let key = LessSafeKey::new(unbound);
    let mut buf = Vec::with_capacity(12 + plaintext.len() + CHACHA20_POLY1305.tag_len());
    buf.extend_from_slice(&nonce_bytes);
    buf.extend_from_slice(plaintext);
    let mut in_out = buf.split_off(12);
    key.seal_in_place_append_tag(Nonce::assume_unique_for_key(nonce_bytes), Aad::from(aad), &mut in_out)
        .map_err(|_| "Encryption failed.".to_string())?;
    buf.extend_from_slice(&in_out);
    Ok(buf)
}

fn aead_open(key_bytes: &[u8; 32], aad: &[u8], sealed: &[u8]) -> Result<Vec<u8>, String> {
    if sealed.len() < 12 + CHACHA20_POLY1305.tag_len() {
        return Err("Encrypted message is truncated.".to_string());
    }
    let nonce_bytes: [u8; 12] = sealed[..12].try_into().map_err(|_| "Invalid nonce.".to_string())?;
    let unbound = UnboundKey::new(&CHACHA20_POLY1305, key_bytes).map_err(|_| "Cipher init failed.".to_string())?;
    let key = LessSafeKey::new(unbound);
    let mut buf = sealed[12..].to_vec();
    let pt = key
        .open_in_place(Nonce::assume_unique_for_key(nonce_bytes), Aad::from(aad), &mut buf)
        .map_err(|_| "Authentication or decryption failed.".to_string())?;
    Ok(pt.to_vec())
}

fn derive_pair_key(shared: &[u8], pin: &str, hello_id: &str) -> Result<[u8; 32], String> {
    let salt = Salt::new(HKDF_SHA256, pin.as_bytes());
    let prk = salt.extract(shared);
    let info = format!("flax-pair-v1|{hello_id}");
    let info_slice = [info.as_bytes()];
    let okm = prk.expand(&info_slice, Key32).map_err(|_| "Key derivation failed.".to_string())?;
    let mut out = [0u8; 32];
    okm.fill(&mut out).map_err(|_| "Key derivation failed.".to_string())?;
    Ok(out)
}

fn hex_encode(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        s.push(HEX[(b >> 4) as usize] as char);
        s.push(HEX[(b & 0x0f) as usize] as char);
    }
    s
}

fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let s = s.trim();
    if s.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(s.len() / 2);
    for pair in s.as_bytes().chunks_exact(2) {
        let hi = (pair[0] as char).to_digit(16)? as u8;
        let lo = (pair[1] as char).to_digit(16)? as u8;
        out.push((hi << 4) | lo);
    }
    Some(out)
}

fn auth_message(ts: i64, method: &str, path: &str) -> String {
    format!("v2|{ts}|{method}|{path}")
}

fn sign_auth(secret: &[u8; 32], ts: i64, method: &str, path: &str) -> String {
    let key = HmacKey::new(HMAC_SHA256, secret);
    let msg = auth_message(ts, method, path);
    hex_encode(hmac_sign(&key, msg.as_bytes()).as_ref())
}

fn verify_auth(secret: &[u8; 32], ts: i64, method: &str, path: &str, got_hex: &str) -> bool {
    let now = Utc::now().timestamp();
    if (now - ts).abs() > AUTH_WINDOW_SECS {
        return false;
    }
    let Some(got) = hex_decode(got_hex) else {
        return false;
    };
    let key = HmacKey::new(HMAC_SHA256, secret);
    let msg = auth_message(ts, method, path);
    hmac_verify(&key, msg.as_bytes(), &got).is_ok()
}

// ---- Local Wi-Fi (LAN) Sync Host, Discovery & Client -------------------------------------

pub enum LanOp {
    Sync(SyncPayload),
    ListBooks,
    GetBook(String),
    PutBook(String, Vec<u8>),
    LookupPeerSecret(String),
    SavePairedPeer {
        device_id: String,
        device_name: String,
        pair_secret_b64: String,
    },
}

pub type LanHandler = Arc<dyn Fn(LanOp) -> Result<Vec<u8>, String> + Send + Sync>;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredPeer {
    pub device_id: String,
    pub device_name: String,
    pub addr: String,
    pub pairing_open: bool,
    pub is_paired: bool,
    pub last_synced: Option<DateTime<Utc>>,
}

#[derive(Serialize, Deserialize)]
struct DiscoveryPacket {
    app: String,
    v: u32,
    device_id: String,
    device_name: String,
    port: u16,
    pairing: bool,
}

struct PendingHello {
    priv_key: EphemeralPrivateKey,
    created: Instant,
}

#[derive(Serialize, Deserialize)]
struct PairHelloResp {
    hello_id: String,
    pubkey: String,
    device_id: String,
    device_name: String,
}

#[derive(Serialize, Deserialize)]
struct PairReqBody {
    hello_id: String,
    pubkey: String,
    sealed_b64: String,
}

#[derive(Serialize, Deserialize)]
struct PairPayload {
    device_id: String,
    device_name: String,
    pair_secret_b64: String,
}

pub struct LanSyncHost {
    pub port: u16,
    pub pin: String,
    pub pairing_open: bool,
    pub last_event: Arc<Mutex<String>>,
    stop: Arc<AtomicBool>,
    handle: Option<JoinHandle<()>>,
    disc_handle: Option<JoinHandle<()>>,
}

impl LanSyncHost {
    /// Starts the encrypted LAN sync host.
    /// `allow_pin_pairing`: `true` generates a 10-minute 6-digit CSPRNG PIN for pairing new devices;
    /// `false` runs a quiet paired-only listener (accepts only already-paired devices with HMAC+AEAD).
    pub fn start(
        device_id: String,
        device_name: String,
        allow_pin_pairing: bool,
        handler: LanHandler,
    ) -> Result<Self, String> {
        let listener = TcpListener::bind(("0.0.0.0", DEFAULT_LAN_PORT))
            .or_else(|_| TcpListener::bind(("0.0.0.0", 0)))
            .map_err(|e| format!("Couldn't open Wi-Fi sync port: {e}"))?;
        listener.set_nonblocking(true).map_err(|e| format!("Couldn't configure socket: {e}"))?;
        let port = listener.local_addr().map_err(|e| e.to_string())?.port();
        let pin = if allow_pin_pairing { generate_pin() } else { String::new() };
        let stop = Arc::new(AtomicBool::new(false));
        let last_event = Arc::new(Mutex::new(String::new()));

        let stop_bg = stop.clone();
        let pin_bg = pin.clone();
        let dev_id_bg = device_id.clone();
        let dev_name_bg = device_name.clone();
        let event_bg = last_event.clone();
        let handler_bg = handler.clone();
        let failures_by_ip: Arc<Mutex<HashMap<IpAddr, u32>>> = Arc::new(Mutex::new(HashMap::new()));
        let global_failures = Arc::new(AtomicUsize::new(0));
        let pending_hellos: Arc<Mutex<HashMap<String, PendingHello>>> = Arc::new(Mutex::new(HashMap::new()));
        let active_conns = Arc::new(AtomicUsize::new(0));
        let started = Instant::now();

        let handle = std::thread::spawn(move || {
            while !stop_bg.load(Ordering::Relaxed)
                && (!allow_pin_pairing || started.elapsed().as_secs() < LAN_TTL_SECS)
            {
                match listener.accept() {
                    Ok((stream, addr)) => {
                        if active_conns.load(Ordering::Relaxed) >= MAX_CONCURRENT_CONNS {
                            let _ = write_http_json(stream, 503, "Busy", r#"{"err":"Too many concurrent sync connections."}"#);
                            continue;
                        }
                        let peer_ip = addr.ip();
                        let active_guard = active_conns.clone();
                        active_guard.fetch_add(1, Ordering::Relaxed);

                        let pin_c = pin_bg.clone();
                        let dev_id_c = dev_id_bg.clone();
                        let dev_name_c = dev_name_bg.clone();
                        let handler_c = handler_bg.clone();
                        let fail_map_c = failures_by_ip.clone();
                        let glob_fail_c = global_failures.clone();
                        let hellos_c = pending_hellos.clone();
                        let event_c = event_bg.clone();
                        std::thread::spawn(move || {
                            let _ = stream.set_nonblocking(false);
                            let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
                            let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
                            handle_lan_conn(
                                stream,
                                peer_ip,
                                allow_pin_pairing,
                                &pin_c,
                                &dev_id_c,
                                &dev_name_c,
                                &handler_c,
                                &fail_map_c,
                                &glob_fail_c,
                                &hellos_c,
                                &event_c,
                            );
                            active_guard.fetch_sub(1, Ordering::Relaxed);
                        });
                    }
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(60));
                    }
                    Err(_) => break,
                }
            }
            stop_bg.store(true, Ordering::Relaxed);
        });

        // Optional UDP discovery responder so paired/nearby devices find us automatically without IP entry.
        let stop_disc = stop.clone();
        let disc_handle = std::thread::spawn(move || {
            let Ok(sock) = UdpSocket::bind(("0.0.0.0", DISCOVERY_PORT)) else {
                return;
            };
            let _ = sock.set_read_timeout(Some(Duration::from_millis(250)));
            let mut buf = [0u8; 256];
            let pkt = DiscoveryPacket {
                app: "flax-reader".into(),
                v: PAYLOAD_VERSION,
                device_id,
                device_name,
                port,
                pairing: allow_pin_pairing,
            };
            let reply = serde_json::to_vec(&pkt).unwrap_or_default();
            while !stop_disc.load(Ordering::Relaxed) {
                if let Ok((n, src)) = sock.recv_from(&mut buf) {
                    if buf[..n].starts_with(b"FLAX_DISCOVER_V1") {
                        let _ = sock.send_to(&reply, src);
                    }
                }
            }
        });

        Ok(Self {
            port,
            pin,
            pairing_open: allow_pin_pairing,
            last_event,
            stop,
            handle: Some(handle),
            disc_handle: Some(disc_handle),
        })
    }

    pub fn is_running(&self) -> bool {
        !self.stop.load(Ordering::Relaxed)
    }

    pub fn stop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
        if let Some(h) = self.disc_handle.take() {
            let _ = h.join();
        }
    }
}

impl Drop for LanSyncHost {
    fn drop(&mut self) {
        self.stop();
    }
}

fn write_http(mut stream: TcpStream, code: u16, reason: &str, content_type: &str, body: &[u8]) -> std::io::Result<()> {
    let head = format!(
        "HTTP/1.1 {code} {reason}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(head.as_bytes())?;
    stream.write_all(body)?;
    stream.flush()
}

fn write_http_json(stream: TcpStream, code: u16, reason: &str, json: &str) -> std::io::Result<()> {
    write_http(stream, code, reason, "application/json", json.as_bytes())
}

fn read_http_request_bounded(stream: &mut TcpStream) -> Result<(String, String, HashMap<String, String>, Vec<u8>), (u16, &'static str, &'static str)> {
    let mut head_buf = Vec::with_capacity(1024);
    let mut byte = [0u8; 1];
    let mut header_end = None;
    while head_buf.len() < MAX_HEADER_BYTES {
        match stream.read(&mut byte) {
            Ok(0) => return Err((400, "Bad Request", r#"{"err":"Empty request."}"#)),
            Ok(_) => {
                head_buf.push(byte[0]);
                if head_buf.ends_with(b"\r\n\r\n") {
                    header_end = Some(head_buf.len() - 4);
                    break;
                }
                if head_buf.ends_with(b"\n\n") {
                    header_end = Some(head_buf.len() - 2);
                    break;
                }
            }
            Err(_) => return Err((408, "Request Timeout", r#"{"err":"Timed out reading headers."}"#)),
        }
    }
    let Some(end) = header_end else {
        return Err((431, "Headers Too Large", r#"{"err":"HTTP headers too large."}"#));
    };
    let head_str = std::str::from_utf8(&head_buf[..end]).map_err(|_| (400, "Bad Request", r#"{"err":"Invalid UTF-8 headers."}"#))?;
    let mut lines = head_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let path = parts.next().unwrap_or("/").to_string();
    if method.is_empty() || !path.starts_with('/') {
        return Err((400, "Bad Request", r#"{"err":"Malformed request line."}"#));
    }

    let mut headers = HashMap::new();
    for line in lines.take(MAX_HEADERS) {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let content_len: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    if content_len > MAX_BOOK_BYTES {
        return Err((413, "Payload Too Large", r#"{"err":"Request too large."}"#));
    }

    let mut body = Vec::with_capacity(content_len.min(64 * 1024));
    if content_len > 0 {
        let mut limited = stream.take(content_len as u64);
        limited
            .read_to_end(&mut body)
            .map_err(|_| (400, "Bad Request", r#"{"err":"Incomplete request body."}"#))?;
        if body.len() != content_len {
            return Err((400, "Bad Request", r#"{"err":"Truncated request body."}"#));
        }
    }
    Ok((method, path, headers, body))
}

#[allow(clippy::too_many_arguments)]
fn handle_lan_conn(
    mut stream: TcpStream,
    peer_ip: IpAddr,
    allow_pin_pairing: bool,
    pin: &str,
    host_device_id: &str,
    host_device_name: &str,
    handler: &LanHandler,
    failures_by_ip: &Mutex<HashMap<IpAddr, u32>>,
    global_failures: &AtomicUsize,
    pending_hellos: &Mutex<HashMap<String, PendingHello>>,
    last_event: &Mutex<String>,
) {
    let (method, path, headers, body) = match read_http_request_bounded(&mut stream) {
        Ok(r) => r,
        Err((code, reason, msg)) => {
            let _ = write_http_json(stream, code, reason, msg);
            return;
        }
    };

    if method == "GET" && path == "/ping" {
        let info = DiscoveryPacket {
            app: "flax-reader".into(),
            v: PAYLOAD_VERSION,
            device_id: host_device_id.to_string(),
            device_name: host_device_name.to_string(),
            port: 0,
            pairing: allow_pin_pairing,
        };
        let _ = write_http_json(stream, 200, "OK", &serde_json::to_string(&info).unwrap_or_default());
        return;
    }

    // ---- PIN-protected Ephemeral X25519 Pairing -----------------------------------------
    if method == "GET" && path == "/pair/hello" {
        if !allow_pin_pairing {
            let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Pairing mode is not active on this device."}"#);
            return;
        }
        let ip_fails = failures_by_ip.lock().ok().and_then(|m| m.get(&peer_ip).copied()).unwrap_or(0);
        if ip_fails >= MAX_PIN_FAILURES_PER_IP || global_failures.load(Ordering::Relaxed) >= MAX_PIN_FAILURES_GLOBAL as usize {
            let _ = write_http_json(stream, 429, "Too Many Requests", r#"{"err":"Too many wrong PIN attempts. Restart Wi-Fi sync."}"#);
            return;
        }
        let rng = SystemRandom::new();
        let Ok(priv_key) = EphemeralPrivateKey::generate(&X25519, &rng) else {
            let _ = write_http_json(stream, 500, "Error", r#"{"err":"Key generation failed."}"#);
            return;
        };
        let Ok(pub_key) = priv_key.compute_public_key() else {
            let _ = write_http_json(stream, 500, "Error", r#"{"err":"Key export failed."}"#);
            return;
        };
        let Ok(hid_bytes) = random_bytes::<12>() else {
            let _ = write_http_json(stream, 500, "Error", r#"{"err":"RNG failed."}"#);
            return;
        };
        let hello_id = hex_encode(&hid_bytes);
        if let Ok(mut guard) = pending_hellos.lock() {
            guard.retain(|_, v| v.created.elapsed().as_secs() < PAIR_TTL_SECS);
            if guard.len() >= 16 {
                let _ = write_http_json(stream, 429, "Busy", r#"{"err":"Too many pending pairings."}"#);
                return;
            }
            guard.insert(hello_id.clone(), PendingHello { priv_key, created: Instant::now() });
        }
        let resp = PairHelloResp {
            hello_id,
            pubkey: base64(pub_key.as_ref()),
            device_id: host_device_id.to_string(),
            device_name: host_device_name.to_string(),
        };
        let _ = write_http_json(stream, 200, "OK", &serde_json::to_string(&resp).unwrap_or_default());
        return;
    }

    if method == "POST" && path == "/pair" {
        if !allow_pin_pairing {
            let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Pairing mode is not active on this device."}"#);
            return;
        }
        let ip_fails = failures_by_ip.lock().ok().and_then(|m| m.get(&peer_ip).copied()).unwrap_or(0);
        if ip_fails >= MAX_PIN_FAILURES_PER_IP || global_failures.load(Ordering::Relaxed) >= MAX_PIN_FAILURES_GLOBAL as usize {
            let _ = write_http_json(stream, 429, "Too Many Requests", r#"{"err":"Too many wrong PIN attempts. Restart Wi-Fi sync."}"#);
            return;
        }
        let Ok(req) = serde_json::from_slice::<PairReqBody>(&body) else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid pairing payload."}"#);
            return;
        };
        let pending = pending_hellos.lock().ok().and_then(|mut g| g.remove(&req.hello_id));
        let Some(pending) = pending else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Pairing handshake expired. Try again."}"#);
            return;
        };
        if pending.created.elapsed().as_secs() >= PAIR_TTL_SECS {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Pairing handshake expired."}"#);
            return;
        }
        let Some(client_pub) = base64_decode(&req.pubkey) else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid public key."}"#);
            return;
        };
        let Some(sealed) = base64_decode(&req.sealed_b64) else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid encrypted pairing data."}"#);
            return;
        };
        let unparsed = UnparsedPublicKey::new(&X25519, &client_pub);
        let pair_key_res = agree_ephemeral(pending.priv_key, &unparsed, |shared| {
            derive_pair_key(shared, pin, &req.hello_id)
        });
        let Ok(Ok(pair_key)) = pair_key_res else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Key agreement failed."}"#);
            return;
        };
        let Ok(pt) = aead_open(&pair_key, req.hello_id.as_bytes(), &sealed) else {
            if let Ok(mut m) = failures_by_ip.lock() {
                *m.entry(peer_ip).or_insert(0) += 1;
            }
            global_failures.fetch_add(1, Ordering::Relaxed);
            let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Wrong sync PIN."}"#);
            return;
        };
        let Ok(client_info) = serde_json::from_slice::<PairPayload>(&pt) else {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Malformed pairing details."}"#);
            return;
        };
        if decode_secret_b64(&client_info.pair_secret_b64).is_err() || client_info.device_id.trim().is_empty() {
            let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid pairing secret."}"#);
            return;
        }
        if let Ok(mut m) = failures_by_ip.lock() {
            m.remove(&peer_ip);
        }
        if let Err(e) = handler(LanOp::SavePairedPeer {
            device_id: client_info.device_id.clone(),
            device_name: client_info.device_name.clone(),
            pair_secret_b64: client_info.pair_secret_b64.clone(),
        }) {
            let _ = write_http_json(stream, 500, "Error", &serde_json::json!({ "err": e }).to_string());
            return;
        }
        let resp_pt = serde_json::to_vec(&PairPayload {
            device_id: host_device_id.to_string(),
            device_name: host_device_name.to_string(),
            pair_secret_b64: client_info.pair_secret_b64,
        })
        .unwrap_or_default();
        match aead_seal(&pair_key, req.hello_id.as_bytes(), &resp_pt) {
            Ok(sealed_resp) => {
                let _ = write_http(stream, 200, "OK", "application/octet-stream", &sealed_resp);
            }
            Err(e) => {
                let _ = write_http_json(stream, 500, "Error", &serde_json::json!({ "err": e }).to_string());
            }
        }
        return;
    }

    // ---- Paired Device Authentication (HMAC-SHA256 + ChaCha20-Poly1305 AEAD) ---------------
    let peer_id = headers.get("x-flax-device-id").map(String::as_str).unwrap_or("");
    let ts: i64 = headers.get("x-flax-ts").and_then(|s| s.parse().ok()).unwrap_or(0);
    let auth_hex = headers.get("x-flax-auth").map(String::as_str).unwrap_or("");
    let Ok(secret_bytes) = handler(LanOp::LookupPeerSecret(peer_id.to_string())) else {
        let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Device is not paired."}"#);
        return;
    };
    let Ok(secret): Result<[u8; 32], _> = secret_bytes.try_into() else {
        let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Device is not paired. Pair with PIN first."}"#);
        return;
    };
    if !verify_auth(&secret, ts, &method, &path, auth_hex) {
        let _ = write_http_json(stream, 403, "Forbidden", r#"{"err":"Invalid or expired device signature."}"#);
        return;
    }

    let aad = format!("{method}|{path}");
    let plain_body = if body.is_empty() {
        Vec::new()
    } else {
        match aead_open(&secret, aad.as_bytes(), &body) {
            Ok(pt) => pt,
            Err(_) => {
                let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Encrypted request failed integrity check."}"#);
                return;
            }
        }
    };

    let seal_ok = |stream: TcpStream, pt: &[u8]| match aead_seal(&secret, aad.as_bytes(), pt) {
        Ok(ct) => {
            let _ = write_http(stream, 200, "OK", "application/octet-stream", &ct);
        }
        Err(e) => {
            let _ = write_http_json(stream, 500, "Error", &serde_json::json!({ "err": e }).to_string());
        }
    };

    match (method.as_str(), path.as_str()) {
        ("POST", "/sync") => match decode_bytes(&plain_body).and_then(|p| {
            let peer = p.device_name.clone();
            let out = handler(LanOp::Sync(p))?;
            Ok((peer, out))
        }) {
            Ok((peer, gz)) => {
                if let Ok(mut e) = last_event.lock() {
                    *e = format!("Synced with {}", if peer.is_empty() { "peer" } else { &peer });
                }
                seal_ok(stream, &gz);
            }
            Err(e) => {
                let _ = write_http_json(stream, 400, "Bad Request", &serde_json::json!({ "err": e }).to_string());
            }
        },
        ("GET", "/books") => match handler(LanOp::ListBooks) {
            Ok(json) => seal_ok(stream, &json),
            Err(e) => {
                let _ = write_http_json(stream, 500, "Error", &serde_json::json!({ "err": e }).to_string());
            }
        },
        ("GET", p) if p.starts_with("/book/") => {
            let id = p.trim_start_matches("/book/");
            if !is_safe_id(id) {
                let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid work id."}"#);
                return;
            }
            match handler(LanOp::GetBook(id.to_string())) {
                Ok(json) => seal_ok(stream, &json),
                Err(e) => {
                    let _ = write_http_json(stream, 404, "Not Found", &serde_json::json!({ "err": e }).to_string());
                }
            }
        }
        ("POST", p) if p.starts_with("/book/") => {
            let id = p.trim_start_matches("/book/");
            if !is_safe_id(id) {
                let _ = write_http_json(stream, 400, "Bad Request", r#"{"err":"Invalid work id."}"#);
                return;
            }
            match handler(LanOp::PutBook(id.to_string(), plain_body)) {
                Ok(_) => seal_ok(stream, br#"{"ok":true}"#),
                Err(e) => {
                    let _ = write_http_json(stream, 400, "Bad Request", &serde_json::json!({ "err": e }).to_string());
                }
            }
        }
        _ => {
            let _ = write_http_json(stream, 404, "Not Found", r#"{"err":"Unknown endpoint"}"#);
        }
    }
}

/// Parses `192.168.1.42:47391/482917` or separate `addr` + `pin` into `(host:port, pin)`.
pub fn parse_lan_target(addr_input: &str, pin_input: &str) -> Result<(String, String), String> {
    let raw = addr_input.trim().trim_start_matches("http://").trim_start_matches("https://").trim_end_matches('/');
    let (addr_part, pin_part) = if let Some((a, p)) = raw.split_once('/') {
        (a.trim(), if pin_input.trim().is_empty() { p.trim() } else { pin_input.trim() })
    } else {
        (raw, pin_input.trim())
    };
    if addr_part.is_empty()
        || addr_part.contains('@')
        || addr_part.contains('?')
        || addr_part.contains('#')
        || addr_part.contains('/')
        || addr_part.chars().any(char::is_whitespace)
    {
        return Err("Enter a valid device IP address (e.g. 192.168.1.42:47391).".to_string());
    }
    let addr = if addr_part.contains(':') { addr_part.to_string() } else { format!("{addr_part}:{DEFAULT_LAN_PORT}") };
    let clean_pin: String = pin_part.chars().filter(|c| c.is_ascii_digit()).collect();
    if clean_pin.len() != 6 {
        return Err("Enter the 6-digit PIN shown on the other device.".to_string());
    }
    Ok((addr, clean_pin))
}

pub fn normalize_lan_addr(addr_input: &str) -> Result<String, String> {
    let raw = addr_input.trim().trim_start_matches("http://").trim_start_matches("https://").trim_end_matches('/');
    let addr_part = raw.split('/').next().unwrap_or("").trim();
    if addr_part.is_empty()
        || addr_part.contains('@')
        || addr_part.contains('?')
        || addr_part.contains('#')
        || addr_part.chars().any(char::is_whitespace)
    {
        return Err("Invalid device address.".to_string());
    }
    Ok(if addr_part.contains(':') {
        addr_part.to_string()
    } else {
        format!("{addr_part}:{DEFAULT_LAN_PORT}")
    })
}

fn lan_agent() -> Agent {
    Agent::config_builder()
        .http_status_as_error(false)
        .timeout_connect(Some(Duration::from_secs(6)))
        .timeout_recv_response(Some(Duration::from_secs(45)))
        .build()
        .into()
}

fn lan_ping_agent() -> Agent {
    Agent::config_builder()
        .http_status_as_error(false)
        .timeout_connect(Some(Duration::from_millis(550)))
        .timeout_recv_response(Some(Duration::from_millis(550)))
        .build()
        .into()
}

/// Discovers Flax Reader devices on the local Wi-Fi via UDP broadcast + direct ping of previously
/// paired addresses (for routers with AP/broadcast isolation). Never exposes secrets.
pub fn discover_lan_peers(paired: &[PairedPeer], my_device_id: &str, timeout_ms: u64) -> Vec<DiscoveredPeer> {
    let mut by_key: HashMap<String, DiscoveredPeer> = HashMap::new();

    if let Ok(sock) = UdpSocket::bind(("0.0.0.0", 0)) {
        let _ = sock.set_broadcast(true);
        let _ = sock.set_read_timeout(Some(Duration::from_millis(120)));
        let _ = sock.send_to(b"FLAX_DISCOVER_V1", ("255.255.255.255", DISCOVERY_PORT));
        let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(200, 2000));
        let mut buf = [0u8; 1024];
        while Instant::now() < deadline {
            if let Ok((n, src)) = sock.recv_from(&mut buf) {
                if let Ok(pkt) = serde_json::from_slice::<DiscoveryPacket>(&buf[..n]) {
                    if pkt.app != "flax-reader" || (!my_device_id.is_empty() && pkt.device_id == my_device_id) || pkt.port == 0 {
                        continue;
                    }
                    let addr = format!("{}:{}", src.ip(), pkt.port);
                    let known = paired.iter().find(|p| p.device_id == pkt.device_id);
                    let key = if pkt.device_id.is_empty() { addr.clone() } else { pkt.device_id.clone() };
                    by_key.insert(
                        key,
                        DiscoveredPeer {
                            device_id: pkt.device_id,
                            device_name: pkt.device_name,
                            addr,
                            pairing_open: pkt.pairing,
                            is_paired: known.is_some(),
                            last_synced: known.and_then(|k| k.last_synced),
                        },
                    );
                }
            }
        }
    }

    // Fallback direct ping of remembered last_addr in case Wi-Fi blocks UDP broadcast.
    let ping_agent = lan_ping_agent();
    for p in paired {
        if by_key.contains_key(&p.device_id) || p.last_addr.trim().is_empty() {
            continue;
        }
        let url = format!("http://{}/ping", p.last_addr);
        if let Ok(mut resp) = ping_agent.get(&url).call() {
            if (200..300).contains(&resp.status().as_u16()) {
                if let Ok(txt) = resp.body_mut().with_config().limit(4096).read_to_string() {
                    if let Ok(pkt) = serde_json::from_str::<DiscoveryPacket>(&txt) {
                        if pkt.app == "flax-reader" && pkt.device_id == p.device_id {
                            by_key.insert(
                                p.device_id.clone(),
                                DiscoveredPeer {
                                    device_id: pkt.device_id,
                                    device_name: pkt.device_name,
                                    addr: p.last_addr.clone(),
                                    pairing_open: pkt.pairing,
                                    is_paired: true,
                                    last_synced: p.last_synced,
                                },
                            );
                        }
                    }
                }
            }
        }
    }

    let mut out: Vec<DiscoveredPeer> = by_key.into_values().collect();
    out.sort_by(|a, b| {
        b.is_paired
            .cmp(&a.is_paired)
            .then_with(|| a.device_name.to_lowercase().cmp(&b.device_name.to_lowercase()))
    });
    out
}

fn read_lan_error(resp: &mut ureq::http::Response<ureq::Body>, status: u16) -> String {
    let text = resp.body_mut().with_config().limit(64 * 1024).read_to_string().unwrap_or_default();
    if let Ok(v) = serde_json::from_str::<serde_json::Value>(&text) {
        if let Some(msg) = v.get("err").and_then(serde_json::Value::as_str) {
            return msg.to_string();
        }
    }
    format!("Peer device returned HTTP {status}")
}

/// Pairs with a host using its 6-digit PIN over ephemeral X25519 + ChaCha20-Poly1305,
/// returning the `PairedPeer` (with 256-bit `pair_secret_b64`) without ever sending the PIN in cleartext.
pub fn lan_pair(addr: &str, pin: &str, my_device_id: &str, my_device_name: &str) -> Result<PairedPeer, String> {
    let agent = lan_agent();
    let mut hello_resp = agent
        .get(&format!("http://{addr}/pair/hello"))
        .call()
        .map_err(|e| format!("Couldn't connect to {addr}: {e}"))?;
    let h_status = hello_resp.status().as_u16();
    if !(200..300).contains(&h_status) {
        return Err(read_lan_error(&mut hello_resp, h_status));
    }
    let hello_str = hello_resp.body_mut().with_config().limit(16 * 1024).read_to_string().map_err(|e| e.to_string())?;
    let hello: PairHelloResp = serde_json::from_str(&hello_str).map_err(|e| format!("Invalid pairing response: {e}"))?;
    let host_pub_bytes = base64_decode(&hello.pubkey).ok_or_else(|| "Invalid host public key.".to_string())?;

    let rng = SystemRandom::new();
    let my_priv = EphemeralPrivateKey::generate(&X25519, &rng).map_err(|_| "Key generation failed.".to_string())?;
    let my_pub = my_priv.compute_public_key().map_err(|_| "Key export failed.".to_string())?;
    let host_unparsed = UnparsedPublicKey::new(&X25519, &host_pub_bytes);
    let pair_key = agree_ephemeral(my_priv, &host_unparsed, |shared| {
        derive_pair_key(shared, pin, &hello.hello_id)
    })
    .map_err(|_| "Key agreement failed.".to_string())??;

    let secret_raw = random_bytes::<32>()?;
    let secret_b64 = base64(&secret_raw);
    let req_pt = serde_json::to_vec(&PairPayload {
        device_id: my_device_id.to_string(),
        device_name: my_device_name.to_string(),
        pair_secret_b64: secret_b64.clone(),
    })
    .map_err(|e| e.to_string())?;
    let sealed_req = aead_seal(&pair_key, hello.hello_id.as_bytes(), &req_pt)?;

    let body = serde_json::to_vec(&PairReqBody {
        hello_id: hello.hello_id.clone(),
        pubkey: base64(my_pub.as_ref()),
        sealed_b64: base64(&sealed_req),
    })
    .map_err(|e| e.to_string())?;

    let mut pair_resp = agent
        .post(&format!("http://{addr}/pair"))
        .header("Content-Type", "application/json")
        .send(&body[..])
        .map_err(|e| format!("Pairing request failed: {e}"))?;
    let p_status = pair_resp.status().as_u16();
    if !(200..300).contains(&p_status) {
        return Err(read_lan_error(&mut pair_resp, p_status));
    }
    let resp_bytes = pair_resp
        .body_mut()
        .with_config()
        .limit(64 * 1024)
        .read_to_vec()
        .map_err(|e| e.to_string())?;
    let resp_pt = aead_open(&pair_key, hello.hello_id.as_bytes(), &resp_bytes)?;
    let peer_info: PairPayload = serde_json::from_slice(&resp_pt).map_err(|e| format!("Invalid host pairing reply: {e}"))?;

    Ok(PairedPeer {
        device_id: peer_info.device_id,
        device_name: peer_info.device_name,
        last_addr: addr.to_string(),
        pair_secret_b64: secret_b64,
        last_synced: None,
    })
}

fn lan_paired_request(
    addr: &str,
    my_device_id: &str,
    secret: &[u8; 32],
    method: &str,
    path: &str,
    plain_body: &[u8],
    max_resp: usize,
) -> Result<Vec<u8>, String> {
    let agent = lan_agent();
    let ts = Utc::now().timestamp();
    let auth = sign_auth(secret, ts, method, path);
    let aad = format!("{method}|{path}");
    let url = format!("http://{addr}{path}");
    let mut resp = if method == "POST" {
        let sealed = aead_seal(secret, aad.as_bytes(), plain_body)?;
        agent
            .post(&url)
            .header("X-Flax-Device-Id", my_device_id)
            .header("X-Flax-Ts", &ts.to_string())
            .header("X-Flax-Auth", &auth)
            .header("Content-Type", "application/octet-stream")
            .send(&sealed[..])
            .map_err(|e| format!("Couldn't connect to {addr}: {e}"))?
    } else {
        agent
            .get(&url)
            .header("X-Flax-Device-Id", my_device_id)
            .header("X-Flax-Ts", &ts.to_string())
            .header("X-Flax-Auth", &auth)
            .call()
            .map_err(|e| format!("Couldn't connect to {addr}: {e}"))?
    };
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(read_lan_error(&mut resp, status));
    }
    let sealed_resp = resp
        .body_mut()
        .with_config()
        .limit(max_resp as u64)
        .read_to_vec()
        .map_err(|e| format!("Failed reading sync response: {e}"))?;
    aead_open(secret, aad.as_bytes(), &sealed_resp)
}

/// Sends `local_payload` to a paired peer `addr` over HMAC+AEAD and returns its merged `SyncPayload`.
pub fn lan_exchange(addr: &str, my_device_id: &str, secret: &[u8; 32], local_payload: &SyncPayload) -> Result<SyncPayload, String> {
    let gz = encode_gzip(local_payload)?;
    let resp_gz = lan_paired_request(addr, my_device_id, secret, "POST", "/sync", &gz, MAX_SYNC_BYTES)?;
    decode_bytes(&resp_gz)
}

/// Queries peer's locally stored non-AO3 book IDs (`GET /books`).
pub fn lan_list_books(addr: &str, my_device_id: &str, secret: &[u8; 32]) -> Result<HashSet<String>, String> {
    let body = lan_paired_request(addr, my_device_id, secret, "GET", "/books", &[], 2 * 1024 * 1024)?;
    let ids: Vec<String> = serde_json::from_slice(&body).map_err(|e| e.to_string())?;
    Ok(ids.into_iter().collect())
}

pub fn lan_fetch_book(addr: &str, my_device_id: &str, secret: &[u8; 32], work_id: &str) -> Result<BookBundle, String> {
    if !is_safe_id(work_id) {
        return Err("Invalid work id.".to_string());
    }
    let bytes = lan_paired_request(addr, my_device_id, secret, "GET", &format!("/book/{work_id}"), &[], MAX_BOOK_BYTES)?;
    serde_json::from_slice(&bytes).map_err(|e| format!("Invalid book bundle: {e}"))
}

pub fn lan_push_book(addr: &str, my_device_id: &str, secret: &[u8; 32], work_id: &str, bundle: &BookBundle) -> Result<(), String> {
    if !is_safe_id(work_id) {
        return Err("Invalid work id.".to_string());
    }
    let json = serde_json::to_vec(bundle).map_err(|e| e.to_string())?;
    let _ = lan_paired_request(addr, my_device_id, secret, "POST", &format!("/book/{work_id}"), &json, 64 * 1024)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ao3::search::FeedKind;
    use chrono::Duration as ChronoDuration;
    use std::path::PathBuf;

    struct EnvDir(PathBuf);
    impl EnvDir {
        fn new(name: &str) -> Self {
            let d = std::env::temp_dir().join(format!("flax-sync-{name}-{}", std::process::id()));
            let _ = fs::remove_dir_all(&d);
            fs::create_dir_all(d.join("works")).unwrap();
            Self(d)
        }
    }
    impl Drop for EnvDir {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn make_entry(id: &str, ch: usize, pct: f32, mins_ago: i64) -> LibraryEntry {
        LibraryEntry {
            meta: WorkMeta { id: id.into(), title: format!("Work {id}"), ..WorkMeta::default() },
            shelf: ShelfStatus::Reading,
            is_favorite: false,
            progress: ReadingProgress {
                current_chapter: ch,
                scroll_offset: 0.0,
                position: ch as f32,
                percentage: pct,
                last_read: Utc::now() - ChronoDuration::minutes(mins_ago),
                completed: false,
            },
            bookmarks: Vec::new(),
            highlights: Vec::new(),
            downloaded_at: Utc::now() - ChronoDuration::hours(5),
            local_file_exists: true,
            personal_notes: String::new(),
        }
    }

    #[test]
    fn merges_progress_bookmarks_highlights_tombstones_and_gzip() {
        let _env = crate::storage::TEST_ENV_LOCK.lock().unwrap();
        let dir_a = EnvDir::new("a");
        let dir_b = EnvDir::new("b");
        unsafe { std::env::set_var("AO3READER_DATA_DIR", &dir_a.0); }
        let mut cfg_a = AppConfig::default();
        let mut lib_a = LibraryManager::new();
        let mut fol_a = FollowStore::load();
        let mut e1 = make_entry("101", 3, 25.0, 60);
        e1.bookmarks.push(Bookmark {
            id: "bm1".into(),
            chapter_index: 2,
            paragraph_index: 5,
            note: "nice".into(),
            excerpt: "hi".into(),
            created_at: Utc::now(),
        });
        lib_a.data_mut().entries.insert("101".into(), e1);
        lib_a.data_mut().entries.insert("102".into(), make_entry("102", 1, 10.0, 120));
        let col_id = lib_a.create_collection("Faves").unwrap();
        lib_a.set_in_collection(&col_id, "101", true);
        fol_a.add_if_missing(Feed::new(FeedKind::Author, "astolat"));

        // Payload from Device B: newer progress on 101, new highlight, deleted 102, new work 103.
        let mut e1_b = make_entry("101", 8, 72.0, 5);
        e1_b.highlights.push(Highlight {
            id: "h1".into(),
            chapter: 7,
            start: (1, 0),
            end: (1, 12),
            color: 0,
            note: "key line".into(),
            text: "Hello there".into(),
            created_at: Utc::now(),
        });
        let e3_b = make_entry("103", 1, 5.0, 10);
        let mut del_b = HashMap::new();
        del_b.insert("102".to_string(), Utc::now() - ChronoDuration::minutes(2));

        let payload_b = SyncPayload {
            version: PAYLOAD_VERSION,
            device_id: "devB".into(),
            device_name: "Tablet".into(),
            exported_at: Utc::now(),
            entries: HashMap::from([
                ("101".into(), SyncEntry {
                    meta: e1_b.meta,
                    shelf: ShelfStatus::Reading,
                    is_favorite: true,
                    progress: e1_b.progress,
                    bookmarks: Vec::new(),
                    highlights: e1_b.highlights,
                    downloaded_at: e1_b.downloaded_at,
                    personal_notes: String::new(),
                }),
                ("103".into(), SyncEntry {
                    meta: e3_b.meta,
                    shelf: ShelfStatus::MarkedForLater,
                    is_favorite: false,
                    progress: e3_b.progress,
                    bookmarks: Vec::new(),
                    highlights: Vec::new(),
                    downloaded_at: e3_b.downloaded_at,
                    personal_notes: String::new(),
                }),
            ]),
            deleted_works: del_b,
            collections: vec![Collection { id: "c9".into(), name: "faves".into(), works: vec!["103".into()] }],
            follows: vec![Feed::new(FeedKind::Tag, "Fluff")],
            reading_speed: ReadingSpeed { words: 1200.0, secs: 300.0 },
            settings: None,
            ..Default::default()
        };

        // Round-trip through gzip codec first.
        let gz = encode_gzip(&payload_b).unwrap();
        let decoded = decode_bytes(&gz).unwrap();

        let report = merge_payload(&decoded, &mut cfg_a, &mut lib_a, &mut fol_a, true).unwrap();
        assert_eq!(report.works_added, 1);
        assert_eq!(report.works_deleted, 1);
        assert_eq!(report.highlights_added, 1);
        assert_eq!(report.follows_added, 1);

        let merged_101 = lib_a.get_entry("101").unwrap();
        assert_eq!(merged_101.progress.current_chapter, 8);
        assert!(merged_101.is_favorite);
        assert_eq!(merged_101.bookmarks.len(), 1);
        assert_eq!(merged_101.highlights.len(), 1);
        assert!(lib_a.get_entry("102").is_none());
        assert!(lib_a.get_entry("103").is_some());
        assert_eq!(lib_a.collections().len(), 1);
        assert_eq!(lib_a.collections()[0].works, vec!["101".to_string(), "103".to_string()]);
        assert_eq!(cfg_a.reading_speed.wpm(), Some(240));
        drop(dir_b);
    }

    #[test]
    fn lan_host_and_client_sync_two_ways_and_checks_pin() {
        let _env = crate::storage::TEST_ENV_LOCK.lock().unwrap();
        let dir_host = EnvDir::new("lan-host");
        unsafe { std::env::set_var("AO3READER_DATA_DIR", &dir_host.0); }

        struct HostState {
            cfg: AppConfig,
            lib: LibraryManager,
            fol: FollowStore,
        }
        let mut lib_h = LibraryManager::new();
        lib_h.data_mut().entries.insert("201".into(), make_entry("201", 4, 40.0, 10));
        let st = Arc::new(Mutex::new(HostState {
            cfg: AppConfig::default(),
            lib: lib_h,
            fol: FollowStore::load(),
        }));

        let st_cb = st.clone();
        let handler: LanHandler = Arc::new(move |op| match op {
            LanOp::Sync(incoming) => {
                let mut g = st_cb.lock().unwrap();
                let HostState { cfg, lib, fol } = &mut *g;
                merge_payload(&incoming, cfg, lib, fol, true)?;
                let out = build_payload(cfg, lib, fol, cfg.sync.include_settings);
                encode_gzip(&out)
            }
            LanOp::ListBooks => {
                let g = st_cb.lock().unwrap();
                Ok(serde_json::to_vec(&local_book_ids(&g.lib)).unwrap())
            }
            LanOp::GetBook(id) => {
                let g = st_cb.lock().unwrap();
                let b = export_book_bundle(&g.lib, &id)?;
                Ok(serde_json::to_vec(&b).unwrap())
            }
            LanOp::PutBook(_id, bytes) => {
                let b: BookBundle = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
                let mut g = st_cb.lock().unwrap();
                import_book_bundle(&mut g.lib, b)?;
                Ok(Vec::new())
            }
            LanOp::LookupPeerSecret(peer_id) => {
                let g = st_cb.lock().unwrap();
                Ok(g.cfg
                    .sync
                    .find_paired_peer(&peer_id)
                    .and_then(|p| decode_secret_b64(&p.pair_secret_b64).ok())
                    .map(|s| s.to_vec())
                    .unwrap_or_default())
            }
            LanOp::SavePairedPeer {
                device_id,
                device_name,
                pair_secret_b64,
            } => {
                let mut g = st_cb.lock().unwrap();
                g.cfg.sync.upsert_paired_peer(
                    &device_id,
                    &device_name,
                    "",
                    &pair_secret_b64,
                    Some(Utc::now()),
                );
                Ok(Vec::new())
            }
        });

        let mut host = LanSyncHost::start(
            "host-dev-1".into(),
            "Host Phone".into(),
            true,
            handler,
        )
        .unwrap();
        let addr = format!("127.0.0.1:{}", host.port);

        let mut cfg_c = AppConfig::default();
        let mut lib_c = LibraryManager::new();
        lib_c.data_mut().entries.insert("202".into(), make_entry("202", 2, 15.0, 5));
        let mut fol_c = FollowStore::load();
        let local_payload = build_payload(&cfg_c, &lib_c, &fol_c, true);

        // Wrong PIN is rejected during X25519+PIN pairing.
        let wrong_pin = if host.pin == "000000" { "111111" } else { "000000" };
        assert!(lan_pair(&addr, wrong_pin, "client-dev-1", "Client PC").is_err());

        // Right PIN pairs via X25519 + ChaCha20-Poly1305 and yields a 256-bit secret.
        let paired = lan_pair(&addr, &host.pin, "client-dev-1", "Client PC").unwrap();
        assert_eq!(paired.device_id, "host-dev-1");
        let secret = decode_secret_b64(&paired.pair_secret_b64).unwrap();

        // Unknown device or wrong secret is rejected.
        assert!(lan_exchange(&addr, "unknown-dev", &secret, &local_payload).is_err());
        let bad_secret = [0xAAu8; 32];
        assert!(lan_exchange(&addr, "client-dev-1", &bad_secret, &local_payload).is_err());

        // Authenticated + encrypted exchange merges both ways.
        let peer_merged = lan_exchange(&addr, "client-dev-1", &secret, &local_payload).unwrap();
        let report = merge_payload(&peer_merged, &mut cfg_c, &mut lib_c, &mut fol_c, true).unwrap();
        assert_eq!(report.works_added, 1);
        assert!(lib_c.get_entry("201").is_some());
        assert!(lib_c.get_entry("202").is_some());
        assert!(st.lock().unwrap().lib.get_entry("202").is_some());
        assert!(st.lock().unwrap().cfg.sync.find_paired_peer("client-dev-1").is_some());

        host.stop();
    }

    #[test]
    fn lan_host_paired_only_mode_and_per_ip_lockout() {
        let _env = crate::storage::TEST_ENV_LOCK.lock().unwrap();
        let dir_host = EnvDir::new("lan-paired-only");
        unsafe { std::env::set_var("AO3READER_DATA_DIR", &dir_host.0); }

        let known_secret = [0x42u8; 32];
        let known_secret_b64 = base64(&known_secret);
        let cfg = Arc::new(Mutex::new({
            let mut c = AppConfig::default();
            c.sync.upsert_paired_peer(
                "trusted-peer",
                "Trusted",
                "",
                &known_secret_b64,
                None,
            );
            c
        }));
        let cfg_cb = cfg.clone();
        let handler: LanHandler = Arc::new(move |op| match op {
            LanOp::Sync(_) => encode_gzip(&SyncPayload::default()),
            LanOp::ListBooks => Ok(b"[]".to_vec()),
            LanOp::GetBook(_) => Err("missing".into()),
            LanOp::PutBook(_, _) => Ok(Vec::new()),
            LanOp::LookupPeerSecret(id) => Ok(cfg_cb
                .lock()
                .unwrap()
                .sync
                .find_paired_peer(&id)
                .and_then(|p| decode_secret_b64(&p.pair_secret_b64).ok())
                .map(|s| s.to_vec())
                .unwrap_or_default()),
            LanOp::SavePairedPeer { .. } => Ok(Vec::new()),
        });

        // 1) Paired-only mode rejects pairing, but allows paired sync.
        let mut host = LanSyncHost::start(
            "host-2".into(),
            "Host".into(),
            false,
            handler.clone(),
        )
        .unwrap();
        let addr = format!("127.0.0.1:{}", host.port);
        assert!(lan_pair(&addr, &host.pin, "stranger", "Stranger").is_err());
        assert!(lan_list_books(&addr, "trusted-peer", &known_secret).is_ok());
        host.stop();

        // 2) Per-IP lockout after 5 wrong PIN attempts.
        let mut host2 = LanSyncHost::start(
            "host-3".into(),
            "Host3".into(),
            true,
            handler,
        )
        .unwrap();
        let addr2 = format!("127.0.0.1:{}", host2.port);
        let wrong = if host2.pin == "000000" { "111111" } else { "000000" };
        for _ in 0..5 {
            assert!(lan_pair(&addr2, wrong, "attacker", "Attacker").is_err());
        }
        // Even the real PIN is now locked out from 127.0.0.1.
        assert!(lan_pair(&addr2, &host2.pin, "attacker", "Attacker").is_err());
        host2.stop();
    }

    #[test]
    fn webdav_url_rejects_public_http_cleartext() {
        assert!(validate_webdav_url("https://cloud.example.com/remote.php/dav/files/u/", true).is_ok());
        assert!(validate_webdav_url("http://127.0.0.1:8080/dav", true).is_ok());
        assert!(validate_webdav_url("http://192.168.1.50:8080/dav", true).is_ok());
        assert!(validate_webdav_url("http://nas.local/dav", true).is_ok());
        assert!(validate_webdav_url("http://cloud.example.com/dav", true).is_err());
        assert!(validate_webdav_url("ftp://cloud.example.com/dav", true).is_err());
    }

    #[test]
    fn syncs_muted_filters_saved_searches_kudos_and_v1_compat() {
        let _env = crate::storage::TEST_ENV_LOCK.lock().unwrap();
        let dir = EnvDir::new("v26-sync");
        unsafe { std::env::set_var("AO3READER_DATA_DIR", &dir.0); }
        let mut cfg = AppConfig::default();
        cfg.muted.add("tag", "LocalTag");
        cfg.saved_searches.push(SavedSearch {
            id: "s1".into(),
            name: "Keep me".into(),
            query: crate::ao3::search::SearchQuery { query: "magic".into(), ..Default::default() },
            created_at: Utc::now() - ChronoDuration::hours(2),
        });
        cfg.saved_searches.push(SavedSearch {
            id: "s_del".into(),
            name: "Remove me".into(),
            query: Default::default(),
            created_at: Utc::now() - ChronoDuration::hours(3),
        });
        let mut lib = LibraryManager::new();
        lib.record_kudos("500");
        let mut old_entry = make_entry("301", 2, 40.0, 2);
        old_entry.shelf = ShelfStatus::Reading;
        old_entry.personal_notes = "Initial note".into();
        lib.data_mut().entries.insert("301".into(), old_entry);
        let mut fol = FollowStore::load();

        let mut inc_muted = MutedFilters::default();
        inc_muted.add("author", "SpamAuthor");
        inc_muted.updated_at = Some(Utc::now());

        let updated_src = make_entry("301", 2, 40.0, 0);
        let updated_entry = SyncEntry {
            meta: updated_src.meta,
            shelf: ShelfStatus::MarkedForLater,
            is_favorite: updated_src.is_favorite,
            progress: crate::ao3::models::ReadingProgress {
                last_read: Utc::now(),
                ..updated_src.progress
            },
            bookmarks: updated_src.bookmarks,
            highlights: updated_src.highlights,
            downloaded_at: updated_src.downloaded_at,
            personal_notes: "Edited offline".into(),
        };

        let incoming = SyncPayload {
            version: PAYLOAD_VERSION,
            device_id: "dev2".into(),
            device_name: "Phone".into(),
            exported_at: Utc::now(),
            entries: HashMap::from([("301".into(), updated_entry)]),
            muted: Some(inc_muted),
            saved_searches: vec![SavedSearch {
                id: "s2".into(),
                name: "Coffee Shop".into(),
                query: crate::ao3::search::SearchQuery { fandoms: "Sherlock".into(), ..Default::default() },
                created_at: Utc::now(),
            }],
            deleted_saved_searches: HashMap::from([("s_del".into(), Utc::now() - ChronoDuration::minutes(5))]),
            kudosed_works: HashMap::from([("999".into(), Utc::now())]),
            ..Default::default()
        };

        merge_payload(&incoming, &mut cfg, &mut lib, &mut fol, true).unwrap();
        assert!(lib.has_kudosed("500"));
        assert!(lib.has_kudosed("999"));
        assert_eq!(lib.get_entry("301").unwrap().shelf, ShelfStatus::MarkedForLater);
        assert_eq!(lib.get_entry("301").unwrap().personal_notes, "Edited offline");
        assert!(cfg.muted.authors.iter().any(|a| a == "SpamAuthor"));
        assert!(cfg.saved_searches.iter().any(|s| s.id == "s1"));
        assert!(cfg.saved_searches.iter().any(|s| s.id == "s2"));
        assert!(cfg.saved_searches.iter().all(|s| s.id != "s_del"));

        // Verify v1 payloads without v2.6 fields deserialize cleanly.
        let v1_json = r#"{"version":1,"device_id":"d","device_name":"Old","exported_at":"2026-01-01T00:00:00Z"}"#;
        let parsed: SyncPayload = decode_bytes(v1_json.as_bytes()).unwrap();
        assert!(parsed.muted.is_none());
        assert!(parsed.saved_searches.is_empty());
        assert!(parsed.kudosed_works.is_empty());
    }
}
