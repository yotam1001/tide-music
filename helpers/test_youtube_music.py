import importlib.util
import io
import os
import re
from contextlib import closing
import json
import sqlite3
import time
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch
import youtube_music
from youtube_music import (LOGIN_SECONDS, MAX_RADIO_TRACKS, MAX_TRACKS, MAX_LIBRARY_CARDS, MAX_SEARCH_CARDS, MAX_SUPERMIX_SHELVES, MAX_HOME_CARDS, MAX_HOME_ITEMS_PER_SHELF,
                          MAX_HOME_SHELVES, MUSIC_URL, artwork_url, featured_artwork_url, connect, connect_existing, create_client, main,
                          music_cookies, cookie_matches_music, read_cookie_database, CookieReadError, CookieSelectionError,
                          read_music_cookies, remove_login_profile, radio_tracks, run,
                          selected_zen_database, session_headers, switch_account, tracks,
                          validate_session, wait_for_login, zen_executable, request_failure, verified_request_failure)


class FakeClient:
    def get_account_info(self):
        return {"accountName": "Fixture listener"}

    def get_library_playlists(self, limit):
        return [{"playlistId": "PLfixture", "title": "Queue", "count": 2}] * limit

    def get_playlist(self, playlist, limit):
        return {"tracks": [{"videoId": "K4DyBUG242c", "title": "Song"}] * limit}

    def get_liked_songs(self, limit):
        return self.get_playlist("LM", limit)


def run_main(payload):
    """Send main() one request on a fake stdin and return what it printed."""
    stdin = SimpleNamespace(buffer=io.BytesIO(payload))
    stdout = io.StringIO()
    with patch("youtube_music.sys.stdin", stdin), patch("youtube_music.sys.stdout", stdout):
        main()
    return stdout.getvalue()


class ArtistTests(unittest.TestCase):
    artist = "UC1234567890123456789012"
    other = "UCabcdefghijklmnopqrstuv"

    def test_resolution_matches_seed_and_never_guesses_from_uploader(self):
        client = SimpleNamespace(get_watch_playlist=MagicMock(return_value={"tracks": [
            {"videoId": "00000000001", "artists": [{"id": self.other, "name": "Other"}]},
            {"videoId": "K4DyBUG242c", "artists": [None, {"id": "https://evil.invalid", "name": "Bad"},
                {"id": self.artist, "name": "Band"}, {"id": self.artist, "name": "Duplicate"},
                {"id": self.other, "name": "Guest"}]}]}))
        result = run(client, {"action": "artists", "video_id": "K4DyBUG242c"})
        self.assertEqual(result, {"type": "artists", "artists": [
            {"id": self.artist, "name": "Band"}, {"id": self.other, "name": "Guest"}]})
        client.get_watch_playlist.assert_called_once_with(videoId="K4DyBUG242c", limit=1)
        client.get_watch_playlist.return_value = {"tracks": [{"videoId": "00000000001"}]}
        self.assertEqual(run(client, {"action": "artists", "video_id": "K4DyBUG242c"})["artists"], [])

    def test_invalid_id_cannot_reach_api(self):
        client = MagicMock()
        for value in (None, True, "https://evil.invalid", "bad", "UC" + "a" * 23):
            self.assertEqual(run(client, {"action": "artist", "id": value}),
                             {"type": "error", "code": "artist_unavailable"})
        self.assertEqual(run(client, {"action": "artists", "video_id": "bad/url"})["code"], "artist_unavailable")
        self.assertEqual(client.mock_calls, [])

    def test_top_songs_preserve_upstream_order_bound_and_canonical_identity(self):
        songs = [{"videoId": f"{i:011}", "title": f"Song {i}"} for i in range(60)]
        client = SimpleNamespace(get_artist=MagicMock(return_value={"name": "Band", "channelId": self.other,
                    "songs": {"browseId": "PLfixture", "results": songs[:5]}}),
                    get_playlist=MagicMock(return_value={"tracks": songs}))
        result = run(client, {"action": "artist", "id": self.artist})
        self.assertEqual(result["type"], "artist")
        self.assertEqual(len(result["tracks"]), 50)
        self.assertEqual([t["title"] for t in result["tracks"]], [f"Song {i}" for i in range(50)])
        self.assertEqual(result["tracks"][0]["artists"], [{"id": self.artist, "name": "Band"}])
        self.assertTrue(result["truncated"])
        client.get_playlist.assert_called_once_with("PLfixture", limit=51)

    def test_artist_releases_keep_their_section_and_valid_album_identity(self):
        client = SimpleNamespace(get_artist=MagicMock(return_value={
            "name": "Band",
            "albums": {"results": [
                {"browseId": "MPREalbum123", "title": "Album"},
                {"browseId": "not-an-album", "title": "Invalid"},
            ]},
            "singles": {"results": [{"browseId": "MPREsingle123", "title": "Single"}]},
        }))
        result = run(client, {"action": "artist", "id": self.artist})
        self.assertEqual([(r["id"], r["shelf"]) for r in result["releases"]], [
            ("MPREalbum123", "Albums"), ("MPREsingle123", "Singles & EPs"),
        ])

    def test_optional_expansion_failure_retains_playable_top_songs(self):
        song = {"videoId": "K4DyBUG242c", "title": "First"}
        client = SimpleNamespace(get_artist=MagicMock(return_value={"name": "Band", "songs": {
            "browseId": "PLfixture", "results": [song, song, {"videoId": "00000000001", "isAvailable": False}]}}),
            get_playlist=MagicMock(side_effect=TimeoutError("private source")))
        result = run(client, {"action": "artist", "id": self.artist})
        self.assertEqual([t["title"] for t in result["tracks"]], ["First"])
        self.assertNotIn("private source", json.dumps(result))
        self.assertFalse(result["truncated"])
        client.get_playlist.side_effect = None
        for expansion in ([], [{"videoId": "00000000001", "isAvailable": False}]):
            client.get_playlist.return_value = {"tracks": expansion}
            result = run(client, {"action": "artist", "id": self.artist})
            self.assertEqual([t["title"] for t in result["tracks"]], ["First"])
        client.get_artist.return_value = {}
        self.assertEqual(run(client, {"action": "artist", "id": self.artist})["code"], "artist_unavailable")


