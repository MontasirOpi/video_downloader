"""Exercise the on-device format selector with public-media-shaped fixtures."""
import unittest
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread

import social_media as media


def video(name, height, video="avc1.4d401f", audio="mp4a.40.2", ext="mp4"):
    return dict(url="https://media.example/" + name, protocol="https", ext=ext,
                height=height, vcodec=video, acodec=audio)


def select(*formats, unavailable=()):
    def available(item):
        return item["url"].split("/")[-1] not in unavailable
    return media._select({"formats": formats}, available)


class QualityTest(unittest.TestCase):
    def setUp(self):
        self.original = video("original", 0)
        self.audio = video("sound", 0, video="none", ext="m4a")
        self.hd = video("hd", 1080, audio="none")

    def test_missing_audio_drops_only_split_resolutions(self):
        result = select(self.original, self.audio, self.hd, unavailable={"sound"})
        self.assertEqual([v["height"] for v in result["videos"]], [0])
        self.assertTrue(result["audio_only"]["extract"])

    def test_keep_accessible_1080_and_try_second_audio(self):
        result = select(self.original, self.hd, self.audio, video("blocked", 0, "none"),
                        video("expired", 1080), unavailable={"expired", "blocked"})
        self.assertEqual([v["height"] for v in result["videos"]], [1080, 0])
        self.assertEqual(result["videos"][0]["audio"]["url"], self.audio["url"])

    def test_incompatible_mp4_mux_and_compatible_webm(self):
        vp9 = video("vp9", 480, "vp09", "none")
        result = select(self.original, self.audio, vp9)
        self.assertEqual([v["height"] for v in result["videos"]], [0])
        result = select(video("vp9", 480, "vp09", "none", "webm"),
                        video("opus", 0, "none", "opus", "webm"))
        self.assertEqual(result["videos"][0]["audio"]["extension"], "webm")

    def test_prefer_complete_source_with_same_quality_backup(self):
        result = select(self.original, video("full", 1080), self.hd, self.audio)
        hd, original = result["videos"]
        self.assertNotIn("audio", hd)
        self.assertEqual(hd["backup"]["height"], 1080)
        self.assertNotIn("backup", original)

    def test_real_http_rejects_expired_html_and_non_media(self):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(403 if self.path == "/denied" else 200)
                self.send_header("Content-Type", "video/mp4")
                self.end_headers()
                self.wfile.write(b"\x00\x00\x00 ftypisom" if self.path == "/ok" else b"<html>Login required</html>")

            def log_message(self, *args):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as srv:
            Thread(target=srv.serve_forever, daemon=True).start()
            try:
                formats = [dict(video(name, height), protocol="http",
                                url=f"http://127.0.0.1:{srv.server_port}/{name}")
                           for name, height in (("ok", 1080), ("denied", 1080), ("html", 720))]
                result = media._select({"formats": formats}, partial(media._probe, cache_dir=None))
                self.assertEqual([v["height"] for v in result["videos"]], [1080])
                self.assertTrue(result["videos"][0]["video"]["url"].endswith("/ok"))
            finally:
                srv.shutdown()


if __name__ == "__main__":
    unittest.main()
