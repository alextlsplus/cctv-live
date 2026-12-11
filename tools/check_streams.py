#!/usr/bin/env python3
"""Probe public stream lines for selected channels and pin the best ones in channels.json.

For each channel id given on the command line (default: cctv13):
  1. collect candidate URLs from every m3u_subscriptions list (matched by the same
     normalized name / aliases rule the app uses) plus the lines pinned by a previous run;
  2. probe each one: playlist + newest segment (speed, first-byte delay), then fetch the
     playlist again a few seconds later and require that it advanced (i.e. it is live);
  3. keep up to --keep lines, preferring previously pinned lines that still pass;
  4. write them to the channel's custom_streams with "auto": true. Hand-written entries
     (without "auto") are never touched.

The file is only rewritten, and "version" only bumped, when the pinned URL set changes.
This checks reachability and liveness from wherever it runs. It cannot tell whether the
picture is the right channel: use global_config.blocked_url_keywords for wrong-content lines.

Only the Python standard library is used.
"""
import argparse
import concurrent.futures as cf
import datetime
import json
import re
import sys
import time
import urllib.parse
import urllib.request

FALLBACK_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
BRACKETS = re.compile(r"[\(\[（【][^\)\]）】]*[\)\]）】]")
SEPARATORS = re.compile(r"[\s\-_]+")
MIN_SPEED_KBPS = 150.0
MAX_TTFB_MS = 4000
LIVE_RECHECK_SECONDS = 12
AUTO_WEIGHT = 1.2


def normalize(name):
    stripped = BRACKETS.sub("", name)
    base = name if not SEPARATORS.sub("", stripped) else stripped
    return SEPARATORS.sub("", base).upper()


def fetch(url, headers, timeout=10, limit=None):
    """Returns (final_url, body, first_byte_seconds, total_seconds)."""
    started = time.time()
    with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=timeout) as resp:
        ttfb = time.time() - started
        body = resp.read(limit) if limit else resp.read()
        return resp.geturl(), body, ttfb, time.time() - started


def parse_m3u(text):
    items, title = [], None
    for raw in text.splitlines():
        line = raw.strip().lstrip("﻿")
        if line.startswith("#EXTINF"):
            title = line.rsplit(",", 1)[-1].strip()
        elif line and not line.startswith("#") and title:
            items.append((title, line.split("$", 1)[0].strip()))
            title = None
    return items


def media_playlist(url, headers):
    """Follows a master playlist down to a media playlist. Returns (final_url, text, ttfb)."""
    final, body, ttfb, _ = fetch(url, headers, limit=512 * 1024)
    text = body.decode("utf-8", "replace")
    if "#EXTM3U" not in text[:300]:
        raise ValueError("not an HLS playlist")
    for _ in range(2):
        if "#EXT-X-STREAM-INF" not in text:
            break
        variant = next(l.strip() for l in text.splitlines() if l.strip() and not l.startswith("#"))
        final, body, _, _ = fetch(urllib.parse.urljoin(final, variant), headers, limit=512 * 1024)
        text = body.decode("utf-8", "replace")
    return final, text, ttfb


def segments(text):
    return [l.strip() for l in text.splitlines() if l.strip() and not l.startswith("#")]


def probe(url, headers):
    """Returns dict(ok, speed, ttfb, reason)."""
    try:
        final, text, ttfb = media_playlist(url, headers)
        if "#EXT-X-ENDLIST" in text:
            return {"ok": False, "reason": "not live (VOD playlist)"}
        first = segments(text)
        if not first:
            return {"ok": False, "reason": "no segments"}
        _, data, _, took = fetch(urllib.parse.urljoin(final, first[-1]), headers, timeout=15, limit=2 * 1024 * 1024)
        if len(data) < 16 * 1024:
            return {"ok": False, "reason": "segment too small"}
        speed = len(data) / 1024.0 / max(took, 0.01)
        ttfb_ms = int(ttfb * 1000)
        if speed < MIN_SPEED_KBPS:
            return {"ok": False, "speed": speed, "ttfb": ttfb_ms, "reason": "too slow"}
        if ttfb_ms > MAX_TTFB_MS:
            return {"ok": False, "speed": speed, "ttfb": ttfb_ms, "reason": "slow first byte"}
        time.sleep(LIVE_RECHECK_SECONDS)
        _, text2, _ = media_playlist(url, headers)
        second = segments(text2)
        if not second or second[-1] == first[-1]:
            return {"ok": False, "speed": speed, "ttfb": ttfb_ms, "reason": "playlist not advancing"}
        return {"ok": True, "speed": speed, "ttfb": ttfb_ms, "reason": ""}
    except Exception as e:  # noqa: BLE001 - any failure means the line is unusable
        code = getattr(e, "code", None)
        return {"ok": False, "reason": ("HTTP %s" % code) if code else str(e)[:60]}


