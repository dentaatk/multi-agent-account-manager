#!/usr/bin/env python3
"""Patch proyek Android hasil `tauri android init` untuk MusGosip.

Dipanggil workflow temp-android-apk.yml setelah init, sebelum build:
  python3 scripts/patch-android.py [versionCode]

- ikon: salin src-tauri/icons/android/mipmap-* ke res/
- label: app_name/main_activity_title = productName (MusGosip)
- versionCode: dari argumen, atau bundle.android.versionCode
  di src-tauri/tauri.conf.json
- no-minify: isMinifyEnabled/isShrinkResources = false
"""
import json
import re
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GEN = ROOT / "src-tauri" / "gen" / "android"
APP = GEN / "app"
RES = APP / "src" / "main" / "res"
ICONS = ROOT / "src-tauri" / "icons" / "android"


def fail(msg):
    print(f"patch-android: ERROR: {msg}", file=sys.stderr)
    sys.exit(1)


def read_config():
    cfg_path = ROOT / "src-tauri" / "tauri.conf.json"
    try:
        return json.loads(cfg_path.read_text(encoding="utf-8"))
    except Exception as exc:
        fail(f"gagal membaca {cfg_path}: {exc}")


def patch_icons():
    if not ICONS.is_dir():
        fail(f"folder ikon tidak ada: {ICONS}")
    copied = 0
    for src_dir in sorted(ICONS.glob("mipmap-*")):
        if not src_dir.is_dir():
            continue
        dst_dir = RES / src_dir.name
        dst_dir.mkdir(parents=True, exist_ok=True)
        for src in sorted(src_dir.iterdir()):
            if src.suffix.lower() not in {".png", ".webp", ".xml"}:
                continue
            for ext in (".png", ".webp"):
                clash = dst_dir / (src.stem + ext)
                if clash != dst_dir / src.name and clash.exists():
                    clash.unlink()
            shutil.copyfile(src, dst_dir / src.name)
            copied += 1
    if copied == 0:
        fail("tidak ada ikon mipmap yang tersalin")
    print(f"patch-android: ikon tersalin: {copied} berkas")


def patch_label(label):
    strings = RES / "values" / "strings.xml"
    if strings.exists():
        text = strings.read_text(encoding="utf-8")
        for name in ("app_name", "main_activity_title"):
            pattern = re.compile(
                r'(<string\s+name="' + name + r'">).*?(</string>)', re.S
            )
            if pattern.search(text):
                text = pattern.sub(r"\g<1>" + label + r"\g<2>", text, count=1)
            elif name == "app_name":
                text = text.replace(
                    "</resources>",
                    f'    <string name="app_name">{label}</string>\n</resources>',
                    1,
                )
        strings.write_text(text, encoding="utf-8")
        print(f"patch-android: label strings.xml = {label}")
    manifest = APP / "src" / "main" / "AndroidManifest.xml"
    if manifest.exists():
        text = manifest.read_text(encoding="utf-8")
        text, n = re.subn(
            r'android:label="[^"]*"',
            'android:label="@string/app_name"',
            text,
            count=1,
        )
        manifest.write_text(text, encoding="utf-8")
        print(f"patch-android: android:label manifest diganti: {n}")


def patch_version_code(code):
    props = APP / "tauri.properties"
    lines = []
    seen = False
    if props.exists():
        lines = props.read_text(encoding="utf-8").splitlines()
    out = []
    for line in lines:
        if line.startswith("tauri.android.versionCode"):
            out.append(f"tauri.android.versionCode={code}")
            seen = True
        else:
            out.append(line)
    if not seen:
        out.append(f"tauri.android.versionCode={code}")
    props.write_text("\n".join(out) + "\n", encoding="utf-8")
    print(f"patch-android: tauri.properties versionCode={code}")
    manifest = APP / "src" / "main" / "AndroidManifest.xml"
    if manifest.exists():
        text = manifest.read_text(encoding="utf-8")
        text = re.sub(
            r'android:versionCode="\d+"',
            f'android:versionCode="{code}"',
            text,
        )
        manifest.write_text(text, encoding="utf-8")


def patch_gradle(code):
    candidates = [APP / "build.gradle.kts", APP / "build.gradle"]
    gradle = next((p for p in candidates if p.exists()), None)
    if gradle is None:
        fail("build.gradle(.kts) tidak ditemukan di gen/android/app")
    text = gradle.read_text(encoding="utf-8")
    text, n = re.subn(r"(versionCode\s*=?\s*)\d+", r"\g<1>" + str(code), text)
    text, m1 = re.subn(r"(isMinifyEnabled\s*=\s*)true", r"\g<1>false", text)
    text, m2 = re.subn(r"(isShrinkResources\s*=\s*)true", r"\g<1>false", text)
    text, m3 = re.subn(r"(minifyEnabled\s+)true", r"\g<1>false", text)
    text, m4 = re.subn(r"(shrinkResources\s+)true", r"\g<1>false", text)
    gradle.write_text(text, encoding="utf-8")
    print(
        "patch-android: gradle versionCode literal diganti: "
        f"{n}, minify dimatikan: {m1 + m2 + m3 + m4}"
    )


def main():
    if not APP.is_dir():
        fail(f"proyek Android belum ada: {APP} (jalankan tauri android init dulu)")
    cfg = read_config()
    label = cfg.get("productName") or "MusGosip"
    if len(sys.argv) > 1:
        code = int(sys.argv[1])
    else:
        code = int(cfg.get("bundle", {}).get("android", {}).get("versionCode", 0))
    if code <= 0:
        fail("versionCode tidak ditemukan (argumen/tauri.conf.json)")
    patch_icons()
    patch_label(label)
    patch_version_code(code)
    patch_gradle(code)
    print(f"patch-android: selesai label={label} versionCode={code}")


if __name__ == "__main__":
    main()
