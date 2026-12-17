"""Stage verified PP-OCRv5_mobile ONNX assets for Windows desktop packaging.

Reuses the exact pinned upstream models and ArgMax graph patch used by the Android
client (android/app/build.gradle.kts). Lookup priority:
1. Already staged and checksum-valid in build/paddleocr/
2. Already staged in android/app/build/generated/paddleAssets/paddleocr/
3. Bundled inside dist/tts-reader-android.apk (assets/paddleocr/*)
4. Download from pinned upstream URLs, verify SHA-256, and patch rec.onnx
"""

from __future__ import annotations

import hashlib
from pathlib import Path
import shutil
import sys
import urllib.request
import zipfile

REPO_ROOT = Path(__file__).resolve().parents[1]
TARGET_DIR = REPO_ROOT / "build" / "paddleocr"
ANDROID_STAGED_DIR = REPO_ROOT / "android" / "app" / "build" / "generated" / "paddleAssets" / "paddleocr"
ANDROID_LICENSE_DIR = REPO_ROOT / "android" / "app" / "src" / "paddle" / "assets" / "paddleocr"
ANDROID_APK_PATH = REPO_ROOT / "dist" / "tts-reader-android.apk"

ASSETS = [
    {
        "file_name": "det.onnx",
        "url": "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_det_onnx/resolve/e6f4fa8/inference.onnx",
        "sha256": "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
        "packaged_sha256": "a431985659dc921974177a95adcfbb90fd9e51989a5e04d70d0b75f597b6e61d",
    },
    {
        "file_name": "rec.onnx",
        "url": "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec_onnx/resolve/ed152b8/inference.onnx",
        "sha256": "da72dc72ca4dc220df0dfde68c1dedc31c58d3e76a25871122e5056227d50092",
        "packaged_sha256": "04e70e5990d41918eaedb86ab97508f51e3dec910e8f07091d438b11639c3efe",
    },
    {
        "file_name": "dict.txt",
        "url": "https://raw.githubusercontent.com/PaddlePaddle/PaddleOCR/release/3.0/ppocr/utils/dict/ppocrv5_dict.txt",
        "sha256": "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
        "packaged_sha256": "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b",
    },
]


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def matches_digest(path: Path, expected: str) -> bool:
    return path.is_file() and sha256_bytes(path.read_bytes()) == expected


def add_paddle_recognition_argmax(model: bytes) -> bytes:
    """Apply the pinned ArgMax(axis=2, keepdims=0) output patch to PP-OCRv5 rec.onnx."""
    graph_length_offset = 3
    graph_length_size = 4
    output_offset = 16_534_702
    old_output_size = 74
    argmax_node_and_output = bytes.fromhex(
        "0a520a0c66657463685f6e616d655f30120a7474735f746f6b656e731a107474735f73656c6563745f"
        "746f6b656e22064172674d61782a0b0a04617869731802a001022a0f0a086b65657064696d731800"
        "a00102622e0a0a7474735f746f6b656e7312200a1e0807121a0a0c120a62617463685f73697a650a"
        "0a120873657175656e6365"
    )
    middle_offset = graph_length_offset + graph_length_size
    end_offset = output_offset + old_output_size
    return (
        model[:graph_length_offset]
        + bytes.fromhex("ab9af107")
        + model[middle_offset:output_offset]
        + argmax_node_and_output
        + model[end_offset:]
    )


def _try_extract_from_apk(file_name: str, expected_sha: str) -> bytes | None:
    if not ANDROID_APK_PATH.is_file():
        return None
    entry_name = f"assets/paddleocr/{file_name}"
    try:
        with zipfile.ZipFile(ANDROID_APK_PATH, "r") as zf:
            if entry_name not in zf.namelist():
                return None
            data = zf.read(entry_name)
            if sha256_bytes(data) == expected_sha:
                return data
    except Exception:
        return None
    return None


def prepare_models(target_dir: Path = TARGET_DIR) -> Path:
    target_dir.mkdir(parents=True, exist_ok=True)

    for asset in ASSETS:
        name = asset["file_name"]
        expected_packaged = asset["packaged_sha256"]
        output = target_dir / name

        if matches_digest(output, expected_packaged):
            print(f"[OK] {name} already staged ({output.stat().st_size} bytes)")
            continue

        android_candidate = ANDROID_STAGED_DIR / name
        if matches_digest(android_candidate, expected_packaged):
            shutil.copy2(android_candidate, output)
            print(f"[COPY] {name} copied from Android build cache ({output.stat().st_size} bytes)")
            continue

        apk_bytes = _try_extract_from_apk(name, expected_packaged)
        if apk_bytes is not None:
            output.write_bytes(apk_bytes)
            print(f"[APK] {name} extracted & verified from dist/tts-reader-android.apk ({len(apk_bytes)} bytes)")
            continue

        print(f"[DOWNLOAD] Fetching {name} from {asset['url']} ...")
        req = urllib.request.Request(asset["url"], headers={"User-Agent": "tts-reader-build/1.0"})
        with urllib.request.urlopen(req, timeout=60) as resp:
            raw = resp.read()
        if sha256_bytes(raw) != asset["sha256"]:
            raise RuntimeError(f"Checksum mismatch for downloaded {name}")
        packaged = add_paddle_recognition_argmax(raw) if name == "rec.onnx" else raw
        if sha256_bytes(packaged) != expected_packaged:
            raise RuntimeError(f"Packaged checksum mismatch for {name}")
        output.write_bytes(packaged)
        print(f"[OK] {name} downloaded & verified ({len(packaged)} bytes)")

    for license_name in ("LICENSE-PaddleOCR.txt", "NOTICE.txt"):
        src = ANDROID_LICENSE_DIR / license_name
        dst = target_dir / license_name
        if src.is_file():
            shutil.copy2(src, dst)

    return target_dir


if __name__ == "__main__":
    try:
        out_dir = prepare_models()
        print(f"PaddleOCR models ready in: {out_dir}")
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
