"""Bounded-record AES-256-GCM example; demo inputs are generated, never game data."""
import hashlib
import json
from pathlib import Path
import secrets
import struct
import tempfile

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAX_RECORD = 4 * 1024 * 1024
NONCE = "u32be(chunkIndex)||u64be(recordIndex)"
AAD = "sha256(version)||u32be(chunkIndex)||u32be(recordIndex)||u64be(plainOffset)||u32be(plainSize)"


def require(ok, message="Invalid manifest or data"):
    if not ok:
        raise ValueError(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def context(version, chunk, record, offset, size):
    """Construct the big-endian 12-byte nonce and 52-byte AAD."""
    return (struct.pack(">IQ", chunk, record),
            hashlib.sha256(version.encode("utf-8")).digest()
            + struct.pack(">IIQI", chunk, record, offset, size))


def read_record(source, limit):
    """Fill one record even when a blocking binary stream returns short reads."""
    data = bytearray()
    while len(data) < limit:
        block = source.read(limit - len(data))
        if not block:
            break
        data.extend(block)
    return bytes(data)


def encrypt(source, directory, key, version, record_bytes=MAX_RECORD, records_per_chunk=256):
    """Create a new directory, returning metadata (caller must authenticate it).

    A fresh 32-byte key is REQUIRED for every new encryption run. The API cannot
    detect reuse across processes. The demo never saves or prints its random key.
    """
    require(len(key) == 32, "AES-256 requires a 32-byte key")
    require(isinstance(version, str) and version, "Version must be nonempty UTF-8 text")
    require(type(record_bytes) is int and 1 <= record_bytes <= MAX_RECORD)
    require(type(records_per_chunk) is int and 1 <= records_per_chunk <= 256)
    directory = Path(directory)
    directory.mkdir(exist_ok=False)
    cipher, chunks, position, whole = AESGCM(key), [], 0, hashlib.sha256()
    plain = read_record(source, record_bytes)
    require(plain, "Empty streams are not supported")
    while plain:
        index, offset = len(chunks), position
        require(index < 2**32, "Chunk index exceeds nonce namespace")
        name = f"data-{index:06d}.nsenc"
        records, co = [], 0
        ph, ch = hashlib.sha256(), hashlib.sha256()
        with (directory / name).open("xb") as target:
            for record in range(records_per_chunk):
                nonce, aad = context(version, index, record, position, len(plain))
                encrypted = cipher.encrypt(nonce, plain, aad)
                target.write(encrypted)
                records.append(dict(plainOffset=position, plainSize=len(plain),
                                    cipherOffset=co, cipherSize=len(encrypted),
                                    sha256=sha(plain), cipherSha256=sha(encrypted)))
                whole.update(plain)
                ph.update(plain)
                ch.update(encrypted)
                position += len(plain)
                co += len(encrypted)
                plain = read_record(source, record_bytes)
                if not plain:
                    break
        chunks.append(dict(index=index, name=name, offset=offset, plainSize=position-offset,
                           size=co, sha256=ch.hexdigest(), plainSha256=ph.hexdigest(),
                           records=records))
    manifest = dict(schema=1, version=version, cipher="AES-256-GCM", tagBytes=16,
                    recordBytes=record_bytes, nonce=NONCE, aad=AAD, chunks=chunks,
                    totalPlainBytes=position, totalDownloadBytes=sum(c["size"] for c in chunks),
                    files=[dict(id=0, path="payload.bin", offset=0, size=position,
                                sha256=whole.hexdigest())])
    (directory / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def validate(manifest):
    """Validate bounded sizes and contiguous byte maps before opening chunks."""
    def integer(value, low=0, high=2**64-1):
        require(type(value) is int and low <= value <= high)

    def digest(value):
        require(isinstance(value, str) and len(value) == 64
                and all(c in "0123456789abcdef" for c in value))

    require(manifest["schema"] == 1 and manifest["cipher"] == "AES-256-GCM")
    require(manifest["nonce"] == NONCE and manifest["aad"] == AAD and manifest["tagBytes"] == 16)
    require(isinstance(manifest["version"], str) and manifest["version"])
    integer(manifest["recordBytes"], 1, MAX_RECORD)
    integer(manifest["totalPlainBytes"], 1)
    integer(manifest["totalDownloadBytes"], 1)
    chunks = manifest["chunks"]
    require(isinstance(chunks, list) and 0 < len(chunks) < 2**32)
    position, download = 0, 0
    for index, chunk in enumerate(chunks):
        require(type(chunk["index"]) is int and chunk["index"] == index)
        require(chunk["name"] == f"data-{index:06d}.nsenc", "Unsafe or unexpected chunk name")
        integer(chunk["offset"])
        require(chunk["offset"] == position)
        start, co = position, 0
        require(isinstance(chunk["records"], list) and 1 <= len(chunk["records"]) <= 256)
        for record in chunk["records"]:
            n = record["plainSize"]
            integer(n, 1, manifest["recordBytes"])
            for field in ("plainOffset", "cipherOffset", "cipherSize"):
                integer(record[field])
            require(record["plainOffset"] == position and record["cipherOffset"] == co
                    and record["cipherSize"] == n + 16)
            digest(record["sha256"])
            digest(record["cipherSha256"])
            position += n
            co += n + 16
        integer(chunk["plainSize"], 1)
        integer(chunk["size"], 1)
        require(chunk["plainSize"] == position-start and chunk["size"] == co)
        digest(chunk["sha256"])
        digest(chunk["plainSha256"])
        download += co
    require(position == manifest["totalPlainBytes"] and download == manifest["totalDownloadBytes"])
    files = manifest["files"]
    require(isinstance(files, list) and len(files) == 1)
    entry = files[0]
    require(type(entry["id"]) is int and entry["id"] == 0 and entry["path"] == "payload.bin")
    integer(entry["offset"])
    integer(entry["size"], 1)
    require(entry["offset"] == 0 and entry["size"] == position)
    digest(entry["sha256"])


def decrypt(manifest, directory, key, output):
    """Write authenticated records; discard ALL output if any later check fails.

    Manifest signatures, transport, resume journals and atomic installation are
    intentionally outside this example. Output is a single concatenated stream.
    """
    require(len(key) == 32, "AES-256 requires a 32-byte key")
    validate(manifest)
    cipher, whole = AESGCM(key), hashlib.sha256()
    for chunk in manifest["chunks"]:
        path = Path(directory) / chunk["name"]
        require(path.is_file() and not path.is_symlink(), "Expected a regular local chunk")
        require(path.stat().st_size == chunk["size"], "Truncated or extended chunk")
        ph, ch = hashlib.sha256(), hashlib.sha256()
        with path.open("rb") as source:
            for index, record in enumerate(chunk["records"]):
                encrypted = source.read(record["cipherSize"])
                require(len(encrypted) == record["cipherSize"]
                        and sha(encrypted) == record["cipherSha256"], "Ciphertext checksum mismatch")
                nonce, aad = context(manifest["version"], chunk["index"], index,
                                     record["plainOffset"], record["plainSize"])
                plain = cipher.decrypt(nonce, encrypted, aad)
                require(len(plain) == record["plainSize"] and sha(plain) == record["sha256"],
                        "Plaintext checksum mismatch")
                output.write(plain)
                whole.update(plain)
                ph.update(plain)
                ch.update(encrypted)
            require(not source.read(1), "Trailing ciphertext")
        require(ch.hexdigest() == chunk["sha256"], "Chunk ciphertext checksum mismatch")
        require(ph.hexdigest() == chunk["plainSha256"], "Chunk plaintext checksum mismatch")
    require(whole.hexdigest() == manifest["files"][0]["sha256"], "File checksum mismatch")
    return whole.hexdigest()


def demo():
    """Synthetic round trip, including real 4 MiB record boundaries; no saved key."""
    with tempfile.TemporaryDirectory(prefix="streamseal-demo-") as temporary:
        root = Path(temporary)
        expected = hashlib.sha256()
        with (root / "synthetic.bin").open("w+b") as source:
            for _ in range(145):
                data = secrets.token_bytes(65536)
                expected.update(data)
                source.write(data)
            source.seek(0)
            key = AESGCM.generate_key(bit_length=256)
            manifest = encrypt(source, root / "sealed", key, "synthetic-demo-v1",
                               records_per_chunk=2)
        with (root / "restored.bin").open("wb") as output:
            actual = decrypt(manifest, root / "sealed", key, output)
        require(actual == expected.hexdigest(), "Demo round trip failed")
        print(json.dumps(dict(synthetic=True, bytes=manifest["totalPlainBytes"],
                              chunks=len(manifest["chunks"]), sha256=actual, status="passed")))


if __name__ == "__main__":
    demo()
