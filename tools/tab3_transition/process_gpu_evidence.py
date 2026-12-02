#!/usr/bin/env python3
"""Validate API36 GLES masks, derive Resident unions and overlays, and record parity metrics."""

from __future__ import annotations

import argparse
import hashlib
import json
import shutil
import struct
from collections import Counter
from pathlib import Path

from PIL import Image, ImageChops, ImageEnhance

CANVAS = (1254, 1254)
DRAW_BINDINGS_REL = Path("releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1/03_SCENE_GRAPH/draw_bindings.json")
EXPECTED_RESIDENT_GROUPS = {"G01", "G02", "A01", "A02", "C01"}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def calculate_report_status(parity_status: str, blank_masks: list[dict], gpu_status: str) -> str:
    if parity_status != "PASS" or blank_masks:
        return "FAIL"
    if gpu_status != "HARDWARE_GPU_VERIFIED":
        return "PARTIAL"
    return "PASS"


def require_phase1_pass(status: str) -> None:
    if status != "PASS":
        raise SystemExit(f"Final GPU evidence status is {status}; inspect reports and hosted logs")


def gray_png_header(path: Path) -> tuple[int, int, int, int]:
    data = path.read_bytes()[:29]
    if len(data) != 29 or data[:8] != b"\x89PNG\r\n\x1a\n" or data[12:16] != b"IHDR":
        raise ValueError(f"Invalid PNG header: {path}")
    width, height, depth, color_type = struct.unpack(">IIBB", data[16:26])
    return width, height, depth, color_type


def projected_path(root: Path, entry: dict) -> Path:
    object_id = entry["objectId"]
    mask_type = entry["maskType"]
    if object_id == "CoreVolume3D":
        return root / "04_GPU_MASKS/orb_core/CoreVolume3D_density.png"
    if mask_type == "RESIDENT_SEGMENT_MASK":
        return root / f"04_GPU_MASKS/resident_segments/independent/{object_id}.png"
    if mask_type == "SOURCE_ALPHA_MASK":
        return root / f"04_GPU_MASKS/four_fish/source_alpha/{object_id}.png"
    if mask_type == "CONTRIBUTION_MASK":
        return root / f"04_GPU_MASKS/orb_core/contributions/{object_id}.png"
    if mask_type != "PROJECTED_COVERAGE_MASK":
        raise ValueError(f"Unexpected mask type in image entry: {entry}")
    if entry.get("material") == "resident":
        category = "resident_segments"
    elif object_id.startswith("WW_FISH_"):
        category = "four_fish"
    elif object_id == "background" or object_id.startswith("B"):
        category = "environment_keep"
    else:
        category = "orb_core"
    return root / f"04_GPU_MASKS/{category}/{object_id}.png"


def compare(reference: Path, candidate: Path, diff_out: Path, overlay_out: Path) -> dict:
    with Image.open(reference) as source, Image.open(candidate) as result:
        source = source.convert("RGBA")
        result = result.convert("RGBA")
        if source.size != CANVAS or result.size != CANVAS:
            raise ValueError(f"Parity image must be {CANVAS}: reference={source.size}, current={result.size}")
        difference = ImageChops.difference(source, result)
        histogram = difference.histogram()
        changed_channels = sum(histogram[channel * 256 + value] for channel in range(4) for value in range(1, 256))
        difference_pixel_count = sum(1 for rgba in difference.getdata() if any(rgba))
        channel_error_sum = sum(value * histogram[channel * 256 + value] for channel in range(4) for value in range(256))
        maximum = difference.getextrema()
        max_channel_error = max(high for _, high in maximum)
        mean_absolute_error = channel_error_sum / (CANVAS[0] * CANVAS[1] * 4)
        diff_out.parent.mkdir(parents=True, exist_ok=True)
        difference.save(diff_out)
        diff_rgb = difference.convert("RGB")
        diff_pixels = diff_rgb.convert("L").point(lambda value: 255 if value else 0)
        heat = ImageEnhance.Contrast(diff_rgb).enhance(8.0)
        red = Image.new("RGB", CANVAS, (0, 0, 0))
        red.paste(heat, mask=diff_pixels)
        red.save(overlay_out)
        return {
            "referenceSha256": sha256(reference),
            "candidateSha256": sha256(candidate),
            "sameApi36Emulator": False,
            "sameApi36EmulatorProfile": True,
            "baselineAndCandidateSessionsSeparated": True,
            "snapshotTimeSeconds": 0.0,
            "meanAbsoluteErrorRgba": mean_absolute_error,
            "maximumChannelError": max_channel_error,
            "differencePixelCount": difference_pixel_count,
            "changedChannelCount": changed_channels,
            "pixelCount": CANVAS[0] * CANVAS[1],
            "differenceImage": diff_out.name,
            "differenceOverlay": overlay_out.name,
            "status": "PASS" if difference_pixel_count == 0 else "FAIL",
        }


