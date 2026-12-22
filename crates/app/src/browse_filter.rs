//! View-only search retains source indices for every action, including duplicate songs.
use tide_core::Track;
fn contains_ascii_ci(haystack: &str, needle_lower: &str) -> bool {
    let h = haystack.as_bytes();
    let n = needle_lower.as_bytes();
    if n.len() > h.len() {
        return false;
    }
    h.windows(n.len()).any(|w| {
        w.iter()
            .zip(n.iter())
            .all(|(a, b)| a.to_ascii_lowercase() == *b)
    })
}

pub fn matching(tracks: &[Track], start: usize, query: &str) -> Vec<usize> {
    let trimmed = query.trim();
    if trimmed.is_empty() {
        return (start.min(tracks.len())..tracks.len()).collect();
    }
    let query: String = query.chars().take(200).collect::<String>().to_lowercase();
    let words: Vec<_> = query.split_whitespace().collect();
    if words.is_empty() {
        return (start.min(tracks.len())..tracks.len()).collect();
    }
    let ascii_query = query.is_ascii();
    tracks
        .iter()
        .enumerate()
        .skip(start)
        .filter_map(|(i, t)| {
            if ascii_query && t.title.is_ascii() && t.artist.is_ascii() && t.album.is_ascii() {
                let ok = words.iter().all(|word| {
                    contains_ascii_ci(&t.title, word)
                        || contains_ascii_ci(&t.artist, word)
                        || contains_ascii_ci(&t.album, word)
                });
                return ok.then_some(i);
            }
            let title = t.title.to_lowercase();
            let artist = t.artist.to_lowercase();
            let album = t.album.to_lowercase();
            words
                .iter()
                .all(|word| title.contains(word) || artist.contains(word) || album.contains(word))
                .then_some(i)
        })
        .collect()
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn matches_all_words_across_fields_without_reordering_or_collapsing_duplicates() {
        let track = |title: &str, artist: &str| Track {
            title: title.into(),
            artist: artist.into(),
            artists: vec![],
            album: "Live".into(),
            source: "local.wav".into(),
            duration_seconds: None,
            artwork_url: None,
            recommended: false,
        };
        let tracks = vec![
            track("Other", "Artist"),
            track("Écho", "Band"),
            track("Écho", "Band"),
        ];
        assert_eq!(matching(&tracks, 0, "BAND live écho"), vec![1, 2]);
        assert_eq!(matching(&tracks, 2, "écho"), vec![2]);
        assert_eq!(matching(&tracks, 1, "  "), vec![1, 2]);
        assert!(matching(&tracks, 0, "absent").is_empty());
        assert_eq!(tracks[1].title, "Écho");
    }
}
