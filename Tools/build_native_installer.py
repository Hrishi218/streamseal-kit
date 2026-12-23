#!/usr/bin/env python3
"""Compile native pre-Unity installer and repackage the verified Unity APK.

The Unity payload, existing dex, resources and build GUID are not rebuilt.
Only registry-listed, full-hash-gated native code entrypoints may be patched.
Production signing uses the private Hrirake release key outside this repository.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile
import xml.etree.ElementTree as ET
from PIL import Image, ImageOps
from patch_reconstruction_il2cpp import apply as apply_native_patch, verify_source_built

ROOT = Path(__file__).resolve().parents[1]
SDK = Path.home() / "Android/Sdk"
BUILD_TOOLS = SDK / "build-tools/36.0.0"
ANDROID = SDK / "platforms/android-36/android.jar"
UNITY_ANDROID = Path.home() / "Unity/Hub/Editor/2022.3.62f3/Editor/Data/PlaybackEngines/AndroidPlayer"
UNITY_CLASSES = UNITY_ANDROID / "Variations/il2cpp/Release/Classes/classes.jar"
BASE = ROOT / "build/tablet-v1-hrirake-20261209/NineSols-v1-hrirake.apk"
DIST = ROOT / "build/distribution-v1"
NS = "{http://schemas.android.com/apk/res/android}"


def run(args, **kw):
    subprocess.run([str(a) for a in args], check=True, **kw)


def digest(value):
    return hashlib.sha256(value).hexdigest()


def apktool_version_metadata(text, code, name):
    import re
    if not 1 <= code <= 2100000000 or any(c in name for c in "\r\n"):
        raise ValueError("Invalid package version")
    if len(re.findall(r"(?m)^  versionCode:.*$", text)) != 1 or \
            len(re.findall(r"(?m)^  versionName:.*$", text)) != 1:
        raise ValueError("Unexpected apktool version metadata")
    text = re.sub(r"(?m)^  versionName:.*$", lambda m: "  versionName: " + name, text)
    # Apktool 3.0.3's own YAML reader expects a bare integer, not '12'.
    return re.sub(r"(?m)^  versionCode:.*$", "  versionCode: " + str(code), text)


def main():
    global BASE, DIST
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-apk", type=Path, default=BASE)
    parser.add_argument("--distribution", type=Path, default=DIST)
    parser.add_argument("--source-built-symbols", type=Path,
                         help="Verify a newly compiled empty intro Update instead of patching the frozen player")
    parser.add_argument("--version-code", type=int, default=1)
    parser.add_argument("--version-name", default="v1/hrirake")
    parser.add_argument("--launcher-image", type=Path,
                        help="Retain the user's launcher artwork in the newly signed wrapper")
    parser.add_argument("--test", action="store_true", help="Isolated debuggable test package, not release")
    parser.add_argument("--manifest", type=Path, help="Test-only pinned fixture manifest")
    parser.add_argument("--key", type=Path, help="Test-only 32-byte fixture key")
    parser.add_argument("--playable-test-data", action="store_true",
                        help="Allow real verified production data with test-only endpoint overrides")
    args = parser.parse_args()
    BASE, DIST = args.base_apk.resolve(), args.distribution.resolve()
    if (args.manifest or args.key or args.playable_test_data) and not args.test:
        parser.error("Custom fixtures are forbidden in production builds")
    if args.version_code<1 or args.version_code>2100000000:
        parser.error("Invalid Android version code")
    workspace = (ROOT / "build/native-installer" if DIST == ROOT / "build/distribution-v1"
                 else DIST / "native-wrapper") / ("test" if args.test else "release")
    workspace.mkdir(parents=True, exist_ok=True)
    decoded = workspace / "decoded"
    if not decoded.exists():
        run(["java", "-jar", ROOT.parent / "tools/apktool_3.0.3.jar", "d", "-s", BASE, "-o", decoded])
    raw_manifest = (args.manifest or DIST / "public/manifest-v1.json").read_text()
    metadata = json.loads(raw_manifest)
    if metadata.get("versionCode",1)!=args.version_code:
        parser.error("Requested APK versionCode must match the pinned resource manifest")
    if args.playable_test_data:
        production = json.loads((DIST / "public/manifest-v1.json").read_text())
        assert metadata["files"] == production["files"], "Playable test must use exact production file inventory"
        assert metadata["version"] == production["version"]
    production_package = "com.reconstruction.ninesols.audit"
    package = production_package + ".installercheck" if args.test else production_package
    if args.test:
        metadata["package"] = package
        for item in metadata["files"]:
            if item["storage"] == "obb":
                item["path"] = "main."+str(args.version_code)+"." + package + ".obb"
        raw_manifest = json.dumps(metadata, indent=2) + "\n"
    key = args.key.read_bytes() if args.key else bytes.fromhex(
        json.loads((DIST / "private/release-key.json").read_text())["key"])
    assert len(key) == 32
    manifest_path = decoded / "AndroidManifest.xml"
    ET.register_namespace("android", NS[1:-1])
    tree = ET.parse(manifest_path)
    root = tree.getroot()
    root.set("package", package)
    root.set(NS+"versionCode",str(args.version_code))
    root.set(NS+"versionName",args.version_name)
    # No shared external-storage permissions are needed to write app-owned files.
    for permission in list(root.findall("uses-permission")):
        if permission.get(NS + "name") in ("android.permission.READ_EXTERNAL_STORAGE",
                                           "android.permission.WRITE_EXTERNAL_STORAGE"):
            root.remove(permission)
    for permission in ("INTERNET", "ACCESS_NETWORK_STATE", "WAKE_LOCK",
                       "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC", "POST_NOTIFICATIONS"):
        full = "android.permission." + permission
        if not any(p.get(NS + "name") == full for p in root.findall("uses-permission")):
            ET.SubElement(root, "uses-permission", {NS + "name": full})
    application = root.find("application")
    application.set(NS + "label", "Nine Sols Installer Test" if args.test else "Nine Sols")
    application.set(NS + "debuggable", "true" if args.test else "false")
    application.set(NS + "usesCleartextTraffic", "true" if args.test else "false")
    unity = next(a for a in application.findall("activity")
                 if a.get(NS + "name") in ("com.unity3d.player.UnityPlayerActivity",
                                          "com.hrirake.ninesols.installer.GameActivity"))
    unity.set(NS + "name", "com.hrirake.ninesols.installer.GameActivity")
    unity.set(NS + "exported", "false")
    unity.set(NS + "screenOrientation", "sensorLandscape")
    unity.set(NS + "resizeableActivity", "false")
    # nsv1.4 pairs the full-width native viewport with Hor+ player rendering.
    # Do not leave the old OS-level 16:9 letterbox restriction in the manifest.
    unity.attrib.pop(NS + "maxAspectRatio", None)
    application.attrib.pop(NS + "maxAspectRatio", None)
    for item in list(application.findall("meta-data")):
        if item.get(NS + "name") == "android.max_aspect":
            application.remove(item)
    unity.set(NS + "finishOnTaskLaunch","true")
    for intent in list(unity.findall("intent-filter")):
        unity.remove(intent)
    for element in list(application):
        if element is not unity and (element.get(NS + "name") or "").startswith("com.hrirake.ninesols.installer."):
            application.remove(element)
    bootstrap = ET.SubElement(application, "activity", {
        NS + "name": "com.hrirake.ninesols.installer.BootstrapActivity",
        NS + "exported": "true", NS + "screenOrientation": "sensorLandscape",
        NS + "configChanges": "orientation|screenSize|keyboardHidden",
        NS + "launchMode": "singleTask", NS + "theme": "@android:style/Theme.Material.NoActionBar",
        NS + "clearTaskOnLaunch":"true",
    })
    intent = ET.SubElement(bootstrap, "intent-filter")
    ET.SubElement(intent, "action", {NS + "name": "android.intent.action.MAIN"})
    ET.SubElement(intent, "category", {NS + "name": "android.intent.category.LAUNCHER"})
    ET.SubElement(intent, "category", {NS + "name": "android.intent.category.GAME"})
    ET.SubElement(application, "service", {
        NS + "name": "com.hrirake.ninesols.installer.InstallerService",
        NS + "exported": "false", NS + "foregroundServiceType": "dataSync",
        NS + "stopWithTask": "false",
    })
    tree.write(manifest_path, encoding="utf-8", xml_declaration=True)
    yml = decoded / "apktool.yml"
    import re
    text = yml.read_text()
    text = apktool_version_metadata(text, args.version_code, args.version_name)
    yml.write_text(text)
    # apktool compiles only our manifest/resources; these compiled resources are
    # NOT copied into the output. Original resources.arsc and res stay exact.
    shell_apk = workspace / "manifest-shell.apk"
    run(["java", "-jar", ROOT.parent / "tools/apktool_3.0.3.jar", "b", decoded, "-o", shell_apk])
    classes = workspace / "classes"
    classes.mkdir(exist_ok=True)
    generated = workspace / "generated/com/hrirake/ninesols/installer"
    generated.mkdir(parents=True, exist_ok=True)
    (generated / "ReleaseConfig.java").write_text(
        "package com.hrirake.ninesols.installer;\n"
        "final class ReleaseConfig { static final boolean TEST_BUILD = "
        + str(args.test).lower() + "; static final boolean TEST_FIXTURE = "
        + str(bool(args.manifest) and not args.playable_test_data).lower() + "; }\n")
    java = sorted((ROOT / "NativeInstaller/src").rglob("*.java")) + [generated / "ReleaseConfig.java"]
    source_digests = {str(p.relative_to(ROOT)): digest(p.read_bytes()) for p in java}
    # Compile the editor's matching Unity activity only as a javac reference.
    # It is already in the original classes.dex and MUST NOT be packaged twice.
    references = workspace / "compile-only"
    references.mkdir(exist_ok=True)
    classpath = os.pathsep.join(map(str, [ANDROID, UNITY_CLASSES]))
    run(["javac", "-source", "8", "-target", "8", "-classpath", classpath, "-d", references,
         UNITY_ANDROID / "Source/com/unity3d/player/UnityPlayerActivity.java"])
    classpath += os.pathsep + str(references)
    run(["javac", "-source", "8", "-target", "8", "-classpath", classpath, "-d", classes, *java])
    dex = workspace / "dex"
    dex.mkdir(exist_ok=True)
    jar = workspace / "installer.jar"
    run(["jar", "cf", jar, "-C", classes, "."])
    reference_jar = workspace / "compile-only.jar"
    run(["jar", "cf", reference_jar, "-C", references, "."])
    run([BUILD_TOOLS / "d8", "--lib", ANDROID, "--classpath", UNITY_CLASSES,
         "--classpath", reference_jar, "--min-api", "22", "--output", dex, jar])
    unsigned = workspace / "unsigned.apk"
    icon_paths = {}
    launcher = None
    if args.launcher_image:
        resources = subprocess.check_output([str(BUILD_TOOLS/"aapt2"), "dump", "resources", str(BASE)], text=True)
        allowed = {"app_icon", "app_icon_round", "ic_launcher_background", "ic_launcher_foreground"}
        current = None
        for line in resources.splitlines():
            if "resource 0x" in line:
                match = re.search(r"mipmap/(\w+)", line)
                current = match.group(1) if match and match.group(1) in allowed else None
            if current:
                match = re.search(r"\(file\) (res/\S+\.png) type=PNG", line)
                if match:
                    icon_paths[match.group(1)] = current
        assert len(icon_paths) == 24 and set(icon_paths.values()) == allowed
        launcher = ImageOps.exif_transpose(Image.open(args.launcher_image)).convert("RGB")
    icon_digests = {}
    with zipfile.ZipFile(shell_apk) as shell, zipfile.ZipFile(BASE) as original, \
            zipfile.ZipFile(unsigned, "w", allowZip64=False) as target:
        original_guid = original.read("assets/unity_obb_guid").decode().strip()
        assert original_guid == metadata["unityGuid"].strip(), "Unity GUID mismatch"
        copied = {}
        native_patches = []
        source_built = []
        for info in original.infolist():
            name = info.filename
            if name == "AndroidManifest.xml" or name.startswith("META-INF/"):
                continue
            if args.test and (name == "resources.arsc" or name.startswith("res/")):
                continue
            if name.startswith("assets/installer/") or name == "classes2.dex":
                raise RuntimeError("Unexpected existing installer payload")
            data = original.read(name)
            if name in icon_paths:
                dimensions = Image.open(io.BytesIO(data)).size
                buffer = io.BytesIO()
                ImageOps.fit(launcher, dimensions, method=Image.Resampling.LANCZOS).save(buffer, format="PNG")
                data = buffer.getvalue()
                icon_digests[name] = digest(data)
            if name in ("lib/arm64-v8a/libil2cpp.so", "lib/armeabi-v7a/libil2cpp.so"):
                if args.source_built_symbols:
                    source_built.append(verify_source_built(data, name.split("/")[1], args.source_built_symbols))
                else:
                    data, applied = apply_native_patch(data, name.split("/")[1])
                    native_patches.append(applied)
            target.writestr(info, data)
            copied[name] = digest(data)
        if args.test:
            # Test-only package relocation needs a matching resource namespace:
            # Unity resolves named string IDs using Context.getPackageName().
            # Production keeps the original resource bytes and namespace.
            for info in shell.infolist():
                if info.filename == "resources.arsc" or info.filename.startswith("res/"):
                    target.writestr(info, shell.read(info.filename))
        target.writestr("AndroidManifest.xml", shell.read("AndroidManifest.xml"),
                       compress_type=zipfile.ZIP_DEFLATED)
        target.writestr("classes2.dex", (dex / "classes.dex").read_bytes(),
                       compress_type=zipfile.ZIP_DEFLATED)
        target.writestr("assets/installer/manifest.json", raw_manifest.encode("utf-8"),
                        compress_type=zipfile.ZIP_DEFLATED)
        # Plain, allowlisted UI data: future invite changes need only this APK
        # entry plus the same production signature, never a Unity/OBB rebuild.
        links = json.loads((ROOT / "NativeInstaller/port-links.json").read_text())
        if links.get("version") != 1 or not re.fullmatch(
                r"https://discord\.gg/[A-Za-z0-9_-]{2,100}", links.get("discordInvite", "")):
            raise RuntimeError("Invalid Discord invite asset")
        for field in ("telegramChats", "telegramBugReports"):
            if not re.fullmatch(r"https://t\.me/[A-Za-z][A-Za-z0-9_]{4,31}", links.get(field, "")):
                raise RuntimeError("Invalid Telegram link asset: " + field)
        target.writestr("assets/port-links.json", (json.dumps(links, indent=2)+"\n").encode("utf-8"),
                        compress_type=zipfile.ZIP_DEFLATED)
        target.writestr("assets/installer/release-key.bin", key)
        target.writestr("assets/installer/Interface.ttf",
                       (ROOT / "Assets/Font/EN_DejaVuSans.ttf").read_bytes(),
                       compress_type=zipfile.ZIP_DEFLATED)
    aligned = workspace / "aligned.apk"
    run([BUILD_TOOLS / "zipalign", "-f", "-P", "16", "4", unsigned, aligned])
    output = DIST / ("test" if args.test else "apk") / (
        "Nine-Sols-v1-hrirake-installer-test.apk" if args.test else "Nine-Sols-v1-hrirake.apk")
    output.parent.mkdir(exist_ok=True, parents=True)
    signing_path = ROOT.parent / "work/signing/hrirake/signing-private.json"
    signing = json.loads(signing_path.read_text())
    env = dict(os.environ, HRIRAKE_STORE_PASSWORD=signing["store_password"],
               HRIRAKE_KEY_PASSWORD=signing["key_password"])
    run([BUILD_TOOLS / "apksigner", "sign", "--ks", signing["keystore"], "--ks-key-alias", signing["alias"],
         "--ks-pass", "env:HRIRAKE_STORE_PASSWORD", "--key-pass", "env:HRIRAKE_KEY_PASSWORD",
         "--out", output, aligned], env=env)
    run([BUILD_TOOLS / "zipalign", "-c", "-P", "16", "4", output])
    run([BUILD_TOOLS / "apksigner", "verify", "--print-certs", output])
    with zipfile.ZipFile(output) as final:
        for name, expected in copied.items():
            assert digest(final.read(name)) == expected, "Original APK entry changed: " + name
    with output.open("rb") as stream:
        sha = hashlib.file_digest(stream, "sha256").hexdigest()
    report = {"apk": str(output), "bytes": output.stat().st_size, "sha256": sha,
              "package": package, "unityGuid": original_guid,
               "originalEntriesVerifiedByteIdentical": len(copied) - len(native_patches) - len(icon_digests),
              "manifestSha256": digest(raw_manifest.encode("utf-8")), "testBuild": args.test,
               "newSigningIdentity": "Hrirake", "versionCode": args.version_code,
               "versionName": args.version_name, "javaSourceSha256": source_digests,
               "wideScreenFraming": "full-width Unity surface; paired Hor+ player rendering",
               "portLinksSha256": digest((json.dumps(links, indent=2)+"\n").encode("utf-8")),
               "launcherIconSha256": icon_digests,
              "unityResourcesUnchangedFromBase": True, "nativeCodePatches": native_patches,
              "sourceBuiltIntroVerification": source_built}
    assert all(digest((ROOT / name).read_bytes()) == expected
               for name, expected in source_digests.items()), "Sources changed during compilation; rebuild required"
    (workspace / "build-verification.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
