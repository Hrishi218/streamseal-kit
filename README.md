# streamseal-kit

A standalone Python example of **AES-256-GCM record/chunk encryption** with
bounded payload memory, explicit byte offsets, SHA-256 manifests and integrity
tests. It creates and reverses synthetic data only.

For educational and development use only.

Application binaries and resource attachments, when present, are identified in
their release notes and are not part of the synthetic demo. The source tree
contains only the generic encryption example and its tests.

## Run

Requires Python 3.10+ and a compatible `cryptography` wheel.

```sh
python -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python streamseal.py
.venv/bin/python -m unittest discover -s tests -v
```

The demo generates 9,502,720 random synthetic bytes, encrypts them in three
records across two chunks, restores them, compares SHA-256, and removes its
temporary files. Its fresh random key exists only in process memory and is
never printed or written. Tests also use generated fixtures only.

## API and format

`encrypt(binary_source, new_directory, key, version, ...)` writes concatenated
independent ciphertext records and a JSON manifest.
`decrypt(manifest, directory, key, binary_output)` validates the layout,
authenticates each record, and verifies record, chunk and whole-stream hashes.
The default plaintext record limit is **4 MiB**, with **256 records per chunk**
(1 GiB of plaintext per full chunk). Tests use smaller limits where practical.

| Field | Exact encoding |
| --- | --- |
| Nonce (12 bytes) | `u32be(chunkIndex) || u64be(recordIndex)` |
| AAD (52 bytes) | `SHA256(UTF8(version)) || u32be(chunkIndex) || u32be(recordIndex) || u64be(plainOffset) || u32be(plainSize)` |
| Stored record | AES-256-GCM ciphertext followed by its 16-byte tag |

Indices start at zero; integers are unsigned and big-endian. There is no stored
nonce or record header. `plainOffset` is absolute in the plaintext stream;
`cipherOffset` is relative to its chunk. `cipherSize = plainSize + 16`.
The JSON manifest contains these offsets/sizes, plaintext/ciphertext record
hashes, chunk hashes and one logical file hash. Its record map can describe
byte-range retrieval, but this example performs local file I/O only.

## Safety and scope

- Generate a **fresh random 32-byte key for every encryption run**. Chunk/record
  nonces restart at zero: changing the version/AAD does **not** permit reusing
  that key with changed plaintext. The API cannot enforce cross-process policy.
- AES-GCM authenticates record bytes and AAD, not the entire JSON manifest.
  Use a separately authenticated manifest/trusted signature channel in a real
  distribution. SHA-256 alone is not a publisher signature.
- Payload memory is bounded by a few records, **not a whole chunk/file**.
  Manifest metadata uses `O(record count)` memory. This is not constant-memory
  processing of arbitrarily large, untrusted manifests.
- On any failure, discard the **entire** output, including earlier verified
  records. Use a private temporary destination and commit it only after success.
  Failed encryption may leave an incomplete new output directory; do not publish it.
- Use blocking binary file-like objects with ordinary `read`/`write` semantics.
  Empty streams are rejected. Local directories must be trusted; this is not
  a sandbox for concurrent hostile filesystem mutations.
- Python does not guarantee secure erasure of key/plaintext memory.

The implementation restores one logical stream. It does not provide transport,
downloads, multi-file routing, signature verification, resume journals, hosting,
device access or installation. The included tests exercise this Python example
only; they make no claims about other release software.