class ProviderTests(unittest.TestCase):
    def test_track_and_home_duration_metadata_is_optional_and_validated(self):
        for data, expected in [
            ({"duration_seconds": 245}, 245), ({"duration": "4:05"}, 245),
            ({"duration": "1:02:03"}, 3723), ({"duration": "LIVE"}, None),
            ({"duration": "4:99"}, None), ({"duration_seconds": True}, None),
            ({"duration_seconds": -1}, None), ({}, None),
        ]:
            song = {"videoId": "K4DyBUG242c", "title": "Fixture", **data}
            self.assertEqual(tracks([song])[0]["duration_seconds"], expected)
            client = SimpleNamespace(get_home=lambda limit: [{"title": "Fixture", "contents": [song]}])
            self.assertEqual(run(client, {"action": "home"})["cards"][0]["duration_seconds"], expected)

    def test_content_denial_requires_identity_rejection_before_reconnect(self):
        for status in (401, 403):
            failure = RuntimeError("private content must not be returned")
            failure.response = SimpleNamespace(status_code=status)
            client = SimpleNamespace(get_account_info=MagicMock(return_value={"accountName": "Fixture"}))
            self.assertEqual(verified_request_failure(failure, client)["code"], "request")
            client.get_account_info.assert_called_once()
            for unknown in (None, {}, {"accountName": ""}):
                client.get_account_info.return_value = unknown
                self.assertEqual(verified_request_failure(failure, client)["code"], "request")
            for transient in (TimeoutError("private"), KeyError("private"), RuntimeError("Server returned HTTP 500:")):
                client.get_account_info.side_effect = transient
                self.assertEqual(verified_request_failure(failure, client)["code"], "request")
            rejected = RuntimeError("Server returned HTTP 401: private")
            client.get_account_info.side_effect = rejected
            self.assertEqual(verified_request_failure(failure, client)["code"], "session")

    def test_anonymous_account_response_is_session_failure_without_private_data(self):
        def get_account_info(flag):
            response = {"responseContext": {"serviceTrackingParams": [
                {"params": [{"key": "logged_in", "value": flag}]}]},
                "private": "never disclose fixture"}
            raise KeyError(str(response))
        for flag, code in [("0", "session"), ("1", "request")]:
            try:
                get_account_info(flag)
            except KeyError as error:
                self.assertEqual(request_failure(error), {"type": "error", "code": code})

    def test_reconnect_preserves_selected_account_and_classifies_transport_failure(self):
        with patch("youtube_music.selected_zen_database", return_value=Path("fixture")), \
                patch("youtube_music.read_cookie_database", return_value=[
                    {"name": "__Secure-3PAPISID", "value": "fixture", "domain": ".youtube.com"}]), \
                patch("youtube_music.validate_session", return_value=True) as validate:
            result = connect_existing("fixture", 1)
            self.assertEqual(result["headers"]["x-goog-authuser"], "1")
            validate.assert_called_once_with(result["headers"])
            validate.reset_mock()
            for invalid in [-1, 10, True, "1"]:
                self.assertEqual(connect_existing("fixture", invalid), {"type": "error", "code": "session"})
            validate.assert_not_called()
            validate.side_effect = TimeoutError("private")
            self.assertEqual(connect_existing("fixture", 1), {"type": "error", "code": "request"})
    def test_temporary_service_failures_keep_credentials_out_of_results(self):
        for status in [429, 500, 503, None]:
            error = RuntimeError("private fixture must never appear in output")
            error.response = SimpleNamespace(status_code=status)
            result = request_failure(error)
            self.assertEqual(result, {"type": "error", "code": "request"})
            self.assertNotIn("private fixture", json.dumps(result))

    def test_suggestions_preserve_provider_order_and_bound_untrusted_text(self):
        client = FakeClient()
        client.get_search_suggestions = MagicMock(return_value=[
            "First", None, "First", "Second", "Third", "Fourth", "Fifth", "Sixth"])
        result = run(client, {"action": "suggestions", "query": "  tide  "})
        self.assertEqual(result, {"type": "suggestions", "items": [
            "First", "Second", "Third", "Fourth", "Fifth"]})
        client.get_search_suggestions.assert_called_once_with("tide")
        self.assertEqual(run(client, {"action": "suggestions", "query": "x"})["items"], [])

    def test_radio_filters_seed_duplicates_malformed_and_unavailable_tracks(self):
        client = FakeClient()
        items = [None, "unsupported", {}, {"videoId": "bad/id"}, {"videoId": 12345678901},
                 {"videoId": "K4DyBUG242c", "title": "Seed", "counterpart": {"videoId": "00000000004"}},
                 {"videoId": "00000000004", "title": "Seed music video"},
                 {"videoId": "00000000005", "title": "Disliked", "likeStatus": "DISLIKE"},
                 {"videoId": "00000000001", "title": "Unavailable", "isAvailable": False},
                 {"videoId": "00000000002", "title": "First", "artists": [None, {}, {"name": "Artist"}]},
                 {"videoId": "00000000002", "title": "Duplicate"},
                 {"videoId": "00000000003", "title": "Second", "artists": "unsupported", "album": "unsupported"}]
        client.get_watch_playlist = MagicMock(return_value={"tracks": items})
        result = run(client, {"action": "radio", "video_id": "K4DyBUG242c"})
        client.get_watch_playlist.assert_called_once_with(videoId="K4DyBUG242c", limit=25, radio=True)
        self.assertEqual([track["title"] for track in result["tracks"]], ["First", "Second"])
        self.assertEqual(result["tracks"][0]["artist"], "Artist")
        self.assertEqual(result["tracks"][1]["artist"], "")
        self.assertEqual(result["tracks"][1]["album"], "")
        self.assertEqual(result["tracks"][0]["source"], "https://www.youtube.com/watch?v=00000000002")
        self.assertFalse(result["truncated"])

    def test_radio_prefers_verified_album_counterpart_without_duplicates(self):
        album_track = {"videoId": "00000000002", "title": "Studio version",
                       "videoType": "MUSIC_VIDEO_TYPE_ATV", "length": "3:01"}
        music_video = {"videoId": "00000000001", "title": "Video with intro",
                       "videoType": "MUSIC_VIDEO_TYPE_OMV", "length": "4:23",
                       "counterpart": album_track}
        podcast = {"videoId": "00000000003", "videoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"}
        result = radio_tracks([music_video, album_track, podcast], "K4DyBUG242c")
        self.assertEqual(len(result), 1)
        self.assertEqual(result[0]["source"], "https://www.youtube.com/watch?v=00000000002")
        self.assertEqual(result[0]["duration_seconds"], 181)
        self.assertEqual(radio_tracks([music_video, album_track], "00000000002"), [])

    def test_radio_caps_api_overshoot_and_only_uses_read_endpoint(self):
        client = SimpleNamespace(get_watch_playlist=MagicMock(return_value={"tracks": [
            {"videoId": f"{i:011}", "title": f"Track {i}"} for i in range(1, 201)]}))
        result = run(client, {"action": "radio", "video_id": "K4DyBUG242c"})
        self.assertEqual(len(result["tracks"]), MAX_RADIO_TRACKS)
        self.assertEqual(result["tracks"][-1]["title"], "Track 25")
        self.assertTrue(result["truncated"])
        client.get_watch_playlist.assert_called_once()

    def test_radio_empty_and_failures_are_bounded_generic_results(self):
        client = SimpleNamespace(get_watch_playlist=MagicMock(),
                                 get_account_info=MagicMock(return_value={"accountName": "Fixture"}))
        empty = {"type": "tracks", "tracks": [], "truncated": False}
        for invalid in [None, 12345678901, "bad", "https://other.test"]:
            self.assertEqual(run(client, {"action": "radio", "video_id": invalid}), empty)
        client.get_watch_playlist.assert_not_called()
        for malformed in [None, [], {}, {"tracks": None}, {"tracks": "unsupported"}, {"tracks": []}]:
            client.get_watch_playlist.return_value = malformed
            self.assertEqual(run(client, {"action": "radio", "video_id": "K4DyBUG242c"}), empty)
        client.get_watch_playlist.side_effect = ValueError("private headers must not be returned")
        self.assertEqual(run(client, {"action": "radio", "video_id": "K4DyBUG242c"}),
                         {"type": "error", "code": "request"})
        for status in [401, 403]:
            failure = RuntimeError("private headers must not be returned")
            failure.response = SimpleNamespace(status_code=status)
            client.get_watch_playlist.side_effect = failure
            self.assertEqual(run(client, {"action": "radio", "video_id": "K4DyBUG242c"}),
                             {"type": "error", "code": "request"})
            client.get_watch_playlist.side_effect = RuntimeError(f"Server returned HTTP {status}: private fixture")
            self.assertEqual(run(client, {"action": "radio", "video_id": "K4DyBUG242c"}),
                             {"type": "error", "code": "request"})

    def test_all_search_keeps_youtube_music_sections_and_supported_kinds(self):
        client = SimpleNamespace(search=MagicMock(return_value=[
            {"category": "Top result", "resultType": "artist", "title": "Band",
             "artists": [{"name": "Band", "id": "UC1234567890123456789012"}]},
            {"category": "Songs", "resultType": "song", "videoId": "00000000001", "title": "Hit",
             "artists": [{"name": "Band"}], "played": "Listen again"},
            {"category": "Artists", "resultType": "artist", "artist": "Other",
             "browseId": "UC0000000000000000000000"},
            {"category": "Videos", "resultType": "video", "videoId": "00000000002", "title": "Clip"},
            {"category": "Albums", "resultType": "album", "browseId": "MPREb_fixture", "title": "Record",
             "artist": "Band"},
            {"category": "Community playlists", "resultType": "playlist", "browseId": "VLPLfixture",
             "title": "Mix", "author": "Someone"},
            {"category": "Songs", "resultType": "song", "videoId": "00000000001", "title": "Duplicate"},
            {"category": "Songs", "resultType": "song", "videoId": "00000000003", "title": "Later song"},
        ]))
        result = run(client, {"action": "search", "kind": "all", "query": "band"})
        client.search.assert_called_once_with("band", limit=MAX_SEARCH_CARDS)
        self.assertEqual(result["kind"], "all")
        self.assertEqual([(c["kind"], c["shelf"]) for c in result["cards"]], [
            ("artist", "Top result"), ("song", "Songs"), ("song", "Songs"), ("artist", "Artists"),
            ("song", "Videos"), ("album", "Albums"), ("playlist", "Community playlists")])
        self.assertEqual(result["cards"][0]["id"], "UC1234567890123456789012")
        self.assertEqual(result["cards"][0]["title"], "Band")
        self.assertEqual(result["cards"][0]["subtitle"], "", "An artist must not repeat its own name")
        self.assertEqual(result["cards"][6]["id"], "PLfixture")
        self.assertEqual(result["cards"][5]["subtitle"], "Band")

    def test_all_search_keeps_a_video_top_result_and_puts_songs_next(self):
        client = SimpleNamespace(search=MagicMock(return_value=[
            {"category": "Top result", "resultType": "video", "videoId": "00000000001", "title": "Live set",
             "artists": [{"name": "Band"}]},
            {"category": "More from YouTube", "resultType": "video", "videoId": "00000000002", "title": "Cover"},
            {"category": None, "resultType": "artist", "artist": "Other", "browseId": "UC0000000000000000000000"},
            {"category": None, "resultType": "video", "videoId": "00000000003", "title": "Talk",
             "videoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"},
            {"category": None, "resultType": "song", "videoId": "00000000004", "title": "Hit"},
        ]))
        cards = run(client, {"action": "search", "kind": "all", "query": "band"})["cards"]
        self.assertEqual([(c["kind"], c["shelf"], c["title"]) for c in cards], [
            ("song", "Top video", "Live set"), ("song", "Songs", "Hit"),
            ("song", "Videos", "Cover"), ("artist", "Artists", "Other")])
        self.assertEqual(cards[1]["subtitle"], "")

    def search_titles(self, kind, query, rows):
        client = MagicMock()
        client._send_request = MagicMock(return_value={})
        items = [{"category": category, "resultType": result, "videoId": f"{index:011}", "title": title,
                  "artists": [{"name": name} for name in names]}
                 for index, (category, result, title, names) in enumerate(rows)]
        client.search.return_value = items
        # Reading the next page's token needs ytmusicapi, which some CI jobs lack.
        with patch("youtube_music.next_search_token", return_value=None):
            cards = run(client, {"action": "search", "kind": kind, "query": query})["cards"]
        self.assertEqual(len(cards), len(rows))
        return [(card["title"], card["subtitle"], card["shelf"]) for card in cards]

    def test_song_search_puts_the_named_song_and_artist_first(self):
        def order(query, *songs):
            return [title + "/" + artist for title, artist, _ in self.search_titles(
                "songs", query, [("Songs", "song", title, artists) for title, artists in songs])]
        rows = [("Headlines", ["Drake"]), ("One Dance", ["delyah"]), ("One Dance", ["Cletus Eazy Drake"]),
                ("One Dance (Live)", ["Drake"]), ("One Dance (feat. Wizkid & Kyla)", ["Drake", "Wizkid"])]
        expected = ["One Dance (feat. Wizkid & Kyla)/Drake, Wizkid", "One Dance (Live)/Drake",
                    "Headlines/Drake", "One Dance/delyah", "One Dance/Cletus Eazy Drake"]
        for query in ("one dance drake", "Drake - One Dance", "one dance by drake", "one dance drake wizkid"):
            self.assertEqual(order(query, *rows)[0], expected[0], query)
        self.assertEqual(order("one dance drake", *rows), expected)
        self.assertEqual(order("one dance drake", ("One Dance (Live / Remastered)", ["Drake"]),
                               ("One Dance (2016 Remaster)", ["Drake"]))[0], "One Dance (2016 Remaster)/Drake")
        # A title, an artist or extra words alone keep YouTube Music's order.
        for query in ("one dance", "drake", "one dance drake slowed", "!!!"):
            self.assertEqual(order(query, *rows), [t + "/" + ", ".join(a) for t, a in rows], query)
        for query, title, artist in [("humble kendrick", "HUMBLE.", "Kendrick Lamar"),
                                     ("deja vu beyonce", "D\u00e9j\u00e0 Vu", "Beyonc\u00e9"),
                                     ("dont stop me now queen", "Don\u2019t Stop Me Now - Remastered 2011", "Queen"),
                                     ("blinding lights weeknd", "Blinding Lights", "The Weeknd")]:
            self.assertEqual(order(query, ("Other", ["Someone"]), (title, [artist]))[0], title + "/" + artist)
        self.assertEqual(order("iron maiden", ("The Trooper", ["Iron Maiden"]), ("Iron Maiden", ["Iron Maiden"]))[0],
                         "The Trooper/Iron Maiden")
        self.assertEqual(order("love story", ("Love Story", ["Taylor Swift"]), ("Love", ["Story"]))[0],
                         "Love Story/Taylor Swift")

    def test_all_search_makes_the_named_song_the_top_result(self):
        lyrics = ("Top result", "video", "Drake - One Dance (Lyrics)", ["Some channel"])
        other, video = ("Songs", "song", "Passionfruit", ["Drake"]), ("Videos", "video", "Cover", ["Fan"])
        song, live = ("Songs", "song", "One Dance", ["Drake"]), ("Songs", "song", "One Dance (Live)", ["Drake"])
        self.assertEqual(self.search_titles("all", "one dance drake", [lyrics, other, video, live, song]), [
            ("One Dance", "Drake", "Top result"), ("One Dance (Live)", "Drake", "Songs"),
            ("Passionfruit", "Drake", "Songs"), ("Drake - One Dance (Lyrics)", "Some channel", "Videos"),
            ("Cover", "Fan", "Videos")])
        # Another version leads the songs but does not replace the top result.
        self.assertEqual([row[0] for row in self.search_titles("all", "one dance drake", [lyrics, other, live])],
                         ["Drake - One Dance (Lyrics)", "One Dance (Live)", "Passionfruit"])
        # Neither does any song replace the artist's own video of it.
        own = ("Top result", "video", "Drake - One Dance (Official Video)", ["Drake"])
        self.assertEqual([row[0] for row in self.search_titles("all", "one dance drake", [own, other, song])],
                         ["Drake - One Dance (Official Video)", "One Dance", "Passionfruit"])

    def test_all_search_names_the_artist_of_songs_under_an_artist_top_result(self):
        artist = {"name": "Band", "id": "UC1234567890123456789012"}
        client = SimpleNamespace(search=MagicMock(return_value=[
            {"category": "Top result", "resultType": "artist", "artists": [artist]},
            {"category": None, "resultType": "song", "videoId": "00000000001", "title": "Hit", "artists": []},
            {"category": None, "resultType": "album", "browseId": "MPREb_fixture", "title": "Record"},
            {"category": None, "resultType": "song", "videoId": "00000000002", "title": "Unknown", "artists": []},
        ]))
        cards = run(client, {"action": "search", "kind": "all", "query": "band"})["cards"]
        self.assertEqual([(c["title"], c["subtitle"]) for c in cards],
                         [("Band", ""), ("Hit", "Band"), ("Unknown", ""), ("Record", "")])
        self.assertEqual(cards[1]["artists"], [artist])

    def test_home_adds_a_varied_recent_listening_shelf_after_two_shelves(self):
        shelves = [{"title": "Quick picks", "contents": [{"videoId": "00000000001", "title": "Pick"}]},
                   {"title": "Mixed for you", "contents": [{"videoId": "00000000002", "title": "Mix"}]},
                   {"title": "New releases", "contents": [{"videoId": "00000000004", "title": "New"}]}]
        history = [{"videoId": "0000000000a", "title": "Recent A", "artists": [{"name": "Alpha"}]},
                   {"videoId": "0000000000b", "title": "Recent B", "artists": [{"name": "Beta"}]}]
        lists = {
            "0000000000a": [{"videoId": f"0000000001{i}", "title": f"A{i}", "artists": [{"name": "Same"}]}
                            for i in range(5)],
            "0000000000b": [{"videoId": f"0000000002{i}", "title": f"B{i}", "artists": [{"name": f"B{i}"}]}
                            for i in range(5)],
        }
        watch = MagicMock(side_effect=lambda videoId, limit: {"tracks": lists[videoId]})
        client = SimpleNamespace(get_home=lambda limit: shelves, get_history=lambda: history,
                                 get_watch_playlist=watch)
        cards = run(client, {"action": "home"})["cards"]
        shelves_in_order = list(dict.fromkeys(c["shelf"] for c in cards))
        self.assertEqual(shelves_in_order, ["Quick picks", "Mixed for you",
                                            "Based on your recent listening", "New releases"])
        mixed = [c for c in cards if c["shelf"] == "Based on your recent listening"]
        # Both seeds contribute, interleaved; one artist gives at most two.
        self.assertEqual({c["title"][0] for c in mixed[:2]}, {"A", "B"})
        self.assertEqual(sum(c["subtitle"] == "Same" for c in mixed), 2)
        self.assertEqual(watch.call_count, 2)
        self.assertNotIn("radio", watch.call_args.kwargs)
        client.get_history = MagicMock(side_effect=RuntimeError("private"))
        self.assertEqual(len(run(client, {"action": "home"})["cards"]), 3)

    def test_autoplay_uses_the_personalized_up_next_and_skips_excluded_songs(self):
        items = [{"videoId": "K4DyBUG242c", "title": "Seed"}]
        items += [{"videoId": f"{i:011}", "title": f"Track {i}"} for i in range(1, 61)]
        client = SimpleNamespace(get_watch_playlist=MagicMock(return_value={"tracks": items}))
        exclude = [f"{i:011}" for i in range(1, 11)] + ["bad", 7, "K4DyBUG242c"]
        result = run(client, {"action": "autoplay", "video_id": "K4DyBUG242c", "exclude": exclude})
        # No radio params: the account's own Up next queue, read far enough to
        # cover the excluded songs.
        client.get_watch_playlist.assert_called_once_with(videoId="K4DyBUG242c", limit=MAX_RADIO_TRACKS + 11)
        self.assertEqual(len(result["tracks"]), MAX_RADIO_TRACKS)
        self.assertEqual(result["tracks"][0]["title"], "Track 11")
        self.assertNotIn("Seed", [track["title"] for track in result["tracks"]])
        self.assertFalse(result["truncated"])

    def test_autoplay_blends_the_starting_playlists_radio_with_up_next(self):
        def watch(videoId=None, playlistId=None, limit=25, radio=False):
            if playlistId:
                self.assertEqual(playlistId, "RDAMPLPLmine")
                return {"tracks": [{"videoId": "0000000000p", "title": "From playlist"},
                                   {"videoId": "00000000001", "title": "Played"}]}
            return {"tracks": [{"videoId": "0000000000u", "title": "Up next"},
                               {"videoId": "0000000000p", "title": "Duplicate"}]}
        client = SimpleNamespace(get_watch_playlist=MagicMock(side_effect=watch))
        result = run(client, {"action": "autoplay", "video_id": "K4DyBUG242c",
                              "exclude": ["00000000001"], "playlist_id": "PLmine"})
        self.assertEqual([t["title"] for t in result["tracks"]], ["From playlist", "Up next"])
        no_context = run(client, {"action": "autoplay", "video_id": "K4DyBUG242c"})
        self.assertEqual([t["title"] for t in no_context["tracks"]], ["Up next", "Duplicate"])

    def test_autoplay_falls_back_to_song_radio_when_up_next_has_nothing_new(self):
        up_next = {"tracks": [{"videoId": "00000000001", "title": "Played"}]}
        radio = {"tracks": [{"videoId": "00000000001", "title": "Played"},
                            {"videoId": "00000000002", "title": "New"}]}
        client = SimpleNamespace(get_watch_playlist=MagicMock(side_effect=[up_next, radio]))
        result = run(client, {"action": "autoplay", "video_id": "K4DyBUG242c", "exclude": ["00000000001"]})
        self.assertEqual([track["title"] for track in result["tracks"]], ["New"])
        self.assertEqual(client.get_watch_playlist.call_args_list[1].kwargs["radio"], True)

    def test_autoplay_inputs_and_failures_are_bounded(self):
        client = SimpleNamespace(get_watch_playlist=MagicMock(return_value={"tracks": []}),
                                 get_account_info=MagicMock(return_value={"accountName": "Fixture"}))
        empty = {"type": "tracks", "tracks": [], "truncated": False}
        self.assertEqual(run(client, {"action": "autoplay", "video_id": "bad"}), empty)
        client.get_watch_playlist.assert_not_called()
        huge = [f"{i:011}" for i in range(5000)]
        run(client, {"action": "autoplay", "video_id": "K4DyBUG242c", "exclude": huge})
        self.assertLessEqual(client.get_watch_playlist.call_args_list[0].kwargs["limit"], 150)
        client.get_watch_playlist.side_effect = ValueError("private headers must not be returned")
        self.assertEqual(run(client, {"action": "autoplay", "video_id": "K4DyBUG242c"}),
                         {"type": "error", "code": "request"})

    def test_artwork_chooses_small_safe_public_thumbnail_and_watch_variant(self):
        candidates = [{"url": "https://i.ytimg.com/large.jpg", "width": 512, "height": 512},
                      {"url": "https://lh3.googleusercontent.com/small", "width": 96, "height": 96},
                      {"url": "https://yt3.ggpht.com/exact", "width": 160, "height": 160}]
        self.assertEqual(artwork_url({"thumbnails": candidates}), "https://yt3.ggpht.com/exact")
        self.assertEqual(artwork_url({"thumbnail": candidates[:2]}), "https://lh3.googleusercontent.com/small")
        self.assertEqual(artwork_url({"thumbnails": candidates + [
            {"url": "https://i.ytimg.com/old-small", "width": 120, "height": 120}
        ]}), "https://yt3.ggpht.com/exact")
        self.assertEqual(tracks([{"videoId": "K4DyBUG242c", "thumbnail": candidates}])[0]["artwork_url"],
                         "https://yt3.ggpht.com/exact")
        client = FakeClient()
        client.get_library_playlists = lambda limit: [{"playlistId": "PLfixture", "thumbnails": candidates}]
        client.get_home = lambda limit: [{"contents": [{"videoId": "K4DyBUG242c", "thumbnails": candidates}]}]
        self.assertEqual(run(client, {"action": "library"})["playlists"][0]["artwork_url"], "https://yt3.ggpht.com/exact")
        self.assertEqual(run(client, {"action": "home"})["cards"][0]["artwork_url"], "https://yt3.ggpht.com/exact")

    def test_featured_cover_uses_public_size_variant_without_changing_small_cover(self):
        small = "https://yt3.googleusercontent.com/example=w120-h120-l90-rj"
        item = {"thumbnails": [{"url": small, "width": 120, "height": 120}]}
        self.assertEqual(artwork_url(item), small)
        self.assertEqual(featured_artwork_url(item, small),
                         "https://yt3.googleusercontent.com/example=w320-h320-l90-rj")
        self.assertIsNone(featured_artwork_url({}, small + "?signed=fixture"))
        self.assertIsNone(featured_artwork_url({}, small.replace("googleusercontent.com", "ytimg.com")))

    def test_artwork_rejects_unsafe_urls_and_malformed_thumbnails(self):
        for url in ["http://i.ytimg.com/a", "https://i.ytimg.com.evil.test/a", "https://evilytimg.com/a",
                    "https://user:password@i.ytimg.com/a", "https://127.0.0.1/a", "https://i.ytimg.com:8080/a",
                    "https://i.ytimg.com:bad/a", "https://i.ytimg.com/a\nheader", "https://[bad/a",
                    "https://i.ytimg.com/" + "x" * 2048]:
            self.assertIsNone(artwork_url({"thumbnails": [{"url": url, "width": 120, "height": 120}]}))
        for thumbnails in [None, {}, "unsupported", [None, "unsupported", {}]]:
            self.assertIsNone(artwork_url({"thumbnails": thumbnails}))
        self.assertIsNone(artwork_url({"thumbnails": [{}] * 32 + [{"url": "https://i.ytimg.com/a"}]}))

    def test_library_limit(self):
        result = run(FakeClient(), {"action": "library"})
        self.assertEqual(len(result["playlists"]), MAX_LIBRARY_CARDS)
        self.assertTrue(result["truncated"])

    @staticmethod
    def paged_library(count, denied=()):
        """A real client over canned playlist pages of 25, and its request log."""
        if not all(importlib.util.find_spec(name) for name in ("requests", "ytmusicapi")):
            raise unittest.SkipTest("needs the provider packages, which the scripts job installs")
        def item(i):
            return {"musicTwoRowItemRenderer": {
                "title": {"runs": [{"text": f"List {i}", "navigationEndpoint": {
                    "browseEndpoint": {"browseId": f"VLPLfixture{i:04}"}}}]},
                "subtitle": {"runs": [{"text": "Owner"}, {"text": " • "}, {"text": "12 tracks"}]},
                "thumbnailRenderer": {"musicThumbnailRenderer": {"thumbnail": {"thumbnails": []}}}}}

        def grid(start):
            end = min(count, start + 25)
            page = {"items": [item(i) for i in range(start, end)]}
            if end < count:
                page["continuations"] = [{"nextContinuationData": {"continuation": f"page{end}%253D"}}]
            return page

        client, session = create_client({"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"})
        session.close()
        seen = []

        def send(endpoint, body, additional=""):
            page = int(additional.split("ctoken=page")[1].split("%")[0]) if additional else 0
            seen.append(endpoint if endpoint != "browse" else page)
            if seen[-1] in denied:
                raise RuntimeError("Server returned HTTP 401: Unauthorized.")
            if endpoint == "account/account_menu":
                return {"actions": [{"openPopupAction": {"popup": {"multiPageMenuRenderer": {"header": {
                    "activeAccountHeaderRenderer": {"accountName": {"runs": [{"text": "Fixture"}]},
                                                    "accountPhoto": {"thumbnails": [{"url": "x"}]}}}}}}}]}
            if additional:
                return {"continuationContents": {"gridContinuation": grid(page)}}
            first = grid(0)
            first["items"].insert(0, {})
            return {"contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {
                "sectionListRenderer": {"contents": [{"gridRenderer": first}]}}}}]}}}

        client._send_request = send
        return client, seen

    def test_startup_verifies_after_one_page_and_misses_no_playlist(self):
        for count, pages in ((1000, 40), (1100, 41), (26, 2)):
            client, seen = self.paged_library(count)
            first = run(client, {"action": "library", "first_page": True})
            self.assertEqual(first["account"], "Fixture")
            self.assertEqual(len(first["playlists"]), 25)
            self.assertFalse(first["truncated"])
            self.assertEqual(sorted(seen, key=str), [0, "account/account_menu"])
            self.assertEqual(first["more"], {"token": "page25%253D", "loaded": 25})
            client, more_seen = self.paged_library(count)
            rest = run(client, {"action": "librarymore", **first["more"]})
            whole = run(self.paged_library(count)[0], {"action": "library"})
            self.assertEqual(first["playlists"] + rest["playlists"], whole["playlists"])
            self.assertEqual(rest["truncated"], whole["truncated"])
            self.assertEqual(whole["truncated"], count > MAX_LIBRARY_CARDS)
            # The first page is not read twice, and the account is not asked again.
            self.assertEqual(more_seen, list(range(25, pages * 25, 25)))
            self.assertNotIn("more", whole)

    def test_startup_with_a_small_library_adds_no_request(self):
        for count in (0, 3, 25):
            client, seen = self.paged_library(count)
            result = run(client, {"action": "library", "first_page": True})
            self.assertEqual((len(result["playlists"]), len(seen)), (count, 2))
            self.assertNotIn("more", result)

    def test_startup_falls_back_to_the_whole_library(self):
        # An app that does not ask for one page, or a token Tide cannot pass on.
        client, seen = self.paged_library(60)
        self.assertEqual(len(run(client, {"action": "library"})["playlists"]), 60)
        with patch("youtube_music._CONTINUATION_RE", re.compile("never")):
            client, seen = self.paged_library(60)
            result = run(client, {"action": "library", "first_page": True})
        self.assertEqual((len(result["playlists"]), len(seen)), (60, 4))
        self.assertNotIn("more", result)

    def test_startup_never_verifies_a_rejected_account(self):
        client, _ = self.paged_library(1000, denied=("account/account_menu",))
        with self.assertRaises(RuntimeError) as failure:
            run(client, {"action": "library", "first_page": True})
        self.assertEqual(verified_request_failure(failure.exception, client), {"type": "error", "code": "session"})
        # A denied later page does not end a session the account check accepts.
        client, _ = self.paged_library(1000, denied=(50,))
        with self.assertRaises(RuntimeError) as failure:
            run(client, {"action": "librarymore", "token": "page25%253D", "loaded": 25})
        self.assertEqual(verified_request_failure(failure.exception, client), {"type": "error", "code": "request"})

    def test_library_continuation_rejects_unsafe_input(self):
        client = MagicMock()
        for token, loaded in (("a&b=c", 25), ("", 25), (None, 25), ("a" * 4097, 25),
                              ("ok", -1), ("ok", True), ("ok", MAX_LIBRARY_CARDS + 1), ("ok", "25")):
            self.assertEqual(run(client, {"action": "librarymore", "token": token, "loaded": loaded}),
                             {"type": "error", "code": "request"})
        self.assertEqual(client.mock_calls, [])

    def test_supermix_resolves_fresh_account_mix_outside_the_home_display_rows(self):
        shelf = lambda playlist: {"contents": [{"title": "My Supermix", "playlistId": playlist}]}
        client = SimpleNamespace(
            get_home=MagicMock(side_effect=[
                [{"contents": []}] * 7 + [shelf("RDTMAKfixtureOne")],
                [shelf("RDTMAKfixtureTwo")]]),
            get_watch_playlist=MagicMock(return_value={"tracks": [
                {"videoId": "K4DyBUG242c", "title": "Personal song"}]}))
        for playlist in ("RDTMAKfixtureOne", "RDTMAKfixtureTwo"):
            result = run(client, {"action": "supermix"})
            client.get_home.assert_called_with(limit=MAX_SUPERMIX_SHELVES)
            client.get_watch_playlist.assert_called_with(playlistId=playlist, limit=50)
            self.assertEqual([track["title"] for track in result["tracks"]], ["Personal song"])
            self.assertFalse(result["truncated"])
        self.assertEqual(client.get_home.call_count, 2)

    def test_supermix_does_not_substitute_other_mixes_or_public_playlists(self):
        client = SimpleNamespace(get_home=MagicMock(), get_watch_playlist=MagicMock())
        unavailable = {"type": "error", "code": "supermix_unavailable"}
        for shelves in [None, {}, [None, {"contents": "unsupported"}],
                        [{"contents": [None, "unsupported",
                            {"title": "My Supermix", "playlistId": "PLpublic"},
                            {"title": "Discover Mix", "playlistId": "RDTMAKother"},
                            {"title": "My Supermix 2", "playlistId": "RDTMAKotherVersion"},
                            {"title": "My Supermix", "playlistId": "https://other.test"},
                            {"title": "My Supermix", "playlistId": "RDTMAKunavailable", "isAvailable": False}]}]]:
            client.get_home.return_value = shelves
            self.assertEqual(run(client, {"action": "supermix"}), unavailable)
        entry = {"title": "My Supermix", "playlistId": "RDTMAKfixture"}
        for shelves in [
            [{"contents": [None] * MAX_HOME_ITEMS_PER_SHELF + [entry]}],
            [{"contents": []}] * MAX_SUPERMIX_SHELVES + [{"contents": [entry]}],
        ]:
            client.get_home.return_value = shelves
            self.assertEqual(run(client, {"action": "supermix"}), unavailable)
        client.get_watch_playlist.assert_not_called()

    def test_supermix_filters_tracks_and_handles_unavailable_without_reconnect(self):
        client = SimpleNamespace(
            get_home=lambda limit: [{"contents": [{"title": "My Supermix", "playlistId": "RDTMAKfixture"}]}],
            get_watch_playlist=MagicMock())
        for data in [None, {}, {"tracks": None}, {"tracks": []}, {"tracks": [{"videoId": "bad"}]}]:
            client.get_watch_playlist.return_value = data
            self.assertEqual(run(client, {"action": "supermix"}),
                             {"type": "error", "code": "supermix_unavailable"})
        client.get_watch_playlist.return_value = {"tracks": [
            None, {"videoId": "00000000001", "title": "Unavailable", "isAvailable": False},
            {"videoId": "00000000002", "title": "Personal song"},
            {"videoId": "00000000002", "title": "Duplicate"}]}
        self.assertEqual([track["title"] for track in run(client, {"action": "supermix"})["tracks"]], ["Personal song"])
        client.get_watch_playlist.return_value = {"tracks": [
            {"videoId": f"{index:011d}", "title": f"Song {index}"} for index in range(MAX_TRACKS + 1)]}
        result = run(client, {"action": "supermix"})
        self.assertEqual(len(result["tracks"]), MAX_TRACKS)
        self.assertTrue(result["truncated"])

    def test_supermix_transport_and_content_failures_do_not_disclose_or_invalidate_session(self):
        client = SimpleNamespace(get_home=MagicMock(side_effect=TimeoutError("private fixture")))
        self.assertEqual(run(client, {"action": "supermix"}), {"type": "error", "code": "request"})
        client.get_home.side_effect = RuntimeError("Server returned HTTP 403: private fixture")
        client.get_account_info = MagicMock(return_value={"accountName": "Fixture"})
        self.assertEqual(run(client, {"action": "supermix"}), {"type": "error", "code": "request"})
        client.get_account_info.side_effect = RuntimeError("Server returned HTTP 401: private fixture")
        self.assertEqual(run(client, {"action": "supermix"}), {"type": "error", "code": "session"})

    def test_tracks_limit_and_safe_source(self):
        result = run(FakeClient(), {"action": "liked"})
        self.assertEqual(len(result["tracks"]), MAX_TRACKS)
        self.assertTrue(result["truncated"])
        self.assertEqual(result["tracks"][0]["source"], "https://www.youtube.com/watch?v=K4DyBUG242c")
        self.assertEqual(tracks([{"videoId": "https://other.example"}]), [])

    def test_home_keeps_every_requested_shelf_and_no_more(self):
        shelves = [None, {"contents": "Description"}, {"contents": None}]
        shelves += [{"title": "Personal shelf " + str(index), "contents": [
            {"videoId": f"{index:011d}", "title": "Personal song " + str(index)}
        ]} for index in range(MAX_HOME_SHELVES + 1)]
        client = SimpleNamespace(get_home=MagicMock(return_value=shelves))
        cards = run(client, {"action": "home"})["cards"]
        client.get_home.assert_called_once_with(limit=MAX_HOME_SHELVES)
        self.assertEqual(len(cards), MAX_HOME_SHELVES)
        last = MAX_HOME_SHELVES - 1
        self.assertEqual(cards[-1]["id"], f"{last:011d}")
        self.assertEqual(cards[-1]["title"], f"Personal song {last}")
        self.assertEqual(cards[-1]["shelf"], f"Personal shelf {last}")
        self.assertNotIn(f"{MAX_HOME_SHELVES:011d}", [card["id"] for card in cards])

    def test_home_caps_distinct_cards_and_items_per_shelf_even_if_api_overshoots(self):
        shelves = [{"title": str(shelf), "contents": [
            {"videoId": f"{shelf * 100 + item:011d}", "title": str(item)}
            for item in range(MAX_HOME_ITEMS_PER_SHELF + 5)
        ]} for shelf in range(MAX_HOME_SHELVES + 1)]
        client = SimpleNamespace(get_home=lambda limit: shelves)
        cards = run(client, {"action": "home"})["cards"]
        self.assertEqual(len(cards), MAX_HOME_CARDS)
        self.assertEqual(len({(card["kind"], card["id"]) for card in cards}), MAX_HOME_CARDS)
        self.assertTrue(all(int(card["title"]) < MAX_HOME_ITEMS_PER_SHELF for card in cards))

    def test_home_deduplicates_by_kind_and_id_preserving_first_metadata(self):
        client = SimpleNamespace(get_home=lambda limit: [
            {"title": "First", "contents": [
                {"videoId": "K4DyBUG242c", "title": "Original"},
                {"videoId": "K4DyBUG242c", "title": "Duplicate"},
                {"playlistId": "K4DyBUG242c", "title": "Distinct playlist"},
            ]},
            {"title": "Later", "contents": [
                {"videoId": "K4DyBUG242c", "title": "Another duplicate"},
                {"playlistId": "K4DyBUG242c", "title": "Repeated playlist"},
            ]},
        ])
        cards = run(client, {"action": "home"})["cards"]
        self.assertEqual([(card["kind"], card["title"]) for card in cards],
                         [("song", "Original"), ("playlist", "Distinct playlist")])
        self.assertEqual([card["shelf"] for card in cards], ["First", "First"])

    def test_home_skips_malformed_and_unavailable_candidates(self):
        for payload in (None, {}, "invalid", 42):
            client = SimpleNamespace(get_home=lambda limit: payload)
            self.assertEqual(run(client, {"action": "home"}), {"type": "home", "cards": []})
        client = SimpleNamespace(get_home=lambda limit: [{"contents": [
            None, [], "invalid", {}, {"videoId": ["K4DyBUG242c"]},
            {"playlistId": "bad/id"}, {"browseId": {"id": "MPREfixture"}},
            {"videoId": "K4DyBUG242c", "isAvailable": False},
            {"videoId": "K4DyBUG242c", "title": "Available", "artists": "invalid"},
        ]}])
        cards = run(client, {"action": "home"})["cards"]
        self.assertEqual(len(cards), 1)
        self.assertEqual(cards[0]["title"], "Available")
        self.assertEqual(cards[0]["subtitle"], "")

    def test_rejects_invalid_playlist_and_writes(self):
        for request in [{"action": "playlist", "id": "bad/id"}, {"action": "rate"}]:
            with self.assertRaises(ValueError):
                run(FakeClient(), request)

    def test_home_handles_mixed_package_parser_output(self):
        client = FakeClient()
        client.get_home = lambda limit: [
            {"title": "Notice", "contents": "An informational description"},
            {"title": "Listen again", "contents": [None, {}, "unsupported",
                {"title": "Album", "browseId": "MPREfixture", "type": "Album", "artists": None},
                {"title": "Artist", "browseId": "UCfixture"},
                {"title": "Mix", "playlistId": "PLfixture", "author": [{"name": "Fixture author"}]},
                {"title": "Song", "videoId": "K4DyBUG242c", "artists": [None, {"name": None}]}]},
        ]
        result = run(client, {"action": "home"})
        self.assertEqual([card["kind"] for card in result["cards"]], ["album", "artist", "playlist", "song"])
        self.assertEqual(result["cards"][2]["subtitle"], "Fixture author")
        self.assertEqual(result["cards"][3]["subtitle"], "")


