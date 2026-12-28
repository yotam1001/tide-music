//! Reads back the media address mpv's yt-dlp hook found for the song that just
//! loaded, so going back to it needs no second extraction. The address is a
//! credential: it stays in memory and never reaches a log, error or snapshot.
//! Anything not recognised is ignored, which leaves ordinary loading in place.
use serde_json::{json, Map, Value};

use super::prefetch::{parse_stream, PreparedStream};

/// `path` is the address mpv was given, which ties the answers to one song.
/// The rest is everything mpv's hook sets that changes how media is requested.
const PROPERTIES: [&str; 7] = [
    "path",
    "stream-open-filename",
    "user-agent",
    "referrer",
    "http-header-fields",
    "stream-lavf-o",
    "force-media-title",
];
/// Request ids start above every other request, and are never used twice.
const FIRST_REQUEST: i64 = 1 << 40;

pub(super) struct Requests(i64);

impl Default for Requests {
    fn default() -> Self {
        Self(FIRST_REQUEST)
    }
}

/// The unanswered questions about one loaded song.
pub(super) struct Capture {
    source: String,
    first_request: i64,
    answers: [Option<Value>; PROPERTIES.len()],
}

impl Requests {
    pub(super) fn capture(&mut self, source: &str) -> Capture {
        let first_request = self.0;
        self.0 += PROPERTIES.len() as i64;
        Capture {
            source: source.to_owned(),
            first_request,
            answers: Default::default(),
        }
    }
}

impl Capture {
    pub(super) fn commands(&self) -> impl Iterator<Item = (Value, i64)> {
        let first = self.first_request;
        PROPERTIES
            .iter()
            .zip(first..)
            .map(|(name, id)| (json!(["get_property", name]), id))
    }

    /// Whether `message` answered one of these questions.
    pub(super) fn accept(&mut self, message: &Value) -> bool {
        let Some(slot) = message
            .get("request_id")
            .and_then(Value::as_i64)
            .and_then(|id| id.checked_sub(self.first_request))
            .and_then(|index| usize::try_from(index).ok())
            .and_then(|index| self.answers.get_mut(index))
        else {
            return false;
        };
        let succeeded = message.get("error").and_then(Value::as_str) == Some("success");
        *slot = Some(
            message
                .get("data")
                .filter(|_| succeeded)
                .cloned()
                .unwrap_or(Value::Null),
        );
        true
    }

    pub(super) fn complete(&self) -> bool {
        self.answers.iter().all(Option::is_some)
    }

    /// The song and its stream, if every answer is one Tide understands.
    pub(super) fn finish(self) -> Option<(String, PreparedStream)> {
        let [path, opened, agent, referrer, headers, transport, title] =
            self.answers.map(Option::unwrap_or_default);
        if path.as_str()? != self.source {
            return None;
        }
        // Cookies or a proxy that only this load had cannot be repeated.
        if !transport.as_object()?.is_empty() {
            return None;
        }
        let mut sent = Map::new();
        for (name, value) in [("User-Agent", agent), ("Referer", referrer)] {
            let value = value.as_str()?;
            if !value.is_empty() {
                sent.insert(name.into(), json!(value));
            }
        }
        for header in headers.as_array()? {
            let (name, value) = header.as_str()?.split_once(':')?;
            // `parse_stream` refuses every header it does not know.
            if sent.insert(name.into(), json!(value.trim())).is_some() {
                return None;
            }
        }
        let address = media_address(opened.as_str()?)?;
        if url::Url::parse(address).ok()?.path() != "/videoplayback" {
            return None; // Live playlists and segments, not one whole song.
        }
        // mpv has already played its sound, so the codec's name is not needed.
        let info = json!({
            "url": address, "acodec": "unknown", "http_headers": sent, "title": title,
        });
        Some((self.source, parse_stream(info.to_string().as_bytes())?))
    }
}

