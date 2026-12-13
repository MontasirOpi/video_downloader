"""Inspect and fetch public media using yt-dlp on the device."""
import json

from yt_dlp import YoutubeDL
from yt_dlp.downloader.dash import DashSegmentsFD
from yt_dlp.downloader.hls import HlsFD
from yt_dlp.utils import DownloadError

_VIDEO = {"mp4", "webm", "mov", "mkv", "3gp", "m4v"}
_AUDIO = {"m4a", "mp4", "webm", "opus", "ogg", "mp3", "aac", "wav", "flac"}
_PROTOCOLS = {"http", "https", "m3u8_native", "http_dash_segments"}


class _QuietLogger:
    def debug(self, message):
        pass

    warning = error = debug


def _options():
    return {
        "logger": _QuietLogger(), "quiet": True, "cachedir": False,
        "socket_timeout": 15, "retries": 1, "extractor_retries": 1,
        "fragment_retries": 1, "skip_unavailable_fragments": False,
        "noplaylist": True, "ignore_no_formats_error": True, "format": "b/bv/ba",
    }


def _usable(item):
    return (
        item.get("protocol") in _PROTOCOLS
        and (item.get("url") or "").startswith(("http://", "https://"))
        and not item.get("has_drm")
    )


def _audio(item):
    return item.get("acodec") != "none"


def _resolution(item):
    dimensions = [int(item[key]) for key in ("height", "width") if item.get(key)]
    return min(dimensions, default=0)


def _request(item):
    headers = {
        key: value
        for key, value in (item.get("http_headers") or {}).items()
        if key.lower() in {"user-agent", "referer", "origin"}
    }
    request = {"url": item["url"], "extension": item["ext"], "headers": headers}
    if item.get("protocol") in {"m3u8_native", "http_dash_segments"}:
        request["stream"] = {key: item[key] for key in (
            "url", "ext", "protocol", "fragments", "fragment_base_url", "manifest_url",
        ) if key in item}
        request["stream"]["http_headers"] = headers
    return request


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

    files = [item for item in reversed(info.get("formats") or [info]) if _usable(item)]
    videos = [item for item in files if item.get("vcodec") != "none" and item.get("ext") in _VIDEO]
    audio_files = [item for item in files if item.get("vcodec") == "none"
                   and _audio(item) and item.get("ext") in _AUDIO]
    mp4_audio = next((item for item in audio_files if item.get("ext") in ("m4a", "mp4")), None)
    webm_audio = next((item for item in audio_files if item.get("ext") in ("webm", "opus")), None)
    best_by_height = {}
    source_has_audio = any(item.get("acodec") not in (None, "none") for item in files)
    for item in videos:
        height = _resolution(item)
        pair = None
        if not _audio(item):
            pair = mp4_audio if item["ext"] == "mp4" else webm_audio if item["ext"] == "webm" else None
            if not pair and source_has_audio:
                continue
        current = best_by_height.get(height)
        if current and (current[1] is None or pair is not None):
            continue
        best_by_height[height] = item, pair

    options = []
    for height, (item, pair) in sorted(best_by_height.items(), reverse=True):
        option = {"height": height, "video": _request(item)}
        if pair:
            option["audio"] = _request(pair)
        options.append(option)

    audio_only = audio_files[0] if audio_files else next((item for item in videos if _audio(item)), None)
    if not options and not audio_only:
        return {"status": "unavailable"}
    result = {"status": "ok", "title": info.get("title"), "videos": options}
    if audio_only:
        result["audio_only"] = {
            "source": _request(audio_only), "extract": audio_only.get("vcodec") != "none",
            "bitrate": round(audio_only.get("abr") or 0),
        }
    return result


def resolve(url):
    try:
        with YoutubeDL(_options()) as downloader:
            info = downloader.extract_info(url, download=False)
            return json.dumps(_select(info) if info else {"status": "unavailable"})
    except DownloadError:
        return '{"status":"unavailable"}'


def transfer_stream(descriptor, destination):
    info = json.loads(descriptor)
    downloader_type = {"m3u8_native": HlsFD, "http_dash_segments": DashSegmentsFD}[info["protocol"]]
    options = dict(_options(), hls_use_mpegts=True, continuedl=False, nopart=True)
    with YoutubeDL(options) as session:
        try:
            return downloader_type(session, options).download(destination, info)[0]
        except DownloadError:
            return False
