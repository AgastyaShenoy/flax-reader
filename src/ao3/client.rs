use crate::ao3::comments::{comment_form, parse_comments, CommentPage};
use crate::ao3::models::{UserSession, Work, WorkMeta};
use crate::ao3::parser::Ao3Parser;
use crate::ao3::search::{listing_problem, parse_listing, parse_series_page, Feed, FeedFilter, Listing, SearchQuery, SeriesPage};
use std::time::Duration;
use ureq::http::Uri;
use ureq::{Agent, Cookie, ResponseExt};

const AO3_BASE_URL: &str = "https://archiveofourown.org";

/// Full-work pages of very long works run to several MB of HTML; ureq's default cap is 10 MB.
const MAX_BODY_BYTES: u64 = 64 * 1024 * 1024;

const SESSION_COOKIE: &str = "_otwarchive_session";
const REMEMBER_COOKIE: &str = "remember_user_token";

/// Explains an unexpected AO3 response in reader terms.
fn unavailable_message(status: u16) -> String {
    match status {
        418 | 500..=599 => format!(
            "AO3 isn't answering requests right now (HTTP {status}). It may be down for maintenance; check archiveofourown.org in a browser and try again later."
        ),
        _ => format!("AO3 returned an unexpected response (HTTP {status})."),
    }
}

/// Formats an unexpected HTTP response from AO3, distinguishing anti-bot waiting-room 429s
/// from ordinary rate limits.
fn ao3_error(status: u16, body: &str) -> String {
    match status {
        404 => "AO3 couldn't find that page (404).".to_string(),
        429 => {
            let lower = body.to_lowercase();
            if lower.contains("bot servers") || lower.contains("not a robot") || lower.contains("waiting room") {
                "AO3's anti-bot servers are currently overloaded (HTTP 429). Wait a little while and try again, turn off any VPN/proxy, or download the EPUB/HTML in your browser and import it.".to_string()
            } else {
                "AO3 rate limit reached (HTTP 429). Please wait a few moments before trying again.".to_string()
            }
        }
        _ => unavailable_message(status),
    }
}

