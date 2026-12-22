#!/usr/bin/env python3
"""Change only assets/port-links.json and re-sign with the existing Hrirake identity."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BT = Path.home() / "Android/Sdk/build-tools/36.0.0"
CERT = "efde0afb8ea01dadb20a55b54029ad01aafd9b5aa10e37ebe9928d969d6ec8a5"
ENTRY = "assets/port-links.json"


def sha(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def configuration(invite):
    if not re.fullmatch(r"https://discord\.gg/[A-Za-z0-9_-]{2,100}", invite):
        raise ValueError("Use an HTTPS discord.gg invite URL, without query parameters.")
    return (json.dumps({"version": 1, "discordInvite": invite}, indent=2) + "\n").encode()


def signature_entry(name):
    upper = name.upper()
    return upper == "META-INF/MANIFEST.MF" or upper.startswith("META-INF/") and \
        upper.endswith((".SF", ".RSA", ".DSA", ".EC"))


def rewrite(source, output, invite, telegram_chats=None, telegram_bugs=None):
    configuration(invite)
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(output, "w") as changed:
        names = original.namelist()
        if len(names) != len(set(names)) or ENTRY not in names:
            raise ValueError("Expected an nsv1.4+ APK with one existing invite asset.")
        before = json.loads(original.read(ENTRY))
        if before.get("version") != 1:
            raise ValueError("Unsupported invite asset version.")
        before["discordInvite"] = invite
        for key, value in (("telegramChats", telegram_chats), ("telegramBugReports", telegram_bugs)):
            if value is None:
                continue
            if not re.fullmatch(r"https://t\.me/[A-Za-z][A-Za-z0-9_]{4,31}", value):
                raise ValueError("Use an HTTPS t.me public group URL.")
            before[key] = value
        # Keep Telegram fields (and future compatible UI config) on a
        # Discord-only update instead of replacing the whole JSON object.
        payload = (json.dumps(before, indent=2) + "\n").encode()
        hashes = {}
        for info in original.infolist():
            if signature_entry(info.filename):
                continue
            data = payload if info.filename == ENTRY else original.read(info.filename)
            changed.writestr(info, data)
            hashes[info.filename] = hashlib.sha256(data).hexdigest()
    return hashes


def certificate(apk):
    text = subprocess.check_output([str(BT / "apksigner"), "verify", "--print-certs", str(apk)], text=True)
    if "certificate SHA-256 digest: " + CERT not in text:
        raise ValueError("APK does not use the pinned Hrirake signing identity.")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--apk", required=True, type=Path)
    p.add_argument("--expected-sha256", required=True)
    p.add_argument("--invite", required=True)
    p.add_argument("--telegram-chats")
    p.add_argument("--telegram-bugs")
    p.add_argument("--out", required=True, type=Path)
    args = p.parse_args()
    configuration(args.invite)
    if sha(args.apk) != args.expected_sha256:
        raise ValueError("Source APK changed.")
    certificate(args.apk)
    if args.out.exists() or args.out.resolve() == args.apk.resolve():
        raise ValueError("Choose a fresh output APK; the original is retained.")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="invite-patch-", dir=args.out.parent) as temp:
        folder = Path(temp)
        unsigned, aligned = folder / "unsigned.apk", folder / "aligned.apk"
        expected = rewrite(args.apk, unsigned, args.invite, args.telegram_chats, args.telegram_bugs)
        subprocess.run([str(BT / "zipalign"), "-f", "-P", "16", "4", str(unsigned), str(aligned)], check=True)
        signing = json.loads((ROOT.parent / "work/signing/hrirake/signing-private.json").read_text())
        env = dict(os.environ, HRIRAKE_STORE_PASSWORD=signing["store_password"],
                   HRIRAKE_KEY_PASSWORD=signing["key_password"])
        subprocess.run([str(BT / "apksigner"), "sign", "--ks", signing["keystore"],
                        "--ks-key-alias", signing["alias"], "--ks-pass", "env:HRIRAKE_STORE_PASSWORD",
                        "--key-pass", "env:HRIRAKE_KEY_PASSWORD", "--out", str(args.out), str(aligned)],
                       env=env, check=True)
    certificate(args.out)
    subprocess.run([str(BT / "zipalign"), "-c", "-P", "16", "4", str(args.out)], check=True)
    with zipfile.ZipFile(args.out) as apk:
        actual = {n for n in apk.namelist() if not signature_entry(n)}
        if actual != set(expected):
            raise ValueError("Unexpected APK entry change.")
        for name, digest in expected.items():
            if hashlib.sha256(apk.read(name)).hexdigest() != digest:
                raise ValueError("Unexpected APK payload change: " + name)
    report = {"apk": str(args.out.resolve()), "sha256": sha(args.out), "sourceSha256": args.expected_sha256,
              "certificateSha256": CERT, "discordInvite": args.invite, "changedPayloadEntries": [ENTRY],
              "unityResourcesUnchanged": True, "versionAndPackageUnchanged": True, "installed": False}
    args.out.with_suffix(".invite-patch.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
