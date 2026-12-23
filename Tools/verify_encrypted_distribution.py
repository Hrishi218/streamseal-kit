#!/usr/bin/env python3
"""Read-only, bounded-memory verification of the v1 encrypted release.

No plaintext is written. Reports contain hashes/counts, never key material.
Requires cryptography; works with ../tools/py310/bin/python (Python 3.10).
"""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import struct
import sys
import zipfile

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM


ROOT = Path(__file__).resolve().parents[1]
DEFAULT = ROOT / "build/distribution-v1"
RECORD_BYTES = 4 * 1024 ** 2
CHUNK_BYTES = 1024 ** 3
TOTAL_BYTES = 6522168236
FILE_COUNT = 661
HEX_DIGEST = re.compile(r"[0-9a-f]{64}\Z")


class VerificationError(Exception):
    pass


def require(condition, message):
    if not condition:
        raise VerificationError(message)


def digest_bytes(data):
    return hashlib.sha256(data).hexdigest()


def digest_file(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        while True:
            data = source.read(RECORD_BYTES)
            if not data:
                break
            result.update(data)
    return result.hexdigest()


def check_digest(value):
    require(isinstance(value, str) and HEX_DIGEST.fullmatch(value),
            "Invalid SHA-256 encoding")


def check_integer(value, minimum=0):
    require(type(value) is int and value >= minimum, "Invalid integer field")


def check_path(value, basename=False):
    require(isinstance(value, str) and value and "\\" not in value,
            "Invalid public artifact path")
    path = PurePosixPath(value)
    require(not path.is_absolute() and ".." not in path.parts and
            path.as_posix() == value and (not basename or len(path.parts) == 1),
            "Unsafe public artifact path")


def validate_layout(manifest):
    """Reject gaps/overlaps and unbounded records before reading ciphertext."""
    require(manifest["schema"] == 1 and manifest["cipher"] == "AES-256-GCM",
            "Unsupported schema/cipher")
    require(manifest["recordBytes"] == RECORD_BYTES and manifest["tagBytes"] == 16,
            "Unsupported record/tag size")
    require(manifest["nonce"] == "u32be(chunkIndex)||u64be(recordIndex)" and
            manifest["aad"] == "sha256(version)||u32be(chunkIndex)||u32be(recordIndex)||u64be(plainOffset)||u32be(plainSize)",
            "Unsupported nonce/AAD format")
    require(isinstance(manifest["version"], str) and manifest["version"],
            "Missing release version")
    require(manifest["totalPlainBytes"] == TOTAL_BYTES, "Wrong mandatory plaintext total")
    files, chunks = manifest["files"], manifest["chunks"]
    require(len(files) == FILE_COUNT, "Expected exactly 661 original files")
    require(Counter(f["storage"] for f in files) == {"obb": 1, "audio": 660},
            "Expected one OBB plus 660 audio files")
    require(files[0]["storage"] == "obb", "OBB must be the first original file")
    require(files[0]["path"] == "main." + str(manifest.get("versionCode",1)) + "." + manifest["package"] + ".obb",
            "OBB package/version name mismatch")
    offset, names = 0, set()
    for index, entry in enumerate(files):
        check_path(entry["path"])
        check_integer(entry["size"])
        check_integer(entry["offset"])
        require(entry["id"] == index and entry["offset"] == offset,
                "File IDs/offsets are not contiguous")
        identity = (entry["storage"], entry["path"])
        require(identity not in names, "Duplicate original file path")
        names.add(identity)
        check_digest(entry["sha256"])
        offset += entry["size"]
    require(offset == TOTAL_BYTES, "Original file sizes do not sum to mandatory total")
    require(len(chunks) == 7, "Expected exactly seven encrypted chunks")
    plain_offset, download_size = 0, 0
    for index, chunk in enumerate(chunks):
        check_path(chunk["name"], basename=True)
        require(chunk["name"] == f"ninesols-data-{index + 1:03d}-of-007.nsenc",
                "Unexpected chunk name")
        require(chunk["index"] == index and chunk["offset"] == plain_offset,
                "Chunk IDs/offsets are not contiguous")
        require(chunk["plainSize"] == min(CHUNK_BYTES, TOTAL_BYTES - plain_offset),
                "Unexpected chunk plaintext size")
        check_digest(chunk["sha256"])
        check_digest(chunk["plainSha256"])
        consumed, cipher_offset = 0, 0
        records = chunk["records"]
        require(len(records) == (chunk["plainSize"] + RECORD_BYTES - 1) // RECORD_BYTES,
                "Unexpected record count")
        for record in records:
            size = min(RECORD_BYTES, chunk["plainSize"] - consumed)
            require(record["plainSize"] == size and record["plainOffset"] == plain_offset + consumed,
                    "Record plaintext layout has a gap/overlap")
            require(record["cipherOffset"] == cipher_offset and record["cipherSize"] == size + 16,
                    "Record ciphertext layout has a gap/overlap")
            check_digest(record["sha256"])
            check_digest(record["cipherSha256"])
            consumed += size
            cipher_offset += size + 16
        require(consumed == chunk["plainSize"] and cipher_offset == chunk["size"],
                "Chunk size differs from record totals")
        download_size += cipher_offset
        plain_offset += consumed
    require(plain_offset == TOTAL_BYTES and download_size == manifest["totalDownloadBytes"],
            "Chunk totals differ from manifest totals")


class FileDigester:
    """Carry partial file digests across both record and chunk boundaries."""
    def __init__(self, entries):
        self.entries = entries
        self.index = 0
        self.position = 0
        self.file_bytes = 0
        self.digest = hashlib.sha256()
        self.results = []

    def feed(self, data):
        view = memoryview(data)
        consumed = 0
        while self.index < len(self.entries):
            entry = self.entries[self.index]
            needed = entry["size"] - self.file_bytes
            take = min(needed, len(view) - consumed)
            self.digest.update(view[consumed:consumed + take])
            consumed += take
            self.position += take
            self.file_bytes += take
            if self.file_bytes == entry["size"]:
                actual = self.digest.hexdigest()
                require(actual == entry["sha256"],
                        f"Reconstructed file SHA-256 mismatch at file {self.index}")
                self.results.append({"id": entry["id"], "storage": entry["storage"],
                                     "path": entry["path"], "offset": entry["offset"],
                                     "size": entry["size"], "sha256": actual,
                                     "status": "passed"})
                self.index += 1
                self.file_bytes = 0
                self.digest = hashlib.sha256()
            elif consumed == len(view):
                break
        require(consumed == len(view), "Plaintext exceeds original file inventory")

    def finish(self):
        self.feed(b"")  # Also completes trailing zero-length files.
        require(self.index == len(self.entries) and self.position == TOTAL_BYTES,
                "Incomplete reconstructed file inventory")


def verify(args):
    raw_manifest = args.manifest.read_bytes()
    manifest = json.loads(raw_manifest)
    validate_layout(manifest)
    # Inspect only the required entries; the parent build may add APK checksums.
    sums = {}
    for line in (args.manifest.parent / "SHA256SUMS.txt").read_text().splitlines():
        if line.strip():
            digest, name = line.split(maxsplit=1)
            name = name.lstrip("*")
            require(name not in sums, "Duplicate SHA256SUMS entry")
            check_digest(digest)
            sums[name] = digest
    require(sums.get(args.manifest.name) == digest_bytes(raw_manifest),
            "Manifest differs from SHA256SUMS")
    for chunk in manifest["chunks"]:
        require(sums.get(chunk["name"]) == chunk["sha256"],
                "Chunk manifest digest differs from SHA256SUMS")

    secret = json.loads(args.key.read_text())
    binding = digest_bytes(json.dumps(manifest["files"], sort_keys=True).encode())
    require(secret["release"] == manifest["version"] and secret["binding"] == binding,
            "Private release/source binding mismatch")
    try:
        key = bytes.fromhex(secret["key"])
    except (ValueError, TypeError):
        raise VerificationError("Invalid private key encoding") from None
    require(len(key) == 32, "Private key must be AES-256")
    cipher = AESGCM(key)
    del key, secret
    version_hash = hashlib.sha256(manifest["version"].encode()).digest()
    files = FileDigester(manifest["files"])
    chunk_results, record_results = [], []
    record_boundaries, chunk_boundaries = [], []
    for chunk in manifest["chunks"]:
        index = chunk["index"]
        path = args.manifest.parent / chunk["name"]
        require(path.stat().st_size == chunk["size"], f"Ciphertext size mismatch at chunk {index}")
        encrypted_hash, plain_hash = hashlib.sha256(), hashlib.sha256()
        with path.open("rb") as source:
            for record_index, record in enumerate(chunk["records"]):
                context = f"chunk {index}, record {record_index}"
                require(source.tell() == record["cipherOffset"], "Unexpected ciphertext position")
                encrypted = source.read(record["cipherSize"])
                actual_cipher = digest_bytes(encrypted)
                require(len(encrypted) == record["cipherSize"] and actual_cipher == record["cipherSha256"],
                        "Ciphertext SHA-256/size mismatch at " + context)
                encrypted_hash.update(encrypted)
                nonce = struct.pack(">IQ", index, record_index)
                aad = version_hash + struct.pack(">IIQI", index, record_index,
                                                record["plainOffset"], record["plainSize"])
                try:
                    plain = cipher.decrypt(nonce, encrypted, aad)
                except InvalidTag:
                    raise VerificationError("AES-GCM authentication failed at " + context) from None
                actual_plain = digest_bytes(plain)
                require(len(plain) == record["plainSize"] and actual_plain == record["sha256"],
                        "Plaintext SHA-256/size mismatch at " + context)
                require(files.position == record["plainOffset"], "Unexpected plaintext position")
                plain_hash.update(plain)
                files.feed(plain)
                record_results.append({"chunk": index, "record": record_index,
                                       "cipherSha256": actual_cipher, "sha256": actual_plain,
                                       "authentication": "passed"})
                record_boundaries.append(files.position)
                del plain, encrypted
            require(source.read(1) == b"", f"Trailing ciphertext at chunk {index}")
        require(encrypted_hash.hexdigest() == chunk["sha256"], f"Cipher chunk SHA-256 mismatch at {index}")
        require(plain_hash.hexdigest() == chunk["plainSha256"], f"Plain chunk SHA-256 mismatch at {index}")
        chunk_results.append({"index": index, "name": chunk["name"], "size": chunk["size"],
                              "plainSize": chunk["plainSize"], "records": len(chunk["records"]),
                              "sha256": encrypted_hash.hexdigest(),
                              "plainSha256": plain_hash.hexdigest(), "status": "passed"})
        chunk_boundaries.append(files.position)
    files.finish()

    # Independently read/hash originals when the builder's source map is present.
    source_binding = args.source_binding
    original_count = 0
    obb = args.original_obb
    if source_binding.is_file():
        originals = json.loads(source_binding.read_text())["files"]
        require(len(originals) == FILE_COUNT, "Original source map has wrong file count")
        for entry, result, original in zip(manifest["files"], files.results, originals):
            source = Path(original)
            require(source.stat().st_size == entry["size"], f"Original file size mismatch at file {entry['id']}")
            actual = digest_file(source)
            require(actual == result["sha256"], f"Original file SHA-256 mismatch at file {entry['id']}")
            result["originalSha256"] = actual
            original_count += 1
        if obb is None:
            obb = Path(originals[0])
    require(obb is not None, "Supply --original-obb or an available --source-binding for GUID verification")
    obb_entry = manifest["files"][0]
    require(obb.stat().st_size == obb_entry["size"], "Original OBB size mismatch")
    if not original_count or obb != Path(originals[0]):
        require(digest_file(obb) == obb_entry["sha256"], "Original OBB SHA-256 mismatch")
    with zipfile.ZipFile(obb, "r") as archive:
        info = archive.getinfo("unity_obb_guid")
        require(info.file_size <= 128, "Unexpected Unity OBB GUID entry size")
        guid = archive.read(info).decode("ascii").strip()
    require(guid == manifest["unityGuid"], "Original OBB Unity GUID mismatch")

    def spanning(boundaries):
        return [f["id"] for f in manifest["files"] if
                any(f["offset"] < b < f["offset"] + f["size"] for b in boundaries)]

    return {"status": "passed", "schema": 1, "version": manifest["version"],
            "manifestSha256": digest_bytes(raw_manifest), "sourceBindingSha256": binding,
            "inventory": {"files": len(files.results), "obb": 1, "audio": 660,
                          "zeroLengthFiles": sum(f["size"] == 0 for f in manifest["files"]),
                          "plainBytes": files.position,
                          "cipherBytes": sum(c["size"] for c in chunk_results),
                          "chunks": len(chunk_results), "records": len(record_results),
                          "originalFilesIndependentlyHashed": original_count},
            "unityGuid": {"value": guid, "originalObbMatched": True},
            "checks": {"manifestAndChunksMatchSHA256SUMS": True,
                       "privateReleaseAndFileBinding": True, "contiguousLayouts": True,
                       "recordCipherAndPlainSHA256": True, "allGcmTagsAuthenticated": True,
                       "chunkCipherAndPlainSHA256": True, "completeFileSHA256": True,
                       "noPlaintextWritten": True},
            "streaming": {"maxPlainRecordBytes": RECORD_BYTES,
                          "maxCipherRecordBytes": RECORD_BYTES + 16,
                          "filesSpanningRecords": spanning(record_boundaries),
                          "filesSpanningChunks": spanning(chunk_boundaries)},
            "chunks": chunk_results, "records": record_results, "files": files.results}


def main():
    global TOTAL_BYTES
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-total", type=int, default=TOTAL_BYTES,
                        help="Independently expected source byte total for a new resource revision")
    parser.add_argument("--manifest", type=Path, default=DEFAULT / "public/manifest-v1.json")
    parser.add_argument("--key", type=Path, default=DEFAULT / "private/release-key.json")
    parser.add_argument("--source-binding", type=Path, default=DEFAULT / "private/source-binding.json")
    parser.add_argument("--original-obb", type=Path)
    parser.add_argument("--report", type=Path, help="Optional deterministic JSON report")
    args = parser.parse_args()
    if args.expected_total <= 0:
        parser.error("Expected total must be positive")
    TOTAL_BYTES = args.expected_total
    try:
        report = verify(args)
    except Exception as error:
        # Unexpected parser/library errors can contain input fragments: never echo them.
        reason = str(error) if isinstance(error, VerificationError) else type(error).__name__
        report = {"status": "failed", "error": reason}
    if args.report:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, sort_keys=True, indent=2) + "\n")
    if report["status"] != "passed":
        print("Verification FAILED: " + report["error"], file=sys.stderr)
        return 1
    counts = report["inventory"]
    print(f"Verified {counts['chunks']} chunks, {counts['records']} authenticated records, "
          f"{counts['files']} files, {counts['plainBytes']} plaintext bytes; "
          f"{counts['originalFilesIndependentlyHashed']} original source hashes; OBB GUID matched.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
