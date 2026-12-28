//! Bounded thumbnail selection follows the scroll viewport, including a small
//! look-ahead. Models drop image references outside this range as it moves.
use std::ops::Range;

const OVERSCAN: usize = 2;
/// Rows are cheap, so load well past the edge: a flick lands on real covers.
const ROW_OVERSCAN: usize = 10;
// A maximised window shows four shelves of eight plus the look-ahead.
const MAX_VISIBLE_IMAGES: usize = 120;
const PER_GROUP_IMAGES: usize = 12;

pub fn uniform_visible_range(
    scroll_y: f32,
    viewport_height: f32,
    count: usize,
    row_height: f32,
) -> Range<usize> {
    rows_in_view(scroll_y, viewport_height, count, row_height, ROW_OVERSCAN)
}

/// The order to load a `uniform_visible_range` in: down from the first row on
/// screen, then the look-ahead above it, nearest first.
pub fn loading_order(
    range: Range<usize>,
    scroll_y: f32,
    row_height: f32,
) -> impl Iterator<Item = usize> {
    let first = ((-scroll_y).max(0.0) / row_height.max(1.0)) as usize;
    let first = first.clamp(range.start, range.end);
    (first..range.end).chain((range.start..first).rev())
}

fn rows_in_view(
    scroll_y: f32,
    viewport_height: f32,
    count: usize,
    row_height: f32,
    overscan: usize,
) -> Range<usize> {
    if count == 0 {
        return 0..0;
    }
    let top = if scroll_y.is_finite() {
        (-scroll_y).max(0.0)
    } else {
        0.0
    };
    let height = if viewport_height.is_finite() && viewport_height > 0.0 {
        viewport_height
    } else {
        720.0
    };
    let step = row_height.max(1.0);
    let first = (top / step).floor() as usize;
    if first >= count {
        return 0..0;
    }
    let bottom = top + height;
    let last = if bottom.is_finite() {
        ((bottom / step).ceil() as usize).clamp(first + 1, count)
    } else {
        count
    };
    let start = first.saturating_sub(overscan);
    start
        ..last
            .saturating_add(overscan)
            .min(count)
            .min(start + MAX_VISIBLE_IMAGES)
}

pub fn grid_visible_range(
    scroll_y: f32,
    height: f32,
    count: usize,
    columns: usize,
    row_height: f32,
) -> Range<usize> {
    let columns = columns.clamp(1, 8);
    let rows = rows_in_view(
        scroll_y,
        height,
        count.div_ceil(columns),
        row_height,
        OVERSCAN,
    );
    let start = (rows.start * columns).min(count);
    start
        ..(rows.end * columns)
            .min(count)
            .min(start + MAX_VISIBLE_IMAGES)
}

/// Images for the visible Home groups. A card shelf scrolls sideways, so each
/// visible group loads `PER_GROUP_IMAGES` entries from its first card on screen
/// (`first_shown(group.start)`, 0 until paged). The total stays bounded.
pub fn group_image_range(
    groups: &[crate::browse_layout::Group],
    visible: Range<usize>,
    first_shown: impl Fn(usize) -> usize,
) -> Vec<usize> {
    let mut images = Vec::new();
    for group in groups.get(visible).unwrap_or_default() {
        let first = first_shown(group.start).min(group.count.saturating_sub(1));
        let take = (group.count - first).min(PER_GROUP_IMAGES);
        let room = MAX_VISIBLE_IMAGES - images.len();
        let start = group.start + first;
        images.extend(start..start + take.min(room));
        if images.len() == MAX_VISIBLE_IMAGES {
            break;
        }
    }
    images
}

/// The order to load `group_image_range` in: the `columns` cards each shelf has
/// on screen, shelf by shelf, then the cards waiting behind its paging arrow.
pub fn shown_cards_first(
    groups: &[crate::browse_layout::Group],
    images: &[usize],
    columns: usize,
) -> Vec<usize> {
    let mut place = 0;
    let (mut shown, mut waiting) = (Vec::new(), Vec::new());
    for (position, &index) in images.iter().enumerate() {
        let same_shelf = position > 0
            && images[position - 1] + 1 == index
            && !groups.iter().any(|group| group.start == index);
        place = if same_shelf { place + 1 } else { 0 };
        if place < columns {
            shown.push(index);
        } else {
            waiting.push(index);
        }
    }
    shown.append(&mut waiting);
    shown
}

