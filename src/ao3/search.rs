//! AO3 work search and work listings (search results, tag, author and collection feeds).
//!
//! All of these pages list works as the same "blurb" (`li.work.blurb`), so one parser
//! covers every feed. Written from AO3's public markup; AO3 was down for maintenance while
//! this was built, so it is covered by fixtures rather than live pages.

use crate::ao3::models::{Category, SeriesInfo, WorkMeta, WorkRating, WorkStats};
use crate::ao3::parser::Ao3Parser;
use chrono::{Days, Utc};
use regex::Regex;
use scraper::{ElementRef, Html, Selector};
use serde::{Deserialize, Serialize};

pub const AO3: &str = "https://archiveofourown.org";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum SortBy {
    #[default]
    BestMatch,
    Author,
    Title,
    Posted,
    Updated,
    Words,
    Hits,
    Kudos,
    Comments,
    Bookmarks,
}

impl SortBy {
    pub const ALL: [SortBy; 10] = [
        SortBy::BestMatch,
        SortBy::Updated,
        SortBy::Posted,
        SortBy::Kudos,
        SortBy::Hits,
        SortBy::Bookmarks,
        SortBy::Comments,
        SortBy::Words,
        SortBy::Title,
        SortBy::Author,
    ];

    fn column(self) -> &'static str {
        match self {
            SortBy::BestMatch => "_score",
            SortBy::Author => "authors_to_sort_on",
            SortBy::Title => "title_to_sort_on",
            SortBy::Posted => "created_at",
            SortBy::Updated => "revised_at",
            SortBy::Words => "word_count",
            SortBy::Hits => "hits",
            SortBy::Kudos => "kudos_count",
            SortBy::Comments => "comments_count",
            SortBy::Bookmarks => "bookmarks_count",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            SortBy::BestMatch => "Best match",
            SortBy::Author => "Author",
            SortBy::Title => "Title",
            SortBy::Posted => "Date posted",
            SortBy::Updated => "Date updated",
            SortBy::Words => "Word count",
            SortBy::Hits => "Hits",
            SortBy::Kudos => "Kudos",
            SortBy::Comments => "Comments",
            SortBy::Bookmarks => "Bookmarks",
        }
    }
}

/// "Any", or only one side of a yes/no filter.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum Tri {
    #[default]
    Any,
    Only,
    Exclude,
}

/// Everything AO3's work search form offers that is worth having on a phone.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct SearchQuery {
    /// Searches every field, like the box on AO3's search page.
    pub query: String,
    pub title: String,
    pub creators: String,
    /// Comma-separated tag names.
    pub fandoms: String,
    pub relationships: String,
    pub characters: String,
    pub tags: String,
    /// Comma-separated tag names to exclude.
    pub excluded_tags: String,
    pub rating: Option<WorkRating>,
    /// Rating names/ids to exclude (e.g. "Explicit", "Mature").
    pub excluded_ratings: Vec<String>,
    /// Archive warning names to include.
    pub warnings: Vec<String>,
    /// Archive warning names to exclude.
    pub excluded_warnings: Vec<String>,
    /// Any of these categories (F/F, F/M, Gen, M/M, Multi, Other).
    pub categories: Vec<String>,
    /// Categories to exclude (F/F, F/M, Gen, M/M, Multi, Other).
    pub excluded_categories: Vec<String>,
    /// Only complete works (`Only`) or only works in progress (`Exclude`).
    pub complete: Tri,
    pub crossovers: Tri,
    pub single_chapter: bool,
    pub words_min: Option<u32>,
    pub words_max: Option<u32>,
    /// Relative AO3 date expression (e.g. "< 1 week ago", "< 1 month ago").
    pub revised_at: String,
    /// Inclusive YYYY-MM-DD bounds.
    pub date_from: String,
    pub date_to: String,
    pub kudos_min: Option<u32>,
    pub kudos_max: Option<u32>,
    pub hits_min: Option<u32>,
    pub hits_max: Option<u32>,
    pub bookmarks_min: Option<u32>,
    pub bookmarks_max: Option<u32>,
    pub comments_min: Option<u32>,
    pub comments_max: Option<u32>,
    /// AO3 language code such as "en"; empty for any.
    pub language: String,
    pub sort: SortBy,
    /// Ascending instead of descending.
    pub ascending: bool,
}

fn rating_id(r: WorkRating) -> &'static str {
    match r {
        WorkRating::NotRated => "9",
        WorkRating::General => "10",
        WorkRating::Teen => "11",
        WorkRating::Mature => "12",
        WorkRating::Explicit => "13",
    }
}

fn canonical_rating_name(r: &str) -> &str {
    match r.trim() {
        "General" | "G" | "General Audiences" => "General Audiences",
        "Teen" | "T" | "Teen And Up Audiences" => "Teen And Up Audiences",
        "Mature" | "M" => "Mature",
        "Explicit" | "E" => "Explicit",
        "NotRated" | "NR" | "Not Rated" => "Not Rated",
        other => other,
    }
}

fn warning_id(w: &str) -> Option<&'static str> {
    Some(match w.trim() {
        "Choose Not To Use Archive Warnings" | "Creator Chose Not To Use Archive Warnings" => "14",
        "No Archive Warnings Apply" => "16",
        "Graphic Depictions Of Violence" => "17",
        "Major Character Death" => "18",
        "Rape/Non-Con" => "19",
        "Underage Sex" | "Underage" => "20",
        _ => return None,
    })
}

fn canonical_warning_name(w: &str) -> &str {
    match w.trim() {
        "Creator Chose Not To Use Archive Warnings" => "Choose Not To Use Archive Warnings",
        "Underage" => "Underage Sex",
        other => other,
    }
}

fn range_str(min: Option<u32>, max: Option<u32>) -> String {
    match (min, max) {
        (Some(a), Some(b)) => format!("{a}-{b}"),
        (Some(a), None) => format!(">{a}"),
        (None, Some(b)) => format!("<{b}"),
        (None, None) => String::new(),
    }
}

fn category_id(c: &str) -> Option<&'static str> {
    Some(match c {
        "F/F" => "116",
        "F/M" => "22",
        "Gen" => "21",
        "M/M" => "23",
        "Multi" => "2246",
        "Other" => "24",
        _ => return None,
    })
}

/// Percent-encodes a query value (form encoding, spaces as `+`).
pub fn encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            b' ' => out.push('+'),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Percent-encodes a URL path segment (spaces as `%20`).
fn encode_path(s: &str) -> String {
    encode(s).replace('+', "%20")
}