def validate_runtime_bindings(entries: list[dict]) -> tuple[dict, str]:
    repo_root = Path(__file__).resolve().parents[2]
    binding_path = repo_root / DRAW_BINDINGS_REL
    binding_bytes = binding_path.read_bytes()
    binding_sha = hashlib.sha256(binding_bytes).hexdigest()
    bindings = json.loads(binding_bytes)
    expected = {item["draw_id"]: item for item in bindings["draws"]}
    projected = [entry for entry in entries if entry.get("maskType") == "PROJECTED_COVERAGE_MASK" and entry.get("status") == "CAPTURED"]
    ids = [entry.get("objectId") for entry in projected]
    if len(ids) != 56 or len(set(ids)) != 56 or set(ids) != set(expected):
        raise ValueError(f"Projected DrawBinding identity mismatch: count={len(ids)}, unique={len(set(ids))}, missing={sorted(set(expected)-set(ids))}, extra={sorted(set(ids)-set(expected))}")
    expected_fish = {key for key in expected if key.startswith("WW_FISH_")}
    expected_residents = {key for key, item in expected.items() if item.get("material") == "resident"}
    expected_environment = {key for key in expected if key == "background" or key.startswith("B")}
    resident_masks = [entry for entry in entries if entry.get("maskType") == "RESIDENT_SEGMENT_MASK" and entry.get("status") == "CAPTURED"]
    resident_ids = [entry.get("objectId") for entry in resident_masks]
    if len(resident_ids) != 13 or len(set(resident_ids)) != 13 or set(resident_ids) != expected_residents:
        raise ValueError(f"Independent Resident Segment mask identity mismatch: {sorted(resident_ids)}")
    for entry in projected + resident_masks:
        item = expected[entry["objectId"]]
        if entry.get("passId") != item["pass_id"]:
            raise ValueError(f"Pass mismatch for {entry['objectId']}: {entry.get('passId')} != {item['pass_id']}")
        mesh_path = repo_root / "releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1" / item["mesh_path"]
        if not mesh_path.is_file() or entry.get("sourceSha256") != sha256(mesh_path):
            raise ValueError(f"Projected source mesh SHA mismatch for {entry['objectId']}: {mesh_path}")
        if entry.get("texturePath") != item.get("texture_path") or entry.get("textureSha256") != item.get("texture_sha256"):
            raise ValueError(f"Projected texture path or SHA mismatch for {entry['objectId']}")
        if entry.get("alphaCutoff") != item.get("alpha_cutoff") or entry.get("sphereClip") != item.get("sphere_clip"):
            raise ValueError(f"Projected alpha or sphere clip mismatch for {entry['objectId']}")
        actual_matrix = entry.get("modelMatrix") or []
        expected_matrix = item["model"]
        if len(actual_matrix) != len(expected_matrix) or any(abs(float(a) - float(b)) > 1e-6 for a, b in zip(actual_matrix, expected_matrix)):
            raise ValueError(f"Projected model matrix mismatch for {entry['objectId']}")

    fish_alpha = [entry for entry in entries if entry.get("maskType") == "SOURCE_ALPHA_MASK" and entry.get("status") == "CAPTURED"]
    if len(fish_alpha) != 4 or {entry.get("objectId") for entry in fish_alpha} != expected_fish:
        raise ValueError("Four Fish Source Alpha masks are not one-to-one with current DrawBindings")
    for entry in fish_alpha:
        if entry.get("sourceTextureSha256") != expected[entry["objectId"]].get("texture_sha256"):
            raise ValueError(f"Fish source alpha texture SHA mismatch for {entry['objectId']}")
    residents = {entry["objectId"] for entry in projected if entry.get("material") == "resident"}
    environment = {entry["objectId"] for entry in projected if entry.get("objectId") == "background" or entry.get("objectId", "").startswith("B")}
    if residents != expected_residents or environment != expected_environment:
        raise ValueError("Resident or Environment Keep projected identity set differs from current DrawBindings")
    expected_contributions = {"sphere_back", "sphere_front", "water", "underwater_caustics_lighting", "CoreVolume3D"}
    contributions = {entry.get("objectId") for entry in entries if entry.get("maskType") == "CONTRIBUTION_MASK" and entry.get("status") == "CAPTURED"}
    if contributions != expected_contributions:
        raise ValueError(f"Optical/Core Volume contribution set mismatch: {sorted(contributions)}")
    volume_digest = hashlib.sha256()
    for slice_index in range(32):
        asset_path = f"orb_v3/volume/fluid_color_z{slice_index:02d}.webp"
        slice_file = repo_root / "app/src/main/assets" / asset_path
        if not slice_file.is_file():
            raise ValueError(f"Core Volume slice missing from current Main: {asset_path}")
        volume_digest.update(asset_path.encode("utf-8"))
        volume_digest.update(slice_file.read_bytes())
    core_entry = next(entry for entry in entries if entry.get("objectId") == "CoreVolume3D" and entry.get("maskType") == "CONTRIBUTION_MASK")
    if core_entry.get("sourceSha256") != volume_digest.hexdigest():
        raise ValueError("CoreVolume3D GPU capture source hash differs from the 32 current Main spatial slices")
    return {
        "drawBindingSha256": binding_sha,
        "coreVolumeSourceSha256": volume_digest.hexdigest(),
        "projectedCoverageIds": sorted(ids),
        "fishIds": sorted(expected_fish),
        "residentSegmentIds": sorted(expected_residents),
        "residentIndependentCaptureIds": sorted(resident_ids),
        "environmentDrawIds": sorted(expected_environment),
        "expectedPassOrder": bindings["pass_order"],
    }, binding_sha