fn is_named_cookie_input(s: &str) -> bool {
    const KNOWN: [&str; 6] = [
        SESSION_COOKIE,
        REMEMBER_COOKIE,
        "_otw_session",
        "_otw_remember_me",
        "user_credentials",
        "cf_clearance",
    ];
    s.split(';').any(|part| {
        let p = part.trim();
        if let Some((name, val)) = p.split_once('=') {
            let n = name.trim();
            let v = val.trim();
            !v.trim_matches('=').is_empty()
                && (KNOWN.contains(&n)
                    || (s.contains(';') && n.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')))
        } else {
            false
        }
    })
}

/// Blocking AO3 client. Call it from a worker thread, never from the UI thread.
/// Clones share one connection pool and cookie jar.
#[derive(Clone)]
pub struct Ao3Client {
    agent: Agent,
}

impl Ao3Client {
    pub fn new(session: Option<&UserSession>) -> Self {
        let agent: Agent = Agent::config_builder()
            // The app names itself, as it does to every site (never a browser's name).
            .user_agent(crate::sources::user_agent())
            .max_redirects(10)
            .http_status_as_error(false)
            .timeout_connect(Some(Duration::from_secs(20)))
            .timeout_recv_response(Some(Duration::from_secs(60)))
            .build()
            .into();
        let client = Self { agent };

        // Always set view_adult cookie so adult confirmation doesn't block requests
        client.set_cookie("view_adult", "true");

        // If session has cookies, restore them
        if let Some(sess) = session {
            if let Some(cookie_val) = &sess.session_cookie {
                client.restore_cookie(SESSION_COOKIE, cookie_val);
            }
            if let Some(remember) = &sess.remember_token {
                client.restore_cookie(REMEMBER_COOKIE, remember);
            }
        }

        client
    }

    /// Accepts either a bare cookie value or a full `name=value; ...` cookie string.
    fn restore_cookie(&self, name: &str, value: &str) {
        if value.is_empty() {
            return;
        }
        if is_named_cookie_input(value) {
            self.apply_cookie_pairs(value);
        } else {
            self.set_cookie(name, value);
        }
    }

    fn apply_cookie_pairs(&self, cookie_str: &str) {
        for part in cookie_str.split(';') {
            let p = part.trim();
            if let Some((name, val)) = p.split_once('=') {
                let n = name.trim();
                let v = val.trim();
                if n.is_empty()
                    || v.is_empty()
                    || matches!(n.to_ascii_lowercase().as_str(), "domain" | "path" | "expires" | "max-age" | "samesite")
                {
                    continue;
                }
                self.set_cookie(n, v);
            }
        }
    }

    fn add_cookie_str(&self, cookie_str: &str) {
        let uri = Uri::from_static(AO3_BASE_URL);
        if let Ok(cookie) = Cookie::parse(cookie_str.to_string(), &uri) {
            let _ = self.agent.cookie_jar_lock().insert(cookie, &uri);
        }
    }

    /// Set session cookie manually (e.g. from user input)
    pub fn set_cookie(&self, name: &str, value: &str) {
        self.add_cookie_str(&format!("{name}={value}; Domain=.archiveofourown.org; Path=/"));
    }

    /// Applies user-supplied cookie input (either `name=value; ...` pairs or a bare token value)
    /// and returns `(session_cookie, remember_token)`.
    pub fn apply_cookie_input(&self, input: &str) -> (Option<String>, Option<String>) {
        let trimmed = input.trim();
        if trimmed.is_empty() {
            return (None, None);
        }
        if is_named_cookie_input(trimmed) {
            self.apply_cookie_pairs(trimmed);
        } else {
            self.set_cookie(REMEMBER_COOKIE, trimmed);
            self.set_cookie(SESSION_COOKIE, trimmed);
        }
        (self.cookie_value(SESSION_COOKIE), self.cookie_value(REMEMBER_COOKIE))
    }

    fn cookie_value(&self, name: &str) -> Option<String> {
        let jar = self.agent.cookie_jar_lock();
        let value = jar.iter().find(|c| c.name() == name).map(|c| c.value().to_string());
        value
    }

    /// GET a page and return (status, final URL, body).
    fn get_page(&self, url: &str) -> Result<(u16, String, String), ureq::Error> {
        let mut resp = self.agent.get(url).call()?;
        let status = resp.status().as_u16();
        let final_url = resp.get_uri().to_string();
        let body = resp.body_mut().with_config().limit(MAX_BODY_BYTES).read_to_string()?;
        Ok((status, final_url, body))
    }

    /// Login to AO3 with username and password
    pub fn login(&self, username: &str, password: &str) -> Result<UserSession, String> {
        let login_url = format!("{AO3_BASE_URL}/users/login");

        // 1. Fetch login page to get authenticity token
        let (status, _, html_text) = self
            .get_page(&login_url)
            .map_err(|e| format!("Failed to reach AO3 login page: {e}"))?;
        if !(200..300).contains(&status) {
            return Err(ao3_error(status, &html_text));
        }

        let token = {
            let doc = scraper::Html::parse_document(&html_text);
            Ao3Parser::extract_authenticity_token(&doc)
                .ok_or_else(|| "Could not locate CSRF authenticity token on login page".to_string())?
        };

        // 2. Submit credentials
        let params = [
            ("authenticity_token", token.as_str()),
            ("user[login]", username),
            ("user[password]", password),
            ("user[remember_me]", "1"),
            ("commit", "Log In"),
        ];

        let mut post_resp = self
            .agent
            .post(&login_url)
            .send_form(params)
            .map_err(|e| format!("Login request failed: {e}"))?;

        let post_status = post_resp.status().as_u16();
        let final_url = post_resp.get_uri().to_string();
        let body = post_resp
            .body_mut()
            .with_config()
            .limit(MAX_BODY_BYTES)
            .read_to_string()
            .map_err(|e| format!("Failed to read login response: {e}"))?;
        if post_status == 429 || post_status >= 500 || post_status == 418 {
            return Err(ao3_error(post_status, &body));
        }

        if body.contains("The password or user name you entered doesn't match")
            || body.contains("Invalid user name or password")
            || body.contains("The password you entered is incorrect")
        {
            return Err("Invalid username or password. Please verify your AO3 credentials.".to_string());
        }

        // Check if greeting or user profile is accessible (never treat echoed form input as proof).
        let doc = scraper::Html::parse_document(&body);
        let parsed_user = Ao3Parser::logged_in_user(&doc);
        let session_cookie = self.cookie_value(SESSION_COOKIE);
        let remember_token = self.cookie_value(REMEMBER_COOKIE);
        let has_cookie = session_cookie.is_some() || remember_token.is_some();
        let logged_in = parsed_user.is_some()
            || (has_cookie
                && (final_url.contains("/users/") || body.contains("Log Out"))
                && !final_url.contains("/users/login"));

        if logged_in {
            let canonical_user = parsed_user.unwrap_or_else(|| username.to_string());
            // Hand the session cookies back so they can be persisted and restored next launch.
            Ok(UserSession {
                username: Some(canonical_user),
                session_cookie,
                remember_token,
                is_logged_in: true,
            })
        } else {
            Err("Login attempt did not complete successfully. AO3 may have presented a captcha or security verification.".to_string())
        }
    }

    /// Which AO3 user the current cookies belong to (None for a guest session).
    pub fn current_user(&self) -> Result<Option<String>, String> {
        let (status, _, body) = self.get_page(AO3_BASE_URL).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }
        let doc = scraper::Html::parse_document(&body);
        Ok(Ao3Parser::logged_in_user(&doc))
    }

    /// Fetch a full work by ID or URL
    pub fn fetch_work(&self, work_id_or_url: &str) -> Result<Work, String> {
        let work_id = Ao3Parser::extract_work_id(work_id_or_url)
            .ok_or_else(|| format!("Invalid AO3 Work ID or URL: '{work_id_or_url}'"))?;

        let full_url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true&view_full_work=true");

        let (status, _, body) = self
            .get_page(&full_url)
            .map_err(|e| format!("Failed to download work from AO3: {e}"))?;

        if status == 404 {
            return Err(format!("Work #{work_id} was not found on AO3 (404). It might have been deleted."));
        } else if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }

        Ao3Parser::parse_work(&body, &work_id)
    }

    /// A work's details (title, authors, tags, summary, stats) from its first page, without
    /// downloading the whole text: the preview shown for a pasted link.
    pub fn work_meta(&self, work_id_or_url: &str) -> Result<WorkMeta, String> {
        let work_id = Ao3Parser::extract_work_id(work_id_or_url)
            .ok_or_else(|| format!("Invalid AO3 Work ID or URL: '{work_id_or_url}'"))?;
        let url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true");
        let (status, _, body) = self.get_page(&url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        match status {
            200..=299 => {}
            404 => return Err(format!("Work #{work_id} was not found on AO3 (404). It might have been deleted.")),
            _ => return Err(ao3_error(status, &body)),
        }
        let doc = scraper::Html::parse_document(&body);
        if Ao3Parser::is_restricted_page(&doc) {
            return Err("This work is restricted to registered AO3 users. Sign in to AO3 under Account to read it.".to_string());
        }
        let meta = Ao3Parser::parse_metadata(&doc, &work_id);
        if meta.title.trim().is_empty() {
            return Err("AO3's page for this work didn't show its details. It may be hidden, or need you to sign in.".to_string());
        }
        Ok(meta)
    }

    /// One page of a URL that lists works (search results, or a tag, author or collection).
    fn listing(&self, url: &str, page: u32) -> Result<Listing, String> {
        let (status, _, body) = self.get_page(url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        match status {
            200..=299 => match listing_problem(&body) {
                Some(problem) => Err(problem),
                None => Ok(parse_listing(&body, page)),
            },
            404 => Err("AO3 couldn't find that page (404). Check the name or link.".to_string()),
            _ => Err(ao3_error(status, &body)),
        }
    }

    /// Runs a work search; `page` is 1-based.
    pub fn search(&self, query: &SearchQuery, page: u32) -> Result<Listing, String> {
        self.listing(&query.url(page), page)
    }

    /// Newest works of an author, tag or collection; `page` is 1-based.
    pub fn feed(&self, feed: &Feed, page: u32) -> Result<Listing, String> {
        self.listing(&feed.url(page), page)
    }

    /// Works of a followed AO3 feed with sort and filter options; `page` is 1-based.
    pub fn feed_filtered(&self, feed: &Feed, filter: &FeedFilter, page: u32) -> Result<Listing, String> {
        let mut list = self.listing(&feed.filtered_url(filter, page), page)?;
        if let Some(k) = filter.kudos_min {
            list.works.retain(|b| b.meta.stats.kudos >= k as u64);
        }
        Ok(list)
    }

    /// Series metadata and ordered list of works on `/series/:id`.
    pub fn series(&self, series_id: &str, page: u32) -> Result<SeriesPage, String> {
        let sid = series_id.trim();
        let url = format!("{AO3_BASE_URL}/series/{sid}?view_adult=true&page={}", page.max(1));
        let (status, _, body) = self.get_page(&url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        match status {
            200..=299 => Ok(parse_series_page(&body, sid, page)),
            404 => Err(format!("Series #{sid} was not found on AO3 (404).")),
            _ => Err(ao3_error(status, &body)),
        }
    }

    /// Marks a work as "Marked for Later" on the signed-in AO3 account.
    pub fn mark_for_later(&self, work_id: &str) -> Result<String, String> {
        let work_url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true");
        let (status, final_url, body) = self
            .get_page(&work_url)
            .map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        if final_url.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        if status == 404 {
            return Err(format!("Work #{work_id} was not found on AO3 (404)."));
        } else if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }
        let doc = scraper::Html::parse_document(&body);
        if Ao3Parser::logged_in_user(&doc).is_none() {
            return Err("Sign in to AO3 under Accounts to mark works on your AO3 account.".to_string());
        }
        let token = Ao3Parser::extract_authenticity_token(&doc).unwrap_or_default();
        let plan = plan_mark_for_later(&body, work_id, &token);
        match plan {
            MarkLaterPlan::AlreadyMarked => return Ok("Already Marked for Later on AO3.".to_string()),
            MarkLaterPlan::Get(url) => {
                let (st, fin, resp_body) = self.get_page(&url).map_err(|e| format!("Failed to mark for later on AO3: {e}"))?;
                if fin.contains("/users/login") {
                    return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
                }
                if (200..400).contains(&st) {
                    return Ok("Marked for Later on AO3.".to_string());
                }
                if matches!(st, 404 | 405 | 422) && !token.is_empty() {
                    // Fallback to POST if AO3 requires a form POST here.
                    let post_url = format!("{AO3_BASE_URL}/works/{work_id}/mark_for_later");
                    let mut r = self
                        .agent
                        .post(&post_url)
                        .send_form([("authenticity_token", token.as_str())])
                        .map_err(|e| format!("Failed to mark for later on AO3: {e}"))?;
                    let pst = r.status().as_u16();
                    let pbody = r.body_mut().with_config().limit(256 * 1024).read_to_string().unwrap_or_default();
                    if (200..400).contains(&pst) {
                        return Ok("Marked for Later on AO3.".to_string());
                    }
                    return Err(ao3_error(pst, &pbody));
                }
                return Err(ao3_error(st, &resp_body));
            }
            MarkLaterPlan::Post(url, fields) => {
                let mut r = self
                    .agent
                    .post(&url)
                    .send_form(fields.iter().map(|(k, v)| (k.as_str(), v.as_str())))
                    .map_err(|e| format!("Failed to mark for later on AO3: {e}"))?;
                let pst = r.status().as_u16();
                let fin = r.get_uri().to_string();
                let pbody = r.body_mut().with_config().limit(256 * 1024).read_to_string().unwrap_or_default();
                if fin.contains("/users/login") {
                    return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
                }
                if (200..400).contains(&pst) {
                    return Ok("Marked for Later on AO3.".to_string());
                }
                return Err(ao3_error(pst, &pbody));
            }
        }
    }

    /// Creates or updates a bookmark for `work_id` on the signed-in AO3 account.
    pub fn bookmark_work(&self, work_id: &str, notes: &str, tags: &str, private: bool, rec: bool) -> Result<String, String> {
        let work_url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true");
        let (status, final_url, body) = self
            .get_page(&work_url)
            .map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        if final_url.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        if status == 404 {
            return Err(format!("Work #{work_id} was not found on AO3 (404)."));
        } else if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }
        {
            let doc = scraper::Html::parse_document(&body);
            if Ao3Parser::logged_in_user(&doc).is_none() {
                return Err("Sign in to AO3 under Accounts to save bookmarks on your AO3 account.".to_string());
            }
        }

        let form_spec = if let Some(f) = extract_bookmark_form(&body, work_id, notes, tags, private, rec) {
            f
        } else {
            let new_url = format!("{AO3_BASE_URL}/works/{work_id}/bookmarks/new");
            let (st2, fin2, body2) = self.get_page(&new_url).map_err(|e| format!("Couldn't load AO3 bookmark form: {e}"))?;
            if fin2.contains("/users/login") {
                return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
            }
            if !(200..300).contains(&st2) {
                return Err(ao3_error(st2, &body2));
            }
            extract_bookmark_form(&body2, work_id, notes, tags, private, rec)
                .ok_or_else(|| "Couldn't locate AO3's bookmark form on this work.".to_string())?
        };

        let mut resp = self
            .agent
            .post(&form_spec.action)
            .send_form(form_spec.fields.iter().map(|(k, v)| (k.as_str(), v.as_str())))
            .map_err(|e| format!("Couldn't save bookmark on AO3: {e}"))?;
        let pst = resp.status().as_u16();
        let fin = resp.get_uri().to_string();
        let pbody = resp.body_mut().with_config().limit(MAX_BODY_BYTES).read_to_string().unwrap_or_default();
        if fin.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        if pst == 429 || pst >= 500 || pst == 418 {
            return Err(ao3_error(pst, &pbody));
        }
        let doc = scraper::Html::parse_document(&pbody);
        let problem = doc
            .select(&scraper::Selector::parse("div#error, div.error, #errorExplanation").unwrap())
            .map(|e| e.text().collect::<String>().split_whitespace().collect::<Vec<_>>().join(" "))
            .find(|t| !t.is_empty());
        match (pst, problem) {
            (_, Some(p)) => Err(format!("AO3 didn't save the bookmark: {p}")),
            (200..=399, None) => Ok(if form_spec.is_update {
                "Updated bookmark on AO3.".to_string()
            } else {
                "Saved bookmark on AO3.".to_string()
            }),
            (s, None) => Err(ao3_error(s, &pbody)),
        }
    }

    /// Leave kudos on an AO3 work
    pub fn leave_kudos(&self, work_id: &str) -> Result<String, String> {
        let work_url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true");
        let (status, _, body) = self
            .get_page(&work_url)
            .map_err(|e| format!("Failed to open work page for kudos: {e}"))?;
        if status == 404 {
            return Err(format!("Work #{work_id} was not found on AO3 (404)."));
        } else if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }

        let token = {
            let doc = scraper::Html::parse_document(&body);
            Ao3Parser::extract_authenticity_token(&doc)
                .filter(|t| !t.is_empty())
                .ok_or_else(|| "Couldn't find AO3's security token on the work page.".to_string())?
        };

        let kudos_url = format!("{AO3_BASE_URL}/kudos.js");
        let params = [
            ("authenticity_token", token.as_str()),
            ("kudo[commentable_id]", work_id),
            ("kudo[commentable_type]", "Work"),
        ];

        let mut kudos_resp = self
            .agent
            .post(&kudos_url)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/javascript, application/json")
            .send_form(params)
            .map_err(|e| format!("Failed to submit kudos: {e}"))?;

        let kudos_status = kudos_resp.status().as_u16();
        let resp_text = kudos_resp
            .body_mut()
            .with_config()
            .limit(256 * 1024)
            .read_to_string()
            .unwrap_or_default();
        if resp_text.contains("You have already left kudos here") || resp_text.contains("already left kudos") {
            return Ok("You have already left kudos here. :)".to_string());
        }
        if (200..300).contains(&kudos_status) {
            return Ok("Thank you for leaving kudos! ❤️".to_string());
        }
        if kudos_status == 422 {
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(&resp_text) {
                if let Some(msg) = v.get("error_message").and_then(serde_json::Value::as_str) {
                    if msg.contains("already left kudos") {
                        return Ok("You have already left kudos here. :)".to_string());
                    }
                    return Err(msg.to_string());
                }
            }
        }
        Err(ao3_error(kudos_status, &resp_text))
    }

    /// One page of the signed-in reader's own list: their bookmarks or Marked for Later.
    pub fn user_list(&self, username: &str, list: UserList, page: u32) -> Result<Listing, String> {
        let user = crate::ao3::search::encode(username);
        let url = match list {
            UserList::Bookmarks => format!("{AO3_BASE_URL}/users/{user}/bookmarks?page={page}"),
            UserList::MarkedForLater => format!("{AO3_BASE_URL}/users/{user}/readings?show=to-read&page={page}"),
        };
        let (status, final_url, body) = self.get_page(&url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        if final_url.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        match status {
            200..=299 => Ok(parse_listing(&body, page)),
            404 => Err("AO3 couldn't find that user's page (404).".to_string()),
            _ => Err(ao3_error(status, &body)),
        }
    }

    /// Every work on one of the reader's lists, a page at a time with a pause between pages
    /// (at most `max_pages`). Bookmarks of series or of works elsewhere are skipped.
    pub fn whole_user_list(&self, username: &str, list: UserList, max_pages: u32) -> Result<Vec<WorkMeta>, String> {
        let mut out: Vec<WorkMeta> = Vec::new();
        for page in 1..=max_pages.max(1) {
            if page > 1 {
                std::thread::sleep(Duration::from_millis(1000));
            }
            let l = self.user_list(username, list, page)?;
            for b in l.works {
                if !out.iter().any(|m| m.id == b.meta.id) {
                    out.push(b.meta);
                }
            }
            if !l.has_next {
                break;
            }
        }
        Ok(out)
    }

    /// The comments on a chapter (by AO3's chapter id), or on a whole work when there's no
    /// chapter id (a one-shot, or a work imported from a file); `page` is 1-based.
    pub fn comments(&self, work_id: &str, chapter_id: Option<&str>, page: u32) -> Result<CommentPage, String> {
        let url = match chapter_id {
            Some(c) => format!("{AO3_BASE_URL}/chapters/{c}?show_comments=true&view_adult=true&page={page}"),
            None => format!("{AO3_BASE_URL}/works/{work_id}?show_comments=true&view_adult=true&page={page}"),
        };
        let (status, _, body) = self.get_page(&url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        match status {
            200..=299 => Ok(parse_comments(&body, page)),
            404 => Err("AO3 couldn't find this work's comments (404). It may have been deleted.".to_string()),
            _ => Err(ao3_error(status, &body)),
        }
    }

    /// Posts a comment on a chapter (or a whole work) as the signed-in reader.
    pub fn post_comment(&self, work_id: &str, chapter_id: Option<&str>, text: &str) -> Result<(), String> {
        let page_url = match chapter_id {
            Some(c) => format!("{AO3_BASE_URL}/chapters/{c}?show_comments=true&view_adult=true"),
            None => format!("{AO3_BASE_URL}/works/{work_id}?show_comments=true&view_adult=true"),
        };
        let (status, final_url, body) = self.get_page(&page_url).map_err(|e| format!("Couldn't reach AO3: {e}"))?;
        if final_url.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }
        let (action, fields) = comment_form(&body, text).ok_or("This work doesn't take comments here (the author may have turned them off, or only allow them from signed-in users).")?;
        let url = if action.starts_with('/') { format!("{AO3_BASE_URL}{action}") } else { action };
        let mut resp = self
            .agent
            .post(&url)
            .send_form(fields.iter().map(|(k, v)| (k.as_str(), v.as_str())))
            .map_err(|e| format!("Couldn't post the comment: {e}"))?;
        let status = resp.status().as_u16();
        let final_url = resp.get_uri().to_string();
        let body = resp.body_mut().with_config().limit(MAX_BODY_BYTES).read_to_string().unwrap_or_default();
        if final_url.contains("/users/login") {
            return Err("AO3 signed you out. Sign in again under Accounts.".to_string());
        }
        if status == 429 || status >= 500 || status == 418 {
            return Err(ao3_error(status, &body));
        }
        let doc = scraper::Html::parse_document(&body);
        let problem = doc
            .select(&scraper::Selector::parse("div#error, div.error, #errorExplanation").unwrap())
            .map(|e| e.text().collect::<String>().split_whitespace().collect::<Vec<_>>().join(" "))
            .find(|t| !t.is_empty());
        match (status, problem) {
            (_, Some(p)) => Err(format!("AO3 didn't post the comment: {p}")),
            (200..=399, None) => Ok(()),
            (s, None) => Err(ao3_error(s, &body)),
        }
    }

    /// Download EPUB from AO3 directly if available
    pub fn download_epub(&self, work_id: &str) -> Result<Vec<u8>, String> {
        let work_url = format!("{AO3_BASE_URL}/works/{work_id}?view_adult=true");
        let (status, _, body) = self
            .get_page(&work_url)
            .map_err(|e| format!("Failed to fetch work page: {e}"))?;
        if status == 404 {
            return Err(format!("Work #{work_id} was not found on AO3 (404)."));
        } else if !(200..300).contains(&status) {
            return Err(ao3_error(status, &body));
        }

        let target = extract_epub_href(&body, work_id);
        let href = match &target {
            EpubHref::Listed(u) | EpubHref::DerivedFromHtml(u) | EpubHref::Fallback(u) => u.as_str(),
        };

        let mut file_resp = self
            .agent
            .get(href)
            .call()
            .map_err(|e| format!("Failed to download EPUB file: {e}"))?;

        let file_status = file_resp.status().as_u16();
        if !(200..300).contains(&file_status) {
            if matches!(target, EpubHref::DerivedFromHtml(_)) && matches!(file_status, 404 | 503) {
                return Err("AO3 isn't offering EPUB downloads right now (only HTML is listed on this work). Save the work to your library instead, or try again later.".to_string());
            }
            let err_bytes = file_resp
                .body_mut()
                .with_config()
                .limit(64 * 1024)
                .read_to_vec()
                .unwrap_or_default();
            let snippet = String::from_utf8_lossy(&err_bytes);
            return Err(ao3_error(file_status, &snippet));
        }

        file_resp
            .body_mut()
            .with_config()
            .limit(MAX_BODY_BYTES)
            .read_to_vec()
            .map_err(|e| format!("Failed to read EPUB bytes: {e}"))
    }
}

/// The reader's own lists on AO3.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UserList {
    Bookmarks,
    MarkedForLater,
}

