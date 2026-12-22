#!/usr/bin/env python3
"""Audit decompressed release data; redact only fixed-width native diagnostic paths.

Never edits source assets, serialized metadata, instructions, or old releases.
Run with the project's Python 3.10 venv for UnityFS LZ4 support.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import struct
import zipfile
from elftools.elf.elffile import ELFFile

from audit_android_texture_payload import cstring, decompress, unpack

ROOT = Path(__file__).resolve().parents[1]
PRIVATE = (str(ROOT).encode(), str(Path.home()).encode(),
           b"/home/bokken", b"Desktop/port", b"ag-s2-android-test", b"nsv1.1-build",
           str(ROOT).encode("utf-16-le"), str(Path.home()).encode("utf-16-le"))


def sha(path):
    with path.open("rb") as f:
        h=hashlib.sha256()
        for b in iter(lambda:f.read(4*1024*1024),b""):h.update(b)
        return h.hexdigest()


def redact_native(data):
    """Replace diagnostic prefixes only in non-executable read-only ELF loads."""
    assert data[:4]==b"\x7fELF" and data[5]==1
    # ARMv7 may map .rodata in an executable PT_LOAD alongside .text.
    # Section flags distinguish literal diagnostic strings from instructions.
    elf=ELFFile(io.BytesIO(data))
    regions=[(s["sh_offset"],s["sh_offset"]+s["sh_size"]) for s in elf.iter_sections()
             if s.name==".rodata" and s["sh_flags"]&2 and not s["sh_flags"]&5]
    result=bytearray(data);rows=[]
    prefixes=sorted({str(ROOT).encode(),str(Path.home()).encode(),b"/home/bokken",
        str(ROOT.parent/"nsv1.1-build").encode(),
        str(Path.home()/".local/share/opencode/worktree/861947/ag-s2-android-test").encode()},
        key=len,reverse=True)
    for prefix in prefixes:
        replacement=b"/build"+b"/"*(len(prefix)-len(b"/build"))
        start=0
        while True:
            index=result.find(prefix,start)
            if index<0:break
            end=index+len(prefix)
            if not any(lo<=index and end<=hi for lo,hi in regions):
                raise ValueError("Private path outside a read-only diagnostic region; refusing binary edit")
            literal_end=result.find(b"\0",end,end+4096)
            if literal_end<0 or not re.search(rb"\.(?:cpp|h|hpp)(?:\(|:|$)",bytes(result[index:literal_end])):
                raise ValueError("Private path is not a recognized native source diagnostic; refusing binary edit")
            result[index:end]=replacement
            rows.append({"offset":index,"bytes":len(prefix)})
            start=end
    assert len(result)==len(data)
    return bytes(result),rows


def sanitize_apk(source,target,report):
    assert not target.exists()
    changes=[]
    with zipfile.ZipFile(source) as src,zipfile.ZipFile(target,"x") as dst:
        for info in src.infolist():
            if info.filename.startswith("META-INF/"):continue
            data=src.read(info)
            if re.fullmatch(r"lib/(arm64-v8a|armeabi-v7a)/libil2cpp\.so",info.filename):
                clean,patches=redact_native(data)
                changes.append({"entry":info.filename,"before":hashlib.sha256(data).hexdigest(),
                                "after":hashlib.sha256(clean).hexdigest(),"diagnosticPaths":patches})
                data=clean
            dst.writestr(info,data)
    report.write_text(json.dumps({"source":str(source),"output":str(target),
        "sourceSha256":sha(source),"outputSha256":sha(target),"nativeChanges":changes},indent=2)+"\n")


def scan_stream(stream,label,findings):
    tail=b""
    while True:
        b=stream.read(1024*1024)
        if not b:break
        block=tail+b
        for token in PRIVATE:
            if token in block:
                row={"entry":label,"token":token.decode("utf-8",errors="replace")}
                if row not in findings:findings.append(row)
        tail=block[-1024:]


def scan_bundle(stream,label,findings):
    assert cstring(stream)=="UnityFS"
    version,=unpack(stream,">I");cstring(stream);cstring(stream)
    total,packed,expanded,flags=unpack(stream,">qIII")
    if version>=7:stream.seek((-stream.tell())%16,1)
    table_start=stream.tell()
    if flags&128:stream.seek(total-packed)
    if expanded>64*1024*1024:raise ValueError("Oversized UnityFS block table")
    table=io.BytesIO(decompress(stream.read(packed),expanded,flags))
    data_start=table_start if flags&128 else stream.tell()
    if flags&512:data_start+=(-data_start)%16
    scan_stream(io.BytesIO(table.getvalue()),label+"#directory",findings)
    table.read(16);count,=unpack(table,">i")
    blocks=[unpack(table,">IIH") for _ in range(count)]
    stream.seek(data_start)
    tail=b""
    for expanded,packed,mode in blocks:
        if expanded>64*1024*1024:raise ValueError("Unbounded UnityFS data block")
        raw=decompress(stream.read(packed),expanded,mode)
        scan_stream(io.BytesIO(tail+raw),label+"#logical-blocks",findings)
        tail=raw[-1024:]


def audit(paths,audio,report):
    findings=[];entries=0
    for path in paths:
        with zipfile.ZipFile(path) as archive:
            for info in archive.infolist():
                label=path.name+":"+info.filename
                scan_stream(io.BytesIO(info.filename.encode()),label,findings)
                if re.search(r"(?i)(?:\.pdb$|\.mdb$|\.debug$|\.sym\.so$|dontship|backupthisfolder)",info.filename):
                    findings.append({"entry":label,"token":"debug/backup payload"})
                with archive.open(info) as f:
                    prefix=f.read(8);f.seek(0)
                    if prefix.startswith(b"UnityFS\0"):scan_bundle(f,label,findings)
                    else:scan_stream(f,label,findings)
                entries+=1
    if audio:
        for path in sorted(audio.iterdir()):
            if path.is_file() and path.suffix!=".meta":
                with path.open("rb") as f:scan_stream(f,"audio:"+path.name,findings)
                entries+=1
    result={"passed":not findings,"entriesScanned":entries,"findings":findings,
            "scannedDecompressedUnityFSBlocks":True,"fullAudioScan":bool(audio)}
    report.write_text(json.dumps(result,indent=2)+"\n")
    print(json.dumps(result,indent=2),flush=True)
    if findings:raise SystemExit("Private build paths/debug files found; publication blocked")


if __name__=="__main__":
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--sanitize-apk",type=Path);p.add_argument("--out",type=Path)
    p.add_argument("--audit",nargs="+",type=Path);p.add_argument("--audio",type=Path)
    p.add_argument("--report",type=Path,required=True)
    a=p.parse_args()
    if a.sanitize_apk:
        if not a.out:p.error("--out is required")
        sanitize_apk(a.sanitize_apk,a.out,a.report)
    elif a.audit:audit(a.audit,a.audio,a.report)
    else:p.error("Choose --sanitize-apk or --audit")
