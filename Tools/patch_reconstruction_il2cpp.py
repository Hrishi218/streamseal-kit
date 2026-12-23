#!/usr/bin/env python3
"""Hash-gated native patches for this reconstruction, not the reference port."""
import hashlib
import json
from pathlib import Path
import struct
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
REGISTRY = ROOT / "NativeInstaller/patches/il2cpp-patches.json"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def virtual_offset(data, address):
    if data[:4] != b"\x7fELF" or data[5] != 1:
        raise ValueError("Expected little-endian ELF")
    bits = data[4]
    if bits == 2:
        table = struct.unpack_from("<Q", data, 32)[0]
        size, count = struct.unpack_from("<HH", data, 54)
    elif bits == 1:
        table = struct.unpack_from("<I", data, 28)[0]
        size, count = struct.unpack_from("<HH", data, 42)
    else:
        raise ValueError("Unsupported ELF class")
    for i in range(count):
        start = table + i * size
        kind = struct.unpack_from("<I", data, start)[0]
        if bits == 2:
            offset, virtual, _, length = struct.unpack_from("<QQQQ", data, start + 8)
        else:
            offset, virtual, _, length = struct.unpack_from("<IIII", data, start + 4)
        if kind == 1 and virtual <= address < virtual + length:
            return offset + address - virtual
    raise ValueError("Patch address is not in a file-backed ELF load segment")


def apply(data, abi):
    registry = json.loads(REGISTRY.read_text())
    spec = registry["architectures"][abi]
    before = sha(data)
    if before != spec["original_sha256"]:
        raise ValueError("Refusing native patch: original library hash differs for " + abi)
    if data[4] != (2 if spec["elf_class"] == 64 else 1):
        raise ValueError("Wrong ELF class for " + abi)
    if struct.unpack_from("<H", data, 18)[0] != spec["machine"]:
        raise ValueError("Wrong ELF machine for " + abi)
    address, expected_offset = int(spec["virtual_address"], 0), int(spec["file_offset"], 0)
    offset = virtual_offset(data, address)
    if offset != expected_offset:
        raise ValueError("ELF virtual/file offset does not match registry")
    prefix, replacement = bytes.fromhex(spec["expect_prefix"]), bytes.fromhex(spec["replacement"])
    if data[offset:offset + len(prefix)] != prefix:
        raise ValueError("Expected method prologue differs for " + abi)
    if len(replacement) != 4 or len(replacement) > spec["method_bytes"]:
        raise ValueError("Invalid return-instruction patch")
    modified = bytearray(data)
    modified[offset:offset + len(replacement)] = replacement
    result = bytes(modified)
    if sha(result) != spec["patched_sha256"]:
        raise ValueError("Patched library hash differs from registry")
    return result, {"method": registry["method"], "symbol": registry["native_symbol"],
                    "abi": abi, "virtual_address": spec["virtual_address"],
                    "file_offset": spec["file_offset"], "replacement": spec["replacement"],
                    "assembly": spec["assembly"], "before_sha256": before,
                    "after_sha256": sha(result), "registry_sha256": sha(REGISTRY.read_bytes())}


def verify_source_built(data, abi, symbol_root):
    """A rebuilt empty Update needs no patch; verify matching native symbols/code."""
    registry = json.loads(REGISTRY.read_text())
    spec = registry["architectures"][abi]
    symbols = Path(symbol_root) / abi / "libil2cpp.sym.so"
    if not symbols.is_file():
        raise ValueError("Matching retained native symbols required: " + str(symbols))
    source = (ROOT / "Assets/Scripts/Assembly-CSharp/A0_S6_IntroVideo.cs").read_text()
    body = re.search(r"private void Update\(\)\s*\{([^{}]*)\}", source)
    if body is None or re.sub(r"//[^\n]*", "", body[1]).strip():
        raise ValueError("Source intro Update is not empty")
    with tempfile.TemporaryDirectory(prefix="intro-native-verify-") as folder:
        library = Path(folder) / "libil2cpp.so"
        library.write_bytes(data)
        def build_id(path):
            notes = subprocess.check_output(["readelf", "-n", str(path)], text=True)
            match = re.search(r"Build ID: ([0-9a-f]+)", notes)
            if match is None:
                raise ValueError("Missing native build ID")
            return match[1]
        identity = build_id(library)
        if identity != build_id(symbols):
            raise ValueError("Native symbol/library build IDs differ")
    entries = subprocess.check_output(["nm", "-S", "--defined-only", str(symbols)], text=True)
    matches = [line.split() for line in entries.splitlines()
               if line.split() and line.split()[-1] == registry["native_symbol"]]
    if len(matches) != 1:
        raise ValueError("Expected exactly one native intro Update symbol")
    address, size = int(matches[0][0], 16), int(matches[0][1], 16)
    if struct.unpack_from("<H", data, 18)[0] != spec["machine"]:
        raise ValueError("Unexpected native machine")
    if data[4] != (2 if spec["elf_class"] == 64 else 1):
        raise ValueError("Unexpected native ELF class")
    # This player uses ARM mode on ARMv7, not Thumb. Reject other encodings.
    if address & 3 or size != 4:
        raise ValueError("Rebuilt intro Update is not exactly one ARM return instruction")
    offset = virtual_offset(data, address)
    if data[offset:offset + 4] != bytes.fromhex(spec["replacement"]):
        raise ValueError("Rebuilt intro Update still performs work")
    return {"abi": abi, "method": registry["method"], "sourceBuiltNoSkip": True,
            "virtual_address": hex(address), "file_offset": hex(offset),
            "sha256": sha(data), "buildId": identity, "instruction": spec["assembly"]}