#[derive(Debug, PartialEq, Eq)]
enum EpubHref {
    Listed(String),
    DerivedFromHtml(String),
    Fallback(String),
}

fn absolutize_ao3_href(h: &str) -> String {
    if h.starts_with('/') {
        format!("{AO3_BASE_URL}{h}")
    } else {
        h.to_string()
    }
}

#[derive(Debug, PartialEq, Eq)]
enum MarkLaterPlan {
    AlreadyMarked,
    Get(String),
    Post(String, Vec<(String, String)>),
}

fn plan_mark_for_later(html: &str, work_id: &str, page_token: &str) -> MarkLaterPlan {
    let doc = scraper::Html::parse_document(html);
    let read_sel = scraper::Selector::parse("a[href*='/mark_as_read'], form[action*='/mark_as_read']").unwrap();
    if doc.select(&read_sel).next().is_some() {
        return MarkLaterPlan::AlreadyMarked;
    }
    let form_sel = scraper::Selector::parse("form[action*='/mark_for_later']").unwrap();
    if let Some(form) = doc.select(&form_sel).next() {
        let action = form.value().attr("action").map(absolutize_ao3_href).unwrap_or_else(|| format!("{AO3_BASE_URL}/works/{work_id}/mark_for_later"));
        let mut fields = Vec::new();
        let input_sel = scraper::Selector::parse("input[name]").unwrap();
        for inp in form.select(&input_sel) {
            if let Some(name) = inp.value().attr("name") {
                fields.push((name.to_string(), inp.value().attr("value").unwrap_or("").to_string()));
            }
        }
        if !fields.iter().any(|(k, _)| k == "authenticity_token") && !page_token.is_empty() {
            fields.push(("authenticity_token".into(), page_token.to_string()));
        }
        return MarkLaterPlan::Post(action, fields);
    }
    let link_sel = scraper::Selector::parse("a[href*='/mark_for_later']").unwrap();
    if let Some(a) = doc.select(&link_sel).next() {
        let href = a.value().attr("href").map(absolutize_ao3_href).unwrap_or_else(|| format!("{AO3_BASE_URL}/works/{work_id}/mark_for_later"));
        if a.value().attr("data-method").is_some_and(|m| m.eq_ignore_ascii_case("post")) {
            let fields = if page_token.is_empty() {
                Vec::new()
            } else {
                vec![("authenticity_token".into(), page_token.to_string())]
            };
            return MarkLaterPlan::Post(href, fields);
        }
        return MarkLaterPlan::Get(href);
    }
    MarkLaterPlan::Get(format!("{AO3_BASE_URL}/works/{work_id}/mark_for_later"))
}