/// The one media address in what mpv's hook opened: a plain address, or the
/// wrapper it writes when yt-dlp also returned tags,
/// `edl://!new_stream;!no_clip;!no_chapters;%<bytes>%<address>;!global_tags,<tags>`.
/// Several tracks, fragments, delayed tracks and live streams are refused.
fn media_address(opened: &str) -> Option<&str> {
    let Some(wrapped) = opened.strip_prefix("edl://") else {
        return Some(opened);
    };
    let (address, mut rest) = quoted(wrapped.strip_prefix("!new_stream;!no_clip;!no_chapters;")?)?;
    if rest.is_empty() {
        return Some(address);
    }
    rest = rest.strip_prefix(";!global_tags,")?;
    loop {
        let (name, value) = rest.split_once('=')?;
        if name.is_empty()
            || !name.bytes().all(|b| b.is_ascii_lowercase() || b == b'_')
            || name == "ytdl_is_live"
        {
            return None;
        }
        (_, rest) = quoted(value)?;
        if rest.is_empty() {
            return Some(address);
        }
        rest = rest.strip_prefix(',')?;
    }
}

/// Split mpv's `%<bytes>%<text>` quoting from what follows it.
fn quoted(text: &str) -> Option<(&str, &str)> {
    let (length, rest) = text.strip_prefix('%')?.split_once('%')?;
    if length.is_empty() || !length.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    rest.split_at_checked(length.parse().ok()?)
}

#[cfg(test)]
mod tests {
    use super::*;

    const SONG: &str = "https://music.youtube.com/watch?v=song";
    /// The shape YouTube returns, with every identifying value replaced.
    const ADDRESS: &str = "https://rr1---sn-example.googlevideo.com/videoplayback?expire=4102444800&ei=EXAMPLE&ip=192.0.2.1&itag=251&source=youtube&mime=audio%2Fwebm&dur=213.061&sparams=expire%2Cei%2Cip&sig=EXAMPLE%3D%3D&lsig=EXAMPLE";

    fn quote(text: &str) -> String {
        format!("%{}%{text}", text.len())
    }

    fn wrapped(address: &str, tags: &str) -> String {
        format!(
            "edl://!new_stream;!no_clip;!no_chapters;{}{tags}",
            quote(address)
        )
    }

    fn tags() -> String {
        // Tags may hold any text, including mpv's own separators.
        format!(
            ";!global_tags,artist={},ytdl_description={},date=%8%20260101",
            quote("Zoë; !new_stream, %3%abc"),
            quote("line one\nhttps://example.com/?a=b;c,d")
        )
    }

    fn answers(opened: &str) -> [Value; PROPERTIES.len()] {
        [
            json!(SONG),
            json!(opened),
            json!("agent"),
            json!(""),
            json!([]),
            json!({}),
            json!("Song"),
        ]
    }

    fn captured(answers: [Value; PROPERTIES.len()]) -> Option<(String, PreparedStream)> {
        let mut capture = Requests::default().capture(SONG);
        let ids: Vec<_> = capture.commands().map(|(_, id)| id).collect();
        for (id, data) in ids.into_iter().zip(answers) {
            assert!(!capture.complete());
            assert!(capture.accept(&json!({"request_id": id, "error": "success", "data": data})));
        }
        assert!(capture.complete());
        capture.finish()
    }

    #[test]
    fn the_hooks_wrapper_yields_the_address_and_what_was_sent_with_it() {
        for opened in [
            ADDRESS.to_owned(),
            wrapped(ADDRESS, ""),
            wrapped(ADDRESS, &tags()),
        ] {
            let mut answers = answers(&opened);
            answers[4] = json!(["Referer: https://www.youtube.com/"]);
            let (source, stream) = captured(answers).expect(&opened);
            assert_eq!(source, SONG);
            let command = stream.load_command();
            assert_eq!(command[1], ADDRESS);
            assert_eq!(command[4]["user-agent"], "agent");
            assert_eq!(command[4]["referrer"], "https://www.youtube.com/");
            assert_eq!(command[4]["force-media-title"], "Song");
        }
    }