def copy_ci_logs(source: Path, destination: Path, instrumentation: Path) -> None:
    destination.mkdir(parents=True, exist_ok=True)
    for item in source.iterdir():
        if item.name in {"processed", "current"}:
            continue
        target = destination / item.name
        if item.is_dir():
            shutil.copytree(item, target, dirs_exist_ok=True)
        else:
            shutil.copy2(item, target)
    current = source / "current"
    if current.is_dir():
        current_out = destination / "current"
        current_out.mkdir(parents=True, exist_ok=True)
        for item in current.iterdir():
            if item.resolve() == instrumentation.resolve():
                continue
            target = current_out / item.name
            if item.is_dir():
                shutil.copytree(item, target, dirs_exist_ok=True)
            else:
                shutil.copy2(item, target)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("capture_root", type=Path, help="adb pull of the app external-files evidence directory")
    parser.add_argument("--baseline", required=True, type=Path, help="Pinned Main FINAL_SCENE FBO PNG captured in the isolated API36 baseline AVD session")
    parser.add_argument("--ci-logs", type=Path)
    parser.add_argument("--workflow-sha", required=True)
    parser.add_argument("--baseline-sha", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    reports = list(args.capture_root.rglob("07_TEST_EVIDENCE/test_report.json"))
    if len(reports) != 1:
        raise SystemExit(f"Expected one completed test_report.json under {args.capture_root}, found {len(reports)}")
    source_run = reports[0].parents[1]
    manifest_path = source_run / "05_MASK_EVIDENCE/mask_manifest.json"
    manifest = json.loads(manifest_path.read_text())
    out_run = args.output / source_run.name
    if out_run.exists():
        shutil.rmtree(out_run)
    shutil.copytree(source_run, out_run)

    copied_manifest = json.loads((out_run / "05_MASK_EVIDENCE/mask_manifest.json").read_text())
    entries = copied_manifest["entries"]
    binding_validation, binding_sha = validate_runtime_bindings(entries)
    core_slices = copied_manifest.get("coreVolumeDensitySlices") or []
    if len(core_slices) != 32 or {item.get("sliceIndex") for item in core_slices} != set(range(32)):
        raise ValueError("Expected 32 distinct runtime GPU captures of the live Core Volume Z slices")
    image_entries = [entry for entry in entries if entry.get("status") == "CAPTURED"]
    coverage = [entry for entry in image_entries if entry.get("maskType") == "PROJECTED_COVERAGE_MASK"]
    fish_source = [entry for entry in image_entries if entry.get("maskType") == "SOURCE_ALPHA_MASK"]
    resident_segments = [entry for entry in image_entries if entry.get("maskType") == "RESIDENT_SEGMENT_MASK"]
    contributions = [entry for entry in image_entries if entry.get("maskType") == "CONTRIBUTION_MASK"]
    unknown = [entry for entry in entries if entry.get("maskType") == "SCENE_VISIBLE_MASK"]

    if len(coverage) != 56:
        raise ValueError(f"Expected 56 projected masks; got {len(coverage)}")
    if len(fish_source) != 4:
        raise ValueError(f"Expected 4 independent Fish Source Alpha masks; got {len(fish_source)}")
    if len(resident_segments) != 13:
        raise ValueError(f"Expected 13 independent Resident Segment masks; got {len(resident_segments)}")
    if len(contributions) != 5:
        # Four optical contributions plus the standalone Core Volume density output.
        raise ValueError(f"Expected 4 optical contributions + 1 Core Volume density mask; got {len(contributions)}")
    if len(unknown) != 1 or unknown[0].get("status") != "UNKNOWN":
        raise ValueError("Scene Visible must remain explicitly UNKNOWN without depth-isolation evidence")
    expected_raw_count = len(coverage) + len(fish_source) + len(contributions) + len(resident_segments)
    if expected_raw_count != 78:
        raise ValueError(f"Expected 78 raw GPU captures (56+4+5+13), got {expected_raw_count}")
    test_report = json.loads((out_run / "07_TEST_EVIDENCE/test_report.json").read_text(encoding="utf-8"))
    if test_report.get("apiLevel") != 36:
        raise ValueError(f"Instrumentation API level must be 36, got {test_report.get('apiLevel')}")
    if test_report.get("coreVolumeDensitySliceCount") != 32:
        raise ValueError("Instrumentation report does not record all 32 Core Volume density layer captures")
    if test_report.get("glStateRestoreProbeCount") != 4:
        raise ValueError("Instrumentation report must record four successful GL state restore probes")
    revision_file = args.ci_logs / "source-revisions.txt" if args.ci_logs else None
    if revision_file is None or not revision_file.is_file():
        raise ValueError("Exact Main workflow source-revisions.txt is required")
    revisions = dict(line.strip().split("=", 1) for line in revision_file.read_text().splitlines() if "=" in line)
    if revisions.get("workflow_sha") != args.workflow_sha or revisions.get("production_baseline_sha") != args.baseline_sha or revisions.get("branch") != "main":
        raise ValueError(f"Hosted source boundary mismatch: {revisions}")

    hist_dir = out_run / "05_MASK_EVIDENCE/histograms"
    overlay_dir = out_run / "05_MASK_EVIDENCE/overlays"
    hist_dir.mkdir(parents=True, exist_ok=True)
    overlay_dir.mkdir(parents=True, exist_ok=True)
    blank = []
    formats = Counter()
    checked = []
    mask_identity = [(entry.get("objectId"), entry.get("maskType")) for entry in image_entries]
    if len(mask_identity) != len(set(mask_identity)):
        raise ValueError("Duplicate Object ID + Mask Type capture records")
    for entry in image_entries:
        path = projected_path(out_run, entry)
        if not path.is_file() or path.stat().st_size <= 0:
            raise ValueError(f"Expected mask file missing or empty: {path}")
        if entry.get("renderSha256") != sha256(path):
            raise ValueError(f"Capture SHA256 mismatch for {entry.get('objectId')}:{entry.get('maskType')}")
        width, height, depth, color_type = gray_png_header(path)
        if (width, height, depth, color_type) != (1254, 1254, 8, 0):
            raise ValueError(f"Mask must be 1254x1254 8-bit grayscale PNG: {path}, got {(width, height, depth, color_type)}")
        with Image.open(path) as opened:
            mask = opened.convert("L")
            if mask.size != CANVAS:
                raise ValueError(f"Mask dimensions mismatch: {path}")
            histogram = mask.histogram()
            nonzero = sum(histogram[1:])
            bbox = mask.getbbox()
            formats[entry.get("colorFormat", "UNKNOWN")] += 1
            if nonzero == 0:
                blank.append({
                    "objectId": entry["objectId"],
                    "maskType": entry["maskType"],
                    "meshPath": entry.get("meshPath"),
                    "modelMatrix": entry.get("modelMatrix"),
                    "passId": entry.get("passId"),
                    "sourceSha256": entry.get("sourceSha256"),
                    "snapshotTimeSeconds": 0.0,
                    "status": "REVIEW_REQUIRED",
                    "reviewReason": "Current binding, source hash, T=0 matrix and shader capture were recorded, but the mask is all zero; inspect clip and coordinate alignment before claiming closure.",
                })
            hist_path = hist_dir / f"{entry['objectId']}_{entry['maskType'].lower()}.json"
            hist_path.write_text(json.dumps({"bins_0_to_255": histogram, "boundingBoxLeftTopRightBottom": bbox}, ensure_ascii=False, indent=2) + "\n")
            if entry.get("nonzeroPixelCount") != nonzero:
                raise ValueError(f"Recorded Non-zero Pixel Count mismatch for {entry['objectId']}:{entry['maskType']}")
            checked.append({"objectId": entry["objectId"], "maskType": entry["maskType"], "sha256": sha256(path), "nonzeroPixelCount": nonzero, "boundingBoxLeftTopRightBottom": bbox})
            if entry.get("maskType") in {"PROJECTED_COVERAGE_MASK", "RESIDENT_SEGMENT_MASK"}:
                base_path = out_run / "07_TEST_EVIDENCE/render_parity/current/final_scene.png"
                with Image.open(base_path) as base:
                    rgb = base.convert("RGB")
                    tint = Image.new("RGB", CANVAS, (0, 220, 255) if entry.get("material") != "resident" else (255, 190, 32))
                    alpha = mask.point(lambda value: (value * 112) // 255)
                    overlay = Image.composite(tint, rgb, alpha)
                    suffix = "resident_segment" if entry.get("maskType") == "RESIDENT_SEGMENT_MASK" else "projected"
                    overlay.save(overlay_dir / f"{entry['objectId']}_{suffix}_overlay.png")

    slice_hist_dir = hist_dir / "core_volume_slices"
    slice_hist_dir.mkdir(parents=True, exist_ok=True)
    checked_slices = []
    volume_sha = binding_validation["coreVolumeSourceSha256"]
    for entry in sorted(core_slices, key=lambda item: item["sliceIndex"]):
        index = entry["sliceIndex"]
        expected_relative = f"04_GPU_MASKS/core_volume_slices/z{index:02d}.png"
        if entry.get("path") != expected_relative or entry.get("objectId") != "CoreVolume3D" or entry.get("passId") != "04_WATER_INTERIOR":
            raise ValueError(f"Core Volume slice identity/path mismatch for Z{index:02d}")
        if entry.get("maskType") != "CORE_VOLUME_DENSITY_SLICE" or entry.get("status") != "CAPTURED":
            raise ValueError(f"Core Volume Z{index:02d} was not captured from the live GPU texture")
        if entry.get("sourceSha256") != volume_sha or entry.get("width") != 256 or entry.get("height") != 256:
            raise ValueError(f"Core Volume Z{index:02d} source hash or dimensions mismatch")
        if entry.get("fboComplete") is not True or entry.get("glError") != "GL_NO_ERROR":
            raise ValueError(f"Core Volume Z{index:02d} has incomplete FBO or GL error")
        path = out_run / expected_relative
        if not path.is_file() or path.stat().st_size <= 0 or entry.get("renderSha256") != sha256(path):
            raise ValueError(f"Core Volume Z{index:02d} is missing or SHA256 mismatched")
        if gray_png_header(path) != (256, 256, 8, 0):
            raise ValueError(f"Core Volume Z{index:02d} must be a 256x256 8-bit grayscale PNG")
        with Image.open(path) as opened:
            mask = opened.convert("L")
            histogram = mask.histogram()
            nonzero = sum(histogram[1:])
            if nonzero == 0:
                blank.append({
                    "objectId": "CoreVolume3D",
                    "maskType": "CORE_VOLUME_DENSITY_SLICE",
                    "sliceIndex": index,
                    "status": "REVIEW_REQUIRED",
                    "reviewReason": "Live GPU density slice is all zero; strict closure fails.",
                })
            if entry.get("nonzeroPixelCount") != nonzero or entry.get("histogram") != histogram:
                raise ValueError(f"Core Volume Z{index:02d} pixel count or histogram mismatch")
            slice_record = {
                "sliceIndex": index,
                "path": expected_relative,
                "sha256": sha256(path),
                "nonzeroPixelCount": nonzero,
                "min": next((value for value, count in enumerate(histogram) if count), None),
                "max": next((value for value in range(255, -1, -1) if histogram[value]), None),
                "histogram": histogram,
            }
            checked_slices.append(slice_record)
            (slice_hist_dir / f"z{index:02d}.json").write_text(json.dumps(slice_record, ensure_ascii=False, indent=2) + "\n")

    resident_files = sorted((out_run / "04_GPU_MASKS/resident_segments/independent").glob("*.png"))
    expected_resident_ids = {entry["objectId"] for entry in resident_segments}
    if {path.stem for path in resident_files} != expected_resident_ids:
        raise ValueError("Resident independent mask files do not match captured Segment IDs")
    if {path.stem.split("_", 1)[0] for path in resident_files} != EXPECTED_RESIDENT_GROUPS:
        raise ValueError("Resident independent masks do not map to the frozen five groups")
    groups: dict[str, Image.Image] = {}
    for segment_path in resident_files:
        group = segment_path.stem.split("_", 1)[0]
        with Image.open(segment_path) as image:
            segment = image.convert("L")
            if group not in groups:
                groups[group] = segment.copy()
            else:
                groups[group] = ImageChops.lighter(groups[group], segment)
    if len(resident_files) != 13 or len(groups) != 5:
        raise ValueError(f"Resident closure mismatch: segments={len(resident_files)} groups={len(groups)}")
    group_records = []
    group_dir = out_run / "04_GPU_MASKS/resident_groups"
    group_dir.mkdir(parents=True, exist_ok=True)
    for group, image in sorted(groups.items()):
        path = group_dir / f"{group}_union.png"
        image.save(path)
        with Image.open(path) as stored:
            difference = ImageChops.difference(image, stored.convert("L"))
            difference_pixel_count = sum(1 for value in difference.getdata() if value != 0)
        if difference_pixel_count != 0:
            raise ValueError(f"Resident Union pixel parity failed for {group}: {difference_pixel_count} differing pixels")
        group_records.append({"groupId": group, "sourceSegments": [p.stem for p in resident_files if p.stem.startswith(group + "_")], "maskPath": str(path.relative_to(out_run)), "sha256": sha256(path)})
        image.close()

    parity_dir = out_run / "07_TEST_EVIDENCE/render_parity"
    baseline_copy = parity_dir / "baseline/final_scene.png"
    baseline_copy.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(args.baseline, baseline_copy)
    parity = compare(
        baseline_copy,
        parity_dir / "current/final_scene.png",
        parity_dir / "difference.png",
        parity_dir / "difference_overlay.png",
    )
    (parity_dir / "parity_metrics.json").write_text(json.dumps(parity, ensure_ascii=False, indent=2) + "\n")

    telemetry_path = out_run / "07_TEST_EVIDENCE/gpu_telemetry.json"
    telemetry = json.loads(telemetry_path.read_text(encoding="utf-8"))
    expected_passes = binding_validation["expectedPassOrder"]
    executed_passes = telemetry.get("executedPasses") or []
    pass_records = telemetry.get("passRecords") or []
    if telemetry.get("passCount") != 11 or executed_passes != expected_passes:
        raise ValueError(f"The real T0 scene did not execute the frozen 11-pass order: {executed_passes}")
    if [record.get("passId") for record in pass_records] != expected_passes or any(record.get("fboComplete") is not True for record in pass_records):
        raise ValueError("Pass execution report is incomplete or contains an incomplete pass FBO")
    if telemetry.get("glErrorCount") != 0 or telemetry.get("fboComplete") is not True:
        raise ValueError("The T0 scene has GL errors or an incomplete render FBO")
    required_gpu_fields = ("glVendor", "glRenderer", "glVersion", "glslVersion")
    if telemetry.get("androidApi") != 36 or any(not telemetry.get(field) for field in required_gpu_fields):
        raise ValueError("API36 GL_VENDOR, GL_RENDERER, GL_VERSION, or GLSL_VERSION telemetry is missing")
    renderer_name = f"{telemetry['glVendor']} {telemetry['glRenderer']}".lower()
    software_gles = any(token in renderer_name for token in ("swiftshader", "llvmpipe", "softpipe", "software rasterizer", "software renderer"))
    hardware_gpu = any(token in renderer_name for token in ("adreno", "mali", "powervr", "nvidia", "geforce", "amd", "radeon", "intel", "iris", "arc graphics"))
    expected_gpu_status = "SOFTWARE_GLES" if software_gles else "HARDWARE_GPU_VERIFIED" if hardware_gpu else "GPU_UNVERIFIED"
    if telemetry.get("hardwareGpuVerificationStatus") != expected_gpu_status or telemetry.get("gpuRendererClass") != expected_gpu_status:
        raise ValueError("Hardware GPU verification status does not match explicit GL_VENDOR/GL_RENDERER classification")
    if any(entry.get("fboComplete") is not True or entry.get("glError") != "GL_NO_ERROR" for entry in image_entries):
        raise ValueError("A real GPU mask entry did not report FBO_COMPLETE + GL_NO_ERROR")

    copied_manifest["residentGroupUnionMasks"] = group_records
    copied_manifest["emptyMaskReview"] = blank
    (out_run / "05_MASK_EVIDENCE/mask_manifest.json").write_text(json.dumps(copied_manifest, ensure_ascii=False, indent=2) + "\n")
    statistics = {
        "canvas": list(CANVAS),
        "projectedCoverageMaskCount": len(coverage),
        "fishSourceAlphaMaskCount": len(fish_source),
        "opticalContributionMaskCount": len(contributions) - 1,
        "coreVolumeDensityMaskCount": 1,
        "coreVolumeDensitySliceCount": len(checked_slices),
        "coreVolumeDensitySlices": checked_slices,
        "glStateRestoreProbeCount": test_report["glStateRestoreProbeCount"],
        "residentSegmentMaskCount": len(resident_files),
        "residentGroupUnionMaskCount": len(group_records),
        "environmentDrawMaskCount": sum(1 for entry in coverage if entry.get("objectId") == "background" or entry.get("objectId", "").startswith("B")),
        "actualCaptureFboFormats": dict(formats),
        "emptyMasksRequireReview": blank,
        "masks": checked,
        "renderParity": parity,
        "runtimeDrawBindingValidation": binding_validation,
        "gpuTelemetry": telemetry,
        "hardwareGpuVerificationStatus": expected_gpu_status,
    }
    (out_run / "05_MASK_EVIDENCE/coverage_statistics.json").write_text(json.dumps(statistics, ensure_ascii=False, indent=2) + "\n")
    report_path = out_run / "07_TEST_EVIDENCE/test_report.json"
    report = json.loads(report_path.read_text())
    report_status = calculate_report_status(parity["status"], blank, expected_gpu_status)
    report.update({
        "status": report_status,
        "residentGroupUnionMaskCount": len(group_records),
        "opticalContributionMaskCount": len(contributions) - 1,
        "gpuEvidenceProcessed": True,
        "renderParity": parity,
        "workflowSha": args.workflow_sha,
        "productionBaselineSha": args.baseline_sha,
        "drawBindingSha256": binding_sha,
        "hardwareGpuVerificationStatus": expected_gpu_status,
    })
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")

    if args.ci_logs:
        copy_ci_logs(args.ci_logs, out_run / "07_TEST_EVIDENCE/api36/hosted", args.capture_root)
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / "latest_run.txt").write_text(out_run.name + "\n")
    summary = {
        "runDirectory": out_run.name,
        "projectedCoverageMaskCount": len(coverage),
        "fishSourceAlphaMaskCount": len(fish_source),
        "opticalContributionMaskCount": len(contributions) - 1,
        "coreVolumeDensityMaskCount": 1,
        "coreVolumeDensitySliceCount": len(checked_slices),
        "glStateRestoreProbeCount": test_report["glStateRestoreProbeCount"],
        "residentSegmentMaskCount": len(resident_files),
        "rawGpuCaptureCount": expected_raw_count,
        "diagnosticGpuCaptureCount": len(checked_slices),
        "residentGroupUnionMaskCount": len(group_records),
        "parity": parity,
        "status": report["status"],
        "workflowSha": args.workflow_sha,
        "drawBindingSha256": binding_sha,
        "hardwareGpuVerificationStatus": expected_gpu_status,
    }
    (args.output / "processing_summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n")
    require_phase1_pass(report["status"])


if __name__ == "__main__":
    main()
