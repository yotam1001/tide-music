//! Library filtering and sorting. The UI shows entries in this order but keeps
//! each entry's source index, so opening an item always opens the right one.

/// Library sort orders shown in the Library header.
pub const SORT_RECENT: i32 = 0;
pub const SORT_TITLE: i32 = 1;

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

/// Indices of the entries whose title or subtitle contains `filter`
/// (case-insensitive), in YouTube Music's order or alphabetically by title.
pub fn order<'a>(
    entries: impl IntoIterator<Item = (&'a str, &'a str)>,
    filter: &str,
    sort: i32,
) -> Vec<usize> {
    let trimmed = filter.trim();
    if trimmed.is_empty() && sort != SORT_TITLE {
        return (0..entries.into_iter().count()).collect();
    }
    let needle = trimmed.to_lowercase();
    let ascii_needle = needle.is_ascii();
    if sort != SORT_TITLE {
        return entries
            .into_iter()
            .enumerate()
            .filter_map(|(index, (title, subtitle))| {
                let matched = if ascii_needle && title.is_ascii() && subtitle.is_ascii() {
                    contains_ascii_ci(title, &needle) || contains_ascii_ci(subtitle, &needle)
                } else {
                    title.to_lowercase().contains(&needle)
                        || subtitle.to_lowercase().contains(&needle)
                };
                matched.then_some(index)
            })
            .collect();
    }
    let mut matches: Vec<(usize, String)> = entries
        .into_iter()
        .enumerate()
        .filter_map(|(index, (title, subtitle))| {
            let lower_title = title.to_lowercase();
            let matched = needle.is_empty()
                || lower_title.contains(&needle)
                || if ascii_needle && subtitle.is_ascii() {
                    contains_ascii_ci(subtitle, &needle)
                } else {
                    subtitle.to_lowercase().contains(&needle)
                };
            matched.then_some((index, lower_title))
        })
        .collect();
    // Stable: equal titles keep YouTube Music's order.
    matches.sort_by(|a, b| a.1.cmp(&b.1));
    matches.into_iter().map(|(index, _)| index).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    const ENTRIES: [(&str, &str); 4] = [
        ("Weekend favourites", "56 tracks"),
        ("Late night focus", "24 tracks"),
        ("Morning run", "Nova Wells"),
        ("ambient", "Late set"),
    ];

    #[test]
    fn empty_filter_keeps_provider_order() {
        assert_eq!(order(ENTRIES, "", SORT_RECENT), [0, 1, 2, 3]);
        assert_eq!(order(ENTRIES, "   ", SORT_RECENT), [0, 1, 2, 3]);
    }

    #[test]
    fn filter_matches_title_or_subtitle_ignoring_case() {
        assert_eq!(order(ENTRIES, "LATE", SORT_RECENT), [1, 3]);
        assert_eq!(order(ENTRIES, "nova", SORT_RECENT), [2]);
        assert!(order(ENTRIES, "missing", SORT_RECENT).is_empty());
    }

    #[test]
    fn title_sort_is_case_insensitive_and_keeps_source_indices() {
        assert_eq!(order(ENTRIES, "", SORT_TITLE), [3, 1, 2, 0]);
        assert_eq!(order(ENTRIES, "late", SORT_TITLE), [3, 1]);
    }
}