    #[test]
    fn unrecognised_wrappers_are_refused() {
        let one = wrapped(ADDRESS, "");
        let entry = quote(ADDRESS);
        for opened in [
            String::new(),
            "edl://".into(),
            format!("edl://{entry}"),
            format!("edl://!no_clip;!no_chapters;{entry}"),
            // A second track, a second part, clipping, delayed and unknown parts.
            format!("{one};!new_stream;!no_clip;!no_chapters;{entry}"),
            format!("{one};{entry}"),
            format!("{one},length=10"),
            format!("{one};!delay_open,media_type=audio"),
            format!("{one};"),
            format!("{one};!global_tags,"),
            format!("{one};!global_tags,artist=%1%ab"),
            format!("{one};!global_tags,artist=plain"),
            format!("{one};!global_tags,artist=%9%a"),
            format!("{one};!global_tags,artist=%1%a;{entry}"),
            format!("{one};!global_tags,ytdl_is_live=%4%true"),
            format!("edl://!new_stream;!no_clip;!no_chapters;{ADDRESS}"),
            format!("edl://!new_stream;!no_clip;!no_chapters;%9999%{ADDRESS}"),
            format!("edl://!new_stream;!no_clip;!no_chapters;%-1%{ADDRESS}"),
            format!("edl://!new_stream;!no_clip;!no_chapters;%99999999999999999999999%{ADDRESS}"),
            // The length ends inside a two-byte letter.
            "edl://!new_stream;!no_clip;!no_chapters;%1%é".into(),
            format!("memory://{ADDRESS}"),
            format!("ytdl://{ADDRESS}"),
            SONG.into(),
        ] {
            assert!(captured(answers(&opened)).is_none(), "{opened}");
        }
    }

    #[test]
    fn other_hosts_paths_headers_and_options_are_refused() {
        for address in [
            ADDRESS.replacen("https", "http", 1),
            ADDRESS.replace("googlevideo.com/", "googlevideo.com.example.com/"),
            ADDRESS.replace("rr1---sn-example.googlevideo.com", "127.0.0.1"),
            ADDRESS.replace("https://", "https://user:secret@"),
            ADDRESS.replace("/videoplayback?", "/videoplayback/id/1?"),
            ADDRESS.replace("/videoplayback?", "/api/manifest/hls_playlist?"),
            ADDRESS.replace("expire=4102444800", "expire=1000"),
            ADDRESS.replace("expire=4102444800", "expire=soon"),
        ] {
            for opened in [address.clone(), wrapped(&address, &tags())] {
                assert!(captured(answers(&opened)).is_none(), "{opened}");
            }
        }
        for (index, value) in [
            // Another song's answers, or none.
            (0, json!("https://music.youtube.com/watch?v=other")),
            (0, Value::Null),
            (1, Value::Null),
            (2, Value::Null),
            (4, json!(["Cookie: private"])),
            (4, json!(["Authorization: private"])),
            (4, json!(["no separator"])),
            (4, json!(["User-Agent: twice"])),
            (4, Value::Null),
            (5, json!({"cookies": "private"})),
            (5, json!({"http_proxy": "http://192.0.2.1"})),
            (5, Value::Null),
        ] {
            let mut answers = answers(ADDRESS);
            answers[index] = value.clone();
            assert!(captured(answers).is_none(), "{index}: {value}");
        }
    }

    #[test]
    fn late_and_failed_answers_never_fill_another_songs_capture() {
        let mut requests = Requests::default();
        let old = requests.capture(SONG);
        let mut new = requests.capture("https://music.youtube.com/watch?v=new");
        for (_, id) in old.commands() {
            assert!(!new.accept(&json!({"request_id": id, "error": "success", "data": ADDRESS})));
        }
        assert!(!new.accept(&json!({"event": "file-loaded"})));
        assert!(!new.accept(&json!({"request_id": -104, "error": "success", "data": 1})));
        let last = new.commands().last().unwrap().1;
        assert!(!new.accept(&json!({"request_id": last + 1, "error": "success"})));
        assert!(new.answers.iter().all(Option::is_none));
        for (_, id) in new.commands().collect::<Vec<_>>() {
            assert!(new.accept(&json!({"request_id": id, "error": "property unavailable"})));
        }
        assert!(new.complete());
        assert!(new.finish().is_none());
    }
}
