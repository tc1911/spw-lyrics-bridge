#!/usr/bin/env python3
"""Local lyrics hub.

接收各个歌词提供方（SPW 插件、SPlayer Next 等）推来的曲目 / 歌词 / 进度，
选出一个当前活跃的提供方，再转给各个歌词显示端（Noctalia lyrics 组件、Kotonoha）。

    provider ──POST /ingest/<name>──▶ hub ──noctalia msg──▶ Noctalia
                                        └─POST /kotonoha/adapter──▶ Kotonoha

只用标准库，不需要额外依赖。
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import threading
import time
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HUB_HOST = os.environ.get("LYRICS_HUB_HOST", "127.0.0.1")
HUB_PORT = int(os.environ.get("LYRICS_HUB_PORT", "28747"))

STALE_SECONDS = float(os.environ.get("LYRICS_HUB_STALE", "15"))
PRIORITY = [
    item.strip()
    for item in os.environ.get("LYRICS_HUB_PRIORITY", "spw,splayernext").split(",")
    if item.strip()
]

# 接收端：Noctalia
NOCTALIA_BIN = os.environ.get("LYRICS_HUB_NOCTALIA", "/usr/bin/noctalia")
NOCTALIA_SERVICE = os.environ.get("LYRICS_HUB_NOCTALIA_SERVICE", "h465855hgg/lyrics:service")

# 接收端：Kotonoha adapter
KOTONOHA_HOST = os.environ.get("LYRICS_HUB_KOTONOHA_HOST", "127.0.0.1")
KOTONOHA_PORT = int(os.environ.get("LYRICS_HUB_KOTONOHA_PORT", "28745"))
KOTONOHA_PATH = "/kotonoha/adapter"
ADAPTER_ID = "lyrics-hub"

# 提供方：SPlayer Next External API（轮询）
SPLAYER_URL = os.environ.get("LYRICS_HUB_SPLAYER_URL", "http://127.0.0.1:14558").rstrip("/")
SPLAYER_ENABLED = os.environ.get("LYRICS_HUB_SPLAYER", "1") == "1"
SPLAYER_POLL_INTERVAL = float(os.environ.get("LYRICS_HUB_SPLAYER_POLL", "0.5"))

PROVIDER_LABELS = {
    "spw": "Salt Player",
    "splayernext": "SPlayer Next",
    "splayer-next": "SPlayer Next",
}

CLOCK_INTERVAL = float(os.environ.get("LYRICS_HUB_CLOCK_INTERVAL", "1.0"))
FULL_REFRESH_INTERVAL = float(os.environ.get("LYRICS_HUB_FULL_REFRESH", "10.0"))


def log(message: str) -> None:
    stamp = time.strftime("%H:%M:%S")
    sys.stderr.write(f"[{stamp}] {message}\n")
    sys.stderr.flush()


# ---------------------------------------------------------------------------
# 规范化的提供方状态
# ---------------------------------------------------------------------------


def _as_int(value, default: int = 0) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def _as_str(value) -> str:
    return value if isinstance(value, str) else ("" if value is None else str(value))


def normalize_track(raw) -> dict | None:
    if not isinstance(raw, dict):
        return None
    track = {
        "id": _as_str(raw.get("id")),
        "title": _as_str(raw.get("title")),
        "artist": _as_str(raw.get("artist")),
        "album": _as_str(raw.get("album")),
        "durationMs": max(0, _as_int(raw.get("durationMs"), 0)),
        "path": _as_str(raw.get("path")),
    }
    if not track["title"] and not track["id"]:
        return None
    return track


def normalize_words(raw_words) -> list[dict]:
    words: list[dict] = []
    if not isinstance(raw_words, list):
        return words
    for item in raw_words:
        if not isinstance(item, dict):
            continue
        text = _as_str(item.get("text"))
        if not text:
            continue
        start = _as_int(item.get("startMs"), 0)
        end = _as_int(item.get("endMs"), start)
        if start < 0:
            continue
        if end < start:
            end = start
        words.append({"startMs": start, "endMs": end, "text": text})
    return words


def normalize_lines(raw_lines) -> list[dict]:
    lines: list[dict] = []
    if not isinstance(raw_lines, list):
        return lines
    for item in raw_lines:
        if not isinstance(item, dict):
            continue
        start = _as_int(item.get("startMs"), -1)
        if start < 0:
            continue
        text = _as_str(item.get("text"))
        if not text:
            continue
        end = _as_int(item.get("endMs"), start)
        if end < start:
            end = start
        lines.append(
            {
                "startMs": start,
                "endMs": end,
                "text": text,
                "translation": _as_str(item.get("translation")),
                "words": normalize_words(item.get("words")),
            }
        )
    lines.sort(key=lambda line: line["startMs"])
    return lines


class ProviderState:
    """一个提供方最近一次上报的完整状态。"""

    def __init__(self, name: str) -> None:
        self.name = name
        self.updated_at = time.monotonic()
        self.playing = False
        self.position_ms = 0
        self.track: dict | None = None
        self.cover: str | None = None
        self.lines: list[dict] = []
        self.lines_version = 0

    def apply(self, payload: dict) -> None:
        self.updated_at = time.monotonic()
        if "playing" in payload:
            self.playing = bool(payload.get("playing"))
        if "positionMs" in payload:
            self.position_ms = max(0, _as_int(payload.get("positionMs"), self.position_ms))
        if "track" in payload:
            track = normalize_track(payload.get("track"))
            if track is not None:
                self.track = track
        if "cover" in payload:
            cover = payload.get("cover")
            self.cover = cover if isinstance(cover, str) and cover else None
        if "lines" in payload:
            self.lines = normalize_lines(payload.get("lines"))
            self.lines_version += 1

    @property
    def label(self) -> str:
        return PROVIDER_LABELS.get(self.name, self.name)


def seconds(ms: int) -> float:
    return round(max(0, ms) / 1000.0, 3)


def iso_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


# ---------------------------------------------------------------------------
# 接收端
# ---------------------------------------------------------------------------


class NoctaliaReceiver:
    """Noctalia lyrics 插件的外部推送协议：noctalia msg ... push-state '<json>'。"""

    def send(self, event: str, payload: dict) -> None:
        data = json.dumps(payload, ensure_ascii=False)
        try:
            subprocess.run(
                [NOCTALIA_BIN, "msg", "plugin", NOCTALIA_SERVICE, "all", event, data],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=3,
                check=False,
            )
        except Exception:
            pass

    def full(self, provider: ProviderState) -> None:
        payload = {
            "track": self.track_json(provider),
            "lines": [self.line_json(line) for line in provider.lines],
            "position": provider.position_ms * 1000,
            "playing": provider.playing,
        }
        if provider.cover:
            payload["cover"] = provider.cover
        self.send("push-state", payload)

    def clock(self, provider: ProviderState) -> None:
        self.send(
            "push-state",
            {"position": provider.position_ms * 1000, "playing": provider.playing},
        )

    def track_json(self, provider: ProviderState) -> dict:
        track = provider.track or {}
        duration = max(0, _as_int(track.get("durationMs"), 0))
        return {
            "title": track.get("title", ""),
            "artist": track.get("artist", ""),
            "album": track.get("album", ""),
            "duration": duration * 1000,
            "position": provider.position_ms * 1000,
            "status": "Playing" if provider.playing else "Paused",
            "playerInstance": provider.name,
            "playerName": provider.label,
            "trackId": track.get("id", ""),
            "mediaUrl": track.get("path", ""),
        }

    def line_json(self, line: dict) -> dict:
        return {
            "time": line["startMs"],
            "duration": max(0, line["endMs"] - line["startMs"]),
            "text": line["text"],
            "translation": line.get("translation") or "",
            "romanization": "",
            "chars": chars_from_words(line),
        }


def chars_from_words(line: dict) -> list[int]:
    """把逐词时间展开成 Noctalia 要的逐字符（码点）时间；对不齐就返回空。"""
    words = line.get("words") or []
    text = line.get("text") or ""
    if not words or not text:
        return []
    out: list[int] = []
    joined_parts: list[str] = []
    for word in words:
        word_text = word.get("text") or ""
        if not word_text:
            continue
        joined_parts.append(word_text)
        start = word["startMs"]
        end = max(start, word["endMs"])
        span = end - start
        count = len(word_text)
        for index in range(count):
            out.append(start + (span * index) // count)
    if "".join(joined_parts) != text:
        return []
    previous = -1
    for value in out:
        if value < 0 or value < previous:
            return []
        previous = value
    return out


class KotonohaReceiver:
    """Kotonoha 的外部 adapter 协议：POST /kotonoha/adapter（snapshot / clock）。"""

    def __init__(self) -> None:
        self.sequence = int(time.time() * 1000)
        self.track_ref: str | None = None

    def post(self, payload: dict) -> None:
        self.sequence += 1
        body = dict(payload)
        body["sequence"] = self.sequence
        body["capturedAt"] = iso_now()
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        request = urllib.request.Request(
            "http://%s:%d%s" % (KOTONOHA_HOST, KOTONOHA_PORT, KOTONOHA_PATH),
            data=data,
            headers={"Content-Type": "application/json; charset=utf-8"},
            method="POST",
        )
        try:
            urllib.request.urlopen(request, timeout=1.5).read()
        except Exception:
            pass

    def full(self, provider: ProviderState) -> None:
        track = provider.track or {}
        stable_id = track.get("id", "")
        track_ref = None
        if stable_id:
            track_ref = "%s:%s:%s" % (ADAPTER_ID, provider.name, stable_id)
        self.track_ref = track_ref
        duration = max(0, _as_int(track.get("durationMs"), 0))
        playback: dict = {
            "playerId": provider.name,
            "status": "Playing" if provider.playing else "Paused",
            "positionS": seconds(provider.position_ms),
        }
        if duration > 0:
            playback["durationS"] = seconds(duration)
        track_json = {
            "stableId": stable_id,
            "title": track.get("title", ""),
            "rawTitle": track.get("title", ""),
            "artist": track.get("artist", ""),
            "album": track.get("album", ""),
        }
        path = track.get("path") or ""
        if path:
            track_json["url"] = ("file://" + path) if path.startswith("/") else path
        if duration > 0:
            track_json["durationS"] = seconds(duration)
        playback["track"] = track_json
        self.post(
            {
                "protocol": "kotonoha.adapter",
                "version": 1,
                "type": "snapshot",
                "adapter": ADAPTER_ID,
                "playback": playback,
                "lyrics": self.lyrics_doc(provider, duration),
            }
        )

    def lyrics_doc(self, provider: ProviderState, duration_ms: int) -> dict | None:
        lines = [line for line in provider.lines if line["startMs"] >= 0]
        if not lines:
            return None
        word_timed = any(kotonoha_words(line) for line in lines)
        doc: dict = {
            "source": "hub",
            "sourceName": provider.label,
            "timing": "Word" if word_timed else "Line",
            "lines": [],
        }
        if duration_ms > 0:
            doc["durationS"] = seconds(duration_ms)
        track = provider.track or {}
        if track.get("id"):
            doc["songId"] = track.get("id", "")
        for index, line in enumerate(lines):
            item: dict = {
                "index": index,
                "id": str(index),
                "start": seconds(line["startMs"]),
                "end": seconds(max(line["startMs"], line["endMs"])),
                "text": line["text"],
                "translation": line.get("translation") or "",
                "words": [],
            }
            words = kotonoha_words(line)
            if words:
                item["words"] = words
            doc["lines"].append(item)
        return doc

    def clock(self, provider: ProviderState) -> None:
        if not self.track_ref:
            return
        self.post(
            {
                "protocol": "kotonoha.adapter",
                "version": 1,
                "type": "clock",
                "adapter": ADAPTER_ID,
                "trackRef": self.track_ref,
                "positionS": seconds(provider.position_ms),
                "status": "Playing" if provider.playing else "Paused",
            }
        )


def kotonoha_words(line: dict) -> list[dict]:
    """Kotonoha 逐词数据；文本拼不回整行时返回空（退回整行高亮）。"""
    words = line.get("words") or []
    if not words:
        return []
    joined = "".join(word.get("text") or "" for word in words)
    if joined != (line.get("text") or ""):
        return []
    out: list[dict] = []
    for word in words:
        start = word["startMs"]
        end = max(start, word["endMs"])
        out.append(
            {
                "start": seconds(start),
                "end": seconds(end),
                "text": word.get("text") or "",
            }
        )
    return out


# ---------------------------------------------------------------------------
# 提供方：SPlayer Next External API 轮询
# ---------------------------------------------------------------------------


def fetch_json(url: str, timeout: float = 1.5):
    try:
        with urllib.request.urlopen(url, timeout=timeout) as response:
            return json.loads(response.read().decode("utf-8"))
    except Exception:
        return None


def splayer_lines(raw_lines) -> list[dict]:
    lines: list[dict] = []
    if not isinstance(raw_lines, list):
        return lines
    for item in raw_lines:
        if not isinstance(item, dict):
            continue
        raw_words = item.get("words") or []
        words: list[dict] = []
        text_parts: list[str] = []
        start = _as_int(item.get("startTime"), -1)
        end = _as_int(item.get("endTime"), start)
        for word in raw_words:
            if not isinstance(word, dict):
                continue
            word_text = _as_str(word.get("word"))
            if not word_text:
                continue
            text_parts.append(word_text)
            word_start = _as_int(word.get("startTime"), start)
            word_end = _as_int(word.get("endTime"), word_start)
            if word_start < 0:
                word_start = max(0, start)
            if word_end < word_start:
                word_end = word_start
            words.append({"startMs": word_start, "endMs": word_end, "text": word_text})
        text = "".join(text_parts) or _as_str(item.get("text"))
        if not text:
            continue
        if start < 0:
            continue
        if end < start:
            end = start
        lines.append(
            {
                "startMs": start,
                "endMs": end,
                "text": text,
                "translation": _as_str(item.get("translatedLyric")),
                "words": words,
            }
        )
    lines.sort(key=lambda line: line["startMs"])
    return lines


class SPlayerNextPoller(threading.Thread):
    """轮询 SPlayer Next 的 External API，把当前曲目/歌词作为提供方 splayernext。"""

    def __init__(self, hub: "LyricsHub") -> None:
        super().__init__(name="splayernext-poller", daemon=True)
        self.hub = hub
        self.current_track: str | None = None
        self.lyrics_track: str | None = None

    def run(self) -> None:
        while True:
            try:
                self.poll_once()
            except Exception as exc:  # noqa: BLE001
                log("splayernext poll error: %r" % (exc,))
            time.sleep(SPLAYER_POLL_INTERVAL)

    def poll_once(self) -> None:
        now_playing = fetch_json(SPLAYER_URL + "/api/now-playing")
        if not isinstance(now_playing, dict):
            return
        track = now_playing.get("track")
        if not isinstance(track, dict):
            return
        track_id = _as_str(track.get("id"))
        if not track_id:
            return
        artists = track.get("artists")
        artist = "/".join(
            _as_str(item.get("name")) for item in artists if isinstance(item, dict)
        ) if isinstance(artists, list) else _as_str(track.get("artist"))
        album_raw = track.get("album")
        album = _as_str(album_raw.get("name")) if isinstance(album_raw, dict) else _as_str(album_raw)
        payload: dict = {
            "playing": now_playing.get("state") == "playing",
            "positionMs": max(0, _as_int(now_playing.get("position"), 0)),
            "track": {
                "id": track_id,
                "title": _as_str(track.get("title")),
                "artist": artist,
                "album": album,
                "durationMs": max(0, _as_int(track.get("duration"), 0)),
            },
        }
        if track_id != self.current_track:
            self.current_track = track_id
            self.lyrics_track = None
            payload["lines"] = []
        if self.lyrics_track != track_id and now_playing.get("lyricAvailable"):
            lyrics = fetch_json(SPLAYER_URL + "/api/lyrics")
            if isinstance(lyrics, dict) and _as_str(lyrics.get("trackId")) == track_id:
                raw_lines = lyrics.get("lyric")
                if isinstance(raw_lines, list):
                    payload["lines"] = splayer_lines(raw_lines)
                    self.lyrics_track = track_id
        self.hub.apply("splayernext", payload)


# ---------------------------------------------------------------------------
# Hub
# ---------------------------------------------------------------------------


class LyricsHub:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.providers: dict[str, ProviderState] = {}
        self.noctalia = NoctaliaReceiver()
        self.kotonoha = KotonohaReceiver()
        self.last_key: tuple | None = None
        self.last_full_at = 0.0
        self.last_clock_at = 0.0

    def apply(self, name: str, payload: dict) -> None:
        with self.lock:
            provider = self.providers.get(name)
            if provider is None:
                provider = ProviderState(name)
                self.providers[name] = provider
            provider.apply(payload)

    def pick_active(self) -> ProviderState | None:
        now = time.monotonic()
        with self.lock:
            for name in [n for n, p in self.providers.items() if now - p.updated_at > STALE_SECONDS]:
                del self.providers[name]
            live = list(self.providers.values())
        if not live:
            return None
        playing = [provider for provider in live if provider.playing]
        pool = playing or live

        def rank(provider: ProviderState) -> tuple:
            index = PRIORITY.index(provider.name) if provider.name in PRIORITY else len(PRIORITY)
            return index, -provider.updated_at

        pool.sort(key=rank)
        return pool[0]

    def status(self) -> dict:
        with self.lock:
            providers = {
                name: {
                    "playing": provider.playing,
                    "positionMs": provider.position_ms,
                    "track": (provider.track or {}).get("title", ""),
                    "lines": len(provider.lines),
                    "linesVersion": provider.lines_version,
                    "updatedAgo": round(time.monotonic() - provider.updated_at, 2),
                }
                for name, provider in self.providers.items()
            }
        active = self.pick_active()
        return {"active": active.name if active else None, "providers": providers}

    def run(self) -> None:
        while True:
            try:
                self.tick()
            except Exception as exc:  # noqa: BLE001
                log("hub loop error: %r" % (exc,))
            time.sleep(0.2)

    def tick(self) -> None:
        provider = self.pick_active()
        if provider is None:
            return
        now = time.monotonic()
        key = (
            provider.name,
            (provider.track or {}).get("id", ""),
            provider.lines_version,
        )
        if key != self.last_key or now - self.last_full_at >= FULL_REFRESH_INTERVAL:
            self.noctalia.full(provider)
            self.kotonoha.full(provider)
            self.last_key = key
            self.last_full_at = now
            self.last_clock_at = now
        elif now - self.last_clock_at >= CLOCK_INTERVAL:
            self.noctalia.clock(provider)
            self.kotonoha.clock(provider)
            self.last_clock_at = now


HUB = LyricsHub()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args) -> None:  # 安静点
        pass

    def reply(self, status: int, payload: dict) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def do_GET(self) -> None:
        if self.path == "/status":
            self.reply(200, HUB.status())
        else:
            self.reply(404, {"error": "not_found"})

    def do_POST(self) -> None:
        path = self.path.split("?", 1)[0]
        if not path.startswith("/ingest/"):
            self.reply(404, {"error": "not_found"})
            return
        name = path[len("/ingest/"):].strip("/")
        if not name:
            self.reply(400, {"error": "missing_provider"})
            return
        length = _as_int(self.headers.get("Content-Length"), 0)
        if length <= 0 or length > 4 * 1024 * 1024:
            self.reply(400, {"error": "bad_length"})
            return
        try:
            payload = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception:
            self.reply(400, {"error": "bad_json"})
            return
        if not isinstance(payload, dict):
            self.reply(400, {"error": "bad_payload"})
            return
        HUB.apply(name, payload)
        self.reply(200, {"ok": True})


def main() -> None:
    if SPLAYER_ENABLED:
        SPlayerNextPoller(HUB).start()
    threading.Thread(target=HUB.run, name="hub-loop", daemon=True).start()
    server = ThreadingHTTPServer((HUB_HOST, HUB_PORT), Handler)
    log("lyrics hub listening on http://%s:%d" % (HUB_HOST, HUB_PORT))
    server.serve_forever()


if __name__ == "__main__":
    main()
