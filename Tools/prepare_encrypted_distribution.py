#!/usr/bin/env python3
"""Build authenticated ~1 GiB release chunks; never publish raw OBB/audio/keys.

Each chunk is independent AES-256-GCM records (4 MiB plaintext each), permitting
exact HTTP byte resume and authenticated low-storage direct-offset installation.
The per-release key lives only in ignored build/private output and the APK.
"""
import hashlib
import argparse
import json
from pathlib import Path
import secrets
import struct

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "build/distribution-v1"
PUBLIC = OUT / "public"
PRIVATE = OUT / "private"
RELEASE = "v1-hrirake-20261209-e1"
PRIMARY = "Hrishi218/streamseal-kit"
FALLBACK = "Hrishi218/streamseal-kit-mirror"
CHUNK = 1024 ** 3
RECORD = 4 * 1024 ** 2


def dump(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def main():
    global OUT, PUBLIC, PRIVATE, RELEASE
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", type=Path, default=ROOT / "build/tablet-v1-hrirake-20261209")
    parser.add_argument("--out", type=Path, default=OUT)
    parser.add_argument("--release", default=RELEASE)
    parser.add_argument("--version-code",type=int,default=1)
    args = parser.parse_args()
    if args.version_code<1 or args.version_code>2100000000:parser.error("Invalid version code")
    build = args.build.resolve()
    OUT = args.out.resolve()
    PUBLIC, PRIVATE, RELEASE = OUT / "public", OUT / "private", args.release
    if not RELEASE or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._" for c in RELEASE):
        parser.error("Expected a safe immutable release tag")
    ready = json.loads((build / "NineSols-v1-hrirake.ready.json").read_text())
    receipt = json.loads((build / "NineSols-v1-hrirake.install-receipt.json").read_text())
    audio = Path(receipt["android_audio_source"])
    sources = [(Path(ready["obb"]), "obb", "main."+str(args.version_code)+"." + receipt["package"] + ".obb", ready["obb_sha256"])]
    for name, digest in sorted(receipt["android_audio_hashes"].items()):
        sources.append((audio / name, "audio", name, digest))
    files, offset = [], 0
    for index, (source, storage, name, digest) in enumerate(sources):
        size = source.stat().st_size
        files.append({"id": index, "storage": storage, "path": name, "size": size,
                      "sha256": digest, "offset": offset})
        offset += size
    binding = hashlib.sha256(json.dumps(files, sort_keys=True).encode()).hexdigest()
    PUBLIC.mkdir(parents=True, exist_ok=True)
    PRIVATE.mkdir(parents=True, exist_ok=True)
    keypath = PRIVATE / "release-key.json"
    if keypath.exists():
        secret = json.loads(keypath.read_text())
        if secret["binding"] != binding or secret["release"] != RELEASE:
            raise SystemExit("NEVER reuse this key/nonce namespace with changed source content.")
        key = bytes.fromhex(secret["key"])
    else:
        key = secrets.token_bytes(32)
        dump(keypath, {"key": key.hex(), "release": RELEASE, "binding": binding})
        keypath.chmod(0o600)
    cipher = AESGCM(key)
    release_hash = hashlib.sha256(RELEASE.encode()).digest()
    file_index, file_read, source = 0, 0, None
    file_hash = hashlib.sha256()

    def read_plain(count):
        nonlocal file_index, file_read, source, file_hash
        result = bytearray()
        while len(result) < count and file_index < len(sources):
            if source is None:
                source = sources[file_index][0].open("rb")
            data = source.read(min(count - len(result), files[file_index]["size"] - file_read))
            if data:
                result.extend(data)
                file_hash.update(data)
                file_read += len(data)
            if file_read == files[file_index]["size"]:
                if file_hash.hexdigest() != files[file_index]["sha256"]:
                    raise RuntimeError("Original source checksum mismatch: " + files[file_index]["path"])
                source.close()
                source = None
                file_index += 1
                file_read, file_hash = 0, hashlib.sha256()
            elif not data:
                raise RuntimeError("Truncated original source")
        return bytes(result)

    chunks, position = [], 0
    total_chunks = (offset + CHUNK - 1) // CHUNK
    while position < offset:
        index = len(chunks)
        length = min(CHUNK, offset - position)
        name = f"ninesols-data-{index + 1:03d}-of-{total_chunks:03d}.nsenc"
        path = PUBLIC / name
        temporary = path.with_suffix(".partial")
        records, plain_hash, encrypted_hash, cipher_offset = [], hashlib.sha256(), hashlib.sha256(), 0
        with temporary.open("wb") as target:
            consumed = 0
            while consumed < length:
                plain = read_plain(min(RECORD, length - consumed))
                if not plain:
                    raise RuntimeError("Missing plaintext")
                record = len(records)
                nonce = struct.pack(">IQ", index, record)
                aad = release_hash + struct.pack(">IIQI", index, record, position + consumed, len(plain))
                encrypted = cipher.encrypt(nonce, plain, aad)
                target.write(encrypted)
                plain_hash.update(plain)
                encrypted_hash.update(encrypted)
                records.append({"plainOffset": position + consumed, "plainSize": len(plain),
                                "cipherOffset": cipher_offset, "cipherSize": len(encrypted),
                                "sha256": hashlib.sha256(plain).hexdigest(),
                                "cipherSha256": hashlib.sha256(encrypted).hexdigest()})
                consumed += len(plain)
                cipher_offset += len(encrypted)
        if path.exists():
            with path.open("rb") as existing:
                if hashlib.file_digest(existing, "sha256").hexdigest() != encrypted_hash.hexdigest():
                    raise RuntimeError("Refusing to overwrite a different published chunk: " + name)
            temporary.unlink()
        else:
            temporary.rename(path)
        chunks.append({"index": index, "name": name, "offset": position, "plainSize": length,
                       "size": cipher_offset, "sha256": encrypted_hash.hexdigest(),
                       "plainSha256": plain_hash.hexdigest(), "records": records,
                       "primary": f"https://github.com/{PRIMARY}/releases/download/{RELEASE}/{name}",
                       "fallback": f"https://github.com/{FALLBACK}/releases/download/{RELEASE}/{name}"})
        position += length
        print("Encrypted and source-verified:", name, cipher_offset, flush=True)
    manifest = {"schema": 1, "version": RELEASE, "displayVersion": "v1/hrirake",
                "package": receipt["package"], "versionCode": args.version_code, "unityGuid": receipt["obb_guid"],
                "totalPlainBytes": offset, "totalDownloadBytes": sum(c["size"] for c in chunks),
                "cipher": "AES-256-GCM", "recordBytes": RECORD, "tagBytes": 16,
                "nonce": "u32be(chunkIndex)||u64be(recordIndex)",
                "aad": "sha256(version)||u32be(chunkIndex)||u32be(recordIndex)||u64be(plainOffset)||u32be(plainSize)",
                "files": files, "chunks": chunks,
                "knownOriginalArtGaps": 9}
    if RELEASE == "nsv1.4.1":
        obb_files = [f for f in files if f["storage"] == "obb"]
        required = [c["index"] for c in chunks if any(
            c["offset"] < f["offset"] + f["size"] and f["offset"] < c["offset"] + c["plainSize"]
            for f in obb_files)]
        assert 0 in required and 1 in required, "Hotfix must include the first two chunks"
        manifest["updatePolicy"] = {"fromVersion": "nsv1.4", "requiredChunks": required,
            "reason": "Replace rebuilt Unity OBB; preserve verified unchanged audio and saves"}
    dump(PUBLIC / "manifest-v1.json", manifest)
    dump(OUT / "private/source-binding.json", {"sourceApk": ready["apk"], "sourceApkSha256": ready["apk_sha256"],
                                              "files": [str(s[0]) for s in sources]})
    checks = [f"{c['sha256']}  {c['name']}" for c in chunks]
    checks.append(hashlib.sha256((PUBLIC / "manifest-v1.json").read_bytes()).hexdigest() + "  manifest-v1.json")
    (PUBLIC / "SHA256SUMS.txt").write_text("\n".join(checks) + "\n")
    (PUBLIC / "RELEASE_NOTES.md").write_text(
        "# Nine Sols Android resources — v1/hrirake\n\n"
        "For educational and development use only.\n\n"
        "Encrypted resource data built for Unity 2022.3.62f3.\n\nFor the "
        "unofficial Nine Sols Android port. Original game copyrights remain "
        "with Red Candle Games.\n\n"
        "Resource-only release: encrypted data parts, versioned manifest and "
        "SHA-256 checksums. **No APK is included.**\n\n"
        "The compatible application manages download, verification and "
        "installation. Do not rename or manually concatenate the attachments. "
        "The mirror contains identical resource files.\n")
    print("Prepared", len(chunks), "encrypted chunks;", len(files), "original files;", offset, "bytes.", flush=True)


if __name__ == "__main__":
    main()