struct BookmarkFormSpec {
    action: String,
    fields: Vec<(String, String)>,
    is_update: bool,
}

fn extract_bookmark_form(html: &str, work_id: &str, notes: &str, tags: &str, private: bool, rec: bool) -> Option<BookmarkFormSpec> {
    let doc = scraper::Html::parse_document(html);
    let form_sel = scraper::Selector::parse("#bookmark-form form, #bookmark_form form, form[action*='/bookmarks']").unwrap();
    let form = doc.select(&form_sel).next()?;
    let action = form
        .value()
        .attr("action")
        .map(absolutize_ao3_href)
        .unwrap_or_else(|| format!("{AO3_BASE_URL}/works/{work_id}/bookmarks"));

    let mut fields: Vec<(String, String)> = Vec::new();
    let mut is_update = false;

    let hidden_sel = scraper::Selector::parse("input[type='hidden'][name]").unwrap();
    for inp in form.select(&hidden_sel) {
        let name = inp.value().attr("name")?;
        if matches!(name, "bookmark[private]" | "bookmark[rec]") {
            continue;
        }
        let val = inp.value().attr("value").unwrap_or("").to_string();
        if name == "_method" && (val.eq_ignore_ascii_case("patch") || val.eq_ignore_ascii_case("put")) {
            is_update = true;
        }
        fields.push((name.to_string(), val));
    }

    if !fields.iter().any(|(k, _)| k == "authenticity_token") {
        if let Some(tok) = Ao3Parser::extract_authenticity_token(&doc) {
            fields.push(("authenticity_token".into(), tok));
        }
    }

    if !fields.iter().any(|(k, _)| k == "bookmark[pseud_id]") {
        let opt_sel = scraper::Selector::parse("select[name='bookmark[pseud_id]'] option").unwrap();
        let mut selected: Option<String> = None;
        let mut first: Option<String> = None;
        for opt in form.select(&opt_sel) {
            if let Some(v) = opt.value().attr("value") {
                if first.is_none() {
                    first = Some(v.to_string());
                }
                if opt.value().attr("selected").is_some() {
                    selected = Some(v.to_string());
                    break;
                }
            }
        }
        if let Some(pid) = selected.or(first) {
            fields.push(("bookmark[pseud_id]".into(), pid));
        }
    }

    fields.push(("bookmark[bookmarker_notes]".into(), notes.to_string()));
    fields.push(("bookmark[tag_string]".into(), tags.to_string()));
    fields.push(("bookmark[private]".into(), if private { "1".into() } else { "0".into() }));
    fields.push(("bookmark[rec]".into(), if rec { "1".into() } else { "0".into() }));
    fields.push(("commit".into(), if is_update { "Update".into() } else { "Create".into() }));

    Some(BookmarkFormSpec { action, fields, is_update })
}