/// AO3 spells some characters in tag URLs with its own escapes (`/` is `*s*`, `.` is `*d*`).
pub fn tag_path(tag: &str) -> String {
    let escaped = tag.trim().replace('/', "*s*").replace('&', "*a*").replace('.', "*d*").replace('?', "*q*").replace('#', "*h*");
    // Percent-encode the rest, keeping AO3's `*` markers as they are.
    encode_path(&escaped).replace("%2A", "*")
}

impl SearchQuery {
    pub fn is_empty(&self) -> bool {
        let blank = |s: &String| s.trim().is_empty();
        blank(&self.query)
            && blank(&self.title)
            && blank(&self.creators)
            && blank(&self.fandoms)
            && blank(&self.relationships)
            && blank(&self.characters)
            && blank(&self.tags)
            && blank(&self.excluded_tags)
            && self.rating.is_none()
            && self.excluded_ratings.is_empty()
            && self.warnings.is_empty()
            && self.excluded_warnings.is_empty()
            && self.categories.is_empty()
            && self.excluded_categories.is_empty()
            && self.complete == Tri::Any
            && self.crossovers == Tri::Any
            && !self.single_chapter
            && self.words_min.is_none()
            && self.words_max.is_none()
            && blank(&self.revised_at)
            && blank(&self.date_from)
            && blank(&self.date_to)
            && self.kudos_min.is_none()
            && self.kudos_max.is_none()
            && self.hits_min.is_none()
            && self.hits_max.is_none()
            && self.bookmarks_min.is_none()
            && self.bookmarks_max.is_none()
            && self.comments_min.is_none()
            && self.comments_max.is_none()
            && blank(&self.language)
    }

    /// The `/works/search` URL for a page of results (1-based).
    pub fn url(&self, page: u32) -> String {
        let mut p: Vec<(String, String)> = Vec::new();
        let mut field = |k: &str, v: &str| p.push((format!("work_search[{k}]"), v.trim().to_string()));
        field("query", &self.query);
        field("title", &self.title);
        field("creators", &self.creators);
        field("fandom_names", &self.fandoms);
        field("relationship_names", &self.relationships);
        field("character_names", &self.characters);
        field("freeform_names", &self.tags);
        field("rating_ids", self.rating.map(rating_id).unwrap_or(""));
        field(
            "complete",
            match self.complete {
                Tri::Any => "",
                Tri::Only => "T",
                Tri::Exclude => "F",
            },
        );
        field(
            "crossover",
            match self.crossovers {
                Tri::Any => "",
                Tri::Only => "T",
                Tri::Exclude => "F",
            },
        );
        field("single_chapter", if self.single_chapter { "1" } else { "0" });
        field("word_count", &range_str(self.words_min, self.words_max));
        if !self.revised_at.trim().is_empty() {
            field("revised_at", &self.revised_at);
        }
        if !self.date_from.trim().is_empty() {
            field("date_from", &self.date_from);
        }
        if !self.date_to.trim().is_empty() {
            field("date_to", &self.date_to);
        }
        for (k, min, max) in [
            ("kudos_count", self.kudos_min, self.kudos_max),
            ("hits", self.hits_min, self.hits_max),
            ("bookmarks_count", self.bookmarks_min, self.bookmarks_max),
            ("comments_count", self.comments_min, self.comments_max),
        ] {
            let r = range_str(min, max);
            if !r.is_empty() {
                field(k, &r);
            }
        }
        field("language_id", &self.language);
        field("sort_column", self.sort.column());
        field("sort_direction", if self.ascending { "asc" } else { "desc" });
        for w in &self.warnings {
            if let Some(id) = warning_id(w) {
                p.push(("work_search[archive_warning_ids][]".into(), id.into()));
            }
        }
        for c in &self.categories {
            if let Some(id) = category_id(c) {
                p.push(("work_search[category_ids][]".into(), id.into()));
            }
        }
        let mut excluded: Vec<String> = self
            .excluded_tags
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect();
        for w in &self.excluded_warnings {
            let c = canonical_warning_name(w);
            if !c.is_empty() {
                excluded.push(c.to_string());
            }
        }
        for r in &self.excluded_ratings {
            let c = canonical_rating_name(r);
            if !c.is_empty() {
                excluded.push(c.to_string());
            }
        }
        for c in &self.excluded_categories {
            let t = c.trim();
            if !t.is_empty() {
                excluded.push(t.to_string());
            }
        }
        if !excluded.is_empty() {
            p.push(("work_search[excluded_tag_names]".into(), excluded.join(", ")));
        }
        p.push(("commit".into(), "Search".into()));
        if page > 1 {
            p.push(("page".into(), page.to_string()));
        }
        let qs: Vec<String> = p.iter().map(|(k, v)| format!("{}={}", encode(k), encode(v))).collect();
        format!("{AO3}/works/search?{}", qs.join("&"))
    }
}

/// What a followed feed is: an AO3 author, tag or collection, one story (on a forum or Royal
/// Road), or a catalogue's shelf.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum FeedKind {
    Author,
    Tag,
    Collection,
    Story,
    Shelf,
}

impl FeedKind {
    pub fn label(self) -> &'static str {
        match self {
            FeedKind::Author => "Author",
            FeedKind::Tag => "Tag",
            FeedKind::Collection => "Collection",
            FeedKind::Story => "Story",
            FeedKind::Shelf => "Shelf",
        }
    }

    /// A listing on AO3 (as opposed to a story or a catalogue's shelf).
    pub fn is_ao3(self) -> bool {
        matches!(self, FeedKind::Author | FeedKind::Tag | FeedKind::Collection)
    }
}

/// Something followed: a work listing on AO3 (an author's, a tag's or a collection's works), a
/// story, or a catalogue's shelf.
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub struct Feed {
    pub kind: FeedKind,
    /// User name (optionally `user/pseud`), tag name, or collection name; a story's or shelf's
    /// title.
    pub name: String,
    /// A story's or shelf's address.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub link: String,
    /// The catalogue a shelf is in (its start address).
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub source: String,
}

impl Feed {
    /// An AO3 author, tag or collection.
    pub fn new(kind: FeedKind, name: impl Into<String>) -> Feed {
        Feed { kind, name: name.into(), link: String::new(), source: String::new() }
    }

