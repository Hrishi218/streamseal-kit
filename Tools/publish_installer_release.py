#!/usr/bin/env python3
"""Publish explicit encrypted release allowlist; verify anonymous Range/downloads.

Never recursively upload directories. APKs, keys, source, logs and test files
are not eligible. This publisher is explicitly resource-only.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.client import IncompleteRead
import json
import re
from pathlib import Path
import subprocess
import time
import urllib.request
import urllib.error

ROOT = Path(__file__).resolve().parents[1]
PUBLIC = ROOT / "build/distribution-v1/public"
REPOS = ("Hrishi218/streamseal-kit", "Hrishi218/streamseal-kit-mirror")
VERSION = "v1-hrirake-20261209-e1"
TITLE = "Nine Sols Android resources — v1/hrirake"
EMPTY_NOTES = False


def gh(*args):
    return subprocess.check_output(["gh", *args], text=True)


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def expected_assets():
    manifest = json.loads((PUBLIC / "manifest-v1.json").read_text())
    result = {}
    for chunk in manifest["chunks"]:
        name = chunk["name"]
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*\.nsenc", name):
            raise RuntimeError("Only safe encrypted .nsenc chunk basenames may be published")
        if name in result or chunk["size"] <= 0 or not re.fullmatch(r"[0-9a-f]{64}", chunk["sha256"]):
            raise RuntimeError("Invalid or duplicate encrypted chunk metadata")
        path = PUBLIC / name
        if path.stat().st_size != chunk["size"] or sha(path) != chunk["sha256"]:
            raise RuntimeError("Local encrypted chunk differs from manifest: " + name)
        result[name] = (chunk["size"], chunk["sha256"])
    for name in ["manifest-v1.json", "SHA256SUMS.txt"]:
        file = PUBLIC / name
        result[name] = (file.stat().st_size, sha(file))
    return result


def publish(repo, expected):
    # GitHub's /releases/tags endpoint can return 404 for a draft whose tag
    # is not created yet. Owner-authenticated release listing includes drafts.
    releases = json.loads(gh("api", f"repos/{repo}/releases?per_page=100"))
    matches = [r for r in releases if r["tag_name"] == VERSION]
    if not matches:
        notes="" if EMPTY_NOTES else (PUBLIC/"RELEASE_NOTES.md").read_text()
        # Use the create response's ID directly; listing can lag behind a
        # successful creation and must not trigger a duplicate draft/restart.
        created=json.loads(gh("api","--method","POST",f"repos/{repo}/releases",
            "-f","tag_name="+VERSION,"-f","name="+TITLE,"-f","body="+notes,
            "-F","draft=true","-f","target_commitish=main"))
        if created.get("tag_name")!=VERSION or not created.get("draft"):
            raise RuntimeError("Unexpected draft creation response")
        matches=[created]
    if len(matches) != 1:
        raise RuntimeError("Expected exactly one release for " + repo + "/" + VERSION)
    remote = matches[0]
    if EMPTY_NOTES and (remote.get("name")!=TITLE or (remote.get("body") or "")):
        raise RuntimeError("Existing release title/body differs from the requested immutable metadata")
    present = {a["name"]: a for a in remote["assets"]}
    for name, (size, digest) in expected.items():
        old = present.get(name)
        if old and old["state"] == "uploaded" and old["size"] == size and old.get("digest") == "sha256:" + digest:
            continue
        if old and remote["draft"] and old["state"] == "starter" and old["size"] == 0:
            # An interrupted GitHub upload can leave a zero-byte reservation.
            # Only remove our exact allowlisted, unfinished draft attachment.
            gh("api", "--method", "DELETE", f"repos/{repo}/releases/assets/{old['id']}")
            old = None
        args = ["release", "upload", VERSION, "--repo", repo, str(PUBLIC / name)]
        if old:
            if name.endswith(".nsenc") or name == "manifest-v1.json":
                raise RuntimeError("Immutable release payload differs on server: " + repo + "/" + name)
            args.append("--clobber")
        print("Uploading", repo, name, flush=True)
        gh(*args)
    after = json.loads(gh("api", f"repos/{repo}/releases/{remote['id']}"))
    uploaded = {a["name"]: a for a in after["assets"]}
    # A finalizer retry may find the already verified signed APK attached.
    allowed = set(expected)
    apk_name = VERSION + ".apk"
    if apk_name in uploaded:
        apk = PUBLIC.parent / "apk/Nine-Sols-v1-hrirake.apk"
        asset = uploaded[apk_name]
        if not apk.is_file() or asset["state"] != "uploaded" or asset["size"] != apk.stat().st_size or asset.get("digest") != "sha256:" + sha(apk):
            raise RuntimeError("Unexpected APK on resource release: " + repo)
        allowed.add(apk_name)
    if set(uploaded) != allowed:
        raise RuntimeError("Missing or unexpected public release attachments: " + repo)
    for name, (size, digest) in expected.items():
        asset = uploaded[name]
        if asset["state"] != "uploaded" or asset["size"] != size or asset.get("digest") != "sha256:" + digest:
            raise RuntimeError("Server upload integrity check failed: " + repo + "/" + name)
    if after["draft"]:
        gh("release", "edit", VERSION, "--repo", repo, "--draft=false", "--latest")
        after = json.loads(gh("api", f"repos/{repo}/releases/{remote['id']}"))
        if after.get("draft"):
            raise RuntimeError("Release did not become public: " + repo)
    return f"https://github.com/{repo}/releases/tag/{VERSION}"


def publish_with_retry(repo, expected):
    for attempt in range(4):
        try:
            return publish(repo, expected)
        except subprocess.CalledProcessError:
            if attempt == 3: raise
            time.sleep(10 * (attempt + 1))
    raise RuntimeError("Publication did not complete")


def verify_full_download(address, size, digest, request_bytes=32*1024*1024, timeout=120):
    """Hash every remote byte, resuming short connections with strict HTTP Range."""
    hashed, count, requests, interruptions = hashlib.sha256(), 0, 0, 0
    while count < size:
        start, end = count, min(size-1, count+request_bytes-1)
        request = urllib.request.Request(address, headers={
            "Range": f"bytes={start}-{end}", "Accept-Encoding": "identity",
            "Cache-Control": "no-cache", "User-Agent": "NineSols-Hrirake-ReleaseValidation/1"})
        requests += 1
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                assert response.status == 206, (address,response.status)
                assert response.headers.get("Content-Range") == f"bytes {start}-{end}/{size}"
                while count <= end:
                    data = response.read(min(1024*1024,end-count+1))
                    if not data:
                        break
                    assert len(data) <= end-count+1
                    hashed.update(data); count += len(data)
                if count == end+1:
                    assert response.read(1) == b"", "Trailing bytes beyond requested range"
        except (OSError, urllib.error.URLError, IncompleteRead) as error:
            # read(n) did not return these bytes, so they have not been hashed.
            partial = getattr(error,"partial",b"")
            if partial:
                assert len(partial) <= end-count+1
                hashed.update(partial); count += len(partial)
        if count < end+1:
            interruptions += 1
            if interruptions > 8:
                raise RuntimeError("Too many interrupted anonymous downloads: " + address)
    assert count == size and hashed.hexdigest() == digest, (address,count)
    return {"full_download_verified":True,"sha256":digest,
            "fullDownloadRangeRequests":requests,"resumedConnections":interruptions}


def anonymous(repo, expected, full):
    report = {"repo": repo, "assets": [], "authenticated": False}
    for name, (size, digest) in expected.items():
        address = f"https://github.com/{repo}/releases/download/{VERSION}/{name}"
        record = {"filename": name, "url": address, "bytes": size}
        if name.endswith(".nsenc"):
            probes = [(0, 31), (min(size-32, 987654321), min(size-1, 987654352))]
            checks = []
            for start, end in probes:
                request = urllib.request.Request(address, headers={
                    "Range": f"bytes={start}-{end}", "Accept-Encoding": "identity",
                    "User-Agent": "NineSols-Hrirake-ReleaseValidation/1"})
                with urllib.request.urlopen(request, timeout=60) as response:
                    body = response.read(64)
                    content_range = response.headers.get("Content-Range")
                    assert response.status == 206, (address, response.status)
                    assert content_range == f"bytes {start}-{end}/{size}", content_range
                    assert len(body) == end-start+1
                with (PUBLIC / name).open("rb") as stream:
                    stream.seek(start)
                    assert stream.read(end-start+1) == body
                checks.append({"start": start, "end": end, "status": 206, "bytes_match": True})
            record["range_checks"] = checks
        if full and name.endswith(".nsenc"):
            record.update(verify_full_download(address,size,digest))
        elif not name.endswith(".nsenc"):
            # Hash every metadata byte, with bounded resumable reads rather
            # than abandoning the whole release on a stalled CDN connection.
            record.update(verify_full_download(address,size,digest,
                                              request_bytes=64*1024,timeout=30))
        report["assets"].append(record)
        print("Anonymous download validated:", repo, name, flush=True)
    return report


def main():
    global PUBLIC, VERSION, TITLE, EMPTY_NOTES
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--distribution", type=Path, default=PUBLIC.parent)
    parser.add_argument("--release", default=VERSION)
    parser.add_argument("--title", default=TITLE)
    parser.add_argument("--empty-notes", action="store_true",
                        help="Publish an empty release body when explicitly requested.")
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--verify", action="store_true")
    parser.add_argument("--full-download", action="store_true")
    args = parser.parse_args()
    PUBLIC, VERSION = args.distribution.resolve() / "public", args.release
    TITLE, EMPTY_NOTES = args.title, args.empty_notes
    if not TITLE.strip():
        parser.error("Release title must not be empty")
    manifest = json.loads((PUBLIC / "manifest-v1.json").read_text())
    if manifest["version"] != VERSION:
        raise RuntimeError("Manifest and requested immutable release tag differ")
    if args.publish and not EMPTY_NOTES:
        notes = (PUBLIC / "RELEASE_NOTES.md").read_text()
        for required in ("For educational and development use only",
                         "Encrypted resource data built for Unity 2022.3.62f3."):
            if required not in notes:
                raise RuntimeError("Release notes are missing required user-facing wording")
    checks = [(c["name"], c["sha256"]) for c in manifest["chunks"]]
    checks.append(("manifest-v1.json", sha(PUBLIC / "manifest-v1.json")))
    (PUBLIC / "SHA256SUMS.txt").write_text("".join(f"{digest}  {name}\n" for name, digest in checks))
    # Resource-only release by explicit user instruction. The locally signed
    # APK is deliberately absent from both the allowlist and checksums.
    expected = expected_assets()
    if args.publish:
        with ThreadPoolExecutor(max_workers=2) as pool:
            urls = list(pool.map(lambda repo: publish_with_retry(repo, expected), REPOS))
        print(json.dumps({"published_release_urls": urls}), flush=True)
    if args.verify:
        with ThreadPoolExecutor(max_workers=2) as pool:
            reports = list(pool.map(lambda repo: anonymous(repo, expected, args.full_download), REPOS))
        path = PUBLIC.parent / "anonymous-resource-validation.json"
        path.write_text(json.dumps({"all_passed": True, "repositories": reports}, indent=2) + "\n")


if __name__ == "__main__":
    main()