def score(result):
    return result["speed"] * AUTO_WEIGHT - result["ttfb"] * 0.1


def render_streams(streams):
    if not streams:
        return "[]"
    rows = []
    for s in streams:
        parts = ['"name": %s' % json.dumps(s["name"], ensure_ascii=False), '"url": %s' % json.dumps(s["url"])]
        for key in ("weight", "referer", "user_agent", "auto"):
            if s.get(key) is not None:
                parts.append('"%s": %s' % (key, json.dumps(s[key], ensure_ascii=False)))
        rows.append("        { " + ", ".join(parts) + " }")
    return "[\n" + ",\n".join(rows) + "\n      ]"


def replace_streams(text, channel_id, streams):
    pattern = re.compile(r'("id": "%s",.*?"custom_streams": )\[.*?\]' % re.escape(channel_id), re.S)
    match = pattern.search(text)
    if not match:
        raise SystemExit("custom_streams of %s not found in channels.json text" % channel_id)
    return text[:match.end(1)] + render_streams(streams) + text[match.end():]


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("channels", nargs="*", default=["cctv13"], help="channel ids to check")
    ap.add_argument("--config", default="channels.json")
    ap.add_argument("--mirror", default="app/src/main/assets/channels.json", help="second copy kept identical")
    ap.add_argument("--keep", type=int, default=3, help="lines to pin per channel")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    text = open(args.config, encoding="utf-8").read()
    config = json.loads(text)
    glob = config.get("global_config") or {}
    headers = {"User-Agent": glob.get("default_user_agent") or FALLBACK_UA}
    if glob.get("default_referer"):
        headers["Referer"] = glob["default_referer"]
    blocked = [k.lower() for k in (glob.get("blocked_url_keywords") or []) if k]

    lists = []
    for sub in glob.get("m3u_subscriptions") or []:
        try:
            _, body, _, _ = fetch(sub["url"], headers, timeout=25)
            items = parse_m3u(body.decode("utf-8", "replace"))
            print("list %-40s %d entries" % (sub.get("name_en") or sub["name"], len(items)))
            lists.append(items)
        except Exception as e:  # noqa: BLE001
            print("list %-40s FAILED %s" % (sub.get("name_en") or sub.get("name"), str(e)[:60]))

    changed = False
    for channel in config["channels"]:
        if channel["id"] not in args.channels:
            continue
        keys = {normalize(n) for n in [channel["name"]] + (channel.get("aliases") or [])}
        existing = [s for s in (channel.get("custom_streams") or []) if s and s.get("url")]
        manual = [s for s in existing if not s.get("auto")]
        pinned = [s["url"] for s in existing if s.get("auto")]
        manual_urls = {s["url"] for s in manual}

        candidates = list(pinned)
        for items in lists:
            for title, url in items:
                if normalize(title) in keys and url.startswith("http") and url not in candidates:
                    candidates.append(url)
        candidates = [u for u in candidates
                      if u not in manual_urls and not any(k in u.lower() for k in blocked)]

        print("\n== %s: %d candidates" % (channel["id"], len(candidates)))
        with cf.ThreadPoolExecutor(8) as pool:
            results = dict(zip(candidates, pool.map(lambda u: probe(u, headers), candidates)))
        for url in candidates:
            r = results[url]
            print("  %-4s %6.0f KB/s %5d ms  %-24s %s" % (
                "OK" if r["ok"] else "FAIL", r.get("speed", 0), r.get("ttfb", 0), r["reason"], url[:90]))

        good = [u for u in candidates if results[u]["ok"]]
        keep = [u for u in pinned if u in good][:args.keep]
        for url in sorted(good, key=lambda u: -score(results[u])):
            if len(keep) >= args.keep:
                break
            if url not in keep:
                keep.append(url)

        if not keep:
            print("  no line passed; leaving the pinned lines as they are")
            continue
        if set(keep) == set(pinned):
            print("  pinned lines unchanged")
            continue
        auto = [{"name": "Auto #%d" % (i + 1), "url": u, "weight": AUTO_WEIGHT, "auto": True}
                for i, u in enumerate(keep)]
        text = replace_streams(text, channel["id"], manual + auto)
        changed = True
        print("  pinned: " + ", ".join(urllib.parse.urlparse(u).netloc for u in keep))

    if not changed:
        print("\nno change")
        return 0
    today = int(datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d")) * 100 + 1
    version = max(int(config["version"]) + 1, today)
    text = re.sub(r'"version": \d+', '"version": %d' % version, text, count=1)
    text = re.sub(r'"updated_at": "[^"]*"', '"updated_at": "%s"' % datetime.datetime.now(
        datetime.timezone.utc).strftime("%Y-%m-%d"), text, count=1)
    json.loads(text)  # must still be valid JSON
    print("\nnew version %d" % version)
    if args.dry_run:
        print("dry run: nothing written")
        return 0
    for path in (args.config, args.mirror):
        if path:
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