    /// Reads an AO3 link (`/users/x`, `/tags/x/works`, `/collections/x`) or a plain name of `kind`.
    pub fn parse(input: &str, kind: FeedKind) -> Option<Feed> {
        let s = input.trim();
        if s.is_empty() {
            return None;
        }
        if s.contains("archiveofourown.org/") || s.starts_with('/') {
            let path = s.split("archiveofourown.org").last().unwrap_or(s);
            let path = path.split(['?', '#']).next().unwrap_or("");
            let parts: Vec<&str> = path.split('/').filter(|p| !p.is_empty()).collect();
            let decode = |p: &str| unescape_tag(&percent_decode(p));
            return match parts.as_slice() {
                ["users", user, "pseuds", pseud, ..] => {
                    let (user, pseud) = (percent_decode(user), percent_decode(pseud));
                    // A user's default pseud is the user.
                    Some(Feed::new(FeedKind::Author, if user.eq_ignore_ascii_case(&pseud) { user } else { format!("{user}/{pseud}") }))
                }
                ["users", user, ..] => Some(Feed::new(FeedKind::Author, percent_decode(user))),
                ["tags", tag, ..] => Some(Feed::new(FeedKind::Tag, decode(tag))),
                ["collections", c, ..] => Some(Feed::new(FeedKind::Collection, percent_decode(c))),
                _ => None,
            };
        }
        Some(Feed::new(kind, s))
    }

    pub fn id(&self) -> String {
        let key = if self.link.is_empty() { &self.name } else { &self.link };
        format!("{}:{key}", self.kind.label().to_lowercase())
    }

    /// Newest-first listing URL for a page (1-based); a story's or shelf's own address.
    pub fn url(&self, page: u32) -> String {
        if !self.kind.is_ao3() {
            return self.link.clone();
        }
        let base = match self.kind {
            FeedKind::Author => match self.name.split_once('/') {
                Some((user, pseud)) => format!("{AO3}/users/{}/pseuds/{}/works", encode_path(user), encode_path(pseud)),
                None => format!("{AO3}/users/{}/works", encode_path(&self.name)),
            },
            FeedKind::Tag => format!("{AO3}/tags/{}/works", tag_path(&self.name)),
            FeedKind::Collection => format!("{AO3}/collections/{}/works", encode_path(&self.name)),
            FeedKind::Story | FeedKind::Shelf => unreachable!(),
        };
        if page > 1 {
            format!("{base}?page={page}")
        } else {
            base
        }
    }

    /// Filtered & sorted AO3 feed URL (sidebar Sort & Filter params) when filters/sort are active.
    pub fn filtered_url(&self, filter: &FeedFilter, page: u32) -> String {
        if !self.kind.is_ao3() || !filter.has_server_filters() {
            return self.url(page);
        }
        let mut params: Vec<(String, String)> = vec![("commit".into(), "Sort and Filter".into())];
        let base = match self.kind {
            FeedKind::Tag => {
                params.push(("tag_id".into(), tag_param(&self.name)));
                format!("{AO3}/works")
            }
            FeedKind::Author => match self.name.split_once('/') {
                Some((user, pseud)) => {
                    params.push(("user_id".into(), user.trim().to_string()));
                    params.push(("pseud_id".into(), pseud.trim().to_string()));
                    format!("{AO3}/works")
                }
                None => {
                    params.push(("user_id".into(), self.name.trim().to_string()));
                    format!("{AO3}/works")
                }
            },
            FeedKind::Collection => format!("{AO3}/collections/{}/works", encode_path(&self.name)),
            FeedKind::Story | FeedKind::Shelf => unreachable!(),
        };

        let sort_col = match filter.sort {
            SortBy::BestMatch | SortBy::Updated => "revised_at",
            other => other.column(),
        };
        params.push(("work_search[sort_column]".into(), sort_col.into()));
        match filter.complete {
            Tri::Any => {}
            Tri::Only => params.push(("work_search[complete]".into(), "T".into())),
            Tri::Exclude => params.push(("work_search[complete]".into(), "F".into())),
        }
        if let Some(r) = filter.rating {
            params.push(("include_work_search[rating_ids][]".into(), rating_id(r).into()));
        }
        if let Some(df) = timeframe_date_from(&filter.timeframe) {
            params.push(("work_search[date_from]".into(), df));
        }
        if let Some(w) = filter.words_min {
            params.push(("work_search[words_from]".into(), w.to_string()));
        }
        if let Some(w) = filter.words_max {
            params.push(("work_search[words_to]".into(), w.to_string()));
        }
        if let Some(k) = filter.kudos_min {
            params.push(("work_search[query]".into(), format!("kudos_count:>{k}")));
        }
        if !filter.include_tags.trim().is_empty() {
            params.push(("work_search[other_tag_names]".into(), filter.include_tags.trim().to_string()));
        }
        if !filter.exclude_tags.trim().is_empty() {
            params.push(("work_search[excluded_tag_names]".into(), filter.exclude_tags.trim().to_string()));
        }
        if !filter.language.trim().is_empty() {
            params.push(("work_search[language_id]".into(), filter.language.trim().to_string()));
        }
        if page > 1 {
            params.push(("page".into(), page.to_string()));
        }
        let qs: Vec<String> = params
            .iter()
            .map(|(k, v)| {
                let ev = if k == "tag_id" { encode(v).replace("%2A", "*") } else { encode(v) };
                format!("{}={ev}", encode(k))
            })
            .collect();
        format!("{base}?{}", qs.join("&"))
    }
}

/// Tag name escaped for AO3 query params (`/` -> `*s*`, etc.).
fn tag_param(tag: &str) -> String {
    tag.trim()
        .replace('/', "*s*")
        .replace('&', "*a*")
        .replace('.', "*d*")
        .replace('?', "*q*")
        .replace('#', "*h*")
}

fn timeframe_date_from(tf: &str) -> Option<String> {
    let days = match tf.trim() {
        "7d" => 7,
        "30d" => 30,
        "6m" => 180,
        "1y" => 365,
        _ => return None,
    };
    Utc::now()
        .date_naive()
        .checked_sub_days(Days::new(days))
        .map(|d| d.format("%Y-%m-%d").to_string())
}

