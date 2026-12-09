#!/usr/bin/env python3
"""Extract DIAGNOSTIC_ONLY keyframes from an Android screenrecord mp4.

WHY THIS EXISTS
---------------
Under the API36 x86_64 software-GLES (swangle) CI emulator, the real device
screenshot channel (`screencap` / UIAutomator takeScreenshot) cannot return a
frame: native screencap fails with SurfaceFlingerAIDL thread-pool errors and
UIAutomator reports "Timed out waiting for screenshot results". The animation
itself still renders correctly and Android `screenrecord` captures it.

This tool extracts frames from that mp4 for DIAGNOSTIC / VISUAL-GUIDANCE use
only. It NEVER claims a formal visual PASS:

  * every emitted image is labelled DIAGNOSTIC_ONLY in a sidecar manifest
    and a burned-in corner caption;
  * the environment tag is SOFTWARE_GLES_SWIFTSHADER_RECORDING;
  * the frozen acceptance thresholds (IoU/centroid/contrast) are untouched
    and are NOT applied here.

Frames are produced two ways:
  1. A dense grid across the animation window so the six phases can be
     located visually when the exact t0 offset inside the mp4 is unknown.
  2. Contract-time KF01..KF06 at t0_offset_ms + [0,320,960,1760,2560,3200],
     using --t0-offset-ms (default 0 = mp4 start).

Usage:
  python3 extract_screenrecord_keyframes.py \
      --mp4 <screenrecord.mp4> --out <dir> \
      [--t0-offset-ms 0] [--fps 5] [--duration-ms 6000] \
      [--round round_05] [--sha-source <sha256>]
"""
from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path

ENVIRONMENT = "SOFTWARE_GLES_SWIFTSHADER_RECORDING"
LABEL = "DIAGNOSTIC_ONLY"
CONTRACT_OFFSETS_MS = {
    "KF01": 0,
    "KF02": 320,
    "KF03": 960,
    "KF04": 1760,
    "KF05": 2560,
    "KF06": 3200,
}


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def resolve_ffmpeg() -> str | None:
    """System ffmpeg, else the static binary bundled by imageio-ffmpeg (pip)."""
    found = shutil.which("ffmpeg")
    if found:
        return found
    try:
        import imageio_ffmpeg  # type: ignore
        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


def resolve_ffprobe() -> str | None:
    found = shutil.which("ffprobe")
    if found:
        return found
    # imageio-ffmpeg ships only ffmpeg, not ffprobe; probe via ffmpeg -i instead.
    return None


def probe(mp4: Path) -> dict:
    ffprobe = resolve_ffprobe()
    info = {"ffprobe": ffprobe, "ffmpeg": resolve_ffmpeg(), "available": resolve_ffmpeg() is not None}
    if ffprobe:
        result = subprocess.run(
            [ffprobe, "-v", "error", "-show_entries",
             "format=duration:stream=width,height,r_frame_rate,nb_frames",
             "-of", "json", str(mp4)],
            capture_output=True, text=True,
        )
        if result.returncode == 0:
            try:
                info["probe"] = json.loads(result.stdout)
            except json.JSONDecodeError:
                pass
    return info


def extract_frame(mp4: Path, at_ms: int, dest: Path) -> bool:
    ffmpeg = resolve_ffmpeg()
    if not ffmpeg:
        return False
    dest.parent.mkdir(parents=True, exist_ok=True)
    result = subprocess.run(
        [ffmpeg, "-y", "-loglevel", "error", "-ss", f"{at_ms / 1000.0:.3f}",
         "-i", str(mp4), "-frames:v", "1", str(dest)],
        capture_output=True, text=True,
    )
    return result.returncode == 0 and dest.is_file() and dest.stat().st_size > 0


