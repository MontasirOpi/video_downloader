"""Resolve publicly available Instagram and Facebook files on the device."""
import json

from yt_dlp import YoutubeDL
from yt_dlp.utils import DownloadError


class _QuietLogger:
    def debug(self, message):
        pass

    warning = error = debug


def _is_file(item):
    return (
        item.get("protocol") in ("http", "https")
        and item.get("url")
        and not item.get("fragments")
        and not item.get("has_drm")
    )


def _has_video(item):
    return item.get("vcodec") != "none" and item.get("ext") in ("mp4", "webm", "mov")


def _has_audio(item):
    return item.get("acodec") != "none"


def _request(item):
    allowed_headers = {"user-agent", "referer", "origin"}
    return {
        "url": item["url"],
        "extension": item["ext"],
        "headers": {
            key: value
            for key, value in (item.get("http_headers") or {}).items()
            if key.lower() in allowed_headers
        },
    }


def _select(info):
    if info.get("is_live"):
        return {"status": "live"}
    if "entries" in info:
        for entry in info["entries"]:
            if entry:
                result = _select(entry)
                if result.get("status") == "ok":
                    return result
        return {"status": "unavailable"}

    files = [item for item in reversed(info.get("formats") or [info]) if _is_file(item)]
    videos = [item for item in files if _has_video(item)]
    if not videos:
        return {"status": "unavailable"}
    combined = next((item for item in videos if _has_audio(item)), None)
    if combined:
        return {"status": "ok", "title": info.get("title"), "video": _request(combined)}

    audio = next((
        item for item in files
        if item.get("vcodec") == "none" and _has_audio(item) and item.get("ext") in ("m4a", "mp4")
    ), None)
    mp4 = next((item for item in videos if item.get("ext") == "mp4"), None)
    if audio and mp4:
        return {
            "status": "ok", "title": info.get("title"),
            "video": _request(mp4), "audio": _request(audio),
        }
    return {"status": "unavailable"}


def resolve(url):
    options = {
        "logger": _QuietLogger(),
        "quiet": True,
        "cachedir": False,
        "socket_timeout": 15,
        "retries": 1,
        "extractor_retries": 1,
        "noplaylist": True,
        "ignore_no_formats_error": True,
        "format": "b/bv/ba",
    }
    try:
        with YoutubeDL(options) as downloader:
            info = downloader.extract_info(url, download=False)
            return json.dumps(_select(info) if info else {"status": "unavailable"})
    except DownloadError:
        return '{"status":"unavailable"}'
