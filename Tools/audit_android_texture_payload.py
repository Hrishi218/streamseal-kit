#!/usr/bin/env python3
"""Verify actual APK/OBB texture formats, including the packed data.unity3d.

Run with ../tools/py310/bin/python. Bounded UnityFS block extraction: never
UnityPy.load() the multi-GB container and never decode/resize texture images.
Desktop-only BC/DXT payloads fail verification. Legacy PC bundles under
StreamingAssets are inventoried separately, not mistaken for native player data.
"""
import argparse
from bisect import bisect_right
from collections import Counter
import gc
import io
import json
from pathlib import Path
import re
import struct
import zipfile

import lz4.block
import UnityPy
from UnityPy.enums import GraphicsFormat, TextureFormat

DESKTOP = {10, 12, 24, 25, 26, 27, 28, 29}
TEXTURE_TYPES = {"Texture2D", "Cubemap", "Texture2DArray", "CubemapArray", "Texture3D"}


def cstring(stream):
    value = bytearray()
    while True:
        b = stream.read(1)
        if not b:
            raise ValueError("Truncated UnityFS string")
        if b == b"\0":
            return value.decode("utf-8", "replace")
        value.extend(b)


def unpack(stream, fmt):
    size = struct.calcsize(fmt)
    data = stream.read(size)
    if len(data) != size:
        raise ValueError("Truncated UnityFS structure")
    return struct.unpack(fmt, data)


def decompress(data, size, flags):
    mode = flags & 63
    if mode == 0:
        result = data
    elif mode in (2, 3):
        result = lz4.block.decompress(data, uncompressed_size=size)
    elif mode == 1:
        import lzma
        prop = data[0]
        lc, remainder = prop % 9, prop // 9
        lp, pb = remainder % 5, remainder // 5
        result = lzma.decompress(data[5:], format=lzma.FORMAT_RAW, filters=[{
            "id": lzma.FILTER_LZMA1, "dict_size": struct.unpack("<I", data[1:5])[0],
            "lc": lc, "lp": lp, "pb": pb,
        }])
    else:
        raise ValueError(f"Unsupported UnityFS block compression {mode}")
    if len(result) != size:
        raise ValueError("UnityFS decompressed size mismatch")
    return result


def unityfs_nodes(stream, name_filter=None):
    """Yield one serialized descriptor node at a time; skip all .resS payloads."""
    if cstring(stream) != "UnityFS":
        raise ValueError("Not a UnityFS container")
    version, = unpack(stream, ">I")
    cstring(stream)
    cstring(stream)
    total, compressed, expanded, flags = unpack(stream, ">qIII")
    if version >= 7:
        stream.seek((-stream.tell()) % 16, 1)
    table_start = stream.tell()
    if flags & 128:
        stream.seek(total - compressed)
    if expanded > 64 * 1024 * 1024:
        raise ValueError("Unbounded UnityFS block table")
    info = io.BytesIO(decompress(stream.read(compressed), expanded, flags))
    if flags & 128:
        data_start = table_start
    else:
        data_start = stream.tell()
    if flags & 512:
        data_start += (-data_start) % 16
    info.read(16)
    count, = unpack(info, ">i")
    blocks, starts = [], []
    raw_offset, compressed_offset = 0, data_start
    for _ in range(count):
        raw_size, packed_size, block_flags = unpack(info, ">IIH")
        starts.append(raw_offset)
        blocks.append((raw_size, packed_size, block_flags, compressed_offset))
        raw_offset += raw_size
        compressed_offset += packed_size
    count, = unpack(info, ">i")
    nodes = []
    for _ in range(count):
        offset, size, node_flags = unpack(info, ">qqI")
        name = cstring(info)
        if not name.lower().endswith((".ress", ".resource")):
            nodes.append((offset, size, name))
    for offset, size, name in nodes:
        if name_filter is not None and not name_filter(name):
            continue
        if size > 512 * 1024 * 1024:
            raise ValueError(f"Descriptor node exceeds 512 MiB bound: {name}")
        output = io.BytesIO()
        i = max(0, bisect_right(starts, offset) - 1)
        while i < len(blocks) and starts[i] < offset + size:
            raw_size, packed_size, block_flags, packed_offset = blocks[i]
            stream.seek(packed_offset)
            raw = decompress(stream.read(packed_size), raw_size, block_flags)
            low = max(0, offset - starts[i])
            high = min(raw_size, offset + size - starts[i])
            output.write(raw[low:high])
            i += 1
        if output.tell() != size:
            raise ValueError(f"Truncated descriptor: {name}")
        yield name, output.getvalue()