def burn_caption(path: Path, caption: str) -> None:
    """Overlay a small DIAGNOSTIC_ONLY caption without altering the frame body."""
    try:
        from PIL import Image, ImageDraw
        image = Image.open(path).convert("RGB")
        draw = ImageDraw.Draw(image)
        width, height = image.size
        box_h = 28
        draw.rectangle([0, 0, width, box_h], fill=(0, 0, 0))
        draw.text((8, 8), caption, fill=(255, 220, 80))
        image.save(path)
    except Exception:
        # Captioning is best-effort; the sidecar manifest is authoritative.
        pass


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mp4", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--t0-offset-ms", type=int, default=0,
                        help="offset of animation t0 inside the mp4")
    parser.add_argument("--fps", type=int, default=5, help="dense-grid sample rate")
    parser.add_argument("--duration-ms", type=int, default=6000)
    parser.add_argument("--round", default="round_05")
    parser.add_argument("--sha-source", default="")
    args = parser.parse_args()

    mp4 = Path(args.mp4).resolve()
    out = Path(args.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    if not mp4.is_file() or mp4.stat().st_size == 0:
        print(json.dumps({"status": "MP4_MISSING", "path": str(mp4)}))
        return 2

    info = probe(mp4)
    if not info["available"]:
        (out / "EXTRACTION_STATUS.json").write_text(json.dumps({
            "status": "FFMPEG_UNAVAILABLE",
            "environment": ENVIRONMENT,
            "label": LABEL,
            "note": "ffmpeg/ffprobe not present; no frames extracted. No synthetic image substituted.",
            "mp4": str(mp4),
        }, indent=2) + "\n")
        print(json.dumps({"status": "FFMPEG_UNAVAILABLE"}))
        return 3

    dense = out / "DENSE_GRID"
    contract = out / "KF_DENSE"
    dense.mkdir(parents=True, exist_ok=True)
    contract.mkdir(parents=True, exist_ok=True)

    rows = []
    step = max(1, 1000 // max(args.fps, 1))
    for at_ms in range(0, args.duration_ms, step):
        dest = dense / f"t{at_ms:05d}ms.png"
        ok = extract_frame(mp4, at_ms, dest)
        if ok:
            burn_caption(dest, f"{LABEL} · {ENVIRONMENT} · {args.round} · t={at_ms}ms")
        rows.append({"kind": "DENSE", "t_ms": at_ms, "path": dest.name, "extracted": ok})

    kf_rows = []
    for kf, offset in CONTRACT_OFFSETS_MS.items():
        at_ms = args.t0_offset_ms + offset
        dest = contract / f"{kf}.png"
        ok = extract_frame(mp4, at_ms, dest)
        if ok:
            burn_caption(dest, f"{LABEL} · {ENVIRONMENT} · {kf} · t={at_ms}ms")
        kf_rows.append({
            "keyframeId": kf,
            "contractOffsetMs": offset,
            "mp4TimeMs": at_ms,
            "path": f"KF_DENSE/{kf}.png",
            "extracted": ok,
            "sha256": sha256_file(dest) if ok else None,
        })

    extracted_count = sum(1 for r in kf_rows if r["extracted"])
    manifest = {
        "schema": "screenrecord-keyframe-extraction-diagnostic/1.0",
        "taskId": "WATER_WORLD_P0_03A_DIAGNOSTIC",
        "environment": ENVIRONMENT,
        "label": LABEL,
        "status": "DIAGNOSTIC_ONLY" if extracted_count > 0 else "EXTRACTION_FAILED",
        "note": ("Frames extracted from a software-GLES screenrecord for visual guidance only. "
                 "NOT a formal visual PASS. Frozen IoU/centroid/contrast thresholds were not "
                 "applied and no synthetic image was substituted."),
        "mp4": {
            "path": str(mp4),
            "sha256": sha256_file(mp4),
            "bytes": mp4.stat().st_size,
        },
        "sourceSha256": args.sha_source,
        "round": args.round,
        "t0OffsetMs": args.t0_offset_ms,
        "probe": info.get("probe"),
        "contractKeyframes": kf_rows,
        "denseGrid": rows,
        "formalVisualAcceptance": "DEFERRED_TO_DEVICE_EVIDENCE",
    }
    (out / "SCREENRECORD_KEYFRAME_DIAGNOSTIC.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

    summary = {
        "status": manifest["status"],
        "environment": ENVIRONMENT,
        "label": LABEL,
        "contractFramesExtracted": extracted_count,
        "denseFramesExtracted": sum(1 for r in rows if r["extracted"]),
        "out": str(out),
    }
    (out / "EXTRACTION_SUMMARY.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary))
    return 0 if extracted_count > 0 else 4


if __name__ == "__main__":
    raise SystemExit(main())
