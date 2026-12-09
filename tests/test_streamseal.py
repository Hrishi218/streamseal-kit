import copy
import hashlib
import io
import json
from pathlib import Path
import secrets
import struct
import sys
import tempfile
import tracemalloc
import unittest

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import streamseal as seal


class SyntheticStream:
    """Generate repeat bytes without allocating a whole fixture."""
    def __init__(self, count, short=None):
        self.remaining, self.short, self.largest_read = count, short, 0

    def read(self, count):
        if count < 0:
            raise AssertionError("Unbounded read")
        self.largest_read = max(self.largest_read, count)
        count = min(count, self.remaining, self.short or count)
        self.remaining -= count
        return b"x" * count


class Discard:
    def write(self, data):
        return len(data)


class StreamSealTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="streamseal-test-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.directory = self.root / "sealed"
        self.key = AESGCM.generate_key(bit_length=256)
        self.data = secrets.token_bytes(5201)
        self.manifest = seal.encrypt(io.BytesIO(self.data), self.directory, self.key,
                                     "synthetic-☃", record_bytes=1024, records_per_chunk=2)

    def restore(self, manifest=None, key=None):
        output = io.BytesIO()
        seal.decrypt(self.manifest if manifest is None else manifest, self.directory,
                     self.key if key is None else key, output)
        return output.getvalue()

    def rejects(self, mutate, exception=ValueError):
        manifest = copy.deepcopy(self.manifest)
        mutate(manifest)
        with self.assertRaises(exception):
            self.restore(manifest)

    def corrupt(self, position, refresh_hash=False):
        chunk = self.manifest["chunks"][0]
        path = self.directory / chunk["name"]
        data = bytearray(path.read_bytes())
        data[position] ^= 1
        path.write_bytes(data)
        if refresh_hash:
            record = chunk["records"][0]
            record["cipherSha256"] = seal.sha(data[:record["cipherSize"]])

    def test_round_trip_and_json(self):
        manifest = json.loads((self.directory / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(self.restore(manifest), self.data)
        self.assertEqual(manifest["files"][0]["sha256"], seal.sha(self.data))

    def test_offsets_sizes_and_hashes(self):
        self.assertEqual(len(self.manifest["chunks"]), 3)
        offset = 0
        for chunk in self.manifest["chunks"]:
            ciphertext = (self.directory / chunk["name"]).read_bytes()
            self.assertEqual(chunk["offset"], offset)
            self.assertEqual(chunk["sha256"], seal.sha(ciphertext))
            self.assertEqual(chunk["plainSha256"],
                             seal.sha(self.data[offset:offset+chunk["plainSize"]]))
            co = 0
            for record in chunk["records"]:
                self.assertEqual(record["plainOffset"], offset)
                self.assertEqual(record["cipherOffset"], co)
                self.assertEqual(record["cipherSize"], record["plainSize"] + 16)
                self.assertEqual(record["sha256"],
                                 seal.sha(self.data[offset:offset+record["plainSize"]]))
                co += record["cipherSize"]
                offset += record["plainSize"]
            self.assertEqual(co, len(ciphertext))
        self.assertEqual(offset, len(self.data))

    def test_exact_nonce_and_aad_encoding(self):
        nonce, aad = seal.context("v", 0x01020304, 0x05060708, 0x090a0b0c0d0e0f10, 0x11121314)
        self.assertEqual(nonce.hex(), "010203040000000005060708")
        self.assertEqual(aad, hashlib.sha256(b"v").digest()
                         + bytes.fromhex("0102030405060708090a0b0c0d0e0f1011121314"))
        self.assertEqual((len(nonce), len(aad)), (12, 52))

    def test_independent_aesgcm_decryption(self):
        record = self.manifest["chunks"][0]["records"][0]
        data = (self.directory / "data-000000.nsenc").read_bytes()[:record["cipherSize"]]
        aad = hashlib.sha256("synthetic-☃".encode()).digest() + struct.pack(">IIQI", 0, 0, 0, 1024)
        self.assertEqual(AESGCM(self.key).decrypt(b"\0" * 12, data, aad), self.data[:1024])

    def test_short_reads(self):
        source = SyntheticStream(5201, short=13)
        manifest = seal.encrypt(source, self.root / "short", self.key_for_new_run(), "short", 1024, 2)
        output = io.BytesIO()
        seal.decrypt(manifest, self.root / "short", self.short_key, output)
        self.assertEqual(output.getvalue(), b"x" * 5201)
        self.assertLessEqual(source.largest_read, 1024)

    def key_for_new_run(self):
        self.short_key = AESGCM.generate_key(bit_length=256)
        return self.short_key

    def test_bounded_payload_memory(self):
        source = SyntheticStream(16 * 1024 * 1024 + 17)
        key = AESGCM.generate_key(bit_length=256)
        tracemalloc.start()
        try:
            manifest = seal.encrypt(source, self.root / "large", key, "large", 65536, 256)
            seal.decrypt(manifest, self.root / "large", key, Discard())
            _, peak = tracemalloc.get_traced_memory()
        finally:
            tracemalloc.stop()
        self.assertLessEqual(source.largest_read, 65536)
        self.assertLess(peak, 4 * 1024 * 1024)
        self.assertEqual(manifest["totalPlainBytes"], 16 * 1024 * 1024 + 17)
        self.memory_result = {"syntheticBytes": manifest["totalPlainBytes"],
                              "recordBytes": 65536, "pythonPeakBytes": peak}

    def test_wrong_key(self):
        with self.assertRaises(InvalidTag):
            self.restore(key=AESGCM.generate_key(bit_length=256))

    def test_version_authentication(self):
        self.rejects(lambda m: m.update(version="changed"), InvalidTag)

    def test_aad_fields_authentication(self):
        record = self.manifest["chunks"][0]["records"][0]
        data = (self.directory / "data-000000.nsenc").read_bytes()[:record["cipherSize"]]
        for values in ((1, 0, 0, 1024), (0, 1, 0, 1024),
                       (0, 0, 1, 1024), (0, 0, 0, 1023)):
            with self.subTest(context=values), self.assertRaises(InvalidTag):
                nonce, aad = seal.context(self.manifest["version"], *values)
                AESGCM(self.key).decrypt(nonce, data, aad)

    def test_ciphertext_hash_rejection(self):
        self.corrupt(0)
        with self.assertRaisesRegex(ValueError, "Ciphertext checksum"):
            self.restore()

    def test_gcm_ciphertext_rejection_even_with_updated_hash(self):
        self.corrupt(0, refresh_hash=True)
        with self.assertRaises(InvalidTag):
            self.restore()

    def test_gcm_tag_rejection_even_with_updated_hash(self):
        self.corrupt(1039, refresh_hash=True)
        with self.assertRaises(InvalidTag):
            self.restore()

    def test_plain_record_hash(self):
        self.rejects(lambda m: m["chunks"][0]["records"][0].update(sha256="0"*64))

    def test_cipher_chunk_hash(self):
        self.rejects(lambda m: m["chunks"][0].update(sha256="0"*64))

    def test_plain_chunk_hash(self):
        self.rejects(lambda m: m["chunks"][0].update(plainSha256="0"*64))

    def test_file_hash(self):
        self.rejects(lambda m: m["files"][0].update(sha256="0"*64))

    def test_truncated_chunk(self):
        path = self.directory / "data-000000.nsenc"
        path.write_bytes(path.read_bytes()[:-1])
        with self.assertRaises(ValueError):
            self.restore()

    def test_extended_chunk(self):
        with (self.directory / "data-000000.nsenc").open("ab") as target:
            target.write(b"x")
        with self.assertRaises(ValueError):
            self.restore()

    def test_missing_chunk(self):
        (self.directory / "data-000000.nsenc").unlink()
        with self.assertRaises(ValueError):
            self.restore()

    def test_symlink_chunk(self):
        path = self.directory / "data-000000.nsenc"
        moved = self.root / "moved"
        path.rename(moved)
        path.symlink_to(moved)
        with self.assertRaises(ValueError):
            self.restore()

    def test_path_traversal(self):
        self.rejects(lambda m: m["chunks"][0].update(name="../outside.nsenc"))

    def test_plain_gap_or_overlap(self):
        for offset in (1023, 1025):
            self.rejects(lambda m: m["chunks"][0]["records"][1].update(plainOffset=offset))

    def test_cipher_gap_or_overlap(self):
        for offset in (1039, 1041):
            self.rejects(lambda m: m["chunks"][0]["records"][1].update(cipherOffset=offset))

    def test_oversized_record_before_read(self):
        self.rejects(lambda m: m["chunks"][0]["records"][0].update(plainSize=2**40))

    def test_invalid_record_count(self):
        self.rejects(lambda m: m["chunks"][0].update(records=[]))
        self.rejects(lambda m: m["chunks"][0].update(records=m["chunks"][0]["records"]*129))

    def test_invalid_chunk_map(self):
        for changes in ({"index": 1}, {"offset": 1}, {"plainSize": 1}, {"size": 1}):
            self.rejects(lambda m: m["chunks"][0].update(changes))

    def test_invalid_format(self):
        for changes in ({"schema": 2}, {"cipher": "AES-128-GCM"}, {"nonce": "other"},
                        {"aad": "other"}, {"tagBytes": 12}, {"recordBytes": seal.MAX_RECORD+1}):
            self.rejects(lambda m: m.update(changes))

    def test_invalid_integer_and_hash_fields(self):
        for value in (True, -1, 1.5, "1024"):
            self.rejects(lambda m: m["chunks"][0]["records"][0].update(plainSize=value))
        self.rejects(lambda m: m["chunks"][0]["records"][0].update(sha256="g"*64))

    def test_invalid_totals_or_file_inventory(self):
        for changes in ({"totalPlainBytes": 1}, {"totalDownloadBytes": 1}, {"files": []}):
            self.rejects(lambda m: m.update(changes))
        self.rejects(lambda m: m["files"][0].update(offset=1))

    def test_invalid_keys_and_parameters(self):
        for key in (b"", b"x"*16, b"x"*31, b"x"*33):
            with self.assertRaises(ValueError):
                self.restore(key=key)
            with self.assertRaises(ValueError):
                seal.encrypt(io.BytesIO(b"x"), self.root / "invalid", key, "v")
        for parameters in ({"record_bytes": 0}, {"records_per_chunk": 257}, {"version": ""}):
            args = dict(version="v", record_bytes=1024, records_per_chunk=2)
            args.update(parameters)
            with self.assertRaises(ValueError):
                seal.encrypt(io.BytesIO(b"x"), self.root / "invalid", self.key, **args)

    def test_empty_input_rejected(self):
        with self.assertRaisesRegex(ValueError, "Empty"):
            seal.encrypt(io.BytesIO(b""), self.root / "empty", AESGCM.generate_key(bit_length=256), "v")

    def test_existing_destination_not_overwritten(self):
        sentinel = self.directory / "sentinel.txt"
        sentinel.write_text("keep")
        with self.assertRaises(FileExistsError):
            seal.encrypt(io.BytesIO(b"x"), self.directory, AESGCM.generate_key(bit_length=256), "v")
        self.assertEqual(sentinel.read_text(), "keep")

    def test_fresh_keys_produce_different_ciphertext(self):
        other = self.root / "other"
        seal.encrypt(io.BytesIO(self.data), other, AESGCM.generate_key(bit_length=256),
                     "synthetic-☃", 1024, 2)
        self.assertNotEqual((other / "data-000000.nsenc").read_bytes(),
                            (self.directory / "data-000000.nsenc").read_bytes())


if __name__ == "__main__":
    unittest.main()