def inspect(data, archive, node, rows):
    env = UnityPy.load(data)
    count = 0
    for obj in env.objects:
        if obj.type.name not in TEXTURE_TYPES:
            continue
        texture = obj.read()
        fmt = getattr(texture, "m_TextureFormat", None)
        format_kind = "TextureFormat"
        if fmt is None:
            fmt = getattr(texture, "m_Format", None)
            format_kind = "GraphicsFormat"
        if fmt is None:
            raise ValueError(f"Unrecognized texture format field: {node} {obj.type.name}")
        try:
            label = (TextureFormat if format_kind == "TextureFormat" else GraphicsFormat)(int(fmt)).name
        except ValueError:
            label = "unknown-" + str(fmt)
        rows.append({
            "archive": archive, "node": node, "path_id": obj.path_id, "type": obj.type.name,
            "name": texture.m_Name, "width": getattr(texture, "m_Width", None),
            "height": getattr(texture, "m_Height", None), "format": int(fmt), "format_name": label,
            "format_kind": format_kind,
            "desktop_only": int(fmt) in DESKTOP if format_kind == "TextureFormat" else
                ("DXT" in label or "_BC" in label),
        })
        count += 1
    del env
    gc.collect()
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--obb", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    rows, nodes, legacy = [], [], []
    for path in (args.apk, args.obb):
        with zipfile.ZipFile(path) as archive:
            for entry in archive.infolist():
                name = entry.filename
                if "/StandaloneWindows64/" in name.replace("\\", "/"):
                    legacy.append({"entry": name, "bytes": entry.file_size})
                if not name.startswith("assets/bin/Data/"):
                    continue
                if name.endswith("/data.unity3d"):
                    with archive.open(entry) as stream:
                        for node, data in unityfs_nodes(stream):
                            count = inspect(data, path.name, node, rows)
                            nodes.append({"archive": path.name, "node": node, "textures": count})
                            print(f"{path.name}: {node}: {count} textures", flush=True)
                elif re.search(r"/(?:(?:resources|sharedassets\d+)\.assets|[a-f0-9]{32})$", name):
                    count = inspect(archive.read(entry), path.name, name, rows)
                    nodes.append({"archive": path.name, "node": name, "textures": count})
                elif re.search(r"(?:\.assets|data\.unity3d)\.split\d+$", name):
                    raise ValueError("Split payload requires explicit reassembly/stream reader: " + name)
    bad = [row for row in rows if row["desktop_only"] or row["format_name"].startswith("unknown-")]
    report = {
        "apk": str(args.apk.resolve()), "obb": str(args.obb.resolve()),
        "serialized_nodes": len(nodes), "texture_objects": len(rows),
        "formats": dict(Counter(row["format_name"] for row in rows)),
        "desktop_or_unknown_textures": bad,
        "legacy_windows_streaming_bundles": legacy,
        "nodes": nodes, "textures": rows,
        "scope": "Native player payload; retained PC bundles are separately listed and must be blocked on Android.",
        "verified": bool(rows) and not bad,
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps({k: report[k] for k in ("serialized_nodes", "texture_objects", "formats", "verified")}))
    if not report["verified"]:
        raise SystemExit("Native Android texture payload verification failed: " + str(len(bad)) + " desktop/unknown formats")


if __name__ == "__main__":
    main()