/// Sort and filter options when browsing a followed AO3 feed.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct FeedFilter {
    pub sort: SortBy,
    pub complete: Tri,
    pub rating: Option<WorkRating>,
    /// "", "7d", "30d", "6m", "1y"
    pub timeframe: String,
    pub words_min: Option<u32>,
    pub words_max: Option<u32>,
    pub kudos_min: Option<u32>,
    pub include_tags: String,
    pub exclude_tags: String,
    pub language: String,
    pub unread_only: bool,
}

impl Default for FeedFilter {
    fn default() -> Self {
        Self {
            sort: SortBy::Updated,
            complete: Tri::Any,
            rating: None,
            timeframe: String::new(),
            words_min: None,
            words_max: None,
            kudos_min: None,
            include_tags: String::new(),
            exclude_tags: String::new(),
            language: String::new(),
            unread_only: false,
        }
    }
}

impl FeedFilter {
    pub fn has_server_filters(&self) -> bool {
        !matches!(self.sort, SortBy::BestMatch | SortBy::Updated)
            || self.complete != Tri::Any
            || self.rating.is_some()
            || !self.timeframe.trim().is_empty()
            || self.words_min.is_some()
            || self.words_max.is_some()
            || self.kudos_min.is_some()
            || !self.include_tags.trim().is_empty()
            || !self.exclude_tags.trim().is_empty()
            || !self.language.trim().is_empty()
    }
}

/// Applies `filter` locally (used for combined "All feeds" timelines and extra safeguards).
pub fn apply_local_feed_filter(works: Vec<Blurb>, filter: &FeedFilter) -> Vec<Blurb> {
    let lang = filter.language.trim().to_lowercase();
    let inc: Vec<String> = filter
        .include_tags
        .split(',')
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();
    let exc: Vec<String> = filter
        .exclude_tags
        .split(',')
        .map(|s| s.trim().to_lowercase())
        .filter(|s| !s.is_empty())
        .collect();

    let mut out: Vec<Blurb> = works
        .into_iter()
        .filter(|b| {
            let m = &b.meta;
            match filter.complete {
                Tri::Only if !m.is_complete => return false,
                Tri::Exclude if m.is_complete => return false,
                _ => {}
            }
            if let Some(r) = filter.rating {
                if m.rating != r {
                    return false;
                }
            }
            if let Some(wmin) = filter.words_min {
                if (m.stats.words as u64) < wmin as u64 {
                    return false;
                }
            }
            if let Some(wmax) = filter.words_max {
                if (m.stats.words as u64) > wmax as u64 {
                    return false;
                }
            }
            if let Some(kmin) = filter.kudos_min {
                if m.stats.kudos < kmin as u64 {
                    return false;
                }
            }
            if !lang.is_empty() && !m.language.to_lowercase().contains(&lang) {
                return false;
            }
            if !inc.is_empty() || !exc.is_empty() {
                let bag: Vec<String> = m
                    .fandoms
                    .iter()
                    .chain(m.relationships.iter())
                    .chain(m.characters.iter())
                    .chain(m.warnings.iter())
                    .chain(m.freeform_tags.iter())
                    .map(|t| t.to_lowercase())
                    .collect();
                if !inc.iter().all(|want| bag.iter().any(|t| t.contains(want))) {
                    return false;
                }
                if exc.iter().any(|ban| bag.iter().any(|t| t.contains(ban))) {
                    return false;
                }
            }
            true
        })
        .collect();

    match filter.sort {
        SortBy::Kudos => out.sort_by(|a, b| b.meta.stats.kudos.cmp(&a.meta.stats.kudos)),
        SortBy::Hits => out.sort_by(|a, b| b.meta.stats.hits.cmp(&a.meta.stats.hits)),
        SortBy::Bookmarks => out.sort_by(|a, b| b.meta.stats.bookmarks.cmp(&a.meta.stats.bookmarks)),
        SortBy::Comments => out.sort_by(|a, b| b.meta.stats.comments.cmp(&a.meta.stats.comments)),
        SortBy::Words => out.sort_by(|a, b| b.meta.stats.words.cmp(&a.meta.stats.words)),
        SortBy::Posted => out.sort_by(|a, b| b.meta.stats.published_date.cmp(&a.meta.stats.published_date)),
        SortBy::Title => out.sort_by(|a, b| a.meta.title.to_lowercase().cmp(&b.meta.title.to_lowercase())),
        SortBy::Author => out.sort_by(|a, b| {
            let aa = a.meta.authors.first().map(|s| s.to_lowercase()).unwrap_or_default();
            let ba = b.meta.authors.first().map(|s| s.to_lowercase()).unwrap_or_default();
            aa.cmp(&ba)
        }),
        SortBy::Updated | SortBy::BestMatch => {}
    }
    out
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            if let Some(v) = std::str::from_utf8(&b[i + 1..i + 3]).ok().and_then(|h| u8::from_str_radix(h, 16).ok()) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn unescape_tag(s: &str) -> String {
    s.replace("*s*", "/").replace("*a*", "&").replace("*d*", ".").replace("*q*", "?").replace("*h*", "#")
}

/// One work in a listing.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct Blurb {
    pub meta: WorkMeta,
    /// Date shown on the blurb: when the work was last updated, e.g. "09 Mar 2024".
    pub updated: String,
    /// What changes when the work does, for following; AO3 works use their date. A story's is its
    /// newest chapter.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub version: String,
    /// Where it leads, for what isn't an AO3 work.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub link: Option<ItemLink>,
}

/// What a followed item that isn't an AO3 work leads to.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ItemLink {
    /// A book in a catalogue (`catalog` is the catalogue's start address). An Atom `mime` means
    /// the book's own page, whose best copy gets downloaded.
    Book { href: String, mime: String, catalog: String },
    /// A forum story, kept in the library (its id is the item's) and brought up to date.
    Story { url: String },
    /// A page to read in the browser.
    Web { url: String },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct Listing {
    pub works: Vec<Blurb>,
    /// Total number of works, when AO3 states it.
    pub total: Option<u64>,
    pub page: u32,
    pub has_next: bool,
}

fn sel(s: &str) -> Selector {
    Selector::parse(s).expect("valid selector")
}

fn text(e: ElementRef) -> String {
    let flat: String = e.text().flat_map(str::chars).map(|c| if c.is_whitespace() { ' ' } else { c }).collect();
    Ao3Parser::collapse_whitespace(&flat).trim().to_string()
}

fn number(s: &str) -> u64 {
    s.chars().filter(|c| c.is_ascii_digit()).collect::<String>().parse().unwrap_or(0)
}

