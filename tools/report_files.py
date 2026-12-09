#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The files of a problem report (a voice recording, later photos or logs), out of its GlitchTip event.

    tools/report_files.py LUCH-1A2B3C4D [OUT_DIR]

GlitchTip throws Sentry "attachment" items away, so ReportUpload puts each file in the event's "extra" as base64
under "file:<name>", listed in "extra.attachments". LUCH-… is the number the person was shown: the first 8 hex
digits of the report's id, which each event sent for it carries in its "report" tag (an attempt sent again is a new
event; a computer joining a TV's report sends its own, PROTOCOL.md 6d). This finds every such event, writes each
file inside them into OUT_DIR (default: the current one) readable by you alone, prints what it wrote, and names the
bigger files that went to luch-files (extra.uploads, 6b) with the command that fetches them. A voice recording is AAC in MP4 (voice.m4a): `whisper voice.m4a` or any
speech-to-text takes it; delete it after.

The API token is read from $GLITCH_TOKEN or ~/.glitch-token and never printed. $GLITCH_URL is the GlitchTip's address
(https only); $GLITCH_ORG and $GLITCH_PROJECT default to "luch".
"""
import base64
import binascii
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request


def fail(message):
    sys.exit("report_files: " + message)


def clean(text):
    """What the server says, printable: no control characters (a terminal's escapes) in a name or a type."""
    return re.sub(r"[\x00-\x1f\x7f-\x9f]", "?", str(text))


def get(url, token):
    """One API page and the next page's URL (GlitchTip's Link header, as Sentry's), or None."""
    req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            body = json.loads(r.read().decode("utf-8"), strict=False)
            link = r.headers.get("Link", "")
    except urllib.error.HTTPError as e:
        fail(f"{url}: HTTP {e.code}" + (" (the token?)" if e.code in (401, 403) else ""))
    except (urllib.error.URLError, OSError) as e:
        fail(f"{url}: {e}")
    nxt = None
    for part in link.split(","):
        m = re.search(r'<([^>]+)>;\s*rel="next"(?:;\s*results="(\w+)")?', part)
        if m and m.group(2) != "false":
            nxt = m.group(1)
    return body, nxt


def pages(url, token):
    while url:
        body, url = get(url, token)
        yield from body


def token():
    t = os.environ.get("GLITCH_TOKEN")
    if t:
        return t.strip()
    path = os.path.expanduser("~/.glitch-token")
    try:
        with open(path) as f:
            t = f.read().strip()
    except OSError:
        fail("no API token: set GLITCH_TOKEN or put one in ~/.glitch-token")
    if not t:
        fail("~/.glitch-token is empty")
    return t


def main():
    if len(sys.argv) < 2 or not re.fullmatch(r"(?i)LUCH-[0-9a-f]{8}", sys.argv[1]):
        sys.exit(__doc__)
    number = sys.argv[1].upper()
    prefix = number[5:].lower()
    out = sys.argv[2] if len(sys.argv) > 2 else "."
    base = os.environ.get("GLITCH_URL", "").rstrip("/")
    if not base:
        fail("set GLITCH_URL to the GlitchTip's address")
    if urllib.parse.urlparse(base).scheme != "https":
        fail("GLITCH_URL must be https: the token goes with each request")
    org = os.environ.get("GLITCH_ORG", "luch")
    project = os.environ.get("GLITCH_PROJECT", "luch")
    t = token()

    found = {}
    query = urllib.parse.quote("Problem report")
    for issue in pages(f"{base}/api/0/projects/{org}/{project}/issues/?query={query}", t):
        for e in pages(f"{base}/api/0/issues/{issue['id']}/events/", t):
            # The list is in snake_case, one event in camelCase.
            e["eventID"] = e.get("eventID") or e.get("event_id", "")
            tags = {x.get("key"): x.get("value") for x in e.get("tags") or []}
            report = tags.get("report") or e["eventID"]   # reports from before the tag: the event id
            if report.startswith(prefix):
                found[e["eventID"]] = e   # every event of the report: sent again, a computer joining it (6d)
    if not found:
        fail(f"{number}: not found")

    os.makedirs(out, exist_ok=True)
    none = True
    for event_id in sorted(found):
        full, _ = get(f"{base}/api/0/projects/{org}/{project}/events/{event_id}/", t)
        extra = full.get("context") or {}
        for u in extra.get("uploads") or []:
            none = False
            print(f"{event_id}: {clean(str(u.get('name', '')))} in luch-files ({clean(str(u.get('title', '')))}, "
                  f"{u.get('bytes')} bytes): luch-files/fetch.py {event_id}")
        for a in extra.get("attachments") or []:
            none = False
            write(number, event_id, out, extra, a)
    if none:
        print(f"{number}: no files in this report")


def write(number, event_id, out, extra, a):
    name = clean(os.path.basename(str(a.get("name", "file")))) or "file"
    key = a.get("key", "file:" + name)
    if key not in extra:
        print(f"{name}: listed, but not in the event (cut by the server?)", file=sys.stderr)
        return
    try:
        data = base64.b64decode(extra[key], validate=True)
    except (binascii.Error, ValueError) as e:
        print(f"{name}: not base64 ({e})", file=sys.stderr)
        return
    if a.get("bytes") is not None and len(data) != int(a["bytes"]):
        print(f"{name}: {len(data)} bytes, the report says {a['bytes']}: cut short", file=sys.stderr)
    path = os.path.join(out, f"{number}-{event_id[:8]}-{name}")
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    os.chmod(path, 0o600)
    print(f"{path}: {clean(a.get('title', ''))}, {clean(a.get('mime', ''))}, {len(data)} bytes")

if __name__ == "__main__":
    main()