class LoginTests(unittest.TestCase):
    COOKIE = {"name": "__Secure-3PAPISID", "value": "fixture", "domain": ".youtube.com", "path": "/"}

    def database(self, root, origin_attributes=True, creation_time=False):
        profile = Path(tempfile.mkdtemp(prefix="zen-login-", dir=root))
        database = profile / "cookies.sqlite"
        with closing(sqlite3.connect(database)) as connection, connection:
            extra = ", originAttributes TEXT DEFAULT ''" if origin_attributes else ""
            if creation_time:
                extra += ", creationTime INTEGER"
            connection.execute("CREATE TABLE moz_cookies (name TEXT, value TEXT, host TEXT, path TEXT, expiry INTEGER" + extra + ")")
        return profile

    def insert(self, profile, name="__Secure-3PAPISID", value="fixture", host=".youtube.com", path="/", expiry=None, attrs=None,
               creation_time=None):
        row = [name, value, host, path, expiry if expiry is not None else int(time.time()) + 3600]
        if attrs is not None:
            row.append(attrs)
        if creation_time is not None:
            row.append(creation_time)
        with closing(sqlite3.connect(profile / "cookies.sqlite")) as connection, connection:
            connection.execute("INSERT INTO moz_cookies VALUES (" + ",".join("?" for _ in row) + ")", row)

    def test_sqlite_reads_only_scoped_unexpired_default_context(self):
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root)
            for host in [".youtube.com", "youtube.com", "music.youtube.com", ".music.youtube.com"]:
                self.insert(profile, host=host, attrs="")
            self.insert(profile, name="GoogleSecret", host=".google.com", attrs="")
            self.insert(profile, name="LookalikeSecret", host=".youtube.com.evil.test", attrs="")
            self.insert(profile, name="WrongPath", path="/watch", attrs="")
            self.insert(profile, name="Expired", expiry=int(time.time()) - 1, attrs="")
            self.insert(profile, name="ContainerSecret", attrs="^userContextId=1")
            self.insert(profile, name="Oversize", value="x" * 4097, attrs="")
            cookies = read_music_cookies(profile, Path(root))
            self.assertEqual(len(cookies), 3)
            self.assertEqual({cookie["name"] for cookie in cookies}, {"__Secure-3PAPISID"})
            self.assertEqual({cookie["domain"] for cookie in cookies},
                             {".youtube.com", "music.youtube.com", ".music.youtube.com"})
            real_connect = sqlite3.connect
            observed = []
            def readonly_connect(database_uri, **kwargs):
                observed.append((database_uri, kwargs))
                return real_connect(database_uri, **kwargs)
            with patch("youtube_music.sqlite3.connect", side_effect=readonly_connect):
                self.assertEqual(len(read_music_cookies(profile, Path(root))), 3)
            self.assertTrue(observed[0][0].endswith("?mode=ro"))
            self.assertTrue(observed[0][1]["uri"])
            self.assertLessEqual(observed[0][1]["timeout"], 0.1)

    def test_host_only_root_cookie_cannot_shadow_music_signing_cookie(self):
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root)
            self.insert(profile, value="valid", attrs="")
            self.insert(profile, value="stale", host="youtube.com", attrs="")
            cookies = read_cookie_database(profile / "cookies.sqlite", strict=True)
            self.assertEqual([cookie["domain"] for cookie in cookies], [".youtube.com"])
            headers = session_headers({"x-goog-authuser": "1"}, cookies)
            self.assertEqual(headers["cookie"], "__Secure-3PAPISID=valid")
            for order in ([{**self.COOKIE, "value": "valid"},
                           {**self.COOKIE, "domain": "youtube.com", "value": "stale"}],
                          [{**self.COOKIE, "domain": "youtube.com", "value": "stale"},
                           {**self.COOKIE, "value": "valid"}]):
                self.assertEqual(music_cookies(order), "__Secure-3PAPISID=valid")

    def test_cookie_matching_uses_domain_flags_and_rfc_path_boundaries(self):
        for domain in [".youtube.com", "music.youtube.com", ".music.youtube.com"]:
            self.assertTrue(cookie_matches_music(domain))
        for domain in ["youtube.com", "www.youtube.com", ".youtube.com.evil.test", "..youtube.com", ".google.com"]:
            self.assertFalse(cookie_matches_music(domain))
        self.assertTrue(cookie_matches_music("youtube.com", domain_specified=True))
        self.assertFalse(cookie_matches_music("youtube.com", domain_specified=False))
        for path in ["/", "/youtubei", "/youtubei/", "/youtubei/v1/browse"]:
            self.assertTrue(cookie_matches_music(".youtube.com", path, request_path="/youtubei/v1/browse"))
        for path in ["/youtube", "/watch", "/youtubei/v1/browse/", "invalid"]:
            self.assertFalse(cookie_matches_music(".youtube.com", path, request_path="/youtubei/v1/browse"))
        self.assertFalse(cookie_matches_music(".youtube.com", "/youtubei"))

    def test_conflicting_scoped_authentication_cookies_require_manual_capture(self):
        for name in ["__Secure-3PAPISID", "__Secure-1PSID", "SID", "LOGIN_INFO"]:
            cookies = [{**self.COOKIE, "name": name},
                       {**self.COOKIE, "name": name, "domain": "music.youtube.com", "value": "fixture-other"}]
            for order in (cookies, list(reversed(cookies))):
                with self.assertRaisesRegex(CookieSelectionError, "^cookie_ambiguity$"):
                    music_cookies(order)
        identical = [self.COOKIE, {**self.COOKIE, "domain": "music.youtube.com"}]
        self.assertEqual(music_cookies(identical), "__Secure-3PAPISID=fixture")
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root)
            self.insert(profile, attrs="")
            self.insert(profile, host="music.youtube.com", value="fixture-other", attrs="")
            with patch("youtube_music.selected_zen_database", return_value=profile / "cookies.sqlite"), \
                    patch("youtube_music.validate_session") as validate:
                result = connect_existing("fixture", 1)
            self.assertEqual(result, {"type": "error", "code": "cookie_ambiguity"})
            validate.assert_not_called()

    def test_non_authentication_cookies_preserve_creation_order_without_domain_preference(self):
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root, creation_time=True)
            self.insert(profile, name="PREF", value="fixture-later", host=".youtube.com", attrs="", creation_time=20)
            self.insert(profile, name="PREF", value="fixture-earlier", host="music.youtube.com", attrs="", creation_time=10)
            cookies = read_cookie_database(profile / "cookies.sqlite")
            self.assertEqual(music_cookies(cookies), "PREF=fixture-earlier; PREF=fixture-later")

    def test_strict_profile_read_distinguishes_lock_and_container_without_mixing_sessions(self):
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root)
            database = profile / "cookies.sqlite"
            self.insert(profile, value="container-private-fixture", attrs="^userContextId=1")
            with self.assertRaisesRegex(CookieReadError, "^container$"):
                read_cookie_database(database, strict=True)
            self.insert(profile, value="default-fixture", attrs="")
            cookies = read_cookie_database(database, strict=True)
            self.assertEqual([cookie["value"] for cookie in cookies], ["default-fixture"])
            with closing(sqlite3.connect(database)) as lock:
                # A running browser holds an exclusive lock. Strict reads fall
                # back to the committed snapshot without taking a lock.
                lock.execute("BEGIN EXCLUSIVE")
                lock.execute("DELETE FROM moz_cookies")
                cookies = read_cookie_database(database, strict=True)
                self.assertEqual([cookie["value"] for cookie in cookies], ["default-fixture"])
                self.assertEqual(read_cookie_database(database), [])
                lock.rollback()
            with patch("youtube_music._read_cookie_rows", side_effect=sqlite3.DatabaseError("malformed")):
                with self.assertRaisesRegex(CookieReadError, "^profile_read$"):
                    read_cookie_database(database, strict=True)

    def test_connect_from_zen_detects_the_most_recent_signed_in_profile(self):
        with tempfile.TemporaryDirectory() as appdata, \
                patch.dict("youtube_music.os.environ", {"APPDATA": appdata}):
            self.assertEqual(connect_existing(None), {"type": "error", "code": "no_profile"})
            root = Path(appdata) / "zen" / "Profiles"
            root.mkdir(parents=True)
            self.assertEqual(connect_existing(""), {"type": "error", "code": "no_profile"})
            signed_out = self.database(root)
            self.insert(signed_out, name="PREF", attrs="")
            container = self.database(root)
            self.insert(container, attrs="^userContextId=1")
            self.assertEqual(connect_existing(None), {"type": "error", "code": "no_profile"})
            older = self.database(root)
            self.insert(older, value="older", attrs="")
            newer = self.database(root)
            self.insert(newer, value="newer", attrs="")
            os.utime(older / "cookies.sqlite", (1_000_000, 1_000_000))
            os.utime(newer / "cookies.sqlite", (2_000_000, 2_000_000))
            (older / "cookies.sqlite-wal").write_bytes(b"")
            os.utime(older / "cookies.sqlite-wal", (1_500_000, 1_500_000))
            with patch("youtube_music.validate_session", return_value=True):
                result = connect_existing(None, 2)
            self.assertEqual(result["type"], "session")
            self.assertEqual(result["headers"]["cookie"], "__Secure-3PAPISID=newer")
            self.assertEqual(result["headers"]["x-goog-authuser"], "2")
            os.utime(older / "cookies.sqlite-wal", (3_000_000, 3_000_000))
            with patch("youtube_music.validate_session", return_value=True):
                self.assertEqual(connect_existing(None)["headers"]["cookie"], "__Secure-3PAPISID=older")

    def test_sqlite_old_schema_row_limit_and_missing_database(self):
        with tempfile.TemporaryDirectory() as root:
            profile = self.database(root, origin_attributes=False)
            self.insert(profile)
            self.assertEqual(len(read_music_cookies(profile, Path(root))), 1)
            for index in range(200):
                self.insert(profile, name="Cookie" + str(index))
            self.assertEqual(read_music_cookies(profile, Path(root)), [])
            missing = Path(tempfile.mkdtemp(prefix="zen-login-", dir=root))
            self.assertEqual(read_music_cookies(missing, Path(root)), [])
            self.assertFalse((missing / "cookies.sqlite").exists())
            self.assertEqual(read_music_cookies(profile, missing), [])

    def test_normalizes_selected_headers_and_rejects_invalid_session(self):
        headers = session_headers({"Cookie": "__Secure-3PAPISID=fixture", "X-Goog-AuthUser": "0",
                                   "X-Goog-PageId": "123", "Origin": "https://wrong.test",
                                   "Authorization": "SAPISIDHASH fixture", "X-Other-Secret": "fixture"})
        self.assertEqual(headers["origin"], MUSIC_URL)
        self.assertEqual(headers["x-goog-pageid"], "123")
        self.assertNotIn("authorization", headers)
        self.assertNotIn("x-other-secret", headers)
        self.assertIsNone(session_headers({"x-goog-authuser": "0"}, [{**self.COOKIE, "domain": ".google.com"}]))
        self.assertIsNone(session_headers({"x-goog-authuser": "0"}, [{**self.COOKIE, "value": "x" * 4097}]))
        self.assertIsNone(session_headers({"cookie": "SID=fixture", "x-goog-authuser": "0"}))
        self.assertIsNone(session_headers({"x-goog-authuser": "0\r\nx:bad"}, [self.COOKIE]))
        self.assertEqual(music_cookies([{**self.COOKIE, "name": "C" + str(i), "value": "x" * 4096}
                                       for i in range(20)]), "")

    def test_wait_requires_account_validation_and_limits_retries(self):
        clock = [0]
        process = SimpleNamespace(poll=lambda: None)
        def sleep(seconds):
            clock[0] += seconds
        with patch("youtube_music.time.monotonic", side_effect=lambda: clock[0]), \
                patch("youtube_music.time.sleep", side_effect=sleep), \
                patch("youtube_music.read_music_cookies", return_value=[self.COOKIE]), \
                patch("youtube_music.validate_session", side_effect=[False, True]) as validate:
            result = wait_for_login(process, Path("fixture"), Path("fixture"), timeout=30)
        self.assertEqual(result["type"], "session")
        self.assertEqual(result["headers"]["x-goog-authuser"], "0")
        self.assertEqual(validate.call_count, 2)
        self.assertGreaterEqual(clock[0], 15)

    def test_wait_closed_and_eight_minute_bound_without_credentials(self):
        clock = [0]
        process = SimpleNamespace(poll=lambda: None)
        def sleep(seconds):
            clock[0] += seconds
        with patch("youtube_music.time.monotonic", side_effect=lambda: clock[0]), \
                patch("youtube_music.time.sleep", side_effect=sleep), \
                patch("youtube_music.read_music_cookies", return_value=[]), \
                patch("youtube_music.validate_session") as validate:
            self.assertEqual(wait_for_login(process, Path("fixture"), Path("fixture"), timeout=99999)["code"], "login_timeout")
        self.assertEqual(clock[0], LOGIN_SECONDS)
        validate.assert_not_called()
        process.poll = lambda: 0
        self.assertEqual(wait_for_login(process, Path("fixture"), Path("fixture"))["code"], "login_closed")

    def test_identity_validation_closes_session_and_requires_real_name(self):
        for info, expected in [({"accountName": "Fixture listener"}, True), ({"name": "Fixture"}, True),
                               ({}, False), ({"accountName": {}}, False), ({"accountName": ""}, False), (None, False)]:
            client, session = MagicMock(), MagicMock()
            client.get_account_info.return_value = info
            with patch("youtube_music.create_client", return_value=(client, session)):
                self.assertEqual(validate_session({}), expected)
            session.close.assert_called_once()

    def test_identity_validation_retains_rotation_only_for_verified_same_account(self):
        original = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "1"}
        refreshed = {**original, "cookie": "__Secure-3PAPISID=fresh"}
        for info, update, accepted in [({"accountName": "Fixture"}, refreshed, True),
                                       ({}, refreshed, False),
                                       ({"accountName": "Fixture"}, {**refreshed, "x-goog-authuser": "2"}, False),
                                       ({"accountName": "Fixture"}, {**refreshed, "x-goog-pageid": "123"}, False)]:
            headers = original.copy()
            session = SimpleNamespace(close=MagicMock(), _tide_refreshed_headers=update)
            client = SimpleNamespace(get_account_info=MagicMock(return_value=info))
            with patch("youtube_music.create_client", return_value=(client, session)):
                validate_session(headers)
            self.assertEqual(headers["cookie"], refreshed["cookie"] if accepted else original["cookie"])
            session.close.assert_called_once()

    def test_client_sets_browser_auth_marker_and_network_timeout(self):
        api = MagicMock()
        requests = MagicMock()
        transport = requests.Session.return_value.request
        helpers = SimpleNamespace(initialize_headers=lambda: {"origin": MUSIC_URL})
        with patch.dict("sys.modules", {"ytmusicapi": api, "ytmusicapi.helpers": helpers, "requests": requests}):
            create_client({"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"})
        options = api.YTMusic.call_args.kwargs
        self.assertEqual(options["auth"]["authorization"], "SAPISIDHASH")
        self.assertIn("x-goog-visitor-id", options["auth"])
        self.assertEqual(requests.Session.return_value.request.keywords["timeout"], 20)
        requests.Session.return_value.request("GET", MUSIC_URL, allow_redirects=True, timeout=None)
        self.assertFalse(transport.call_args.kwargs["allow_redirects"])
        self.assertEqual(transport.call_args.kwargs["timeout"], 20)

    def test_cookie_rotation_updates_next_request_and_signing_cookie(self):
        requests = MagicMock()
        session = requests.Session.return_value
        session.hooks = {"response": []}
        api = SimpleNamespace(YTMusic=lambda **options: SimpleNamespace(
            base_headers=options["auth"], sapisid="fixture"))
        helpers = SimpleNamespace(initialize_headers=lambda: {"origin": MUSIC_URL})
        auth = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "1",
                "x-goog-visitor-id": "visitor-fixture"}
        with patch.dict("sys.modules", {"ytmusicapi": api, "ytmusicapi.helpers": helpers, "requests": requests}):
            client, session = create_client(auth)
        cookie = SimpleNamespace(name="__Secure-3PAPISID", value="fresh", domain=".youtube.com", path="/", expires=None)
        hook = session.hooks["response"][0]
        hook(SimpleNamespace(url="https://unrelated.example/", cookies=[cookie]))
        self.assertEqual(client.sapisid, "fixture")
        self.assertIsNone(session._tide_refreshed_headers)
        hook(SimpleNamespace(url=MUSIC_URL + "/youtubei/v1/browse", cookies=[cookie]))
        self.assertEqual(client.sapisid, "fresh")
        self.assertIn("__Secure-3PAPISID=fresh", client.base_headers["cookie"])
        self.assertEqual(session._tide_refreshed_headers["x-goog-authuser"], "1")
        self.assertEqual(session._tide_refreshed_headers["x-goog-visitor-id"], "visitor-fixture")
        cookie.domain = ".unrelated.example"
        cookie.value = "wrong"
        hook(SimpleNamespace(url=MUSIC_URL, cookies=[cookie]))
        self.assertEqual(client.sapisid, "fresh")
        cookie.domain = "youtube.com"
        cookie.domain_specified = False
        hook(SimpleNamespace(url="https://youtube.com/", cookies=[cookie]))
        self.assertEqual(client.sapisid, "fresh")
        self.assertNotIn("wrong", client.base_headers["cookie"])
        cookie.domain_specified = True
        hook(SimpleNamespace(url="https://youtube.com/", cookies=[cookie]))
        self.assertEqual(client.sapisid, "wrong")
        cookie.domain = "music.youtube.com"
        cookie.domain_specified = False
        cookie.value = "fixture-music"
        hook(SimpleNamespace(url=MUSIC_URL, cookies=[cookie]))
        self.assertEqual(client.sapisid, "fixture-music")
        prior = session._tide_refreshed_headers.copy()
        cookie.path = "/"
        conflicting = SimpleNamespace(name=cookie.name, value="fixture-conflicting", domain=".youtube.com",
                                      path="/", domain_specified=True, expires=None)
        hook(SimpleNamespace(url=MUSIC_URL, cookies=[cookie, conflicting]))
        self.assertEqual(client.sapisid, "fixture-music")
        self.assertEqual(session._tide_refreshed_headers, prior)
        cookie.path = "/watch"
        cookie.value = "fixture-path"
        hook(SimpleNamespace(url=MUSIC_URL, cookies=[cookie]))
        self.assertEqual(client.sapisid, "fixture-music")

    def test_fresh_login_reports_ambiguous_authentication_cookies_safely(self):
        cookies = [self.COOKIE, {**self.COOKIE, "domain": "music.youtube.com", "value": "fixture-other"}]
        with patch("youtube_music.read_music_cookies", return_value=cookies), \
                patch("youtube_music.validate_session") as validate:
            result = wait_for_login(SimpleNamespace(poll=lambda: None), Path("fixture"), Path("fixture"), timeout=1)
        self.assertEqual(result, {"type": "error", "code": "cookie_ambiguity"})
        validate.assert_not_called()

    def test_refreshed_headers_only_return_with_successful_data(self):
        for result in [{"type": "home", "cards": []}, {"type": "error", "code": "request"}]:
            session = SimpleNamespace(close=MagicMock(), _tide_refreshed_headers={"cookie": "fixture"})
            with patch("youtube_music.create_client", return_value=(object(), session)), \
                    patch("youtube_music.run", return_value=result.copy()):
                output = run_main(b'{"action":"home","headers":{}}')
            self.assertEqual("refreshed_headers" in json.loads(output), result["type"] != "error")
            session.close.assert_called_once()

    def test_removal_only_deletes_owned_child_profile(self):
        with tempfile.TemporaryDirectory() as private, tempfile.TemporaryDirectory() as unrelated:
            profile = Path(tempfile.mkdtemp(prefix="zen-login-", dir=private))
            (profile / "fixture").write_text("fixture")
            self.assertFalse(remove_login_profile(Path(unrelated), Path(private)))
            self.assertTrue(Path(unrelated).exists())
            self.assertTrue(remove_login_profile(profile, Path(private)))
            self.assertTrue(Path(private).exists())
            self.assertFalse(profile.exists())

    def test_connect_dispatches_before_provider_imports(self):
        with patch("youtube_music.connect", return_value={"type": "error", "code": "login_closed"}) as handler:
            output = run_main(b'{"action":"connect","directory":"fixture"}')
        handler.assert_called_once_with("fixture")
        self.assertEqual(json.loads(output), {"type": "error", "code": "login_closed"})

    def test_connect_opens_normal_fresh_profile_and_preserves_session_on_locks(self):
        expected = {"type": "session", "headers": {"cookie": "fixture"}}
        with tempfile.TemporaryDirectory() as private, \
                patch("youtube_music.zen_executable", return_value="fixture/zen.exe"), \
                patch("youtube_music.subprocess.Popen") as popen, \
                patch("youtube_music.close_login_browser") as close, \
                patch("youtube_music.remove_login_profile", return_value=False):
            def signed_in(process, profile, directory):
                self.assertEqual(profile.parent, Path(private).resolve())
                self.assertTrue(profile.name.startswith("zen-login-"))
                self.assertEqual((profile / "user.js").read_text(), 'user_pref("signon.rememberSignons", false);\n')
                return expected
            with patch("youtube_music.wait_for_login", side_effect=signed_in):
                self.assertEqual(connect(private), expected)
            args = popen.call_args.args[0]
            self.assertEqual(args[1:4], ["-no-remote", "-wait-for-browser", "-profile"])
            self.assertEqual(args[-1], MUSIC_URL)
            self.assertEqual(set(popen.call_args.kwargs), {"stdout", "stderr"})
            close.assert_called_once_with(popen.return_value)

    def test_executable_discovery_uses_zen_override(self):
        with tempfile.TemporaryDirectory() as root:
            executable = Path(root) / "zen.exe"
            executable.touch()
            with patch.dict("youtube_music.os.environ", {"TIDE_ZEN_EXE": str(executable)}):
                self.assertEqual(zen_executable(), str(executable.resolve()))

    def test_selected_database_is_confined_to_explicit_zen_profiles_file(self):
        with tempfile.TemporaryDirectory() as appdata, tempfile.TemporaryDirectory() as unrelated, \
                patch.dict("youtube_music.os.environ", {"APPDATA": appdata}):
            root = Path(appdata) / "zen" / "Profiles"
            root.mkdir(parents=True)
            profile = self.database(root)
            selected = profile / "cookies.sqlite"
            self.assertEqual(selected_zen_database(str(selected)), selected.resolve())
            outside = self.database(unrelated) / "cookies.sqlite"
            wrong_name = profile / "logins.json"
            wrong_name.write_text("fixture")
            not_a_file = root / "cookies.sqlite"
            not_a_file.mkdir()
            for invalid in [outside, wrong_name, not_a_file, Path("cookies.sqlite"), profile / "missing.sqlite"]:
                with patch("youtube_music.read_cookie_database") as reader:
                    self.assertEqual(connect_existing(str(invalid)), {"type": "error", "code": "profile"})
                reader.assert_not_called()
            with patch("youtube_music.Path.is_symlink", return_value=True):
                self.assertEqual(connect_existing(str(selected)), {"type": "error", "code": "profile"})

    def test_selected_database_uses_macos_application_support_when_appdata_absent(self):
        with tempfile.TemporaryDirectory() as home, tempfile.TemporaryDirectory() as unrelated, \
                patch.dict("youtube_music.os.environ", {}, clear=False), \
                patch("youtube_music.sys.platform", "darwin"), \
                patch("youtube_music.Path.home", return_value=Path(home)):
            os.environ.pop("APPDATA", None)
            root = Path(home) / "Library" / "Application Support" / "zen" / "Profiles"
            root.mkdir(parents=True)
            profile = self.database(root)
            selected = profile / "cookies.sqlite"
            self.assertEqual(selected_zen_database(str(selected)), selected.resolve())
            outside = self.database(unrelated) / "cookies.sqlite"
            self.assertEqual(connect_existing(str(outside)), {"type": "error", "code": "profile"})

    def test_zen_is_found_in_the_linux_home_folder(self):
        with tempfile.TemporaryDirectory() as home, \
                patch.dict("youtube_music.os.environ", {}, clear=False), \
                patch("youtube_music.sys.platform", "linux"), \
                patch("youtube_music.Path.home", return_value=Path(home)):
            os.environ.pop("APPDATA", None)
            root = Path(home) / ".zen"
            root.mkdir()
            profile = self.database(root)
            self.insert(profile, attrs="")
            selected = profile / "cookies.sqlite"
            self.assertEqual(selected_zen_database(str(selected)), selected.resolve())
            self.assertEqual(youtube_music.detect_zen_database(), str(selected.resolve()))

    def test_replies_are_utf8_on_any_pipe_and_escape_only_lone_surrogates(self):
        for title in ("שלום — Привет", "broken \ud800 title"):
            raw = io.BytesIO()
            with patch("youtube_music.sys.stdout", io.TextIOWrapper(raw, encoding="cp1252")):
                youtube_music.write_reply({"title": title})
                data = raw.getvalue()
            self.assertEqual(data.count(b"\n"), 1)
            self.assertEqual(json.loads(data.decode("utf-8"))["title"], title)
            self.assertEqual(b"\\u" in data, "broken" in title)

    def test_lyrics_requests_name_the_running_version(self):
        for version, expected in (("1.2.3", "Tide/1.2.3 ("), ("", "Tide ("), ("1\r\nX: y", "Tide (")):
            with patch.dict("youtube_music.os.environ", {"TIDE_APP_VERSION": version}):
                self.assertTrue(youtube_music.tide_user_agent().startswith(expected))

    @unittest.skipUnless(os.name == "nt", "Windows file path aliases")
    def test_selected_database_accepts_windows_short_path_alias(self):
        import ctypes
        with tempfile.TemporaryDirectory() as appdata, \
                patch.dict("youtube_music.os.environ", {"APPDATA": appdata}):
            root = Path(appdata) / "zen" / "Profiles"
            root.mkdir(parents=True)
            selected = self.database(root) / "cookies.sqlite"
            buffer = ctypes.create_unicode_buffer(4096)
            length = ctypes.windll.kernel32.GetShortPathNameW(str(selected.parent), buffer, len(buffer))
            self.assertGreater(length, 0)
            alias = Path(buffer.value) / "cookies.sqlite"
            self.assertEqual(selected_zen_database(str(alias)), selected.resolve())

    def test_existing_connection_verifies_account_without_browser_or_profile_changes(self):
        with tempfile.TemporaryDirectory() as appdata, \
                patch.dict("youtube_music.os.environ", {"APPDATA": appdata}), \
                patch("youtube_music.subprocess.Popen") as spawn, \
                patch("youtube_music.close_login_browser") as close, \
                patch("youtube_music.remove_login_profile") as remove:
            root = Path(appdata) / "zen" / "Profiles"
            root.mkdir(parents=True)
            profile = self.database(root)
            self.insert(profile, attrs="")
            selected = profile / "cookies.sqlite"
            before = selected.read_bytes()
            with patch("youtube_music.validate_session", return_value=True) as validate:
                result = connect_existing(str(selected))
            self.assertEqual(result["type"], "session")
            self.assertEqual(result["headers"]["x-goog-authuser"], "0")
            validate.assert_called_once_with(result["headers"])
            for failure, code in [(False, "request"), (ValueError("fixture error"), "request"),
                                  (RuntimeError("Server returned HTTP 403: fixture"), "session")]:
                with patch("youtube_music.validate_session", side_effect=[failure]):
                    self.assertEqual(connect_existing(str(selected)), {"type": "error", "code": code})
            self.assertEqual(selected.read_bytes(), before)
            self.assertEqual([path.name for path in profile.iterdir()], ["cookies.sqlite"])
            spawn.assert_not_called()
            close.assert_not_called()
            remove.assert_not_called()

    def test_existing_connect_dispatches_private_payload(self):
        with patch("youtube_music.connect_existing", return_value={"type": "error", "code": "profile"}) as handler:
            output = run_main(b'{"action":"connect_existing","database":"fixture"}')
        handler.assert_called_once_with("fixture", 0)
        self.assertEqual(json.loads(output), {"type": "error", "code": "profile"})

    def test_account_switch_verifies_zero_and_one_without_mutating_current_headers(self):
        current = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"}
        for index in [0, 1]:
            with patch("youtube_music.validate_session", return_value=True) as validate:
                result = switch_account(current, index)
            self.assertEqual(result["type"], "session")
            self.assertEqual(result["headers"]["x-goog-authuser"], str(index))
            validate.assert_called_once_with(result["headers"])
        self.assertEqual(current, {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"})

    def test_account_switch_rejects_invalid_indices_and_failed_accounts(self):
        current = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"}
        for index in [-1, 10, 9999, True, False, 1.0, "1", None]:
            with patch("youtube_music.validate_session") as validate:
                self.assertEqual(switch_account(current, index), {"type": "error", "code": "session"})
            validate.assert_not_called()
        for failure, code in [(False, "request"), (ValueError("fixture error"), "request"),
                              (RuntimeError("Server returned HTTP 403: fixture"), "session")]:
            with patch("youtube_music.validate_session", side_effect=[failure]):
                self.assertEqual(switch_account(current, 1), {"type": "error", "code": code})
        self.assertEqual(current["x-goog-authuser"], "0")
        self.assertEqual(switch_account({"cookie": "invalid"}, 1), {"type": "error", "code": "session"})

    def test_account_switch_drops_inherited_brand_channel_before_verification(self):
        for channel_header in ["x-goog-pageid", "X-Goog-PageId"]:
            current = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0", channel_header: "123"}
            def validate(candidate):
                self.assertNotIn("x-goog-pageid", candidate)
                self.assertEqual(candidate["x-goog-authuser"], "1")
                return True
            with patch("youtube_music.validate_session", side_effect=validate):
                result = switch_account(current, 1)
            self.assertEqual(result["type"], "session")
            self.assertNotIn("x-goog-pageid", result["headers"])
            self.assertEqual(current[channel_header], "123")

    def test_account_switch_dispatches_private_payload_before_client_creation(self):
        with patch("youtube_music.switch_account", return_value={"type": "error", "code": "session"}) as handler, \
                patch("youtube_music.create_client") as create:
            output = run_main(b'{"action":"switchaccount","headers":{},"index":1}')
        handler.assert_called_once_with({}, 1)
        create.assert_not_called()
        self.assertEqual(json.loads(output), {"type": "error", "code": "session"})


    def test_browser_import_is_verified_before_returning_credentials(self):
        headers = {"cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "1", "x-goog-pageid": "123"}
        for accepted in (False, True):
            with patch("youtube_music.validate_session", return_value=accepted) as verify:
                result = json.loads(run_main(json.dumps({"action": "verify_import", "headers": headers}).encode()))
            verify.assert_called_once()
            if accepted:
                self.assertEqual(result["type"], "session")
                self.assertEqual(result["headers"]["x-goog-pageid"], "123")
                self.assertEqual(result["headers"]["x-goog-authuser"], "1")
            else:
                self.assertEqual(result, {"type": "error", "code": "request"})

    def test_browser_import_failure_never_returns_exception_credentials(self):
        headers = {"cookie": "__Secure-3PAPISID=" + "fixture", "x-goog-authuser": "1"}
        for message, code in [
            ("private fixture cookie", "request"),
            ("Server returned HTTP 403: private fixture cookie", "session"),
        ]:
            with patch("youtube_music.validate_session", side_effect=RuntimeError(message)):
                output = run_main(json.dumps({"action": "verify_import", "headers": headers}).encode())
            self.assertEqual(json.loads(output), {"type": "error", "code": code})
            self.assertNotIn("fixture", output)

@unittest.skipUnless(all(importlib.util.find_spec(name) for name in ("requests", "ytmusicapi")),
                     "needs the packaged helper runtime")
class WarmWorkerTests(unittest.TestCase):
    def test_serves_many_requests_without_keeping_account_data(self):
        import youtube_music
        seen = []

        def answer(client, request):
            seen.append((client.base_headers["cookie"], request["action"]))
            if request["action"] == "history":
                raise ValueError("fixture")
            return {"type": "home", "cards": []}

        def line(cookie, action):
            return json.dumps({"action": action, "headers": {
                "cookie": "__Secure-3PAPISID=" + cookie, "x-goog-authuser": "0"}}).encode() + b"\n"

        sessions = []
        original = youtube_music.create_client

        def create(auth, reusable_session=None):
            client, session = original(auth, reusable_session)
            sessions.append(session)
            return client, session

        stdin = SimpleNamespace(buffer=io.BytesIO(
            line("first", "home") + b"not json\n" + line("second", "history") + line("third", "home")))
        out = io.StringIO()
        with patch("youtube_music.run", side_effect=answer), patch("youtube_music.create_client", side_effect=create), \
                patch("sys.stdin", stdin), patch("sys.stdout", out):
            youtube_music.serve()
        replies = [json.loads(reply) for reply in out.getvalue().splitlines()]
        # One bad request neither stops the worker nor shifts later replies.
        self.assertEqual([reply["type"] for reply in replies], ["home", "error", "error", "home"])
        self.assertEqual([cookie.split("=")[1] for cookie, _ in seen], ["first", "second", "third"])
        self.assertIs(sessions[0], sessions[-1])
        self.assertEqual(len(sessions[0].cookies), 0)
        self.assertEqual(sessions[0].hooks["response"], [])


def playlist_replies(total, page=100, owned=True):
    """The service's reply to each request for a playlist of `total` songs."""
    def row(index):
        video = f"{index:011d}"
        def column(run):
            return {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [run]}}}
        return {"musicResponsiveListItemRenderer": {
            "menu": {"menuRenderer": {"items": [{"menuServiceItemRenderer": {"serviceEndpoint": {
                "playlistEditEndpoint": {"actions": [
                    {"setVideoId": f"entry{index}", "removedVideoId": video}]}}}}]}},
            "flexColumns": [
                column({"text": f"Song {index}", "navigationEndpoint": {"watchEndpoint": {"videoId": video}}}),
                column({"text": "Band"})]}}

    def rows(start):
        items = [row(index) for index in range(start, min(start + page, total))]
        if start + page < total:
            items.append({"continuationItemRenderer": {"continuationEndpoint": {
                "continuationCommand": {"token": str(start + page)}}}})
        return items

    header = {"musicResponsiveHeaderRenderer": {
        "title": {"runs": [{"text": "Fixture"}]},
        "subtitle": {"runs": [{"text": "Playlist"}, {"text": " • "}, {"text": "2026"}]},
        "secondSubtitle": {"runs": [{"text": f"{total} songs"}, {"text": " • "}, {"text": "9 hours"}]}}}
    if owned:
        header = {"musicEditablePlaylistDetailHeaderRenderer": {
            "playlistId": "PLfixture", "header": header,
            "editHeader": {"musicPlaylistEditHeaderRenderer": {"privacy": "PRIVATE"}}}}

    def reply(body):
        if "continuation" in body:
            return {"onResponseReceivedActions": [{"appendContinuationItemsAction": {
                "continuationItems": rows(int(body["continuation"]))}}]}
        return {"contents": {"twoColumnBrowseResultsRenderer": {
            "tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": [header]}}}}],
            "secondaryContents": {"sectionListRenderer": {"contents": [
                {"musicPlaylistShelfRenderer": {"contents": rows(0)} if total else {}}]}}}}}
    return reply