fn parse_blurb(li: ElementRef) -> Option<Blurb> {
    let mut m = WorkMeta::default();
    let id = li.value().id().and_then(|i| i.strip_prefix("work_")).map(str::to_string).or_else(|| {
        li.select(&sel("h4.heading a[href^='/works/']")).next()?.value().attr("href")?.trim_start_matches("/works/").split('/').next().map(str::to_string)
    })?;
    if id.is_empty() || !id.chars().all(|c| c.is_ascii_digit()) {
        return None;
    }
    m.id = id;
    let heading = li.select(&sel("h4.heading")).next()?;
    m.title = heading.select(&sel("a[href^='/works/']")).next().map(text).unwrap_or_else(|| "Untitled".into());
    let authors: Vec<String> = heading.select(&sel("a[rel='author']")).map(text).collect();
    m.authors = if authors.is_empty() { vec!["Anonymous".into()] } else { authors };
    m.is_restricted = heading.select(&sel("img[title='Restricted'], img[alt*='Restricted']")).next().is_some();
    m.fandoms = li.select(&sel("h5.fandoms a.tag")).map(text).collect();

    let title_of = |css: &str| li.select(&sel(css)).next().and_then(|e| e.value().attr("title")).unwrap_or("").to_string();
    m.rating = WorkRating::from_str_loose(&title_of("ul.required-tags span.rating"));
    m.categories = title_of("ul.required-tags span.category")
        .split(',')
        .map(str::trim)
        .filter(|c| !c.is_empty() && !c.eq_ignore_ascii_case("No category"))
        .map(Category::from_str_loose)
        .collect();
    m.is_complete = title_of("ul.required-tags span.iswip").eq_ignore_ascii_case("Complete Work");

    let tags = |class: &str| li.select(&sel(&format!("ul.tags li.{class} a.tag"))).map(text).collect::<Vec<_>>();
    m.warnings = tags("warnings");
    if m.warnings.is_empty() {
        let w = title_of("ul.required-tags span.warnings");
        m.warnings = w.split(',').map(str::trim).filter(|s| !s.is_empty()).map(str::to_string).collect();
    }
    m.relationships = tags("relationships");
    m.characters = tags("characters");
    m.freeform_tags = tags("freeforms");

    let part_num_re = Regex::new(r"Part\s+(\d+)").expect("regex");
    for s_li in li.select(&sel("ul.series li")) {
        if let Some(a) = s_li.select(&sel("a[href*='/series/']")).next() {
            let sid = a
                .value()
                .attr("href")
                .and_then(|h| h.split("/series/").nth(1))
                .and_then(|s| s.split(['/', '?', '#']).next())
                .filter(|s| !s.is_empty() && s.chars().all(|c| c.is_ascii_digit()))
                .map(str::to_string);
            let name = text(a);
            let full = text(s_li);
            let part = s_li
                .select(&sel("strong"))
                .next()
                .and_then(|st| text(st).trim().parse::<u32>().ok())
                .or_else(|| part_num_re.captures(&full).and_then(|c| c.get(1)).and_then(|x| x.as_str().parse().ok()))
                .unwrap_or(1);
            if !name.is_empty() || sid.is_some() {
                m.series.push(SeriesInfo {
                    id: sid,
                    name,
                    part,
                    previous_work_id: None,
                    next_work_id: None,
                });
            }
        }
    }

    if let Some(s) = li.select(&sel("blockquote.summary")).next() {
        m.summary_text = Ao3Parser::extract_paragraphs(s).join("\n\n");
        if m.summary_text.is_empty() {
            m.summary_text = text(s);
        }
    }

    let dd = |class: &str| li.select(&sel(&format!("dl.stats dd.{class}"))).next().map(text).unwrap_or_default();
    let lang = dd("language");
    if !lang.is_empty() {
        m.language = lang;
    }
    let chapters = dd("chapters");
    let (published, total) = chapters.split_once('/').unwrap_or((chapters.as_str(), "?"));
    m.stats = WorkStats {
        words: number(&dd("words")) as usize,
        chapters_published: number(published).max(1) as u32,
        chapters_total: if total.trim() == "?" || !total.chars().any(|c| c.is_ascii_digit()) {
            None
        } else {
            Some(number(total) as u32)
        },
        comments: number(&dd("comments")),
        kudos: number(&dd("kudos")),
        bookmarks: number(&dd("bookmarks")),
        hits: number(&dd("hits")),
        ..WorkStats::default()
    };
    let updated = li.select(&sel("p.datetime")).next().map(text).unwrap_or_default();
    m.stats.published_date = updated.clone();
    Some(Blurb { meta: m, updated, ..Default::default() })
}

/// Why an AO3 page that should list works can't, in reader terms.
pub fn listing_problem(html: &str) -> Option<String> {
    if html.contains("can't be filtered on") || html.contains("has not been marked common") {
        return Some("AO3 doesn't list works for this tag on its own. Use AO3's main tag for it: open the tag on AO3 and copy the link of the tag it points to.".into());
    }
    None
}

/// Parses any AO3 page that lists works as blurbs.
pub fn parse_listing(html: &str, page: u32) -> Listing {
    let doc = Html::parse_document(html);
    // Bookmark lists show the same blurbs on `li.bookmark` (their id is the bookmark's).
    let works: Vec<Blurb> = doc.select(&sel("li.work.blurb, li.bookmark.blurb")).filter_map(parse_blurb).collect();
    let count = Regex::new(r"(?i)of\s+([\d,]+)\s+(?:works?|bookmarks?)\b|([\d,]+)\s+(?:works?\s+)?found\b").expect("regex");
    let total = doc.select(&sel("h2.heading, h3.heading")).find_map(|h| {
        let t = text(h);
        count.captures(&t).and_then(|c| c.get(1).or_else(|| c.get(2))).map(|m| number(m.as_str()))
    });
    let total = total.or_else(|| if works.is_empty() { Some(0) } else { None });
    let has_next = doc.select(&sel("ol.pagination li.next a[href]")).next().is_some();
    Listing { works, total, page: page.max(1), has_next }
}

/// Full AO3 series page (`/series/:id`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
pub struct SeriesPage {
    pub id: String,
    pub title: String,
    pub creators: Vec<String>,
    pub description: String,
    pub notes: String,
    pub words: usize,
    pub work_count: usize,
    pub is_complete: bool,
    pub bookmarks: u64,
    pub listing: Listing,
}