fn extract_epub_href(body: &str, work_id: &str) -> EpubHref {
    let doc = scraper::Html::parse_document(body);
    let epub_sel = scraper::Selector::parse("li.download a[href*='.epub']").unwrap();
    if let Some(h) = doc.select(&epub_sel).next().and_then(|a| a.value().attr("href")) {
        return EpubHref::Listed(absolutize_ao3_href(h));
    }
    let dl_sel = scraper::Selector::parse("li.download a[href*='/downloads/']").unwrap();
    if let Some(h) = doc.select(&dl_sel).next().and_then(|a| a.value().attr("href")) {
        let epub = h.replacen(".html", ".epub", 1);
        if epub.contains(".epub") {
            return EpubHref::DerivedFromHtml(absolutize_ao3_href(&epub));
        }
    }
    EpubHref::Fallback(format!("{AO3_BASE_URL}/downloads/{work_id}/work.epub"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extract_epub_href_prefers_listed_or_derives_from_html() {
        let with_epub = r#"<li class="download"><ul class="expandable secondary">
            <li><a href="/downloads/42/Story.epub?updated_at=1">EPUB</a></li>
            <li><a href="/downloads/42/Story.html?updated_at=1">HTML</a></li>
        </ul></li>"#;
        assert_eq!(
            extract_epub_href(with_epub, "42"),
            EpubHref::Listed("https://archiveofourown.org/downloads/42/Story.epub?updated_at=1".into())
        );

        let html_only = r#"<li class="download"><ul class="expandable secondary">
            <li><a href="/downloads/42/Story.html?updated_at=1">HTML</a></li>
        </ul></li>"#;
        assert_eq!(
            extract_epub_href(html_only, "42"),
            EpubHref::DerivedFromHtml("https://archiveofourown.org/downloads/42/Story.epub?updated_at=1".into())
        );
    }

    #[test]
    fn cookie_input_handles_named_pairs_and_bare_base64() {
        let client = Ao3Client::new(None);
        let (s, r) = client.apply_cookie_input("eyJfcmFpbHMiOnsibWVzc2FnZSI6ImFiYyJ9fQ==");
        assert_eq!(s.as_deref(), Some("eyJfcmFpbHMiOnsibWVzc2FnZSI6ImFiYyJ9fQ=="));
        assert_eq!(r.as_deref(), Some("eyJfcmFpbHMiOnsibWVzc2FnZSI6ImFiYyJ9fQ=="));

        let client2 = Ao3Client::new(None);
        let (s2, r2) = client2.apply_cookie_input("remember_user_token=tok123==; _otwarchive_session=sess456==");
        assert_eq!(s2.as_deref(), Some("sess456=="));
        assert_eq!(r2.as_deref(), Some("tok123=="));
    }

    #[test]
    fn distinguishes_bot_server_429_from_rate_limit() {
        let bot = ao3_error(429, "The bot servers are currently overloaded, please try again later. You are seeing this page because our systems think you may be a robot.");
        assert!(bot.contains("anti-bot servers"));
        let plain = ao3_error(429, "Retry later");
        assert!(plain.contains("rate limit"));
    }

    #[test]
    fn plans_mark_for_later_and_extracts_bookmark_form() {
        assert_eq!(
            plan_mark_for_later(r#"<li class="mark"><a href="/works/9/mark_as_read">Mark as Read</a></li>"#, "9", "tok"),
            MarkLaterPlan::AlreadyMarked
        );
        assert_eq!(
            plan_mark_for_later(r#"<li class="mark"><a href="/works/9/mark_for_later">Mark for Later</a></li>"#, "9", "tok"),
            MarkLaterPlan::Get("https://archiveofourown.org/works/9/mark_for_later".into())
        );

        let html = r#"<html><head><meta name="csrf-token" content="meta_tok"/></head><body>
          <div id="bookmark-form">
            <form action="/works/42/bookmarks" method="post">
              <input type="hidden" name="authenticity_token" value="form_tok" />
              <select name="bookmark[pseud_id]"><option value="101">Main</option><option value="202" selected="selected">Alt</option></select>
              <input type="hidden" name="bookmark[private]" value="0" />
              <input type="hidden" name="bookmark[rec]" value="0" />
            </form>
          </div>
        </body></html>"#;
        let spec = extract_bookmark_form(html, "42", "Loved it!", "angst, pining", true, true).unwrap();
        assert_eq!(spec.action, "https://archiveofourown.org/works/42/bookmarks");
        assert!(!spec.is_update);
        assert!(spec.fields.contains(&("authenticity_token".into(), "form_tok".into())));
        assert!(spec.fields.contains(&("bookmark[pseud_id]".into(), "202".into())));
        assert!(spec.fields.contains(&("bookmark[bookmarker_notes]".into(), "Loved it!".into())));
        assert!(spec.fields.contains(&("bookmark[tag_string]".into(), "angst, pining".into())));
        assert!(spec.fields.contains(&("bookmark[private]".into(), "1".into())));
        assert!(spec.fields.contains(&("bookmark[rec]".into(), "1".into())));
    }

    #[test]
    #[ignore = "reaches live archiveofourown.org"]
    fn live_ao3_diagnostics() {
        let client = Ao3Client::new(None);
        let report = |name: &str, res: Result<String, String>| match res {
            Ok(info) => println!("[PASS] {name}: {info}"),
            Err(e) if e.contains("anti-bot servers") || e.contains("HTTP 429") => println!("[BLOCKED-429] {name}: {e}"),
            Err(e) if e.contains("isn't offering EPUB downloads right now") => println!("[UNAVAILABLE] {name}: {e}"),
            Err(e) => println!("[FAIL] {name}: {e}"),
        };

        report("homepage / current_user", client.current_user().map(|u| format!("guest={}", u.is_none())));
        let q = SearchQuery { query: "coffee shop".into(), sort: crate::ao3::search::SortBy::Kudos, ..Default::default() };
        let search_res = client.search(&q, 1);
        let live_id = search_res.as_ref().ok().and_then(|l| l.works.first()).map(|w| w.meta.id.clone()).unwrap_or_else(|| "1000".into());
        report("work search", search_res.map(|l| format!("{} works, total={:?}", l.works.len(), l.total)));
        let q_filtered = SearchQuery {
            fandoms: "Sherlock (TV)".into(),
            excluded_warnings: vec!["Major Character Death".into()],
            kudos_min: Some(100),
            words_min: Some(1000),
            complete: crate::ao3::search::Tri::Only,
            language: "en".into(),
            ..Default::default()
        };
        report("filtered search", client.search(&q_filtered, 1).map(|l| format!("{} works, total={:?}", l.works.len(), l.total)));
        report("tag feed (Fluff)", client.feed(&Feed::new(crate::ao3::search::FeedKind::Tag, "Fluff"), 1).map(|l| format!("{} works", l.works.len())));
        report("author feed (astolat)", client.feed(&Feed::new(crate::ao3::search::FeedKind::Author, "astolat"), 1).map(|l| format!("{} works", l.works.len())));
        report("collection feed (yuletide)", client.feed(&Feed::new(crate::ao3::search::FeedKind::Collection, "yuletide"), 1).map(|l| format!("{} works", l.works.len())));
        report(&format!("work_meta ({live_id})"), client.work_meta(&live_id).map(|m| format!("title={}", m.title)));
        let fetched = client.fetch_work(&live_id);
        let first_ch_id = fetched.as_ref().ok().and_then(|w| w.chapters.first()).and_then(|c| c.id.clone());
        report(&format!("fetch_work ({live_id})"), fetched.map(|w| format!("{} chapters (ch1_id={first_ch_id:?})", w.chapters.len())));
        report(&format!("comments ({live_id}, work)"), client.comments(&live_id, None, 1).map(|c| format!("{} comments", c.comments.len())));
        if let Some(ch_id) = first_ch_id.as_deref() {
            report(&format!("comments ({live_id}, chapter {ch_id})"), client.comments(&live_id, Some(ch_id), 1).map(|c| format!("{} comments", c.comments.len())));
        }
        report(&format!("download_epub ({live_id})"), client.download_epub(&live_id).map(|b| format!("{} bytes", b.len())));
        let login_get = client.get_page("https://archiveofourown.org/users/login").map_err(|e| e.to_string()).and_then(|(st, _, body)| {
            if !(200..300).contains(&st) {
                Err(ao3_error(st, &body))
            } else {
                let doc = scraper::Html::parse_document(&body);
                Ok(format!("csrf={}", Ao3Parser::extract_authenticity_token(&doc).is_some()))
            }
        });
        report("login form CSRF", login_get);
    }
}
