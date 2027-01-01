//! In-memory interface tests: no desktop window, account or audio engine.
//! One program, so the generated interface is linked once and tests run in
//! parallel. Slint keeps its platform per thread, which isolates each test.
mod browse_tiles;
mod desktop_ui;
mod equalizer_ui;
mod harness;
mod jam_layout;
mod library_browse_ui;
mod listening_controls;
mod lyrics_backdrop;
mod lyrics_ui;
mod music_feedback_ui;
mod now_playing_ui;
mod playlist_loading_ui;
mod playlist_scroll_ui;
mod search_suggestions_ui;
mod settings_ui;
mod song_menu_identity;
mod support;
mod typed_search_ui;
mod ui_chrome;
mod updater_ui;