/// Parses an AO3 `/series/:id` page into metadata + ordered work blurbs.
pub fn parse_series_page(html: &str, series_id: &str, page: u32) -> SeriesPage {
    let doc = Html::parse_document(html);
    let listing = parse_listing(html, page);
    let title = doc
        .select(&sel("h2.heading"))
        .next()
        .map(text)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| format!("Series #{series_id}"));
    let creators: Vec<String> = doc
        .select(&sel("dl.series.meta a[rel='author']"))
        .map(text)
        .filter(|s| !s.is_empty())
        .collect();

    let mut description = String::new();
    let mut notes = String::new();
    let mut is_complete = false;
    let mut words = 0usize;
    let mut work_count = 0usize;
    let mut bookmarks = 0u64;

    let dt_sel = sel("dl.series.meta dt, dl.stats dt");
    for dt in doc.select(&dt_sel) {
        let label = text(dt).to_lowercase();
        let mut sib = dt.next_sibling();
        let mut dd = None;
        while let Some(node) = sib {
            if let Some(el) = ElementRef::wrap(node) {
                if el.value().name() == "dd" {
                    dd = Some(el);
                    break;
                }
            }
            sib = node.next_sibling();
        }
        let Some(dd) = dd else { continue };
        if label.starts_with("description") {
            let target = dd.select(&sel("blockquote.userstuff")).next().unwrap_or(dd);
            let p = Ao3Parser::extract_paragraphs(target).join("\n\n");
            description = if p.is_empty() { text(target) } else { p };
        } else if label.starts_with("notes") {
            let target = dd.select(&sel("blockquote.userstuff")).next().unwrap_or(dd);
            let p = Ao3Parser::extract_paragraphs(target).join("\n\n");
            notes = if p.is_empty() { text(target) } else { p };
        } else if label.starts_with("complete") {
            is_complete = text(dd).eq_ignore_ascii_case("yes");
        } else if label.starts_with("words") {
            words = number(&text(dd)) as usize;
        } else if label.starts_with("works") {
            work_count = number(&text(dd)) as usize;
        } else if label.starts_with("bookmarks") {
            bookmarks = number(&text(dd));
        }
    }

    if words == 0 {
        if let Some(w) = doc.select(&sel("dl.stats dd.words")).next() {
            words = number(&text(w)) as usize;
        }
    }
    if work_count == 0 {
        if let Some(w) = doc.select(&sel("dl.stats dd.works")).next() {
            work_count = number(&text(w)) as usize;
        }
    }
    if bookmarks == 0 {
        if let Some(b) = doc.select(&sel("dl.stats dd.bookmarks")).next() {
            bookmarks = number(&text(b));
        }
    }
    if !is_complete {
        if let Some(c) = doc.select(&sel("dl.stats dd.complete")).next() {
            is_complete = text(c).eq_ignore_ascii_case("yes");
        }
    }
    if work_count == 0 {
        work_count = listing.total.unwrap_or(listing.works.len() as u64) as usize;
    }

    SeriesPage {
        id: series_id.to_string(),
        title,
        creators,
        description,
        notes,
        words,
        work_count,
        is_complete,
        bookmarks,
        listing,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PAGE: &str = r##"<html><body><div id="main">
<h3 class="heading">1 - 2 of 1,234 Works found</h3>
<ol class="work index group">
<li id="work_111" class="work blurb group" role="article">
  <div class="header module">
    <h4 class="heading"><a href="/works/111">Golden Hour</a> by <a rel="author" href="/users/ana/pseuds/ana">ana</a>, <a rel="author" href="/users/bo/pseuds/bo">bo</a>
      <img alt="(Restricted)" title="Restricted" src="/images/lockblue.png"></h4>
    <h5 class="fandoms heading"><span class="landmark">Fandoms:</span> <a class="tag" href="/tags/Harry%20Potter/works">Harry Potter - J. K. Rowling</a></h5>
    <ul class="required-tags">
      <li><a><span class="rating-teen rating" title="Teen And Up Audiences"><span class="text">Teen</span></span></a></li>
      <li><a><span class="warning-no warnings" title="No Archive Warnings Apply"><span class="text">No warnings</span></span></a></li>
      <li><a><span class="category-het category" title="F/M, Gen"><span class="text">F/M</span></span></a></li>
      <li><a><span class="complete-no iswip" title="Work in Progress"><span class="text">WIP</span></span></a></li>
    </ul>
    <p class="datetime">09 Mar 2024</p>
  </div>
  <ul class="tags commas">
    <li class="warnings"><strong><a class="tag" href="#">No Archive Warnings Apply</a></strong></li>
    <li class="relationships"><a class="tag" href="#">Hermione Granger/Harry Potter</a></li>
    <li class="characters"><a class="tag" href="#">Harry Potter</a></li>
    <li class="freeforms"><a class="tag" href="#">Fluff</a></li>
  </ul>
  <blockquote class="userstuff summary"><p>They <em>finally</em> talk.</p><p>Second line.</p></blockquote>
  <dl class="stats">
    <dt class="language">Language:</dt><dd class="language" lang="en">English</dd>
    <dt class="words">Words:</dt><dd class="words">12,345</dd>
    <dt class="chapters">Chapters:</dt><dd class="chapters"><a href="/works/111/chapters/9">3</a>/?</dd>
    <dt class="comments">Comments:</dt><dd class="comments"><a href="#">45</a></dd>
    <dt class="kudos">Kudos:</dt><dd class="kudos"><a href="#">1,678</a></dd>
    <dt class="bookmarks">Bookmarks:</dt><dd class="bookmarks"><a href="#">90</a></dd>
    <dt class="hits">Hits:</dt><dd class="hits">23,456</dd>
  </dl>
</li>
<li id="work_222" class="work blurb group" role="article">
  <div class="header module">
    <h4 class="heading"><a href="/works/222">Untold</a> by Anonymous</h4>
    <ul class="required-tags">
      <li><a><span class="rating-explicit rating" title="Explicit"></span></a></li>
      <li><a><span class="complete-yes iswip" title="Complete Work"></span></a></li>
    </ul>
    <p class="datetime">01 Jan 2020</p>
  </div>
  <dl class="stats"><dd class="words">900</dd><dd class="chapters">1/1</dd></dl>
</li>
</ol>
<ol class="pagination actions"><li class="previous"><span class="disabled">Previous</span></li><li class="next"><a rel="next" href="/works/search?page=2">Next</a></li></ol>
</div></body></html>"##;

    #[test]
    fn blurbs_and_paging() {
        let l = parse_listing(PAGE, 1);
        assert_eq!(l.total, Some(1234));
        assert!(l.has_next);
        assert_eq!(l.works.len(), 2);
        let w = &l.works[0].meta;
        assert_eq!(w.id, "111");
        assert_eq!(w.title, "Golden Hour");
        assert_eq!(w.authors, vec!["ana", "bo"]);
        assert!(w.is_restricted);
        assert_eq!(w.fandoms, vec!["Harry Potter - J. K. Rowling"]);
        assert_eq!(w.rating, WorkRating::Teen);
        assert_eq!(w.categories, vec![Category::FM, Category::Gen]);
        assert_eq!(w.warnings, vec!["No Archive Warnings Apply"]);
        assert_eq!(w.relationships, vec!["Hermione Granger/Harry Potter"]);
        assert_eq!(w.freeform_tags, vec!["Fluff"]);
        assert_eq!(w.summary_text, "They *finally* talk.\n\nSecond line.");
        assert_eq!((w.stats.words, w.stats.chapters_published, w.stats.chapters_total), (12345, 3, None));
        assert_eq!((w.stats.kudos, w.stats.hits, w.stats.comments, w.stats.bookmarks), (1678, 23456, 45, 90));
        assert!(!w.is_complete);
        assert_eq!(l.works[0].updated, "09 Mar 2024");
        let anon = &l.works[1].meta;
        assert_eq!(anon.authors, vec!["Anonymous"]);
        assert!(anon.is_complete);
        assert_eq!(anon.stats.chapters_total, Some(1));
    }

    #[test]
    fn empty_results() {
        let l = parse_listing("<h3 class=\"heading\">0 Found</h3><p>No results found.</p>", 1);
        assert!(l.works.is_empty());
        assert_eq!(l.total, Some(0));
        assert!(!l.has_next);
    }

    #[test]
    fn search_url() {
        let q = SearchQuery {
            query: "time travel".into(),
            relationships: "Hermione Granger/Harry Potter".into(),
            rating: Some(WorkRating::Teen),
            categories: vec!["F/M".into()],
            complete: Tri::Only,
            words_min: Some(10000),
            sort: SortBy::Kudos,
            ..Default::default()
        };
        let u = q.url(2);
        assert!(u.starts_with("https://archiveofourown.org/works/search?"));
        assert!(u.contains("work_search%5Bquery%5D=time+travel"));
        assert!(u.contains("work_search%5Brelationship_names%5D=Hermione+Granger%2FHarry+Potter"));
        assert!(u.contains("work_search%5Brating_ids%5D=11"));
        assert!(u.contains("work_search%5Bcategory_ids%5D%5B%5D=22"));
        assert!(u.contains("work_search%5Bcomplete%5D=T"));
        assert!(u.contains("work_search%5Bword_count%5D=%3E10000"));
        assert!(u.contains("work_search%5Bsort_column%5D=kudos_count"));
        assert!(u.ends_with("&page=2"));
    }

    #[test]
    fn feeds() {
        let tag = Feed::new(FeedKind::Tag, "Hermione Granger/Harry Potter");
        assert_eq!(tag.url(1), "https://archiveofourown.org/tags/Hermione%20Granger*s*Harry%20Potter/works");
        let dotted = Feed::new(FeedKind::Tag, "Harry Potter - J. K. Rowling");
        assert_eq!(dotted.url(2), "https://archiveofourown.org/tags/Harry%20Potter%20-%20J*d*%20K*d*%20Rowling/works?page=2");
        let parsed = Feed::parse("https://archiveofourown.org/tags/Hermione%20Granger*s*Harry%20Potter/works?page=3", FeedKind::Author).unwrap();
        assert_eq!(parsed, tag);
        assert_eq!(Feed::parse("archiveofourown.org/users/ana/pseuds/Ana2/works", FeedKind::Tag).unwrap().name, "ana/Ana2");
        assert_eq!(Feed::parse("https://archiveofourown.org/collections/hp_harmony", FeedKind::Tag).unwrap(), Feed::new(FeedKind::Collection, "hp_harmony"));
        assert_eq!(Feed::parse("someone", FeedKind::Author).unwrap().url(1), "https://archiveofourown.org/users/someone/works");
        assert_eq!(Feed::parse("https://archiveofourown.org/users/ana/pseuds/ana/works", FeedKind::Tag).unwrap().name, "ana");
        let plus = Feed::parse("https://archiveofourown.org/tags/C++%20Programming/works", FeedKind::Author).unwrap();
        assert_eq!(plus.name, "C++ Programming");
        assert_eq!(plus.url(1), "https://archiveofourown.org/tags/C%2B%2B%20Programming/works");
        assert!(listing_problem("<p>This tag has not been marked common and can't be filtered on (yet).</p>").is_some());
    }

    #[test]
    fn bookmark_lists_read_like_work_lists() {
        let page = r##"<html><body><ol class="bookmark index group">
<li id="bookmark_9001" class="bookmark blurb group" role="article">
  <div class="header module"><h4 class="heading"><a href="/works/555">Kept</a> by <a rel="author" href="/users/x/pseuds/x">x</a></h4></div>
</li>
<li id="bookmark_9002" class="bookmark blurb group" role="article">
  <div class="header module"><h4 class="heading"><a href="/series/7">A series</a></h4></div>
</li></ol>
<ol class="pagination actions"><li class="next"><a href="?page=2">Next</a></li></ol></body></html>"##;
        let l = parse_listing(page, 1);
        assert_eq!(l.works.len(), 1, "series bookmarks are skipped");
        assert_eq!(l.works[0].meta.id, "555");
        assert_eq!(l.works[0].meta.title, "Kept");
        assert!(l.has_next);
    }

    #[test]
    fn expanded_search_filters_and_counts() {
        let q: SearchQuery = serde_json::from_str(r#"{"query":"magic"}"#).unwrap();
        assert_eq!(q.query, "magic");
        assert!(!q.is_empty());

        let q = SearchQuery {
            warnings: vec!["No Archive Warnings Apply".into()],
            excluded_warnings: vec!["Major Character Death".into()],
            excluded_ratings: vec!["Explicit".into()],
            excluded_tags: "Unhappy Ending, Angst".into(),
            excluded_categories: vec!["Multi".into()],
            revised_at: "< 1 month ago".into(),
            kudos_min: Some(100),
            hits_max: Some(50000),
            ..Default::default()
        };
        assert!(!q.is_empty());
        let u = q.url(1);
        assert!(u.contains("work_search%5Barchive_warning_ids%5D%5B%5D=16"));
        assert!(u.contains("work_search%5Bkudos_count%5D=%3E100"));
        assert!(u.contains("work_search%5Bhits%5D=%3C50000"));
        assert!(u.contains("work_search%5Brevised_at%5D=%3C+1+month+ago"));
        assert!(u.contains("work_search%5Bexcluded_tag_names%5D=Unhappy+Ending%2C+Angst%2C+Major+Character+Death%2C+Explicit%2C+Multi"));

        let found_heading = parse_listing(r#"<h3 class="heading">1,234 Found</h3><ol class="work index group"><li id="work_9" class="work blurb"><h4 class="heading"><a href="/works/9">A</a></h4><dl class="stats"><dd class="chapters">1/1,200</dd></dl></li></ol>"#, 1);
        assert_eq!(found_heading.total, Some(1234));
        assert_eq!(found_heading.works[0].meta.stats.chapters_total, Some(1200));

        let bm_heading = parse_listing(r#"<h2 class="heading">1 - 20 of 55 Bookmarks</h2><ol class="bookmark index group"><li id="bookmark_1" class="bookmark blurb"><h4 class="heading"><a href="/works/1">B</a></h4></li></ol>"#, 1);
        assert_eq!(bm_heading.total, Some(55));
    }

    #[test]
    fn blurb_series_series_page_and_filtered_feed_urls() {
        let html = r#"<html><body>
          <h2 class="heading">Winter Anthology</h2>
          <dl class="series meta group">
            <dt>Creator:</dt><dd><a rel="author" href="/users/ana/pseuds/ana">ana</a></dd>
            <dt>Description:</dt><dd><blockquote class="userstuff"><p>Cozy winter stories.</p></blockquote></dd>
            <dt>Notes:</dt><dd><blockquote class="userstuff"><p>Standalone friendly.</p></blockquote></dd>
            <dt>Stats:</dt><dd><dl class="stats">
              <dt>Words:</dt><dd>15,400</dd>
              <dt>Works:</dt><dd>2</dd>
              <dt>Complete:</dt><dd>Yes</dd>
              <dt>Bookmarks:</dt><dd>42</dd>
            </dl></dd>
          </dl>
          <ul class="series work index group">
            <li id="work_101" class="work blurb group">
              <div class="header module"><h4 class="heading"><a href="/works/101">First Snow</a></h4></div>
              <ul class="series"><li>Part <strong>1</strong> of <a href="/series/800334">Winter Anthology</a></li></ul>
              <dl class="stats"><dd class="words">5,400</dd><dd class="chapters">1/1</dd></dl>
            </li>
          </ul>
        </body></html>"#;
        let sp = parse_series_page(html, "800334", 1);
        assert_eq!(sp.title, "Winter Anthology");
        assert_eq!(sp.creators, vec!["ana"]);
        assert_eq!(sp.description, "Cozy winter stories.");
        assert_eq!(sp.notes, "Standalone friendly.");
        assert_eq!(sp.words, 15400);
        assert_eq!(sp.work_count, 2);
        assert!(sp.is_complete);
        assert_eq!(sp.bookmarks, 42);
        assert_eq!(sp.listing.works.len(), 1);
        assert_eq!(sp.listing.works[0].meta.series.len(), 1);
        assert_eq!(sp.listing.works[0].meta.series[0].id.as_deref(), Some("800334"));
        assert_eq!(sp.listing.works[0].meta.series[0].part, 1);

        let tag_feed = Feed::new(FeedKind::Tag, "Hermione Granger/Harry Potter");
        let default_filter = FeedFilter::default();
        assert_eq!(tag_feed.filtered_url(&default_filter, 1), tag_feed.url(1));

        let hot_filter = FeedFilter {
            sort: SortBy::Kudos,
            complete: Tri::Only,
            timeframe: "30d".into(),
            rating: Some(WorkRating::Teen),
            words_min: Some(5000),
            kudos_min: Some(500),
            ..Default::default()
        };
        let u_tag = tag_feed.filtered_url(&hot_filter, 2);
        assert!(u_tag.starts_with("https://archiveofourown.org/works?"));
        assert!(u_tag.contains("tag_id=Hermione+Granger*s*Harry+Potter"));
        assert!(u_tag.contains("work_search%5Bsort_column%5D=kudos_count"));
        assert!(u_tag.contains("work_search%5Bcomplete%5D=T"));
        assert!(u_tag.contains("include_work_search%5Brating_ids%5D%5B%5D=11"));
        assert!(u_tag.contains("work_search%5Bdate_from%5D="));
        assert!(u_tag.contains("work_search%5Bwords_from%5D=5000"));
        assert!(u_tag.contains("work_search%5Bquery%5D=kudos_count%3A%3E500"));
        assert!(u_tag.ends_with("&page=2"));

        let mut w1 = sp.listing.works[0].clone();
        w1.meta.stats.kudos = 100;
        w1.meta.is_complete = true;
        let mut w2 = w1.clone();
        w2.meta.id = "102".into();
        w2.meta.stats.kudos = 900;
        w2.meta.is_complete = true;
        let sorted = apply_local_feed_filter(
            vec![w1, w2],
            &FeedFilter { sort: SortBy::Kudos, kudos_min: Some(500), complete: Tri::Only, ..Default::default() },
        );
        assert_eq!(sorted.len(), 1);
        assert_eq!(sorted[0].meta.id, "102");

        let author_feed = Feed::new(FeedKind::Author, "ana/Pen");
        let u_auth = author_feed.filtered_url(&FeedFilter { sort: SortBy::Bookmarks, ..Default::default() }, 1);
        assert!(u_auth.contains("user_id=ana"));
        assert!(u_auth.contains("pseud_id=Pen"));
        assert!(u_auth.contains("work_search%5Bsort_column%5D=bookmarks_count"));

        let col_feed = Feed::new(FeedKind::Collection, "yuletide");
        let u_col = col_feed.filtered_url(&FeedFilter { sort: SortBy::Hits, ..Default::default() }, 1);
        assert!(u_col.starts_with("https://archiveofourown.org/collections/yuletide/works?"));
        assert!(u_col.contains("work_search%5Bsort_column%5D=hits"));
    }
}