@unittest.skipUnless(all(importlib.util.find_spec(name) for name in ("requests", "ytmusicapi")),
                     "needs the packaged helper runtime")
class PartialPlaylistTests(unittest.TestCase):
    """The pinned client's own paging, with only its transport replaced."""

    def serve(self, total, request, fail_after=None, owned=True):
        import youtube_music
        answer, sent, printed = playlist_replies(total, owned=owned), [], []
        out = io.StringIO()

        def send(client, endpoint, body, *args):
            sent.append(body.get("continuation", body.get("browseId")))
            printed.append(out.getvalue().count("\n"))
            if fail_after is not None and len(sent) > fail_after:
                raise ConnectionError("private source")
            return answer(body)

        line = json.dumps({**request, "headers": {
            "cookie": "__Secure-3PAPISID=fixture", "x-goog-authuser": "0"}}).encode() + b"\n"
        with patch("ytmusicapi.YTMusic._send_request", send), patch("sys.stdout", out), \
                patch("sys.stdin", SimpleNamespace(buffer=io.BytesIO(line))):
            youtube_music.serve()
        return out.getvalue().splitlines(), sent, printed

    def test_first_songs_arrive_before_the_second_request_and_cost_no_request(self):
        for request in ({"action": "playlist", "id": "PLfixture"}, {"action": "liked"}):
            for owned in (True, False):
                whole, plain_requests, _ = self.serve(350, request, owned=owned)
                lines, sent, printed = self.serve(350, {**request, "progressive": True}, owned=owned)
                self.assertEqual(len(whole), 1)
                self.assertEqual(lines[1:], whole, "the complete reply must not change")
                self.assertEqual(sent, plain_requests)
                self.assertEqual(printed, [0, 1, 1, 1])
                # The native side recognises the line by exactly this start.
                self.assertTrue(lines[0].startswith('{"type": "partial",'))
                first, final = json.loads(lines[0]), json.loads(lines[1])
                self.assertEqual(first["total"], 350)
                self.assertEqual(first["id"], request.get("id"))
                self.assertEqual(first["tracks"], final["tracks"][:100])
                self.assertEqual(len(final["tracks"]), 350)
                self.assertNotIn("headers", lines[0])

    def test_only_a_longer_first_page_is_reported_early(self):
        playlist = {"action": "playlist", "id": "PLfixture", "progressive": True}
        for total in (0, 1, 100):
            lines, sent, _ = self.serve(total, playlist)
            self.assertEqual((len(lines), len(sent)), (1, 1))
            self.assertEqual(len(json.loads(lines[0])["tracks"]), total)
        for request in ({**playlist, "page": 1}, {**playlist, "action": "playlistshuffle"}):
            lines, _, _ = self.serve(2300, request)
            self.assertEqual([json.loads(line)["type"] for line in lines], ["tracks"])

    def test_a_connection_lost_after_the_first_songs_still_ends_the_request(self):
        lines, _, _ = self.serve(350, {"action": "playlist", "id": "PLfixture", "progressive": True}, 2)
        self.assertEqual([json.loads(line)["type"] for line in lines], ["partial", "error"])
        self.assertEqual(json.loads(lines[1])["code"], "request")
        self.assertNotIn("private source", "".join(lines))


if __name__ == "__main__":
    unittest.main()