pub fn visible_range(
    scroll_y: f32,
    viewport_height: f32,
    heights: impl IntoIterator<Item = f32>,
) -> Range<usize> {
    let top = if scroll_y.is_finite() {
        (-scroll_y).max(0.0)
    } else {
        0.0
    };
    let height = if viewport_height.is_finite() && viewport_height > 0.0 {
        viewport_height
    } else {
        720.0
    };
    let mut y = 0.0;
    let mut first = None;
    let mut last = 0;
    let mut count = 0;
    for (index, row_height) in heights.into_iter().enumerate() {
        count = index + 1;
        let next = y + row_height.max(1.0);
        if next > top && y < top + height {
            first.get_or_insert(index);
            last = index + 1;
        }
        y = next;
        if let Some(first_visible) = first {
            let start = first_visible.saturating_sub(OVERSCAN);
            if count - start >= MAX_VISIBLE_IMAGES || count - last >= OVERSCAN {
                break;
            }
        }
    }
    let Some(first) = first else { return 0..0 };
    let start = first.saturating_sub(OVERSCAN);
    start
        ..last
            .saturating_add(OVERSCAN)
            .min(count)
            .min(start + MAX_VISIBLE_IMAGES)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scrolling_reaches_images_after_the_old_fixed_limit() {
        assert_eq!(visible_range(0.0, 380.0, [76.0; 100]), 0..7);
        assert_eq!(visible_range(-1520.0, 380.0, [76.0; 100]), 18..27);
        assert_eq!(visible_range(-7220.0, 380.0, [76.0; 100]), 93..100);
    }

    #[test]
    fn rows_on_screen_load_before_the_look_ahead_above_them() {
        let range = uniform_visible_range(-1080.0, 108.0, 100, 54.0);
        assert_eq!(range, 10..32);
        let order: Vec<_> = loading_order(range, -1080.0, 54.0).collect();
        assert_eq!(order[..3], [20, 21, 22]);
        assert_eq!(order[11..14], [31, 19, 18]);
        assert_eq!(order.len(), 22);
        assert_eq!(loading_order(0..3, f32::NAN, 0.0).count(), 3);
    }

    #[test]
    fn thumbnail_layout_stops_after_the_viewport_and_overscan() {
        let mut rows_read = 0;
        let heights = (0..2000).map(|_| {
            rows_read += 1;
            76.0
        });
        assert_eq!(visible_range(0.0, 380.0, heights), 0..7);
        assert_eq!(rows_read, 7);
    }

    #[test]
    fn mixed_rows_and_queue_headers_use_their_actual_heights() {
        assert_eq!(
            visible_range(-142.0, 66.0, [76.0, 66.0, 94.0, 66.0, 66.0, 66.0]),
            0..5
        );
        assert_eq!(visible_range(-7600.0, 380.0, [76.0; 100]), 0..0);
    }

    #[test]
    fn large_or_invalid_viewports_keep_a_fixed_image_bound() {
        let range = visible_range(-760.0, f32::MAX, [76.0; 2000]);
        assert_eq!(range.len(), MAX_VISIBLE_IMAGES);
        assert_eq!(visible_range(f32::NAN, f32::NAN, [76.0; 100]), 0..12);
    }
    #[test]
    fn grids_follow_scroll_and_stay_bounded_across_column_changes() {
        assert_eq!(grid_visible_range(-2060.0, 412.0, 200, 4, 206.0), 32..56);
        for columns in 1..=6 {
            let range = grid_visible_range(-2060.0, f32::MAX, 2000, columns, 206.0);
            assert!(range.len() <= MAX_VISIBLE_IMAGES);
        }
        // One long scrolling shelf: only its first cards load.
        let groups = crate::browse_layout::home_groups(&vec!["Mixes".into(); 200], 6);
        assert_eq!(
            group_image_range(&groups, 0..1, |_| 0),
            (0..PER_GROUP_IMAGES).collect::<Vec<_>>()
        );
        assert!(group_image_range(&groups, 0..0, |_| 0).is_empty());
        // Paged to card 50: covers follow the cards on screen.
        assert_eq!(
            group_image_range(&groups, 0..1, |_| 50),
            (50..50 + PER_GROUP_IMAGES).collect::<Vec<_>>()
        );
        assert_eq!(group_image_range(&groups, 0..1, |_| 999), vec![199]);
        // Several shelves share the fixed bound, each starting at its first card.
        let labels: Vec<String> = (0..10)
            .flat_map(|s| vec![format!("Shelf {s}"); 20])
            .collect();
        let groups = crate::browse_layout::home_groups(&labels, 6);
        let images = group_image_range(&groups, 0..10, |_| 0);
        assert_eq!(images.len(), MAX_VISIBLE_IMAGES);
        assert_eq!(&images[PER_GROUP_IMAGES..PER_GROUP_IMAGES + 2], &[20, 21]);
        let order = shown_cards_first(&groups, &images, 6);
        assert_eq!(order[..7], [0, 1, 2, 3, 4, 5, 20]);
        assert_eq!(order[60..62], [6, 7]);
        assert_eq!(order.len(), images.len());
        // Two short shelves with no gap between their cards are still two.
        let labels: Vec<String> = ["A", "A", "A", "B", "B", "B"].map(Into::into).into();
        let groups = crate::browse_layout::home_groups(&labels, 4);
        let images = group_image_range(&groups, 0..2, |_| 0);
        assert_eq!(shown_cards_first(&groups, &images, 2), [0, 1, 3, 4, 2, 5]);
    }
}
