#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The files of a problem report (a voice recording, later photos or logs), out of its GlitchTip event.

    tools/report_files.py LUCH-1A2B3C4D [OUT_DIR]

GlitchTip throws Sentry "attachment" items away, so ReportUpload puts each file in the event's "extra" as base64
under "file:<name>", listed in "extra.attachments". This finds the event by the number the person was shown (the
event id's first 8 hex digits), writes each file into OUT_DIR (default: the current one) and prints what it wrote.
A voice recording is AAC in MP4 (voice.m4a): `whisper voice.m4a` or any speech-to-text takes it; delete it after.

The API token is read from $GLITCH_TOKEN or ~/.glitch-token and never printed. $GLITCH_URL is the GlitchTip's address
(the DSN's host); $GLITCH_ORG and $GLITCH_PROJECT default to "luch".
"""
import base64
import json
import os
import sys
import urllib.request


def get(url, token):
    req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token})
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode("utf-8"), strict=False)


def main():
    if len(sys.argv) < 2 or not sys.argv[1].upper().startswith("LUCH-"):
        sys.exit(__doc__)
    number = sys.argv[1].upper()[5:].lower()
    out = sys.argv[2] if len(sys.argv) > 2 else "."
    base = os.environ.get("GLITCH_URL", "").rstrip("/")
    if not base:
        sys.exit("set GLITCH_URL to the GlitchTip's address")
    org = os.environ.get("GLITCH_ORG", "luch")
    project = os.environ.get("GLITCH_PROJECT", "luch")
    token = os.environ.get("GLITCH_TOKEN") or open(os.path.expanduser("~/.glitch-token")).read().strip()
    # The event id is the report's id: search the problem reports' issues for it.
    issues = get(f"{base}/api/0/projects/{org}/{project}/issues/?query=Problem%20report", token)
    for issue in issues:
        events = get(f"{base}/api/0/issues/{issue['id']}/events/", token)
        for e in events:
            if not e.get("eventID", "").startswith(number):
                continue
            full = get(f"{base}/api/0/projects/{org}/{project}/events/{e['eventID']}/", token)
            extra = full.get("context") or {}
            listed = extra.get("attachments") or []
            if not listed:
                print(f"{sys.argv[1]}: no files in this report")
                return
            os.makedirs(out, exist_ok=True)
            for a in listed:
                data = base64.b64decode(extra[a["key"]])
                path = os.path.join(out, f"{sys.argv[1].upper()}-{os.path.basename(a['name'])}")
                with open(path, "wb") as f:
                    f.write(data)
                print(f"{path}: {a.get('title', '')}, {a.get('mime', '')}, {len(data)} bytes")
            return
    sys.exit(f"{sys.argv[1]}: not found")


if __name__ == "__main__":
    main()
