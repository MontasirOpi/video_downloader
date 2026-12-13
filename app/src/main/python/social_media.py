"""Inspect and fetch public media using yt-dlp on the device."""
import json
import os
import tempfile
from concurrent.futures import ThreadPoolExecutor
from functools import partial

from yt_dlp import YoutubeDL
from yt_dlp.downloader.dash import DashSegmentsFD
from yt_dlp.downloader.hls import HlsFD
from yt_dlp.networking import Request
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


def _can_mux(item, audio=False):
    # MediaMuxer supports fewer codecs than MediaExtractor or the player.
    codec = (item.get("acodec" if audio else "vcodec") or "").lower()
    if item["ext"] in ("m4a", "mp4"):
        return codec.startswith(("mp4a", "aac") if audio else ("avc1", "avc3", "h264", "hvc1", "hev1", "hevc"))
    if item["ext"] in ("webm", "opus"):
        return codec.startswith(("opus", "vorbis") if audio else ("vp8", "vp08", "vp9", "vp09"))
    return False


def _looks_like_media(data, ext):
    if len(data) < 12:
        return False
    if ext in ("mp4", "m4v", "mov", "3gp", "m4a"):
        return data[4:8] in (b"ftyp", b"moov", b"mdat", b"wide", b"free", b"styp", b"moof")
    if ext in ("webm", "mkv"):
        return data.startswith(b"\x1aE\xdf\xa3")
    return data.startswith((b"OggS", b"ID3", b"RIFF", b"fLaC", b"\xff", b"\x1aE\xdf\xa3"))


def _probe(item, cache_dir):
    try:
        request = _request(item)
        if "stream" in request:
            # Native HLS/DASH test mode fetches the first fragment only.
            with tempfile.TemporaryDirectory(dir=cache_dir) as directory:
                path = os.path.join(directory, "sample")
                if not transfer_stream(json.dumps(request["stream"]), path, test=True):
                    return False
                with open(path, "rb") as sample:
                    data = sample.read(512)
                return _looks_like_media(data, item["ext"]) or (
                    len(data) >= 376 and data[0] == data[188] == 0x47)
        # Read a prefix using only the headers passed to the Android downloader.
        # A HEAD response alone doesn't prove the CDN will serve the media.
        options = dict(_options(), socket_timeout=6, retries=0)
        with YoutubeDL(options, auto_init=False) as client:
            with client.urlopen(Request(request["url"], headers=request["headers"])) as response:
                if response.status != 200:
                    return False
                mime = response.headers.get("Content-Type", "").split(";")[0].lower().strip()
                if mime and not mime.startswith(("video/", "audio/")) and mime not in (
                        "application/octet-stream", "binary/octet-stream", "application/download",
                        "application/ogg", "application/mp4"):
                    return False
                return _looks_like_media(response.read(64), item["ext"])
    except Exception:
        # One expired variant must not hide the other qualities.
        return False


def _verified(files, probe):
    unique = {}
    for item in files:
        key = (item["url"], item["ext"], item["protocol"], item.get("format_id")
               if item["protocol"] not in ("http", "https") else None,
               tuple(sorted((item.get("http_headers") or {}).items())))
        unique.setdefault(key, []).append(item)
    with ThreadPoolExecutor(max_workers=4) as pool:
        checks = pool.map(probe, (group[0] for group in unique.values()))
        valid = {id(item) for group, ok in zip(unique.values(), checks) if ok for item in group}
    return [item for item in files if id(item) in valid]


def _select(info, probe):
    if info.get("is_live"):
        return {"status": "live"}
    if "entries" in info:
        for entry in info["entries"]:
            if entry:
                result = _select(entry, probe)
                if result.get("status") == "ok":
                    return result
        return {"status": "unavailable"}

    files = [item for item in reversed(info.get("formats") or [info]) if _usable(item)]
    source_has_audio = any(_audio(item) for item in files)
    candidates = []
    for item in files:
        if item.get("vcodec") == "none":
            if _audio(item) and item.get("ext") in _AUDIO:
                candidates.append(item)
            continue
        if item.get("ext") not in _VIDEO:
            continue
        segmented = item["protocol"] not in ("http", "https")
        if segmented or (not _audio(item) and source_has_audio):
            if item.get("vcodec") and not _can_mux(item):
                continue
            if segmented and _audio(item) and item.get("acodec") and not _can_mux(item, audio=True):
                continue
        candidates.append(item)

    verified = _verified(candidates, probe)
    videos = [item for item in verified if item.get("vcodec") != "none"]
    audio_files = [item for item in verified if item.get("vcodec") == "none"]
    by_height = {}
    for item in videos:
        height = _resolution(item)
        pair = None
        if not _audio(item) and source_has_audio:
            containers = {"mp4": ("m4a", "mp4"), "webm": ("webm", "opus")}
            pair = next((sound for sound in audio_files
                         if sound["ext"] in containers.get(item["ext"], ())
                         and _can_mux(sound, audio=True)), None)
            if not pair:
                continue
        option = {"height": height, "video": _request(item)}
        if pair:
            option["audio"] = _request(pair)
        choices = by_height.setdefault(height, [])
        if option not in choices:
            choices.append(option)

    options = []
    for height, choices in sorted(by_height.items(), reverse=True):
        # Prefer a single complete file. Retain one verified backup of the
        # same resolution for transient transfer failures. An unknown size
        # ("Original") is not evidence that two renditions are equivalent.
        choices.sort(key=lambda option: "audio" in option)
        primary = choices[0]
        if height and len(choices) > 1:
            primary["backup"] = choices[1]
        options.append(primary)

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


def resolve(url, cache_dir=None):
    try:
        with YoutubeDL(_options()) as downloader:
            info = downloader.extract_info(url, download=False)
            return json.dumps(_select(info, partial(_probe, cache_dir=cache_dir)) if info else {"status": "unavailable"})
    except DownloadError:
        return '{"status":"unavailable"}'


def transfer_stream(descriptor, destination, test=False):
    info = json.loads(descriptor)
    downloader_type = {"m3u8_native": HlsFD, "http_dash_segments": DashSegmentsFD}[info["protocol"]]
    options = dict(_options(), hls_use_mpegts=True, continuedl=False, nopart=True)
    if test:
        options.update(test=True, socket_timeout=6, retries=0, fragment_retries=0)
    with YoutubeDL(options) as session:
        try:
            return downloader_type(session, options).download(destination, info)[0]
        except DownloadError:
            return False
